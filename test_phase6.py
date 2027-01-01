"""Offline phase-six acceptance. Run directly or via test_phase1.py discovery."""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta
import io
import json
import os
from pathlib import Path
import secrets
import tempfile
from threading import Barrier
import unittest
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from uuid import uuid4

from PIL import Image

from test_phase1 import ADMIN, CUSTOMER, ORDERS, STORE, USER, environment, item
from test_phase2 import PAST, TRACK
import test_phase5 as previous

TEMPLATES = ADMIN + '/coupons'
CENTER = STORE + '/coupons'
MINE = STORE + '/customer/coupons'
FAV = STORE + '/favorites'
REVIEWS = previous.DETAIL + '/reviews'
MANAGE = ADMIN + '/reviews'
TERMS = dict(name='春日满减', min_spend_cents=5000, discount_cents=1000, total_quota=10, per_user_limit=1,
             validity_type='DAYS_AFTER_CLAIM', valid_days=7)


def load_tests(loader, tests, pattern):
    return unittest.TestSuite(PhaseSix(name) for name in loader.getTestCaseNames(PhaseSix) if name.startswith('test_AC_P6'))


def race(values, fn):
    gate = Barrier(len(values))

    def run(value):
        gate.wait(timeout=10)
        return fn(value)

    with ThreadPoolExecutor(len(values)) as pool:
        return list(pool.map(run, values))


