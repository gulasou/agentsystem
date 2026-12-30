from abc import ABC, abstractmethod
from base64 import b64decode
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import hmac
import json
import logging
import os
import re
import secrets
import time
from typing import Annotated, Literal
from urllib.parse import parse_qsl, quote, urlencode
from uuid import uuid4

from Crypto.Cipher import AES
from fastapi import HTTPException
from pydantic import BaseModel, Field, ValidationError

import merchant
from customer import fail
from migration import now
from providers.gateway import compact, placeholder, request, setting, sign, validate_fields, verify


Identifier = Annotated[str, Field(min_length=1, max_length=128, pattern=r"^\S+$")]


class Callback(BaseModel):
    callback_id: Identifier
    provider_trade_no: Identifier
    store_id: Identifier
    order_no: Identifier
    intent_id: Identifier | None = None
    event_type: Literal["PAYMENT_SUCCEEDED", "PAYMENT_FAILED"]
    paid_cents: int = Field(strict=True, ge=-(2**63), le=2**63 - 1)
    currency: Annotated[str, Field(min_length=1, max_length=16)]
    paid_at: datetime


def weak(value):
    text = value.strip().lower()
    return (len(text) < 32 or len(set(text)) < 8 or text in (text + text)[1:-1]
            or any(word in text for word in ("changeme", "password", "replace_me", "placeholder")))


def invalid_signature():
    fail(401, "PAYMENT_SIGNATURE_INVALID", "支付回调签名无效")


def mismatch():
    fail(409, "PAYMENT_CALLBACK_CONFLICT", "支付渠道或交易标识不匹配")


def refund_result(status, reference):
    return dict(status=status, provider_refund_no=reference,
                failure_reason="渠道退款失败" if status == "FAILED" else None)


class PaymentProvider(ABC):
    provider_name: str
    can_auto_refund = False

    @abstractmethod
    def validate_config(self, env_mode): ...

    @abstractmethod
    def create_payment_intent(self, req): ...

    @abstractmethod
    def verify_webhook(self, headers, raw_body): ...

    @abstractmethod
    def query_payment(self, provider_trade_no, order_no): ...

    @abstractmethod
    def refund(self, req): ...

    @abstractmethod
    def query_refund(self, provider_refund_no, refund_id): ...


class Gateway(PaymentProvider):
    can_auto_refund = True

    def validate_config(self, env_mode):
        return validate_fields(self.required, env_mode)

    def intent(self, req, prepay, **params):
        return dict(provider=self.provider_name, provider_prepay_id=prepay,
                    client_pay_params=dict(channel=self.provider_name, out_trade_no=req["provider_out_trade_no"],
                                           expires_at=req["expires_at"], **params))


