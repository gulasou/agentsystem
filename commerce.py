"""Store-scoped catalog and transactional checkout."""
from contextlib import closing, contextmanager
from datetime import datetime, timedelta, timezone
import json
import logging
import os
import secrets
import sqlite3
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, HTTPException, Response
from pydantic import BaseModel, ConfigDict, Field, BeforeValidator

import catalog
from catalog import Amount, Image
import media
import merchant
import migration
import payment_ownership
import production
from customer import ADDRESS_FIELDS, Page, User, fail, optional_customer, owned_address
from migration import now
from providers.logistics import fallback, logistics_provider, mask_tracking_text

router = APIRouter()
STORE = "/api/v1/stores/{store_id}"
ADMIN = "/stores/{store_id}"
Status = Literal["PENDING_PAYMENT", "CANCELED", "PAID", "SHIPPED", "COMPLETED", "AFTER_SALE_OPEN", "REFUNDED"]


def category_name(value):
    if not isinstance(value, str) or any(ord(char) < 32 or 127 <= ord(char) <= 159 for char in value):
        raise ValueError('分类不能含控制字符')
    return value.strip() or '其他'


Category = Annotated[str, Field(max_length=30), BeforeValidator(category_name)]


class ProductCategory(BaseModel):
    model_config = ConfigDict(extra="forbid")
    category: Category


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
    category: Category = '其他'
    skus: list[catalog.ProductSku] | None = None


def product_data(db, row):
    result = dict(row)
    result["gallery_urls"] = json.loads(result.pop("gallery_urls_json"))
    result["is_sold_out"] = result["stock_qty"] == 0
    return result | catalog.summary(db, row['code'])


def categories(db):
    return [dict(row) for row in db.execute("""SELECT category name,count(*) product_count FROM products
            WHERE status='ACTIVE' AND category<>'' GROUP BY category ORDER BY product_count DESC,name""")]


@router.get(STORE + '/categories')
def list_categories(store_id: str):
    with merchant.database() as db:
        rows = categories(db)
        return dict(categories=rows, total_products=sum(row['product_count'] for row in rows))


SORTS = {'default': '(stock_qty>0) DESC,updated_at DESC,code', 'price_asc': 'price_cents,code',
         'price_desc': 'price_cents DESC,code', 'newest': 'created_at DESC,code',
         'sales_desc': 'sold_count DESC,updated_at DESC,code'}


@router.get(STORE + "/products")
def products(store_id: str, q: Annotated[str, Field(max_length=60)] = '', page: Page = Depends(),
             category: Annotated[str, Field(max_length=30)] = '',
             sort: Literal['default', 'price_asc', 'price_desc', 'newest', 'sales_desc'] = 'default'):
    with merchant.database() as db:
        query = "SELECT * FROM products WHERE status='ACTIVE'"
        params = []
        if category.strip():
            query += ' AND category=?'
            params.append(category.strip())
        if q.strip():
            query += """ AND (instr(lower(name),lower(?)) OR instr(lower(code),lower(?)) OR instr(lower(summary),lower(?))
                       OR EXISTS(SELECT 1 FROM product_skus WHERE product_code=products.code AND status='ACTIVE'
                                 AND instr(lower(spec_name),lower(?))))"""
            params.extend([q.strip()] * 4)
        result = page.select(db, query, params, SORTS[sort])
        result["items"] = [product_data(db, row) for row in result["items"]]
        result['categories'] = categories(db)
        return result


@router.get(STORE + "/products/{code}")
def product(store_id: str, code: str, user: str | None = Depends(optional_customer)):
    with merchant.database() as db:
        row = db.execute("SELECT * FROM products WHERE code=? AND status='ACTIVE'", (code,)).fetchone()
        if not row:
            raise HTTPException(404, "商品不存在")
        favorite = user and db.execute('''SELECT 1 FROM customer_favorites
                                          WHERE store_id=? AND customer_id=? AND product_code=?''',
                                       (store_key(), user, code)).fetchone()
        return product_data(db, row) | dict(skus=catalog.skus(db, code, True), images=media.images(db, code),
                                            is_favorited=bool(favorite), review_summary=review_summary(db, code))


