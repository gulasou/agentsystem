"""Run python -B test_phase1.py for isolated discovery of both phases."""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
import hmac
import json
import os
from pathlib import Path
import secrets
import subprocess
from threading import Barrier
import time
from unittest.mock import patch
from uuid import uuid4

from test_phase1 import ADMIN, ORDERS, STORE, MallFixture, item

HOOK = "/api/v1/payments/sandbox/webhook"
RECON = ADMIN + "/reconciliation"
SALES = STORE + "/after-sales"
MANAGE = ADMIN + "/after-sales"
SYSTEM = "/admin/api/reconciliation/system-summary"
TRACK = {"logistics_company": "顺丰速运", "logistics_no": "SF-123456"}
RETURN = {"return_" + k: v for k, v in TRACK.items()}
APPLY = {"type": "REFUND_ONLY", "reason_code": "OTHER"}
APPROVE = {"decision": "APPROVE"}
REJECT = {"decision": "REJECT", "reject_reason": "资料不完整"}
ADDRESS = {"recipient_name": "松屿", "recipient_phone": "13800000000", "detail_address": "测试路12号"}
PAST = "2020-01-01T00:00:00+00:00"


class PaymentFixture(MallFixture):
    def setUp(self):
        super().setUp()
        self.key = secrets.token_hex(32)
        os.environ.update(RAG_PAYMENT_SANDBOX_ENABLED="1", RAG_PAYMENT_WEBHOOK_SECRET=self.key,
                          RAG_PAYMENT_AUTO_REFUND_LATE="0", RAG_PAYMENT_SIGN_WINDOW_SECONDS="300",
                          RAG_AUTO_CONFIRM_RECEIPT_DAYS="7", RAG_AFTER_SALE_WINDOW_DAYS="7")

    def order(self, number):
        return self.api(f"{ORDERS}/{number}", token=self.a)

    def intent(self, number, key=None, expected=201, code=None):
        return self.api(f"{ORDERS}/{number}/payment-intents", {"client_request_id": key or uuid4().hex},
                        self.a, expected=expected, code=code)

    def event(self, number, **changes):
        return dict(callback_id=uuid4().hex, provider_trade_no=uuid4().hex, store_id="default", order_no=number,
                    event_type="PAYMENT_SUCCEEDED", paid_cents=8900, currency="CNY",
                    paid_at=datetime.now(timezone.utc).isoformat()) | changes

    def hook(self, data, expected=200, code=None, offset=0, key=None, signed=None):
        stamp, nonce = str(int(time.time()) + offset), secrets.token_hex(12)
        raw = f"{stamp}.{nonce}." + json.dumps(signed or data)
        heads = {"X-Sandbox-Timestamp": stamp, "X-Sandbox-Nonce": nonce,
                 "X-Sandbox-Signature": hmac.digest((key or self.key).encode(), raw.encode(), "sha256").hex()}
        return self.api(HOOK, data, headers=heads, expected=expected, code=code)

    def simulate(self, intent_id, outcome="SUCCEEDED", **options):
        return self.api("/api/v1/sandbox/payments/" + intent_id + "/simulate", {"outcome": outcome}, self.a, **options)

    def paid(self):
        number = self.place()
        self.assertEqual(self.simulate(self.intent(number)["intent_id"])["order_status"], "PAID")
        return number

    def due(self, number, field="payment_deadline_at"):
        self.query(f"UPDATE orders SET {field}=? WHERE order_no=?", (PAST, number))

    def late(self):
        number = self.place()
        self.due(number)
        result = self.hook(self.event(number))
        self.assertEqual(result["reconcile_action"], "LATE_PAYMENT_REFUND_QUEUED")
        return number

    def ship(self, number, body=TRACK, **options):
        return self.api(f"{ADMIN}/orders/{number}/ship", body, self.admin, **options)

    def shipped(self):
        number = self.paid()
        self.ship(number)
        return number

    def confirm(self, number, **options):
        return self.api(f"{ORDERS}/{number}/confirm-receipt", {}, self.a, **options)

    def apply(self, number, returning=False, expected=201, **options):
        body = APPLY | ({"type": "RETURN_REFUND"} if returning else {})
        return self.api(f"{ORDERS}/{number}/after-sales", body, self.a, expected=expected, **options)

    def review(self, sale, body=APPROVE, action="review", **options):
        return self.api(f"{MANAGE}/{sale}/{action}", body, self.admin, **options)

    def parallel(self, fn, success, error):
        gate = Barrier(5)
        def run(_):
            gate.wait(timeout=10)
            return fn()
        with ThreadPoolExecutor(5) as pool:
            results = list(pool.map(run, range(5)))
        self.assertEqual(sorted(code for code, _ in results), [success] + [409]*4)
        self.assertEqual({r["error"]["code"] for code, r in results if code == 409}, {error})

    def summary(self):
        return self.api(RECON + "/summary", token=self.admin)


