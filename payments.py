"""Signed sandbox payments, refunds and per-store reconciliation."""
from datetime import date, datetime, timezone
import hashlib
import hmac
import json
import logging
import os
import re
import secrets
import time
from typing import Annotated, Literal
from uuid import uuid4

from fastapi import APIRouter, Depends, HTTPException, Request, Response
from fastapi.concurrency import run_in_threadpool
from pydantic import BaseModel, ConfigDict, Field, ValidationError

import commerce
import merchant
from commerce import ADMIN, STORE, Amount, locked_order, readonly, store_key, stores
from customer import Page, User, fail
from migration import now

router = APIRouter()
admin = APIRouter()
Identifier = Annotated[str, Field(min_length=1, max_length=128, pattern=r"^\S+$")]


def sandbox():
    return os.getenv("RAG_PAYMENT_SANDBOX_ENABLED") == "1"


def require_sandbox():
    if not sandbox():
        fail(403, "SANDBOX_DISABLED", "沙箱模拟未开启")


def secret():
    key = os.getenv("RAG_PAYMENT_WEBHOOK_SECRET", "")
    if not key.strip():
        fail(503, "PAYMENT_CONFIG_MISSING", "支付验签服务未配置")
    return key.encode()


class Intent(BaseModel):
    client_request_id: Identifier


@router.post(STORE + "/orders/{order_no}/payment-intents", status_code=201)
def intent(store_id: str, order_no: str, user: User, body: Intent, response: Response):
    with locked_order(order_no, user) as (db, order):
        if order["status"] == "CANCELED" and order["canceled_reason"] == "PAYMENT_TIMEOUT":
            fail(409, "ORDER_PAYMENT_EXPIRED", "订单支付已超时，已取消并释放库存")
        commerce.require_state(order, "PENDING_PAYMENT")
        args = (store_key(), user, body.client_request_id)
        row = db.execute("""SELECT * FROM payment_intents WHERE store_id=? AND customer_id=?
                            AND client_request_id=?""", args).fetchone()
        if row:
            if row["order_no"] != order_no:
                fail(409, "DUPLICATE_REQUEST_CONFLICT", "支付请求已关联其他订单")
            response.status_code = 200
        else:
            stamp = now()
            db.execute("""INSERT INTO payment_intents(intent_id,store_id,customer_id,client_request_id,order_no,
                          amount_cents,currency,status,expires_at,created_at,updated_at)
                          VALUES(?,?,?,?,?,?,?,'CREATED',?,?,?)""",
                       ("pi_" + uuid4().hex, *args, order_no, order["payable_cents"], order["currency"],
                        order["payment_deadline_at"], stamp, stamp))
            row = db.execute("SELECT * FROM payment_intents WHERE rowid=last_insert_rowid()").fetchone()
        return {**row, "sandbox_enabled": sandbox()}


@router.get(STORE + "/orders/{order_no}/payment")
def payment(store_id: str, order_no: str, user: User):
    with locked_order(order_no, user) as (db, order):
        latest = db.execute("SELECT * FROM payment_intents WHERE order_no=? ORDER BY rowid DESC LIMIT 1",
                            (order_no,)).fetchone()
        rows = db.execute("""SELECT txn_id,intent_id,provider_trade_no,status,paid_cents,currency,paid_at,
                             reconcile_status,exception_code FROM payment_transactions WHERE order_no=?
                             ORDER BY rowid DESC""", (order_no,))
        return {"order_no": order_no, "order_status": order["status"], "paid_amount_cents": order["paid_amount_cents"],
                "intent": dict(latest) if latest else None, "transactions": [dict(r) for r in rows]}


class Callback(BaseModel):
    callback_id: Identifier
    provider_trade_no: Identifier
    store_id: Identifier
    order_no: Identifier
    intent_id: Identifier | None = None
    event_type: Literal["PAYMENT_SUCCEEDED", "PAYMENT_FAILED"]
    paid_cents: Amount
    currency: Annotated[str, Field(min_length=1, max_length=16)]
    paid_at: datetime


def signature(key, stamp, nonce, raw):
    return hmac.digest(key, f"{stamp}.{nonce}.".encode() + raw, "sha256").hex()


