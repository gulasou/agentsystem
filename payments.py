"""Payment ledger, refunds and per-store reconciliation."""
from datetime import date, timezone
import hashlib
import json
import os
import time
from typing import Literal
from uuid import uuid4

from fastapi import APIRouter, Depends, HTTPException, Request, Response
from fastapi.responses import PlainTextResponse
from fastapi.concurrency import run_in_threadpool
from pydantic import BaseModel, ConfigDict, Field

import commerce
import merchant
import production
import payment_ownership as ownership
from commerce import ADMIN, STORE, Amount, locked_order, readonly, store_key, stores
from commerce import payment_conflict as conflict
from customer import Page, User, fail
from migration import now
from providers.gateway import payment_call
from providers.payment import Callback, Identifier, SandboxPaymentProvider, channels, enabled_providers, payment_provider

router = APIRouter()
admin = APIRouter()
PAID_STATES = ("PAID", "SHIPPED", "COMPLETED", "AFTER_SALE_OPEN", "REFUNDED")


class Intent(BaseModel):
    client_request_id: Identifier
    provider: Identifier | None = None


@router.post(STORE + "/orders/{order_no}/payment-intents", status_code=201)
def intent(store_id: str, order_no: str, user: User, body: Intent, response: Response):
    selected = body.provider
    if selected is None and os.getenv("RAG_PAYMENT_ENABLED_PROVIDERS"):
        available = channels()
        if available:
            selected = available[0]["provider"]
    provider = payment_provider(selected)
    channel = provider.provider_name
    sandbox = isinstance(provider, SandboxPaymentProvider)
    if sandbox and not provider.can_auto_refund and (body.provider or os.getenv("RAG_PAYMENT_ENABLED_PROVIDERS")):
        fail(400, "PAYMENT_PROVIDER_DISABLED", "该支付渠道未启用")
    if not sandbox and provider.validate_config(os.getenv("RAG_ENV", "development")):
        fail(503, "PROVIDER_CONFIG_INVALID", "支付渠道配置无效")
    with locked_order(order_no, user, payment=True) as (db, order):
        if order["status"] == "CANCELED" and order["canceled_reason"] == "PAYMENT_TIMEOUT":
            fail(409, "ORDER_PAYMENT_EXPIRED", "订单支付已超时，已取消并释放库存")
        commerce.require_state(order, "PENDING_PAYMENT")
        args = (store_key(), user, body.client_request_id)
        row = db.execute("""SELECT * FROM payment_intents WHERE store_id=? AND customer_id=?
                            AND client_request_id=?""", args).fetchone()
        if row:
            if row["order_no"] != order_no:
                fail(409, "DUPLICATE_REQUEST_CONFLICT", "支付请求已关联其他订单")
            if row["provider"] != channel:
                fail(409, "PAYMENT_INTENT_CONFLICT", "切换支付渠道请使用新的请求编号")
            verify_intent(db, row)
            response.status_code = 200
        else:
            stamp = now()
            intent_id, number = "pi_" + uuid4().hex, uuid4().hex
            ownership.insert(db, ownership.Owner(channel, store_key(), order_no, intent_id, number))
            db.execute("""INSERT INTO payment_intents(intent_id,store_id,customer_id,client_request_id,order_no,
                          amount_cents,currency,status,expires_at,created_at,updated_at,provider,provider_channel,provider_out_trade_no)
                          VALUES(?,?,?,?,?,?,?,'CREATED',?,?,?,?,?,?)""",
                       (intent_id, *args, order_no, order["payable_cents"], order["currency"],
                        order["payment_deadline_at"], stamp, stamp, channel, channel, number))
            row = db.execute("SELECT * FROM payment_intents WHERE rowid=last_insert_rowid()").fetchone()
        key = 'prepay:' + row['intent_id']
        if sandbox:
            return {**row, **payment_call(provider.create_payment_intent, dict(row)), 'sandbox_enabled': provider.can_auto_refund}
        saved = db.execute('SELECT value FROM store_meta WHERE key=?', (key,)).fetchone()
        if saved:
            return {**row, **json.loads(saved[0]), 'sandbox_enabled': False}
        if row['status'] == 'FAILED':
            if db.execute('SELECT 1 FROM payment_transactions WHERE intent_id=?', (row['intent_id'],)).fetchone():
                fail(409, 'PAYMENT_INTENT_CONFLICT', '请使用新的支付请求编号')
            db.execute("UPDATE payment_intents SET status='CREATED',updated_at=? WHERE intent_id=?", (now(), row['intent_id']))
    try:
        payload = payment_call(provider.create_payment_intent, dict(row))
    except HTTPException:
        with merchant.database() as db:
            db.execute('BEGIN IMMEDIATE')
            db.execute("""UPDATE payment_intents SET status='FAILED',updated_at=? WHERE intent_id=? AND status='CREATED'
                          AND NOT EXISTS(SELECT 1 FROM store_meta WHERE key=?)""", (now(), row['intent_id'], key))
        raise
    with locked_order(order_no, user, payment=True) as (db, order):
        commerce.require_state(order, 'PENDING_PAYMENT')
        current = db.execute('SELECT * FROM payment_intents WHERE intent_id=?', (row['intent_id'],)).fetchone()
        if (not current or current['order_no'] != order_no or current['customer_id'] != user
                or current['provider_out_trade_no'] != row['provider_out_trade_no'] or current['status'] != 'CREATED'
                or current['amount_cents'] != order['payable_cents']):
            conflict()
        verify_intent(db, current)
        if channel == 'WECHAT_PAY':
            db.execute("""DELETE FROM store_meta WHERE key LIKE 'prepay:%' AND NOT EXISTS
                          (SELECT 1 FROM payment_intents WHERE intent_id=substr(key,8) AND expires_at>?)""", (now(),))
            db.execute('INSERT OR IGNORE INTO store_meta VALUES(?,?,?)', (key, json.dumps(payload), now()))
            payload = json.loads(db.execute('SELECT value FROM store_meta WHERE key=?', (key,)).fetchone()[0])
        return {**current, **payload, 'sandbox_enabled': False}


