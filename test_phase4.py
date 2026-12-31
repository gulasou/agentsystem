"""Offline AC-P4 checks. Run python -B test_phase4.py with local, disposable databases."""
from base64 import b64decode, b64encode
from concurrent.futures import ThreadPoolExecutor
from copy import deepcopy
import asyncio
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.parse import parse_qsl, urlencode, urlsplit
from urllib.request import Request, urlopen
from uuid import uuid4

from Crypto.Cipher import AES
from Crypto.Hash import SHA256
from Crypto.PublicKey import RSA
from Crypto.Signature import pkcs1_15

from test_phase1 import ADDRESS, ORDERS, environment, item
from test_phase2 import PaymentFixture, RECON, TRACK

ROOT = Path(__file__).parent
ALI, WX = "ALIPAY", "WECHAT_PAY"
ALI_HOOK, WX_HOOK = ("/api/v1/payments/" + name + "/webhook" for name in ("alipay", "wechat"))


def signed(key, data):
    return b64encode(pkcs1_15.new(key).sign(SHA256.new(data))).decode()


def canonical(fields):
    return "&".join(name + "=" + fields[name] for name in sorted(fields) if fields[name]).encode()


def merchant_verify(key, signature, data):
    pkcs1_15.new(key.public_key()).verify(SHA256.new(data), b64decode(signature))


