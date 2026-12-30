"""Offline AC-P4 checks. Run python -B test_phase4.py with local, disposable databases."""
from base64 import b64decode, b64encode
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
                                          late_payment=None, duplicate_payment=None))
            count = len(self.calls)
            self.assertFalse(self.sync(row)["synced_from_provider"])
            self.assertEqual(count, len(self.calls))
            self.assertEqual(self.query("SELECT callback_id FROM payment_transactions WHERE order_no=?", (row["order_no"],))[0]["callback_id"],
                             f"sync:{channel}:{self.trade}")
            event = uuid4().hex
            self.notify(row, event)
            self.notify(row, event)
            self.notify(row, expected=409, code="PAYMENT_CALLBACK_CONFLICT")
        self.assertEqual(self.count("payment_transactions"), 2)

    def test_AC_P4_PAY_02_03_branch_and_pending(self):
        path = ORDERS.replace("default", self.sid)
        number = self.api(path, self.cart(item("P-90")), self.a, expected=201)["order_no"]
        row = self.api(f"{path}/{number}/payment-intents", dict(client_request_id=uuid4().hex, provider=ALI), self.a, expected=201)
        self.ali_state = "WAIT_BUYER_PAY"
        reply = self.api(f"{path}/{number}/payment/sync", {}, self.a)
        self.assertEqual((reply["order_status"], reply["payment_status"], reply["synced_from_provider"]),
                         ("PENDING_PAYMENT", "PENDING", True))
        self.ali_state = "TRADE_SUCCESS"
        self.notify(row)
        self.assertEqual(self.api(f"{path}/{number}", token=self.a)["status"], "PAID")
        self.assertEqual(self.count("payment_transactions"), 0)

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
            self.notify(row, event, uuid4().hex, expected=409, code="PAYMENT_CALLBACK_CONFLICT")
            self.notify(row, expected=409, code="PAYMENT_CALLBACK_CONFLICT")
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

    def shipment(self, company="顺丰速运"):
        number = self.place()
        self.simulate(self.create("SANDBOX", number)["intent_id"])
        self.ship(number, dict(TRACK, logistics_company=company))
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

    def test_AC_P4_OPS_02_preflight(self):
        config = self.config | environment(self.root) | dict(RAG_ENV="production", RAG_PAYMENT_WEBHOOK_SECRET=self.key,
                    RAG_PAYMENT_ENABLED_PROVIDERS="wechat_pay,alipay", RAG_PAYMENT_SANDBOX_ENABLED="0")
        for name in config:
            if name.endswith("_URL") and config[name]:
                config[name] = "https://gateway.test/" + name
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
        stores = [self.root / "merchant.db", self.root / f"merchant.{self.sid}.db"]
        for path in stores:
            self.query("DROP INDEX idx_pi_provider_out_trade_no", path=path)
            for column in ("provider_channel", "provider_out_trade_no"):
                self.query("ALTER TABLE payment_intents DROP COLUMN " + column, path=path)
            self.query("UPDATE store_meta SET value='3' WHERE key='schema_version'", path=path)
        for path in self.root.glob("*.db"):
            self.query("PRAGMA user_version=3", path=path)
        manifest = self.cli("db_backup", "--output-dir", self.root / "snapshots", "--verify")["manifest"]
        self.cli("db_verify", "--manifest", manifest, "--json")
        self.cli("db_migrate", "--dry-run")
        self.assertEqual(self.query("PRAGMA user_version")[0]["user_version"], 3)
        for _ in range(2):
            self.cli("db_migrate", "--apply", "--backup-manifest", manifest)
        for path in stores:
            self.assertEqual(self.query("PRAGMA user_version", path=path)[0]["user_version"], 4)
            self.assertTrue(self.query("SELECT 1 FROM sqlite_master WHERE name='idx_pi_provider_out_trade_no'", path=path))
        self.assertEqual(self.query("SELECT provider_channel,provider_out_trade_no FROM payment_intents"),
                         [dict(provider_channel=None, provider_out_trade_no=None)])
        result = self.cli("db_rollback", "--manifest", manifest, "--confirm-restore")
        self.cli("db_verify", "--manifest", result["emergency_manifest"])
        self.assertEqual(self.query("PRAGMA user_version")[0]["user_version"], 3)
        self.assertNotIn("provider_out_trade_no", [row["name"] for row in self.query("PRAGMA table_info(payment_intents)")])


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as temp, patch.dict(os.environ, environment(Path(temp))):
        unittest.main(verbosity=2)
