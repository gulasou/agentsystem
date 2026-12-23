from contextlib import closing
from datetime import datetime
import json
import os
from pathlib import Path
import secrets
import sqlite3

from merchant import current


def _db_path(db_path: str | Path | None = None) -> Path:
    if db_path is not None:
        return Path(db_path)
    if current.get().id:
        return current.get().db_path
    return Path(os.environ.get("RAG_TICKETS_DB") or (Path(__file__).parent / "tickets.db"))


def _connect(db_path: str | Path | None = None) -> sqlite3.Connection:
    path = _db_path(db_path)
    path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(path)
    conn.row_factory = sqlite3.Row
    conn.execute(
        """
        CREATE TABLE IF NOT EXISTS tickets (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            status TEXT NOT NULL,
            question TEXT NOT NULL,
            summary TEXT NOT NULL,
            checked_articles TEXT NOT NULL,
            contact TEXT NOT NULL,
            agent_reply TEXT NOT NULL,
            access_token TEXT NOT NULL,
            created_at TEXT NOT NULL,
            updated_at TEXT NOT NULL
        )
        """
    )
    return conn


def _parse_id(ticket_id: str) -> int | None:
    text = ticket_id.strip().upper()
    if text.startswith("TK-"):
        text = text[3:]
    return int(text) if text.isdigit() else None


def _serialize(row: sqlite3.Row, include_token: bool = False) -> dict:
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
    if include_token:
        data["access_token"] = row["access_token"]
    return data


def create_ticket(
    question: str, summary: str, checked_articles: list[str],
    contact: str = "", db_path: str | Path | None = None,
) -> dict:
    now = datetime.now().isoformat(timespec="seconds")
    token = secrets.token_urlsafe(12)
    with closing(_connect(db_path)) as conn, conn:
        cur = conn.execute(
            "INSERT INTO tickets (status, question, summary, checked_articles, contact, "
            "agent_reply, access_token, created_at, updated_at) VALUES (?, ?, ?, ?, ?, '', ?, ?, ?)",
            ("open", question, summary, json.dumps(checked_articles, ensure_ascii=False), contact, token, now, now),
        )
        row = conn.execute("SELECT * FROM tickets WHERE id = ?", (cur.lastrowid,)).fetchone()
        return _serialize(row, include_token=True)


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


def get_ticket(ticket_id: str, db_path: str | Path | None = None) -> tuple[dict, str] | None:
    pk = _parse_id(ticket_id)
    if pk is None:
        return None
    with closing(_connect(db_path)) as conn:
        row = conn.execute("SELECT * FROM tickets WHERE id = ?", (pk,)).fetchone()
    if row is None:
        return None
    return _serialize(row), row["access_token"]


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
