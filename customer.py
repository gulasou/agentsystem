"""Customer accounts, addresses and explicit device-order claims."""
from datetime import datetime, timedelta, timezone
import secrets
import sqlite3
from typing import Annotated
from uuid import uuid4

from fastapi import APIRouter, Depends, Header, HTTPException, Request
from pydantic import BaseModel, Field, StringConstraints, field_validator

import merchant
from migration import now

router = APIRouter(prefix="/api/v1/customer")
Phone = Annotated[str, Field(pattern=r"^1[3-9][0-9]{9}$")]
Name = Annotated[str, StringConstraints(strip_whitespace=True, min_length=2, max_length=20)]
Region = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=100)]
Device = Annotated[str, Field(pattern=r"^[a-f0-9]{32}$")]
ADDRESS_FIELDS = ("recipient_name", "recipient_phone", "province", "city", "district", "detail_address")


def fail(status, code, message, **details):
    raise HTTPException(status, {"code": code, "message": message, "details": details})


def bearer(request):
    header = request.headers.get("authorization")
    if header is None:
        return None
    scheme, _, token = header.partition(" ")
    if scheme.lower() != "bearer" or not token.strip():
        fail(401, "TOKEN_INVALID_OR_EXPIRED", "登录已失效，请重新登录")
    return token.strip()


def optional_customer(request: Request):
    token = bearer(request)
    if token is None:
        return None
    with merchant.database(merchant.account_path()) as db:
        row = db.execute("""SELECT c.id FROM customer_sessions s JOIN customers c ON c.id=s.customer_id
                            WHERE token_hash=? AND revoked_at IS NULL AND julianday(expires_at)>julianday('now')
                            AND status='ACTIVE'""", (merchant.session_digest(token).hex(),)).fetchone()
    if not row:
        fail(401, "TOKEN_INVALID_OR_EXPIRED", "登录已失效，请重新登录")
    return row["id"]


def require_customer(request: Request):
    customer = optional_customer(request)
    if not customer:
        fail(401, "AUTH_REQUIRED", "请先登录")
    return customer


User = Annotated[str, Depends(require_customer)]


class Login(BaseModel):
    phone: str
    password: str = Field(max_length=128, repr=False)
    device_label: str | None = Field(None, max_length=100)


class Register(Login):
    phone: Phone
    nickname: Name | None = None

    @field_validator("password")
    @classmethod
    def check_password(cls, value):
        if not (8 <= len(value) <= 64 and any(c.isascii() and c.isalpha() for c in value)
                and any(c in "0123456789" for c in value)):
            raise ValueError("密码需为 8 到 64 位且包含字母和数字")
        return value


def profile(db, user):
    row = db.execute("""SELECT c.id, phone, nickname, a.id AS default_address_id FROM customers c
                        LEFT JOIN customer_addresses a ON a.customer_id=c.id AND is_default=1 AND is_deleted=0
                        WHERE c.id=?""", (user,)).fetchone()
    return {"id": user, "phone_masked": row["phone"][:3] + "****" + row["phone"][-4:],
            "nickname": row["nickname"], "default_address_id": row["default_address_id"]}


def session(db, user, label):
    token = secrets.token_urlsafe(32)
    created = datetime.now(timezone.utc)
    expires = (created + timedelta(days=7)).isoformat()
    db.execute("INSERT INTO customer_sessions VALUES(?,?,?,?,?,NULL,?)",
               (uuid4().hex, user, merchant.session_digest(token).hex(), label, expires, created.isoformat()))
    return {"access_token": token, "expires_at": expires, "customer": profile(db, user)}


@router.post("/register", status_code=201)
def register(body: Register):
    user = "cus_" + uuid4().hex
    salt = secrets.token_bytes(16)
    hashed = salt.hex() + ":" + merchant.password_hash(body.password, salt).hex()
    stamp = now()
    with merchant.database(merchant.account_path()) as db:
        try:
            db.execute("""INSERT INTO customers(id,phone,nickname,password_hash,created_at,updated_at)
                          VALUES(?,?,?,?,?,?)""", (user, body.phone, body.nickname or "松屿用户" + body.phone[-4:],
                                                   hashed, stamp, stamp))
        except sqlite3.IntegrityError:
            fail(409, "PHONE_ALREADY_REGISTERED", "该手机号已注册")
        return session(db, user, body.device_label)