@router.get(STORE + "/orders/{order_no}/payment")
def payment(store_id: str, order_no: str, user: User):
    with locked_order(order_no, user) as (db, order):
        latest = db.execute("SELECT * FROM payment_intents WHERE order_no=? ORDER BY rowid DESC LIMIT 1",
                            (order_no,)).fetchone()
        rows = db.execute("""SELECT txn_id,intent_id,provider_trade_no,status,paid_cents,currency,paid_at,
                             reconcile_status,exception_code FROM payment_transactions WHERE order_no=?
                             ORDER BY rowid DESC""", (order_no,))
        return {"order_no": order_no, "order_status": order["status"], "paid_amount_cents": order["paid_amount_cents"],
                "intent": dict(latest) if latest else None, "transactions": [dict(r) for r in rows],
                "available_channels": channels()}


def unique_match(sql, args):
    matches = []
    for store in stores():
        with readonly(store) as db:
            matches.extend((store, row) for row in db.execute(sql, args))
    if len(matches) != 1:
        conflict()
    store, row = matches[0]
    if row["store_id"] != (store.id or "default"):
        conflict()
    return store, row


def check_transaction_keys(channel, callback, trade=None, exclude=None):
    for store in stores():
        if store.id != exclude:
            with readonly(store) as db:
                if db.execute("""SELECT 1 FROM payment_transactions WHERE provider=?
                                 AND (callback_id=? OR provider_trade_no=?)""", (channel, callback, trade)).fetchone():
                    conflict()


def match_intent(channel, number):
    if not isinstance(number, str) or not number:
        conflict()
    store, row = unique_match("""SELECT * FROM payment_intents WHERE provider_out_trade_no=?
                                 OR (provider_out_trade_no IS NULL AND order_no=? AND provider=?)""",
                              (number, number, channel))
    if row["provider"] != channel:
        conflict()
    return store, row


def verify_intent(db, row):
    if row["provider_channel"] not in (None, row["provider"]):
        conflict()
    if row["provider_out_trade_no"] is not None:
        ownership.require(db, ownership.Owner(row["provider"], row["store_id"], row["order_no"],
                                              row["intent_id"], row["provider_out_trade_no"]))
    elif db.execute("""SELECT 1 FROM payment_ownership WHERE provider_out_trade_no=?
                       OR (intent_id=? AND provider_out_trade_no IS NOT NULL)""", (row["order_no"], row["intent_id"])).fetchone():
        conflict()


def receive(raw, headers):
    if "sandbox" not in enabled_providers() or os.getenv("RAG_ENV") == "production":
        fail(403, "PAYMENT_SANDBOX_DISABLED", "沙箱支付未启用")
    provider = SandboxPaymentProvider()
    event = provider.verify_webhook(headers, raw)
    nonce, stamp = headers["x-sandbox-nonce"], headers["x-sandbox-timestamp"]
    store, order = unique_match("SELECT store_id FROM orders WHERE order_no=?", (event.order_no,))
    if order["store_id"] != event.store_id:
        conflict()
    return record(store, provider, event, raw, nonce, stamp)


