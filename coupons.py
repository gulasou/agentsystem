"""Store-local fixed-amount coupons. Issued coupons keep their original terms."""
from datetime import datetime, timedelta
import secrets
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, ConfigDict, Field, StringConstraints, ValidationError, field_validator, model_validator

import catalog
from cart import write
from commerce import ADMIN, STORE, Item, coupon_issue, price_items, store_key
from customer import Page, User, fail, optional_customer
import merchant
from migration import now

admin = APIRouter(prefix=ADMIN + '/coupons')
router = APIRouter(prefix=STORE)
Status = Literal['ACTIVE', 'DISABLED']
Validity = Literal['FIXED_RANGE', 'DAYS_AFTER_CLAIM']
Name = Annotated[str, StringConstraints(strip_whitespace=True, min_length=2, max_length=40)]
Minimum = Annotated[int, Field(ge=2, lt=2**63)]
Discount = Annotated[int, Field(ge=1, lt=2**63)]
Quota = Annotated[int, Field(ge=1, le=100000)]
Limit = Annotated[int, Field(ge=1, le=20)]


class TemplateUpdate(BaseModel):
    model_config = ConfigDict(extra='forbid', strict=True)
    name: Name | None = None
    min_spend_cents: Minimum | None = None
    discount_cents: Discount | None = None
    total_quota: Quota | None = None
    per_user_limit: Limit | None = None
    validity_type: Validity | None = None
    valid_from: str | None = None
    valid_until: str | None = None
    valid_days: int | None = Field(None, ge=1, le=365)
    status: Status | None = None

    @field_validator('valid_from', 'valid_until')
    @classmethod
    def utc(cls, value):
        if value is None:
            return None
        dt = datetime.fromisoformat(value)
        if dt.utcoffset() != timedelta(0):
            raise ValueError('请提供 UTC 时间')
        return dt.isoformat()


class CouponTemplate(TemplateUpdate):
    name: Name
    min_spend_cents: Minimum
    discount_cents: Discount
    total_quota: Quota
    per_user_limit: Limit = 1
    validity_type: Validity
    status: Status = 'ACTIVE'

    @model_validator(mode='after')
    def check_terms(self):
        if self.discount_cents >= self.min_spend_cents or self.per_user_limit > self.total_quota:
            raise ValueError('请检查优惠额度与限领张数')
        if self.validity_type == 'FIXED_RANGE':
            if not self.valid_from or not self.valid_until or self.valid_from >= self.valid_until or self.valid_days:
                raise ValueError('请检查固定有效期')
        elif not self.valid_days or self.valid_from or self.valid_until:
            raise ValueError('请填写领取后有效天数')
        return self


TEMPLATES = """SELECT t.*,total_quota-claimed_count remaining_quota,
               (SELECT count(*) FROM user_coupons u WHERE u.store_id=t.store_id AND u.template_id=t.id
                AND u.status='USED') used_count FROM coupon_templates t WHERE t.store_id=?"""


def lookup(db, identifier):
    row = db.execute(TEMPLATES + ' AND t.id=?', (store_key(), identifier)).fetchone()
    if not row:
        raise HTTPException(404, '优惠券模板不存在')
    return dict(row)


@admin.get('')
def templates(store_id: str, status: Status | None = None, page: Page = Depends()):
    with merchant.database() as db:
        return page.select(db, TEMPLATES + (' AND t.status=?' if status else ''),
                           (store_key(), status) if status else (store_key(),), 't.created_at DESC,t.id')


@admin.post('', status_code=201)
def create_template(store_id: str, body: CouponTemplate):
    identifier = 'ctpl_' + secrets.token_hex(8)
    with write() as db:
        db.execute("""INSERT INTO coupon_templates(id,store_id,name,min_spend_cents,discount_cents,total_quota,
                      per_user_limit,validity_type,valid_from,valid_until,valid_days,status,created_at,updated_at)
                      VALUES(:id,:store,:name,:min_spend_cents,:discount_cents,:total_quota,:per_user_limit,
                             :validity_type,:valid_from,:valid_until,:valid_days,:status,:stamp,:stamp)""",
                   dict(**body.model_dump(), id=identifier, store=store_key(), stamp=now()))
        return dict(template=lookup(db, identifier))


@admin.put('/{template_id}')
def update_template(store_id: str, template_id: str, body: TemplateUpdate):
    with write() as db:
        old = lookup(db, template_id)
        changes = body.model_dump(exclude_unset=True)
        if old['claimed_count'] and (any(k not in ('name', 'status', 'total_quota') and old[k] != v
                                         for k, v in changes.items())
                                     or (changes.get('total_quota', old['total_quota']) or 0) < old['claimed_count']):
            fail(409, 'COUPON_TEMPLATE_LOCKED', '已有顾客领券，无法变更使用条件或减少至已领数量以下')
        values = {k: old[k] for k in CouponTemplate.model_fields}
        if 'validity_type' in changes and changes['validity_type'] != old['validity_type']:
            values.update(valid_from=None, valid_until=None, valid_days=None)
        try:
            validated = CouponTemplate(**(values | changes)).model_dump()
        except ValidationError:
            fail(422, 'VALIDATION_ERROR', '请检查优惠券使用条件')
        assignments = ','.join(f'{key}=?' for key in validated)
        db.execute(f'UPDATE coupon_templates SET {assignments},updated_at=? WHERE id=? AND store_id=?',
                   (*validated.values(), now(), template_id, store_key()))
        return dict(template=lookup(db, template_id))


