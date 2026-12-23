"""店铺账户、本地配置和会话记录。"""
from contextlib import contextmanager
from contextvars import ContextVar
from dataclasses import dataclass, field
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import secrets
import sqlite3
from threading import RLock, Semaphore
from time import time
from typing import Annotated, Literal

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, StringConstraints, model_validator

ROOT = Path(__file__).parent
LOCK = RLock()
PASSWORD_SLOTS = Semaphore(2)


@dataclass
class Store:
    id: str = ""
    name: str = "松屿生活"
    agent: bool = False
    articles: dict = field(default_factory=dict)
    scopes: dict = field(default_factory=dict)
    catalog: dict = field(default_factory=dict)
    products: dict = field(default_factory=dict)
    orders: dict = field(default_factory=dict)
    remote: bool = False
    customer: str = "demo"

    @property
    def db_path(self):
        root = account_path()
        return root.with_name(f"{root.stem}.{self.id}.db") if self.id else root

    @property
    def link(self):
        return f"/s/{self.id}" if self.id else "/"

    def source(self, code):
        return f"/articles/{code}" + (f"?store={self.id}" if self.id else "")


current = ContextVar("store", default=Store())


def account_path():
    return Path(os.environ.get("RAG_MERCHANT_DB") or ROOT / "merchant.db")


def agent_token():
    if token := os.environ.get("RAG_AGENT_TOKEN", "").strip():
        return token
    path = ROOT / "商家登录码.txt"
    with LOCK:
        if not path.exists():
            with path.open("x", encoding="utf-8") as file:
                file.write(secrets.token_urlsafe(24))
        return path.read_text(encoding="utf-8").strip()


@contextmanager
def database(path=None):
    conn = sqlite3.connect(path or current.get().db_path)
    conn.row_factory = sqlite3.Row
    try:
        with conn:
            yield conn
    finally:
        conn.close()


