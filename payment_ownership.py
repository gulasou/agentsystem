"""Cross-store payment identifiers. Only the accounts database owns this table."""
from contextlib import closing
from itertools import chain
import re
import sqlite3
from typing import NamedTuple


class Conflict(ValueError):
    """Only constant field/index names may be exposed to operations tools."""


class Owner(NamedTuple):
    provider: str
    store_id: str
    order_no: str
    intent_id: str | None = None
    provider_out_trade_no: str | None = None
    callback_id: str | None = None
    provider_trade_no: str | None = None
    out_refund_no: str | None = None
    refund_id: str | None = None


FIELDS = ",".join(Owner._fields)
IDENTIFIERS = ("provider_out_trade_no", "callback_id", "provider_trade_no", "out_refund_no")


def unique_index(db, name, table, columns, create):
    field = columns[-1]
    if create:
        db.execute(f"CREATE UNIQUE INDEX {name} ON {table}({','.join(columns)}) WHERE {field} IS NOT NULL")
    info = db.execute("SELECT tbl_name,sql FROM sqlite_master WHERE type='index' AND name=?", (name,)).fetchone()
    indexes = db.execute(f"PRAGMA index_list({table})").fetchall()
    actual = tuple(row[2] for row in db.execute(f"PRAGMA index_info({name})"))
    parts = re.split(r"\bwhere\b", (info[1] or "").lower()) if info else []
    if (not info or info[0] != table or not any(row[1] == name and row[2] and row[4] for row in indexes)
            or actual != columns or len(parts) != 2 or parts[1].split() != [field, "is", "not", "null"]):
        raise Conflict(name)


def intent_index(db, create=False):
    unique_index(db, "idx_pi_provider_out_trade_no", "payment_intents", ("provider_out_trade_no",), create)


def registry(db, upgrade=False):
    exists = db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='payment_ownership'").fetchone()
    if not exists:
        if not upgrade:
            raise Conflict("payment_ownership_missing")
        db.execute("""CREATE TABLE payment_ownership(
            provider TEXT NOT NULL, store_id TEXT NOT NULL, order_no TEXT NOT NULL, intent_id TEXT,
            provider_out_trade_no TEXT, callback_id TEXT, provider_trade_no TEXT, out_refund_no TEXT, refund_id TEXT
        )""")
    for field in IDENTIFIERS:
        unique_index(db, "idx_owner_" + field, "payment_ownership", ("provider", field), not exists)
    # Merchant numbers are generated without a channel prefix and must also be unique across channels.
    unique_index(db, "idx_owner_merchant_no", "payment_ownership", ("provider_out_trade_no",), not exists)
    return not exists


def insert(db, owner):
    try:
        db.execute(f"INSERT INTO payment_ownership({FIELDS}) VALUES(?,?,?,?,?,?,?,?,?)", owner)
    except sqlite3.IntegrityError:
        raise Conflict("payment_ownership") from None


def require(db, owner):
    field = next(k for k in IDENTIFIERS if getattr(owner, k) is not None)
    row = db.execute(f"SELECT {FIELDS} FROM payment_ownership WHERE provider=? AND {field}=?",
                     (owner.provider, getattr(owner, field))).fetchone()
    if not row or tuple(row) != owner:
        raise Conflict("payment_ownership_mismatch")


def ledger(db):
    if db.execute("SELECT 1 FROM payment_intents WHERE provider_channel<>provider LIMIT 1").fetchone():
        raise Conflict("provider_channel_mismatch")
    for row in db.execute("""SELECT provider,store_id,order_no,intent_id,provider_out_trade_no
                             FROM payment_intents WHERE provider_out_trade_no IS NOT NULL"""):
        yield Owner(*row)
    for row in db.execute("""SELECT provider,store_id,order_no,intent_id,NULL,callback_id,provider_trade_no
                             FROM payment_transactions"""):
        yield Owner(*row)
    for row in db.execute("""SELECT p.provider,r.store_id,r.order_no,NULL,NULL,NULL,NULL,r.idempotency_key,r.refund_id
                             FROM refund_transactions r JOIN payment_transactions p ON p.txn_id=r.payment_txn_id
                             WHERE p.provider='WECHAT_PAY'"""):
        yield Owner(*row)


def branches(paths):
    for role, path in paths.items():
        if role.startswith("store-"):
            with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True)) as db:
                yield role.removeprefix("store-"), db


def reconcile(main, stores, upgrade=False):
    """Check both directions. Only a migration may add missing ledger entries."""
    created = registry(main, upgrade)
    existing = {Owner(*row) for row in main.execute(f"SELECT {FIELDS} FROM payment_ownership")}
    keys, refunds, missing = set(), set(), []
    for sid, db in chain([("default", main)], stores):
        if sid != "default" and db.execute("SELECT 1 FROM sqlite_master WHERE name='payment_ownership'").fetchone():
            raise Conflict("payment_ownership_wrong_database")
        for owner in ledger(db):
            if owner.store_id != sid:
                raise Conflict("store_id_mismatch")
            for field in IDENTIFIERS:
                value = getattr(owner, field)
                if value is not None:
                    key = (field, None if field == "provider_out_trade_no" else owner.provider, value)
                    if key in keys:
                        raise Conflict(field + "_conflict")
                    keys.add(key)
            if owner.refund_id:
                refunds.add((sid, owner.order_no, owner.refund_id))
            if owner in existing:
                existing.remove(owner)
            else:
                missing.append(owner)
    # Refund notification IDs are only persisted here, and must reference an actual refund.
    for owner in existing:
        if (owner.provider != "WECHAT_PAY" or not owner.callback_id or owner.intent_id is not None
                or owner.provider_trade_no is not None or owner.out_refund_no is not None
                or owner.provider_out_trade_no is not None or (owner.store_id, owner.order_no, owner.refund_id) not in refunds):
            raise Conflict("payment_ownership_mismatch")
    if missing and not upgrade:
        raise Conflict("payment_ownership_missing")
    for owner in missing:
        insert(main, owner)
    return dict(created=created, backfilled=len(missing))
