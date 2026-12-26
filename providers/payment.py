from abc import ABC, abstractmethod
from datetime import datetime
import hmac
import json
import logging
import os
from pathlib import Path
import re
import secrets
import time
from typing import Annotated, Literal
from urllib.parse import urlsplit
from uuid import uuid4

from fastapi import HTTPException
from pydantic import BaseModel, Field, ValidationError

import merchant
from customer import fail
from migration import now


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


def not_implemented(*args, **kwargs):
    fail(501, "PROVIDER_NOT_IMPLEMENTED", "渠道尚未接入")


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
    create_payment_intent = verify_webhook = query_payment = refund = query_refund = not_implemented

    def validate_config(self, env_mode):
        errors = []
        for name in self.required:
            value = os.getenv(name, "").strip()
            if not value or (name.endswith("_PATH") and not Path(value).is_file()):
                errors.append(name)
            elif name.endswith("_KEY") and env_mode == "production" and weak(value):
                errors.append(name)
            elif name.endswith("_PATH"):
                try:
                    with open(value, "rb") as stream:
                        if len(stream.read(32)) < (32 if env_mode == "production" else 1):
                            errors.append(name)
                except OSError:
                    errors.append(name)
            elif name.endswith("_URL") and (not value.startswith("https://") or not urlsplit(value).hostname):
                errors.append(name)
        return errors


class WechatPayProvider(Gateway):
    provider_name = "WECHAT_PAY"
    required = ("WECHAT_MCH_ID", "WECHAT_APP_ID", "WECHAT_API_V3_KEY", "WECHAT_PRIVATE_KEY_PATH", "WECHAT_CERT_SERIAL_NO")


class AlipayProvider(Gateway):
    provider_name = "ALIPAY"
    required = ("ALIPAY_APP_ID", "ALIPAY_PRIVATE_KEY_PATH", "ALIPAY_PUBLIC_KEY_PATH", "ALIPAY_GATEWAY_URL")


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


def invalid_signature():
    logging.warning("Sandbox webhook rejected: invalid signature")
    fail(401, "PAYMENT_SIGNATURE_INVALID", "支付回调签名无效")


def payment_provider():
    name = os.getenv("RAG_PAYMENT_PROVIDER", "sandbox")
    provider = {"sandbox": SandboxPaymentProvider, "wechat_pay": WechatPayProvider, "alipay": AlipayProvider}.get(name)
    if not provider or (name == "sandbox" and os.getenv("RAG_ENV") == "production"):
        fail(503, "PROVIDER_CONFIG_INVALID", "支付渠道配置无效")
    return provider()
