"""在固定的 USB 转发端口启动临时商家库，运行 Android 联调测试。"""
import os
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
    sock.bind(("127.0.0.1", 8075))
    os.environ.update(RAG_MERCHANT_DB=str(Path(tmp) / "merchant.db"),
                      RAG_TICKETS_DB=str(Path(tmp) / "tickets.db"),
                      RAG_AGENT_TOKEN="integration-only", RAG_MODEL_URL="",
                      MALL_INTEGRATION="1")
    server = uvicorn.Server(uvicorn.Config("app:app", log_level="warning"))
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