class WechatPayProvider(Gateway):
    provider_name = "WECHAT_PAY"
    required = ("WECHAT_MCH_ID", "WECHAT_APP_ID", "WECHAT_API_V3_KEY", "WECHAT_PRIVATE_KEY_PATH", "WECHAT_CERT_SERIAL_NO",
                "WECHAT_PLATFORM_PUBLIC_KEY_PATH", "WECHAT_PLATFORM_CERT_SERIAL_NO", "WECHAT_API_BASE_URL", "WECHAT_NOTIFY_URL")

    def validate_config(self, env_mode):
        errors = super().validate_config(env_mode)
        key = setting("WECHAT_API_V3_KEY")
        if "WECHAT_API_V3_KEY" not in errors and (len(key.encode()) != 32 or weak(key)):
            errors.append("WECHAT_API_V3_KEY")
        return errors

    def authenticate(self, headers, raw, webhook=False):
        stamp, nonce = headers["Wechatpay-Timestamp"], headers["Wechatpay-Nonce"]
        if not nonce or not stamp.isdigit() or headers["Wechatpay-Serial"] != setting("WECHAT_PLATFORM_CERT_SERIAL_NO"):
            raise ValueError("headers")
        if abs(int(time.time()) - int(stamp)) > int(os.getenv("RAG_PAYMENT_SIGN_WINDOW_SECONDS", "300")):
            if webhook:
                fail(401, "PAYMENT_SIGNATURE_EXPIRED", "支付回调时间戳已过期")
            raise ValueError("timestamp")
        verify("WECHAT_PLATFORM_PUBLIC_KEY_PATH", f"{stamp}\n{nonce}\n".encode() + raw + b"\n", headers["Wechatpay-Signature"])

    def api(self, path, data=None):
        stamp, nonce = str(int(time.time())), secrets.token_hex(16)
        method, body = ("POST", compact(data)) if data is not None else ("GET", "")
        signature = sign("WECHAT_PRIVATE_KEY_PATH", f"{method}\n{path}\n{stamp}\n{nonce}\n{body}\n")
        auth = (f'WECHATPAY2-SHA256-RSA2048 mchid="{setting("WECHAT_MCH_ID")}",nonce_str="{nonce}",'
                f'timestamp="{stamp}",serial_no="{setting("WECHAT_CERT_SERIAL_NO")}",signature="{signature}"')
        raw, headers = request(setting("WECHAT_API_BASE_URL").rstrip("/") + path, body.encode() if body else None,
                               {"Authorization": auth, "Content-Type": "application/json", "Accept": "application/json"})
        if setting("WECHAT_API_BASE_URL").startswith("https://") or "Wechatpay-Signature" in headers:
            self.authenticate(headers, raw)
        return json.loads(raw)

    def create_payment_intent(self, req):
        app, partner = setting("WECHAT_APP_ID"), setting("WECHAT_MCH_ID")
        data = dict(appid=app, mchid=partner, description="松屿商城订单", out_trade_no=req["provider_out_trade_no"],
                    notify_url=setting("WECHAT_NOTIFY_URL"), amount=dict(total=req["amount_cents"], currency=req["currency"]),
                    time_expire=datetime.fromisoformat(req["expires_at"]).isoformat(timespec="seconds"))
        prepay = self.api("/v3/pay/transactions/app", data)["prepay_id"]
        if not isinstance(prepay, str) or not prepay:
            raise ValueError("prepay_id")
        stamp, nonce = str(int(time.time())), secrets.token_hex(16)
        signature = sign("WECHAT_PRIVATE_KEY_PATH", f"{app}\n{stamp}\n{nonce}\n{prepay}\n")
        params = dict(app_id=app, partner_id=partner, prepay_id=prepay, package="Sign=WXPay", nonce_str=nonce,
                      timestamp=stamp, sign=signature)
        scheme = urlencode(dict(partnerid=partner, prepayid=prepay, package="Sign=WXPay", noncestr=nonce,
                                timestamp=stamp, sign=signature))
        return self.intent(req, prepay, **params, scheme_url=f"weixin://app/{app}/pay/?{scheme}")

    def payment(self, data):
        if data.get("mchid") != setting("WECHAT_MCH_ID") or data.get("appid") != setting("WECHAT_APP_ID"):
            mismatch()
        state = data["trade_state"]
        if state != "SUCCESS":
            return dict(status={"CLOSED": "CLOSED", "REVOKED": "CLOSED", "PAYERROR": "FAILED"}.get(state, "PENDING"))
        return dict(status="SUCCEEDED", out_trade_no=data["out_trade_no"], provider_trade_no=data["transaction_id"],
                    paid_cents=data["amount"]["total"], currency=data["amount"]["currency"], paid_at=data.get("success_time") or now())

    def verify_webhook(self, headers, raw_body):
        try:
            self.authenticate(headers, raw_body, True)
            event = json.loads(raw_body)
            resource = event["resource"]
            nonce = resource["nonce"].encode()
            if resource["algorithm"] != "AEAD_AES_256_GCM" or len(nonce) != 12:
                invalid_signature()
            cipher = AES.new(setting("WECHAT_API_V3_KEY").encode(), AES.MODE_GCM, nonce=nonce)
            cipher.update(resource.get("associated_data", "").encode())
            encrypted = b64decode(resource["ciphertext"], validate=True)
            data = json.loads(cipher.decrypt_and_verify(encrypted[:-16], encrypted[-16:]))
            kind = event["event_type"]
            if kind == "TRANSACTION.SUCCESS" and data["trade_state"] == "SUCCESS":
                return dict(callback_id=event["id"], **self.payment(data))
            if kind in ("REFUND.SUCCESS", "REFUND.ABNORMAL", "REFUND.CLOSED"):
                if data.get("mchid") != setting("WECHAT_MCH_ID") or data["refund_status"] != kind.split(".")[1]:
                    mismatch()
                return dict(callback_id=event["id"], **self.refund_data(data, data["refund_status"]))
            mismatch()
        except (ValueError, TypeError, KeyError, AttributeError, IndexError):
            invalid_signature()

    def query_payment(self, provider_trade_no, order_no):
        path = "/v3/pay/transactions/out-trade-no/" + quote(order_no, safe="") + "?" + urlencode({"mchid": setting("WECHAT_MCH_ID")})
        data = self.api(path)
        if data["out_trade_no"] != order_no:
            mismatch()
        return self.payment(data)

    def refund_data(self, data, state):
        status = {"SUCCESS": "SUCCEEDED", "ABNORMAL": "FAILED", "CLOSED": "FAILED", "PROCESSING": "PENDING"}[state]
        if not data.get("refund_id") or not data.get("out_refund_no") or not isinstance(data.get("amount"), dict):
            mismatch()
        return dict(refund_result(status, data["refund_id"]), out_refund_no=data["out_refund_no"],
                    out_trade_no=data.get("out_trade_no"), transaction_id=data.get("transaction_id"), amount=data.get("amount"))

    def refund(self, req):
        data = self.api("/v3/refund/domestic/refunds", dict(transaction_id=req["provider_trade_no"],
                        out_refund_no=req["idempotency_key"], notify_url=setting("WECHAT_NOTIFY_URL"),
                        amount=dict(refund=req["refund_cents"], total=req["paid_cents"], currency=req["currency"])))
        return self.refund_data(data, data["status"])

    def query_refund(self, provider_refund_no, refund_id):
        data = self.api("/v3/refund/domestic/refunds/" + quote(refund_id, safe=""))
        return self.refund_data(data, data["status"])


