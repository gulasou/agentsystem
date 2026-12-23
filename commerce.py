"""Store-scoped catalog and transactional checkout."""
from datetime import datetime, timedelta, timezone
import json
import secrets
import sqlite3
from typing import Annotated, Literal
from urllib.parse import urlsplit

from fastapi import APIRouter, Depends, HTTPException, Response
from pydantic import BaseModel, ConfigDict, Field, AfterValidator

import merchant
import migration
from customer import ADDRESS_FIELDS, Page, User, fail, optional_customer, owned_address
from migration import now

router = APIRouter()
STORE = "/api/v1/stores/{store_id}"
Amount = Annotated[int, Field(strict=True, ge=0, le=2**63 - 1)]
Status = Literal["PENDING_PAYMENT", "CANCELED", "PAID", "SHIPPED", "COMPLETED", "AFTER_SALE_OPEN", "REFUNDED"]


def image_path(value):
    parts = urlsplit(value)
    if (value.startswith("//") or "\\" in value or any(c.isspace() for c in value)
            or (parts.scheme and (parts.scheme != "https" or not parts.hostname or parts.username))):
        raise ValueError("仅支持相对图片路径或 HTTPS")
    return value


Image = Annotated[str, Field(max_length=2048), AfterValidator(image_path)]


class Product(BaseModel):
    model_config = ConfigDict(extra="forbid")
    name: merchant.Short
    price_cents: Amount
    stock_qty: Amount
    status: Literal["ACTIVE", "OFF_SHELF"]
    summary: str = Field("", max_length=1000)
    unit_spec: str = Field("", max_length=200)
    primary_image_url: Image = ""
    gallery_urls: list[Image] = Field(default_factory=list, max_length=9)


def product_data(row):
    result = dict(row)
    result["gallery_urls"] = json.loads(result.pop("gallery_urls_json"))
    result["is_sold_out"] = result["stock_qty"] == 0
    return result


@router.get(STORE + "/products")
def products(store_id: str, q: str = "", page: Page = Depends()):
    with merchant.database() as db:
        result = page.select(db, """SELECT * FROM products WHERE status='ACTIVE' AND
                             (instr(lower(name),lower(?)) OR instr(lower(code),lower(?)))""", (q, q), "code")
        result["items"] = [product_data(row) for row in result["items"]]
        return result


@router.get(STORE + "/products/{code}")
def product(store_id: str, code: str):
    with merchant.database() as db:
        row = db.execute("SELECT * FROM products WHERE code=? AND status='ACTIVE'", (code,)).fetchone()
        if not row:
            raise HTTPException(404, "商品不存在")
        return product_data(row)


def put_product(store_id: str, code: str, body: Product):
    with merchant.database() as db:
        db.execute("BEGIN IMMEDIATE")
        existing = db.execute("SELECT * FROM products WHERE code=?", (code,)).fetchone()
        if not existing:
            raise HTTPException(404, "商品不存在")
        data = product_data(existing) | body.model_dump(exclude_unset=True)
        db.execute("""UPDATE products SET name=:name,price_cents=:price_cents,stock_qty=:stock_qty,
                      status=:status,summary=:summary,unit_spec=:unit_spec,primary_image_url=:primary_image_url,
                      gallery_urls_json=:gallery,updated_at=:stamp,version=version+1 WHERE code=:code""",
                   {**data, "gallery": json.dumps(data["gallery_urls"]), "stamp": now()})
        return product_data(db.execute("SELECT * FROM products WHERE code=?", (code,)).fetchone())


def save_legacy_products(entries, create=False):
    with merchant.database() as db:
        db.execute("BEGIN IMMEDIATE")
        for code, item in entries.items():
            price = migration.cents(item)
            if create:
                try:
                    migration.insert_product(db, code, item, merchant.current.get().id)
                except sqlite3.IntegrityError:
                    raise HTTPException(409, "商品已存在")
            else:
                db.execute("""UPDATE products SET name=?,price_cents=?,status=?,updated_at=?,version=version+1
                              WHERE code=?""", (item["name"], price or 0,
                              "ACTIVE" if item["active"] and price is not None else "OFF_SHELF", now(), code))
            db.execute("INSERT OR REPLACE INTO settings VALUES('products',?,?)",
                       (code, json.dumps(item, ensure_ascii=False)))


