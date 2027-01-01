"""One review per completed order line, with a public projection and merchant moderation."""
import secrets
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, BeforeValidator, ConfigDict, Field

import catalog
from cart import write
from commerce import ADMIN, STORE, locked_order, review_expired, review_summary, store_key
from customer import Page, User, fail
import merchant
from migration import now
import production
from providers.logistics import mask_tracking_text

router = APIRouter(prefix=STORE)
admin = APIRouter(prefix=ADMIN + '/reviews')
Rating = Annotated[int, Field(ge=1, le=5)]


def clean(value, multiline=False):
    if not isinstance(value, str) or any((ord(c) < 32 or ord(c) == 127) and not (multiline and c == '\n') for c in value):
        raise ValueError('请去除控制字符')
    return value.strip()


class Review(BaseModel):
    model_config = ConfigDict(extra='forbid', strict=True)
    rating: Rating
    content: Annotated[str, Field(max_length=500), BeforeValidator(lambda v: clean(v, True))] = ''
    is_anonymous: bool = False
    image_ids: list[str] = Field(default_factory=list)


class Reply(BaseModel):
    model_config = ConfigDict(extra='forbid', strict=True)
    reply: Annotated[str, Field(min_length=1, max_length=500), BeforeValidator(clean)]


class Visibility(BaseModel):
    model_config = ConfigDict(extra='forbid', strict=True)
    visible: bool
    reason: Annotated[str, Field(max_length=120), BeforeValidator(clean)] = ''


def present(db, row, managed=False):
    data = {key: row[key] for key in ('id', 'product_code', 'sku_name_snapshot', 'rating', 'content',
                                     'merchant_reply', 'merchant_replied_at', 'created_at')}
    data['is_anonymous'] = bool(row['is_anonymous'])
    data['author_name'] = '匿名买家' if data['is_anonymous'] else row['author_name_snapshot']
    if managed:
        data.update({key: row[key] for key in ('order_no', 'order_item_id', 'status', 'hidden_reason', 'updated_at')})
    data['images'] = [dict(image) for image in db.execute(
        '''SELECT id,url,mime_type,size_bytes,width,height FROM review_images
           WHERE review_id=? AND store_id=? ORDER BY sort_order,id''', (row['id'], store_key()))]
    return data


def lookup(db, identifier):
    row = db.execute('SELECT * FROM product_reviews WHERE id=? AND store_id=?', (identifier, store_key())).fetchone()
    if not row:
        raise HTTPException(404, '评价不存在')
    return row


@router.post('/orders/{order_no}/items/{order_item_id}/review', status_code=201)
def submit(store_id: str, order_no: str, order_item_id: int, user: User, body: Review):
    if len(body.image_ids) > production.review_limit():
        fail(422, 'REVIEW_IMAGE_LIMIT_EXCEEDED', '晒单图数量超过上限')
    author = '匿名买家'
    if not body.is_anonymous:
        with merchant.database(merchant.account_path()) as accounts:
            nickname = accounts.execute('SELECT nickname FROM customers WHERE id=?', (user,)).fetchone()[0]
            author = mask_tracking_text(nickname, '')
    with locked_order(order_no, user) as (db, order):
        if order['status'] != 'COMPLETED':
            fail(409, 'ORDER_NOT_REVIEWABLE', '确认收货后才可发表评价')
        if review_expired(order):
            fail(409, 'REVIEW_WINDOW_EXPIRED', '已超过评价期限')
        item = db.execute('SELECT * FROM order_items WHERE order_no=? AND id=?', (order_no, order_item_id)).fetchone()
        if not item:
            raise HTTPException(404, '订单商品不存在')
        identifier, stamp = 'rev_' + secrets.token_hex(8), now()
        inserted = db.execute("""INSERT INTO product_reviews(id,store_id,product_code,order_no,order_item_id,customer_id,
                               author_name_snapshot,sku_name_snapshot,rating,content,is_anonymous,created_at,updated_at)
                               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(order_no,order_item_id) DO NOTHING""",
                              (identifier, store_key(), item['product_code'], order_no, order_item_id, user, author,
                               item['sku_name_snapshot'], body.rating, mask_tracking_text(body.content, ''),
                               body.is_anonymous, stamp, stamp))
        if not inserted.rowcount:
            fail(409, 'REVIEW_ALREADY_SUBMITTED', '该商品已评价')
        for index, image_id in enumerate(body.image_ids):
            image = db.execute('SELECT customer_id,review_id FROM review_images WHERE id=? AND store_id=?',
                               (image_id, store_key())).fetchone()
            if not image:
                raise HTTPException(404, '晒单图不存在')
            if image['customer_id'] != user:
                fail(403, 'FORBIDDEN_CROSS_USER', '只能使用本人上传的晒单图')
            if image['review_id']:
                fail(409, 'REVIEW_IMAGE_IN_USE', '晒单图已被使用')
            db.execute('UPDATE review_images SET review_id=?,sort_order=? WHERE id=?', (identifier, index, image_id))
        return dict(review=present(db, lookup(db, identifier)), review_summary=review_summary(db, item['product_code']))


def listing(db, page, code, rating, status, *, managed=False, with_images=None, replied=None):
    query = 'SELECT * FROM product_reviews WHERE store_id=?'
    args = [store_key()]
    for key, value in (('product_code', code), ('rating', rating), ('status', status)):
        if value is not None:
            query += f' AND {key}=?'
            args.append(value)
    if with_images is not None:
        query += ' AND EXISTS(SELECT 1 FROM review_images WHERE review_id=product_reviews.id)=?'
        args.append(with_images)
    if replied is not None:
        query += " AND (merchant_reply!='')=?"
        args.append(replied)
    result = page.select(db, query, args, 'created_at DESC,id')
    result['items'] = [present(db, row, managed) for row in result['items']]
    return result


@router.get('/products/{code}/reviews')
def reviews(store_id: str, code: str, rating: Rating | None = None, with_images: bool | None = None, page: Page = Depends()):
    with merchant.database() as db:
        db.execute('BEGIN')
        catalog.require_product(db, code)
        result = listing(db, page, code, rating, 'VISIBLE', with_images=with_images)
        return dict(**result, review_summary=review_summary(db, code))


@admin.get('')
def manage(store_id: str, product_code: str | None = None, rating: Rating | None = None,
           status: Literal['VISIBLE', 'HIDDEN'] | None = None, replied: bool | None = None, page: Page = Depends()):
    with merchant.database() as db:
        db.execute('BEGIN')
        return listing(db, page, product_code, rating, status, managed=True, replied=replied)


@admin.put('/{review_id}/reply')
def reply(store_id: str, review_id: str, body: Reply):
    with write() as db:
        stamp = now()
        db.execute('''UPDATE product_reviews SET merchant_reply=?,merchant_replied_at=?,updated_at=?
                      WHERE id=? AND store_id=?''', (mask_tracking_text(body.reply, ''), stamp, stamp, review_id, store_key()))
        return dict(review=present(db, lookup(db, review_id), True))


@admin.put('/{review_id}/visibility')
def visibility(store_id: str, review_id: str, body: Visibility):
    with write() as db:
        db.execute('UPDATE product_reviews SET status=?,hidden_reason=?,updated_at=? WHERE id=? AND store_id=?',
                   ('VISIBLE' if body.visible else 'HIDDEN', '' if body.visible else body.reason, now(), review_id, store_key()))
        review = present(db, lookup(db, review_id), True)
        return dict(review=review, review_summary=review_summary(db, review['product_code']))