def alipay_text(fields):
    return "&".join(f"{key}={value}" for key, value in sorted(fields.items()) if value)


def alipay_time(value):
    return datetime.fromisoformat(value).astimezone(timezone(timedelta(hours=8))).strftime("%Y-%m-%d %H:%M:%S")


def yuan(cents):
    return format(Decimal(cents) / 100, ".2f")


def cents(value):
    if not re.fullmatch(r"[0-9]{1,16}(?:\.[0-9]{1,2})?", str(value)):
        fail(409, "PAYMENT_AMOUNT_MISMATCH", "渠道交易金额格式无效")
    return int(Decimal(str(value)) * 100)


class AlipayProvider(Gateway):
    provider_name = "ALIPAY"
    required = ("ALIPAY_APP_ID", "ALIPAY_PRIVATE_KEY_PATH", "ALIPAY_PUBLIC_KEY_PATH", "ALIPAY_GATEWAY_URL", "ALIPAY_NOTIFY_URL")

    def validate_config(self, env_mode):
        errors = super().validate_config(env_mode)
        if placeholder(setting("ALIPAY_SELLER_ID")):
            errors.append("ALIPAY_SELLER_ID")
        return errors

    def params(self, method, business, created_at=None):
        fields = dict(app_id=setting("ALIPAY_APP_ID"), method=method, format="JSON", charset="utf-8", sign_type="RSA2",
                      timestamp=alipay_time(created_at or now()), version="1.0", biz_content=compact(business))
        if created_at:
            fields["notify_url"] = setting("ALIPAY_NOTIFY_URL")
        fields["sign"] = sign("ALIPAY_PRIVATE_KEY_PATH", alipay_text(fields))
        return urlencode(sorted(fields.items()), quote_via=quote)

    def create_payment_intent(self, req):
        number = req["provider_out_trade_no"]
        business = dict(out_trade_no=number, total_amount=yuan(req["amount_cents"]), subject="松屿商城订单",
                        product_code="QUICK_MSECURITY_PAY", time_expire=alipay_time(req["expires_at"]))
        order = self.params("alipay.trade.app.pay", business, req["created_at"])
        return self.intent(req, number, order_string=order,
                           scheme_url="alipays://platformapi/startapp?appId=20000067&url=" + quote(order, safe=""))

    def payment(self, data):
        state = data["trade_status"]
        if state in ("WAIT_BUYER_PAY", "TRADE_CLOSED"):
            return dict(status="PENDING" if state == "WAIT_BUYER_PAY" else "CLOSED",
                        out_trade_no=data.get("out_trade_no"), provider_trade_no=data.get("trade_no"))
        if state not in ("TRADE_SUCCESS", "TRADE_FINISHED"):
            mismatch()
        paid_at = data.get("gmt_payment") or data.get("send_pay_date")
        if paid_at:
            paid_at = datetime.strptime(paid_at, "%Y-%m-%d %H:%M:%S").replace(tzinfo=timezone(timedelta(hours=8)))
        return dict(status="SUCCEEDED", out_trade_no=data["out_trade_no"], provider_trade_no=data["trade_no"],
                    paid_cents=cents(data["total_amount"]), currency=data.get("trans_currency", data.get("currency", "CNY")),
                    paid_at=paid_at or now())

    def verify_webhook(self, headers, raw_body):
        if headers.get("content-type", "").split(";")[0].strip().lower() != "application/x-www-form-urlencoded":
            raise HTTPException(415, "仅接受表单通知")
        try:
            pairs = parse_qsl(raw_body.decode(), keep_blank_values=True, strict_parsing=True, errors="strict")
            fields = dict(pairs)
            if len(pairs) != len(fields) or fields.pop("sign_type", "RSA2") != "RSA2":
                invalid_signature()
            signature = fields.pop("sign")
            verify("ALIPAY_PUBLIC_KEY_PATH", alipay_text(fields).encode(), signature)
            seller = setting("ALIPAY_SELLER_ID")
            if fields.get("app_id") != setting("ALIPAY_APP_ID") or (seller and fields.get("seller_id") != seller):
                mismatch()
            return dict(callback_id=fields.get("notify_id"), **self.payment(fields))
        except (KeyError, ValueError, TypeError):
            invalid_signature()

    def api(self, method, **business):
        raw, _ = request(setting("ALIPAY_GATEWAY_URL"), self.params(method, business).encode())
        text = raw.decode()
        field = method.replace(".", "_") + "_response"
        envelope = json.loads(text)
        matches = list(re.finditer(r'"' + field + r'"\s*:\s*', text))
        if len(matches) != 1:
            raise ValueError("response")
        start = matches[0].end()
        data, end = json.JSONDecoder().raw_decode(text, start)
        verify("ALIPAY_PUBLIC_KEY_PATH", text[start:end].encode(), envelope["sign"])
        if data["code"] != "10000":
            raise ValueError("gateway rejected request")
        for name in ("out_trade_no", "out_request_no", "trade_no"):
            if name in data and name in business and data[name] != business[name]:
                mismatch()
        return data

    def query_payment(self, provider_trade_no, order_no):
        return self.payment(self.api("alipay.trade.query", out_trade_no=order_no))

    def refund(self, req):
        data = self.api("alipay.trade.refund", trade_no=req["provider_trade_no"],
                        out_request_no=req["idempotency_key"], refund_amount=yuan(req["refund_cents"]))
        if "refund_fee" in data and cents(data["refund_fee"]) != req["refund_cents"]:
            fail(409, "PAYMENT_AMOUNT_MISMATCH", "退款金额与原请求不一致")
        return refund_result("SUCCEEDED" if data.get("fund_change") == "Y" else "PENDING", req["idempotency_key"])

    def query_refund(self, provider_refund_no, refund_id):
        data = self.api("alipay.trade.fastpay.refund.query", out_trade_no=provider_refund_no, out_request_no=refund_id)
        state = {"REFUND_SUCCESS": "SUCCEEDED", "REFUND_FAIL": "FAILED"}.get(data.get("refund_status"), "PENDING")
        result = refund_result(state, refund_id)
        if "refund_amount" in data:
            result["amount"] = dict(refund=cents(data["refund_amount"]))
        return result


