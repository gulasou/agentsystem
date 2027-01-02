"""Customer carts scoped to the resolved store and authenticated account."""
from contextlib import contextmanager
import json
from typing import Annotated

from fastapi import APIRouter
from pydantic import BaseModel, ConfigDict, Field

import catalog
import merchant
from commerce import STORE, store_key
from customer import User, fail
from migration import now

router = APIRouter(prefix=STORE + '/cart')
Qty = Annotated[int, Field(ge=1, le=99)]


class CartBody(BaseModel):
    model_config = ConfigDict(extra='forbid', strict=True)


class Change(CartBody):
    qty: Qty | None = None
    delta: int | None = None
    selected: bool | None = None


class Selection(CartBody):
    selected: bool
    sku_ids: list[str] | None = None


class LocalItem(CartBody):
    product_code: str
    sku_id: str | None = None
    qty: Qty
    selected: bool = True


class Merge(CartBody):
    items: list[LocalItem] = Field(max_length=100)
    merge_request_id: str | None = Field(None, min_length=1, max_length=128, pattern=r'^\S+$')


@contextmanager
def write():
    with merchant.database() as db:
        db.execute('BEGIN IMMEDIATE')
        yield db


JOIN = """SELECT cart.product_code,cart.sku_id,cart.qty,cart.selected,product.name product_name,
          product.status product_status,sku.status sku_status,sku.spec_name sku_name,sku.price_cents unit_price_cents,
          coalesce(nullif(sku.image_url,''),product.primary_image_url) image_url,coalesce(sku.stock_qty,0) stock_qty
          FROM cart_items cart LEFT JOIN products product ON product.code=cart.product_code
          LEFT JOIN product_skus sku ON sku.sku_id=cart.sku_id AND sku.product_code=cart.product_code AND sku.retired=0
          WHERE cart.store_id=? AND cart.customer_id=? ORDER BY cart.updated_at DESC,cart.id DESC"""


def invalid(row):
    if not row['sku_status']:
        return 'SKU_DELETED'
    if row['product_status'] != 'ACTIVE':
        return 'PRODUCT_OFF_SHELF'
    if row['sku_status'] != 'ACTIVE':
        return 'SKU_OFF_SHELF'
    if not row['stock_qty']:
        return 'OUT_OF_STOCK'


def contents(db, user):
    valid, stale = [], []
    for row in db.execute(JOIN, (store_key(), user)):
        reason = invalid(row)
        exceeds = row['qty'] > row['stock_qty']
        entry = dict(row) | dict(selected=not reason and bool(row['selected']), invalid_reason=reason,
                                 available_stock=row['stock_qty'], qty_exceeds_stock=exceeds, stock_clamped=exceeds,
                                 line_total_cents=(row['unit_price_cents'] or 0) * row['qty'])
        (stale if reason else valid).append(entry)
    selected = [row for row in valid if row['selected']]
    return dict(store_id=store_key(), valid_items=valid, invalid_items=stale, has_invalid_items=bool(stale),
                selected_count=len(selected), selected_qty=sum(row['qty'] for row in selected),
                selected_subtotal_cents=sum(row['line_total_cents'] for row in selected),
                total_qty=sum(row['qty'] for row in valid + stale))


def lookup(db, user, sku_id):
    return db.execute("""SELECT sku.*,sku.status sku_status,product.status product_status,cart.qty,cart.selected
                         FROM product_skus sku JOIN products product ON product.code=sku.product_code
                         LEFT JOIN cart_items cart ON cart.sku_id=sku.sku_id AND cart.store_id=? AND cart.customer_id=?
                         WHERE sku.sku_id=? AND sku.retired=0""", (store_key(), user, sku_id)).fetchone()


def save(db, user, row, qty, selected):
    stamp = now()
    db.execute("""INSERT INTO cart_items(store_id,customer_id,product_code,sku_id,qty,selected,created_at,updated_at)
                  VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(store_id,customer_id,sku_id) DO UPDATE SET
                  qty=excluded.qty,selected=excluded.selected,updated_at=excluded.updated_at""",
               (store_key(), user, row['product_code'], row['sku_id'], qty, selected, stamp, stamp))


@router.get('')
def get_cart(store_id: str, user: User):
    with merchant.database() as db:
        return contents(db, user)


