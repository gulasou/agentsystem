"""Run directly to isolate every SQLite path before importing the application or older test modules."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from datetime import datetime, timedelta
import hashlib
import json
import os
from pathlib import Path
import shutil
import socket
import sqlite3
import tempfile
import threading
import time
import unittest
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from uuid import uuid4

import uvicorn

CUSTOMER = "/api/v1/customer"
ADDR = CUSTOMER + "/addresses"
STORE = "/api/v1/stores/default"
ORDERS = STORE + "/orders"
ADMIN = "/admin/api/stores/default"
DEVICE = "d" * 32
ADDRESS = dict(recipient_name="张三", recipient_phone="13800000001", province="浙江省", city="杭州市",
               district="西湖区", detail_address="测试路 123 号")
USER = {"phone": "13800000001", "password": "Demo1234"}
SHIP = dict(logistics_company="商家配送", logistics_no="SF12345678", logistics_status="IN_TRANSIT")


def environment(root):
    return {"RAG_MERCHANT_DB": str(root / "merchant.db"), "RAG_TICKETS_DB": str(root / "tickets.db"),
            "RAG_AGENT_TOKEN": "", "RAG_MODEL_URL": "", "RAG_LOGISTICS_URL": ""}


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


def item(code="P-01", qty=1, price=8900):
    return dict(product_code=code, qty=qty, expected_unit_price_cents=price)


def legacy_ticket(path):
    with closing(sqlite3.connect(path)) as db, db:
        db.execute("""CREATE TABLE tickets(id INTEGER PRIMARY KEY AUTOINCREMENT,status TEXT NOT NULL,
                      question TEXT NOT NULL,summary TEXT NOT NULL,checked_articles TEXT NOT NULL,contact TEXT NOT NULL,
                      agent_reply TEXT NOT NULL,access_token TEXT NOT NULL,created_at TEXT NOT NULL,updated_at TEXT NOT NULL)""")
        db.execute("INSERT INTO tickets VALUES(1,'open','旧工单','','[]','','','old-ticket','yesterday','today')")


class MallFixture(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.seed = Path(tmp.name) / "seed"
        cls.seed.mkdir()
        env = patch.dict(os.environ, environment(cls.seed) | {"RAG_AGENT_TOKEN": "Bootstrap1234"})
        env.start()
        cls.addClassCleanup(env.stop)
        import app
        import merchant
        import migration
        cls.merchant, cls.migration = merchant, migration
        with closing(sqlite3.connect(merchant.account_path())) as db, db:
            db.execute("CREATE TABLE sessions(digest BLOB PRIMARY KEY,store_id TEXT NOT NULL,expires INTEGER NOT NULL)")
            db.execute("INSERT INTO sessions VALUES(?,?,?)", (bytes.fromhex(digest("legacy-session")), "", 4000000000))
            db.execute("CREATE TABLE settings(category TEXT,code TEXT,data TEXT,PRIMARY KEY(category,code))")
            db.execute("INSERT INTO settings VALUES('product','P-03',?)",
                       (json.dumps({"name": "测试", "specs": {"售价": "19.90 元"}, "stock_qty": 4}),))
            for number in ("1000000000000001", "1000000000000002"):
                order = dict(customer=digest(DEVICE), request_id="e"*32, created="2026-01-01 12:00:00",
                             status="待发货", items=[dict(sku="P-01", cents=8900, quantity=1)], total=8900)
                db.execute("INSERT INTO settings VALUES('orders',?,?)", (number, json.dumps(order)))
        legacy_ticket(cls.seed / "tickets.db")
        sock = socket.socket()
        sock.bind(("127.0.0.1", 0))
        cls.base = f"http://127.0.0.1:{sock.getsockname()[1]}"
        server = uvicorn.Server(uvicorn.Config(app.app, log_config=None))
        thread = threading.Thread(target=server.run, kwargs={"sockets": [sock]}, daemon=True)
        thread.start()
        cls.addClassCleanup(thread.join, 5)
        cls.addClassCleanup(setattr, server, "should_exit", True)
        for _ in range(300):
            if server.started:
                break
            time.sleep(.02)
        else:
            raise RuntimeError("临时服务未启动")
        cls.admin = cls.api("/auth/login", {"username": "default", "password": "Bootstrap1234"})["token"]
        cls.a = cls.api(CUSTOMER + "/register", USER, expected=201)["access_token"]
        cls.b = cls.api(CUSTOMER + "/register", USER | {"phone": "13800000002"}, expected=201)["access_token"]
        cls.branch = cls.api("/auth/register", dict(username="shop_test", password="test1234", name="分店"),
                             expected=201)["token"]
        cls.sid = cls.api("/admin/api/store", token=cls.branch)["id"]
        cls.api("/admin/api/products", {"P-90": {"name": "分店独有", "specs": {"售价": "89 元"}}}, cls.branch)

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        shutil.copytree(self.seed, self.root, dirs_exist_ok=True)
        env = patch.dict(os.environ, environment(self.root))
        env.start()
        self.addCleanup(env.stop)

    @classmethod
    def api(cls, path, data=None, token=None, method=None, expected=200, code=None, headers=None):
        auth = {"Authorization": "Bearer " + token} if token else {}
        request = Request(cls.base + path, json.dumps(data).encode() if data is not None else None,
                          {"Content-Type": "application/json", **auth, **(headers or {})}, method=method)
        try:
            response = urlopen(request, timeout=20)
        except HTTPError as exc:
            response = exc
        with response:
            body = response.read()
            if response.status != expected and expected:
                raise AssertionError(f"{request.method} {path.split('?')[0]} HTTP {response.status}, expected {expected}")
            result = json.loads(body) if body else None
            if code and result["error"]["code"] != code:
                raise AssertionError(f"{result['error']['code']} != {code}")
            return result if expected else (response.status, result)

    def query(self, sql, args=(), path=None):
        with self.merchant.database(path) as db:
            return [dict(row) for row in db.execute(sql, args)]

    def count(self, table):
        return self.query(f"SELECT count(*) n FROM {table}")[0]["n"]

    def stock(self, code="P-01"):
        return self.query("SELECT stock_qty FROM products WHERE code=?", (code,))[0]["stock_qty"]

    def address(self, token=None, **changes):
        return self.api(ADDR, ADDRESS | changes, token or self.a, expected=201)["id"]

    def cart(self, *items, address=None):
        return {"client_request_id": str(uuid4()), "address_id": address or self.address(), "items": items or [item()]}

    def place(self):
        return self.api(ORDERS, self.cart(), self.a, expected=201)["order_no"]

    def product(self, code="P-01", **changes):
        body = dict(name="保温杯", status="ACTIVE", stock_qty=50, price_cents=8900)
        return self.api(ADMIN + "/products/" + code, body | changes, self.admin, "PUT")


class PhaseOne(MallFixture):
    def test_auth_01(self):
        user = USER | {"phone": "13800000003"}
        result = self.api(CUSTOMER + "/register", user, expected=201)
        row = self.query("SELECT * FROM customers WHERE phone=?", (user["phone"],))[0]
        session = self.query("SELECT * FROM customer_sessions WHERE customer_id=?", (row["id"],))[0]
        self.assertNotIn(user["password"], row["password_hash"])
        self.assertEqual(session["token_hash"], digest(result["access_token"]))
        self.assertEqual(datetime.fromisoformat(session["expires_at"]) - datetime.fromisoformat(session["created_at"]),
                         timedelta(days=7))
        self.api(CUSTOMER + "/register", user, expected=409, code="PHONE_ALREADY_REGISTERED")
        for password in ("12345678", "abcdefgh", "A123456", "A1"*33):
            self.api(CUSTOMER + "/register", user | {"password": password}, expected=422)
        self.api(CUSTOMER + "/register", user | {"phone": "123"}, expected=422)

    def test_auth_02(self):
        result = self.api(CUSTOMER + "/login", USER)
        self.assertNotEqual(result["access_token"], self.a)
        errors = [self.api(CUSTOMER + "/login", USER | change, expected=401, code="INVALID_CREDENTIALS")
                  for change in ({"password": "wrong"}, {"phone": "13900000000"})]
        self.assertEqual(*errors)

    def test_auth_03(self):
        self.api(CUSTOMER + "/logout", {}, self.a, expected=204)
        self.api(CUSTOMER + "/me", token=self.a, expected=401, code="TOKEN_INVALID_OR_EXPIRED")
        self.assertTrue(self.query("SELECT revoked_at FROM customer_sessions WHERE token_hash=?", (digest(self.a),))[0]["revoked_at"])
        self.query("UPDATE customer_sessions SET expires_at='2000-01-01'")
        self.api(CUSTOMER + "/me", token=self.b, expected=401, code="TOKEN_INVALID_OR_EXPIRED")

    def test_auth_04(self):
        order = self.api(ORDERS, self.cart(), self.a, expected=201)
        other = self.api(CUSTOMER + "/login", USER | {"device_label": "第二台"})["access_token"]
        summary, = self.api(ORDERS, token=other)["items"]
        self.assertEqual(summary["order_no"], order["order_no"])
        details = self.api(ORDERS + "/" + order["order_no"], token=other)
        self.assertEqual(details, {k: v for k, v in order.items() if k != "idempotent_replay"})

    def claim(self, token, count):
        path = CUSTOMER + "/device-orders/"
        preview = self.api(path + "preview", token=token, headers={"X-Device-Id": DEVICE})
        self.assertEqual(preview["count"], count)
        result = self.api(path + "claim", {"device_id": DEVICE}, token)
        self.assertEqual(result["claimed_count"], count)
        self.assertEqual(len(result["order_nos"]), count)
        return result

    def test_auth_05(self):
        self.claim(self.a, 2)
        user = self.api(CUSTOMER + "/me", token=self.a)["id"]
        self.assertEqual(self.query("SELECT DISTINCT customer_id FROM orders"), [{"customer_id": user}])
        self.assertEqual(self.query("SELECT claimed_order_count FROM device_claim_logs"), [{"claimed_order_count": 2}])

    def test_auth_06(self):
        self.claim(self.a, 2)
        self.assertEqual(self.claim(self.b, 0), {"claimed_count": 0, "order_nos": []})
        self.assertEqual(self.api(ORDERS, token=self.b)["total"], 0)
        self.assertEqual(self.api(ORDERS, token=self.a)["total"], 2)
        self.assertEqual(self.count("device_claim_logs"), 1)

    def test_claim_both_stores_and_audit_atomically(self):
        branch = self.root / f"merchant.{self.sid}.db"
        old = json.loads(self.query("SELECT data FROM settings WHERE category='orders' LIMIT 1")[0]["data"])
        old["items"][0]["sku"] = "P-90"
        self.query("INSERT INTO settings VALUES('orders','1000000000000003',?)", (json.dumps(old),), branch)
        self.migration.initialize()
        path = CUSTOMER + "/device-orders/"
        preview = self.api(path + "preview?store_id=" + self.sid, token=self.a, headers={"X-Device-Id": DEVICE})
        self.assertEqual(preview["count"], 1)
        self.claim(self.a, 3)
        self.assertEqual(self.count("device_claim_logs"), 2)
        self.assertEqual(self.api(ORDERS.replace("default", self.sid), token=self.a)["total"], 1)
        self.claim(self.b, 0)

    def test_auth_07(self):
        number = self.place()
        key = self.api(CUSTOMER + "/me", token=self.a)["default_address_id"]
        addr, order = ADDR + "/" + key, ORDERS + "/" + number
        before = self.api(order, token=self.a)
        for path, method, data in [(addr, "GET", None), (addr, "PUT", ADDRESS), (addr, "DELETE", None),
                                   (addr + "/default", "POST", {}), (order, "GET", None),
                                   (order + "/cancel", "POST", {}), (ORDERS, "POST", self.cart(address=key))]:
            self.api(path, data, self.b, method, 403, "FORBIDDEN_CROSS_USER")
        self.assertEqual(before, self.api(order, token=self.a))
        self.assertEqual(self.stock(), 49)
        self.assertEqual(self.count("customer_addresses"), 1)

    def test_auth_08(self):
        branch = ORDERS.replace("default", self.sid)
        cart = self.cart(item("P-90"))
        self.api(ORDERS, cart, self.a, expected=404, code="RESOURCE_NOT_FOUND")
        self.assertEqual(self.api(branch.replace("/orders", "/products/P-90"))["stock_qty"], 50)
        placed = self.api(branch, cart, self.a, expected=201)
        self.api(ORDERS + "/" + placed["order_no"], token=self.a, expected=404)
        self.api(ADMIN + "/products/P-01", {}, self.branch, "PUT", 403, "FORBIDDEN_CROSS_STORE")
        self.assertEqual(self.api(ORDERS, token=self.a)["items"], [])

    def test_sec_01(self):
        with patch.object(self.merchant, "ROOT", self.root):
            (self.root / "商家登录码.txt").write_text("fake-file-token", encoding="utf8")
            for token in ("fake-file-token", "Bootstrap1234"):
                self.api("/admin/api/store", headers={"X-Agent-Token": token}, expected=401)
            self.api("/auth/login", {"username": "default", "password": "fake-file-token"}, expected=401)
        self.api("/admin/api/store", token="legacy-session")
        self.api("/auth/logout", {}, self.admin)
        self.api("/admin/api/store", token=self.admin, expected=401)
        self.assertTrue(self.query("SELECT revoked_at FROM sessions WHERE token_hash=?",
                                   (bytes.fromhex(digest(self.admin)),))[0]["revoked_at"])

    def ticket(self):
        result = self.api("/tickets", {"question": "换货"}, self.a, expected=201)
        self.assertNotIn("access_token", result)
        return "/tickets/" + result["ticket_id"], {"X-Ticket-Token": result["ticket_token"]}

    def test_sec_02(self):
        path, headers = self.ticket()
        row = self.query("SELECT * FROM tickets ORDER BY id DESC", path=self.root / "tickets.db")[0]
        self.assertNotIn("access_token", row)
        self.assertEqual(row["access_token_hash"], digest(headers["X-Ticket-Token"]))
        self.assertNotIn("ticket_token", self.api(path, headers=headers))
        self.assertNotIn(headers["X-Ticket-Token"], str(self.api("/tickets", token=self.admin)))

    def test_sec_03(self):
        path, headers = self.ticket()
        with self.assertLogs("uvicorn.access", "INFO") as log:
            self.api(path + "?token=" + headers["X-Ticket-Token"], expected=400, code="TOKEN_IN_QUERY_FORBIDDEN")
            self.api(path + "/messages?%74oken=x", {}, expected=400, code="TOKEN_IN_QUERY_FORBIDDEN")
        self.assertNotIn(headers["X-Ticket-Token"], str(log.output))

    def test_sec_04(self):
        path, headers = self.ticket()
        self.api(path, expected=401, code="AUTH_REQUIRED")
        self.api(path, headers=headers)
        updated = self.api(path + "/messages", {"message": "补充"}, headers=headers)
        self.assertEqual(updated["messages"][0]["message"], "补充")
        self.api(path, headers={"X-Ticket-Token": "bad"}, expected=401, code="TOKEN_INVALID_OR_EXPIRED")
        self.api(path, token=self.b, headers=headers, expected=403, code="FORBIDDEN_CROSS_USER")
        self.query("UPDATE tickets SET token_revoked_at='now'", path=self.root / "tickets.db")
        self.api(path, headers=headers, expected=401, code="TOKEN_INVALID_OR_EXPIRED")

    def test_remote_credentials_require_tls(self):
        self.api(CUSTOMER + "/me", token=self.a, headers={"X-Forwarded-For": "192.0.2.9"},
                 expected=400, code="HTTPS_REQUIRED")

    def test_addr_01(self):
        first, second = self.address(), self.address()
        def defaults():
            return [row["id"] for row in self.api(ADDR, token=self.a)["items"] if row["is_default"]]
        self.assertEqual(defaults(), [first])
        self.api(ADDR + "/" + second + "/default", {}, self.a)
        self.assertEqual(defaults(), [second])
        self.api(ADDR + "/" + second, token=self.a, method="DELETE", expected=204)
        self.assertEqual(defaults(), [first])
        self.assertEqual(self.count("customer_addresses"), 2)

    def test_addr_02(self):
        for change in ({"recipient_phone": "1380000000"}, {"recipient_phone": "1380000000a"},
                       {"detail_address": ""}, {"province": "  "}, {"recipient_name": "王"}):
            self.api(ADDR, ADDRESS | change, self.a, expected=422)
        for _ in range(20):
            self.address()
        self.api(ADDR, ADDRESS, self.a, expected=422, code="ADDRESS_LIMIT_EXCEEDED")
        self.assertEqual(self.count("customer_addresses"), 20)

    def test_addr_03(self):
        key = self.address()
        number = self.api(ORDERS, self.cart(address=key), self.a, expected=201)["order_no"]
        self.api(ADDR + "/" + key, ADDRESS | {"detail_address": "其他新地址", "recipient_phone": "13800000009"},
                 self.a, "PUT")
        self.api(ADDR + "/" + key, token=self.a, method="DELETE", expected=204)
        self.assertEqual(self.api(ORDERS + "/" + number, token=self.a)["address_snapshot"], ADDRESS)
        for address in ({"address_id": key}, {}):
            self.api(ORDERS, {"client_request_id": str(uuid4()), "items": [item()], **address},
                     self.a, expected=422, code="ADDRESS_NOT_FOUND")

    def test_prod_01(self):
        result = self.api(STORE + "/products?page=1&page_size=10")
        self.assertEqual([result[k] for k in ("page", "page_size", "total", "has_more")], [1, 10, 3, False])
        for p in result["items"]:
            self.assertIsInstance(p["price_cents"], int)
            self.assertGreaterEqual(p["stock_qty"], 0)
            self.assertFalse(p["is_sold_out"])
            self.assertEqual(p["gallery_urls"], [])
            self.assertEqual(p["primary_image_url"], "" if p["code"] == "P-03" else "/static/" + p["code"] + ".svg")
        self.assertEqual(self.api(STORE + "/products?q=P-03")["items"][0]["price_cents"], 1990)
        self.api(STORE + "/products?page_size=51", expected=422)

    def test_prod_02(self):
        body = dict(price_cents=2990, stock_qty=12, gallery_urls=["/one", "https://example.invalid/two"])
        self.product(**body)
        p = self.api(STORE + "/products/P-01")
        self.assertEqual({k: p[k] for k in body}, body)
        for change in ({"stock_qty": -5}, {"price_cents": -1}, {"price_cents": 1.5}, {"gallery_urls": ["a"]*10},
                       {"primary_image_url": "http://example.invalid"}):
            self.api(ADMIN + "/products/P-01", dict(name="商品", status="ACTIVE", **body) | change,
                     self.admin, "PUT", 422)
        for field in ("stock_qty", "price_cents"):
            with self.assertRaises(sqlite3.IntegrityError):
                self.query(f"UPDATE products SET {field}=-1")

    def test_prod_03(self):
        cart = self.cart()
        self.product(stock_qty=0)
        self.api(ORDERS, cart, self.a, expected=409, code="INSUFFICIENT_STOCK")
        self.product(status="OFF_SHELF")
        self.api(ORDERS, cart, self.a, expected=409, code="PRODUCT_UNAVAILABLE")
        self.api(STORE + "/products/P-01", expected=404)
        self.assertEqual(self.api(STORE + "/products?q=P-01")["total"], 0)

    def test_order_01(self):
        cart = self.cart()
        for path in (ORDERS, "/mall/orders"):
            self.api(path, cart, headers={"X-Customer-Token": DEVICE}, expected=401, code="AUTH_REQUIRED")
        self.assertEqual(self.stock(), 50)
        self.assertEqual(self.count("orders"), 2)

    def test_order_02(self):
        order = self.api(ORDERS, self.cart(item(qty=2), item("P-02", 3, 6900)), self.a, expected=201)
        self.assertEqual(order["status"], "PENDING_PAYMENT")
        self.assertEqual(order["payable_cents"], 38500)
        self.assertEqual([(i["unit_price_cents_snapshot"], i["line_total_cents"]) for i in order["items"]],
                         [(8900, 17800), (6900, 20700)])
        self.assertEqual((self.stock(), self.stock("P-02")), (48, 47))
        self.assertEqual(datetime.fromisoformat(order["payment_deadline_at"]) - datetime.fromisoformat(order["created_at"]),
                         timedelta(minutes=30))
        log, = order["status_logs"]
        self.assertEqual((log["from_status"], log["to_status"]), (None, "PENDING_PAYMENT"))

    def race(self, carts):
        gate = threading.Barrier(len(carts))
        def submit(cart):
            gate.wait(timeout=10)
            return self.api(ORDERS, cart, self.a, expected=None)
        with ThreadPoolExecutor(len(carts)) as pool:
            return list(pool.map(submit, carts))

    def test_order_03(self):
        cart = self.cart(item(), item("P-02", 1, 6900))
        result = self.race([cart]*5)
        self.assertEqual(sorted(status for status, _ in result), [200]*4 + [201])
        self.assertEqual(len({body["order_no"] for _, body in result}), 1)
        self.assertTrue(all(body["idempotent_replay"] == (status == 200) for status, body in result))
        replay = self.api(ORDERS, cart | {"items": cart["items"][::-1]}, self.a)
        self.assertTrue(replay["idempotent_replay"])
        self.assertEqual(replay["order_no"], result[0][1]["order_no"])
        for status, response in self.race([cart]*5):
            self.assertEqual((status, response), (200, replay))
        self.assertEqual((self.count("orders"), self.stock(), self.stock("P-02")), (3, 49, 49))

    def test_order_04(self):
        cart = self.cart()
        self.api(ORDERS, cart, self.a, expected=201)
        for change in ({"address_id": self.address()}, {"items": [item(qty=2)]}, {"items": [item(price=1)]}):
            self.api(ORDERS, cart | change, self.a, expected=409, code="DUPLICATE_REQUEST_CONFLICT")
        self.assertEqual((self.stock(), self.count("orders")), (49, 3))

    def test_order_05(self):
        self.product(stock_qty=1)
        key = self.address()
        result = self.race([self.cart(address=key) for _ in range(10)])
        self.assertEqual(sorted(status for status, _ in result), [201] + [409]*9)
        for status, body in result:
            if status == 409:
                self.assertEqual(body["error"]["code"], "INSUFFICIENT_STOCK")
                self.assertEqual(body["error"]["details"]["available_stock"], 0)
        self.assertEqual((self.stock(), self.count("orders")), (0, 3))

    def test_order_06(self):
        self.product(price_cents=4200)
        error = self.api(ORDERS, self.cart(item(price=3800)), self.a, expected=409, code="PRICE_CHANGED")
        self.assertEqual(error["error"]["details"]["changed_items"],
                         [dict(product_code="P-01", sku_id="sku_P-01_default", expected_price_cents=3800, current_price_cents=4200)])
        self.assertEqual((self.stock(), self.count("orders")), (50, 2))

    def test_order_07(self):
        path = ORDERS + "/" + self.place() + "/cancel"
        result = self.api(path, {}, self.a)
        self.assertEqual(result["status"], "CANCELED")
        self.assertEqual(result["status_logs"][-1]["to_status"], "CANCELED")
        self.api(path, {}, self.a, expected=409, code="INVALID_STATUS_TRANSITION")
        self.assertEqual(self.stock(), 50)

    def test_concurrent_cancel_only_restocks_once(self):
        path = ORDERS + "/" + self.place() + "/cancel"
        gate = threading.Barrier(5)
        def cancel(_):
            gate.wait(timeout=10)
            return self.api(path, {}, self.a, expected=None)[0]
        with ThreadPoolExecutor(5) as pool:
            self.assertEqual(sorted(pool.map(cancel, range(5))), [200] + [409]*4)
        self.assertEqual((self.stock(), self.count("order_status_logs")), (50, 2))

    def test_order_08(self):
        number = self.place()
        self.query("UPDATE orders SET payment_deadline_at='2000-01-01' WHERE order_no=?", (number,))
        self.assertEqual(self.api(ORDERS + "?status=CANCELED", token=self.a)["total"], 1)
        order = self.api(ORDERS + "/" + number, token=self.a)
        self.assertEqual((order["status"], order["canceled_reason"]), ("CANCELED", "PAYMENT_TIMEOUT"))
        self.assertEqual((self.stock(), len(order["status_logs"])), (50, 2))

    def test_order_09(self):
        number = self.place()
        path = ADMIN + "/orders/" + number + "/logistics"
        for state in ("PENDING_PAYMENT", "CANCELED"):
            if state == "CANCELED":
                self.api(ORDERS + "/" + number + "/cancel", {}, self.a)
            self.api(path, SHIP, self.admin, "PUT", 409, "ORDER_NOT_PAID")
            self.api("/admin/api/orders/" + number, {"status": "运输中", "events": ["已发货"]},
                     self.admin, "PUT", 409, "ORDER_NOT_PAID")
            row = self.api(ORDERS + "/" + number, token=self.a)
            self.assertEqual(row["status"], state)
            self.assertIsNone(row["logistics_no"])

    def test_rollback_and_invalid_items(self):
        for items in ([item(qty=0)], [item(qty=100)], [item(), item()], [item(qty=True)]):
            self.api(ORDERS, self.cart(*items), self.a, expected=422, code="INVALID_ORDER_ITEMS")
        self.api(ORDERS, self.cart(item(), item("P-02", 51, 6900)), self.a, expected=409, code="INSUFFICIENT_STOCK")
        self.assertEqual((self.stock(), self.stock("P-02"), self.count("orders")), (50, 50, 2))

    def test_repeat_migration(self):
        branch = self.root / f"merchant.{self.sid}.db"
        self.query("DROP TABLE tickets", path=branch)
        legacy_ticket(branch)
        self.claim(self.a, 2)
        self.place()
        for _ in range(2):
            self.migration.initialize()
        self.assertEqual((self.stock(), self.count("orders"), self.count("order_items")), (49, 3, 3))
        self.claim(self.b, 0)
        for suffix in ("", "?store=" + self.sid):
            result = self.api("/tickets/TK-0001" + suffix, headers={"X-Ticket-Token": "old-ticket"})
            self.assertEqual(result["question"], "旧工单")
        for db in (self.root / "tickets.db", branch):
            self.assertNotIn("access_token", self.query("SELECT * FROM tickets", path=db)[0])


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, environment(Path(tmp))):
        suite = unittest.defaultTestLoader.discover(str(Path(__file__).parent))
        result = unittest.TextTestRunner(verbosity=2).run(suite)
        raise SystemExit(not result.wasSuccessful())
