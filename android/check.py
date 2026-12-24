"""在独立回环端口启动临时商家与工单库，运行 Android 联调测试。"""
import json
import os
import secrets
import sqlite3
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import threading
import time

import uvicorn

android = Path(__file__).resolve().parent
sys.path.insert(0, str(android.parent))

with tempfile.TemporaryDirectory() as tmp, socket.socket() as sock:
    sock.bind(("127.0.0.1", 0))
    admin_password = secrets.token_urlsafe(24)
    webhook_secret = secrets.token_hex(32)
    os.environ.update(RAG_MERCHANT_DB=str(Path(tmp) / "merchant.db"),
                      RAG_TICKETS_DB=str(Path(tmp) / "tickets.db"),
                      RAG_AGENT_TOKEN=admin_password,
                      RAG_PAYMENT_WEBHOOK_SECRET=webhook_secret,
                      RAG_PAYMENT_SANDBOX_ENABLED="1",
                      RAG_PAYMENT_AUTO_REFUND_LATE="0",
                      RAG_MODEL_URL="", RAG_LOGISTICS_URL="",
                      MALL_PORT=str(sock.getsockname()[1]), MALL_DEVICE=secrets.token_hex(16),
                      MALL_ADMIN_PASSWORD=admin_password,
                      MALL_INTEGRATION="1")
    from app import app
    from merchant import session_digest

    with sqlite3.connect(os.environ["RAG_MERCHANT_DB"]) as db:
        db.execute("CREATE TABLE settings(category TEXT,code TEXT,data TEXT,PRIMARY KEY(category,code))")
        legacy = dict(customer=session_digest(os.environ["MALL_DEVICE"]).hex(), created="2026-01-01 12:00:00",
                      status="待发货", items=[dict(sku="P-01", cents=8900, quantity=1)], total=8900)
        db.execute("INSERT INTO settings VALUES('orders','1000000000000001',?)", (json.dumps(legacy),))
        for i in range(3, 12):
            item = dict(name=f"测试商品{i}", price_cents=1990, stock_qty=i if i < 10 else 0)
            db.execute("INSERT INTO settings VALUES('products',?,?)", (f"P-{i:02d}", json.dumps(item)))
    db.close()

    @app.middleware("http")
    async def check_headers(request, call_next):
        path = request.url.path
        if path.startswith("/tickets/"):
            assert request.headers.get("X-Ticket-Token")
            assert "token=" not in request.url.query.lower() and "authorization" not in request.headers
            if request.method == "POST":
                assert set(await request.json()) == {"message"}
        response = await call_next(request)
        if path.startswith(("/api/v1/", "/tickets", "/static/")):
            print(request.method, path.split("/orders/")[0], response.status_code, flush=True)
        return response

    server = uvicorn.Server(uvicorn.Config(app, log_level="warning"))
    thread = threading.Thread(target=server.run, kwargs={"sockets": [sock]}, daemon=True)
    thread.start()
    try:
        while thread.is_alive() and not server.started:
            time.sleep(0.05)
        if not server.started:
            raise RuntimeError("测试服务未启动")
        wrapper = "gradlew.bat" if os.name == "nt" else "gradlew"
        sys.exit(subprocess.call([str(android / wrapper), "testDebugUnitTest", "--rerun-tasks",
                                  *sys.argv[1:]], cwd=android))
    finally:
        server.should_exit = True
        thread.join(5)