def review_summary(db, code):
    count, average, rate = db.execute('''SELECT count(*),round(avg(rating),1),round(avg(rating>=4)*100)
                                         FROM product_reviews WHERE store_id=? AND product_code=? AND status='VISIBLE' ''',
                                      (store_key(), code)).fetchone()
    return dict(review_count=count, avg_rating=average or 0.0, positive_rate=int(rate or 0))


def review_expired(order):
    days = production.review_window()
    return bool(days and (not order['completed_at'] or
                (datetime.now(timezone.utc) - datetime.fromisoformat(order['completed_at'])).days >= days))


def put_category(store_id: str, code: str, body: ProductCategory):
    with merchant.database() as db:
        db.execute("BEGIN IMMEDIATE")
        if not db.execute("UPDATE products SET category=?,updated_at=? WHERE code=?",
                          (body.category, now(), code)).rowcount:
            raise HTTPException(404, "商品不存在")
        return body


def put_product(store_id: str, code: str, body: Product):
    with merchant.database() as db:
        db.execute("BEGIN IMMEDIATE")
        existing = db.execute("SELECT * FROM products WHERE code=?", (code,)).fetchone()
        if not existing:
            raise HTTPException(404, "商品不存在")
        data = product_data(db, existing) | body.model_dump(exclude_unset=True)
        if body.skus is not None:
            catalog.replace_skus(db, code, body.skus)
        else:
            db.execute("""UPDATE product_skus SET price_cents=?,stock_qty=?,status=?,updated_at=?,version=version+1
                          WHERE product_code=? AND is_default=1""", (body.price_cents, body.stock_qty, body.status, now(), code))
        data['price_cents'], data['stock_qty'] = catalog.aggregate(db, code, False)
        if media.images(db, code):
            data.update(primary_image_url=existing['primary_image_url'], gallery_urls=json.loads(existing['gallery_urls_json']))
        db.execute("""UPDATE products SET name=:name,price_cents=:price_cents,stock_qty=:stock_qty,
                      status=:status,summary=:summary,unit_spec=:unit_spec,primary_image_url=:primary_image_url,
                      gallery_urls_json=:gallery,category=:category,updated_at=:stamp,version=version+1 WHERE code=:code""",
                   {**data, "gallery": json.dumps(data["gallery_urls"]), "stamp": now()})
        return product_data(db, catalog.require_product(db, code))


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
                state = 'ACTIVE' if item['active'] and price is not None else 'OFF_SHELF'
                db.execute("""UPDATE product_skus SET price_cents=CASE WHEN ?=(SELECT price_cents FROM products WHERE code=?)
                              THEN price_cents ELSE ? END,status=?,updated_at=?,version=version+1
                              WHERE product_code=? AND is_default=1""", (price or 0, code, price or 0, state, now(), code))
                price, _ = catalog.aggregate(db, code, False)
                db.execute("""UPDATE products SET name=?,price_cents=?,status=?,updated_at=?,version=version+1
                              WHERE code=?""", (item['name'], price, state, now(), code))
            db.execute("INSERT OR REPLACE INTO settings VALUES('products',?,?)",
                       (code, json.dumps(item, ensure_ascii=False)))


def legacy_orders(store):
    with merchant.database() as db:
        if store.agent:
            db.execute("BEGIN IMMEDIATE")
            expire(db, None)
        rows = db.execute("""SELECT o.*,group_concat(i.product_name_snapshot || ' × ' || i.qty,'、') AS name
                             FROM orders o LEFT JOIN order_items i USING(order_no)
                             WHERE o.store_id=? AND (? OR o.customer_id=?) GROUP BY o.order_no""",
                          (store_key(), store.agent, store.customer))
        for row in rows:
            store.orders[row["order_no"]] = {
                "order_status": row["status"], "customer": row["customer_id"], "name": row["name"] or "历史订单",
                "status": row["logistics_status"] or row["status"], "carrier": row["logistics_company"] or "",
                "tracking": row["logistics_no"] or "", "events": json.loads(row["logistics_events_json"]),
            }
            if store.agent:
                store.orders[row["order_no"]]["duplicate_payment"] = duplicate_payment(db, row["order_no"])
            if store.agent and row["status"] == "PAID":
                store.orders[row["order_no"]]["address"] = json.loads(row["address_snapshot_json"])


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
    sku_id: str | None = Field(None, min_length=1, max_length=128)
    qty: int = Field(ge=1, le=99)
    expected_unit_price_cents: Amount


