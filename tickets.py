from contextlib import closing
from datetime import datetime
import json
import os
from pathlib import Path
import secrets
import sqlite3

from fastapi import HTTPException

from merchant import current, session_digest


def _db_path(db_path: str | Path | None = None) -> Path:
    if db_path is not None:
        return Path(db_path)
    if current.get().id:
        return current.get().db_path
    return Path(os.environ.get("RAG_TICKETS_DB") or (Path(__file__).parent / "tickets.db"))


def initialize(db_path):
    from migration import SCHEMA_VERSION

    with closing(_connect(db_path)) as db, db:
        db.execute("BEGIN IMMEDIATE")
        db.execute(f"PRAGMA user_version={SCHEMA_VERSION}")


def _connect(db_path: str | Path | None = None) -> sqlite3.Connection:
    path = _db_path(db_path)
    path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(path)
    conn.row_factory = sqlite3.Row
    if not conn.execute("SELECT 1 FROM pragma_table_info('tickets') WHERE name='messages_json'").fetchone():
        with conn:
            conn.execute("PRAGMA secure_delete=ON")
            conn.execute("BEGIN IMMEDIATE")
            conn.execute("""CREATE TABLE IF NOT EXISTS tickets (
                id INTEGER PRIMARY KEY AUTOINCREMENT, status TEXT NOT NULL, question TEXT NOT NULL,
                summary TEXT NOT NULL, checked_articles TEXT NOT NULL, contact TEXT NOT NULL,
                agent_reply TEXT NOT NULL, access_token_hash TEXT NOT NULL, customer_id TEXT,
                token_revoked_at TEXT, messages_json TEXT NOT NULL DEFAULT '[]',
                created_at TEXT NOT NULL, updated_at TEXT NOT NULL
            )""")
            cols = {row["name"] for row in conn.execute("PRAGMA table_info(tickets)")}
            if "access_token" in cols:
                conn.execute("ALTER TABLE tickets RENAME COLUMN access_token TO access_token_hash")
                conn.create_function("digest_token", 1, lambda token: session_digest(token).hex())
                conn.execute("UPDATE tickets SET access_token_hash=digest_token(access_token_hash)")
            for name in ("customer_id", "token_revoked_at", "messages_json"):
                if name not in cols:
                    default = " NOT NULL DEFAULT '[]'" if name == "messages_json" else ""
                    conn.execute(f"ALTER TABLE tickets ADD COLUMN {name} TEXT{default}")
    return conn


def _parse_id(ticket_id: str) -> int | None:
    text = ticket_id.strip().upper()
    if text.startswith("TK-"):
        text = text[3:]
    return int(text) if text.isascii() and text.isdigit() and len(text) <= 18 else None


def _serialize(row: sqlite3.Row) -> dict:
    data = {
        "ticket_id": f"TK-{row['id']:04d}",
        "status": row["status"],
        "question": row["question"],
        "summary": row["summary"],
        "checked_articles": json.loads(row["checked_articles"]),
        "contact": row["contact"],
        "agent_reply": row["agent_reply"],
        "created_at": row["created_at"],
        "updated_at": row["updated_at"],
    }
    data["messages"] = json.loads(row["messages_json"])
    return data


def create_ticket(
    question: str, summary: str, checked_articles: list[str],
    contact: str = "", db_path: str | Path | None = None, customer_id=None,
) -> dict:
    now = datetime.now().isoformat(timespec="seconds")
    token = secrets.token_urlsafe(32)
    with closing(_connect(db_path)) as conn, conn:
        cur = conn.execute(
            "INSERT INTO tickets (status, question, summary, checked_articles, contact, "
            "agent_reply, access_token_hash, customer_id, created_at, updated_at) VALUES (?, ?, ?, ?, ?, '', ?, ?, ?, ?)",
            ("open", question, summary, json.dumps(checked_articles, ensure_ascii=False), contact,
             session_digest(token).hex(), customer_id, now, now),
        )
        row = conn.execute("SELECT * FROM tickets WHERE id = ?", (cur.lastrowid,)).fetchone()
        return {**_serialize(row), "ticket_token": token}


def list_tickets(status: str | None = None, db_path: str | Path | None = None) -> list[dict]:
    query = "SELECT * FROM tickets"
    params: tuple = ()
    if status:
        query += " WHERE status = ?"
        params = (status,)
    query += " ORDER BY id DESC"
    with closing(_connect(db_path)) as conn:
        rows = conn.execute(query, params).fetchall()
    return [_serialize(row) for row in rows]


def customer_ticket(ticket_id, token, customer_id=None, message=None):
    if not token:
        raise HTTPException(401, {"code": "AUTH_REQUIRED", "message": "请提供工单凭证", "details": {}})
    with closing(_connect()) as conn, conn:
        if message:
            conn.execute("BEGIN IMMEDIATE")
        pk = _parse_id(ticket_id)
        row = conn.execute("SELECT * FROM tickets WHERE id=?", (pk,)).fetchone()
        if not row:
            raise HTTPException(404, "未找到工单")
        if row["token_revoked_at"] or not secrets.compare_digest(session_digest(token).hex(), row["access_token_hash"]):
            raise HTTPException(401, "工单凭证无效")
        if customer_id and row["customer_id"] and row["customer_id"] != customer_id:
            raise HTTPException(403, {"code": "FORBIDDEN_CROSS_USER", "message": "无权访问此工单", "details": {}})
        if message:
            stamp = datetime.now().isoformat(timespec="seconds")
            messages = json.loads(row["messages_json"]) + [{"message": message, "created_at": stamp}]
            conn.execute("""UPDATE tickets SET messages_json=?,updated_at=?,status='open' WHERE id=?""",
                         (json.dumps(messages, ensure_ascii=False), stamp, pk))
            row = conn.execute("SELECT * FROM tickets WHERE id=?", (pk,)).fetchone()
        return _serialize(row)


def reply_ticket(
    ticket_id: str, agent_reply: str, resolve: bool = True, db_path: str | Path | None = None
) -> dict | None:
    pk = _parse_id(ticket_id)
    if pk is None:
        return None
    now = datetime.now().isoformat(timespec="seconds")
    new_status = "resolved" if resolve else "in_progress"
    with closing(_connect(db_path)) as conn, conn:
        cur = conn.execute(
            "UPDATE tickets SET agent_reply = ?, status = ?, updated_at = ? WHERE id = ?",
            (agent_reply, new_status, now, pk),
        )
        if cur.rowcount == 0:
            return None
        row = conn.execute("SELECT * FROM tickets WHERE id = ?", (pk,)).fetchone()
    return _serialize(row)
