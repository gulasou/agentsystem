"""Persistent product favorites scoped to one customer and store."""
from fastapi import APIRouter, Depends

import catalog
from cart import write
from commerce import STORE, store_key
from customer import Page, User, fail
import merchant
from migration import now

router = APIRouter(prefix=STORE + '/favorites')
OWNER = 'store_id=? AND customer_id=?'
UNAVAILABLE = "NOT EXISTS(SELECT 1 FROM products WHERE code=product_code AND status='ACTIVE')"


@router.get('')
def favorites(store_id: str, user: User, page: Page = Depends()):
    with merchant.database() as db:
        db.execute('BEGIN')
        key = (store_key(), user)
        result = page.select(db, """SELECT f.product_code,p.name,p.category,p.primary_image_url,p.stock_qty,p.status,
                             f.created_at favorited_at FROM customer_favorites f JOIN products p ON p.code=f.product_code
                             WHERE f.store_id=? AND f.customer_id=?""", key, 'f.created_at DESC,f.id DESC')
        for row in result['items']:
            row.update(catalog.summary(db, row['product_code']), is_sold_out=row['stock_qty'] == 0,
                       is_available=row['status'] == 'ACTIVE')
        result['unavailable_count'] = db.execute(
            f'SELECT count(*) FROM customer_favorites WHERE {OWNER} AND {UNAVAILABLE}', key).fetchone()[0]
        return result


@router.delete('/unavailable')
def clear_unavailable(store_id: str, user: User):
    with write() as db:
        removed = db.execute(f'DELETE FROM customer_favorites WHERE {OWNER} AND {UNAVAILABLE}', (store_key(), user))
        return dict(removed_count=removed.rowcount)


@router.put('/{code}')
def favorite(store_id: str, code: str, user: User):
    with write() as db:
        product = catalog.require_product(db, code)
        key = (store_key(), user, code)
        old = db.execute(f'SELECT created_at FROM customer_favorites WHERE {OWNER} AND product_code=?', key).fetchone()
        stamp = old[0] if old else now()
        if not old:
            if product['status'] != 'ACTIVE':
                fail(409, 'PRODUCT_UNAVAILABLE', '商品已下架')
            db.execute('INSERT INTO customer_favorites(store_id,customer_id,product_code,created_at) VALUES(?,?,?,?)',
                       (*key, stamp))
        return dict(product_code=code, is_favorited=True, favorited_at=stamp)


@router.delete('/{code}')
def unfavorite(store_id: str, code: str, user: User):
    with write() as db:
        db.execute(f'DELETE FROM customer_favorites WHERE {OWNER} AND product_code=?', (store_key(), user, code))
        return dict(product_code=code, is_favorited=False)