class Checkout(BaseModel):
    model_config = ConfigDict(extra="forbid")
    client_request_id: str = Field(min_length=1, max_length=128, pattern=r"^\S+$")
    address_id: str | None = None
    items: list[Item] = Field(min_length=1, max_length=100)
    user_coupon_id: str | None = Field(None, min_length=1, max_length=128)
    expected_coupon_discount_cents: Amount | None = None


def store_key():
    return merchant.current.get().id or "default"


def stores():
    with merchant.database(merchant.account_path()) as db:
        return [merchant.Store()] + [merchant.Store(r[0], r[1]) for r in db.execute(
            "SELECT store_id,name FROM accounts WHERE store_id<>'' ORDER BY store_id")]


@contextmanager
def readonly(store):
    with closing(sqlite3.connect(store.db_path.resolve().as_uri() + "?mode=ro", uri=True, timeout=15)) as db:
        db.row_factory = sqlite3.Row
        db.execute("BEGIN")
        yield db


def missing_resource(table, key, value):
    # The path may name the caller's own store while the resource ID belongs to another.
    if merchant.current.get().agent:
        for store in stores():
            if store.id != merchant.current.get().id:
                with readonly(store) as db:
                    if db.execute(f"SELECT 1 FROM {table} WHERE {key}=?", (value,)).fetchone():
                        fail(403, "FORBIDDEN_CROSS_STORE", "此账号无权管理该店铺")
    raise HTTPException(404, "记录不存在")


def detail(db, number):
    result = dict(db.execute("SELECT * FROM orders WHERE order_no=?", (number,)).fetchone())
    for key in ("legacy_device_hash", "request_payload_hash", "customer_id"):
        result.pop(key)
    result["address_snapshot"] = json.loads(result.pop("address_snapshot_json"))
    result["logistics_events"] = json.loads(result.pop("logistics_events_json"))
    eligible = result['status'] == 'COMPLETED' and not review_expired(result)
    items = db.execute('''SELECT i.*,i.id order_item_id,coalesce(r.id,'') review_id FROM order_items i
                          LEFT JOIN product_reviews r ON r.order_no=i.order_no AND r.order_item_id=i.id
                          WHERE i.order_no=? ORDER BY i.id''', (number,))
    result['items'] = [dict(r, can_review=eligible and not r['review_id']) for r in items]
    result["status_logs"] = [dict(r) for r in db.execute(
        "SELECT * FROM order_status_logs WHERE order_no=? ORDER BY id", (number,))]
    add_progress(db, result)
    return result


def duplicate_payment(db, number):
    row = db.execute("""SELECT p.txn_id,p.provider_trade_no,p.status,p.paid_cents,r.refund_id,
                        r.status refund_status,r.provider_refund_no,r.refunded_at
                        FROM payment_transactions p JOIN refund_transactions r ON r.payment_txn_id=p.txn_id
                        WHERE p.order_no=? AND r.trigger_source='SYSTEM_DUPLICATE_PAYMENT'
                        ORDER BY p.status,p.rowid DESC LIMIT 1""", (number,)).fetchone()
    return dict(row) if row else None


def add_progress(db, result):
    number = result["order_no"]
    sale = db.execute("""SELECT after_sale_no,type,status,merchant_reject_reason,refund_cents FROM after_sales
                         WHERE order_no=? ORDER BY created_at DESC,rowid DESC LIMIT 1""", (number,)).fetchone()
    late = db.execute("""SELECT status,paid_cents FROM payment_transactions WHERE order_no=?
                         AND status LIKE 'LATE_PAID_%' ORDER BY status,rowid DESC LIMIT 1""", (number,)).fetchone()
    result["after_sale"] = dict(sale) if sale else None
    result["late_payment"] = dict(late) if late else None
    result["duplicate_payment"] = duplicate_payment(db, number)


def audit(db, number, previous, status, actor, user, reason, stamp):
    db.execute("""INSERT INTO order_status_logs(order_no,from_status,to_status,operator_type,
                  operator_id,reason,created_at) VALUES(?,?,?,?,?,?,?)""",
               (number, previous, status, actor, user, reason, stamp))