def secret():
    key = os.getenv("RAG_PAYMENT_WEBHOOK_SECRET", "")
    if not key.strip():
        fail(503, "PAYMENT_CONFIG_MISSING", "支付验签服务未配置")
    return key.encode()


def signature(stamp, nonce, raw):
    return hmac.digest(secret(), f"{stamp}.{nonce}.".encode() + raw, "sha256").hex()


class SandboxPaymentProvider(PaymentProvider):
    provider_name = "SANDBOX"

    def validate_config(self, env_mode):
        return ["RAG_PAYMENT_PROVIDER"] if env_mode == "production" else []

    @property
    def can_auto_refund(self):
        return os.getenv("RAG_PAYMENT_SANDBOX_ENABLED") == "1" and os.getenv("RAG_ENV") != "production"

    def require_enabled(self):
        if not self.can_auto_refund:
            fail(403, "SANDBOX_DISABLED", "沙箱模拟未开启")

    def create_payment_intent(self, req):
        return dict(provider=self.provider_name, provider_prepay_id=req.get("intent_id") or req["client_request_id"],
                    client_pay_params={})

    def simulate(self, row, body):
        self.require_enabled()
        intent_id = row["intent_id"]
        amount = body.simulate_paid_cents if body.simulate_paid_cents is not None else row["amount_cents"]
        raw = json.dumps(dict(callback_id="cb_" + intent_id, provider_trade_no="trade_" + intent_id,
                              store_id=row["store_id"], order_no=row["order_no"], intent_id=intent_id,
                              event_type="PAYMENT_" + body.outcome, paid_cents=amount,
                              currency=row["currency"], paid_at=now())).encode()
        stamp, nonce = str(int(time.time())), secrets.token_hex(16)
        return raw, {"x-sandbox-timestamp": stamp, "x-sandbox-nonce": nonce,
                     "x-sandbox-signature": signature(stamp, nonce, raw)}

    def verify_webhook(self, headers, raw_body):
        headers = {name.lower(): value for name, value in headers.items()}
        stamp = headers.get("x-sandbox-timestamp", "")
        nonce = headers.get("x-sandbox-nonce", "")
        signed = headers.get("x-sandbox-signature", "")
        if not re.fullmatch(r"[0-9]{1,12}", stamp) or not re.fullmatch(r"[A-Za-z0-9]{16,64}", nonce):
            invalid_signature()
        expected = signature(stamp, nonce, raw_body)
        if abs(int(time.time()) - int(stamp)) > int(os.getenv("RAG_PAYMENT_SIGN_WINDOW_SECONDS", "300")):
            logging.warning("Sandbox webhook rejected: expired timestamp")
            fail(401, "PAYMENT_SIGNATURE_EXPIRED", "支付回调时间戳已过期")
        if not re.fullmatch("[0-9a-f]{64}", signed) or not hmac.compare_digest(expected, signed):
            invalid_signature()
        try:
            event = Callback.model_validate_json(raw_body.decode("utf-8"))
        except (ValidationError, UnicodeError):
            raise HTTPException(422, "支付回调格式错误")
        if event.paid_at.tzinfo is None:
            raise HTTPException(422, "支付时间必须包含时区")
        return event

    def refund(self, req):
        self.require_enabled()
        if req.get("simulate_refund_fail"):
            return dict(status="FAILED", provider_refund_no=None, failure_reason="沙箱退款失败")
        return dict(status="SUCCEEDED", provider_refund_no="sb_" + uuid4().hex, failure_reason=None)

    def query_payment(self, provider_trade_no, order_no):
        with merchant.database() as db:
            row = db.execute("""SELECT status,paid_cents,currency,provider_trade_no FROM payment_transactions
                                WHERE order_no=? AND (provider_trade_no=? OR (? IS NULL AND status='SUCCEEDED'))""",
                             (order_no, provider_trade_no, provider_trade_no)).fetchone()
            return dict(row) if row else None

    def query_refund(self, provider_refund_no, refund_id):
        with merchant.database() as db:
            row = db.execute("""SELECT status,provider_refund_no,failure_reason FROM refund_transactions
                                WHERE refund_id=? AND (? IS NULL OR provider_refund_no=?)""",
                             (refund_id, provider_refund_no, provider_refund_no)).fetchone()
            return dict(row) if row else None