def legacy_orders(store):
    with merchant.database() as db:
        rows = db.execute("""SELECT o.*,group_concat(i.product_name_snapshot || ' × ' || i.qty,'、') AS name
                             FROM orders o LEFT JOIN order_items i USING(order_no)
                             WHERE o.store_id=? AND (? OR o.customer_id=?) GROUP BY o.order_no""",
                          (store_key(), store.agent, store.customer))
        for row in rows:
            store.orders[row["order_no"]] = {
                "customer": row["customer_id"], "name": row["name"] or "历史订单",
                "status": row["logistics_status"] or row["status"], "carrier": row["logistics_company"] or "",
                "tracking": row["logistics_no"] or "", "events": json.loads(row["logistics_events_json"]),
            }


def legacy_catalog(catalog):
    with merchant.database() as db:
        for row in db.execute("SELECT * FROM products"):
            code = row["code"]
            old = catalog.get(code, {})
            specs = old.get("specs", {}).copy()
            price = row["price_cents"]
            old_price = migration.cents({"specs": specs})
            if old_price != price and not (old_price is None and price == 0 and row["status"] == "OFF_SHELF"):
                specs["售价"] = f"{price // 100}.{price % 100:02d} 元"
            catalog[code] = {"name": row["name"], "specs": specs, "aliases": old.get("aliases", []),
                             "active": row["status"] == "ACTIVE"}