def expire(db, user, stamp):
    db.execute("""UPDATE user_coupons SET status='EXPIRED',updated_at=?
                  WHERE store_id=? AND customer_id=? AND status='AVAILABLE' AND valid_until<=?""",
               (stamp, store_key(), user, stamp))


@router.get('/coupons')
def center(store_id: str, user: str | None = Depends(optional_customer), page: Page = Depends()):
    with merchant.database() as db:
        db.execute('BEGIN IMMEDIATE' if user else 'BEGIN')
        stamp = now()
        if user:
            expire(db, user, stamp)
        result = page.select(db, """SELECT t.*,total_quota-claimed_count remaining_quota,
                             (SELECT count(*) FROM user_coupons u WHERE u.store_id=t.store_id
                              AND u.customer_id=? AND u.template_id=t.id) claimed_by_me
                             FROM coupon_templates t WHERE store_id=? AND status='ACTIVE'
                             AND (valid_until IS NULL OR valid_until>?)""", (user, store_key(), stamp), 'created_at DESC,id')
        for row in result['items']:
            row['can_claim'] = user is None or (row['remaining_quota'] > 0 and row['claimed_by_me'] < row['per_user_limit'])
        return result


COUPONS = """SELECT id,template_id,coupon_name,min_spend_cents,discount_cents,status,valid_from,valid_until,
             claimed_at,used_order_no,used_at FROM user_coupons WHERE store_id=? AND customer_id=?"""


@router.post('/coupons/{template_id}/claim', status_code=201)
def claim(store_id: str, template_id: str, user: User):
    with write() as db:
        stamp = now()
        template = db.execute('''SELECT *,total_quota-claimed_count remaining_quota FROM coupon_templates
                                 WHERE store_id=? AND id=?''', (store_key(), template_id)).fetchone()
        if not template:
            raise HTTPException(404, '优惠券模板不存在')
        if template['status'] != 'ACTIVE':
            fail(409, 'COUPON_NOT_AVAILABLE', '优惠券已停用')
        start, end = template['valid_from'], template['valid_until']
        if template['validity_type'] == 'DAYS_AFTER_CLAIM':
            start = stamp
            end = (datetime.fromisoformat(stamp) + timedelta(days=template['valid_days'])).isoformat()
        if end <= stamp:
            fail(409, 'COUPON_EXPIRED', '优惠券已过期')
        count = db.execute('SELECT count(*) FROM user_coupons WHERE store_id=? AND customer_id=? AND template_id=?',
                           (store_key(), user, template_id)).fetchone()[0]
        if count >= template['per_user_limit']:
            fail(409, 'COUPON_CLAIM_LIMIT_REACHED', '已达每人限领张数')
        if not db.execute("""UPDATE coupon_templates SET claimed_count=claimed_count+1,updated_at=?
                             WHERE store_id=? AND id=? AND status='ACTIVE' AND claimed_count<total_quota""",
                          (stamp, store_key(), template_id)).rowcount:
            fail(409, 'COUPON_OUT_OF_STOCK', '该优惠券已领完')
        identifier = 'ucpn_' + secrets.token_hex(8)
        db.execute("""INSERT INTO user_coupons(id,store_id,customer_id,template_id,coupon_name,min_spend_cents,
                      discount_cents,valid_from,valid_until,claimed_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
                   (identifier, store_key(), user, template_id, template['name'], template['min_spend_cents'],
                    template['discount_cents'], start, end, stamp, stamp))
        row = db.execute(COUPONS + ' AND id=?', (store_key(), user, identifier)).fetchone()
        return dict(user_coupon=dict(row), remaining_quota=template['remaining_quota'] - 1)


@router.get('/customer/coupons')
def mine(store_id: str, user: User, status: Literal['AVAILABLE', 'USED', 'EXPIRED'] | None = None, page: Page = Depends()):
    with write() as db:
        expire(db, user, now())
        key = (store_key(), user)
        counts = dict(AVAILABLE=0, USED=0, EXPIRED=0)
        counts.update(db.execute('SELECT status,count(*) FROM user_coupons WHERE store_id=? AND customer_id=? GROUP BY status', key))
        result = page.select(db, COUPONS + (' AND status=?' if status else ''), (*key, status) if status else key,
                             'valid_until,id')
        return dict(**result, counts=counts)


class PreviewItem(Item):
    expected_unit_price_cents: catalog.Amount | None = None


class Preview(BaseModel):
    model_config = ConfigDict(extra='forbid')
    items: list[PreviewItem] = Field(min_length=1, max_length=100)


@router.post('/coupons/preview')
def preview(store_id: str, user: User, body: Preview):
    with write() as db:
        for item in body.items:
            item.sku_id = item.sku_id or catalog.default_id(db, item.product_code)
        if len({item.sku_id for item in body.items}) != len(body.items):
            fail(422, 'INVALID_ORDER_ITEMS', '同一规格不能重复提交')
        total, _ = price_items(db, body.items, check_expected=False)
        stamp = now()
        expire(db, user, stamp)
        usable, unusable = [], []
        for row in db.execute(COUPONS + " AND status='AVAILABLE' ORDER BY discount_cents DESC,valid_until,id",
                              (store_key(), user)):
            issue = coupon_issue(row, total, stamp)
            if issue:
                unusable.append(dict(row, unusable_reason=issue[1]))
            else:
                usable.append(dict(row))
        return dict(subtotal_cents=total, recommended_user_coupon_id=usable[0]['id'] if usable else '',
                    usable_coupons=usable, unusable_coupons=unusable)