class MockGateway(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        self.do_POST()

    def do_POST(self):
        case = self.server.case
        body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        case.calls.append(self.path)
        try:
            if case.fault == "disconnect":
                return
            if case.fault == "slow":
                time.sleep(3.5)
            if case.fault == "http":
                self.send_error(500)
                return
            if self.path == "/tracks":
                reply = self.tracks(case, body)
            elif self.path == "/ali":
                reply = self.alipay(case, body)
            else:
                reply = self.wechat(case, body)
            self.send_response(200)
            if self.path.startswith("/v3/"):
                for name, value in case.wx_headers(reply).items():
                    self.send_header(name, value)
            self.end_headers()
            self.wfile.write(reply)
        except ConnectionError:
            pass
        except Exception as error:
            case.errors.append(type(error).__name__)
            self.send_error(400)

    def tracks(self, case, raw):
        case.assertEqual(self.headers.get_content_type(), "application/x-www-form-urlencoded")
        fields = dict(parse_qsl(raw.decode()))
        case.assertTrue(fields["customer"] == case.config["KUAIDI100_CUSTOMER"])
        payload = fields["param"] + case.config["KUAIDI100_KEY"] + fields["customer"]
        case.assertTrue(fields["sign"] == hashlib.md5(payload.encode()).hexdigest().upper())
        case.track_requests.append(json.loads(fields["param"]))
        if case.fault == "json":
            return b"{"
        row = dict(ftime="2099-01-01 12:00:00", context="已抵达分拨中心")
        if case.fault == "recipient":
            if case.track_barrier:
                case.track_barrier.wait(timeout=2)
            if json.loads(fields["param"])["phone"] != ADDRESS["recipient_phone"][-4:]:
                return b'{"returnCode":"500"}'
            row["context"] = "A专属 13812345678 / 138 1234 5678 / 138-1234-5678 单号9138123456780"
        return json.dumps(dict(status="200", state="0", returnCode="500" if case.fault == "code" else "200",
                               data=[{}] if case.fault == "data" else [row, row])).encode()

    def alipay(self, case, raw):
        fields = dict(parse_qsl(raw.decode()))
        signature = fields.pop("sign")
        merchant_verify(case.merchant_key, signature, canonical(fields))
        method, biz = fields["method"], json.loads(fields["biz_content"])
        case.business.append(biz)
        data = dict(code="10000", **biz)
        if method == "alipay.trade.query":
            data.update(trade_no=case.trade, total_amount="89.00", trade_status=case.ali_state)
        elif method == "alipay.trade.refund":
            data.update(fund_change="N" if case.pending else "Y", refund_fee=biz["refund_amount"])
        else:
            case.assertEqual(method, "alipay.trade.fastpay.refund.query")
            data.update(refund_status="REFUND_SUCCESS", refund_amount="89.00")
        raw = json.dumps(data).encode()
        signature = signed(case.ali_key, raw if case.fault != "sign" else b"invalid")
        return json.dumps({method.replace(".", "_") + "_response": data, "sign": signature}).encode()

    def wechat(self, case, raw):
        auth = self.headers["Authorization"]
        case.assertTrue(auth.startswith("WECHATPAY2-SHA256-RSA2048 "))
        fields = dict(re.findall(r'(\w+)="([^"]+)"', auth))
        case.assertTrue(fields["mchid"] == case.config["WECHAT_MCH_ID"])
        case.assertTrue(fields["serial_no"] == case.config["WECHAT_CERT_SERIAL_NO"])
        message = '\n'.join((self.command, self.path, fields["timestamp"], fields["nonce_str"], raw.decode(), ""))
        merchant_verify(case.merchant_key, fields["signature"], message.encode())
        if self.path == "/v3/pay/transactions/app":
            data = json.loads(raw)
            case.business.append(data)
            case.assertEqual(data["amount"], dict(total=8900, currency="CNY"))
            result = dict(prepay_id=uuid4().hex)
        elif self.path.startswith("/v3/pay/transactions/out-trade-no/"):
            url = urlsplit(self.path)
            case.assertEqual(self.command, "GET")
            case.assertTrue(dict(parse_qsl(url.query))["mchid"] == case.config["WECHAT_MCH_ID"])
            result = case.wx_payment(url.path.split("/")[-1])
        elif self.path == "/v3/refund/domestic/refunds":
            data = json.loads(raw)
            case.business.append(data)
            case.assertEqual(data["notify_url"], case.config["WECHAT_NOTIFY_URL"])
            result = dict(data, status="PROCESSING" if case.pending else "SUCCESS", refund_id=uuid4().hex)
            case.refunds[data["out_refund_no"]] = result
        else:
            case.assertTrue(self.path.startswith("/v3/refund/domestic/refunds/"))
            result = dict(case.refunds[self.path.split("/")[-1]], status="SUCCESS")
        return json.dumps(result).encode()


class PhaseFour(PaymentFixture):
    @classmethod
    def setUpClass(cls):
        super().setUpClass()
        cls.merchant_key, cls.ali_key, cls.wx_key = (RSA.generate(2048) for _ in range(3))
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), MockGateway)
        cls.server.daemon_threads = False
        cls.gateway = "http://127.0.0.1:" + str(cls.server.server_port)
        thread = threading.Thread(target=cls.server.serve_forever)
        thread.start()
        cls.addClassCleanup(thread.join, 5)
        cls.addClassCleanup(cls.server.server_close)
        cls.addClassCleanup(cls.server.shutdown)

    def setUp(self):
        super().setUp()
        self.server.case = self
        self.errors, self.calls, self.business, self.track_requests, self.refunds = [], [], [], [], {}
        self.track_barrier = None
        self.fault, self.pending, self.trade, self.ali_state = None, False, uuid4().hex, "TRADE_SUCCESS"
        for name, key in (("merchant", self.merchant_key), ("ali", self.ali_key), ("wx", self.wx_key)):
            (self.root / name).write_bytes(key.export_key(pkcs=8))
            (self.root / (name + ".pub")).write_bytes(key.public_key().export_key())
        self.config = dict(RAG_ENV="development", RAG_PAYMENT_ENABLED_PROVIDERS="wechat_pay,alipay,sandbox",
                           ALIPAY_APP_ID=uuid4().hex, ALIPAY_PRIVATE_KEY_PATH=str(self.root / "merchant"),
                           ALIPAY_PUBLIC_KEY_PATH=str(self.root / "ali.pub"), ALIPAY_GATEWAY_URL=self.gateway + "/ali",
                           ALIPAY_SELLER_ID=uuid4().hex, ALIPAY_NOTIFY_URL=self.base + ALI_HOOK,
                           WECHAT_API_BASE_URL=self.gateway, WECHAT_NOTIFY_URL=self.base + WX_HOOK,
                           WECHAT_PRIVATE_KEY_PATH=str(self.root / "merchant"), WECHAT_MCH_ID=uuid4().hex,
                           WECHAT_APP_ID=uuid4().hex, WECHAT_API_V3_KEY=secrets.token_hex(16),
                           WECHAT_CERT_SERIAL_NO=uuid4().hex, WECHAT_PLATFORM_CERT_SERIAL_NO=uuid4().hex,
                           WECHAT_PLATFORM_PUBLIC_KEY_PATH=str(self.root / "wx.pub"), RAG_LOGISTICS_PROVIDER="kuaidi100",
                           KUAIDI100_CUSTOMER=uuid4().hex, KUAIDI100_KEY=secrets.token_hex(20), KUAIDI100_API_URL=self.gateway + "/tracks")
        os.environ.update(self.config)
        from providers.logistics import kuaidi100
        self.cache = kuaidi100
        self.cache.reset()
        self.addCleanup(self.cache.reset)

    def tearDown(self):
        self.assertFalse(self.errors, self.errors)

    def create(self, channel, number=None, key=None, expected=201, code=None):
        number = number or self.place()
        body = dict(client_request_id=key or uuid4().hex, provider=channel)
        return self.api(f"{ORDERS}/{number}/payment-intents", body, self.a, expected=expected, code=code)

    def sync(self, row, **options):
        return self.api(f'{ORDERS}/{row["order_no"]}/payment/sync', {}, self.a, **options)

    def post(self, path, raw, headers, expected=200, code=None):
        try:
            reply = urlopen(Request(self.base + path, raw, headers), timeout=15)
        except HTTPError as error:
            reply = error
        with reply:
            self.assertEqual(reply.status, expected)
            body = reply.read()
            if code:
                self.assertEqual(json.loads(body)["error"]["code"], code)
            elif path == ALI_HOOK:
                self.assertEqual(body, b"success")
            else:
                self.assertEqual(json.loads(body), dict(code="SUCCESS", message="成功"))

    def wx_headers(self, raw, offset=0):
        stamp, nonce = str(int(time.time()) + offset), secrets.token_hex(10)
        signature = signed(self.wx_key, f"{stamp}\n{nonce}\n".encode() + raw + b"\n")
        return {"Wechatpay-Timestamp": stamp, "Wechatpay-Nonce": nonce, "Wechatpay-Signature": signature,
                "Wechatpay-Serial": self.config["WECHAT_PLATFORM_CERT_SERIAL_NO"], "Content-Type": "application/json"}

    def wx_payment(self, number):
        return dict(mchid=self.config["WECHAT_MCH_ID"], appid=self.config["WECHAT_APP_ID"], trade_state="SUCCESS",
                    transaction_id=self.trade, amount=dict(total=8900, currency="CNY"), out_trade_no=number)

    def wx_notice(self, data, event_id, kind="TRANSACTION.SUCCESS", fault=None, **options):
        nonce, aad = secrets.token_hex(6), "transaction"
        cipher = AES.new(self.config["WECHAT_API_V3_KEY"].encode(), AES.MODE_GCM, nonce=nonce.encode())
        cipher.update(aad.encode())
        encrypted, tag = cipher.encrypt_and_digest(json.dumps(data).encode())
        if fault == "cipher":
            encrypted = bytes([encrypted[0] ^ 1]) + encrypted[1:]
        resource = dict(algorithm="AEAD_AES_256_GCM", nonce=nonce, associated_data="other" if fault == "aad" else aad,
                        ciphertext=b64encode(encrypted + tag).decode())
        raw = json.dumps(dict(id=event_id, event_type=kind, resource=resource)).encode()
        headers = self.wx_headers(raw, -600 if fault == "expired" else 0)
        if fault == "serial":
            headers["Wechatpay-Serial"] = uuid4().hex
        self.post(WX_HOOK, raw + b" " if fault == "signature" else raw, headers, **options)

    def notify(self, row, event_id=None, trade=None, amount=8900, currency="CNY", fault=None, **options):
        event_id, trade = event_id or uuid4().hex, trade or self.trade
        number = row["provider_out_trade_no"]
        if row["provider"] == WX:
            data = self.wx_payment(number)
            data.update(transaction_id=trade, amount=dict(total=amount, currency=currency))
            if fault == "identity":
                data["mchid"] = uuid4().hex
            self.wx_notice(data, event_id, fault=fault, **options)
        else:
            fields = dict(notify_id=event_id, trade_no=trade, out_trade_no=number, trade_status=self.ali_state,
                          app_id=self.config["ALIPAY_APP_ID"], seller_id=self.config["ALIPAY_SELLER_ID"],
                          total_amount=f"{amount // 100}.{amount % 100:02}", currency=currency)
            if fault == "identity":
                fields["seller_id"] = uuid4().hex
            signature = signed(self.ali_key, canonical(fields))
            fields.update(sign_type="RSA2", sign=signature if fault != "signature" else "bad")
            self.post(ALI_HOOK, urlencode(fields).encode(), {"Content-Type": "application/x-www-form-urlencoded"}, **options)

    def test_AC_P4_PAY_01_channels(self):
        number, key = self.place(), uuid4().hex
        channels = self.api(f"{ORDERS}/{number}/payment", token=self.a)["available_channels"]
        self.assertEqual([row["provider"] for row in channels], [WX, ALI, "SANDBOX"])
        self.assertTrue(channels[0]["recommended"] and channels[2]["is_sandbox"])
        first = self.intent(number, key)
        self.assertEqual(first, self.create(WX, number, key, 200))
        self.assertEqual(len(self.calls), 1)
        self.create(ALI, number, key, 409, "PAYMENT_INTENT_CONFLICT")
        self.create("other", number, expected=400, code="PAYMENT_PROVIDER_DISABLED")
        self.assertEqual(self.create("SANDBOX", number)["client_pay_params"], {})
        with patch.dict(os.environ, RAG_PAYMENT_ENABLED_PROVIDERS="sandbox,alipay", RAG_PAYMENT_SANDBOX_ENABLED="0"):
            self.assertEqual(self.intent(number)["provider"], ALI)
            self.create("SANDBOX", number, expected=400, code="PAYMENT_PROVIDER_DISABLED")
        with patch.dict(os.environ, RAG_ENV="production"):
            import app
            async def start():
                async with app.lifespan(app.app):
                    self.fail("unsafe startup")
            with self.assertRaisesRegex(RuntimeError, "RAG_PAYMENT_ENABLED_PROVIDERS"):
                asyncio.run(start())
            self.api("/readyz", expected=503)
            for path in ("/api/v1/payments/sandbox/webhook", "/api/v1/sandbox/payments/anything/simulate"):
                self.api(path, {}, expected=403, code="PAYMENT_SANDBOX_DISABLED")

    def test_AC_P4_PAY_02_alipay(self):
        row = self.create(ALI)
        fields = dict(parse_qsl(row["client_pay_params"]["order_string"]))
        signature = fields.pop("sign")
        merchant_verify(self.merchant_key, signature, canonical(fields))
        self.assertEqual(fields["method"], "alipay.trade.app.pay")
        biz = json.loads(fields["biz_content"])
        self.assertEqual((biz["total_amount"], biz["product_code"]), ("89.00", "QUICK_MSECURITY_PAY"))
        self.assertRegex(biz["out_trade_no"], r"^[a-zA-Z0-9]{6,32}$")
        self.notify(row, fault="signature", expected=401, code="PAYMENT_SIGNATURE_INVALID")
        for self.ali_state in ("WAIT_BUYER_PAY", "TRADE_CLOSED"):
            self.notify(row)
        self.assertEqual(self.count("payment_transactions"), 0)
        self.ali_state = "TRADE_FINISHED"
        self.notify(row)
        self.assertEqual(self.order(row["order_no"])["status"], "PAID")

    def test_AC_P4_PAY_03_wechat(self):
        row = self.create(WX)
        params = row["client_pay_params"]
        message = "\n".join(params[name] for name in ("app_id", "timestamp", "nonce_str", "prepay_id")) + "\n"
        merchant_verify(self.merchant_key, params["sign"], message.encode())
        self.assertRegex(params["out_trade_no"], r"^[A-Za-z0-9]{6,32}$")
        self.assertEqual(params["package"], "Sign=WXPay")
        for fault in ("signature", "serial", "expired", "cipher", "aad"):
            code = "PAYMENT_SIGNATURE_EXPIRED" if fault == "expired" else "PAYMENT_SIGNATURE_INVALID"
            self.notify(row, fault=fault, expected=401, code=code)
        self.assertEqual(self.count("payment_transactions"), 0)
        self.notify(row)
        self.assertEqual(self.order(row["order_no"])["status"], "PAID")

    def test_AC_P4_PAY_02_03_sync(self):
        for channel in (ALI, WX):
            self.trade = uuid4().hex
            row = self.create(channel)
            path = f'{ORDERS}/{row["order_no"]}/payment/sync'
            self.api(path, {}, self.b, expected=403, code="FORBIDDEN_CROSS_USER")
            self.api(path, {}, expected=401)
            for self.fault in (("sign", "disconnect") if channel == ALI else ("disconnect",)):
                before = self.query("SELECT * FROM orders")
                self.sync(row, expected=503, code="PAYMENT_PROVIDER_UNAVAILABLE")
                self.assertEqual(before, self.query("SELECT * FROM orders"))
            self.fault = None
            result = self.sync(row)
            self.assertEqual(result, dict(order_no=row["order_no"], order_status="PAID", payment_status="SUCCEEDED",
                                          synced_from_provider=True, provider=channel, provider_trade_no=self.trade,
                                          checked_intent_count=1, matched_intent_ids=[row['intent_id']],
                                          late_payment=None, duplicate_payment=None))
            count = len(self.calls)
            self.assertFalse(self.sync(row)["synced_from_provider"])
            self.assertEqual(count, len(self.calls))
            self.assertEqual(self.query("SELECT callback_id FROM payment_transactions WHERE order_no=?", (row["order_no"],))[0]["callback_id"],
                             f"sync:{channel}:{self.trade}")
            event = uuid4().hex
            self.notify(row, event)
            self.notify(row, event)
            self.rejected(lambda **kw: self.notify(row, **kw))
        self.assertEqual(self.count("payment_transactions"), 2)
        self.cli("preflight_check", "--env", "development", "--json")

    def branch_intent(self, channel):
        path = ORDERS.replace("default", self.sid)
        number = self.api(path, self.cart(item("P-90")), self.a, expected=201)["order_no"]
        return self.api(f"{path}/{number}/payment-intents", dict(client_request_id=uuid4().hex, provider=channel), self.a, expected=201)

    def test_AC_P4_PAY_02_03_branch_and_pending(self):
        row = self.branch_intent(ALI)
        path, number = ORDERS.replace("default", self.sid), row["order_no"]
        self.ali_state = "WAIT_BUYER_PAY"
        reply = self.api(f"{path}/{number}/payment/sync", {}, self.a)
        self.assertEqual((reply["order_status"], reply["payment_status"], reply["synced_from_provider"]),
                         ("PENDING_PAYMENT", "PENDING", True))
        self.ali_state = "TRADE_SUCCESS"
        self.notify(row)
        self.assertEqual(self.api(f"{path}/{number}", token=self.a)["status"], "PAID")
        self.assertEqual(self.count("payment_transactions"), 0)

    def hashes(self):
        return {p.name: hashlib.sha256(p.read_bytes()).digest() for p in self.root.glob("*.db")}

    def rejected(self, send):
        before = self.hashes()
        with self.assertLogs(level="WARNING") as logs:
            send(expected=409, code="PAYMENT_CALLBACK_CONFLICT")
        self.assertIn("PAYMENT_CALLBACK_CONFLICT", str(logs.output))
        self.assertEqual(before, self.hashes())

    def test_AC_P4_PAY_04_ambiguous(self):
        for channel in (ALI, WX):
            with self.subTest(channel=channel):
                self.trade = uuid4().hex
                main, other = self.create(channel), self.branch_intent(channel)
                self.query("UPDATE payment_intents SET provider_out_trade_no=? WHERE intent_id=?",
                           (other["provider_out_trade_no"], main["intent_id"]))
                self.rejected(lambda **kw: self.notify(other, **kw))
                self.rejected(lambda **kw: self.sync(main, **kw))
                self.rejected(lambda **kw: self.notify(main, **kw))

    def test_AC_P4_PAY_04_cross_store_keys(self):
        for channel in (ALI, WX):
            main, other = self.create(channel), self.branch_intent(channel)
            event, trade = uuid4().hex, uuid4().hex
            self.notify(main, event, trade)
            for callback, transaction in ((event, uuid4().hex), (uuid4().hex, trade), (event, trade)):
                with self.subTest(channel=channel, callback=callback == event, trade=transaction == trade):
                    self.rejected(lambda **kw: self.notify(other, callback, transaction, **kw))
            self.trade = trade
            self.rejected(lambda **kw: self.api(ORDERS.replace("default", self.sid) + "/" + other["order_no"]
                                                + "/payment/sync", {}, self.a, **kw))
            self.notify(other, trade=uuid4().hex)
            self.assertEqual(self.api(ORDERS.replace("default", self.sid) + "/" + other["order_no"], token=self.a)["status"], "PAID")
        self.assertEqual(self.count("payment_transactions"), 2)

    def test_AC_P4_PAY_04_atomic_sandbox(self):
        main, other = self.create("SANDBOX"), self.branch_intent("SANDBOX")
        event = self.event(main["order_no"])
        branch_event = event | dict(order_no=other["order_no"], store_id=self.sid)
        gate = threading.Barrier(2)
        def send(data):
            gate.wait(5)
            return self.hook(data, expected=None)[0]
        with ThreadPoolExecutor(2) as pool:
            self.assertEqual(sorted(pool.map(send, (event, branch_event))), [200, 409])
        self.assertEqual(len(self.query("SELECT 1 FROM payment_ownership WHERE callback_id IS NOT NULL")), 1)
        self.cli("preflight_check", "--env", "development", "--json")

    def test_AC_P4_PAY_04_unsettled_notices(self):
        main, other = self.create(ALI), self.branch_intent(ALI)
        event = uuid4().hex
        self.notify(main, event)
        for self.ali_state in ("WAIT_BUYER_PAY", "TRADE_CLOSED"):
            self.rejected(lambda **kw: self.notify(other, event, uuid4().hex, **kw))
            self.rejected(lambda **kw: self.notify(other, **kw))

    def test_AC_P4_PAY_05_branch_refund(self):
        self.pending = True
        other = self.branch_intent(WX)
        branch = self.root / f"merchant.{self.sid}.db"
        self.notify(other)
        self.notify(other, trade=uuid4().hex)
        refund, = self.query("SELECT * FROM refund_transactions", path=branch)
        self.api(RECON.replace("default", self.sid) + "/refunds/" + refund["refund_id"] + "/execute", {}, self.branch)
        data = dict(self.refunds[refund["idempotency_key"]], refund_status="SUCCESS", mchid=self.config["WECHAT_MCH_ID"])
        event = uuid4().hex
        self.rejected(lambda **kw: self.wx_notice(dict(data, out_refund_no=uuid4().hex), event, "REFUND.SUCCESS", **kw))
        main = self.create(WX)
        self.notify(main, trade=uuid4().hex)
        self.notify(main, trade=uuid4().hex)
        key = self.query("SELECT idempotency_key FROM refund_transactions")[0]["idempotency_key"]
        self.query("UPDATE refund_transactions SET idempotency_key=?", (data["out_refund_no"],))
        self.rejected(lambda **kw: self.wx_notice(data, event, "REFUND.SUCCESS", **kw))
        self.query("UPDATE refund_transactions SET idempotency_key=?", (key,))
        used = self.query("SELECT callback_id FROM payment_transactions LIMIT 1")[0]["callback_id"]
        self.rejected(lambda **kw: self.wx_notice(data, used, "REFUND.SUCCESS", **kw))
        for _ in range(2):
            self.wx_notice(data, event, "REFUND.SUCCESS")
        self.assertEqual(self.query("SELECT status FROM refund_transactions", path=branch)[0]["status"], "SUCCEEDED")
        self.assertEqual(self.query("SELECT status FROM refund_transactions")[0]["status"], "PENDING")
        self.cli("preflight_check", "--env", "development", "--json")

    def test_AC_P4_PAY_04_sync_ledger_exception(self):
        for channel in (WX, ALI):
            row, self.trade = self.create(channel), uuid4().hex
            self.query("UPDATE orders SET payable_cents=8800 WHERE order_no=?", (row["order_no"],))
            self.sync(row, expected=409, code="PAYMENT_AMOUNT_MISMATCH")
            event = uuid4().hex
            for _ in range(2):
                self.notify(row, event, expected=409, code="PAYMENT_AMOUNT_MISMATCH")
        self.assertEqual(self.count("payment_transactions"), 2)

    def test_AC_P4_PAY_04_conflicts_and_ledger(self):
        for channel in (ALI, WX):
            self.trade = uuid4().hex
            row = self.create(channel)
            self.notify(row, fault="identity", expected=409, code="PAYMENT_CALLBACK_CONFLICT")
            event = uuid4().hex
            self.notify(row, event)
            before, stock = self.order(row["order_no"]), self.stock()
            self.rejected(lambda **kw: self.notify(row, event, uuid4().hex, **kw))
            self.rejected(lambda **kw: self.notify(row, **kw))
            self.notify(row, trade=uuid4().hex, amount=780)
            after = self.order(row["order_no"])
            self.assertEqual(after["duplicate_payment"]["status"], "DUPLICATE_PAID_PENDING_REFUND")
            self.assertEqual(stock, self.stock())
            for name in ("paid_at", "paid_amount_cents", "status"):
                self.assertEqual(before[name], after[name])
            for amount, currency in ((100, "CNY"), (8900, "USD")):
                row, event, trade = self.create(channel), uuid4().hex, uuid4().hex
                count = self.count("payment_transactions")
                for _ in range(2):
                    self.notify(row, event, trade, amount, currency, expected=409, code="PAYMENT_AMOUNT_MISMATCH")
                self.assertEqual(self.count("payment_transactions"), count + 1)
                self.assertEqual(self.order(row["order_no"])["status"], "PENDING_PAYMENT")
            row, self.trade = self.create(channel), uuid4().hex
            self.due(row["order_no"])
            self.notify(row)
            result = self.sync(row)
            self.assertEqual(result["late_payment"]["status"], "LATE_PAID_PENDING_REFUND")
            self.assertEqual(result["order_status"], "CANCELED")
            self.assertEqual(len(self.query("SELECT 1 FROM payment_transactions WHERE order_no=?", (row["order_no"],))), 1)

    def test_AC_P4_PAY_05_concurrent_refunds(self):
        for channel in (ALI, WX):
            self.trade = uuid4().hex
            row = self.create(channel)
            self.notify(row)
            self.notify(row, trade=uuid4().hex)
            duplicate = self.order(row["order_no"])["duplicate_payment"]
            refund = self.query("SELECT * FROM refund_transactions WHERE refund_id=?", (duplicate["refund_id"],))[0]
            path = RECON + "/refunds/" + refund["refund_id"]
            self.pending = True
            self.parallel(lambda: self.api(path + "/execute", {}, self.admin, expected=None), 200, "REFUND_ALREADY_PROCESSED")
            field = "out_request_no" if channel == ALI else "out_refund_no"
            self.assertEqual(self.business[-1][field], refund["idempotency_key"])
            self.assertEqual(self.api(path + "/sync", {}, self.admin)["status"], "SUCCEEDED")
            self.assertEqual(self.query("SELECT reconcile_status FROM payment_transactions WHERE txn_id=?",
                                        (duplicate["txn_id"],))[0]["reconcile_status"], "RESOLVED_REFUNDED")
            self.assertTrue(self.summary()["is_balanced"])
            sale = self.apply(row["order_no"])["after_sale_no"]
            self.pending = False
            self.parallel(lambda: self.review(sale, expected=None), 200, "REFUND_ALREADY_PROCESSED")
            self.assertEqual(self.order(row["order_no"])["refunded_amount_cents"], 8900)
            self.assertEqual(len(self.query("SELECT DISTINCT payment_txn_id FROM refund_transactions WHERE order_no=?",
                                            (row["order_no"],))), 2)
            self.assertTrue(self.summary()["is_balanced"])

    def test_AC_P4_PAY_05_refund_events(self):
        self.pending = True
        for status in ("SUCCESS", "ABNORMAL", "CLOSED"):
            self.trade = uuid4().hex
            row = self.create(WX)
            self.due(row["order_no"])
            self.sync(row)
            refund = self.query("SELECT * FROM refund_transactions WHERE order_no=?", (row["order_no"],))[0]
            path = RECON + "/refunds/" + refund["refund_id"] + "/execute"
            self.parallel(lambda: self.api(path, {}, self.admin, expected=None), 200, "REFUND_ALREADY_PROCESSED")
            data = dict(self.refunds[refund["idempotency_key"]], refund_status=status, mchid=self.config["WECHAT_MCH_ID"])
            event, kind = uuid4().hex, "REFUND." + status
            self.wx_notice(dict(data, amount=dict(refund=1)), event, kind, expected=409, code="PAYMENT_AMOUNT_MISMATCH")
            self.wx_notice(data, event, kind)
            self.wx_notice(data, event, kind)
            result = self.query("SELECT * FROM refund_transactions WHERE refund_id=?", (refund["refund_id"],))[0]
            self.assertEqual(result["status"], "SUCCEEDED" if status == "SUCCESS" else "FAILED")
            self.assertEqual(self.summary()["is_balanced"], status == "SUCCESS")

    def test_AC_P4_PAY_05_async_after_sale(self):
        row = self.create(WX)
        self.notify(row)
        sale = self.apply(row["order_no"])["after_sale_no"]
        self.pending = True
        self.assertEqual(self.review(sale)["status"], "REFUNDING")
        data = dict(next(iter(self.refunds.values())), refund_status="SUCCESS", mchid=self.config["WECHAT_MCH_ID"])
        for _ in range(2):
            self.wx_notice(data, uuid4().hex, "REFUND.SUCCESS")
        self.assertEqual(self.stock(), 50)
        self.assertEqual(self.order(row["order_no"])["status"], "REFUNDED")
        self.assertTrue(self.summary()["is_balanced"])

    def test_AC_P4_PAY_05_unknown_refund_result(self):
        row = self.create(ALI)
        self.notify(row)
        sale = self.apply(row["order_no"])["after_sale_no"]
        self.fault = "disconnect"
        result = self.review(sale)
        self.assertEqual(result["refund"]["status"], "PENDING")
        self.review(sale, expected=409, code="REFUND_ALREADY_PROCESSED")
        self.fault = None
        path = RECON + "/refunds/" + result["refund"]["refund_id"] + "/sync"
        self.assertEqual(self.api(path, {}, self.admin)["status"], "SUCCEEDED")
        self.assertTrue(self.summary()["is_balanced"])

    def test_AC_P4_PAY_06_no_credentials(self):
        files = [*ROOT.glob("*.py"), *ROOT.glob("providers/*.py"), *ROOT.glob("scripts/*.py"), *ROOT.glob("deploy/**/*")]
        for path in files:
            if path.is_file():
                text = path.read_text(encoding="utf-8")
                self.assertFalse(re.search(r"-----BEGIN (?:RSA |ENCRYPTED )?PRIVATE KEY-----", text), path.name)
                self.assertFalse(re.search(r'''(?i)(?:KEY|SECRET|TOKEN|PASSWORD)['"]?\s*[:=]\s*b?['"]?[0-9A-Za-z+/=_-]{32}(?:['"\s,]|$)''', text), path.name)
                self.assertFalse(re.search(r'''(?:WECHAT_MCH_ID|ALIPAY_APP_ID|ALIPAY_SELLER_ID)\s*=\s*['"]?[0-9]{6,}''', text), path.name)
                if "deploy" in path.parts:
                    for host in re.findall(r"https?://([\w.-]+)", text):
                        self.assertTrue(host in ("127.0.0.1", "api.example.invalid") or host.startswith("REPLACE_WITH_"), path.name)

    def shipment(self, company="顺丰速运", tracking_no=TRACK["logistics_no"]):
        number = self.place()
        self.simulate(self.create("SANDBOX", number)["intent_id"])
        self.ship(number, dict(TRACK, logistics_company=company, logistics_no=tracking_no))
        return number

    def tracks(self, number):
        return self.api(f"{ORDERS}/{number}/logistics", token=self.a)

    def test_AC_P4_LOG_01_mapping(self):
        for company, code in (("顺丰速运", "shunfeng"), ("中通快递", "zhongtong"), ("YuanTong", "yuantong")):
            number = self.shipment(company)
            for reply in (self.tracks(number), self.order(number)):
                self.assertEqual((reply["track_source"], reply["degraded"]), ("THIRD_PARTY", False))
                self.assertEqual(reply["events"][0]["source"], "KUAIDI100")
                self.assertEqual(len(reply["events"]), 2)
            request = self.track_requests[-1]
            self.assertEqual(request["com"], code)
            self.assertEqual(request.get("phone"), ADDRESS["recipient_phone"][-4:] if company == "顺丰速运" else None)

    def test_AC_P4_LOG_02_cache(self):
        number = self.shipment()
        clock = 1000
        self.cache.reset(lambda: clock)
        with self.assertLogs(level="INFO") as logs:
            for _ in range(5):
                self.tracks(number)
        output = "\n".join(logs.output)
        for value in (self.config["KUAIDI100_KEY"], ADDRESS["recipient_phone"], self.config["KUAIDI100_CUSTOMER"], "sign="):
            self.assertFalse(value in output)
        self.assertEqual(self.cache.stats, dict(hits=4, misses=1, fallbacks=0))
        self.assertEqual(len(self.calls), 1)
        clock += 301
        self.tracks(number)
        self.assertEqual(len(self.calls), 2)
        with self.assertRaises(TypeError):
            self.cache.stats["hits"] = 0
        with patch.dict(os.environ, KUAIDI100_CACHE_MAX_ITEMS="1"):
            self.cache.query_tracks("中通", "SF-999999", [])
            self.tracks(number)
        self.assertEqual(len(self.calls), 4)

    def test_AC_P4_LOG_02_recipients(self):
        first = self.shipment()
        address = self.address(self.b, recipient_phone="13800000002")
        second = self.api(ORDERS, self.cart(address=address), self.b, expected=201)["order_no"]
        self.hook(self.event(second))
        self.ship(second)
        self.fault = "recipient"
        def fetch(i):
            return self.api(f"{ORDERS}/{(first, second)[i]}/logistics", token=(self.a, self.b)[i])
        for mode in ("hot", "cooldown", "concurrent"):
            with self.subTest(mode=mode):
                self.cache.reset()
                self.track_requests.clear()
                if mode == "concurrent":
                    self.track_barrier = threading.Barrier(2)
                    with ThreadPoolExecutor(2) as pool:
                        a, b = pool.map(fetch, (0, 1))
                elif mode == "hot":
                    a, b = fetch(0), fetch(1)
                else:
                    b, a = fetch(1), fetch(0)
                self.assertEqual([a["track_source"], b["track_source"]], ["THIRD_PARTY", "LOCAL_FALLBACK"])
                self.assertTrue(b["degraded"])
                self.assertNotIn("A专属", str(b["events"]))
                self.assertEqual(fetch(1), b)
                self.assertNotIn("A专属", str(self.api(f"{ORDERS}/{second}", token=self.b)["events"]))
                self.assertCountEqual([r["phone"] for r in self.track_requests], ["0001", "0002"])

    def test_AC_P4_LOG_02_mask(self):
        number = self.shipment()
        self.fault = "recipient"
        logistics, order = self.tracks(number), self.order(number)
        self.assertEqual(order["address_snapshot"]["recipient_phone"], ADDRESS["recipient_phone"])
        for events in (logistics["events"], order["events"], next(iter(self.cache.cache.values()))[1]):
            self.assertEqual(events[0]["description"], "A专属 138****5678 / 138****5678 / 138****5678 单号9138123456780")

    def test_AC_P4_LOG_02_phone_and_waybill(self):
        number = self.shipment(tracking_no="SF-13976543210")
        cases = [("派件员 " + phone, "派件员 138****5678") for phone in (
            "13812345678", "138 12 34 5678", "138-12-34-5678", "138-123-45678", "1381 234 5678",
            "138 1234 56 78", "1 3 8 1 2 3 4 5 6 7 8", "138.12.34.5678", "138‑12—34－5678",
            "138  12-34\t5678", "138\t12\t34\t5678")]
        cases += [(label + "13812345678", label + "138****5678")
                  for label in ("TEL-", "MOB", "FAX-", "CALL-", "Phone", "Tel", "PhoneSF")]
        cases += [
            ("运单 SF-13976543210", "运单 SF-13976543210"),
            ("SF138-12-34-5678，电话+86-138-12-34-5678", "SF138****5678，电话+86-138****5678"),
            ("派件员A 138 12 34 5678，电话+8613812345678", "派件员A 138****5678，电话+86138****5678"),
            ("派件员 +86 138 12 34 5678，备用 +86 138-12-34-5678", "派件员 +86 138****5678，备用 +86 138****5678"),
            ("运单SF13976543210、YT-13812345678、JD 13812345678，电话13976543210、138.12.34.5678，单号91381234567801234",
             "运单SF13976543210、YT-138****5678、JD 138****5678，电话139****3210、138****5678，单号91381234567801234"),
        ]
        numeric = self.shipment(tracking_no="139-7654-3210")
        for field in ("context", "description"):
            for raw, expected in cases:
                self.check_track_text(number, field, raw, expected)
            self.check_track_text(numeric, field, "运单号：139-7654-3210，单号13976543210，派件员电话13976543210，单号13812345678",
                                  "运单号：139-7654-3210，单号13976543210，派件员电话139****3210，单号138****5678")
            self.check_track_text(numeric, field, "物流单号是：[13976543210]，快递单（13976543210），运单号为，13976543210",
                                  "物流单号是：[13976543210]，快递单（13976543210），运单号为，13976543210")

    def test_AC_P4_LOG_02_courier_labels(self):
        sf = self.shipment(tracking_no="SF-13976543210")
        numeric = self.shipment(tracking_no="13976543210")
        cases = [
            (sf, "派件员A 13812345678", "派件员A 138****5678"),
            (sf, "运单 SF-13976543210，派件员电话 Tel 13812345678", "运单 SF-13976543210，派件员电话 Tel 138****5678"),
            (sf, "派件员A138-12-34-5678", "派件员A138****5678"),
            (sf, "Hotel：sf 13976543210，Recall：Sf—13976543210", "Hotel：sf 13976543210，Recall：Sf—13976543210"),
            (sf, "Hotel SF - 13976543210，运单号：S F—13976543210", "Hotel SF - 13976543210，运单号：S F—13976543210"),
            (numeric, "运单号：NO 13976543210，运单号：AB-13976543210", "运单号：NO 139****3210，运单号：AB-139****3210"),
            (sf, "XSF-13976543210，SF-13976543210X", "XSF-139****3210，SF-139****3210X"),
            (numeric, "电话13812345678 运单号13976543210", "电话138****5678 运单号13976543210"),
        ]
        labels = ("Tel", "PHONE", "mobile", "Mob", "CALL", "Contact", "CourierA", "Cell", "Fax", "SMS", "PH",
                  "快递员", "收件人", "拨打", "致电", "备用", "客服", "座机", "热线")
        raw = "；".join(label + " 张三：（SF-13976543210）" for label in labels)
        cases.append((sf, raw, raw.replace("13976543210", "139****3210")))
        for label in ("派件员AB", "ID", "NO", "派件员电话ID", "联系手机NO", "派件员AB-", "派件员电话WX",
                      "派件员电话SF", "派件员电话YT-"):
            cases.append((sf, label + "13812345678", label + "138****5678"))
        for number, tracking in ((sf, "SF-13976543210"), (numeric, "13976543210")):
            cases += [
                (number, "运单号13976543210，派件员B 13976543210", "运单号13976543210，派件员B 139****3210"),
                (number, "您的快递单号为【13976543210】，派件员13812345678", "您的快递单号为【13976543210】，派件员138****5678"),
                (number, "运单编号：13976543210，联系13812345678", "运单编号：13976543210，联系138****5678"),
                (number, "运单号：13812345678，YT-13976543210，NO13976543210", "运单号：138****5678，YT-139****3210，NO139****3210"),
                (number, "+8613976543210，运单号：+86-139 7654 3210", "+86139****3210，运单号：+86-139****3210"),
            ]
            for label in ("派件员AB", "派件员电话ID", "联系手机NO", "派件员B ", "联系手机", "电话", "电话SF-"):
                lead = "运单号：" + tracking + "，" + label
                cases.append((number, lead + "13976543210", lead + "139****3210"))
            for label in ("运单号：{}", "运单编号：{}", "快递单号：{}", "物流单号：{}", "物流编号：{}", "快递单号为【{}】",
                          "运单号（{}）", "运单号({})", "运单号[{}]", "运单号「{}」", "快递单号是：『{}』", "物流单号是：[{}]"):
                lead = label.format(tracking)
                cases.append((number, lead + "，联系手机13976543210，备用13812345678", lead + "，联系手机139****3210，备用138****5678"))
            for grouped in ("139-7654-3210", "139 7654 3210", "139‑7654—3210"):
                lead = "运单号：" + grouped + "，电话"
                cases.append((number, lead + "13976543210", lead + "139****3210"))
        for tracking in ("sf-13976543210", "Sf13976543210", "S-13976543210", "ABCDE13976543210"):
            lead = "运单号：" + tracking + "，手机"
            cases.append((self.shipment(tracking_no=tracking), lead + "13812345678", lead + "138****5678"))
        for field in ("context", "description"):
            for number, raw, expected in cases:
                self.check_track_text(number, field, raw, expected)

    def check_track_text(self, number, field, raw, expected):
        with self.subTest(field=field, raw=raw):
            self.cache.reset()
            tracking_no = self.query("SELECT logistics_no FROM orders WHERE order_no=?", (number,))[0]["logistics_no"]
            key = ("default", number, "shunfeng", tracking_no, ADDRESS["recipient_phone"][-4:])
            row = {"ftime": "2099-01-02 03:04:05", field: raw}
            reply = json.dumps(dict(status="200", data=[row])).encode()
            with patch.object(MockGateway, "tracks", return_value=reply) as gateway:
                logistics = self.tracks(number)
                cached = self.cache.cache[key][1]
                before = deepcopy(cached)
                order = self.order(number)
                gateway.assert_called_once()
            self.assertIs(self.cache.cache[key][1], cached)
            self.assertEqual(cached, before)
            self.assertEqual(self.cache.stats, dict(misses=1, hits=1, fallbacks=0))
            self.assertFalse(self.cache.pending)
            self.assertEqual(order["address_snapshot"], ADDRESS)
            for result in (logistics, order):
                self.assertEqual(result["logistics_no"], tracking_no)
                self.assertEqual((result["track_source"], result["degraded"]), ("THIRD_PARTY", False))
            descriptions = [events[0]["description"] for events in (cached, logistics["events"], order["events"])]
            self.assertEqual(descriptions, [expected] * 3)

    def test_AC_P4_LOG_02_response_mask(self):
        number = self.shipment(tracking_no="YT-13812345678")
        raw = "电话138-12-34-5678，运单YT-13812345678"
        event = dict(time="2099-01-02 03:04:05", description=raw, source="KUAIDI100")
        with patch.object(self.cache, "fetch_tracks", return_value=[event]):
            for reply in (self.tracks(number), self.order(number)):
                self.assertEqual(reply["events"][0]["description"], "电话138****5678，运单YT-13812345678")
        self.assertEqual(event["description"], raw)

    def test_AC_P4_LOG_02_scope(self):
        number = TRACK["logistics_no"]
        for store, order, phone in (("default", "one", "0001"), (self.sid, "one", "0001"),
                                    (self.sid, "two", "0001"), (self.sid, "two", "0002")):
            self.cache.query_tracks("顺丰", number, [], phone, store, order)
        self.assertEqual(len(self.track_requests), 4)

    def test_AC_P4_LOG_03_fallback(self):
        number = self.shipment()
        with patch.dict(os.environ, RAG_LOGISTICS_PROVIDER="manual"):
            local = self.tracks(number)["events"]
        for self.fault in ("slow", "http", "json", "code", "data", "disconnect", "missing", "unknown", "tls"):
            self.cache.reset()
            self.calls.clear()
            values = {}
            if self.fault == "missing":
                values["KUAIDI100_KEY"] = ""
            if self.fault == "tls":
                values["KUAIDI100_API_URL"] = self.gateway.replace("http:", "https:") + "/tracks"
            if self.fault == "unknown":
                self.query("UPDATE orders SET logistics_company='未知专线' WHERE order_no=?", (number,))
            with self.subTest(fault=self.fault), patch.dict(os.environ, values):
                started = time.monotonic()
                for reply in (self.tracks(number), self.order(number)):
                    self.assertEqual((reply["track_source"], reply["degraded"], reply["events"]), ("LOCAL_FALLBACK", True, local))
                self.assertLess(time.monotonic() - started, 3.4)
                self.assertEqual(len(self.calls), 0 if self.fault in ("unknown", "missing", "tls") else 1)
            self.query("UPDATE orders SET logistics_company='顺丰速运' WHERE order_no=?", (number,))

    def cli(self, script, *args, ok=True):
        result = subprocess.run([sys.executable, "-B", ROOT / "scripts" / (script + ".py"), *args], timeout=40,
                                capture_output=True, encoding="utf-8", env=os.environ | {"PYTHONUTF8": "1"})
        for value in (self.key, self.config["WECHAT_API_V3_KEY"], self.config["KUAIDI100_KEY"], self.config["ALIPAY_APP_ID"]):
            self.assertNotIn(value, result.stdout + result.stderr)
        reply = json.loads(result.stdout)
        self.assertEqual(result.returncode == 0, ok, reply.get("errors"))
        return reply

    def test_AC_P4_OPS_01_package(self):
        for name in ("caddy/Caddyfile.example", "nginx/songyu-mall.conf.example", "systemd/songyu-mall.service.example",
                     "env/production.env.example", "README.md", "android-release-signing.md"):
            self.assertTrue((ROOT / "deploy" / name).is_file())
        for name in ("caddy/Caddyfile.example", "nginx/songyu-mall.conf.example", "README.md"):
            self.assertIn("127.0.0.1:8075", (ROOT / "deploy" / name).read_text(encoding="utf-8"))

    def production_config(self):
        (self.root / 'media').mkdir(exist_ok=True)
        config = self.config | environment(self.root) | dict(RAG_ENV="production", RAG_PAYMENT_WEBHOOK_SECRET=self.key,
                    RAG_MEDIA_DIR=str(self.root / 'media'),
                    RAG_PAYMENT_ENABLED_PROVIDERS="wechat_pay,alipay", RAG_PAYMENT_SANDBOX_ENABLED="0")
        for name in config:
            if name.endswith("_URL") and config[name]:
                config[name] = "https://gateway.test/" + name
        return config

    def test_AC_P4_OPS_02_preflight(self):
        config = self.production_config()
        path = self.root / "production.env"
        def check(values, ok):
            path.write_text("\n".join(f"{name}={value}" for name, value in values.items()), encoding="utf-8")
            return self.cli("preflight_check", "--env-file", path, "--env", "production", "--json", ok=ok)
        self.assertTrue(check(config, True)["ok"])
        broken = self.root / "broken"
        broken.write_bytes(secrets.token_bytes(128))
        short = self.root / "short"
        short.write_bytes(RSA.generate(1024).export_key(pkcs=8))
        for name, value in (("RAG_PAYMENT_ENABLED_PROVIDERS", "alipay,sandbox"), ("RAG_PAYMENT_SANDBOX_ENABLED", "1"),
                            ("WECHAT_API_V3_KEY", secrets.token_hex(10)), ("WECHAT_API_V3_KEY", "x" * 32),
                            ("ALIPAY_PRIVATE_KEY_PATH", broken), ("ALIPAY_PRIVATE_KEY_PATH", ""), ("ALIPAY_PRIVATE_KEY_PATH", short),
                            ("WECHAT_PLATFORM_PUBLIC_KEY_PATH", self.root / "merchant"),
                            ("KUAIDI100_KEY", ""), ("KUAIDI100_API_URL", self.gateway), ("KUAIDI100_TIMEOUT_SECONDS", "11"),
                            ("WECHAT_PLATFORM_CERT_SERIAL_NO", ""), ("ALIPAY_NOTIFY_URL", "http://mall.test")):
            with self.subTest(field=name):
                self.assertIn(name, check(config | {name: value}, False)["errors"])

    def test_AC_P4_OPS_02_wrong_index(self):
        import production
        with patch.dict(os.environ, self.production_config()):
            self.assertEqual(production.preflight("production"), [])
        self.query("DROP INDEX idx_pi_provider_out_trade_no")
        self.query("CREATE UNIQUE INDEX idx_pi_provider_out_trade_no ON payment_intents(intent_id) WHERE intent_id IS NOT NULL")
        with patch.dict(os.environ, self.production_config()):
            self.assertIn("idx_pi_provider_out_trade_no", production.preflight("production"))
            self.cli("preflight_check", "--env", "production", "--json", ok=False)
        self.cli("db_migrate", "--dry-run", ok=False)

    def test_AC_P4_OPS_02_index_drift(self):
        branch = self.root / f"merchant.{self.sid}.db"
        for path, name, change in (
                (branch, "idx_pi_provider_out_trade_no", ("NOT NULL", "NULL")),
                (branch, "idx_pi_provider_out_trade_no", ("UNIQUE ", "")),
                (None, "idx_owner_callback_id", ("provider,callback_id", "callback_id,provider")),
                (None, "idx_owner_provider_trade_no", ("NOT NULL", "NULL")),
                (None, "idx_owner_out_refund_no", ("UNIQUE ", ""))):
            with self.subTest(index=name, change=change):
                sql = self.query("SELECT sql FROM sqlite_master WHERE name=?", (name,), path)[0]["sql"]
                self.query("DROP INDEX " + name, path=path)
                self.query(sql.replace(*change), path=path)
                self.assertIn(name, self.cli("preflight_check", "--env", "development", "--json", ok=False)["errors"])
                self.assertEqual(self.cli("db_migrate", "--dry-run", ok=False)["error"], name)
                self.query("DROP INDEX " + name, path=path)
                self.query(sql, path=path)

    def test_AC_P4_OPS_02_ownership_conflicts(self):
        main, other = self.create(ALI), self.branch_intent(ALI)
        self.notify(main)
        self.notify(other, trade=uuid4().hex)
        branch = self.root / f"merchant.{self.sid}.db"
        for field in ("provider_out_trade_no", "callback_id", "provider_trade_no"):
            table = "payment_intents" if field == "provider_out_trade_no" else "payment_transactions"
            read = f"SELECT {field} FROM {table}"
            update = f"UPDATE {table} SET {field}=?"
            original = self.query(read, path=branch)[0][field]
            self.query(update, (self.query(read)[0][field],), branch)
            self.assertIn(field + "_conflict", self.cli("preflight_check", "--env", "development", "--json", ok=False)["errors"])
            self.assertIn(field, self.cli("db_migrate", "--dry-run", ok=False)["error"])
            before = self.hashes()
            self.assertIn(field, self.cli("db_migrate", "--apply", "--backup-dir", self.root / "snapshots", ok=False)["error"])
            self.assertEqual(before, self.hashes())
            self.query(update, (original,), branch)
        self.query("UPDATE payment_ownership SET store_id='default' WHERE store_id=?", (self.sid,))
        self.cli("preflight_check", "--env", "development", "--json", ok=False)
        self.cli("db_migrate", "--dry-run", ok=False)

    def test_AC_P4_OPS_03_deploy(self):
        args = ("preflight_check", "--deploy-check", "--allow-placeholders", "--json")
        self.assertTrue(self.cli(*args)["ok"])
        self.cli("preflight_check", "--deploy-check", ok=False)
        for file, flag, old, new in (("caddy/Caddyfile.example", "--caddyfile", "", "auto_https off\n"),
                                    ("caddy/Caddyfile.example", "--caddyfile", "127.0.0.1", "192.0.2.1"),
                                    ("nginx/songyu-mall.conf.example", "--nginx-conf", "TLSv1.2", "TLSv1.1"),
                                    ("nginx/songyu-mall.conf.example", "--nginx-conf", "Strict-Transport-Security", "Removed"),
                                    ("systemd/songyu-mall.service.example", "--systemd-unit", "User=songyu", "User=root"),
                                    ("systemd/songyu-mall.service.example", "--systemd-unit", "127.0.0.1", "0.0.0.0"),
                                    ("systemd/songyu-mall.service.example", "--systemd-unit", "ExecStartPre=", "#ExecStartPre=")):
            path = self.root / "mutated"
            path.write_text((ROOT / "deploy" / file).read_text(encoding="utf-8").replace(old, new, 1), encoding="utf-8")
            self.cli(*args, flag, path, ok=False)
        deployed = []
        for file, flag in (("caddy/Caddyfile.example", "--caddyfile"), ("nginx/songyu-mall.conf.example", "--nginx-conf")):
            path = self.root / flag
            path.write_text((ROOT / "deploy" / file).read_text(encoding="utf-8").replace("api.example.invalid", "mall.test"), encoding="utf-8")
            deployed.extend((flag, path))
        self.cli("preflight_check", "--deploy-check", *deployed)
        path.write_text(path.read_text(encoding="utf-8").replace("mall.test", "REPLACE_WITH_DOMAIN"), encoding="utf-8")
        self.cli("preflight_check", "--deploy-check", *deployed, ok=False)

    def test_AC_P4_OPS_03_schema_roundtrip(self):
        self.create("SANDBOX")
        self.hook(self.event(self.place()))
        self.roundtrip(3, 1)
        self.assertNotIn("provider_out_trade_no", [row["name"] for row in self.query("PRAGMA table_info(payment_intents)")])

    def test_AC_P4_OPS_03_old_v4(self):
        row = self.branch_intent(WX)
        self.notify(row)
        self.notify(row, trade=uuid4().hex)
        self.notify(self.create(ALI))
        self.roundtrip(4, 6)

    def roundtrip(self, version, backfilled):
        self.api("/auth/register", dict(username="second_store", password=secrets.token_urlsafe(20), name="第二分店"), expected=201)
        self.query("DROP TABLE payment_ownership")
        stores = list(self.root.glob("merchant*.db"))
        self.assertEqual(len(stores), 3)
        for path in stores:
            self.query("UPDATE store_meta SET value='4' WHERE key='schema_version'", path=path)
        for path in self.root.glob('*.db'):
            self.query('PRAGMA user_version=4', path=path)
        if version == 3:
            for path in stores:
                self.query("DROP INDEX idx_pi_provider_out_trade_no", path=path)
                for column in ("provider_channel", "provider_out_trade_no"):
                    self.query("ALTER TABLE payment_intents DROP COLUMN " + column, path=path)
                self.query("UPDATE store_meta SET value='3' WHERE key='schema_version'", path=path)
            for path in self.root.glob("*.db"):
                self.query("PRAGMA user_version=3", path=path)
        def dump():
            result = {}
            for path in self.root.glob("*.db"):
                with self.merchant.database(path) as db:
                    db.row_factory = None
                    result[path.name] = list(db.iterdump())
            return result
        original = dump()
        self.assertEqual(len(original), 4)
        before = self.hashes()
        manifest = self.cli("db_backup", "--output-dir", self.root / "snapshots", "--verify")["manifest"]
        self.cli("db_verify", "--manifest", manifest, "--json")
        plan = self.cli("db_migrate", "--dry-run")["changes"]
        self.assertEqual(plan["main"]["payment_ownership"], dict(created=True, backfilled=backfilled))
        self.assertEqual(before, self.hashes())
        for i in range(2):
            changes = self.cli("db_migrate", "--apply", "--backup-manifest", manifest)["changes"]
            if i:
                self.assertEqual(changes["main"]["payment_ownership"], dict(created=False, backfilled=0))
                self.assertEqual(migrated, dump())
            else:
                self.assertEqual(plan, changes)
                migrated = dump()
        self.assertEqual(self.count("payment_ownership"), backfilled)
        with patch.dict(os.environ, self.production_config()):
            self.cli("preflight_check", "--env", "production", "--json")
        for path in stores:
            self.assertEqual(self.query("PRAGMA user_version", path=path)[0]["user_version"], 5)
            self.assertTrue(self.query("SELECT 1 FROM sqlite_master WHERE name='idx_pi_provider_out_trade_no'", path=path))
        if version == 3:
            self.assertEqual(self.query("SELECT provider_channel,provider_out_trade_no FROM payment_intents"),
                             [dict(provider_channel=None, provider_out_trade_no=None)])
        before = self.hashes()
        self.cli("db_rollback", "--manifest", manifest, "--dry-run")
        self.assertEqual(before, self.hashes())
        result = self.cli("db_rollback", "--manifest", manifest, "--confirm-restore")
        self.cli("db_verify", "--manifest", result["emergency_manifest"])
        self.assertEqual(original, dump())
        for path in self.root.glob("*.db"):
            self.assertEqual(self.query("PRAGMA user_version", path=path)[0]["user_version"], version)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as temp, patch.dict(os.environ, environment(Path(temp))):
        unittest.main(verbosity=2)