@router.post("/login")
def login(body: Login):
    with merchant.database(merchant.account_path()) as db:
        row = db.execute("SELECT * FROM customers WHERE phone=?", (body.phone,)).fetchone()
        salt, expected = row["password_hash"].split(":") if row else ("00" * 16, "")
        actual = merchant.password_hash(body.password, bytes.fromhex(salt)).hex()
        if not row or not secrets.compare_digest(actual, expected) or row["status"] != "ACTIVE":
            fail(401, "INVALID_CREDENTIALS", "手机号或密码错误")
        return session(db, row["id"], body.device_label)


@router.post("/logout", status_code=204)
def logout(request: Request, user: User):
    with merchant.database(merchant.account_path()) as db:
        db.execute("UPDATE customer_sessions SET revoked_at=? WHERE customer_id=? AND token_hash=?",
                   (now(), user, merchant.session_digest(bearer(request)).hex()))


@router.get("/me")
def me(user: User):
    with merchant.database(merchant.account_path()) as db:
        return profile(db, user)


class Page:
    def __init__(self, page: int = 1, page_size: int = 20):
        if not 1 <= page <= 2**31 or not 1 <= page_size <= 50:
            fail(422, "INVALID_PAGE", "页码须为正整数，每页 1 到 50 条")
        self.page, self.size = page, page_size

    def select(self, db, query, args, order):
        total = db.execute(f"SELECT count(*) FROM ({query})", args).fetchone()[0]
        rows = db.execute(f"{query} ORDER BY {order} LIMIT ? OFFSET ?",
                          (*args, self.size, (self.page - 1) * self.size))
        return {"items": [dict(row) for row in rows], "page": self.page, "page_size": self.size,
                "total": total, "has_more": total > self.size * self.page}


class Address(BaseModel):
    recipient_name: Name
    recipient_phone: Phone
    province: Region
    city: Region
    district: Region
    detail_address: Annotated[str, StringConstraints(strip_whitespace=True, min_length=5, max_length=120)]
    is_default: bool = False


def owned_address(db, user, key, *, checkout=False):
    row = db.execute("SELECT * FROM customer_addresses WHERE id=? AND is_deleted=0", (key,)).fetchone()
    if not row:
        if checkout:
            fail(422, "ADDRESS_NOT_FOUND", "请选择有效收货地址")
        raise HTTPException(404, "地址不存在")
    if row["customer_id"] != user:
        fail(403, "FORBIDDEN_CROSS_USER", "无权使用该地址")
    return dict(row)


@router.get("/addresses")
def addresses(user: User, page: Page = Depends()):
    with merchant.database(merchant.account_path()) as db:
        return page.select(db, "SELECT * FROM customer_addresses WHERE customer_id=? AND is_deleted=0",
                           (user,), "is_default DESC,updated_at DESC")


@router.get("/addresses/{id}")
def address(user: User, id: str):
    with merchant.database(merchant.account_path()) as db:
        return owned_address(db, user, id)


def set_default(db, user, key):
    db.execute("UPDATE customer_addresses SET is_default=0 WHERE customer_id=? AND is_default=1", (user,))
    db.execute("UPDATE customer_addresses SET is_default=1,updated_at=? WHERE id=? AND customer_id=?",
               (now(), key, user))


@router.post("/addresses", status_code=201)
def add_address(user: User, body: Address):
    with merchant.database(merchant.account_path()) as db:
        db.execute("BEGIN IMMEDIATE")
        count = db.execute("SELECT count(*) FROM customer_addresses WHERE customer_id=? AND is_deleted=0",
                           (user,)).fetchone()[0]
        if count >= 20:
            fail(422, "ADDRESS_LIMIT_EXCEEDED", "最多可保存 20 条收货地址")
        key, stamp = "addr_" + uuid4().hex, now()
        db.execute("""INSERT INTO customer_addresses VALUES(?,?,?,?,?,?,?,?,0,0,?,?)""",
                   (key, user, *(getattr(body, k) for k in ADDRESS_FIELDS), stamp, stamp))
        if not count or body.is_default:
            set_default(db, user, key)
        return owned_address(db, user, key)


