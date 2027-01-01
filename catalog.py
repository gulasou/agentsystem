"""Store-local SKU administration and product projections."""
import json
import secrets
from typing import Annotated, Literal
from urllib.parse import urlsplit

from fastapi import APIRouter, HTTPException
from pydantic import BaseModel, BeforeValidator, ConfigDict, Field, StringConstraints

import merchant
from customer import fail
from migration import now

admin = APIRouter()
PRODUCT = "/stores/{store_id}/products/{code}"
Amount = Annotated[int, Field(strict=True, ge=0, le=2**63 - 1)]


def image_path(value):
    if not isinstance(value, str) or not value or any(ord(char) < 32 or ord(char) == 127 for char in value):
        raise ValueError("图片路径为空或含控制字符")
    parts = urlsplit(value)
    if (value.startswith("//") or "\\" in value or any(c.isspace() for c in value)
            or (parts.scheme and (parts.scheme != "https" or not parts.hostname or parts.username))):
        raise ValueError("仅支持相对图片路径或 HTTPS")
    return value


Image = Annotated[str, Field(max_length=2048), BeforeValidator(image_path)]


Attribute = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=60)]


class Sku(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    spec_name: Attribute
    spec_attrs: dict[Attribute, Attribute] = Field(default_factory=dict, max_length=2)
    price_cents: Amount
    stock_qty: Amount
    status: Literal["ACTIVE", "OFF_SHELF"] = "ACTIVE"
    image_url: Literal[""] | Image = ""
    is_default: bool = False
    sort_order: int = Field(0, ge=-2**31, lt=2**31)


class ProductSku(Sku):
    sku_id: str | None = None
    version: int | None = None


def require_product(db, code):
    row = db.execute("SELECT * FROM products WHERE code=?", (code,)).fetchone()
    if not row:
        raise HTTPException(404, "商品不存在")
    return row


def sku_data(row):
    result = dict(row)
    result.pop("retired")
    result["spec_attrs"] = json.loads(result.pop("spec_attrs_json"))
    result["is_default"] = bool(result["is_default"])
    result["is_sold_out"] = not result["stock_qty"]
    return result


def skus(db, code, active=False):
    condition = " AND status='ACTIVE'" if active else ""
    return [sku_data(row) for row in db.execute("SELECT * FROM product_skus WHERE product_code=? AND retired=0" +
            condition + " ORDER BY is_default DESC,sort_order,status,sku_id", (code,))]


def default_id(db, code):
    row = db.execute("SELECT sku_id FROM product_skus WHERE product_code=? AND is_default=1", (code,)).fetchone()
    return row[0] if row else None


def summary(db, code):
    row = db.execute("""SELECT count(*),min(price_cents),max(price_cents) FROM product_skus
                        WHERE product_code=? AND status='ACTIVE'""", (code,)).fetchone()
    minimum, maximum = row[1], row[2]
    if not row[0]:
        minimum, maximum = db.execute('SELECT min(price_cents),max(price_cents) FROM product_skus '
                                      'WHERE product_code=? AND retired=0', (code,)).fetchone()
    return dict(default_sku_id=default_id(db, code), has_multi_sku=row[0] > 1, skus_count=row[0],
                min_price_cents=minimum, max_price_cents=maximum)


def aggregate(db, code, metadata=True):
    rows = db.execute("SELECT price_cents,stock_qty,status FROM product_skus WHERE product_code=? AND retired=0",
                      (code,)).fetchall()
    active = [row for row in rows if row['status'] == 'ACTIVE']
    stock = sum(row['stock_qty'] for row in active)
    if stock >= 2**63:
        fail(422, 'SKU_UNAVAILABLE', '商品总库存超出范围')
    price = min(row['price_cents'] for row in active or rows)
    if metadata:
        db.execute("UPDATE products SET stock_qty=?,price_cents=?,updated_at=?,version=version+1 WHERE code=?",
                   (stock, price, now(), code))
    else:
        db.execute("UPDATE products SET stock_qty=? WHERE code=?", (stock, code))
    return price, stock


def save_sku(db, code, body, sku_id=None):
    stamp = now()
    current = default_id(db, code)
    if body.is_default and current != sku_id:
        db.execute("UPDATE product_skus SET is_default=0,updated_at=?,version=version+1 WHERE sku_id=?", (stamp, current))
    values = (body.spec_name, json.dumps(body.spec_attrs, ensure_ascii=False), body.price_cents, body.stock_qty,
              body.status, body.image_url, body.is_default or not current or current == sku_id, body.sort_order, stamp)
    if sku_id is not None:
        if not db.execute("""UPDATE product_skus SET spec_name=?,spec_attrs_json=?,price_cents=?,stock_qty=?,status=?,
                             image_url=?,is_default=?,sort_order=?,updated_at=?,version=version+1
                             WHERE sku_id=? AND product_code=? AND retired=0""", (*values, sku_id, code)).rowcount:
            raise HTTPException(404, '规格不存在')
    else:
        if db.execute('SELECT count(*) FROM product_skus WHERE product_code=? AND retired=0', (code,)).fetchone()[0] >= 20:
            fail(422, 'SKU_LIMIT_EXCEEDED', '每件商品最多 20 个规格')
        sku_id = 'sku_' + secrets.token_hex(8)
        db.execute("""INSERT INTO product_skus(spec_name,spec_attrs_json,price_cents,stock_qty,status,image_url,
                      is_default,sort_order,updated_at,sku_id,product_code,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""",
                   (*values, sku_id, code, stamp))
    return sku_id


def ensure_default(db, code):
    first = db.execute("""SELECT sku_id,is_default FROM product_skus WHERE product_code=? AND retired=0
                          ORDER BY status='ACTIVE' DESC,is_default DESC,sort_order,sku_id LIMIT 1""", (code,)).fetchone()
    if not first['is_default']:
        stamp = now()
        db.execute("""UPDATE product_skus SET is_default=0,version=version+1,updated_at=?
                      WHERE product_code=? AND is_default=1""", (stamp, code))
        db.execute('UPDATE product_skus SET is_default=1,version=version+1,updated_at=? WHERE sku_id=?',
                   (stamp, first['sku_id']))


def replace_skus(db, code, items):
    if len(items) > 20:
        fail(422, 'SKU_LIMIT_EXCEEDED', '每件商品最多 20 个规格')
    keep = [item.sku_id for item in items if item.sku_id is not None]
    if not items or len(set(keep)) != len(keep) or sum(item.is_default for item in items) > 1:
        fail(422, 'SKU_UNAVAILABLE', '请检查商品规格与默认项')
    current = {row['sku_id']: row for row in skus(db, code)}
    for item in items:
        if item.sku_id is None:
            continue
        row = current.get(item.sku_id)
        if item.version is not None:
            conflict = not row or item.version != row['version']
        else:
            conflict = row is not None and item.stock_qty != row['stock_qty']
        if conflict:
            fail(409, 'SKU_VERSION_CONFLICT', '规格或库存已变化，请刷新后重试', sku_id=item.sku_id)
    retired_ids = current.keys() - keep
    if (any(current[sku_id]['status'] == 'ACTIVE' for sku_id in retired_ids)
            and not any(item.status == 'ACTIVE' for item in items)):
        fail(409, 'CANNOT_DELETE_LAST_SKU', '商品至少保留 1 个在售规格')
    for sku_id in retired_ids:
        retire(db, sku_id)
    for item in items:
        save_sku(db, code, item, item.sku_id)
    ensure_default(db, code)


def retire(db, sku_id):
    db.execute("""UPDATE product_skus SET retired=1,is_default=0,status='OFF_SHELF',image_url='',
                  version=version+1,updated_at=? WHERE sku_id=?""", (now(), sku_id))


@admin.get(PRODUCT + '/skus')
def list_skus(store_id: str, code: str):
    with merchant.database() as db:
        row = require_product(db, code)
        return dict(skus=skus(db, code), category=row['category'], name=row['name'], status=row['status'])


def change_sku(code, body, sku_id=None):
    with merchant.database() as db:
        db.execute('BEGIN IMMEDIATE')
        require_product(db, code)
        old = db.execute('SELECT * FROM product_skus WHERE sku_id=? AND product_code=?', (sku_id, code)).fetchone()
        previous = sku_data(old) if old else {}
        sku_id = save_sku(db, code, body, sku_id)
        ensure_default(db, code)
        current = sku_data(db.execute('SELECT * FROM product_skus WHERE sku_id=?', (sku_id,)).fetchone())
        aggregate(db, code, any(previous.get(key) != current[key] for key in Sku.model_fields if key != 'stock_qty'))
        return dict(sku=current)


@admin.post(PRODUCT + '/skus', status_code=201)
def add_sku(store_id: str, code: str, body: Sku):
    return change_sku(code, body)


@admin.put(PRODUCT + '/skus/{sku_id}')
def edit_sku(store_id: str, code: str, sku_id: str, body: Sku):
    return change_sku(code, body, sku_id)


@admin.delete(PRODUCT + '/skus/{sku_id}')
def delete_sku(store_id: str, code: str, sku_id: str):
    with merchant.database() as db:
        db.execute('BEGIN IMMEDIATE')
        target = db.execute('SELECT status FROM product_skus WHERE product_code=? AND sku_id=? AND retired=0',
                            (code, sku_id)).fetchone()
        if not target:
            raise HTTPException(404, '规格不存在')
        other = db.execute("""SELECT status FROM product_skus WHERE product_code=? AND retired=0 AND sku_id<>?
                              ORDER BY status='ACTIVE' DESC,sort_order,sku_id LIMIT 1""", (code, sku_id)).fetchone()
        if target['status'] == 'ACTIVE' and (not other or other['status'] != 'ACTIVE'):
            fail(409, 'CANNOT_DELETE_LAST_SKU', '商品至少保留 1 个在售规格')
        if not other:
            fail(409, 'CANNOT_DELETE_LAST_SKU', '至少保留一个规格')
        retire(db, sku_id)
        ensure_default(db, code)
        aggregate(db, code)
        return dict(skus=skus(db, code))