def receive(raw, stamp, nonce, signed):
    key = secret()
    if not re.fullmatch(r"[0-9]{1,12}", stamp) or not re.fullmatch(r"[A-Za-z0-9]{16,64}", nonce):
        invalid_signature()
    if abs(int(time.time()) - int(stamp)) > int(os.getenv("RAG_PAYMENT_SIGN_WINDOW_SECONDS", "300")):
        logging.warning("Sandbox webhook rejected: expired timestamp")
        fail(401, "PAYMENT_SIGNATURE_EXPIRED", "支付回调时间戳已过期")
    if not re.fullmatch("[0-9a-f]{64}", signed) or not hmac.compare_digest(signature(key, stamp, nonce, raw), signed):
        invalid_signature()
    try:
        event = Callback.model_validate_json(raw.decode("utf-8"))
    except (ValidationError, UnicodeError):
        raise HTTPException(422, "支付回调格式错误")
    if event.paid_at.tzinfo is None:
        raise HTTPException(422, "支付时间必须包含时区")
    store = merchant.resolve_store(None, "" if event.store_id == "default" else event.store_id)
    with merchant.database(store.db_path) as db:
        db.execute("BEGIN IMMEDIATE")
        previous = db.execute("""SELECT * FROM payment_transactions WHERE callback_id=? OR provider_trade_no=?""",
                              (event.callback_id, event.provider_trade_no)).fetchall()
        if previous:
            txn = previous[0]
            if (len(previous) > 1 or txn["order_no"] != event.order_no or txn["paid_cents"] != event.paid_cents
                    or txn["currency"] != event.currency or txn["intent_id"] != event.intent_id
                    or (txn["status"] == "FAILED") != (event.event_type == "PAYMENT_FAILED")):
                conflict()
            return payment_result(db, txn["txn_id"], True)
        order = db.execute("SELECT * FROM orders WHERE order_no=?", (event.order_no,)).fetchone()
        if not order:
            raise HTTPException(404, "订单不存在")
        if event.intent_id and not db.execute("SELECT 1 FROM payment_intents WHERE intent_id=? AND order_no=?",
                                               (event.intent_id, event.order_no)).fetchone():
            conflict()
        if commerce.expire(db, None, event.order_no):
            order = db.execute("SELECT * FROM orders WHERE order_no=?", (event.order_no,)).fetchone()
        number, expected = event.order_no, order["payable_cents"]
        stamp_now = now()
        txn_id = "ptx_" + uuid4().hex
        exception = None
        if event.event_type == "PAYMENT_FAILED":
            status = "FAILED"
        elif event.paid_cents != expected or event.currency != order["currency"]:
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
                      currency,status,reconcile_status,exception_code,raw_payload_json,paid_at,created_at,updated_at)
                      VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                   (txn_id, event.store_id, number, event.intent_id, event.provider_trade_no, event.callback_id,
                    nonce, int(stamp), hashlib.sha256(raw).hexdigest(), expected, event.paid_cents, event.currency,
                    status, "EXCEPTION" if exception else "MATCHED", exception, event.model_dump_json(),
                    paid_at, stamp_now, stamp_now))
        db.execute("""UPDATE payment_intents SET status=?,updated_at=? WHERE intent_id=? AND status='CREATED'""",
                   ("FAILED" if status in ("FAILED", "AMOUNT_MISMATCH") else "SUCCEEDED", stamp_now, event.intent_id))
        if exception:
            db.execute("UPDATE orders SET payment_exception_flag=1,updated_at=? WHERE order_no=?", (stamp_now, number))
        if status == "AMOUNT_MISMATCH":
            db.commit()  # The exception ledger must survive the HTTP 409.
            fail(409, exception, "实付金额或币种与订单不一致")
        if status == "SUCCEEDED":
            db.execute("""UPDATE orders SET status='PAID',paid_at=?,paid_amount_cents=?,updated_at=?
                          WHERE order_no=?""", (paid_at, expected, stamp_now, number))
            db.execute("""UPDATE payment_intents SET status='CANCELED',updated_at=?
                          WHERE order_no=? AND status='CREATED'""", (stamp_now, number))
            commerce.audit(db, number, "PENDING_PAYMENT", "PAID", "SYSTEM", "system", status, stamp_now)
        if status == "LATE_PAID_PENDING_REFUND":
            refund = prepare_refund(db, order, txn_id, expected)
            if sandbox() and os.getenv("RAG_PAYMENT_AUTO_REFUND_LATE") == "1":
                finish_refund(db, refund, False)
        return payment_result(db, txn_id, False)


