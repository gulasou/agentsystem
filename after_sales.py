"""Full-order returns and refunds under a store-local SQLite write lock."""
from contextlib import contextmanager
from datetime import datetime, timedelta
import json
import os
from typing import Literal
from uuid import uuid4

from fastapi import APIRouter, Depends
from pydantic import BaseModel, ConfigDict, Field

import commerce
import merchant
import payments
from commerce import ADMIN, STORE, store_key
from customer import Page, User, fail
from migration import now

router = APIRouter()
admin = APIRouter()
CUSTOMER_SALE = STORE + "/after-sales/{after_sale_no}"
MERCHANT_SALE = ADMIN + "/after-sales/{after_sale_no}"
Kind = Literal["REFUND_ONLY", "RETURN_REFUND"]


class Application(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    type: Kind
    reason_code: Literal["BUYER_MIND_CHANGED", "DAMAGED", "WRONG_ITEM", "NOT_SHIPPED_TIMEOUT", "OTHER"]
    reason_text: str = Field("", max_length=200)
    evidence_urls: list[commerce.Image] = Field(default_factory=list, max_length=5)


class ReturnShipment(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    return_logistics_company: str
    return_logistics_no: str


class Decision(payments.RefundOptions):
    decision: Literal["APPROVE", "REJECT"]
    reject_reason: str = ""
    return_address: dict[str, str] | None = None


def sale_data(row):
    result = dict(row)
    result.pop("customer_id")
    result["return_address"] = json.loads(result.pop("return_address_json") or "null")
    result["evidence_urls"] = json.loads(result.pop("evidence_urls_json"))
    return result


def detail(db, number):
    result = sale_data(db.execute("SELECT * FROM after_sales WHERE after_sale_no=?", (number,)).fetchone())
    result["logs"] = [dict(r) for r in db.execute(
        "SELECT * FROM after_sale_logs WHERE after_sale_no=? ORDER BY id", (number,))]
    refund = db.execute("""SELECT refund_id,provider_refund_no,status,refund_cents,currency,failure_reason,
                           attempt_count,refunded_at FROM refund_transactions WHERE after_sale_no=?""",
                        (number,)).fetchone()
    result["refund"] = dict(refund) if refund else None
    return result


def transition(db, number, status, actor, user, note=None):
    stamp = now()
    previous = db.execute("SELECT status FROM after_sales WHERE after_sale_no=?", (number,)).fetchone()[0]
    db.execute("UPDATE after_sales SET status=?,updated_at=? WHERE after_sale_no=?", (status, stamp, number))
    db.execute("""INSERT INTO after_sale_logs(after_sale_no,from_status,to_status,operator_type,operator_id,note,created_at)
                  VALUES(?,?,?,?,?,?,?)""", (number, None if status == "REQUESTED" else previous,
                                             status, actor, user, note, stamp))


@router.post(STORE + "/orders/{order_no}/after-sales", status_code=201)
def apply(store_id: str, order_no: str, user: User, body: Application):
    with commerce.locked_order(order_no, user) as (db, order):
        state = order["status"]
        if state == "AFTER_SALE_OPEN":
            fail(409, "AFTER_SALE_ALREADY_OPEN", "此订单已有进行中的售后")
        stamp = now()
        if state == "COMPLETED" and (not order["after_sale_deadline_at"] or
                                     datetime.fromisoformat(order["after_sale_deadline_at"]) < datetime.fromisoformat(stamp)):
            fail(409, "AFTER_SALE_WINDOW_EXPIRED", "已超过售后申请期限")
        valid = ("PAID",) if body.type == "REFUND_ONLY" else ("SHIPPED", "COMPLETED")
        if state not in valid or not order["payable_cents"]:
            fail(409, "AFTER_SALE_NOT_ALLOWED", "订单当前状态不可申请此类售后")
        number = "AS" + uuid4().hex
        db.execute("""INSERT INTO after_sales(after_sale_no,store_id,order_no,customer_id,type,status,refund_cents,
                      reason_code,reason_text,evidence_urls_json,created_at,updated_at)
                      VALUES(?,?,?,?,?,'REQUESTED',?,?,?,?,?,?)""",
                   (number, store_key(), order_no, user, body.type, order["payable_cents"], body.reason_code,
                    body.reason_text, json.dumps(body.evidence_urls), stamp, stamp))
        transition(db, number, "REQUESTED", "CUSTOMER", user, body.reason_code)
        db.execute("UPDATE orders SET pre_after_sale_status=status,status='AFTER_SALE_OPEN',updated_at=? WHERE order_no=?",
                   (stamp, order_no))
        commerce.audit(db, order_no, state, "AFTER_SALE_OPEN", "CUSTOMER", user, number, stamp)
        return detail(db, number)


def listing(page, status, user=None, kind=None):
    with merchant.database() as db:
        filters = {"store_id": store_key(), "customer_id": user, "status": status, "type": kind}
        query = " AND ".join(name + "=?" for name, value in filters.items() if value is not None)
        result = page.select(db, "SELECT * FROM after_sales WHERE " + query,
                             tuple(value for value in filters.values() if value is not None), "created_at DESC,after_sale_no DESC")
        result["items"] = [sale_data(r) for r in result["items"]]
        return result


@router.get(STORE + "/after-sales")
def customer_sales(store_id: str, user: User, status: str | None = None, page: Page = Depends()):
    return listing(page, status, user)


@admin.get(ADMIN + "/after-sales")
def merchant_sales(store_id: str, status: str | None = None, type: Kind | None = None, page: Page = Depends()):
    return listing(page, status, kind=type)


@contextmanager
def locked_sale(number, user=None, payment=False):
    with commerce.payment_database() if payment else merchant.database() as db:
        db.execute("BEGIN IMMEDIATE")
        sale = db.execute("SELECT * FROM after_sales WHERE after_sale_no=?", (number,)).fetchone()
        if not sale:
            commerce.missing_resource("after_sales", "after_sale_no", number)
        if user and user != sale["customer_id"]:
            fail(403, "FORBIDDEN_CROSS_USER", "无权操作此售后单")
        order = db.execute("SELECT * FROM orders WHERE order_no=?", (sale["order_no"],)).fetchone()
        yield db, sale, order


@router.get(CUSTOMER_SALE)
def customer_sale(store_id: str, after_sale_no: str, user: User):
    with locked_sale(after_sale_no, user) as (db, _, _):
        return detail(db, after_sale_no)


def require_sale(sale, *states):
    if sale["status"] not in states:
        if sale["status"] in ("REFUNDING", "REFUNDED"):
            fail(409, "REFUND_ALREADY_PROCESSED", "已完成退款，请勿重复操作")
        fail(409, "INVALID_STATUS_TRANSITION", "售后单当前状态无法执行此操作")


def restore(db, sale, order, user=None, reason=None):
    actor, operator = ("CUSTOMER", user) if user else ("MERCHANT", store_key())
    number = sale["after_sale_no"]
    stamp = now()
    state, deadline = order["pre_after_sale_status"], order["auto_confirm_deadline_at"]
    if state == "SHIPPED":
        earliest = datetime.fromisoformat(stamp) + timedelta(hours=24)
        if not deadline or datetime.fromisoformat(deadline) < earliest:
            deadline = earliest.isoformat()
    db.execute("UPDATE after_sales SET merchant_reject_reason=? WHERE after_sale_no=?", (reason, number))
    transition(db, number, "CANCELED" if user else "REJECTED", actor, operator, reason)
    db.execute("""UPDATE orders SET status=?,pre_after_sale_status=NULL,auto_confirm_deadline_at=?,updated_at=?
                  WHERE order_no=?""", (state, deadline, stamp, order["order_no"]))
    commerce.audit(db, order["order_no"], "AFTER_SALE_OPEN", state, actor, operator, reason or number, stamp)


@router.post(CUSTOMER_SALE + "/cancel")
def cancel(store_id: str, after_sale_no: str, user: User):
    with locked_sale(after_sale_no, user) as (db, sale, order):
        require_sale(sale, "REQUESTED", "AWAITING_RETURN_SHIPMENT")
        restore(db, sale, order, user=user)
        return detail(db, after_sale_no)


@router.post(CUSTOMER_SALE + "/return-shipment")
def return_shipment(store_id: str, after_sale_no: str, user: User, body: ReturnShipment):
    with locked_sale(after_sale_no, user) as (db, sale, _):
        require_sale(sale, "AWAITING_RETURN_SHIPMENT")
        commerce.validate_tracking(body.return_logistics_company, body.return_logistics_no)
        db.execute("""UPDATE after_sales SET return_logistics_company=?,return_logistics_no=?,return_shipped_at=?
                      WHERE after_sale_no=?""", (body.return_logistics_company, body.return_logistics_no, now(), after_sale_no))
        transition(db, after_sale_no, "RETURN_IN_TRANSIT", "CUSTOMER", user)
        return detail(db, after_sale_no)


def refund(db, sale, order, failed):
    number, order_no = sale["after_sale_no"], sale["order_no"]
    payment = db.execute("SELECT txn_id FROM payment_transactions WHERE order_no=? AND status='SUCCEEDED'",
                         (order_no,)).fetchone()
    if not payment:
        fail(409, "REFUND_AMOUNT_EXCEEDED", "未找到可退的原支付流水")
    attempt = payments.prepare_refund(db, order, payment["txn_id"], sale["refund_cents"], number)
    transition(db, number, "REFUNDING", "MERCHANT", store_key())
    payments.finish_refund(db, attempt, failed)


def settle_refund(db, result):
    number, order_no = result["after_sale_no"], result["order_no"]
    sale = db.execute("SELECT * FROM after_sales WHERE after_sale_no=?", (number,)).fetchone()
    order = db.execute("SELECT * FROM orders WHERE order_no=?", (order_no,)).fetchone()
    require_sale(sale, "REFUNDING")
    if result["status"] == "FAILED":
        transition(db, number, "REFUND_FAILED", "SYSTEM", "system", result["failure_reason"])
        return
    stamp = result["refunded_at"]
    transition(db, number, "REFUNDED", "SYSTEM", "system")
    db.execute("UPDATE after_sales SET refunded_at=? WHERE after_sale_no=?", (stamp, number))
    db.execute("""UPDATE orders SET status='REFUNDED',refunded_at=?,refunded_amount_cents=refunded_amount_cents+?,
                  updated_at=? WHERE order_no=?""", (stamp, sale["refund_cents"], stamp, order_no))
    commerce.restore_inventory(db, order_no, stamp)
    if os.getenv('RAG_COUPON_RETURN_ON_REFUND', '0') == '1' and sale['refund_cents'] == order['paid_amount_cents']:
        commerce.return_coupon(db, order_no, now())
    commerce.sales(db, order_no, -1)
    commerce.audit(db, order_no, "AFTER_SALE_OPEN", "REFUNDED", "SYSTEM", "system", number, stamp)


def decide(number, body, receiving):
    with locked_sale(number, payment=True) as (db, sale, order):
        require_sale(sale, "RETURN_IN_TRANSIT" if receiving else "REQUESTED")
        if body.simulate_refund_fail:
            payments.require_sandbox()
        if body.decision == "REJECT":
            if not 2 <= len(body.reject_reason) <= 200:
                fail(422, "REJECT_REASON_REQUIRED", "请填写 2–200 字驳回理由")
            restore(db, sale, order, reason=body.reject_reason)
        elif not receiving and sale["type"] == "RETURN_REFUND":
            address = body.return_address or {}
            if not all(0 < len(address.get(k, "").strip()) <= 200
                       for k in ("recipient_name", "recipient_phone", "detail_address")):
                fail(422, "RETURN_ADDRESS_REQUIRED", "请填写退货收件人、电话和详细地址")
            db.execute("UPDATE after_sales SET return_address_json=? WHERE after_sale_no=?",
                       (json.dumps(address), number))
            transition(db, number, "AWAITING_RETURN_SHIPMENT", "MERCHANT", store_key())
        else:
            if receiving:
                db.execute("UPDATE after_sales SET return_received_at=? WHERE after_sale_no=?", (now(), number))
                transition(db, number, "RETURN_RECEIVED", "MERCHANT", store_key())
            refund(db, sale, order, body.simulate_refund_fail)
        return detail(db, number)


@admin.post(MERCHANT_SALE + "/review")
def review(store_id: str, after_sale_no: str, body: Decision):
    return decide(after_sale_no, body, False)


@admin.post(MERCHANT_SALE + "/confirm-return")
def confirm_return(store_id: str, after_sale_no: str, body: Decision):
    return decide(after_sale_no, body, True)


@admin.post(MERCHANT_SALE + "/retry-refund")
def retry(store_id: str, after_sale_no: str, body: payments.RefundOptions = payments.RefundOptions()):
    with locked_sale(after_sale_no, payment=True) as (db, sale, order):
        require_sale(sale, "REFUND_FAILED")
        refund(db, sale, order, body.simulate_refund_fail)
        return detail(db, after_sale_no)