class PhaseSix(previous.PhaseFive):
    def setUp(self):
        super().setUp()
        for key in ('RAG_COUPON_RETURN_ON_REFUND', 'RAG_REVIEW_WINDOW_DAYS', 'RAG_REVIEW_MAX_IMAGES'):
            os.environ.pop(key, None)

    def template(self, **changes):
        return self.api(TEMPLATES, TERMS | changes, self.admin, expected=201)['template']['id']

    def coupon(self, **changes):
        return self.api(f'{CENTER}/{self.template(**changes)}/claim', {}, self.a, expected=201)['user_coupon']['id']

    def coupon_row(self, coupon):
        return self.query('SELECT * FROM user_coupons WHERE id=?', (coupon,))[0]

    def test_AC_P6_CPN_01(self):
        for invalid in [dict(name='券'), dict(discount_cents=5000), dict(discount_cents=5001), dict(discount_cents=0),
                        dict(min_spend_cents=1), dict(min_spend_cents=5.1), dict(per_user_limit=True), dict(total_quota=0),
                        dict(total_quota=100001), dict(per_user_limit=11), dict(per_user_limit=21, total_quota=22),
                        dict(valid_days=0), dict(valid_days=366), dict(validity_type='FIXED_RANGE'),
                        dict(validity_type='FIXED_RANGE', valid_days=None, valid_from=PAST, valid_until=PAST)]:
            self.api(TEMPLATES, TERMS | invalid, self.admin, expected=422)
        tokens = [self.api(CUSTOMER + '/register', USER | dict(phone=f'139000000{i:02d}'),
                           expected=201)['access_token'] for i in range(20)]
        for users, error, template in [(tokens, 'COUPON_OUT_OF_STOCK', self.template(total_quota=1)),
                                       ([self.a]*5, 'COUPON_CLAIM_LIMIT_REACHED', self.template())]:
            results = race(users, lambda token: self.api(f'{CENTER}/{template}/claim', {}, token, expected=None))
            self.assertEqual(sorted(s for s, _ in results), [201] + [409]*(len(users)-1))
            self.assertEqual({r['error']['code'] for s, r in results if s == 409}, {error})
            self.assertEqual(self.query('SELECT claimed_count FROM coupon_templates WHERE id=?', (template,)),
                             [dict(claimed_count=1)])
        for change in [dict(discount_cents=1001), dict(min_spend_cents=5555), dict(validity_type='FIXED_RANGE'),
                       dict(valid_days=1), dict(per_user_limit=2)]:
            self.api(TEMPLATES + '/' + template, change, self.admin, 'PUT', 409, 'COUPON_TEMPLATE_LOCKED')
        self.api(f'{CENTER}/{template}/claim', {}, self.b, expected=201)
        self.api(TEMPLATES + '/' + template, dict(total_quota=1), self.admin, 'PUT', 409, 'COUPON_TEMPLATE_LOCKED')
        self.assertFalse(self.api(CENTER, token=self.a)['items'][0]['can_claim'])
        self.assertTrue(self.api(CENTER)['items'][0]['can_claim'])
        self.api(TEMPLATES + '/' + template, dict(status='DISABLED', name='新名称', total_quota=12), self.admin, 'PUT')
        self.api(f'{CENTER}/{template}/claim', {}, self.a, expected=409, code='COUPON_NOT_AVAILABLE')
        self.assertEqual(self.api(TEMPLATES + '?status=DISABLED', token=self.admin)['items'][0]['remaining_quota'], 10)
        coupon = self.api(MINE, token=self.a)['items'][0]
        self.assertEqual(datetime.fromisoformat(coupon['valid_until']) - datetime.fromisoformat(coupon['valid_from']),
                         timedelta(days=7))
        order = self.api(ORDERS, self.cart() | dict(user_coupon_id=coupon['id']), self.a, expected=201)
        self.assertEqual(order['coupon_name_snapshot'], TERMS['name'])

    def test_AC_P6_CPN_01_fixed_range(self):
        template = self.template()
        body = dict(validity_type='FIXED_RANGE', valid_from='2020-01-01T00:00:00Z', valid_until='2021-01-01T00:00:00Z')
        self.api(TEMPLATES + '/' + template, body, self.admin, 'PUT')
        self.assertEqual(self.api(CENTER)['total'], 0)
        self.api(f'{CENTER}/{template}/claim', {}, self.a, expected=409, code='COUPON_EXPIRED')
        self.api(TEMPLATES + '/' + template, dict(valid_until='2099-01-01T00:00:00Z'), self.admin, 'PUT')
        coupon = self.api(f'{CENTER}/{template}/claim', {}, self.a, expected=201)['user_coupon']
        self.assertEqual(coupon['valid_from'], PAST)
        self.assertEqual(self.api(CENTER, token=self.a)['items'][0]['claimed_by_me'], 1)
        self.query('UPDATE user_coupons SET valid_until=?', (PAST,))
        self.api(CENTER, token=self.a)
        self.assertEqual(self.coupon_row(coupon['id'])['status'], 'EXPIRED')

    def test_AC_P6_CPN_02(self):
        coupon = self.coupon(min_spend_cents=8900, discount_cents=8899)
        low = self.coupon()
        high = self.coupon(min_spend_cents=10000)
        future = self.coupon(validity_type='FIXED_RANGE', valid_from='2098-01-01T00:00:00Z',
                             valid_until='2099-01-01T00:00:00Z', valid_days=None)
        quote = self.api(CENTER + '/preview', dict(items=[dict(product_code='P-01', qty=1)]), self.a)
        self.assertEqual((quote['subtotal_cents'], quote['recommended_user_coupon_id']), (8900, coupon))
        self.assertEqual([c['id'] for c in quote['usable_coupons']], [coupon, low])
        self.assertEqual({c['id']: c['unusable_reason'] for c in quote['unusable_coupons']},
                         {high: '还差 ¥11.00 可用', future: '尚未到生效时间'})
        body = self.cart() | dict(user_coupon_id=coupon, expected_coupon_discount_cents=8899)
        self.api(ORDERS, body | dict(address_id=self.address(self.b)), self.b, expected=409, code='COUPON_NOT_AVAILABLE')
        self.api(ORDERS.replace('default', self.sid), body | dict(items=[item('P-90')]), self.a,
                 expected=409, code='COUPON_NOT_AVAILABLE')
        for identifier, error in [(high, 'COUPON_THRESHOLD_NOT_MET'), (future, 'COUPON_NOT_AVAILABLE'),
                                  (low, 'COUPON_DISCOUNT_CHANGED')]:
            self.api(ORDERS, body | dict(user_coupon_id=identifier), self.a, expected=409, code=error)
        self.query('UPDATE user_coupons SET valid_until=? WHERE id=?', (PAST, high))
        self.api(ORDERS, body | dict(user_coupon_id=high), self.a, expected=409, code='COUPON_EXPIRED')
        self.api(ORDERS, body | dict(items=[item(qty=51)]), self.a, expected=409, code='INSUFFICIENT_STOCK')
        self.assertEqual(self.coupon_row(coupon)['status'], 'AVAILABLE')
        results = race([body, body | dict(client_request_id=uuid4().hex)],
                       lambda data: self.api(ORDERS, data, self.a, expected=None))
        self.assertEqual(sorted(s for s, _ in results), [201, 409])
        self.assertEqual(next(r['error']['code'] for s, r in results if s == 409), 'COUPON_NOT_AVAILABLE')
        order = next(r for s, r in results if s == 201)
        self.assertEqual((order['payable_cents'], order['coupon_discount_cents'], self.stock()), (1, 8899, 49))
        body.update(client_request_id=order['client_request_id'])
        self.assertTrue(self.api(ORDERS, body, self.a)['idempotent_replay'])
        for change in [dict(user_coupon_id=low), dict(expected_coupon_discount_cents=0)]:
            self.api(ORDERS, body | change, self.a, expected=409, code='DUPLICATE_REQUEST_CONFLICT')
        mine = self.api(MINE + '?status=USED&page_size=1', token=self.a)
        self.assertEqual(mine['counts'], dict(AVAILABLE=2, USED=1, EXPIRED=1))
        self.assertEqual(mine['items'][0]['used_order_no'], order['order_no'])
        self.assertEqual(self.api(MINE, token=self.b)['total'], 0)

    def test_AC_P6_CPN_03_cancel_and_timeout(self):
        for timeout in (False, True):
            coupon = self.coupon()
            for expired in (False, True):
                number = self.api(ORDERS, self.cart() | dict(user_coupon_id=coupon), self.a, expected=201)['order_no']
                if expired:
                    self.query('UPDATE user_coupons SET valid_until=? WHERE id=?', (PAST, coupon))
                if timeout:
                    self.due(number)
                else:
                    self.api(f'{ORDERS}/{number}/cancel', {}, self.a)
                self.assertEqual(self.order(number)['status'], 'CANCELED')
                row = self.coupon_row(coupon)
                self.assertEqual((self.stock(), row['used_order_no'], row['used_at'], row['status']),
                                 (50, '', None, 'EXPIRED' if expired else 'AVAILABLE'))
                self.assertTrue(self.summary()['is_balanced'])

    def test_AC_P6_CPN_03_refund(self):
        self.product(price_cents=10000)
        for i, expected in enumerate(('USED', 'AVAILABLE', 'EXPIRED'), 1):
            if i > 1:
                os.environ['RAG_COUPON_RETURN_ON_REFUND'] = '1'
            coupon = self.coupon(min_spend_cents=10000, discount_cents=2000)
            data = self.cart(item(price=10000)) | dict(user_coupon_id=coupon)
            number = self.api(ORDERS, data, self.a, expected=201)['order_no']
            intent = self.create('SANDBOX', number)
            self.assertEqual(intent['amount_cents'], 8000)
            self.simulate(intent['intent_id'])
            self.assertEqual(self.order(number)['paid_amount_cents'], 8000)
            if expected == 'EXPIRED':
                self.query('UPDATE user_coupons SET valid_until=? WHERE id=?', (PAST, coupon))
            sale = self.apply(number)
            self.assertEqual(sale['refund_cents'], 8000)
            self.review(sale['after_sale_no'])
            order = self.order(number)
            self.assertEqual((order['status'], order['refunded_amount_cents'], self.coupon_row(coupon)['status']),
                             ('REFUNDED', 8000, expected))
            totals = self.summary()
            self.assertEqual((totals['total_paid_cents'], totals['total_refunded_cents'], totals['net_received_cents'],
                              totals['exception_count'], totals['is_balanced']), (8000*i, 8000*i, 0, 0, True))

    def test_AC_P6_FAV_01(self):
        path = FAV + '/P-01'
        self.api(FAV + '/missing', token=self.a, method='PUT', expected=404)
        first = self.api(path, token=self.a, method='PUT')
        self.assertEqual(first, self.api(path, token=self.a, method='PUT'))
        other = self.api(CUSTOMER + '/login', USER)['access_token']
        self.assertEqual(self.api(FAV, token=other)['total'], 1)
        self.assertTrue(self.api(previous.DETAIL, token=other)['is_favorited'])
        for token in (None, self.b):
            self.assertFalse(self.api(previous.DETAIL, token=token)['is_favorited'])
        self.assertEqual(self.api(FAV, token=self.b)['total'], 0)
        self.assertEqual(self.api(FAV.replace('default', self.sid), token=self.a)['total'], 0)
        for _ in range(2):
            self.assertFalse(self.api(path, token=self.a, method='DELETE')['is_favorited'])
        self.assertEqual(self.count('customer_favorites'), 0)

    def test_AC_P6_FAV_02(self):
        for code in ('P-01', 'P-02'):
            self.api(FAV + '/' + code, token=self.a, method='PUT')
        self.product('P-02', status='OFF_SHELF', price_cents=6900)
        self.api(FAV + '/P-02', token=self.a, method='PUT')
        self.api(FAV + '/P-02', token=self.b, method='PUT', expected=409, code='PRODUCT_UNAVAILABLE')
        data = self.api(FAV + '?page_size=1', token=self.a)
        row, = data['items']
        self.assertEqual((row['status'], row['is_available'], data['unavailable_count'], data['has_more']),
                         ('OFF_SHELF', False, 1, True))
        self.assertEqual(self.api(FAV + '/unavailable', token=self.a, method='DELETE'), dict(removed_count=1))
        self.sku()
        row, = self.api(FAV, token=self.a)['items']
        self.assertEqual((row['product_code'], row['min_price_cents'], row['max_price_cents'], row['stock_qty']),
                         ('P-01', 1200, 8900, 55))

    def review_path(self, number):
        line = self.order(number)['items'][0]
        return f"{ORDERS}/{number}/items/{line['order_item_id']}/review"

    def completed(self, token=None):
        user = token or self.a
        data = self.cart(address=self.address(user))
        order = self.api(ORDERS, data, user, expected=201)
        number = order['order_no']
        if user == self.a:
            self.simulate(self.create('SANDBOX', number)['intent_id'])
        else:
            intent = self.api(f'{ORDERS}/{number}/payment-intents',
                              dict(client_request_id=uuid4().hex, provider='SANDBOX'), user, expected=201)
            self.api('/api/v1/sandbox/payments/' + intent['intent_id'] + '/simulate', dict(outcome='SUCCEEDED'), user)
        self.ship(number, TRACK)
        self.api(f'{ORDERS}/{number}/confirm-receipt', {}, user)
        line = self.api(f'{ORDERS}/{number}', token=user)['items'][0]
        self.assertTrue(line['can_review'])
        self.assertEqual(line['review_id'], '')
        return f"{ORDERS}/{number}/items/{line['order_item_id']}/review"

    def test_AC_P6_REV_01(self):
        number = self.place()
        path = self.review_path(number)
        data = dict(rating=5, is_anonymous=True, content='  很好\n满意  ')

        def rejected():
            self.api(path, data, self.a, expected=409, code='ORDER_NOT_REVIEWABLE')

        rejected()
        self.simulate(self.create('SANDBOX', number)['intent_id'])
        rejected()
        sale = self.apply(number)
        rejected()
        self.review(sale['after_sale_no'])
        rejected()
        number = self.place()
        self.simulate(self.create('SANDBOX', number)['intent_id'])
        self.ship(number)
        path = self.review_path(number)
        rejected()
        self.confirm(number)
        self.api(path, data, self.b, expected=403, code='FORBIDDEN_CROSS_USER')
        for bad in [dict(rating=v) for v in (0, 6, True, 2.5, '5')] + [
                dict(content='a'*501), dict(content='a\tb'), dict(content='\r'), dict(is_anonymous=1)]:
            self.api(path, data | bad, self.a, expected=422)
        self.parallel(lambda: self.api(path, data, self.a, expected=None), 201, 'REVIEW_ALREADY_SUBMITTED')
        public = self.api(REVIEWS)
        row, = public['items']
        self.assertEqual((row['author_name'], row['content']), ('匿名买家', '很好\n满意'))
        for secret in ('customer_id', 'order_no', USER['phone'], '松屿用户', 'hidden_reason'):
            self.assertNotIn(secret, str(public))
        line = self.order(number)['items'][0]
        self.assertEqual((line['review_id'], line['can_review']), (row['id'], False))

    def test_AC_P6_REV_01_window(self):
        self.query('UPDATE customers SET nickname=? WHERE phone=?', (USER['phone'], USER['phone']))
        path = self.completed()
        self.query("UPDATE orders SET completed_at=? WHERE status='COMPLETED'", (PAST,))
        self.assertFalse(self.order(path.split('/')[-4])['items'][0]['can_review'])
        self.api(path, dict(rating=4), self.a, expected=409, code='REVIEW_WINDOW_EXPIRED')
        with patch.dict(os.environ, RAG_REVIEW_WINDOW_DAYS='0'):
            result = self.api(path, dict(rating=4), self.a, expected=201)
        self.assertEqual(result['review']['author_name'], '138****0001')

    def picture(self, kind='PNG', raw=None, expected=201, code=None):
        if raw is None:
            buffer = io.BytesIO()
            Image.new('RGB', (8, 7), 'green').save(buffer, kind)
            raw = buffer.getvalue()
        boundary = uuid4().hex
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="spoof.png"\r\n'
                'Content-Type: image/png\r\n\r\n').encode() + raw + f'\r\n--{boundary}--\r\n'.encode()
        headers = {'Content-Type': 'multipart/form-data; boundary=' + boundary}
        try:
            response = urlopen(Request(self.base + STORE + '/review-images', body,
                                       headers | {'Authorization': 'Bearer ' + self.a}), timeout=10)
        except HTTPError as exc:
            response = exc
        with response:
            data = json.load(response)
            self.assertEqual(response.status, expected, data)
            if code:
                self.assertEqual(data['error']['code'], code)
            return data

    def test_AC_P6_REV_02(self):
        self.picture(expected=409, code='ORDER_NOT_REVIEWABLE')
        path = self.completed()
        self.picture(raw=b'<svg/>', expected=400, code='INVALID_IMAGE_FORMAT')
        self.picture(raw=bytes(65537), expected=413, code='IMAGE_TOO_LARGE')
        images = [self.picture(kind, expected=201)['image'] for kind in ('PNG', 'JPEG', 'WEBP')]
        for image in images:
            url = image['url']
            with urlopen(self.base + url, timeout=5) as response:
                self.assertEqual(response.headers['X-Content-Type-Options'], 'nosniff')
                self.assertEqual(response.read(), (self.media / 'default' / url.split('/')[-1]).read_bytes())
            self.api(url.replace('default', self.sid), expected=404)
        ids = [image['id'] for image in images]
        data = dict(rating=5, image_ids=ids)
        self.api(path, data | dict(image_ids=ids+ids[:1]), self.a, expected=422, code='REVIEW_IMAGE_LIMIT_EXCEEDED')
        self.api(self.completed(self.b), data, self.b, expected=403, code='FORBIDDEN_CROSS_USER')
        self.api(path, data | dict(image_ids=ids[:1]*2), self.a, expected=409, code='REVIEW_IMAGE_IN_USE')
        self.assertEqual(self.count('product_reviews'), 0)
        self.assertEqual(self.api(path, data, self.a, expected=201)['review']['images'], images)
        self.api(self.completed(), data, self.a, expected=409, code='REVIEW_IMAGE_IN_USE')
        self.assertEqual(self.api(REVIEWS + '?with_images=true')['total'], 1)
        self.assertEqual(self.api(REVIEWS + '?with_images=false')['total'], 0)

    def test_AC_P6_REV_03(self):
        for rating in (5, 1):
            result = self.api(self.completed(), dict(rating=rating), self.a, expected=201)
        summary = dict(review_count=2, avg_rating=3.0, positive_rate=50)
        self.assertEqual(result['review_summary'], summary)
        path = MANAGE + '/' + result['review']['id']
        for reply in ('', ' ', 'x'*501, 'bad\ttext'):
            self.api(path + '/reply', dict(reply=reply), self.admin, 'PUT', 422)
        self.api(path + '/reply', dict(reply='您好'), self.branch, 'PUT', 403)
        for reply in ('您好', '已处理'):
            self.api(path + '/reply', dict(reply=reply), self.admin, 'PUT')
            self.assertEqual(self.api(REVIEWS + '?rating=1')['items'][0]['merchant_reply'], reply)
        for visible, expected in [(False, dict(review_count=1, avg_rating=5.0, positive_rate=100)), (True, summary)]:
            result = self.api(path + '/visibility', dict(visible=visible, reason='内部记录'), self.admin, 'PUT')
            self.assertEqual(result['review_summary'], expected)
            self.assertEqual(self.api(previous.DETAIL)['review_summary'], expected)
            public = self.api(REVIEWS)
            self.assertEqual((public['total'], public['review_summary']), (expected['review_count'], expected))
            self.assertNotIn('内部记录', str(public))
            status = 'VISIBLE' if visible else 'HIDDEN'
            query = '?product_code=P-01&rating=1&replied=true&status=' + status
            self.assertEqual(self.api(MANAGE + query, token=self.admin)['total'], 1)

    def test_AC_P6_FIX_01(self):
        path = previous.CART + '/merge'
        data = dict(merge_request_id=uuid4().hex, items=[dict(product_code='P-01', qty=2), dict(product_code='gone', qty=1)])
        for key in ('', ' ', 'a b', 'x'*129):
            self.api(path, data | dict(merge_request_id=key), self.a, expected=422)
        results = race(range(3), lambda _: self.api(path, data, self.a))
        self.assertEqual(sorted(r['idempotent_replay'] for r in results), [False, True, True])
        for row in results:
            self.assertEqual((row['cart']['total_qty'], row['merged_count'], len(row['warnings'])), (2, 1, 1))
        self.api(path, data | dict(items=[]), self.a, expected=409, code='DUPLICATE_REQUEST_CONFLICT')
        self.api(previous.CART + '/items/' + previous.DEFAULT, dict(qty=6), self.a, 'PUT')
        replay = self.api(path, data, self.a)
        self.assertEqual((replay['cart']['total_qty'], replay['warnings'], replay['idempotent_replay']),
                         (6, results[0]['warnings'], True))
        self.assertFalse(self.api(path, data, self.b)['idempotent_replay'])
        self.assertFalse(self.api(path.replace('default', self.sid), data, self.a)['idempotent_replay'])
        self.assertEqual(self.count('cart_merge_logs'), 2)

    def test_AC_P6_OPS_01_indexes(self):
        queries = [
            "coupon_templates WHERE store_id='default' AND status='ACTIVE' ORDER BY created_at DESC",
            "user_coupons WHERE store_id='default' AND customer_id='3' AND status='AVAILABLE' ORDER BY valid_until",
            "user_coupons WHERE store_id='default' AND customer_id='3' AND template_id='3'",
            "user_coupons WHERE used_order_no!='' AND used_order_no='21'",
            "customer_favorites WHERE store_id='default' AND customer_id='3' ORDER BY created_at DESC",
            "product_reviews WHERE store_id='default' AND product_code='3' AND status='VISIBLE' ORDER BY created_at DESC",
            "product_reviews WHERE store_id='default' AND customer_id='3' ORDER BY created_at DESC",
            "review_images WHERE review_id='3' ORDER BY sort_order,id",
        ]
        with self.merchant.database() as db:
            db.executescript("""
                CREATE TEMP TABLE seed AS WITH RECURSIVE seq(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM seq WHERE n<1200)
                    SELECT n,printf('2027-01-%02d',1+n%28) stamp FROM seq;
                INSERT INTO coupon_templates(id,store_id,name,min_spend_cents,discount_cents,total_quota,validity_type,
                                             valid_days,status,created_at,updated_at)
                    SELECT n,'default','满减券',2,1,100,'DAYS_AFTER_CLAIM',7,
                           CASE n%2 WHEN 0 THEN 'ACTIVE' ELSE 'DISABLED' END,stamp,stamp FROM seed;
                INSERT INTO user_coupons(id,store_id,customer_id,template_id,coupon_name,min_spend_cents,discount_cents,
                                         status,valid_from,valid_until,used_order_no,claimed_at,updated_at)
                    SELECT n,'default',n%37,n%61,'满减券',2,1,CASE n%3 WHEN 0 THEN 'USED' ELSE 'AVAILABLE' END,
                           stamp,'2027-02-01',CASE n%3 WHEN 0 THEN n ELSE '' END,stamp,stamp FROM seed;
                INSERT INTO customer_favorites(store_id,customer_id,product_code,created_at)
                    SELECT 'default',n%37,n,stamp FROM seed;
                INSERT INTO product_reviews(id,store_id,product_code,order_no,order_item_id,customer_id,author_name_snapshot,
                                            rating,created_at,updated_at)
                    SELECT n,'default',n%61,n,n,n%37,'匿名买家',1+n%5,stamp,stamp FROM seed;
                INSERT INTO review_images(id,store_id,customer_id,review_id,file_name,url,mime_type,size_bytes,sha256,created_at)
                    SELECT n,'default',n%37,n,n,'','image/png',1,'',stamp FROM seed;
                ANALYZE;
            """)
            for query, definition in zip(queries, self.migration.MALL_INDEXES, strict=True):
                plan = ' '.join(row[3] for row in db.execute('EXPLAIN QUERY PLAN SELECT * FROM ' + query + ' LIMIT 20'))
                self.assertIn('SEARCH ' + query.split()[0] + ' USING INDEX ' + definition.split()[1], plan)
                self.assertNotRegex(plan, 'SCAN |TEMP B-TREE')
                print(plan)

    def test_AC_P6_OPS_01_preflight(self):
        args = ('preflight_check', '--env', 'production', '--json')
        with patch.dict(os.environ, self.production_config()):
            for key, value in [('RAG_COUPON_RETURN_ON_REFUND', '2'), ('RAG_REVIEW_MAX_IMAGES', '0'),
                               ('RAG_REVIEW_MAX_IMAGES', '6'), ('RAG_REVIEW_WINDOW_DAYS', '-1')]:
                with patch.dict(os.environ, {key: value}):
                    self.assertIn(key, self.cli(*args, ok=False)['errors'])
            for definition in self.migration.MALL_INDEXES:
                name = definition.split()[1]
                self.query('DROP INDEX ' + name)
                self.query('CREATE INDEX ' + name + ' ON orders(order_no)')
                self.assertIn('main_db_invalid', self.cli(*args, ok=False)['errors'])
                self.query('DROP INDEX ' + name)
                self.query('CREATE ' + definition)
            for table in ('customer_favorites', 'product_reviews', 'cart_merge_logs'):
                self.query(f'ALTER TABLE {table} RENAME TO old_table')
                self.query(f'CREATE TABLE {table} AS SELECT * FROM old_table')
                for index in self.migration.MALL_INDEXES:
                    if ' ON ' + table + '(' in index:
                        self.query('DROP INDEX ' + index.split()[1])
                        self.query('CREATE ' + index)
                self.assertIn('main_db_invalid', self.cli(*args, ok=False)['errors'])
                self.query(f'DROP TABLE {table}')
                self.query(f'ALTER TABLE old_table RENAME TO {table}')
                self.migration.initialize()
                self.cli(*args)

    def test_AC_P6_OPS_01_upgrade(self):
        self.api('/auth/register', dict(username='another', password=secrets.token_hex(14), name='二店'), expected=201)
        self.completed()
        images = [self.upload(), self.picture()['image']]
        originals = {image['url'].split('/')[-1]: (self.media / 'default' / image['url'].split('/')[-1]).read_bytes()
                     for image in images}
        backup = ('db_backup', '--verify', '--include-media', '--output-dir', self.root / 'backup')
        current = Path(self.cli(*backup)['manifest'])
        for name, data in originals.items():
            copy = current.parent / 'media' / 'default' / name
            copy.write_bytes(b'corrupt')
            self.cli('db_verify', '--manifest', current, '--include-media', ok=False)
            self.cli('db_rollback', '--manifest', current, '--include-media', '--confirm-restore', ok=False)
            copy.write_bytes(data)
            live = self.media / 'default' / name
            live.write_bytes(b'corrupt')
            self.cli(*backup, ok=False)
            live.write_bytes(data)
        databases = sorted(self.root.glob('*.db'))
        self.assertEqual(len(databases), 4)

        def dump():
            result = {}
            for path in databases:
                with self.merchant.database(path) as db:
                    db.row_factory = None
                    result[path.name] = list(db.iterdump())
            return result

        for path in databases:
            with self.merchant.database(path) as db:
                if path.name != 'tickets.db':
                    for table in self.migration.MALL_TABLES:
                        db.execute('DROP TABLE ' + table)
                    for column in self.migration.COUPON_COLUMNS:
                        db.execute('ALTER TABLE orders DROP COLUMN ' + column)
                    db.execute("UPDATE store_meta SET value='5' WHERE key='schema_version'")
                db.execute('PRAGMA user_version=5')
        before, hashes = dump(), self.hashes()
        manifest = Path(self.cli(*backup)['manifest'])
        args = ('--manifest', manifest, '--include-media')
        self.cli('db_verify', *args, '--json')
        plan = self.cli('db_migrate', '--dry-run')['changes']
        self.assertEqual(hashes, self.hashes())
        apply = ('db_migrate', '--apply', '--backup-manifest', manifest)
        self.assertEqual(self.cli(*apply)['changes'], plan)
        migrated = dump()
        second = self.cli(*apply)['changes']
        self.assertEqual(migrated, dump())
        for role, change in plan.items():
            self.assertEqual((change['before'], change['after'], second[role]['before']), (5, 6, 6))
            if role != 'tickets':
                self.assertEqual(change['mall']['created'], sorted(self.migration.MALL_TABLES))
                self.assertEqual(second[role]['mall'], dict(created=[], backfilled=0))
                self.assertEqual(second[role]['catalog'], dict(created=False, backfilled=0))
        self.assertEqual(second['main']['payment_ownership'], dict(created=False, backfilled=0))
        for path in databases:
            self.assertEqual(self.query('PRAGMA user_version', path=path), [dict(user_version=6)])
            if path.name != 'tickets.db':
                self.assertEqual(self.query("SELECT value FROM store_meta WHERE key='schema_version'", path=path),
                                 [dict(value='6')])
        with patch.dict(os.environ, self.production_config()):
            self.cli('preflight_check', '--env', 'production', '--json')
        for name in originals:
            (self.media / 'default' / name).unlink()
        hashes = self.hashes()
        self.cli('db_rollback', *args, '--dry-run')
        self.assertEqual(hashes, self.hashes())
        self.cli('db_rollback', *args, '--confirm-restore')
        self.assertEqual(before, dump())
        for name, data in originals.items():
            self.assertEqual((self.media / 'default' / name).read_bytes(), data)
        self.cli('db_rollback', '--manifest', current, '--include-media', '--confirm-restore')
        for image in images:
            with urlopen(self.base + image['url'], timeout=5) as response:
                self.assertEqual(response.read(), originals[image['url'].split('/')[-1]])

    def test_AC_P6_OPS_02_legacy(self):
        payload = self.cart()
        order = self.api(ORDERS, payload, self.a, expected=201)
        self.assertEqual((order['payable_cents'], order['user_coupon_id'], order['coupon_discount_cents']), (8900, '', 0))
        self.assertTrue(self.api(ORDERS, payload, self.a)['idempotent_replay'])
        for qty in (2, 4):
            result = self.api(previous.CART + '/merge', dict(items=[dict(product_code='P-01', qty=2)]), self.a)
            self.assertEqual((result['cart']['total_qty'], result['idempotent_replay']), (qty, False))
        self.assertEqual(self.count('cart_merge_logs'), 0)
        self.product(price_cents=0, stock_qty=self.stock())
        self.api(ORDERS, self.cart(item(price=0)), self.a, expected=409, code='COUPON_NOT_AVAILABLE')


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as temp, patch.dict(os.environ, environment(Path(temp))):
        unittest.main(verbosity=2)