PROVIDERS = {"sandbox": SandboxPaymentProvider, "wechat_pay": WechatPayProvider, "alipay": AlipayProvider}


def enabled_providers():
    names = os.getenv("RAG_PAYMENT_ENABLED_PROVIDERS", "").strip() or os.getenv("RAG_PAYMENT_PROVIDER", "sandbox")
    return list(dict.fromkeys(value.strip().lower() for value in names.split(",")))


def channels():
    labels = {"wechat_pay": "微信支付", "alipay": "支付宝", "sandbox": "沙箱模拟支付"}
    result = []
    for name in enabled_providers():
        if name == "sandbox" and not SandboxPaymentProvider().can_auto_refund:
            continue
        if name in labels:
            item = dict(provider=name.upper(), display_name=labels[name], enabled=True, recommended=name == "wechat_pay")
            if name == "sandbox":
                item["is_sandbox"] = True
            result.append(item)
    return result


def payment_provider(channel=None):
    names = enabled_providers()
    name = names[0] if channel is None else channel.lower()
    provider = PROVIDERS.get(name)
    if channel is not None and name not in names:
        fail(400, "PAYMENT_PROVIDER_DISABLED", "该支付渠道未启用")
    if not provider or (name == "sandbox" and os.getenv("RAG_ENV") == "production"):
        fail(503, "PROVIDER_CONFIG_INVALID", "支付渠道配置无效")
    return provider()
