"""在独立回环端口启动临时商家与工单库，运行 Android 联调测试。"""
from http.server import ThreadingHTTPServer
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

from Crypto.PublicKey import RSA
from test_phase4 import MockGateway, PhaseFour
from starlette.responses import JSONResponse, PlainTextResponse


class PaymentCase(PhaseFour):
    def wx_payment(self, number):
        return dict(super().wx_payment(number), transaction_id="wx-" + self.trade)


with tempfile.TemporaryDirectory(prefix="songyu-p4-") as tmp, socket.socket() as sock, \
        ThreadingHTTPServer(("127.0.0.1", 0), MockGateway) as gateway:
    for key in list(os.environ):
        if key.startswith(("RAG_", "WECHAT_", "ALIPAY_", "KUAIDI100_", "MALL_RELEASE_")):
            del os.environ[key]
    case = gateway.case = PaymentCase()
    case.errors, case.calls, case.business, case.track_requests = [], [], [], []
    case.fault, case.ali_state = None, "TRADE_SUCCESS"
    case.trade = secrets.token_hex(12)
    case.merchant_key, case.wx_key, case.ali_key = (RSA.generate(2048) for _ in range(3))
    root = Path(tmp)
    (root / "merchant.key").write_bytes(case.merchant_key.export_key(pkcs=8))
    (root / "wx.pub").write_bytes(case.wx_key.public_key().export_key())
    (root / "ali.pub").write_bytes(case.ali_key.public_key().export_key())
    base = "http://127.0.0.1:" + str(gateway.server_port)
    case.config = dict(RAG_ENV="development", RAG_PAYMENT_ENABLED_PROVIDERS="wechat_pay,alipay,sandbox",
                       WECHAT_APP_ID=secrets.token_hex(16), WECHAT_MCH_ID=secrets.token_hex(16),
                       WECHAT_API_V3_KEY=secrets.token_hex(16), WECHAT_API_BASE_URL=base,
                       WECHAT_NOTIFY_URL=base + "/wechat", WECHAT_CERT_SERIAL_NO=secrets.token_hex(16),
                       WECHAT_PLATFORM_CERT_SERIAL_NO=secrets.token_hex(16),
                       WECHAT_PRIVATE_KEY_PATH=str(root / "merchant.key"),
                       WECHAT_PLATFORM_PUBLIC_KEY_PATH=str(root / "wx.pub"),
                       ALIPAY_APP_ID=secrets.token_hex(16), ALIPAY_SELLER_ID=secrets.token_hex(16),
                       ALIPAY_PRIVATE_KEY_PATH=str(root / "merchant.key"), ALIPAY_PUBLIC_KEY_PATH=str(root / "ali.pub"),
                       ALIPAY_GATEWAY_URL=base + "/ali", ALIPAY_NOTIFY_URL=base + "/alipay",
                       RAG_LOGISTICS_PROVIDER="kuaidi100", KUAIDI100_CUSTOMER=secrets.token_hex(16),
                       KUAIDI100_KEY=secrets.token_hex(20), KUAIDI100_API_URL=base + "/tracks")
    os.environ.update(case.config)
    sock.bind(("127.0.0.1", 0))
    admin_password = secrets.token_urlsafe(24)
    webhook_secret = secrets.token_hex(32)
    os.environ.update(RAG_MERCHANT_DB=str(Path(tmp) / "merchant.db"),
                      RAG_TICKETS_DB=str(Path(tmp) / "tickets.db"),
                      RAG_MEDIA_DIR=str(Path(tmp) / "media"),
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
        if path == "/probe/healthz":
            return JSONResponse({"status": "ok"})
        if path == "/probe/readyz":
            return PlainTextResponse("Service Unavailable: java.net.SocketException", 503)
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
    mock = threading.Thread(target=gateway.serve_forever, daemon=True)
    mock.start()
    thread.start()
    try:
        while thread.is_alive() and not server.started:
            time.sleep(0.05)
        if not server.started:
            raise RuntimeError("测试服务未启动")
        wrapper = "gradlew.bat" if os.name == "nt" else "gradlew"
        code = subprocess.call([str(android / wrapper), "testDebugUnitTest", "--rerun-tasks",
                                *sys.argv[1:]], cwd=android)
        print("Gateway calls:", [path.split("?")[0].split("/out-trade-no/")[0] for path in case.calls])
        if case.errors:
            raise RuntimeError(case.errors)
        sys.exit(code)
    finally:
        server.should_exit = True
        thread.join(5)
        gateway.shutdown()
        mock.join(5)
        if thread.is_alive() or mock.is_alive():
            raise RuntimeError("隔离服务未正常退出")