def record(store, provider, event, raw, nonce, stamp, out_trade_no=None):
    channel = provider.provider_name
    sync_id = f"sync:{channel}:{event.provider_trade_no}"
    with commerce.payment_database(store) as db:
        db.execute("BEGIN IMMEDIATE")
        if event.intent_id:
            intent_row = db.execute("SELECT * FROM payment_intents WHERE intent_id=? AND order_no=? AND provider=?",
                                    (event.intent_id, event.order_no, channel)).fetchone()
            if (not intent_row or intent_row["store_id"] != event.store_id
                    or (out_trade_no and out_trade_no != (intent_row["provider_out_trade_no"] or event.order_no))):
                conflict()
            verify_intent(db, intent_row)
        check_transaction_keys(channel, event.callback_id, event.provider_trade_no, store.id)
        owner = ownership.Owner(channel, event.store_id, event.order_no, event.intent_id,
                                callback_id=event.callback_id, provider_trade_no=event.provider_trade_no)
        previous = db.execute("""SELECT * FROM payment_transactions WHERE callback_id=? OR provider_trade_no=?""",
                              (event.callback_id, event.provider_trade_no)).fetchall()
        if previous:
            txn = previous[0]
            same_sync = channel != "SANDBOX" and sync_id in (txn["callback_id"], event.callback_id)
            if (len(previous) > 1 or txn["provider"] != channel or (txn["callback_id"] != event.callback_id and not same_sync)
                    or txn["provider_trade_no"] != event.provider_trade_no or txn["order_no"] != event.order_no
                    or txn["paid_cents"] != max(event.paid_cents, 0)
                    or (txn["paid_cents"] == 0 and json.loads(txn["raw_payload_json"])["paid_cents"] != event.paid_cents)
                    or txn["currency"] != event.currency or txn["intent_id"] != event.intent_id
                    or (txn["status"] == "FAILED") != (event.event_type == "PAYMENT_FAILED")):
                conflict()
            ownership.require(db, owner._replace(callback_id=txn["callback_id"]))
            if same_sync and txn["callback_id"] == sync_id and event.callback_id != sync_id:
                db.execute("DELETE FROM payment_ownership WHERE provider=? AND callback_id=?", (channel, sync_id))
                ownership.insert(db, owner)
                db.execute("""UPDATE payment_transactions SET callback_id=?,callback_nonce=?,callback_timestamp=?,
                              payload_hash=?,raw_payload_json=? WHERE txn_id=?""",
                           (event.callback_id, nonce, stamp, hashlib.sha256(raw).hexdigest(), event.model_dump_json(), txn["txn_id"]))
            if txn["status"] == "AMOUNT_MISMATCH":
                db.commit()
                fail(409, "PAYMENT_AMOUNT_MISMATCH", "实付金额或币种与订单不一致",
                     txn_id=txn["txn_id"], idempotent_replay=True)
            return payment_result(db, txn["txn_id"], True)
        order = db.execute("SELECT * FROM orders WHERE order_no=?", (event.order_no,)).fetchone()
        if not order or order["store_id"] != event.store_id:
            conflict()
        if event.paid_cents < 0 and (order["status"] not in PAID_STATES or event.event_type == "PAYMENT_FAILED"):
            raise HTTPException(422, "支付金额不能为负数")
        ownership.insert(db, owner)
        if order["status"] == "PENDING_PAYMENT" and commerce.expire(db, None, event.order_no):
            order = db.execute("SELECT * FROM orders WHERE order_no=?", (event.order_no,)).fetchone()
        number, expected = event.order_no, order["payable_cents"]
        stamp_now = now()
        txn_id = "ptx_" + uuid4().hex
        exception = None
        if event.event_type == "PAYMENT_FAILED":
            status = "FAILED"
        elif order["status"] in PAID_STATES and event.currency == order["currency"] and event.paid_cents > 0:
            status, exception = "DUPLICATE_PAID_PENDING_REFUND", "DUPLICATE_PAYMENT_ON_PAID_ORDER"
        elif order["status"] in PAID_STATES or event.paid_cents != expected or event.currency != order["currency"]:
            status, exception = "AMOUNT_MISMATCH", "PAYMENT_AMOUNT_MISMATCH"
        elif order["status"] == "CANCELED":
            status, exception = "LATE_PAID_PENDING_REFUND", "LATE_PAYMENT_ON_CANCELED_ORDER"
        elif order["status"] == "PENDING_PAYMENT":
            status = "SUCCEEDED"
        else:
            conflict()
        paid_at = event.paid_at.astimezone(timezone.utc).isoformat()
        db.execute("""INSERT INTO payment_transactions(txn_id,store_id,order_no,intent_id,provider_trade_no,
                      callback_id,callback_nonce,callback_timestamp,payload_hash,expected_cents,paid_cents,
                      currency,status,reconcile_status,exception_code,raw_payload_json,paid_at,created_at,updated_at,provider)
                      VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                   (txn_id, event.store_id, number, event.intent_id, event.provider_trade_no, event.callback_id,
                    nonce, int(stamp), hashlib.sha256(raw).hexdigest(), expected, max(0, event.paid_cents), event.currency,
                    status, "EXCEPTION" if exception else "MATCHED", exception, event.model_dump_json(),
                    paid_at, stamp_now, stamp_now, channel))
        db.execute("""UPDATE payment_intents SET status=?,updated_at=? WHERE intent_id=? AND status IN ('CREATED','EXPIRED','CANCELED')""",
                   ("FAILED" if status in ("FAILED", "AMOUNT_MISMATCH") else "SUCCEEDED", stamp_now, event.intent_id))
        if exception:
            db.execute("UPDATE orders SET payment_exception_flag=1,updated_at=? WHERE order_no=?", (stamp_now, number))
        if status == "AMOUNT_MISMATCH":
            db.commit()  # The exception ledger must survive the HTTP 409.
            fail(409, exception, "实付金额或币种与订单不一致", txn_id=txn_id, idempotent_replay=False)
        if status == "SUCCEEDED":
            commerce.sales(db, number, 1)
            db.execute("""UPDATE orders SET status='PAID',paid_at=?,paid_amount_cents=?,updated_at=?
                          WHERE order_no=?""", (paid_at, expected, stamp_now, number))
            db.execute("""UPDATE payment_intents SET status='CANCELED',updated_at=?
                          WHERE order_no=? AND status='CREATED'""", (stamp_now, number))
            commerce.audit(db, number, "PENDING_PAYMENT", "PAID", "SYSTEM", "system", status, stamp_now)
        if status in ("LATE_PAID_PENDING_REFUND", "DUPLICATE_PAID_PENDING_REFUND"):
            kind = status.split("_", 1)[0]
            refund = prepare_refund(db, order, txn_id, event.paid_cents)
            if provider.can_auto_refund and os.getenv("RAG_PAYMENT_AUTO_REFUND_" + kind) == "1":
                finish_refund(db, refund, False)
        return payment_result(db, txn_id, False)


def payment_result(db, txn_id, replay):
    row = db.execute("""SELECT txn_id,p.order_no,p.status,o.status AS order_status,p.paid_cents,p.reconcile_status
                        FROM payment_transactions p JOIN orders o USING(order_no) WHERE txn_id=?""", (txn_id,)).fetchone()
    result = {**row, "idempotent_replay": replay}
    if row["status"].startswith("LATE_PAID"):
        result["reconcile_action"] = "LATE_PAYMENT_REFUND_QUEUED"
    elif row["status"].startswith("DUPLICATE_PAID"):
        result["reconcile_action"] = ("DUPLICATE_PAID_REFUNDED" if row["status"] == "DUPLICATE_PAID_REFUNDED"
                                      else "DUPLICATE_PAYMENT_REFUND_QUEUED")
    return result


@router.post("/api/v1/payments/sandbox/webhook")
async def webhook(request: Request):
    return await run_in_threadpool(receive, await request.body(), request.headers)


def real_payment(store, provider, row, data, raw=b"", headers=None):
    if data["out_trade_no"] != (row["provider_out_trade_no"] or row["order_no"]):
        conflict()
    callback = data.get("callback_id")
    if headers is None:
        callback = f'sync:{provider.provider_name}:{data["provider_trade_no"]}'
        headers = {}
    elif not isinstance(callback, str) or callback.startswith("sync:"):
        conflict()
    if type(data["paid_cents"]) is not int or not 0 <= data["paid_cents"] < 2**63 or not data["currency"]:
        fail(409, "PAYMENT_AMOUNT_MISMATCH", "交易金额或币种无效")
    try:
        event = Callback(store_id=row["store_id"], order_no=row["order_no"], intent_id=row["intent_id"],
                         callback_id=callback, provider_trade_no=data["provider_trade_no"], event_type="PAYMENT_SUCCEEDED",
                         paid_cents=data["paid_cents"], currency=data["currency"], paid_at=data["paid_at"])
    except ValueError:
        conflict()
    record(store, provider, event, raw or event.model_dump_json().encode(), headers.get("Wechatpay-Nonce", callback),
           int(headers.get("Wechatpay-Timestamp", time.time())), data["out_trade_no"])


def receive_real(channel, raw, headers):
    provider = payment_provider(channel)
    data = provider.verify_webhook(headers, raw)
    if "out_refund_no" in data:
        return receive_refund(data)
    store, row = match_intent(channel, data["out_trade_no"])
    if data["status"] == "SUCCEEDED":
        return real_payment(store, provider, row, data, raw, headers)
    with commerce.payment_database(store) as db:
        db.execute("BEGIN")
        verify_intent(db, row)
        check_transaction_keys(channel, data["callback_id"], data["provider_trade_no"], store.id)
        if db.execute("""SELECT 1 FROM payment_ownership WHERE provider=? AND (callback_id=? OR provider_trade_no=?)
                         AND (store_id<>? OR order_no<>?)""",
                      (channel, data["callback_id"], data["provider_trade_no"], row["store_id"], row["order_no"])).fetchone():
            conflict()


@router.post("/api/v1/payments/alipay/webhook", response_class=PlainTextResponse,
             openapi_extra={"requestBody": {"content": {"application/x-www-form-urlencoded": {"schema": {"type": "object"}}}}})
async def alipay_webhook(request: Request):
    await run_in_threadpool(receive_real, "ALIPAY", await request.body(), request.headers)
    return "success"


@router.post("/api/v1/payments/wechat/webhook",
             openapi_extra={"requestBody": {"content": {"application/json": {"schema": {"type": "object"}}}}})
async def wechat_webhook(request: Request):
    await run_in_threadpool(receive_real, "WECHAT_PAY", await request.body(), request.headers)
    return dict(code="SUCCESS", message="成功")


@router.post(STORE + "/orders/{order_no}/payment/sync")
def sync_payment(store_id: str, order_no: str, user: User):
    store = merchant.current.get()
    try:
        limit = production.sync_limit()
    except ValueError:
        limit = 0
    if not 1 <= limit <= 10:
        fail(503, 'PROVIDER_CONFIG_INVALID', '支付巡检数量配置无效')
    with commerce.payment_database(store) as db:
        db.execute('BEGIN IMMEDIATE')
        commerce.check_order(db, order_no, user)
        rows = db.execute("""SELECT * FROM payment_intents WHERE order_no=? AND provider IN ('WECHAT_PAY','ALIPAY')
                             AND provider_out_trade_no<>'' AND status NOT IN ('SUCCEEDED','CLOSED','FAILED')
                             ORDER BY created_at DESC,rowid DESC LIMIT ?""", (order_no, limit)).fetchall()
        for row in rows:
            verify_intent(db, row)
        latest = db.execute("SELECT provider FROM payment_intents WHERE order_no=? ORDER BY provider='SANDBOX',rowid DESC LIMIT 1",
                            (order_no,)).fetchone()
    channel = latest[0] if latest else None
    matches = []
    status = 'PENDING'
    error = None
    for index, row in enumerate(rows):
        try:
            provider = payment_provider(row['provider'])
            data = payment_call(provider.query_payment, None, row['provider_out_trade_no'])
            if not index:
                status = data['status']
            if data['status'] == 'SUCCEEDED':
                target, matched = match_intent(row['provider'], data['out_trade_no'])
                if target.id != store.id or matched['intent_id'] != row['intent_id']:
                    conflict()
                real_payment(store, provider, row, data)
                matches.append(row['intent_id'])
            elif data['status'] in ('CLOSED', 'FAILED'):
                with merchant.database() as db:
                    db.execute('BEGIN IMMEDIATE')
                    db.execute("""UPDATE payment_intents SET status=?,updated_at=? WHERE intent_id=?
                                  AND status IN ('CREATED','CANCELED','EXPIRED')""", (data['status'], now(), row['intent_id']))
        except HTTPException as exc:
            error = error or exc
    if error:
        raise error
    with locked_order(order_no, user) as (db, order):
        txn = db.execute("""SELECT provider,provider_trade_no FROM payment_transactions WHERE order_no=?
                            AND (status='SUCCEEDED' OR status LIKE 'LATE_PAID_%') ORDER BY rowid DESC LIMIT 1""",
                         (order_no,)).fetchone()
        if txn or order["status"] in PAID_STATES:
            status = "SUCCEEDED"
        elif order["status"] == "CANCELED":
            status = "CLOSED"
        result = dict(order_no=order_no, order_status=order["status"], payment_status=status,
                      synced_from_provider=bool(rows), provider=txn["provider"] if txn else channel,
                      checked_intent_count=len(rows), matched_intent_ids=matches,
                      provider_trade_no=txn["provider_trade_no"] if txn else None)
        commerce.add_progress(db, result)
        result.pop("after_sale")
        return result


class Simulation(BaseModel):
    outcome: Literal["SUCCEEDED", "FAILED"]
    simulate_paid_cents: Amount | None = None


def require_sandbox():
    provider = SandboxPaymentProvider()
    if "sandbox" not in enabled_providers():
        fail(403, "SANDBOX_DISABLED", "沙箱模拟未开启")
    provider.require_enabled()
    return provider


@router.post("/api/v1/sandbox/payments/{intent_id}/simulate")
def simulate(intent_id: str, user: User, body: Simulation):
    provider = require_sandbox()
    _, row = unique_match("SELECT * FROM payment_intents WHERE intent_id=?", (intent_id,))
    if row["customer_id"] != user:
        fail(403, "FORBIDDEN_CROSS_USER", "无权操作此支付意向")
    return receive(*provider.simulate(row, body))


class RefundOptions(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    simulate_refund_fail: bool = Field(False, strict=True)


def prepare_refund(db, order, txn_id, amount, sale_no=None):
    duplicate = not sale_no and order["status"] in PAID_STATES
    key = "after_sale:" + sale_no if sale_no else ("dup_pay:" if duplicate else "late_pay:") + txn_id
    source = "AFTER_SALE" if sale_no else ("SYSTEM_DUPLICATE_PAYMENT" if duplicate else "SYSTEM_LATE_PAYMENT")
    payment = db.execute("""SELECT * FROM payment_transactions WHERE txn_id=? AND order_no=?""",
                         (txn_id, order["order_no"])).fetchone()
    if payment and payment["provider"] == "WECHAT_PAY":
        key = key.replace(":", "_")
    old = db.execute("SELECT * FROM refund_transactions WHERE idempotency_key=?", (key,)).fetchone()
    if old and (old["status"] == "SUCCEEDED" or (old["status"] == "PENDING" and old["attempt_count"])):
        fail(409, "REFUND_ALREADY_PROCESSED", "退款已受理，请勿重复操作")
    reserved = db.execute("""SELECT COALESCE(SUM(refund_cents),0) FROM refund_transactions
                             WHERE payment_txn_id=?
                             AND idempotency_key<>? AND status IN ('PENDING','SUCCEEDED')""",
                          (txn_id, key)).fetchone()[0]
    pending = "DUPLICATE_PAID_PENDING_REFUND" if duplicate else "LATE_PAID_PENDING_REFUND"
    if (not payment or payment["status"] != ("SUCCEEDED" if sale_no else pending)
            or amount <= 0 or amount + reserved > payment["paid_cents"]
            or (sale_no and (amount != order["payable_cents"] or order["refunded_amount_cents"] + amount > order["payable_cents"]))
            or (old and (old["refund_cents"] != amount or old["payment_txn_id"] != txn_id))):
        fail(409, "REFUND_AMOUNT_EXCEEDED", "退款金额超过可退金额")
    if old:
        return old
    stamp = now()
    db.execute("""INSERT INTO refund_transactions(refund_id,store_id,order_no,after_sale_no,payment_txn_id,
                  trigger_source,idempotency_key,refund_cents,currency,status,attempt_count,created_at,updated_at)
                  VALUES(?,?,?,?,?,?,?,?,?,'PENDING',0,?,?)""", ("rtx_" + uuid4().hex, order["store_id"],
                  order["order_no"], sale_no, txn_id, source,
                  key, amount, payment["currency"], stamp, stamp))
    refund = db.execute("SELECT * FROM refund_transactions WHERE idempotency_key=?", (key,)).fetchone()
    if payment["provider"] == "WECHAT_PAY":
        ownership.insert(db, refund_owner(refund))
    return refund


def refund_owner(refund):
    return ownership.Owner("WECHAT_PAY", refund["store_id"], refund["order_no"],
                           out_refund_no=refund["idempotency_key"], refund_id=refund["refund_id"])


def original_trade(db, refund):
    return db.execute("""SELECT p.provider,p.provider_trade_no,p.paid_cents,i.provider_out_trade_no
                         FROM payment_transactions p LEFT JOIN payment_intents i USING(intent_id)
                         WHERE p.txn_id=?""", (refund["payment_txn_id"],)).fetchone()


def finish_refund(db, refund, failed):
    trade = original_trade(db, refund)
    provider = payment_provider(trade["provider"])
    if not isinstance(provider, SandboxPaymentProvider):
        db.execute("""UPDATE refund_transactions SET status='PENDING',attempt_count=attempt_count+1,
                      provider_refund_no=NULL,failure_reason=NULL,updated_at=? WHERE refund_id=?""", (now(), refund['refund_id']))
        db.commit()
    try:
        result = payment_call(provider.refund, {**refund, **trade, "reason": refund["trigger_source"],
                                                "simulate_refund_fail": failed})
    except HTTPException as error:
        if error.status_code != 503 or isinstance(provider, SandboxPaymentProvider):
            raise
        result = dict(status="PENDING", provider_refund_no=None, failure_reason="渠道受理结果未知，请查单确认")
    if isinstance(provider, SandboxPaymentProvider):
        return settle_refund(db, refund, trade, result, True)
    return apply_gateway_refund(db, refund, trade, result, refund['attempt_count'] + 1)


def apply_gateway_refund(db, refund, trade, result, attempt):
    db.execute('BEGIN IMMEDIATE')
    current = db.execute('SELECT * FROM refund_transactions WHERE refund_id=?', (refund['refund_id'],)).fetchone()
    if (not current or any(current[key] != refund[key] for key in ('order_no', 'payment_txn_id', 'idempotency_key',
                                                                  'refund_cents', 'currency', 'after_sale_no'))
            or original_trade(db, current) != trade):
        conflict()
    if trade['provider'] == 'WECHAT_PAY':
        ownership.require(db, refund_owner(current))
    if current['status'] != 'PENDING' or current['attempt_count'] != attempt:
        return dict(current)
    order = db.execute('SELECT * FROM orders WHERE order_no=?', (current['order_no'],)).fetchone()
    if not order or order['store_id'] != current['store_id']:
        conflict()
    if current['after_sale_no'] and (order['status'] != 'AFTER_SALE_OPEN' or order['refunded_amount_cents']
                                     or order['payable_cents'] != current['refund_cents']):
        conflict()
    if current['trigger_source'] == 'SYSTEM_LATE_PAYMENT' and order['status'] != 'CANCELED':
        conflict()
    return settle_refund(db, current, trade, result)


def settle_refund(db, refund, trade, result, attempted=False):
    if (result.get("out_refund_no", refund["idempotency_key"]) != refund["idempotency_key"]
            or result.get("transaction_id") not in (None, trade["provider_trade_no"])
            or result.get("out_trade_no") not in (None, trade["provider_out_trade_no"] or refund["order_no"])
            or (not attempted and refund["provider_refund_no"] and refund["provider_refund_no"] != result["provider_refund_no"])):
        conflict()
    amount = result.get("amount")
    if amount is not None and (not isinstance(amount, dict) or type(amount.get("refund")) is not int
                               or amount.get("refund") != refund["refund_cents"]
                               or amount.get("total", trade["paid_cents"]) != trade["paid_cents"]
                               or amount.get("currency", refund["currency"]) != refund["currency"]):
        fail(409, "PAYMENT_AMOUNT_MISMATCH", "退款金额或币种不一致")
    if not attempted:
        if not refund["attempt_count"]:
            conflict()
        if refund["status"] != "PENDING":
            if refund["status"] != result["status"]:
                conflict()
            return dict(refund)
    succeeded = result["status"] == "SUCCEEDED"
    stamp = now()
    db.execute("""UPDATE refund_transactions SET status=?,provider_refund_no=?,failure_reason=?,refunded_at=?,
                  updated_at=?,attempt_count=attempt_count+? WHERE refund_id=?""",
               (result["status"], result["provider_refund_no"], result["failure_reason"],
                stamp if succeeded else None, stamp, int(attempted), refund["refund_id"]))
    if succeeded and refund["trigger_source"] in ("SYSTEM_LATE_PAYMENT", "SYSTEM_DUPLICATE_PAYMENT"):
        status = "LATE_PAID_REFUNDED" if refund["trigger_source"] == "SYSTEM_LATE_PAYMENT" else "DUPLICATE_PAID_REFUNDED"
        db.execute("""UPDATE payment_transactions SET status=?,reconcile_status='RESOLVED_REFUNDED',
                      updated_at=? WHERE txn_id=?""", (status, stamp, refund["payment_txn_id"]))
        db.execute("""UPDATE orders SET payment_exception_flag=EXISTS(SELECT 1 FROM payment_transactions
                      WHERE order_no=? AND reconcile_status='EXCEPTION'),updated_at=? WHERE order_no=?""",
                   (refund["order_no"], stamp, refund["order_no"]))
    updated = dict(db.execute("SELECT * FROM refund_transactions WHERE refund_id=?", (refund["refund_id"],)).fetchone())
    if refund["after_sale_no"] and result["status"] != "PENDING":
        import after_sales
        after_sales.settle_refund(db, updated)
    return updated


def receive_refund(data):
    key, callback = data["out_refund_no"], data["callback_id"]
    if not isinstance(key, str) or not isinstance(callback, str) or not callback or callback.startswith("sync:"):
        conflict()
    store, matched = unique_match("SELECT * FROM refund_transactions WHERE idempotency_key=?", (key,))
    with commerce.payment_database(store) as db:
        db.execute("BEGIN IMMEDIATE")
        refund = db.execute("SELECT * FROM refund_transactions WHERE refund_id=? AND idempotency_key=?",
                            (matched["refund_id"], key)).fetchone()
        if not refund:
            conflict()
        trade = original_trade(db, refund)
        if trade["provider"] != "WECHAT_PAY":
            conflict()
        owner = refund_owner(refund)
        ownership.require(db, owner)
        check_transaction_keys("WECHAT_PAY", callback)
        target, payment = unique_match("SELECT * FROM payment_transactions WHERE provider=? AND provider_trade_no=?",
                                       ("WECHAT_PAY", trade["provider_trade_no"]))
        if target.id != store.id or payment["txn_id"] != refund["payment_txn_id"] or payment["order_no"] != refund["order_no"]:
            conflict()
        ownership.require(db, ownership.Owner("WECHAT_PAY", refund["store_id"], refund["order_no"], payment["intent_id"],
                                              callback_id=payment["callback_id"], provider_trade_no=trade["provider_trade_no"]))
        if payment["intent_id"]:
            target, row = match_intent("WECHAT_PAY", trade["provider_out_trade_no"] or refund["order_no"])
            if target.id != store.id or row["intent_id"] != payment["intent_id"]:
                conflict()
            verify_intent(db, row)
        notice = owner._replace(out_refund_no=None, callback_id=callback)
        if db.execute("SELECT 1 FROM payment_ownership WHERE provider=? AND callback_id=?", ("WECHAT_PAY", callback)).fetchone():
            ownership.require(db, notice)
        else:
            ownership.insert(db, notice)
        return settle_refund(db, refund, trade, data)


@admin.post(ADMIN + "/reconciliation/refunds/{refund_id}/sync")
def sync_refund(store_id: str, refund_id: str):
    with commerce.payment_database() as db:
        db.execute("BEGIN IMMEDIATE")
        refund = db.execute("SELECT * FROM refund_transactions WHERE refund_id=?", (refund_id,)).fetchone()
        if not refund:
            commerce.missing_resource("refund_transactions", "refund_id", refund_id)
        if refund["status"] != "PENDING" or not refund["attempt_count"]:
            return dict(refund)
        trade = original_trade(db, refund)
        provider = payment_provider(trade["provider"])
        db.commit()
        result = payment_call(provider.query_refund, trade["provider_out_trade_no"] or refund["order_no"], refund["idempotency_key"])
        return apply_gateway_refund(db, refund, trade, result, refund['attempt_count'])


@admin.post(ADMIN + "/reconciliation/refunds/{refund_id}/execute")
def execute(store_id: str, refund_id: str, body: RefundOptions = RefundOptions()):
    with commerce.payment_database() as db:
        db.execute("BEGIN IMMEDIATE")
        row = db.execute("""SELECT * FROM refund_transactions WHERE refund_id=?
                            AND trigger_source IN ('SYSTEM_LATE_PAYMENT','SYSTEM_DUPLICATE_PAYMENT')""", (refund_id,)).fetchone()
        if not row:
            commerce.missing_resource("refund_transactions", "refund_id", refund_id)
        order = db.execute("SELECT * FROM orders WHERE order_no=?", (row["order_no"],)).fetchone()
        if row["trigger_source"] == "SYSTEM_LATE_PAYMENT":
            commerce.require_state(order, "CANCELED")
        refund = prepare_refund(db, order, row["payment_txn_id"], row["refund_cents"])
        return finish_refund(db, refund, body.simulate_refund_fail)


# A resolved late payment is included in both cash totals, but has no valid paid order.
LEDGER = """
SELECT o.order_no,o.status order_status,p.txn_id,p.provider_trade_no,p.status payment_status,
       p.paid_cents,o.payable_cents,p.currency,r.refund_id,r.status refund_status,r.refund_cents,
       p.created_at,p.paid_at,
       CASE WHEN r.status='FAILED' OR (p.status='SUCCEEDED' AND
                 (o.status IN ('CANCELED','PENDING_PAYMENT') OR p.paid_cents<>o.payable_cents
                  OR p.paid_cents<>o.paid_amount_cents OR (o.status='REFUNDED')<>COALESCE(r.status='SUCCEEDED',0)
                  OR o.refunded_amount_cents<>
                     CASE WHEN r.status='SUCCEEDED' THEN r.refund_cents ELSE 0 END))
            THEN 'EXCEPTION' ELSE p.reconcile_status END reconcile_status,
       CASE WHEN r.status='FAILED' THEN 'REFUND_FAILED'
            WHEN p.status='SUCCEEDED' THEN 'ORDER_PAYMENT_MISMATCH' ELSE p.exception_code END issue
FROM payment_transactions p JOIN orders o USING(order_no)
LEFT JOIN refund_transactions r ON p.txn_id=r.payment_txn_id
WHERE p.store_id=:store AND p.created_at>=:start AND p.created_at<:stop
UNION ALL
SELECT o.order_no,o.status,NULL,NULL,NULL,0,o.payable_cents,o.currency,NULL,NULL,NULL,
       COALESCE(o.paid_at,o.created_at),o.paid_at,'EXCEPTION','ORDER_PAYMENT_MISSING'
FROM orders o WHERE o.store_id=:store AND o.status IN ('PAID','SHIPPED','COMPLETED','AFTER_SALE_OPEN','REFUNDED')
AND COALESCE(o.paid_at,o.created_at)>=:start AND COALESCE(o.paid_at,o.created_at)<:stop AND NOT EXISTS
(SELECT 1 FROM payment_transactions p WHERE p.order_no=o.order_no AND p.status='SUCCEEDED')
"""


def ledger(db, date_from, date_to, store_id=None):
    params = dict(store=store_id or store_key(), start=date_from.isoformat() if date_from else "",
                  stop=(date_to.isoformat() if date_to else "9999-12-31") + "Z")
    for row in db.execute(LEDGER, params):
        item = dict(row)
        issue = item.pop("issue")
        item["exception_code"] = issue if item["reconcile_status"] == "EXCEPTION" else None
        yield item


def summary(db, date_from, date_to, store_id=None):
    paid = valid = refunded = count = amount = system_refunded = 0
    for row in ledger(db, date_from, date_to, store_id):
        status = row["payment_status"]
        if status == "SUCCEEDED" or (status or "").startswith(("LATE_PAID_", "DUPLICATE_PAID_")):
            paid += row["paid_cents"]
        if status in ("SUCCEEDED", None) and row["order_status"] not in ("PENDING_PAYMENT", "CANCELED"):
            valid += row["payable_cents"]
        if row["refund_status"] == "SUCCEEDED":
            refunded += row["refund_cents"]
            if status in ("LATE_PAID_REFUNDED", "DUPLICATE_PAID_REFUNDED"):
                system_refunded += row["refund_cents"]
        if row["reconcile_status"] == "EXCEPTION":
            count += 1
            amount += (row["payable_cents"] if row["exception_code"] == "ORDER_PAYMENT_MISSING" else
                       row["refund_cents"] if row["refund_status"] == "FAILED" else row["paid_cents"])
    return dict(total_paid_cents=paid, valid_orders_paid_cents=valid, total_refunded_cents=refunded,
                net_received_cents=paid-refunded, exception_count=count, exception_amount_cents=amount,
                is_balanced=count == 0 and paid-system_refunded == valid)


@admin.get(ADMIN + "/reconciliation/summary")
def store_summary(store_id: str, date_from: date | None = None, date_to: date | None = None):
    with readonly(merchant.current.get()) as db:
        return summary(db, date_from, date_to)


@admin.get(ADMIN + "/reconciliation/items")
def items(store_id: str, date_from: date | None = None, date_to: date | None = None,
          reconcile_status: str | None = None, exception_code: str | None = None, page: Page = Depends()):
    with readonly(merchant.current.get()) as db:
        rows = [r for r in ledger(db, date_from, date_to)
                if (not reconcile_status or r["reconcile_status"] == reconcile_status)
                and (not exception_code or r["exception_code"] == exception_code)]
    rows.sort(key=lambda r: r["created_at"], reverse=True)
    start = (page.page - 1) * page.size
    return dict(items=rows[start:start+page.size], page=page.page, page_size=page.size, total=len(rows),
                has_more=start+page.size < len(rows))


@admin.get("/reconciliation/system-summary")
def system_summary(date_from: date | None = None, date_to: date | None = None):
    if merchant.current.get().id:
        fail(403, "FORBIDDEN_CROSS_STORE", "仅默认店管理员可查看跨店对账")
    results = []
    for store in stores():
        with readonly(store) as db:
            totals = summary(db, date_from, date_to, store.id or "default")
            results.append(dict(store_id=store.id or "default", name=store.name, **totals))
    return {**{key: sum(row[key] for row in results) for key in totals if key != "is_balanced"},
            "is_balanced": all(r["is_balanced"] for r in results), "stores": results}