class PhaseTwo(PaymentFixture):
    def test_pay_01(self):
        n = self.place()
        i = self.intent(n, "one")
        self.assertEqual(i, self.intent(n, "one", 200))
        self.assertEqual(i["amount_cents"], 8900)
        self.hook(self.event(n, intent_id=i["intent_id"]))
        o = self.order(n)
        self.assertTrue(o["paid_at"])
        self.assertEqual((o["status"], o["paid_amount_cents"], o["status_logs"][-1]["to_status"]), ("PAID", 8900, "PAID"))
        t = self.api(f"{ORDERS}/{n}/payment", token=self.a)["transactions"][0]
        self.assertEqual((t["status"], t["reconcile_status"]), ("SUCCEEDED", "MATCHED"))
        n = self.place()
        self.assertEqual(self.simulate(self.intent(n)["intent_id"], "FAILED")["order_status"], "PENDING_PAYMENT")
        self.assertEqual(self.simulate(self.intent(n)["intent_id"])["order_status"], "PAID")

    def test_pay_02(self):
        event = self.event(self.place())
        code = "PAYMENT_SIGNATURE_INVALID"
        self.api(HOOK, event, expected=401, code=code)
        self.hook(event, 401, code, key=secrets.token_hex(24))
        for change in ({"paid_cents": 1}, {"order_no": "changed"}):
            self.hook(event | change, 401, code, signed=event)
        with patch.dict(os.environ, RAG_PAYMENT_WEBHOOK_SECRET=""):
            self.hook(event, 503, "PAYMENT_CONFIG_MISSING")
        self.assertEqual(self.order(event["order_no"])["status"], "PENDING_PAYMENT")
        self.assertEqual(self.count("payment_transactions"), 0)

    def test_pay_03(self):
        e = self.event(self.place())
        for offset in (-600, 600):
            self.hook(e, 401, "PAYMENT_SIGNATURE_EXPIRED", offset)
        self.assertEqual(self.order(e["order_no"])["status"], "PENDING_PAYMENT")

    def test_pay_04(self):
        e = self.event(self.place())
        gate = Barrier(5)
        def post(_):
            gate.wait(timeout=10)
            return self.hook(e)["idempotent_replay"]
        with ThreadPoolExecutor(5) as pool:
            self.assertEqual(sum(pool.map(post, range(5))), 4)
        self.assertTrue(self.hook(e)["idempotent_replay"])
        self.assertEqual((self.count("payment_transactions"), self.count("order_status_logs")), (1, 2))

    def test_pay_05(self):
        e = self.event(self.place())
        self.hook(e)
        self.hook(e | {"order_no": self.place(), "callback_id": uuid4().hex}, 409, "PAYMENT_CALLBACK_CONFLICT")
        self.hook(e | {"paid_cents": 1, "provider_trade_no": uuid4().hex}, 409, "PAYMENT_CALLBACK_CONFLICT")
        self.assertEqual(self.count("payment_transactions"), 1)
        self.assertEqual(self.order(e["order_no"])["paid_amount_cents"], 8900)

    def test_pay_06(self):
        n = self.place()
        for amount in (8800, 9000):
            self.hook(self.event(n, paid_cents=amount), 409, "PAYMENT_AMOUNT_MISMATCH")
        o = self.order(n)
        self.assertEqual((o["status"], o["payment_exception_flag"]), ("PENDING_PAYMENT", 1))
        self.assertEqual(len(self.query("""SELECT * FROM payment_transactions WHERE status='AMOUNT_MISMATCH'
                                           AND reconcile_status='EXCEPTION'""")), 2)

    def test_pay_07(self):
        n = self.place()
        self.hook(self.event(n, currency="USD"), 409, "PAYMENT_AMOUNT_MISMATCH")
        self.assertEqual(self.order(n)["status"], "PENDING_PAYMENT")
        self.assertEqual(self.query("SELECT exception_code FROM payment_transactions")[0]["exception_code"],
                         "PAYMENT_AMOUNT_MISMATCH")

    def test_pay_08(self):
        for pre_cancel in (True, False):
            n = self.place()
            self.due(n)
            if pre_cancel:
                self.assertEqual(self.order(n)["inventory_restored"], 1)
            e = self.event(n)
            self.assertEqual(self.hook(e)["reconcile_action"], "LATE_PAYMENT_REFUND_QUEUED")
            self.assertTrue(self.hook(e)["idempotent_replay"])
            o = self.order(n)
            self.assertEqual((o["status"], o["inventory_restored"], self.stock()), ("CANCELED", 1, 50))
            self.assertEqual(o["late_payment"]["status"], "LATE_PAID_PENDING_REFUND")
            self.assertEqual(self.query("SELECT trigger_source,status FROM refund_transactions WHERE order_no=?", (n,)),
                             [{"trigger_source": "SYSTEM_LATE_PAYMENT", "status": "PENDING"}])

    def test_pay_09(self):
        n = self.place()
        self.due(n)
        self.intent(n, expected=409, code="ORDER_PAYMENT_EXPIRED")
        self.assertEqual(self.stock(), 50)
        n = self.place()
        i = self.intent(n)
        with patch.dict(os.environ, RAG_PAYMENT_SANDBOX_ENABLED="0"):
            self.simulate(i["intent_id"], expected=403, code="SANDBOX_DISABLED")
            self.hook(self.event(n))
            sale = self.apply(n)["after_sale_no"]
            self.review(sale, APPROVE | {"simulate_refund_fail": True}, expected=403, code="SANDBOX_DISABLED")
            self.assertEqual(self.count("refund_transactions"), 0)

    def test_recon_01(self):
        self.paid()
        self.review(self.apply(self.paid())["after_sale_no"])
        self.assertEqual(self.summary(), dict(total_paid_cents=17800, valid_orders_paid_cents=17800,
                         total_refunded_cents=8900, net_received_cents=8900, is_balanced=True,
                         exception_count=0, exception_amount_cents=0))
        self.assertEqual(self.api(RECON + "/summary?date_to=2000-01-01", token=self.admin)["total_paid_cents"], 0)

    def test_recon_02(self):
        self.late()
        self.hook(self.event(self.place(), paid_cents=100), 409, "PAYMENT_AMOUNT_MISMATCH")
        self.assertFalse(self.summary()["is_balanced"])
        self.assertEqual(self.summary()["exception_count"], 2)
        rows = self.api(RECON + "/items?reconcile_status=EXCEPTION", token=self.admin)["items"]
        self.assertEqual({r["exception_code"] for r in rows},
                         {"PAYMENT_AMOUNT_MISMATCH", "LATE_PAYMENT_ON_CANCELED_ORDER"})
        self.assertNotIn(self.key, json.dumps(rows))

    def test_recon_03(self):
        n = self.late()
        r = self.api(RECON + "/items", token=self.admin)["items"][0]
        path = RECON + "/refunds/" + r["refund_id"] + "/execute"
        self.assertEqual(self.api(path, {"simulate_refund_fail": True}, self.admin)["status"], "FAILED")
        self.parallel(lambda: self.api(path, {}, self.admin, expected=None), 200, "REFUND_ALREADY_PROCESSED")
        self.assertEqual(self.count("refund_transactions"), 1)
        self.assertEqual(self.query("SELECT status FROM refund_transactions")[0]["status"], "SUCCEEDED")
        o = self.order(n)
        self.assertEqual((o["status"], o["payment_exception_flag"], self.stock()), ("CANCELED", 0, 50))
        self.assertEqual(o["late_payment"]["status"], "LATE_PAID_REFUNDED")
        self.assertEqual(self.api(RECON + "/items", token=self.admin)["items"][0]["reconcile_status"], "RESOLVED_REFUNDED")
        with patch.dict(os.environ, RAG_PAYMENT_AUTO_REFUND_LATE="1"):
            self.assertEqual(self.order(self.late())["late_payment"]["status"], "LATE_PAID_REFUNDED")
        self.assertEqual((self.summary()["exception_count"], self.summary()["net_received_cents"], self.stock()), (0, 0, 50))
        self.assertTrue(self.summary()["is_balanced"])

    def test_recon_04(self):
        for path in (SYSTEM, RECON + "/summary", RECON + "/items"):
            self.api(path, token=self.branch, expected=403, code="FORBIDDEN_CROSS_STORE")
        self.paid()
        path = ORDERS.replace("default", self.sid)
        n = self.api(path, self.cart(item("P-90")), self.a, expected=201)["order_no"]
        i = self.api(f"{path}/{n}/payment-intents", {"client_request_id": "branch"}, self.a, expected=201)
        self.simulate(i["intent_id"])
        result = self.api(SYSTEM, token=self.admin)
        self.assertEqual(result["total_paid_cents"], 17800)
        self.assertEqual([s["total_paid_cents"] for s in result["stores"]], [8900, 8900])
        self.assertEqual(self.summary()["total_paid_cents"], 8900)
        self.query("UPDATE orders SET status='REFUNDED' WHERE status='PAID'")
        self.assertFalse(self.summary()["is_balanced"])

    def test_ship_01(self):
        n = self.place()
        for state in ("PENDING_PAYMENT", "CANCELED"):
            if state == "CANCELED":
                self.api(f"{ORDERS}/{n}/cancel", {}, self.a)
            before = self.order(n)
            self.ship(n, expected=409, code="ORDER_NOT_PAID")
            self.api(f"{ADMIN}/orders/{n}/logistics", TRACK | {"logistics_status": "IN_TRANSIT"},
                     self.admin, "PUT", 409, "ORDER_NOT_PAID")
            self.assertEqual(self.order(n), before)

    def test_ship_02(self):
        n = self.paid()
        self.api(f"{ADMIN}/orders/{n}/logistics", TRACK | {"logistics_status": "IN_TRANSIT"},
                 self.admin, "PUT", 409, "INVALID_STATUS_TRANSITION")
        o = self.ship(n)
        self.assertEqual(o["status"], "SHIPPED")
        self.assertEqual(datetime.fromisoformat(o["auto_confirm_deadline_at"]) -
                         datetime.fromisoformat(o["shipped_at"]), timedelta(days=7))
        self.api(f"{ADMIN}/orders/{n}/logistics", TRACK | {"logistics_status": "IN_TRANSIT",
                 "event_description": "到达杭州"}, self.admin, "PUT")
        result = self.api(f"{ORDERS}/{n}/logistics", token=self.a)
        self.assertEqual((result["logistics_status"], result["logistics_no"]), ("IN_TRANSIT", TRACK["logistics_no"]))
        self.assertEqual([r["description"] for r in result["events"]], ["到达杭州", "商家已发货，交付顺丰速运揽收"])

    def test_ship_03(self):
        n = self.paid()
        self.apply(n)
        self.ship(n, expected=409, code="ORDER_IN_AFTER_SALE")
        n = self.shipped()
        self.ship(n, expected=409, code="INVALID_STATUS_TRANSITION")
        self.confirm(n)
        self.ship(n, expected=409, code="INVALID_STATUS_TRANSITION")

    def test_ship_04(self):
        n = self.paid()
        for changes in ({"logistics_company": " "}, {"logistics_no": "123"}, {"logistics_no": "abc123!"}):
            self.ship(n, TRACK | changes, expected=422, code="INVALID_LOGISTICS_INFO")
        self.assertEqual(self.order(n)["status"], "PAID")
        self.assertEqual(self.count("order_shipment_events"), 0)

    def test_ship_05(self):
        n = self.shipped()
        o = self.confirm(n)
        self.assertEqual((o["status"], o["logistics_status"]), ("COMPLETED", "DELIVERED"))
        self.assertEqual(datetime.fromisoformat(o["after_sale_deadline_at"]) -
                         datetime.fromisoformat(o["completed_at"]), timedelta(days=7))
        self.confirm(n, expected=409, code="INVALID_STATUS_TRANSITION")
        self.assertEqual(self.count("order_shipment_events"), 2)

    def test_ship_06(self):
        for path, token in ((ORDERS, self.a), ("/admin/api/store", self.admin)):
            n = self.shipped()
            self.due(n, "auto_confirm_deadline_at")
            self.api(path, token=token)
            self.assertEqual(self.query("SELECT status FROM orders WHERE order_no=?", (n,))[0]["status"], "COMPLETED")
            o = self.order(n)
            log = o["status_logs"][-1]
            self.assertEqual((log["operator_type"], log["reason"]), ("SYSTEM", "AUTO_CONFIRM_RECEIPT"))
            self.assertTrue(o["after_sale_deadline_at"])

    def test_ship_07(self):
        n = self.shipped()
        sale = self.apply(n, True)["after_sale_no"]
        self.due(n, "auto_confirm_deadline_at")
        self.assertEqual(self.order(n)["status"], "AFTER_SALE_OPEN")
        self.confirm(n, expected=409, code="ORDER_IN_AFTER_SALE")
        earliest = datetime.now(timezone.utc) + timedelta(hours=24)
        self.review(sale, REJECT)
        o = self.order(n)
        self.assertEqual(o["status"], "SHIPPED")
        self.assertGreaterEqual(datetime.fromisoformat(o["auto_confirm_deadline_at"]), earliest)

    def test_as_01(self):
        n = self.paid()
        sale = self.apply(n)["after_sale_no"]
        result = self.review(sale)
        self.assertEqual((result["status"], result["refund"]["status"], result["refund_cents"]),
                         ("REFUNDED", "SUCCEEDED", 8900))
        o = self.order(n)
        self.assertEqual((o["status"], o["refunded_amount_cents"], o["inventory_restored"], self.stock()),
                         ("REFUNDED", 8900, 1, 50))
        self.assertEqual(self.api(f"{SALES}/{sale}", token=self.a), result)

    def test_as_02(self):
        n = self.paid()
        sale = self.apply(n)["after_sale_no"]
        self.ship(n, expected=409, code="ORDER_IN_AFTER_SALE")
        self.review(sale, {"decision": "REJECT"}, expected=422, code="REJECT_REASON_REQUIRED")
        self.assertEqual(self.review(sale, REJECT)["status"], "REJECTED")
        self.assertEqual((self.order(n)["status"], self.stock()), ("PAID", 49))
        self.ship(n)

    def test_as_03(self):
        n = self.paid()
        sale = self.apply(n)["after_sale_no"]
        self.assertEqual(self.api(f"{SALES}/{sale}/cancel", {}, self.a)["status"], "CANCELED")
        self.ship(n)
        for sent in (False, True):
            sale = self.apply(n, True)["after_sale_no"]
            self.review(sale, APPROVE | {"return_address": ADDRESS})
            path = f"{SALES}/{sale}/cancel"
            if sent:
                self.api(f"{SALES}/{sale}/return-shipment", RETURN, self.a)
                self.api(path, {}, self.a, expected=409, code="INVALID_STATUS_TRANSITION")
                self.review(sale, REJECT, "confirm-return")
            else:
                self.due(n, "auto_confirm_deadline_at")
                self.assertEqual(self.api(path, {}, self.a)["status"], "CANCELED")
                self.assertGreater(datetime.fromisoformat(self.order(n)["auto_confirm_deadline_at"]),
                                   datetime.now(timezone.utc) + timedelta(hours=23))
            self.assertEqual(self.order(n)["status"], "SHIPPED")

    def test_as_04(self):
        for completed in (False, True):
            n = self.shipped()
            if completed:
                self.confirm(n)
            stock = self.stock()
            sale = self.apply(n, True)["after_sale_no"]
            self.review(sale, expected=422, code="RETURN_ADDRESS_REQUIRED")
            result = self.review(sale, APPROVE | {"return_address": ADDRESS})
            self.assertEqual(result["return_address"], ADDRESS)
            self.api(f"{SALES}/{sale}/return-shipment", RETURN, self.a)
            result = self.review(sale, APPROVE, "confirm-return")
            self.assertEqual([r["to_status"] for r in result["logs"]], ["REQUESTED", "AWAITING_RETURN_SHIPMENT",
                             "RETURN_IN_TRANSIT", "RETURN_RECEIVED", "REFUNDING", "REFUNDED"])
            self.assertEqual((self.order(n)["status"], self.stock()), ("REFUNDED", stock + 1))
            self.assertEqual(self.order(n)["inventory_restored"], 1)

    def test_as_05(self):
        n = self.place()
        self.apply(n, expected=409, code="AFTER_SALE_NOT_ALLOWED")
        self.api(f"{ORDERS}/{n}/cancel", {}, self.a)
        self.apply(n, expected=409, code="AFTER_SALE_NOT_ALLOWED")
        n = self.paid()
        self.apply(n, True, expected=409, code="AFTER_SALE_NOT_ALLOWED")
        self.review(self.apply(n)["after_sale_no"])
        self.apply(n, expected=409, code="AFTER_SALE_NOT_ALLOWED")
        n = self.shipped()
        self.confirm(n)
        self.due(n, "after_sale_deadline_at")
        self.apply(n, True, expected=409, code="AFTER_SALE_WINDOW_EXPIRED")

    def test_as_06(self):
        n = self.paid()
        self.parallel(lambda: self.apply(n, expected=None), 201, "AFTER_SALE_ALREADY_OPEN")
        self.assertEqual(self.count("after_sales"), 1)
        self.assertEqual(self.api(SALES, token=self.b)["total"], 0)
        self.assertEqual(self.api(SALES + "?status=REQUESTED", token=self.a)["total"], 1)
        self.assertEqual(self.api(MANAGE + "?type=REFUND_ONLY&page_size=1", token=self.admin)["total"], 1)

    def test_as_07(self):
        n = self.paid()
        sale = self.apply(n)["after_sale_no"]
        self.parallel(lambda: self.review(sale, expected=None), 200, "REFUND_ALREADY_PROCESSED")
        self.assertEqual((self.count("refund_transactions"), self.order(n)["refunded_amount_cents"], self.stock()),
                         (1, 8900, 50))

    def test_as_08(self):
        n = self.paid()
        sale = self.apply(n)["after_sale_no"]
        self.query("UPDATE payment_transactions SET paid_cents=8899")
        self.review(sale, expected=409, code="REFUND_AMOUNT_EXCEEDED")
        self.assertEqual(self.count("refund_transactions"), 0)
        self.query("UPDATE payment_transactions SET paid_cents=8900")
        self.query("UPDATE orders SET refunded_amount_cents=1 WHERE order_no=?", (n,))
        self.review(sale, expected=409, code="REFUND_AMOUNT_EXCEEDED")
        self.query("UPDATE orders SET refunded_amount_cents=0 WHERE order_no=?", (n,))
        self.query("""INSERT INTO refund_transactions(refund_id,store_id,order_no,payment_txn_id,trigger_source,
                      idempotency_key,refund_cents,status,created_at,updated_at)
                      SELECT 'existing',store_id,order_no,txn_id,'AFTER_SALE','reserved',1,'PENDING',created_at,updated_at
                      FROM payment_transactions""")
        self.review(sale, expected=409, code="REFUND_AMOUNT_EXCEEDED")
        self.assertEqual((self.count("refund_transactions"), self.stock()), (1, 49))
        self.assertEqual(self.order(n)["after_sale"]["status"], "REQUESTED")

    def test_as_09(self):
        n = self.paid()
        sale = self.apply(n)["after_sale_no"]
        result = self.review(sale, APPROVE | {"simulate_refund_fail": True})
        self.assertEqual((result["status"], result["refund"]["status"], self.order(n)["status"], self.stock()),
                         ("REFUND_FAILED", "FAILED", "AFTER_SALE_OPEN", 49))
        self.assertFalse(self.summary()["is_balanced"])
        result = self.review(sale, {}, "retry-refund")
        self.assertEqual((result["status"], result["refund"]["attempt_count"], self.stock()), ("REFUNDED", 2, 50))
        self.review(sale, {}, "retry-refund", expected=409, code="REFUND_ALREADY_PROCESSED")
        self.assertEqual(self.count("refund_transactions"), 1)
        self.assertTrue(self.summary()["is_balanced"])

    def test_as_10(self):
        n = self.shipped()
        sale = self.apply(n, True)["after_sale_no"]
        info = self.order(n)
        before = self.api(f"{SALES}/{sale}", token=self.a)
        root = f"{ORDERS}/{n}"
        for path, body in ((root + "/payment-intents", {"client_request_id": "other"}), (root + "/payment", None),
                           (root + "/logistics", None), (root + "/confirm-receipt", {}), (root + "/after-sales", APPLY),
                           (f"{SALES}/{sale}", None), (f"{SALES}/{sale}/cancel", {}),
                           (f"{SALES}/{sale}/return-shipment", RETURN)):
            self.api(path, body, self.b, expected=403, code="FORBIDDEN_CROSS_USER")
        for path, body in ((f"{ADMIN}/orders/{n}/ship", TRACK), (f"{MANAGE}/{sale}/review", REJECT),
                           (f"{MANAGE}/{sale}/confirm-return", APPROVE), (f"{MANAGE}/{sale}/retry-refund", {}),
                           (RECON + "/refunds/no/execute", {})):
            self.api(path, body, self.branch, expected=403, code="FORBIDDEN_CROSS_STORE")
        self.api(f"{ADMIN}/orders/{n}/logistics", TRACK | {"logistics_status": "DELIVERED"},
                 self.branch, "PUT", 403, "FORBIDDEN_CROSS_STORE")
        other = ADMIN.replace("default", self.sid)
        self.api(f"{other}/orders/{n}/ship", TRACK, self.branch, expected=403, code="FORBIDDEN_CROSS_STORE")
        self.api(f"{other}/after-sales/{sale}/review", REJECT, self.branch, expected=403, code="FORBIDDEN_CROSS_STORE")
        self.assertEqual(self.order(n), info)
        self.assertEqual(self.api(f"{SALES}/{sale}", token=self.a), before)
        self.assertEqual(self.count("refund_transactions"), 0)

    def test_p2_01(self):
        static = Path(__file__).parent / "static"
        html = (static / "admin.html").read_text(encoding="utf8")
        js = (static / "admin.js").read_text(encoding="utf8")
        self.assertNotRegex(html + js, '登录码|chooseKey|keyFile|codeHint|codeField|type="file"')
        for field in ('id="username"', 'id="password"'):
            self.assertIn(field, html)
        self.assertIn("/auth/login", js)
        subprocess.run(["node", "--check", str(static / "admin.js")], check=True)

    def test_p2_02(self):
        old = self.place()
        self.api(f"{ORDERS}/{old}/cancel", {}, self.a)
        with self.merchant.database() as db:
            for table in ("refund_transactions", "after_sale_logs", "after_sales", "order_shipment_events",
                          "payment_transactions", "payment_intents"):
                db.execute(f"DROP TABLE {table}")
            db.execute("DROP INDEX IF EXISTS idx_orders_shipped_autoconfirm")
            for column in ("paid_amount_cents", "refunded_amount_cents", "auto_confirm_deadline_at",
                           "after_sale_deadline_at", "refunded_at", "pre_after_sale_status", "inventory_restored",
                           "payment_exception_flag"):
                db.execute(f"ALTER TABLE orders DROP COLUMN {column}")
        self.migration.initialize()
        self.assertEqual((self.order(old)["inventory_restored"], self.stock()), (1, 50))
        self.assertEqual(self.query("SELECT sum(inventory_restored) n FROM orders WHERE canceled_reason='LEGACY_DEMO'"),
                         [{"n": 0}])
        n = self.paid()
        self.review(self.apply(n)["after_sale_no"])
        self.late()
        branch = self.root / f"merchant.{self.sid}.db"
        path = ORDERS.replace("default", self.sid)
        number = self.api(path, self.cart(item("P-90")), self.a, expected=201)["order_no"]
        self.hook(self.event(number, store_id=self.sid))
        tables = ("products", "orders", "order_items", "order_status_logs", "payment_intents", "payment_transactions",
                  "refund_transactions", "after_sales", "after_sale_logs", "order_shipment_events")
        def snapshot():
            return [self.query(f"SELECT * FROM {table} ORDER BY rowid", path=path)
                    for path in (self.root / "merchant.db", branch) for table in tables]
        before = snapshot()
        for _ in range(2):
            self.migration.initialize()
            self.assertEqual(snapshot(), before)
            for db in (self.root / "merchant.db", branch, self.root / "tickets.db"):
                self.assertEqual(self.query("PRAGMA integrity_check", path=db), [{"integrity_check": "ok"}])
                self.assertEqual(self.query("PRAGMA foreign_key_check", path=db), [])