@router.put('/items/{sku_id}')
def update(store_id: str, user: User, sku_id: str, body: Change):
    if (body.qty is None) == (body.delta is None):
        fail(422, 'CART_ITEM_INVALID', '请填写数量或增减量其中一项')
    with write() as db:
        row = lookup(db, user, sku_id)
        if not row or invalid(row) in ('PRODUCT_OFF_SHELF', 'SKU_OFF_SHELF'):
            fail(409, 'CART_ITEM_INVALID', '该规格不可购买', sku_id=sku_id)
        qty = body.qty or (row['qty'] or 0) + body.delta
        if qty > row['stock_qty']:
            fail(409, 'INSUFFICIENT_STOCK', '库存不足', sku_id=sku_id, available_stock=row['stock_qty'])
        if not 1 <= qty <= 99:
            fail(422, 'CART_ITEM_INVALID', '每种规格限购 1 至 99 件')
        save(db, user, row, qty, body.selected if body.selected is not None else row['selected'] != 0)
        return contents(db, user)


@router.patch('/selection')
def select(store_id: str, user: User, body: Selection):
    with write() as db:
        chosen = set(body.sku_ids) if body.sku_ids is not None else None
        db.executemany('UPDATE cart_items SET selected=?,updated_at=? WHERE store_id=? AND customer_id=? AND sku_id=?',
                       [(body.selected, now(), store_key(), user, row['sku_id']) for row in contents(db, user)['valid_items']
                        if chosen is None or row['sku_id'] in chosen])
        return contents(db, user)


REMOVE = 'DELETE FROM cart_items WHERE store_id=? AND customer_id=? AND sku_id=?'


@router.delete('/items/{sku_id}')
def remove(store_id: str, user: User, sku_id: str):
    with write() as db:
        db.execute(REMOVE, (store_key(), user, sku_id))
        return contents(db, user)


@router.delete('/invalid')
def clear_invalid(store_id: str, user: User):
    with write() as db:
        stale = contents(db, user)['invalid_items']
        db.executemany(REMOVE, [(store_key(), user, row['sku_id']) for row in stale])
        return dict(removed_count=len(stale), cart=contents(db, user))


@router.post('/merge')
def merge(store_id: str, user: User, body: Merge):
    warnings = []
    merged = 0
    with write() as db:
        if body.merge_request_id:
            key = (store_key(), user, body.merge_request_id)
            digest = merchant.session_digest(body.model_dump_json(include={'items'})).hex()
            prior = db.execute('''SELECT payload_hash,response_json FROM cart_merge_logs
                                  WHERE store_id=? AND customer_id=? AND merge_request_id=?''', key).fetchone()
            if prior:
                if prior['payload_hash'] != digest:
                    fail(409, 'DUPLICATE_REQUEST_CONFLICT', '合并内容已变更，请重新提交')
                return dict(**json.loads(prior['response_json']), cart=contents(db, user), idempotent_replay=True)
        for item in body.items:
            sku_id = item.sku_id or catalog.default_id(db, item.product_code)
            row = lookup(db, user, sku_id)
            requested, qty, reason, name = item.qty, 0, 'SKU_DELETED', ''
            if row and row['product_code'] == item.product_code:
                name = row['spec_name']
                reason = invalid(row)
                requested += row['qty'] or 0
                qty = min(requested, 99)
                if not reason:
                    qty = min(qty, row['stock_qty'])
                    if qty < requested:
                        reason = 'CLAMPED_TO_STOCK' if row['stock_qty'] <= 99 else 'CLAMPED_TO_LIMIT'
                save(db, user, row, qty, not invalid(row) and (item.selected or bool(row['selected'])))
                merged += 1
            if reason:
                warnings.append(dict(product_code=item.product_code, sku_id=sku_id, sku_name=name, reason=reason,
                                     requested_qty=requested, final_qty=qty))
        result = dict(merged_count=merged, warnings=warnings)
        if body.merge_request_id:
            db.execute('''INSERT INTO cart_merge_logs(store_id,customer_id,merge_request_id,payload_hash,response_json,created_at)
                          VALUES(?,?,?,?,?,?)''', (*key, digest, json.dumps(result), now()))
        return dict(**result, cart=contents(db, user), idempotent_replay=False)