def price_items(db, items, check_expected=True):
    lines, changed = [], []
    total = 0
    for item in items:
        code = item.product_code
        product = catalog.require_product(db, code)
        if product['status'] != 'ACTIVE':
            fail(409, 'PRODUCT_UNAVAILABLE', '商品已下架', product_code=code, sku_id=item.sku_id)
        sku = db.execute("SELECT * FROM product_skus WHERE product_code=? AND sku_id=? AND status='ACTIVE'",
                         (code, item.sku_id)).fetchone()
        if not sku:
            fail(409, 'SKU_UNAVAILABLE', '该规格已失效', product_code=code, sku_id=item.sku_id)
        price = sku['price_cents']
        if check_expected and item.expected_unit_price_cents != price:
            changed.append(dict(product_code=code, sku_id=item.sku_id, expected_price_cents=item.expected_unit_price_cents,
                                current_price_cents=price))
        total += price * item.qty
        lines.append((code, product['name'], product['primary_image_url'], price, item.qty, price * item.qty,
                      item.sku_id, sku['spec_name'], sku['image_url'] or product['primary_image_url']))
    if changed:
        fail(409, 'PRICE_CHANGED', '商品价格已更新，请重新确认后再提交', changed_items=changed, **changed[0])
    if total > 2**63 - 1:
        fail(422, "INVALID_ORDER_ITEMS", "订单金额超出范围")
    return total, lines


def coupon_issue(coupon, total, stamp):
    if not coupon or coupon['status'] == 'USED':
        return 'COUPON_NOT_AVAILABLE', '优惠券不可用'
    if coupon['status'] == 'EXPIRED' or coupon['valid_until'] <= stamp:
        return 'COUPON_EXPIRED', '优惠券已过期'
    if coupon['valid_from'] > stamp:
        return 'COUPON_NOT_AVAILABLE', '尚未到生效时间'
    gap = coupon['min_spend_cents'] - total
    if gap > 0:
        return 'COUPON_THRESHOLD_NOT_MET', f'还差 ¥{gap // 100}.{gap % 100:02d} 可用'


def redeem(db, user, body, total, number, stamp):
    discount, template, name = 0, '', ''
    if body.user_coupon_id:
        key = (body.user_coupon_id, store_key(), user)
        coupon = db.execute('SELECT * FROM user_coupons WHERE id=? AND store_id=? AND customer_id=?', key).fetchone()
        issue = coupon_issue(coupon, total, stamp)
        if issue:
            fail(409, *issue)
        discount, template, name = coupon['discount_cents'], coupon['template_id'], coupon['coupon_name']
        if not db.execute('''UPDATE user_coupons SET status='USED',used_order_no=?,used_at=?,updated_at=?
                             WHERE id=? AND store_id=? AND customer_id=? AND status='AVAILABLE' ''',
                          (number, stamp, stamp, *key)).rowcount:
            fail(409, 'COUPON_NOT_AVAILABLE', '优惠券不可用')
    if total - discount < 1:
        fail(409, 'COUPON_NOT_AVAILABLE', '实付金额不能低于一分')
    if body.expected_coupon_discount_cents is not None and body.expected_coupon_discount_cents != discount:
        fail(409, 'COUPON_DISCOUNT_CHANGED', '优惠金额已变更，请重新确认')
    return body.user_coupon_id or '', template, name, discount


def return_coupon(db, number, stamp):
    db.execute('''UPDATE user_coupons SET status=CASE WHEN valid_until>? THEN 'AVAILABLE' ELSE 'EXPIRED' END,
                  used_order_no='',used_at=NULL,updated_at=?
                  WHERE used_order_no!='' AND used_order_no=? AND store_id=? AND status='USED' ''',
               (stamp, stamp, number, store_key()))