def invalid_signature():
    logging.warning("Sandbox webhook rejected: invalid signature")
    fail(401, "PAYMENT_SIGNATURE_INVALID", "支付回调签名无效")


def conflict():
    fail(409, "PAYMENT_CALLBACK_CONFLICT", "支付回调与已有交易冲突")


def payment_result(db, txn_id, replay):
    row = db.execute("""SELECT txn_id,p.order_no,p.status,o.status AS order_status,p.paid_cents,p.reconcile_status
                        FROM payment_transactions p JOIN orders o USING(order_no) WHERE txn_id=?""", (txn_id,)).fetchone()
    result = {**row, "idempotent_replay": replay}
    if row["status"].startswith("LATE_PAID"):
        result["reconcile_action"] = "LATE_PAYMENT_REFUND_QUEUED"
    return result


@router.post("/api/v1/payments/sandbox/webhook")
async def webhook(request: Request):
    return await run_in_threadpool(receive, await request.body(), request.headers.get("X-Sandbox-Timestamp", ""),
                                   request.headers.get("X-Sandbox-Nonce", ""), request.headers.get("X-Sandbox-Signature", ""))


class Simulation(BaseModel):
    outcome: Literal["SUCCEEDED", "FAILED"]
    simulate_paid_cents: Amount | None = None


@router.post("/api/v1/sandbox/payments/{intent_id}/simulate")
def simulate(intent_id: str, user: User, body: Simulation):
    require_sandbox()
    for store in stores():
        with readonly(store) as db:
            row = db.execute("SELECT * FROM payment_intents WHERE intent_id=?", (intent_id,)).fetchone()
        if row:
            if row["customer_id"] != user:
                fail(403, "FORBIDDEN_CROSS_USER", "无权操作此支付意向")
            amount = body.simulate_paid_cents if body.simulate_paid_cents is not None else row["amount_cents"]
            raw = json.dumps(dict(callback_id="cb_" + intent_id, provider_trade_no="trade_" + intent_id,
                                  store_id=row["store_id"], order_no=row["order_no"], intent_id=intent_id,
                                  event_type="PAYMENT_" + body.outcome, paid_cents=amount,
                                  currency=row["currency"], paid_at=now())).encode()
            stamp, nonce = str(int(time.time())), secrets.token_hex(16)
            return receive(raw, stamp, nonce, signature(secret(), stamp, nonce, raw))
    raise HTTPException(404, "支付意向不存在")


class RefundOptions(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    simulate_refund_fail: bool = Field(False, strict=True)


def prepare_refund(db, order, txn_id, amount, sale_no=None):
    key = "after_sale:" + sale_no if sale_no else "late_pay:" + txn_id
    old = db.execute("SELECT * FROM refund_transactions WHERE idempotency_key=?", (key,)).fetchone()
    if old and old["status"] == "SUCCEEDED":
        fail(409, "REFUND_ALREADY_PROCESSED", "已完成退款，请勿重复操作")
    payment = db.execute("""SELECT * FROM payment_transactions WHERE txn_id=? AND order_no=?""",
                         (txn_id, order["order_no"])).fetchone()
    reserved = db.execute("""SELECT COALESCE(SUM(refund_cents),0) FROM refund_transactions
                             WHERE (payment_txn_id=? OR (order_no=? AND ? IS NOT NULL))
                             AND idempotency_key<>? AND status IN ('PENDING','SUCCEEDED')""",
                          (txn_id, order["order_no"], sale_no, key)).fetchone()[0]
    if (not payment or payment["status"] != ("SUCCEEDED" if sale_no else "LATE_PAID_PENDING_REFUND")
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
                  order["order_no"], sale_no, txn_id, "AFTER_SALE" if sale_no else "SYSTEM_LATE_PAYMENT",
                  key, amount, payment["currency"], stamp, stamp))
    return db.execute("SELECT * FROM refund_transactions WHERE idempotency_key=?", (key,)).fetchone()