@router.put("/addresses/{id}")
def edit_address(user: User, id: str, body: Address):
    with merchant.database(merchant.account_path()) as db:
        db.execute("BEGIN IMMEDIATE")
        owned_address(db, user, id)
        db.execute("""UPDATE customer_addresses SET recipient_name=?,recipient_phone=?,province=?,city=?,
                      district=?,detail_address=?,updated_at=? WHERE id=?""",
                   (*(getattr(body, k) for k in ADDRESS_FIELDS), now(), id))
        if body.is_default:
            set_default(db, user, id)
        return owned_address(db, user, id)


@router.post("/addresses/{id}/default")
def make_default(user: User, id: str):
    with merchant.database(merchant.account_path()) as db:
        db.execute("BEGIN IMMEDIATE")
        owned_address(db, user, id)
        set_default(db, user, id)
        return owned_address(db, user, id)


@router.delete("/addresses/{id}", status_code=204)
def delete_address(user: User, id: str):
    with merchant.database(merchant.account_path()) as db:
        db.execute("BEGIN IMMEDIATE")
        row = owned_address(db, user, id)
        db.execute("UPDATE customer_addresses SET is_deleted=1,is_default=0,updated_at=? WHERE id=?", (now(), id))
        if row["is_default"]:
            db.execute("""UPDATE customer_addresses SET is_default=1 WHERE id=(
                          SELECT id FROM customer_addresses WHERE customer_id=? AND is_deleted=0
                          ORDER BY updated_at DESC LIMIT 1)""", (user,))


class Claim(BaseModel):
    device_id: Device
    store_id: str | None = None


def stores(store_id):
    if store_id is not None:
        return [merchant.resolve_store("", "" if store_id == "default" else store_id)]
    with merchant.database(merchant.account_path()) as db:
        return [merchant.Store()] + [merchant.Store(*row) for row in db.execute(
            "SELECT store_id,name FROM accounts WHERE store_id<>''")]


CLAIM_FILTER = "store_id=? AND legacy_device_hash=? AND customer_id IS NULL"


def claimable(device_hash, store_id):
    for store in stores(store_id):
        with merchant.database(store.db_path) as db:
            count = db.execute(f"SELECT count(*) FROM orders WHERE {CLAIM_FILTER}",
                               (store.id or "default", device_hash)).fetchone()[0]
        if count:
            yield store, count


@router.get("/device-orders/preview")
def preview(user: User, x_device_id: Annotated[Device, Header()], store_id: str | None = None):
    summary = [{"store_id": store.id or "default", "name": store.name, "count": count}
               for store, count in claimable(merchant.session_digest(x_device_id).hex(), store_id)]
    return {"count": sum(item["count"] for item in summary), "stores": summary}


@router.post("/device-orders/claim")
def claim(user: User, body: Claim):
    digest = merchant.session_digest(body.device_id).hex()
    numbers = []
    with merchant.database(merchant.account_path()) as db:
        targets = []
        for store, _ in claimable(digest, body.store_id):
            alias = "main"
            if store.id:
                if sum(alias != "main" for alias, _ in targets) >= db.getlimit(sqlite3.SQLITE_LIMIT_ATTACHED):
                    fail(422, "STORE_REQUIRED", "涉及店铺过多，请分店认领")
                alias = f"shop{len(targets)}"
                db.execute(f"ATTACH DATABASE ? AS {alias}", (str(store.db_path),))
            targets.append((alias, store.id or "default"))
        db.execute("BEGIN IMMEDIATE")
        for alias, store_id in targets:
            rows = db.execute(f"""UPDATE {alias}.orders SET customer_id=?,updated_at=?
                                  WHERE {CLAIM_FILTER} RETURNING order_no""",
                              (user, now(), store_id, digest)).fetchall()
            if rows:
                db.execute("INSERT INTO device_claim_logs VALUES(?,?,?,?,?,?)",
                           (uuid4().hex, user, store_id, digest, len(rows), now()))
                numbers.extend(r[0] for r in rows)
    return {"claimed_count": len(numbers), "order_nos": numbers}