class Item(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    product_code: str = Field(min_length=1, max_length=100)
    qty: int = Field(ge=1, le=99)
    expected_unit_price_cents: Amount


class Checkout(BaseModel):
    model_config = ConfigDict(extra="forbid")
    client_request_id: str = Field(min_length=1, max_length=128, pattern=r"^\S+$")
    address_id: str | None = None
    items: list[Item] = Field(min_length=1, max_length=100)


def store_key():
    return merchant.current.get().id or "default"


def detail(db, number):
    result = dict(db.execute("SELECT * FROM orders WHERE order_no=?", (number,)).fetchone())
    for key in ("legacy_device_hash", "request_payload_hash", "customer_id"):
        result.pop(key)
    result["address_snapshot"] = json.loads(result.pop("address_snapshot_json"))
    result["logistics_events"] = json.loads(result.pop("logistics_events_json"))
    result["items"] = [dict(r) for r in db.execute("SELECT * FROM order_items WHERE order_no=? ORDER BY id", (number,))]
    result["status_logs"] = [dict(r) for r in db.execute(
        "SELECT * FROM order_status_logs WHERE order_no=? ORDER BY id", (number,))]
    return result


def audit(db, number, previous, status, actor, user, reason, stamp):
    db.execute("""INSERT INTO order_status_logs(order_no,from_status,to_status,operator_type,
                  operator_id,reason,created_at) VALUES(?,?,?,?,?,?,?)""",
               (number, previous, status, actor, user, reason, stamp))


@router.post("/mall/orders", status_code=201)
@router.post(STORE + "/orders", status_code=201)
def checkout(user: User, body: Checkout, response: Response, store_id: str = "default"):
    store = merchant.current.get()
    items = sorted(body.items, key=lambda item: item.product_code)
    if len({item.product_code for item in items}) != len(items):
        fail(422, "INVALID_ORDER_ITEMS", "同一商品不能重复提交")
    payload = {"address_id": body.address_id, "items": [i.model_dump() for i in items]}
    digest = merchant.session_digest(json.dumps(payload, sort_keys=True, separators=(",", ":"))).hex()
    with merchant.database() as db:
        if store.id:
            db.execute("ATTACH DATABASE ? AS accounts_db", (str(merchant.account_path()),))
        db.execute("BEGIN IMMEDIATE")
        row = db.execute("""SELECT order_no,request_payload_hash FROM orders
                            WHERE store_id=? AND customer_id=? AND client_request_id=?""",
                         (store_key(), user, body.client_request_id)).fetchone()
        if row:
            if digest != row["request_payload_hash"]:
                fail(409, "DUPLICATE_REQUEST_CONFLICT", "订单信息已变更，请重新提交")
            response.status_code = 200
            expire(db, user, row["order_no"])
            return {**detail(db, row["order_no"]), "idempotent_replay": True}
        address = owned_address(db, user, body.address_id, checkout=True)
        snapshot = json.dumps({k: address[k] for k in ADDRESS_FIELDS}, ensure_ascii=False)
        lines, changed = [], []
        total = 0
        for item in items:
            code = item.product_code
            p = db.execute("SELECT * FROM products WHERE code=?", (code,)).fetchone()
            if not p:
                raise HTTPException(404, "商品不存在")
            if p["status"] != "ACTIVE":
                fail(409, "PRODUCT_UNAVAILABLE", "商品已下架", product_code=code)
            price = p["price_cents"]
            if item.expected_unit_price_cents != price:
                changed.append({"product_code": code, "expected_price_cents": item.expected_unit_price_cents,
                                "current_price_cents": price})
            total += price * item.qty
            lines.append((code, p["name"], p["primary_image_url"], price, item.qty, price * item.qty))
        if changed:
            fail(409, "PRICE_CHANGED", "商品价格已更新，请重新确认后再提交", changed_items=changed)
        if total > 2**63 - 1:
            fail(422, "INVALID_ORDER_ITEMS", "订单金额超出范围")
        created = datetime.now(timezone.utc)
        stamp = created.isoformat()
        deadline = (created + timedelta(minutes=30)).isoformat()
        for item in items:
            if not db.execute("""UPDATE products SET stock_qty=stock_qty-?,updated_at=?,version=version+1
                                 WHERE code=? AND status='ACTIVE' AND stock_qty>=?""",
                              (item.qty, stamp, item.product_code, item.qty)).rowcount:
                stock = db.execute("SELECT stock_qty FROM products WHERE code=?", (item.product_code,)).fetchone()[0]
                fail(409, "INSUFFICIENT_STOCK", "库存不足", product_code=item.product_code, available_stock=stock)
        number = created.strftime("SY%Y%m%d%H%M%S") + f"{secrets.randbelow(10**10):010d}"
        db.execute("""INSERT INTO orders(order_no,store_id,customer_id,client_request_id,request_payload_hash,
                      status,subtotal_cents,payable_cents,address_snapshot_json,payment_deadline_at,created_at,updated_at)
                      VALUES(?,?,?,?,?,'PENDING_PAYMENT',?,?,?,?,?,?)""",
                   (number, store_key(), user, body.client_request_id, digest, total, total, snapshot, deadline, stamp, stamp))
        db.executemany("""INSERT INTO order_items(order_no,product_code,product_name_snapshot,product_image_snapshot,
                          unit_price_cents_snapshot,qty,line_total_cents) VALUES(?,?,?,?,?,?,?)""",
                       [(number, *line) for line in lines])
        audit(db, number, None, "PENDING_PAYMENT", "CUSTOMER", user, None, stamp)
        return {**detail(db, number), "idempotent_replay": False}


def cancel_pending(db, number, user, reason, timeout=False):
    stamp = now()
    updated = db.execute("""UPDATE orders SET status='CANCELED',canceled_at=?,canceled_reason=?,updated_at=?
                            WHERE order_no=? AND customer_id=? AND status='PENDING_PAYMENT'""",
                         (stamp, reason, stamp, number, user)).rowcount
    if not updated:
        fail(409, "INVALID_STATUS_TRANSITION", "只能取消待支付订单")
    for item in db.execute("SELECT product_code,qty FROM order_items WHERE order_no=?", (number,)):
        if not db.execute("""UPDATE products SET stock_qty=stock_qty+?,updated_at=?,version=version+1
                             WHERE code=?""", (item["qty"], stamp, item["product_code"])).rowcount:
            fail(409, "PRODUCT_UNAVAILABLE", "无法回补库存")
    audit(db, number, "PENDING_PAYMENT", "CANCELED", "SYSTEM" if timeout else "CUSTOMER",
          "system" if timeout else user, reason, stamp)


def expire(db, user, number=None):
    rows = db.execute("""SELECT order_no FROM orders WHERE store_id=? AND customer_id=?
                         AND status='PENDING_PAYMENT' AND julianday(payment_deadline_at)<=julianday('now')
                         AND (? IS NULL OR order_no=?)""", (store_key(), user, number, number)).fetchall()
    for row in rows:
        cancel_pending(db, row[0], user, "PAYMENT_TIMEOUT", True)


def check_order(db, number, user):
    row = db.execute("SELECT customer_id FROM orders WHERE store_id=? AND order_no=?", (store_key(), number)).fetchone()
    if not row:
        raise HTTPException(404, "订单不存在")
    if row["customer_id"] != user:
        fail(403, "FORBIDDEN_CROSS_USER", "无权操作此订单")


@router.get(STORE + "/orders")
def orders(store_id: str, user: User, status: Status | None = None, page: Page = Depends()):
    with merchant.database() as db:
        db.execute("BEGIN IMMEDIATE")
        expire(db, user)
        return page.select(db, """SELECT order_no,store_id,status,currency,subtotal_cents,shipping_cents,
                           payable_cents,payment_deadline_at,created_at,canceled_reason,legacy_status,
                           (SELECT group_concat(product_name_snapshot || ' × ' || qty,'、') FROM order_items i
                            WHERE i.order_no=orders.order_no) AS name FROM orders WHERE store_id=? AND
                           customer_id=? AND (? IS NULL OR status=?)""",
                           (store_key(), user, status, status), "created_at DESC,order_no DESC")


@router.get(STORE + "/orders/{order_no}")
def order(store_id: str, user: User, order_no: str):
    with merchant.database() as db:
        db.execute("BEGIN IMMEDIATE")
        check_order(db, order_no, user)
        expire(db, user, order_no)
        return detail(db, order_no)


class Cancel(BaseModel):
    reason: str = Field("CUSTOMER_CANCEL", max_length=200)


@router.post(STORE + "/orders/{order_no}/cancel")
def cancel(store_id: str, user: User, order_no: str, body: Cancel | None = None):
    with merchant.database() as db:
        db.execute("BEGIN IMMEDIATE")
        check_order(db, order_no, user)
        cancel_pending(db, order_no, user, body.reason if body else "CUSTOMER_CANCEL")
        return detail(db, order_no)


@router.get("/mall")
def mall(user: str | None = Depends(optional_customer)):
    store = merchant.current.get()
    with merchant.database() as db:
        catalog = [{**product_data(r), "id": r["code"], "cents": r["price_cents"],
                    "specs": store.catalog.get(r["code"], {}).get("specs", {})}
                   for r in db.execute("SELECT * FROM products WHERE status='ACTIVE' ORDER BY code")]
    history = orders(store.id, user, None, Page())["items"] if user else []
    return {"id": store.id, "name": store.name, "products": catalog,
            "orders": [{**o, "number": o["order_no"], "total": o["payable_cents"], "created": o["created_at"]}
                       for o in history]}


class Logistics(BaseModel):
    model_config = ConfigDict(extra="forbid")
    logistics_company: merchant.Short
    logistics_no: merchant.Short
    logistics_status: Literal["PENDING_SHIP", "IN_TRANSIT", "DELIVERED"]


def update_logistics(store_id: str, order_no: str, body: Logistics):
    return save_logistics(store_id, order_no, body, [body.logistics_status])


def save_logistics(store_id, order_no, body, events):
    with merchant.database() as db:
        db.execute("BEGIN IMMEDIATE")
        row = db.execute("SELECT status FROM orders WHERE store_id=? AND order_no=?", (store_id or "default", order_no)).fetchone()
        if not row:
            raise HTTPException(404, "订单不存在")
        if row[0] not in ("PAID", "SHIPPED"):
            fail(409, "ORDER_NOT_PAID", "未支付订单不能发货")
        db.execute("""UPDATE orders SET logistics_company=?,logistics_no=?,logistics_status=?,logistics_events_json=?,updated_at=?
                      WHERE order_no=?""", (body.logistics_company, body.logistics_no, body.logistics_status,
                                            json.dumps(events), now(), order_no))
        return detail(db, order_no)
