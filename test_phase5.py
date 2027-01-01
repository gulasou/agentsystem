"""Offline phase-five acceptance. Run with python -B test_phase5.py."""
from concurrent.futures import ThreadPoolExecutor
import io
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request, urlopen
from uuid import uuid4

from PIL import Image
from test_phase1 import ADMIN, ORDERS, STORE, USER, CUSTOMER, environment, item
from test_phase2 import ADDRESS, APPROVE, RECON, RETURN, SALES
import test_phase4 as gateway

PRODUCT = ADMIN + '/products/P-01'
DETAIL = STORE + '/products/P-01'
CART = STORE + '/cart'
DEFAULT = 'sku_P-01_default'
SKU = dict(spec_name='云白 · 大杯', spec_attrs={'色': '白', '容量': '大'}, price_cents=1200, stock_qty=5)


def load_tests(loader, tests, pattern):
    return unittest.TestSuite(PhaseFive(name) for name in loader.getTestCaseNames(PhaseFive) if name.startswith('test_AC_P5'))


class PhaseFive(gateway.PhaseFour):
    def setUp(self):
        super().setUp()
        self.media = self.root / 'media'
        self.media.mkdir()
        os.environ.update(RAG_MEDIA_DIR=str(self.media), RAG_MEDIA_MAX_BYTES='65536', RAG_PAYMENT_SYNC_MAX_INTENTS='5')

    def sku(self, **changes):
        return self.api(PRODUCT + '/skus', SKU | changes, self.admin, expected=201)['sku']['sku_id']

    def sku_snapshot(self):
        snapshot = self.api(PRODUCT + '/skus', token=self.admin)
        fields = 'sku_id spec_name spec_attrs price_cents stock_qty status image_url is_default sort_order version'.split()
        skus = [{key: row[key] for key in fields} for row in snapshot['skus']]
        return dict(name=snapshot['name'], status=snapshot['status'], category='旧分类',
                    price_cents=skus[0]['price_cents'], stock_qty=skus[0]['stock_qty'], skus=skus)

    def version(self):
        return int(self.query("SELECT value FROM store_meta WHERE key='index_version'")[0]['value'])

    def upload(self, kind='PNG', raw=None, status=201, code=None, path=PRODUCT):
        if raw is None:
            buffer = io.BytesIO()
            Image.new('RGB', (6, 5), 'green').save(buffer, kind)
            raw = buffer.getvalue()
        boundary = uuid4().hex
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="../spoof.png"\r\n'
                'Content-Type: image/png\r\n\r\n').encode() + raw + f'\r\n--{boundary}--\r\n'.encode()
        request = Request(self.base + path + '/images', body, {'Authorization': 'Bearer ' + self.admin,
                          'Content-Type': 'multipart/form-data; boundary=' + boundary})
        try:
            response = urlopen(request, timeout=10)
        except HTTPError as exc:
            response = exc
        with response:
            data = json.load(response)
            self.assertEqual(response.status, status, data)
            if code:
                self.assertEqual(data['error']['code'], code)
            return data.get('image')

    def test_AC_P5_IMG_01(self):
        for kind in ('PNG', 'JPEG', 'WEBP'):
            result = self.upload(kind)
            self.assertEqual((result['mime_type'], result['width'], result['height']), ('image/' + kind.lower(), 6, 5))
            self.assertRegex(result['url'], r'/default/media/[0-9a-f]{32}\.(png|jpg|webp)$')
        for raw in (b'<svg/>', b'<html>123</html>', b'GIF89a', b'\xff\xd8\xff', b'\x89PNG\r\n\x1a\n', b'RIFF1234WEBP'):
            self.upload(raw=raw, status=400, code='INVALID_IMAGE_FORMAT')
        self.upload(raw=bytes(65537), status=413, code='IMAGE_TOO_LARGE')
        for _ in range(7):
            self.upload()
        self.upload(status=422, code='PRODUCT_IMAGE_LIMIT_EXCEEDED')
        self.assertEqual(len(list((self.media / 'default').iterdir())), 10)
        self.upload(status=403, path=PRODUCT.replace('default', self.sid))

    def test_AC_P5_IMG_02(self):
        version = self.version()
        first, second, third = [self.upload() for _ in range(3)]
        self.assertTrue(first['is_primary'])
        url = PRODUCT + '/images'
        self.api(url + '/reorder', dict(image_ids=[first['id']] * 3), self.admin, 'PUT', 422)
        data = self.api(url + '/reorder', dict(image_ids=[third['id'], first['id'], second['id']],
                        primary_image_id=second['id']), self.admin, 'PUT')
        self.assertEqual(data['gallery_urls'], [third['url'], first['url']])
        self.assertEqual(self.version(), version + 4)
        sku = self.sku(image_url=second['url'])
        self.api(url + '/' + second['id'], token=self.admin, method='DELETE')
        current = self.api(DETAIL)
        self.assertEqual(current['primary_image_url'], third['url'])
        self.assertEqual(current['images'], self.api(url, token=self.admin)['images'])
        self.assertFalse(next(row for row in current['skus'] if row['sku_id'] == sku)['image_url'])
        self.assertEqual(self.version(), version + 6)
        self.assertFalse((self.media / 'default' / second['url'].split('/')[-1]).exists())
        self.assertEqual(self.api(STORE + '/products/P-02')['primary_image_url'], '/static/P-02.svg')

    def test_AC_P5_IMG_02_shared(self):
        image = self.upload()
        url = image['url']
        path = self.media / 'default' / url.split('/')[-1]
        delete = PRODUCT + '/images/' + image['id']
        for refs in (dict(primary_image_url=url), dict(primary_image_url='/static/P-02.svg', gallery_urls=[url]),
                     dict(gallery_urls=[], skus=[SKU, SKU | dict(image_url=url, status='OFF_SHELF')])):
            self.product('P-02', **refs)
            self.api(delete, token=self.admin, method='DELETE', expected=409, code='IMAGE_IN_USE')
            self.assertEqual(self.api(DETAIL)['images'], [image])
            with urlopen(self.base + url, timeout=5) as response:
                self.assertEqual(response.status, 200)
                self.assertEqual(response.read(), path.read_bytes())
        self.product('P-02', skus=[SKU])
        self.api(delete, token=self.admin, method='DELETE')
        self.assertEqual(self.api(DETAIL)['images'], [])
        self.api(url, expected=404)
        self.assertFalse(path.exists())

    def test_AC_P5_IMG_03(self):
        for kind in ('PNG', 'JPEG', 'WEBP'):
            image = self.upload(kind)
            with urlopen(self.base + image['url'], timeout=5) as response:
                for header, expected in {'Content-Type':image['mime_type'], 'Content-Disposition':'inline',
                                         'Cache-Control':'public, max-age=86400, immutable',
                                         'X-Content-Type-Options':'nosniff'}.items():
                    self.assertEqual(response.headers[header], expected)
                self.assertTrue(response.headers['ETag'])
                self.assertEqual(len(response.read()), image['size_bytes'])
        for path in (image['url'].replace('default', self.sid), image['url'].replace('.', '%2e'),
                     STORE + '/media/../merchant.db', STORE + '/media/%2e%2e%2fmerchant.db', STORE + '/media/..%5cfoo'):
            self.assertIn(self.api(path, expected=None)[0], (400, 404))

    def test_AC_P5_SKU_01(self):
        self.product(stock_qty=9, price_cents=600)
        current = self.api(DETAIL)
        self.assertEqual((current['default_sku_id'], current['skus'][0]['price_cents']), (DEFAULT, 600))
        cart = self.cart(item(price=600))
        order = self.api(ORDERS, cart, self.a, expected=201)
        self.assertEqual(order['items'][0]['sku_id'], DEFAULT)
        cart['items'][0]['sku_id'] = DEFAULT
        self.assertTrue(self.api(ORDERS, cart, self.a)['idempotent_replay'])
        self.assertEqual(self.stock(), 8)
        self.api(ORDERS, self.cart(item(), item() | dict(sku_id=DEFAULT)), self.a, expected=422, code='INVALID_ORDER_ITEMS')
        self.product(skus=[SKU, SKU | dict(price_cents=999, is_default=True)])
        self.assertEqual((self.stock(), self.api(DETAIL)['price_cents']), (10, 999))

    def test_AC_P5_SKU_02(self):
        path = PRODUCT + '/skus'
        self.api(path + '/' + DEFAULT, token=self.admin, method='DELETE', expected=409, code='CANNOT_DELETE_LAST_SKU')
        self.api(path, SKU | dict(spec_attrs={'a':'a','b':'b','c':'c'}), self.admin, expected=422)
        sku = self.sku(is_default=True)
        other = self.sku(price_cents=600)
        self.api(path + '/' + other, SKU | dict(status='OFF_SHELF'), self.admin, 'PUT')
        current = self.api(DETAIL)
        self.assertEqual((current['min_price_cents'], current['max_price_cents'], current['stock_qty']), (1200, 8900, 55))
        self.assertEqual((current['default_sku_id'], len(current['skus'])), (sku, 2))
        self.assertEqual(len(self.api(path, token=self.admin)['skus']), 3)
        self.api(path + '/' + sku, token=self.admin, method='DELETE')
        self.assertEqual(self.api(DETAIL)['default_sku_id'], DEFAULT)
        for _ in range(18):
            self.sku()
        self.api(path, SKU, self.admin, expected=422, code='SKU_LIMIT_EXCEEDED')

    def test_AC_P5_SKU_02_last_active(self):
        self.sku(status='OFF_SHELF', sort_order=1)
        body = self.sku_snapshot()
        before = self.api(DETAIL)
        self.api(PRODUCT + '/skus/' + DEFAULT, token=self.admin, method='DELETE',
                 expected=409, code='CANNOT_DELETE_LAST_SKU')
        self.api(PRODUCT, body | dict(skus=body['skus'][1:]), self.admin, 'PUT', 409, 'CANNOT_DELETE_LAST_SKU')
        self.assertEqual(self.api(DETAIL), before)
        self.assertEqual((before['default_sku_id'], before['skus_count']), (DEFAULT, 1))
        self.assertEqual(self.query('SELECT retired,status,is_default FROM product_skus WHERE sku_id=?', (DEFAULT,)),
                         [dict(retired=0, status='ACTIVE', is_default=1)])
        order = self.api(ORDERS, self.cart(item()), self.a, expected=201)
        self.assertEqual(order['items'][0]['sku_id'], DEFAULT)

    def test_AC_P5_SKU_02_bulk_off_shelf(self):
        self.sku(status='OFF_SHELF', sort_order=1)
        body = self.sku_snapshot()
        body['skus'][0]['status'] = 'OFF_SHELF'
        self.api(PRODUCT, body, self.admin, 'PUT')
        self.assertEqual(self.query('SELECT retired,status FROM product_skus WHERE sku_id=?', (DEFAULT,)),
                         [dict(retired=0, status='OFF_SHELF')])

    def test_AC_P5_SKU_02_bulk_successor(self):
        self.sku(status='OFF_SHELF', sort_order=1)
        active = self.sku(sort_order=2)
        body = self.sku_snapshot()
        body['skus'].pop(0)
        self.api(PRODUCT, body, self.admin, 'PUT')
        self.assertEqual(self.api(DETAIL)['default_sku_id'], active)

    def test_AC_P5_SKU_02_successor(self):
        self.sku(status='OFF_SHELF', sort_order=1)
        active = self.sku(sort_order=2)
        version = self.version()
        self.api(PRODUCT + '/skus/' + DEFAULT, token=self.admin, method='DELETE')
        data = self.api(DETAIL)
        self.assertEqual((data['default_sku_id'], data['price_cents'], data['stock_qty'], self.version()),
                         (active, 1200, 5, version + 1))
        order = self.api(ORDERS, self.cart(item(price=1200)), self.a, expected=201)
        self.assertEqual(order['items'][0]['sku_id'], active)

    def test_AC_P5_SKU_02_off_shelf(self):
        current = DEFAULT
        for bulk in (False, True):
            active = self.sku()
            off = SKU | dict(status='OFF_SHELF', is_default=True)
            if bulk:
                version = self.api(DETAIL)['skus'][0]['version']
                self.product(skus=[off | dict(sku_id=current, version=version), SKU | dict(sku_id=active)])
            else:
                self.api(PRODUCT + '/skus/' + current, off, self.admin, 'PUT')
            self.assertEqual(self.api(DETAIL)['default_sku_id'], active)
            order = self.api(ORDERS, self.cart(item(price=1200)), self.a, expected=201)
            self.assertEqual(order['items'][0]['sku_id'], active)
            current = active

    def check_sold_snapshot(self, variant):
        sku = self.sku(stock_qty=1)
        body = self.sku_snapshot()
        default, target = body['skus']
        self.assertEqual((target['sku_id'], target['stock_qty'], target['version']), (sku, 1, 1))
        line = item(price=1200) | dict(sku_id=sku)
        self.api(ORDERS, self.cart(line), self.a, expected=201)
        sql = 'SELECT stock_qty,version FROM product_skus WHERE sku_id=?'
        self.assertEqual(self.query(sql, (sku,)), [dict(stock_qty=0, version=2)])
        if variant in ('missing', 'missing_all'):
            target.pop('version')
            if variant == 'missing_all':
                default.pop('version')
        elif variant == 'null':
            target['version'] = None
        self.api(PRODUCT, body, self.admin, 'PUT', 409, 'SKU_VERSION_CONFLICT')
        self.assertEqual(self.query(sql, (sku,)), [dict(stock_qty=0, version=2)])
        self.api(ORDERS, self.cart(line), self.a, expected=409, code='INSUFFICIENT_STOCK')
        self.assertEqual(self.query('SELECT sum(qty) n FROM order_items WHERE sku_id=?', (sku,)), [dict(n=1)])

    def test_AC_P5_SKU_03_missing_version(self):
        self.check_sold_snapshot('missing')

    def test_AC_P5_SKU_03_missing_all_versions(self):
        self.check_sold_snapshot('missing_all')

    def test_AC_P5_SKU_03_null_version(self):
        self.check_sold_snapshot('null')

    def test_AC_P5_SKU_03_stale_version(self):
        self.check_sold_snapshot('stale')

    def test_AC_P5_SKU_03_stock_update(self):
        body = self.sku_snapshot()
        target = body['skus'][0]
        target['stock_qty'] += 1
        self.api(PRODUCT, body, self.admin, 'PUT')
        self.assertEqual(self.stock(), target['stock_qty'])
        self.api(PRODUCT, body, self.admin, 'PUT', 409, 'SKU_VERSION_CONFLICT')
        target.pop('version')
        self.api(PRODUCT, body, self.admin, 'PUT')

    def test_AC_P5_SKU_03_category(self):
        sku = self.sku(stock_qty=1)
        body = self.sku_snapshot()
        skus = body['skus']
        line = item(price=1200) | dict(sku_id=sku)
        self.api(ORDERS, self.cart(line), self.a, expected=201)
        before = self.api(DETAIL)
        self.assertEqual((before['skus'][1]['stock_qty'], before['skus'][1]['version']), (0, skus[1]['version'] + 1))
        version = self.version()
        path = PRODUCT + '/category'
        self.api(path, dict(category=' 茶具 '), self.admin, 'PUT')
        after = self.api(DETAIL)
        self.assertEqual((after['category'], self.version()), ('茶具', version + 1))
        self.assertEqual((after['skus'], after['stock_qty'], after['version']),
                         (before['skus'], before['stock_qty'], before['version']))
        self.api(ORDERS, self.cart(line), self.a, expected=409, code='INSUFFICIENT_STOCK')
        self.assertEqual(self.query('SELECT sum(qty) n FROM order_items WHERE sku_id=?', (sku,)), [dict(n=1)])
        self.api(PRODUCT, body, self.admin, 'PUT', 409, 'SKU_VERSION_CONFLICT')
        for invalid in ('2', True):
            skus[1]['version'] = invalid
            self.api(PRODUCT, body, self.admin, 'PUT', 422, 'VALIDATION_ERROR')
        self.assertEqual(self.api(DETAIL), after)
        skus[1].update(stock_qty=0, version=after['skus'][1]['version'])
        self.api(PRODUCT, body, self.admin, 'PUT')
        self.assertEqual(self.api(DETAIL)['skus'][1]['version'], skus[1]['version'] + 1)

    def test_AC_P5_CAT_01_update(self):
        path = PRODUCT + '/category'
        self.api(path, dict(category='  '), method='PUT', headers={'X-Agent-Token':self.admin})
        self.assertEqual(self.api(DETAIL)['category'], '其他')
        self.api(path, dict(category='分类'), method='PUT', expected=401)
        self.api(path, dict(category='分类'), self.branch, 'PUT', 403)
        for body in ({}, dict(category='a\n'), dict(category='a'*31), dict(category='', stock_qty=1)):
            self.api(path, body, self.admin, 'PUT', 422)

    def test_AC_P5_SKU_03(self):
        sku = self.sku(stock_qty=1, image_url='/sku.png')
        address = self.address()
        version = self.version()
        gate = threading.Barrier(10)
        def order(index):
            payload = self.cart(item(price=1200) | dict(sku_id=sku), address=address)
            gate.wait(timeout=10)
            return self.api(ORDERS, payload, self.a, expected=None)
        with ThreadPoolExecutor(10) as pool:
            results = list(pool.map(order, range(10)))
        self.assertEqual(sorted(status for status, result in results), [201] + [409] * 9)
        for status, result in results:
            if status == 201:
                number = result['order_no']
            else:
                error = result['error']
                self.assertEqual((error['code'], error['details']['sku_id'], error['details']['available_stock']),
                                 ('INSUFFICIENT_STOCK', sku, 0))
        self.assertEqual(self.stock(), 50)
        self.assertEqual(self.version(), version)
        self.assertEqual(self.query('SELECT stock_qty FROM product_skus WHERE sku_id=?', (sku,))[0]['stock_qty'], 0)
        changed = self.api(ORDERS, self.cart(item(price=100) | dict(sku_id=sku)), self.a, expected=409, code='PRICE_CHANGED')
        self.assertEqual(changed['error']['details']['sku_id'], sku)
        self.api(PRODUCT + '/skus/' + sku, token=self.admin, method='DELETE')
        line = self.order(number)['items'][0]
        self.assertEqual((line['sku_id'], line['sku_name_snapshot'], line['sku_image_snapshot']), (sku, SKU['spec_name'], '/sku.png'))
        self.api(ORDERS + '/' + number + '/cancel', {}, self.a)
        self.assertEqual(self.stock(), 50)

    def test_AC_P5_SKU_02_stock_only(self):
        sku = self.sku()
        version = self.version()
        self.api(PRODUCT + '/skus/' + sku, SKU | dict(stock_qty=8), self.admin, 'PUT')
        self.assertEqual((self.stock(), self.version()), (58, version))
        self.api(PRODUCT + '/skus/' + sku, SKU | dict(price_cents=300), self.admin, 'PUT')
        self.assertEqual((self.api(DETAIL)['price_cents'], self.version()), (300, version + 1))
        self.api(PRODUCT + '/skus/' + sku, SKU | dict(status='OFF_SHELF'), self.admin, 'PUT')
        self.api(PRODUCT + '/skus/' + DEFAULT, SKU | dict(status='OFF_SHELF', price_cents=500), self.admin, 'PUT')
        self.assertEqual((self.api(DETAIL)['price_cents'],self.stock()), (500, 0))

    def test_AC_P5_SKU_04(self):
        sku = self.sku(price_cents=4450)
        for mode in ('cancel', 'timeout', 'refund', 'return'):
            version = self.api(DETAIL)['skus'][1]['version']
            cart = self.cart(item(price=4450, qty=2) | dict(sku_id=sku))
            number = self.api(ORDERS, cart, self.a, expected=201)['order_no']
            self.assertEqual(self.stock(), 53)
            if mode == 'cancel':
                self.api(ORDERS + '/' + number + '/cancel', {}, self.a)
            elif mode == 'timeout':
                self.due(number)
                self.assertEqual(self.order(number)['status'], 'CANCELED')
            else:
                self.simulate(self.create('SANDBOX', number)['intent_id'])
                self.assertEqual(self.api(DETAIL)['sold_count'], 2)
                if mode == 'return':
                    self.ship(number)
                    sale = self.apply(number, True)['after_sale_no']
                    self.review(sale, APPROVE | dict(return_address=ADDRESS))
                    self.api(f'{SALES}/{sale}/return-shipment', RETURN, self.a)
                    self.review(sale, APPROVE, 'confirm-return')
                else:
                    self.review(self.apply(number)['after_sale_no'])
            product = self.api(DETAIL)
            self.assertEqual((product['stock_qty'], product['sold_count']), (55, 0))
            self.assertEqual([row['stock_qty'] for row in product['skus']], [50, 5])
            self.assertEqual(product['skus'][1]['version'], version + 2)

    def test_AC_P5_CAT_01(self):
        for index, price in enumerate([100, 300, 200], 1):
            code = f'P-0{index}'
            self.product(code, category='  茶具  ' if index < 3 else '生活', name='礼盒'+str(index),
                         price_cents=price, stock_qty=int(index != 2), summary='Intro'+str(index))
            self.query('UPDATE products SET created_at=?,updated_at=?,sold_count=? WHERE code=?',
                       (str(index), str(index), 4-index, code))
        def listing(**params):
            return self.api(STORE + '/products?' + urlencode(params))
        for sort, order in [('default','312'), ('price_asc','132'), ('price_desc','231'), ('sales_desc','123'), ('newest','321')]:
            self.assertEqual([row['code'] for row in listing(sort=sort)['items']], ['P-0' + num for num in order])
        self.sku()
        for keyword in ('云白','礼盒1','intro1','p-01'):
            self.assertEqual(listing(q=keyword, category='茶具')['total'], 1)
        first, second = [listing(category='茶具', sort='price_asc', page=page, page_size=1) for page in (1,2)]
        self.assertTrue(first['has_more'])
        self.assertFalse(second['has_more'])
        self.assertNotEqual(first['items'], second['items'])
        self.assertEqual(first['categories'], [dict(name='茶具', product_count=2), dict(name='生活', product_count=1)])
        self.product('P-03', status='OFF_SHELF')
        categories = self.api(STORE + '/categories')
        self.assertEqual(categories['total_products'], 2)
        self.assertEqual(self.api('/mall')['categories'], categories['categories'])
        for query in ('sort=other','page=0','page_size=51','q=' + 'a'*61):
            self.api(STORE + '/products?' + query, expected=422)
        for category in ('a'*31, 'bad\nvalue'):
            self.api(PRODUCT, dict(name='商品', category=category, price_cents=100,stock_qty=2,status='ACTIVE'),
                     self.admin, 'PUT', 422)

    def test_AC_P5_CAT_02(self):
        queries = ["products WHERE status='ACTIVE' AND category='3' ORDER BY price_cents,code",
                   "products WHERE status='ACTIVE' AND category='3' ORDER BY sold_count DESC,updated_at DESC,code",
                   "products WHERE status='ACTIVE' ORDER BY created_at DESC,code",
                   "product_images WHERE product_code='3' ORDER BY is_primary DESC,sort_order,id",
                   "product_images WHERE product_code='3' AND is_primary=1 ORDER BY id",
                   "product_skus WHERE product_code='3' AND status='ACTIVE' ORDER BY sort_order,sku_id",
                   "product_skus WHERE product_code='3' AND is_default=1",
                   "cart_items WHERE store_id='default' AND customer_id='3' ORDER BY updated_at DESC"]
        with self.merchant.database() as db:
            db.executescript("""
                CREATE TEMP TABLE seed AS WITH RECURSIVE seq(num) AS (VALUES(1) UNION ALL SELECT num+1 FROM seq WHERE num<1200)
                    SELECT num,printf('2026-01-%02d',1+num%28) stamp FROM seq;
                INSERT INTO products(code,name,status,category,price_cents,sold_count,created_at,updated_at)
                    SELECT num,num,CASE num%2 WHEN 0 THEN 'OFF_SHELF' ELSE 'ACTIVE' END,num%13,num,num%200,stamp,stamp FROM seed;
                INSERT INTO product_images(id,product_code,file_name,url,mime_type,size_bytes,sha256,is_primary,created_at,updated_at)
                    SELECT num,num,num,'','image/png',1,'',1,stamp,stamp FROM seed;
                INSERT INTO product_skus(sku_id,product_code,spec_name,price_cents,is_default,created_at,updated_at)
                    SELECT num,num,'规格',num,1,stamp,stamp FROM seed;
                INSERT INTO cart_items(store_id,customer_id,product_code,sku_id,qty,created_at,updated_at)
                    SELECT 'default',num%37,num,num,1,stamp,stamp FROM seed;
                ANALYZE;
            """)
            for query, definition in zip(queries, self.migration.CATALOG_INDEXES, strict=True):
                index = definition.split(' ON ')[0].split()[-1]
                plan = ' '.join(row[3] for row in db.execute('EXPLAIN QUERY PLAN SELECT * FROM ' + query + ' LIMIT 20'))
                self.assertIn(index, plan)
                self.assertIn('SEARCH ', plan)
                self.assertNotRegex(plan, 'SCAN |TEMP B-TREE')
                print(plan)

    def test_AC_P5_CART_01(self):
        path = CART + '/items/' + DEFAULT
        self.api(CART, expected=401)
        self.api(path, dict(qty=2), self.a, 'PUT')
        self.api(path, dict(delta=1), self.a, 'PUT')
        self.api(path, dict(qty=51), self.a, 'PUT', 409, 'INSUFFICIENT_STOCK')
        self.api(path, dict(qty=2, delta=1), self.a, 'PUT', 422)
        self.api(CART + '/selection', dict(selected=False), self.a, 'PATCH')
        self.assertFalse(self.api(CART, token=self.b)['valid_items'])
        self.assertFalse(self.api(CART.replace('default', self.sid), token=self.a)['valid_items'])
        self.api(path, token=self.b, method='DELETE')
        self.product(price_cents=500, stock_qty=2)
        token = self.api(CUSTOMER + '/login', dict(phone=USER['phone'], password=USER['password']))['access_token']
        row, = self.api(CART, token=token)['valid_items']
        self.assertEqual((row['qty'],row['selected'],row['unit_price_cents'],row['available_stock'],row['qty_exceeds_stock']),
                         (3,False,500,2,True))
        self.api(path, token=token, method='DELETE')
        self.assertEqual(self.api(path, token=token, method='DELETE')['total_qty'], 0)

    def test_AC_P5_CART_02(self):
        sku = self.sku()
        off, empty, large = self.sku(status='OFF_SHELF'), self.sku(stock_qty=0), self.sku(stock_qty=120)
        version = self.version()
        self.api(CART + '/items/' + sku, dict(qty=3, selected=False), self.a, 'PUT')
        items = [dict(product_code='P-01', sku_id=identifier, qty=qty) for identifier,qty in
                 [(sku,4),(off,1),(empty,2),(large,99),(large,1),('dirty',1)]]
        result = self.api(CART + '/merge', dict(items=items), self.a)
        self.assertEqual([warning['reason'] for warning in result['warnings']],
                         ['CLAMPED_TO_STOCK','SKU_OFF_SHELF','OUT_OF_STOCK','CLAMPED_TO_LIMIT','SKU_DELETED'])
        self.assertEqual(result['warnings'][0]['final_qty'], 5)
        self.assertEqual(result['cart']['selected_subtotal_cents'], 104*1200)
        self.assertFalse(any(row['selected'] for row in result['cart']['invalid_items']))
        self.assertEqual(self.version(), version)
        self.api(CART + '/merge', dict(items=items*17), self.a, expected=422)
        self.api(PRODUCT + '/skus/' + large, token=self.admin, method='DELETE')
        self.assertIn('SKU_DELETED', [row['invalid_reason'] for row in self.api(CART, token=self.a)['invalid_items']])
        reply = self.api(CART + '/invalid', token=self.a, method='DELETE')
        self.assertEqual((reply['removed_count'],reply['cart']['total_qty']), (3,5))
        self.product(status='OFF_SHELF')
        self.assertEqual(self.api(CART, token=self.a)['invalid_items'][0]['invalid_reason'], 'PRODUCT_OFF_SHELF')

    def test_AC_P5_CART_03(self):
        sku = self.sku()
        self.api(CART + '/merge', dict(items=[dict(product_code='P-01', qty=1),
                 dict(product_code='P-01', sku_id=sku, qty=1, selected=False)]), self.a)
        self.api(ORDERS, self.cart(item(),item('P-02',51,6900)), self.a, expected=409)
        self.assertEqual(self.api(CART, token=self.a)['total_qty'], 2)
        cart = self.cart()
        self.api(ORDERS, cart, self.a, expected=201)
        row, = self.api(CART, token=self.a)['valid_items']
        self.assertEqual((row['sku_id'],row['selected']), (sku,False))
        self.api(CART + '/items/' + DEFAULT, dict(qty=1), self.a, 'PUT')
        self.api(ORDERS, cart, self.a)
        self.assertEqual(self.api(CART, token=self.a)['total_qty'], 2)

    def test_AC_P5_FIX_01(self):
        old = gateway.MockGateway.wechat
        started = threading.Event()
        def slow(handler, case, raw):
            started.set()
            time.sleep(1.5)
            return old(handler, case, raw)
        def measure(label, action):
            started.clear()
            cart = self.cart()
            branch = ORDERS.replace('default', self.sid)
            order = self.api(branch, self.cart(item('P-90')), self.a, expected=201)['order_no']
            writes = [lambda: self.api(ORDERS, cart, self.a, expected=201),
                      lambda: self.api(CART + '/items/' + DEFAULT, dict(qty=1), self.a, 'PUT'),
                      lambda: self.api(f'{branch}/{order}/payment-intents', dict(provider='SANDBOX', client_request_id=uuid4().hex),
                                       self.a, expected=201)]
            def timed(fn):
                begin = time.perf_counter()
                fn()
                return round((time.perf_counter() - begin) * 1000, 2)
            with ThreadPoolExecutor(4) as pool:
                task = pool.submit(action)
                self.assertTrue(started.wait(5))
                elapsed = list(pool.map(timed, writes))
                print(label, elapsed)
                self.assertLess(max(elapsed), 300)
                self.assertFalse(task.done())
                return task.result()
        number = self.place()
        with patch.object(gateway.MockGateway, 'wechat', slow):
            row = measure('prepay', lambda: self.create(gateway.WX, number))
            self.assertEqual(measure('sync', lambda: self.sync(row))['order_status'], 'PAID')
            sale = self.apply(number)['after_sale_no']
            self.pending = True
            refund = measure('refund', lambda: self.review(sale))['refund']
            self.assertEqual(refund['status'], 'PENDING')
            path = RECON + '/refunds/' + refund['refund_id'] + '/sync'
            self.assertEqual(measure('refund-query', lambda: self.api(path, {}, self.admin))['status'], 'SUCCEEDED')
        self.assertEqual(self.order(number)['status'], 'REFUNDED')
        self.assertEqual(self.count('payment_ownership'), 7)
        self.cli('preflight_check', '--env', 'development', '--json')

    def test_AC_P5_FIX_01_prepay_retry(self):
        number, key = self.place(), uuid4().hex
        self.fault = 'disconnect'
        self.create(gateway.WX, number, key, 503, 'PAYMENT_PROVIDER_UNAVAILABLE')
        self.assertEqual(self.query('SELECT status FROM payment_intents')[0]['status'], 'FAILED')
        self.fault = None
        self.assertEqual(self.create(gateway.WX, number, key, 200)['status'], 'CREATED')
        self.assertEqual(self.count('payment_ownership'), 1)

    def test_AC_P5_FIX_02(self):
        for both in (False, True):
            self.trade = uuid4().hex
            number = self.place()
            old = self.create(gateway.WX, number)
            new = self.create(gateway.ALI, number)
            self.create('SANDBOX', number)
            self.ali_state = 'TRADE_SUCCESS' if both else 'WAIT_BUYER_PAY'
            if not both:
                with patch.dict(os.environ, RAG_PAYMENT_SYNC_MAX_INTENTS='1'):
                    self.assertEqual(self.sync(old)['checked_intent_count'], 1)
            original = self.wx_payment
            with patch.object(self, 'wx_payment', side_effect=lambda ref: original(ref) | dict(transaction_id=uuid4().hex)):
                result = self.sync(old)
            self.assertEqual((result['order_status'], result['checked_intent_count']), ('PAID', 2))
            self.assertEqual(result['matched_intent_ids'], ([new['intent_id']] if both else []) + [old['intent_id']])
            if both:
                self.assertEqual(result['duplicate_payment']['status'], 'DUPLICATE_PAID_PENDING_REFUND')
                self.assertEqual(self.query('SELECT trigger_source FROM refund_transactions')[0]['trigger_source'],
                                 'SYSTEM_DUPLICATE_PAYMENT')
                self.assertGreater(self.summary()['exception_count'], 0)
        self.assertEqual(self.api(DETAIL)['sold_count'], 2)

    def test_AC_P5_FIX_04(self):
        script = gateway.ROOT / 'scripts' / 'dev_start.py'
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0))
            port = str(sock.getsockname()[1])
            def check(*args, ok=False, flags=()):
                result = subprocess.run([sys.executable, '-B', *flags, script, '--check-only', '--port', port, *args],
                                        capture_output=True, encoding='utf-8', timeout=15, env=os.environ | {'PYTHONUTF8':'1'})
                self.assertEqual(result.returncode == 0, ok, result.stderr)
                return result.stdout + result.stderr
            self.assertIn('端口', check('--data-dir', self.root))
        self.assertIn('pip install', check(flags=['-S']))
        self.assertIn('Git', check('--data-dir', gateway.ROOT))
        self.assertIn('检查通过', check('--data-dir', self.root, ok=True))
        self.assertIn('0.0.0.0', check('--data-dir', self.root, '--allow-lan', ok=True))
        with patch.dict(os.environ, RAG_ENV='production'):
            self.assertIn('仅允许开发环境', check('--data-dir', self.root))

    def test_AC_P5_OPS_01(self):
        self.api('/auth/register', dict(username='another',password=secrets.token_hex(14),name='二店'), expected=201)
        number = self.place()
        self.simulate(self.create('SANDBOX', number)['intent_id'])
        picture = self.upload()['url'].split('/')[-1]
        path = self.media / 'default' / picture
        original = path.read_bytes()
        stores = sorted(self.root.glob('merchant*.db'))
        self.assertEqual(len(stores), 3)
        for store in stores:
            with self.merchant.database(store) as db:
                db.execute('DROP TRIGGER bump_products_UPDATE')
                for definition in self.migration.CATALOG_INDEXES[:3]:
                    db.execute('DROP INDEX ' + definition.split()[1])
                for table in ('product_skus','product_images','cart_items'):
                    db.execute('DROP TABLE ' + table)
                for table, fields in [('products',['category','sold_count']),('order_items',['sku_id','sku_name_snapshot','sku_image_snapshot'])]:
                    for field in fields:
                        db.execute(f'ALTER TABLE {table} DROP COLUMN {field}')
                db.execute("UPDATE store_meta SET value='4' WHERE key='schema_version'")
        for store in self.root.glob('*.db'):
            self.query('PRAGMA user_version=4', path=store)
        def dump():
            result = {}
            for database in self.root.glob('*.db'):
                with self.merchant.database(database) as db:
                    db.row_factory = None
                    result[database.name] = list(db.iterdump())
            return result
        before, hashes = dump(), self.hashes()
        manifest = Path(self.cli('db_backup', '--verify', '--include-media', '--output-dir', self.root / 'backup')['manifest'])
        options = ['--manifest', manifest, '--include-media']
        self.cli('db_verify', *options, '--json')
        copy = manifest.parent / 'media' / 'default' / picture
        copy.write_bytes(b'corrupt')
        self.cli('db_verify', *options, ok=False)
        self.cli('db_rollback', *options, '--confirm-restore', ok=False)
        copy.write_bytes(original)
        plan = self.cli('db_migrate','--dry-run')['changes']
        self.assertEqual(hashes, self.hashes())
        apply = ['db_migrate','--apply','--backup-manifest',manifest]
        self.assertEqual(self.cli(*apply)['changes'], plan)
        self.assertEqual(plan['main']['catalog'], dict(created=True,backfilled=3))
        updated = dump()
        changes = self.cli(*apply)['changes']
        self.assertEqual(changes['main']['catalog'], dict(created=False, backfilled=0))
        self.assertEqual(updated, dump())
        self.assertEqual(self.api(DETAIL)['sold_count'], 1)
        self.assertEqual(self.api(DETAIL)['default_sku_id'], DEFAULT)
        self.product(stock_qty=42, price_cents=8900)
        self.place()
        self.assertEqual(self.stock(), 41)
        with patch.dict(os.environ, self.production_config()):
            self.cli('preflight_check','--env','production','--json')
        path.unlink()
        hashes = self.hashes()
        self.cli('db_rollback', *options,'--dry-run')
        self.assertEqual(hashes, self.hashes())
        self.cli('db_rollback', *options,'--confirm-restore')
        self.assertEqual(path.read_bytes(), original)
        self.assertEqual(before, dump())

    def test_AC_P5_OPS_01_media_recovery(self):
        image = self.upload()
        path = self.media / 'default' / image['url'].split('/')[-1]
        original = path.read_bytes()
        manifest = self.cli('db_backup','--verify','--output-dir',self.root / 'backups')['manifest']
        path.write_bytes(b'damaged')
        self.cli('db_backup','--verify','--output-dir',self.root / 'backups',ok=False)
        self.cli('db_rollback','--manifest',manifest,'--confirm-restore')
        self.assertEqual(path.read_bytes(), original)
        self.assertEqual(self.api(DETAIL)['primary_image_url'], image['url'])

    def test_AC_P5_OPS_01_preflight(self):
        args = ['preflight_check','--env','production','--json']
        repo = self.root / 'repo'
        (repo / '.git').mkdir(parents=True)
        with patch.dict(os.environ, self.production_config()):
            for key, bad in [('RAG_MEDIA_DIR', str(repo)), ('RAG_MEDIA_DIR', ''), ('RAG_MEDIA_MAX_BYTES','65535'),
                             ('RAG_MEDIA_MAX_BYTES','10485761'), ('RAG_PAYMENT_SYNC_MAX_INTENTS','11'),
                             ('RAG_PAYMENT_SYNC_MAX_INTENTS','0')]:
                with patch.dict(os.environ, {key:bad}):
                    self.assertIn(key, self.cli(*args, ok=False)['errors'])
            for definition in self.migration.CATALOG_INDEXES[4:7:2]:
                name = definition.split()[2]
                self.query('DROP INDEX ' + name)
                self.query('CREATE ' + definition.replace('=1','=0'))
                self.assertIn('main_db_invalid', self.cli(*args, ok=False)['errors'])
                self.query('DROP INDEX ' + name)
                self.query('CREATE ' + definition)
            self.query('ALTER TABLE cart_items RENAME TO old_cart')
            self.query('CREATE TABLE cart_items AS SELECT * FROM old_cart')
            self.assertIn('main_db_invalid', self.cli(*args, ok=False)['errors'])


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as temp, patch.dict(os.environ, environment(Path(temp))):
        unittest.main(verbosity=2)