def finish_refund(db, refund, failed):
    require_sandbox()
    stamp = now()
    db.execute("""UPDATE refund_transactions SET status=?,provider_refund_no=?,failure_reason=?,refunded_at=?,
                  updated_at=?,attempt_count=attempt_count+1 WHERE refund_id=?""",
               ("FAILED" if failed else "SUCCEEDED", None if failed else "sb_" + uuid4().hex,
                "沙箱退款失败" if failed else None, None if failed else stamp, stamp, refund["refund_id"]))
    if not failed and refund["trigger_source"] == "SYSTEM_LATE_PAYMENT":
        db.execute("""UPDATE payment_transactions SET status='LATE_PAID_REFUNDED',reconcile_status='RESOLVED_REFUNDED',
                      updated_at=? WHERE txn_id=?""", (stamp, refund["payment_txn_id"]))
        db.execute("""UPDATE orders SET payment_exception_flag=EXISTS(SELECT 1 FROM payment_transactions
                      WHERE order_no=? AND reconcile_status='EXCEPTION'),updated_at=? WHERE order_no=?""",
                   (refund["order_no"], stamp, refund["order_no"]))
    return dict(db.execute("SELECT * FROM refund_transactions WHERE refund_id=?", (refund["refund_id"],)).fetchone())


@admin.post(ADMIN + "/reconciliation/refunds/{refund_id}/execute")
def execute(store_id: str, refund_id: str, body: RefundOptions = RefundOptions()):
    with merchant.database() as db:
        db.execute("BEGIN IMMEDIATE")
        row = db.execute("""SELECT * FROM refund_transactions WHERE refund_id=?
                            AND trigger_source='SYSTEM_LATE_PAYMENT'""", (refund_id,)).fetchone()
        if not row:
            commerce.missing_resource("refund_transactions", "refund_id", refund_id)
        order = db.execute("SELECT * FROM orders WHERE order_no=?", (row["order_no"],)).fetchone()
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
UNION ALL
SELECT o.order_no,o.status,NULL,NULL,NULL,0,o.payable_cents,o.currency,NULL,NULL,NULL,
       COALESCE(o.paid_at,o.created_at),o.paid_at,'EXCEPTION','ORDER_PAYMENT_MISSING'
FROM orders o WHERE o.status NOT IN ('CANCELED','PENDING_PAYMENT') AND NOT EXISTS
(SELECT 1 FROM payment_transactions p WHERE p.order_no=o.order_no AND p.status='SUCCEEDED')
"""


def ledger(db, date_from, date_to):
    for row in db.execute(LEDGER):
        item = dict(row)
        day = item["created_at"][:10]
        if (date_from and day < date_from.isoformat()) or (date_to and day > date_to.isoformat()):
            continue
        issue = item.pop("issue")
        item["exception_code"] = issue if item["reconcile_status"] == "EXCEPTION" else None
        yield item


def summary(db, date_from, date_to):
    paid = valid = refunded = count = amount = late_refunded = 0
    for row in ledger(db, date_from, date_to):
        status = row["payment_status"]
        if status in ("SUCCEEDED", "LATE_PAID_PENDING_REFUND", "LATE_PAID_REFUNDED"):
            paid += row["paid_cents"]
        if status in ("SUCCEEDED", None) and row["order_status"] not in ("PENDING_PAYMENT", "CANCELED"):
            valid += row["payable_cents"]
        if row["refund_status"] == "SUCCEEDED":
            refunded += row["refund_cents"]
            if status == "LATE_PAID_REFUNDED":
                late_refunded += row["refund_cents"]
        if row["reconcile_status"] == "EXCEPTION":
            count += 1
            amount += row["refund_cents"] if row["refund_status"] == "FAILED" else row["paid_cents"]
    return dict(total_paid_cents=paid, valid_orders_paid_cents=valid, total_refunded_cents=refunded,
                net_received_cents=paid-refunded, exception_count=count, exception_amount_cents=amount,
                is_balanced=count == 0 and paid-late_refunded == valid)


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
            totals = summary(db, date_from, date_to)
            results.append(dict(store_id=store.id or "default", name=store.name, **totals))
    return {**{key: sum(row[key] for row in results) for key in totals if key != "is_balanced"},
            "is_balanced": all(r["is_balanced"] for r in results), "stores": results}
