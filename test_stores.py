import io
import json
import os
import socket
import tempfile
import threading
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.request import Request, urlopen

import uvicorn

import app
import merchant


class StoreIsolationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        env = patch.dict(os.environ, {
            "RAG_MERCHANT_DB": str(Path(tmp.name) / "merchant.db"),
            "RAG_TICKETS_DB": str(Path(tmp.name) / "tickets.db"),
            "RAG_AGENT_TOKEN": "original-store-only", "RAG_MODEL_URL": "",
        })
        env.start()
        cls.addClassCleanup(env.stop)
        sock = socket.socket()
        sock.bind(("127.0.0.1", 0))
        cls.base = f"http://127.0.0.1:{sock.getsockname()[1]}"
        server = uvicorn.Server(uvicorn.Config(app.app, log_level="error"))
        thread = threading.Thread(target=server.run, kwargs={"sockets":[sock]}, daemon=True)
        thread.start()
        cls.addClassCleanup(thread.join, 5)
        cls.addClassCleanup(setattr, server, "should_exit", True)
        for _ in range(200):
            if server.started:
                break
            time.sleep(0.02)
        else:
            raise RuntimeError("隔离服务未启动")
        cls.original = cls.api("/auth/login", {"username":"default","password":"original-store-only"})["token"]
        cls.users = []
        for i in range(3):
            phone = f"1390000000{i}"
            customer = cls.api("/api/v1/customer/register", {"phone":phone, "password":"test1234"}, expected=201)
            user = customer["access_token"]
            address = cls.api("/api/v1/customer/addresses", dict(recipient_name="测试", recipient_phone=phone,
                              province="浙江", city="杭州", district="西湖", detail_address="测试路一号"),
                              customer=user, expected=201)
            cls.users.append((user, address["id"]))
        cls.shops = []
        for i, price in enumerate([38, 52]):
            data = {"username":f"store_{i}", "name":f"测试店{i}", "password":"Test pass1234"}
            token = cls.api("/auth/register", data, expected=201)["token"]
            store = cls.api("/admin/api/store", token=token)
            assert not any(store[k] for k in ("articles", "products", "orders"))
            cls.shops.append((token, "?store="+store["id"]))
            cls.api("/admin/api/products", {"new":{"name":"茶杯","specs":{"售价":f"{price} 元"}}},token)
            for title, text, scope in [
                ("退货期限", f"本店支持 {i+7} 天退货。", "public"),
                ("发票申请", f"请在窗口 {i+1} 申请发票。", "public"),
                ("内部备注", f"内部信息{i}", "internal")
            ]:
                cls.api("/admin/api/articles/new", {"title":title,"text":text,"visibility":scope},token,"PUT")

    @classmethod
    def api(cls, path, data=None, token=None, method=None, expected=200, conversation=None, customer=None, ticket=None):
        headers = {"Content-Type":"application/json"}
        if customer:
            headers["Authorization"] = "Bearer " + customer
        if ticket:
            headers["X-Ticket-Token"] = ticket
        if token:
            headers["X-Agent-Token"] = token
        if conversation:
            headers["X-Conversation-Token"] = conversation
        req = Request(cls.base+path, data=json.dumps(data).encode() if data is not None else None,
                      headers=headers, method=method)
        try:
            response = urlopen(req, timeout=10)
        except HTTPError as error:
            response = error
        with response:
            if response.status != expected:
                raise AssertionError(f"{path}: HTTP {response.status} (expected {expected})")
            if response.headers.get_content_type() == "application/json":
                return json.load(response)
            return response.read().decode()

    def test_mall_checkout_and_shipping(self):
        (a, address), (b, _) = self.users[:2]
        token, query = self.shops[0]
        other = self.shops[1][1]
        catalog = self.api("/mall"+query, customer=a)
        self.assertEqual(catalog["products"][0]["cents"], 3800)
        cart = {"client_request_id":"c"*32, "address_id":address,
                "items":[{"product_code":"P-01","qty":2,"expected_unit_price_cents":3800}]}
        self.api("/mall/orders"+query, cart, expected=401)
        placed = self.api("/mall/orders"+query, cart, customer=a, expected=201)
        self.assertEqual(placed | {"idempotent_replay":True}, self.api("/mall/orders"+query, cart, customer=a))
        self.assertEqual(placed["payable_cents"], 7600)
        orders = self.api("/mall"+query, customer=a)["orders"]
        self.assertEqual(len(orders), 1)
        number = orders[0]["number"]
        self.assertEqual(self.api("/mall"+query, customer=b)["orders"], [])
        self.assertEqual(self.api("/mall"+other, customer=a)["orders"], [])
        self.assertEqual(self.api("/demo/shop"+query)["orders"], [])
        self.api("/admin/api/orders/"+number, {"status":"运输中", "tracking":"SF12345678",
                 "events":["已揽收"], "carrier":"顺丰"}, token, "PUT", 409)
        with merchant.database(merchant.Store(query.split("=")[1]).db_path) as db:
            db.execute("UPDATE orders SET status='PAID' WHERE order_no=?", (number,))
        self.api("/admin/api/orders/"+number, {"status":"IN_TRANSIT", "tracking":"SF12345678",
                 "events":["已揽收"], "carrier":"顺丰"}, token, "PUT")
        message = {"question":"查物流 "+number}
        self.assertEqual(self.api("/chat"+query, message, customer=a)["shipment"]["events"], ["已揽收"])
        for suffix, customer in [(other,a),(query,b),(query,None)]:
            self.assertNotIn("shipment", self.api("/chat"+suffix, message, customer=customer))
        self.assertNotIn("shipment", self.api("/chat"+query, {"question":"SF12345678"}, customer=b))

    def test_mall_rejects_invalid_cart_atomically(self):
        customer, address = self.users[2]
        item = {"product_code":"P-01","qty":1,"expected_unit_price_cents":8900}
        for changes, status in [({"product_code":"P-99"},404), ({"expected_unit_price_cents":1},409), ({"qty":0},422)]:
            cart = {"client_request_id":"e"*32, "address_id":address,
                    "items":[{"product_code":"P-02","qty":1,"expected_unit_price_cents":6900}, item | changes]}
            self.api("/mall/orders", cart, customer=customer, expected=status)
        self.assertEqual(self.api("/mall", customer=customer)["orders"], [])

    def test_mall_unpublished_and_changed_prices(self):
        customer, address = self.users[2]
        token = self.original
        sku = "P-88"
        product = {"name":"小茶壶","specs":{"售价":"￥19.90"}}
        self.api("/admin/api/products", {sku:product}, token)
        def price():
            products = self.api("/mall", customer=customer)["products"]
            return next((p["cents"] for p in products if p["id"] == sku), None)
        self.assertEqual(price(), 1990)
        cart = {"client_request_id":"1"*32, "address_id":address,
                "items":[{"product_code":sku,"qty":1,"expected_unit_price_cents":1990}]}
        for value in ["20 元", "面议"]:
            product["specs"]["售价"] = value
            self.api("/admin/api/products/"+sku, product, token, "PUT")
            self.api("/mall/orders", cart, customer=customer, expected=409)
        self.assertIsNone(price())
        product["specs"]["售价"] = "19.90 元"
        self.api("/admin/api/products/"+sku, product | {"active":False}, token, "PUT")
        self.assertIsNone(price())
        self.api("/mall/orders", cart, customer=customer, expected=409)

    def test_registration_login_and_logout(self):
        user = {"username":"STORE_0","password":"Test pass1234"}
        self.api("/auth/register", {**user,"name":"重复"}, expected=409)
        self.api("/auth/login", {**user,"password":"incorrect"}, expected=401)
        self.api("/auth/register", {**user,"name":"短密码","password":"123"}, expected=422)
        token = self.api("/auth/login",user)["token"]
        self.assertEqual(self.api("/admin/api/store",token=token)["name"],"测试店0")
        self.api("/auth/logout",{},token)
        self.api("/admin/api/store",token=token,expected=401)
        expired = self.api("/auth/login",user)["token"]
        with merchant.database() as db:
            db.execute("UPDATE sessions SET expires=0 WHERE token_hash=?", (merchant.session_digest(expired),))
            row = db.execute("SELECT salt,password_hash FROM accounts WHERE username='store_0'").fetchone()
            self.assertNotIn(user["password"].encode(),row["password_hash"])
            self.assertGreaterEqual(len(row["salt"]),16)
        self.api("/admin/api/store", token=expired, expected=401)

    def test_concurrent_answers_and_sources(self):
        def ask(n):
            i = n % 2
            token, query = self.shops[i]
            result = self.api("/chat"+query, {"question":"茶杯多少钱"})
            self.assertIn(["38 元","52 元"][i],result["answer"])
            self.assertIn(result["answer"].splitlines()[-1],self.api(result["citations"][0]["source"]))
            self.assertIn(f"{i+7} 天",self.api("/chat"+query,{"question":"退货期限"})["answer"])
            self.assertIn(f"窗口 {i+1}",self.api("/chat"+query,{"question":"发票申请"})["answer"])
            self.assertEqual(self.api("/search"+query+"&q=INT-01")["results"],[])
            self.api("/articles/INT-01"+query,expected=404)
            self.assertIn(f"内部信息{i}",self.api("/articles/INT-01",token=token))
        with ThreadPoolExecutor(6) as pool:
            list(pool.map(ask,range(12)))

    def test_cross_store_access(self):
        (a, qa), (b, qb) = self.shops
        self.api("/admin/api/store"+qb,token=a,expected=403)
        self.api("/admin/api/store"+qa,token=self.original,expected=403)
        self.api("/admin/api/articles/new"+qa,{},b,"PUT",403)
        self.api("/admin/api/store"+qa,expected=401)
        self.api("/demo/shop?store=unknown",expected=404)
        self.assertEqual(self.api("/demo/shop"+qa)["topics"],["退货期限","发票申请"])
        self.assertEqual(self.api("/demo/shop"+qb)["orders"],[])
        self.assertNotIn("shipment",self.api("/chat"+qa,{"question":"查物流 20261202001"}))
        result = self.api("/chat"+qa,{"question":"甲店会话"})
        self.api("/chat/updates"+qb,conversation=result["conversation_token"],expected=404)
        self.assertNotIn("甲店会话",str(self.api("/admin/api/conversations",token=b)))
        ticket = self.api("/tickets"+qa,{"question":"甲店工单"},expected=201)
        self.assertEqual(self.api("/tickets",token=b)["tickets"],[])
        self.api("/tickets/"+ticket["ticket_id"]+"/reply",{"reply":"其他店回复"},b,expected=404)
        self.api("/tickets/"+ticket["ticket_id"]+qb,ticket=ticket["ticket_token"],expected=404)
        self.api("/tickets/"+ticket["ticket_id"]+qb+"&token="+ticket["ticket_token"],expected=400)
        self.assertEqual(self.api("/demo/shop")["name"],"松屿生活")

    def test_qwen_receives_only_current_public_material(self):
        first = {"tool_calls":[{"id":"c1","type":"function","function":{
            "name":"search_knowledge", "arguments":json.dumps({"id":"AS-01"})}}]}
        second = {"content":json.dumps({"answer":"7 天","quote":"7 天"})}
        responses = [io.BytesIO(json.dumps({"choices":[{"message":m}]}).encode()) for m in (first,second)]
        with patch.dict(os.environ, {"RAG_MODEL_NAME":"qwen3.8-flash","RAG_MODEL_URL":"http://fake.local"}), \
             patch("app.urlopen",side_effect=responses) as mock:
            result = self.api("/chat"+self.shops[0][1], {"question":"退货期限"})
        self.assertEqual(result["mode"],"model")
        sent = str([json.loads(c.args[0].data) for c in mock.call_args_list])
        self.assertIn("7 天",sent)
        for excluded in ["8 天","内部备注","INT-01","七天内可以申请退货","晨雾保温杯"]:
            self.assertNotIn(excluded,sent)