@router.post("/mall/orders", status_code=201)
@router.post(STORE + "/orders", status_code=201)
def checkout(user: User, body: Checkout, response: Response, store_id: str = "default"):
    store = merchant.current.get()
    with merchant.database() as db:
        if store.id:
            db.execute("ATTACH DATABASE ? AS accounts_db", (str(merchant.account_path()),))
        db.execute("BEGIN IMMEDIATE")
        row = db.execute("""SELECT order_no,request_payload_hash FROM orders
                            WHERE store_id=? AND customer_id=? AND client_request_id=?""",
                         (store_key(), user, body.client_request_id)).fetchone()
        previous = {}
        if row:
            for old in db.execute('SELECT product_code,sku_id FROM order_items WHERE order_no=?', (row['order_no'],)):
                previous.setdefault(old['product_code'], []).append(old['sku_id'])
        for item in body.items:
            if not item.sku_id:
                saved = previous.get(item.product_code, [])
                item.sku_id = saved[0] if len(saved) == 1 else catalog.default_id(db, item.product_code)
        items = sorted(body.items, key=lambda item: (item.product_code, item.sku_id or ''))
        if len({item.sku_id or item.product_code for item in items}) != len(items):
            fail(422, 'INVALID_ORDER_ITEMS', '同一规格不能重复提交')
        payload = {'address_id': body.address_id, 'items': [item.model_dump(exclude={'sku_id'} if item.sku_id == '' else set())
                                                            for item in items]}
        # Omitted coupon fields must preserve pre-v6 request hashes.
        payload.update(body.model_dump(include={'user_coupon_id', 'expected_coupon_discount_cents'}, exclude_none=True))
        digest = merchant.session_digest(json.dumps(payload, sort_keys=True, separators=(',', ':'))).hex()
        if row:
            if digest != row['request_payload_hash']:
                fail(409, 'DUPLICATE_REQUEST_CONFLICT', '订单信息已变更，请重新提交')
            response.status_code = 200
            expire(db, user, row['order_no'])
            return {**detail(db, row['order_no']), 'idempotent_replay': True}
        address = owned_address(db, user, body.address_id, checkout=True)
        snapshot = json.dumps({k: address[k] for k in ADDRESS_FIELDS}, ensure_ascii=False)
        total, lines = price_items(db, items)
        created = datetime.now(timezone.utc)
        stamp = created.isoformat()
        deadline = (created + timedelta(minutes=30)).isoformat()
        number = created.strftime("SY%Y%m%d%H%M%S") + f"{secrets.randbelow(10**10):010d}"
        coupon_id, template, name, discount = redeem(db, user, body, total, number, stamp)
        for item in items:
            if not db.execute("""UPDATE product_skus SET stock_qty=stock_qty-?,updated_at=?,version=version+1
                                 WHERE sku_id=? AND status='ACTIVE' AND stock_qty>=?""",
                              (item.qty, stamp, item.sku_id, item.qty)).rowcount:
                stock = db.execute('SELECT stock_qty FROM product_skus WHERE sku_id=?', (item.sku_id,)).fetchone()[0]
                fail(409, 'INSUFFICIENT_STOCK', '库存不足', product_code=item.product_code,
                     sku_id=item.sku_id, available_stock=stock)
            catalog.aggregate(db, item.product_code, False)
            db.execute('DELETE FROM cart_items WHERE store_id=? AND customer_id=? AND sku_id=? AND selected=1',
                       (store_key(), user, item.sku_id))
        db.execute("""INSERT INTO orders(order_no,store_id,customer_id,client_request_id,request_payload_hash,
                      status,subtotal_cents,payable_cents,address_snapshot_json,payment_deadline_at,created_at,updated_at,
                      user_coupon_id,coupon_template_id,coupon_name_snapshot,coupon_discount_cents)
                      VALUES(?,?,?,?,?,'PENDING_PAYMENT',?,?,?,?,?,?,?,?,?,?)""",
                   (number, store_key(), user, body.client_request_id, digest, total, total - discount, snapshot, deadline, stamp, stamp,
                    coupon_id, template, name, discount))
        db.executemany("""INSERT INTO order_items(order_no,product_code,product_name_snapshot,product_image_snapshot,
                          unit_price_cents_snapshot,qty,line_total_cents,sku_id,sku_name_snapshot,sku_image_snapshot)
                          VALUES(?,?,?,?,?,?,?,?,?,?)""",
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
    restore_inventory(db, number, stamp)
    return_coupon(db, number, stamp)
    db.execute("UPDATE payment_intents SET status=?,updated_at=? WHERE order_no=? AND status='CREATED'",
               ("EXPIRED" if timeout else "CANCELED", stamp, number))
    audit(db, number, "PENDING_PAYMENT", "CANCELED", "SYSTEM" if timeout else "CUSTOMER",
          "system" if timeout else user, reason, stamp)


def restore_inventory(db, number, stamp):
    if not db.execute("UPDATE orders SET inventory_restored=1 WHERE order_no=? AND inventory_restored=0",
                      (number,)).rowcount:
        return
    for item in db.execute('SELECT product_code,sku_id,qty FROM order_items WHERE order_no=?', (number,)):
        sku_id = item['sku_id'] or catalog.default_id(db, item['product_code'])
        if not db.execute("""UPDATE product_skus SET stock_qty=stock_qty+?,updated_at=?,version=version+1
                             WHERE sku_id=? AND product_code=?""", (item['qty'], stamp, sku_id, item['product_code'])).rowcount:
            fail(409, 'PRODUCT_UNAVAILABLE', '无法回补库存')
        catalog.aggregate(db, item['product_code'], False)


def sales(db, number, direction):
    db.execute("""UPDATE products SET sold_count=max(0,sold_count+?*sales.qty) FROM
                  (SELECT product_code,sum(qty) qty FROM order_items WHERE order_no=? GROUP BY product_code) sales
                  WHERE products.code=sales.product_code""", (direction, number))


def deadline(stamp, setting):
    return (datetime.fromisoformat(stamp) + timedelta(days=int(os.getenv(setting, "7")))).isoformat()


def shipment_event(db, number, status, description, actor, user, stamp):
    db.execute("""INSERT INTO order_shipment_events(order_no,logistics_company,logistics_no,event_status,
                  description,operator_type,operator_id,occurred_at,created_at)
                  SELECT order_no,logistics_company,logistics_no,?,?,?,?,?,? FROM orders WHERE order_no=?""",
               (status, description, actor, user, stamp, stamp, number))
    db.execute("""UPDATE orders SET logistics_events_json=json_insert(logistics_events_json,'$[#]',?)
                  WHERE order_no=?""", (description, number))


def complete(db, number, user=None):
    stamp = now()
    actor = "CUSTOMER" if user else "SYSTEM"
    db.execute("""UPDATE orders SET status='COMPLETED',logistics_status='DELIVERED',completed_at=?,
                  after_sale_deadline_at=?,updated_at=? WHERE order_no=?""",
               (stamp, deadline(stamp, "RAG_AFTER_SALE_WINDOW_DAYS"), stamp, number))
    shipment_event(db, number, "DELIVERED", "顾客已确认收货" if user else "系统自动确认收货",
                   actor, user or "system", stamp)
    audit(db, number, "SHIPPED", "COMPLETED", actor, user or "system",
          "CONFIRM_RECEIPT" if user else "AUTO_CONFIRM_RECEIPT", stamp)


def expire(db, user, number=None):
    rows = []
    stamp = now()
    for state, deadline in (("PENDING_PAYMENT", "payment_deadline_at"), ("SHIPPED", "auto_confirm_deadline_at")):
        query = f"SELECT order_no,customer_id,status FROM orders WHERE status='{state}' AND {deadline}<=?"
        if number:
            query += " AND order_no=?"
        if user:
            query += " AND customer_id=?"
        rows.extend(db.execute(query, tuple(value for value in (stamp, number, user) if value)))
    for row in rows:
        if row["status"] == "SHIPPED":
            complete(db, row["order_no"])
        else:
            cancel_pending(db, row["order_no"], row["customer_id"], "PAYMENT_TIMEOUT", True)
    return bool(rows)


def payment_conflict():
    logging.warning("PAYMENT_CALLBACK_CONFLICT: payment ownership or identifier mismatch")
    fail(409, "PAYMENT_CALLBACK_CONFLICT", "支付回调与已有交易冲突")


@contextmanager
def payment_database(store=None):
    store = store or merchant.current.get()
    try:
        with merchant.database(store.db_path) as db:
            if store.id:
                if db.execute("SELECT 1 FROM sqlite_master WHERE name='payment_ownership'").fetchone():
                    payment_conflict()
                db.execute("ATTACH DATABASE ? AS accounts_db", (str(merchant.account_path()),))
            yield db
    except payment_ownership.Conflict:
        payment_conflict()


@contextmanager
def locked_order(number, user=None, payment=False):
    with payment_database() if payment else merchant.database() as db:
        db.execute("BEGIN IMMEDIATE")
        if user:
            check_order(db, number, user)
        if expire(db, user, number):
            # A rejected action must not roll back an already due timeout.
            db.commit()
            db.execute("BEGIN IMMEDIATE")
        row = db.execute("SELECT * FROM orders WHERE order_no=?", (number,)).fetchone()
        if not row:
            missing_resource("orders", "order_no", number)
        yield db, row


def check_order(db, number, user):
    row = db.execute("SELECT customer_id FROM orders WHERE store_id=? AND order_no=?", (store_key(), number)).fetchone()
    if not row:
        raise HTTPException(404, "订单不存在")
    if row["customer_id"] != user:
        fail(403, "FORBIDDEN_CROSS_USER", "无权操作此订单")


@router.get(STORE + "/orders")
def orders(store_id: str, user: User, status: Status | None = None, page: Page = Depends()):
    return list_orders(user, status, page)


def merchant_orders(store_id: str, status: Status | None = None, page: Page = Depends()):
    return list_orders(None, status, page)


def list_orders(user, status, page):
    with merchant.database() as db:
        db.execute("BEGIN IMMEDIATE")
        expire(db, user)
        result = page.select(db, """SELECT order_no,store_id,status,currency,subtotal_cents,shipping_cents,
                           payable_cents,payment_deadline_at,created_at,canceled_reason,legacy_status,
                           paid_amount_cents,refunded_amount_cents,auto_confirm_deadline_at,after_sale_deadline_at,
                           paid_at,shipped_at,completed_at,refunded_at,payment_exception_flag,logistics_status,
                           (SELECT group_concat(product_name_snapshot || ' × ' || qty,'、') FROM order_items i
                            WHERE i.order_no=orders.order_no) AS name FROM orders WHERE store_id=?"""
                           + (" AND customer_id=?" if user else "") + (" AND status=?" if status else ""),
                           tuple(value for value in (store_key(), user, status) if value), "created_at DESC,order_no DESC")
        for row in result["items"]:
            add_progress(db, row)
        return result


@router.get(STORE + "/orders/{order_no}")
def order(store_id: str, user: User, order_no: str):
    with merchant.database() as db:
        db.execute("BEGIN IMMEDIATE")
        check_order(db, order_no, user)
        expire(db, user, order_no)
        result = detail(db, order_no)
    return with_tracks(result)


def merchant_order(store_id: str, order_no: str):
    with locked_order(order_no) as (db, row):
        result = detail(db, order_no)
    return with_tracks(result)


def with_tracks(result):
    if result["logistics_no"]:
        result.update(tracks(result))
    return result


class Cancel(BaseModel):
    reason: str = Field("CUSTOMER_CANCEL", max_length=200)


@router.post(STORE + "/orders/{order_no}/cancel")
def cancel(store_id: str, user: User, order_no: str, body: Cancel | None = None):
    with locked_order(order_no, user) as (db, _):
        cancel_pending(db, order_no, user, body.reason if body else "CUSTOMER_CANCEL")
        return detail(db, order_no)


@router.get("/mall")
def mall(user: str | None = Depends(optional_customer)):
    store = merchant.current.get()
    with merchant.database() as db:
        category_rows = categories(db)
        catalog = [{**product_data(db, r), "id": r["code"], "cents": r["price_cents"],
                    "specs": store.catalog.get(r["code"], {}).get("specs", {})}
                   for r in db.execute("SELECT * FROM products WHERE status='ACTIVE' ORDER BY code")]
    history = orders(store.id, user, None, Page())["items"] if user else []
    return {"id": store.id, "name": store.name, "products": catalog, "categories": category_rows,
            "orders": [{**o, "number": o["order_no"], "total": o["payable_cents"], "created": o["created_at"]}
                       for o in history]}


class Shipment(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    logistics_company: str
    logistics_no: str
    note: str = Field("", max_length=200)


class Logistics(Shipment):
    logistics_status: Literal["PENDING_SHIP", "IN_TRANSIT", "DELIVERED"]
    event_description: str = Field("", max_length=200)


def validate_tracking(company, tracking):
    logistics_provider().validate_waybill(company, tracking)


def require_state(row, *allowed):
    if row["status"] == "AFTER_SALE_OPEN":
        fail(409, "ORDER_IN_AFTER_SALE", "订单售后处理中")
    if row["status"] not in allowed:
        fail(409, "INVALID_STATUS_TRANSITION", "订单当前状态无法执行此操作")


def ship(store_id: str, order_no: str, body: Shipment):
    return save_logistics(order_no, body, ship_now=True)


def update_logistics(store_id: str, order_no: str, body: Logistics):
    return save_logistics(order_no, body)


def save_logistics(order_no, body, ship_now=False, legacy_events=None):
    with locked_order(order_no) as (db, row):
        if row["status"] in ("PENDING_PAYMENT", "CANCELED"):
            fail(409, "ORDER_NOT_PAID", "未支付订单不能发货")
        require_state(row, "PAID", "SHIPPED")
        stamp = now()
        if legacy_events and row["status"] == "PAID" and body.logistics_status == "IN_TRANSIT":
            ship_now = True
        if ship_now:
            require_state(row, "PAID")
            status = "IN_TRANSIT"
            description = f"商家已发货，交付{body.logistics_company}揽收"
            db.execute("""UPDATE orders SET status='SHIPPED',shipped_at=?,auto_confirm_deadline_at=?
                          WHERE order_no=?""", (stamp, deadline(stamp, "RAG_AUTO_CONFIRM_RECEIPT_DAYS"), order_no))
            audit(db, order_no, "PAID", "SHIPPED", "MERCHANT", store_key(), body.note, stamp)
        else:
            status = body.logistics_status
            if (row["status"] == "PAID") != (status == "PENDING_SHIP"):
                fail(409, "INVALID_STATUS_TRANSITION", "请先发货，发货后不能改回备货")
            description = body.event_description or {"PENDING_SHIP": "商家备货中", "IN_TRANSIT": "运输中",
                                                      "DELIVERED": "已送达"}[status]
        validate_tracking(body.logistics_company, body.logistics_no)
        db.execute("""UPDATE orders SET logistics_company=?,logistics_no=?,logistics_status=?,updated_at=?
                      WHERE order_no=?""", (body.logistics_company, body.logistics_no, status, stamp, order_no))
        shipment_event(db, order_no, status, description, "MERCHANT", store_key(), stamp)
        if legacy_events:
            db.execute("UPDATE orders SET logistics_events_json=? WHERE order_no=?", (json.dumps(legacy_events), order_no))
        return detail(db, order_no)


@router.get(STORE + "/orders/{order_no}/logistics")
def logistics(store_id: str, order_no: str, user: User):
    with locked_order(order_no, user) as (db, row):
        result = {k: row[k] for k in ("order_no", "status", "logistics_company", "logistics_no",
                                      "logistics_status", "shipped_at", "auto_confirm_deadline_at")}
    return result | tracks(result, json.loads(row["address_snapshot_json"]))


def tracks(result, address=None):
    with merchant.database() as db:
        events = [dict(row) for row in db.execute("""SELECT * FROM order_shipment_events
                      WHERE order_no=? ORDER BY occurred_at DESC,id DESC""", (result["order_no"],))]
    try:
        phone = (address or result.get("address_snapshot") or {}).get("recipient_phone") or ""
        tracking_no = result["logistics_no"]
        tracking = logistics_provider().query_tracks(result["logistics_company"], tracking_no, events,
                                                     phone, store_key(), result["order_no"])
        for i, event in enumerate(tracking["events"]):
            if event.get("source") == "KUAIDI100":
                tracking["events"][i] = dict(event, description=mask_tracking_text(event["description"], tracking_no))
        return tracking
    except Exception:
        return fallback(events)


@router.post(STORE + "/orders/{order_no}/confirm-receipt")
def confirm_receipt(store_id: str, order_no: str, user: User):
    with locked_order(order_no, user) as (db, row):
        require_state(row, "SHIPPED")
        complete(db, order_no, user)
        return detail(db, order_no)