def initialize(store=None):
    with database(store.db_path if store else account_path()) as db:
        if not store:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS accounts(
                    username TEXT PRIMARY KEY, store_id TEXT UNIQUE NOT NULL, name TEXT NOT NULL,
                    salt BLOB NOT NULL, password_hash BLOB NOT NULL
                );
                CREATE TABLE IF NOT EXISTS sessions(
                    digest BLOB PRIMARY KEY, store_id TEXT NOT NULL, expires INTEGER NOT NULL
                );
            """)
        db.executescript("""
            CREATE TABLE IF NOT EXISTS settings (
                category TEXT, code TEXT, data TEXT, PRIMARY KEY(category, code)
            );
            CREATE TABLE IF NOT EXISTS conversations (
                id INTEGER PRIMARY KEY, token TEXT UNIQUE, human INTEGER NOT NULL DEFAULT 0
            );
            CREATE TABLE IF NOT EXISTS messages (
                id INTEGER PRIMARY KEY, conversation INTEGER, sender TEXT, body TEXT,
                created TEXT, tool TEXT
            );
            CREATE INDEX IF NOT EXISTS by_conversation ON messages(conversation, id);
        """)


class Credentials(BaseModel):
    username: Annotated[str, StringConstraints(strip_whitespace=True, to_lower=True,
                                              pattern=r"^[a-zA-Z0-9_.-]{3,40}$")]
    password: str = Field(min_length=8, max_length=128, repr=False)


class Registration(Credentials):
    name: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=40)]


def password_hash(password, salt):
    with PASSWORD_SLOTS:
        return hashlib.scrypt(password.encode(), salt=salt, n=2**17, r=8, p=1, maxmem=192*1024**2)


def session_digest(token):
    return hashlib.sha256(token.encode()).digest()


def create_session(db, store_id):
    token = secrets.token_urlsafe(32)
    now = int(time())
    db.execute("DELETE FROM sessions WHERE expires<=?", (now,))
    db.execute("INSERT INTO sessions VALUES(?,?,?)", (session_digest(token), store_id, now+12*3600))
    return {"token": token}


def register(data: Registration):
    if not data.password.strip():
        raise HTTPException(422, "密码不能全为空格")
    store = Store(secrets.token_hex(12), data.name)
    salt = secrets.token_bytes(16)
    hashed = password_hash(data.password, salt)
    with database(account_path()) as db:
        try:
            db.execute("INSERT INTO accounts VALUES(?,?,?,?,?)",
                       (data.username, store.id, store.name, salt, hashed))
        except sqlite3.IntegrityError:
            raise HTTPException(409, "这个账号已被注册，请更换账号或直接登录")
        initialize(store)
        return create_session(db, store.id)


def login(data: Credentials):
    with database(account_path()) as db:
        row = db.execute("SELECT * FROM accounts WHERE username=?", (data.username,)).fetchone()
        hashed = password_hash(data.password, row["salt"] if row else bytes(16))
        if not row or not secrets.compare_digest(hashed, row["password_hash"]):
            raise HTTPException(401, "账号或密码错误")
        return create_session(db, row["store_id"])


def logout(token):
    with database(account_path()) as db:
        db.execute("DELETE FROM sessions WHERE digest=?", (session_digest(token),))


def resolve_store(token, requested):
    # 先由服务端凭证确定管理权限，顾客链接只能选择公开店铺。
    if token:
        if secrets.compare_digest(token.encode(), agent_token().encode()):
            store = Store(agent=True)
        else:
            with database(account_path()) as db:
                row = db.execute("""SELECT store_id,name FROM accounts JOIN sessions USING(store_id)
                                    WHERE digest=? AND expires>?""", (session_digest(token), int(time()))).fetchone()
            if not row:
                raise HTTPException(401, "登录已失效，请重新登录")
            store = Store(row["store_id"], row["name"], True)
        if requested is not None and requested != store.id:
            raise HTTPException(403, "此账号无权管理该店铺")
        return store
    if requested is None:
        return Store()
    with database(account_path()) as db:
        row = db.execute("SELECT store_id,name FROM accounts WHERE store_id=?", (requested,)).fetchone()
    if not row:
        raise HTTPException(404, "未找到店铺，请检查链接")
    return Store(row["store_id"], row["name"])


def settings():
    result = {"products": {}, "articles": {}, "orders": {}, "logistics": {}}
    with database() as db:
        for row in db.execute("SELECT * FROM settings"):
            result[row["category"]][row["code"]] = json.loads(row["data"])
    return result


def save(category, entries):
    with database() as db:
        db.executemany("INSERT OR REPLACE INTO settings VALUES (?,?,?)",
                       [(category, key, json.dumps(value, ensure_ascii=False)) for key, value in entries.items()])


Short = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=60)]
Text = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=1000)]


class Product(BaseModel):
    model_config = ConfigDict(extra="forbid")
    name: Short
    aliases: list[Short] = Field(default_factory=list, max_length=20)
    specs: dict[Short, Text] = Field(min_length=1, max_length=30)
    active: bool = True

    @model_validator(mode="after")
    def price_required(self):
        if "售价" not in self.specs:
            raise ValueError("商品需要填写售价")
        return self


class Article(BaseModel):
    title: Short
    text: str = Field(min_length=1, max_length=4000)
    visibility: Literal["public", "internal"]
    active: bool = True
    model_config = ConfigDict(str_strip_whitespace=True)


class Shipment(BaseModel):
    status: Short
    carrier: str = Field(default="", max_length=60)
    tracking: str = Field(default="", pattern=r"^(?:[A-Z]{0,4}\d{6,24})?$")
    events: list[Text] = Field(min_length=1, max_length=30)
    model_config = ConfigDict(str_strip_whitespace=True)


class Reception(BaseModel):
    human: bool
    reply: str = Field(default="", max_length=1000)
    model_config = ConfigDict(str_strip_whitespace=True)


def append(db, cid, sender, body, tool=None):
    db.execute("INSERT INTO messages(conversation,sender,body,created,tool) VALUES(?,?,?,?,?)",
               (cid, sender, body, datetime.now().isoformat(timespec="seconds"), tool))


def conversation(db, token):
    row = db.execute("SELECT id,human FROM conversations WHERE token=?", (token,)).fetchone()
    if not row:
        raise HTTPException(404, "会话不存在，请开始新对话")
    return row


def receive(question, token, respond):
    with database() as db:
        if not token:
            token = secrets.token_urlsafe(24)
            db.execute("INSERT INTO conversations(token) VALUES(?)", (token,))
        row = conversation(db, token)
        cid = row["id"]
        append(db, cid, "customer", question)
    result = None if row["human"] else respond()
    with database() as db:
        db.execute("BEGIN IMMEDIATE")
        if not result or conversation(db, token)["human"]:
            result = {"mode": "human", "action": "waiting", "answer": "消息已送达人工坐席。", "citations": []}
        else:
            append(db, cid, "bot", result["answer"], result.get("tool"))
    return {**result, "conversation_token": token}


def inbox():
    with database() as db:
        rows = db.execute("""
            SELECT c.id, c.human, m.body, m.created, m.sender
            FROM conversations c JOIN messages m
            ON m.id=(SELECT MAX(id) FROM messages WHERE conversation=c.id)
            ORDER BY m.id DESC
        """)
        return [dict(row) for row in rows]


def transcript(cid):
    with database() as db:
        row = db.execute("SELECT human FROM conversations WHERE id=?", (cid,)).fetchone()
        if not row:
            raise HTTPException(404, "未找到会话")
        rows = db.execute("SELECT id,sender,body,created,tool FROM messages WHERE conversation=? ORDER BY id", (cid,))
        return {"human": bool(row["human"]), "messages": [dict(r) for r in rows]}


def reception(cid, data):
    with database() as db:
        if not db.execute("UPDATE conversations SET human=? WHERE id=?", (data.human, cid)).rowcount:
            raise HTTPException(404, "未找到会话")
        if data.reply:
            append(db, cid, "agent", data.reply)
    return transcript(cid)


def updates(token, after):
    with database() as db:
        row = conversation(db, token)
        replies = db.execute("SELECT id,body FROM messages WHERE conversation=? AND sender='agent' AND id>? ORDER BY id",
                             (row["id"], after))
        return {"human": bool(row["human"]), "replies": [dict(r) for r in replies]}
