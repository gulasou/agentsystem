"""Run with python -B test_phase3.py; application imports follow isolated database configuration."""
import asyncio
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from datetime import datetime
import hashlib
import json
import logging
import os
from pathlib import Path
import secrets
import sqlite3
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch
from urllib.request import Request, urlopen
from uuid import uuid4

from test_phase1 import ADMIN, ORDERS, STORE, environment
from test_phase2 import APPLY, PaymentFixture, RECON


class PhaseThree(PaymentFixture):
    def setUp(self):
        super().setUp()
        self.output = self.root / "backups"
        self.main = self.root / "merchant.db"
        self.branch_path = self.root / f"merchant.{self.sid}.db"
        self.ticket_path = self.root / "tickets.db"
        os.environ.update(RAG_ENV="development", RAG_PAYMENT_PROVIDER="sandbox", RAG_LOGISTICS_PROVIDER="manual",
                          RAG_MAINTENANCE_MODE="0", RAG_ALLOWED_ORIGINS="", RAG_PAYMENT_AUTO_REFUND_DUPLICATE="0")
        os.environ.pop("RAG_BACKUP_DIR", None)

    def cli(self, script, *args, ok=True):
        command = [sys.executable, "-B", str(Path(__file__).parent / "scripts" / (script + ".py")), *args]
        result = subprocess.run(command, capture_output=True, encoding="utf-8", timeout=30, env=os.environ | {"PYTHONUTF8": "1"})
        self.assertEqual(result.returncode == 0, ok, result.stdout[:200] + result.stderr[-200:])
        self.assertNotIn(self.key, result.stdout + result.stderr)
        return json.loads(result.stdout)

    def test_pay_01(self):
        event = self.event(self.place())
        self.hook(event)
        before = self.main.read_bytes()
        for field in ("callback_id", "provider_trade_no"):
            self.hook(event | {field: uuid4().hex}, 409, "PAYMENT_CALLBACK_CONFLICT")
        self.assertEqual(self.main.read_bytes(), before)

    def test_pay_02(self):
        number = self.place()
        event = self.event(number, paid_cents=1)
        def post(_):
            return self.hook(event, 409, "PAYMENT_AMOUNT_MISMATCH")["error"]["details"]
        first = post(0)
        self.assertFalse(first["idempotent_replay"])
        with ThreadPoolExecutor(3) as pool:
            for result in [post(0), *pool.map(post, range(3))]:
                self.assertEqual(result, dict(txn_id=first["txn_id"], idempotent_replay=True))
        self.assertEqual((self.count("payment_transactions"), self.order(number)["status"]), (1, "PENDING_PAYMENT"))

    def test_pay_03(self):
        for state in ("PAID", "SHIPPED", "COMPLETED", "AFTER_SALE_OPEN", "REFUNDED"):
            number = self.paid()
            if state in ("SHIPPED", "COMPLETED"):
                self.ship(number)
                if state == "COMPLETED":
                    self.confirm(number)
            if state in ("AFTER_SALE_OPEN", "REFUNDED"):
                sale = self.apply(number)
                if state == "REFUNDED":
                    self.review(sale["after_sale_no"])
            before, stock = self.order(number), self.stock()
            self.assertIsNone(before["duplicate_payment"])
            event = self.event(number, paid_cents=711)
            result = self.hook(event)
            self.assertEqual(result["reconcile_action"], "DUPLICATE_PAYMENT_REFUND_QUEUED")
            self.assertTrue(self.hook(event)["idempotent_replay"])
            order = self.order(number)
            self.assertEqual((order["status"], self.stock(), order["payment_exception_flag"]), (state, stock, 1))
            for key in ("paid_at", "paid_amount_cents", "refunded_amount_cents"):
                self.assertEqual(order[key], before[key])
            duplicate = order["duplicate_payment"]
            self.assertEqual((duplicate["status"], duplicate["refund_status"], duplicate["paid_cents"]),
                             ("DUPLICATE_PAID_PENDING_REFUND", "PENDING", 711))
            for path, token in ((ORDERS, self.a), (ADMIN + "/orders", self.admin)):
                self.assertEqual(self.api(path + "/" + number, token=token)["duplicate_payment"], duplicate)
                rows = self.api(path, token=token)["items"]
                self.assertEqual(next(row for row in rows if row["order_no"] == number)["duplicate_payment"], duplicate)
            refund = self.query("SELECT * FROM refund_transactions WHERE refund_id=?", (duplicate["refund_id"],))[0]
            self.assertEqual((refund["trigger_source"], refund["idempotency_key"], refund["refund_cents"]),
                             ("SYSTEM_DUPLICATE_PAYMENT", "dup_pay:" + result["txn_id"], 711))
        totals = self.summary()
        self.assertEqual((totals["is_balanced"], totals["exception_count"], totals["exception_amount_cents"],
                          totals["total_paid_cents"]), (False, 5, 3555, 48055))

    def test_pay_04(self):
        number = self.paid()
        self.hook(self.event(number))
        duplicate = self.order(number)["duplicate_payment"]
        path = RECON + "/refunds/" + duplicate["refund_id"] + "/execute"
        self.parallel(lambda: self.api(path, {}, self.admin, expected=None), 200, "REFUND_ALREADY_PROCESSED")
        order = self.order(number)
        self.assertEqual((order["duplicate_payment"]["status"], order["payment_exception_flag"], order["refunded_amount_cents"]),
                         ("DUPLICATE_PAID_REFUNDED", 0, 0))
        self.assertTrue(self.summary()["is_balanced"])
        self.review(self.apply(number)["after_sale_no"])
        self.assertEqual(self.order(number)["refunded_amount_cents"], 8900)
        totals = self.summary()
        self.assertEqual((totals["is_balanced"], totals["total_refunded_cents"], totals["net_received_cents"]), (True, 17800, 0))
        for change in ({"currency": "USD"}, {"paid_cents": 0}, {"paid_cents": -1}):
            self.hook(self.event(number, **change), 409, "PAYMENT_AMOUNT_MISMATCH")
        with patch.dict(os.environ, RAG_PAYMENT_AUTO_REFUND_DUPLICATE="1"):
            self.assertEqual(self.hook(self.event(number))["status"], "DUPLICATE_PAID_REFUNDED")
        self.assertEqual(self.order(number)["payment_exception_flag"], 1)

    def test_pay_05(self):
        number = self.paid()
        for value in ("", "a\x01b", "a\x7fb", "\nrelative", "https://example.org/x\t"):
            self.api(f"{ORDERS}/{number}/after-sales", APPLY | {"evidence_urls": [value]}, self.a,
                     expected=422, code="VALIDATION_ERROR")
            self.api(ADMIN + "/products/P-01", dict(name="杯", price_cents=1, stock_qty=1, status="ACTIVE",
                     primary_image_url=value), self.admin, "PUT", 422, "VALIDATION_ERROR")
        self.query("DELETE FROM payment_transactions WHERE order_no=?", (number,))
        self.assertEqual(self.summary()["exception_amount_cents"], 8900)

    def test_sec_01(self):
        health = self.api("/healthz")
        self.assertEqual(datetime.fromisoformat(health.pop("timestamp")).utcoffset().total_seconds(), 0)
        self.assertEqual(health, dict(status="ok", service="songyu-mall", schema_version=6))
        self.assertEqual(self.api("/readyz"), dict(status="ready", checks=dict(main_db="ok", tickets_db="ok", config="ok", provider="ok")))
        for key, value in (("RAG_MERCHANT_DB", str(self.root / "absent.db")), ("RAG_TICKETS_DB", str(self.root)),
                           ("RAG_PAYMENT_WEBHOOK_SECRET", ""), ("RAG_MAINTENANCE_MODE", "1"), ("RAG_PAYMENT_PROVIDER", "unknown")):
            with patch.dict(os.environ, {key: value}):
                self.api("/healthz")
                reply = self.api("/readyz", expected=503)
                self.assertEqual(reply["status"], "not_ready")
                self.assertNotIn(str(self.root), str(reply))
                if key == "RAG_MAINTENANCE_MODE":
                    self.api(ORDERS, expected=503, code="SERVICE_UNAVAILABLE")
        self.assertFalse((self.root / "absent.db").exists())

    def test_sec_02(self):
        origin = "https://admin.example.org"
        def fetch(path, host=origin, method="GET"):
            heads = {"Origin": host, "Access-Control-Request-Method": "POST"}
            with urlopen(Request(self.base + path, headers=heads, method=method), timeout=5) as response:
                return response.headers
        self.assertNotIn("Access-Control-Allow-Origin", fetch("/healthz"))
        with patch.dict(os.environ, RAG_ALLOWED_ORIGINS="https://other.example.org, " + origin, RAG_HSTS_ENABLED="1"):
            for path in ("/admin", STORE + "/products"):
                heads = fetch(path)
                self.assertEqual(heads["Access-Control-Allow-Origin"], origin)
                self.assertEqual(heads["X-Content-Type-Options"], "nosniff")
                self.assertEqual(heads["X-Frame-Options"], "DENY")
                self.assertEqual(heads["Referrer-Policy"], "no-referrer")
                self.assertIn("geolocation=()", heads["Permissions-Policy"])
                self.assertIn("includeSubDomains", heads["Strict-Transport-Security"])
                self.assertEqual(heads["Cache-Control"], "no-store")
                self.assertNotIn("Access-Control-Allow-Origin", fetch(path, origin + ".evil.org"))
            self.assertIn("script-src 'self'", fetch("/admin")["Content-Security-Policy"])
            self.assertEqual(fetch(ORDERS, method="OPTIONS")["Access-Control-Allow-Origin"], origin)

    def test_sec_03(self):
        import production
        secret = secrets.token_hex(24)
        heads = dict.fromkeys(("Authorization", "x-Ticket-token", "X-Agent-Token", "X-Sandbox-Signature", "Cookie", "Set-Cookie"), secret)
        with self.assertLogs(level="INFO") as logs:
            production.install_filters()
            for name, value in heads.items():
                logging.info("%s: %s", name, value)
            logging.info("%s %s ?token=%s&secret=%s&password=%s", self.main, self.key, secret, secret, secret)
            self.api("/healthz", headers=heads)
            self.api(ORDERS, headers=heads, expected=401)
            self.api("/search?token=" + secret, headers=heads, expected=400)
            with patch.object(self.merchant, "resolve_store", side_effect=RuntimeError(self.key + str(self.main) + secret)):
                result = self.api(ORDERS, headers=heads, expected=500)
        output = str(result) + str(logs.output)
        for value in (secret, self.key, str(self.main)):
            self.assertNotIn(value, output)
        self.assertIn("[REDACTED]", output)

    def test_probe_redaction(self):
        import production
        access, ticket = secrets.token_hex(16), secrets.token_hex(16)
        query = f"?access_token={access}&ticket_token={ticket}"
        masked = "?access_token=[REDACTED]&ticket_token=[REDACTED]"
        with self.assertLogs("uvicorn.access", "INFO") as requests, self.assertLogs("uvicorn", "ERROR") as errors:
            production.install_filters()
            self.assertEqual(self.api("/healthz" + query)["status"], "ok")
            self.assertEqual(self.api("/readyz" + query)["status"], "ready")
            self.api("/healthz?access%5Ftoken=" + access)
            with self.assertLogs(level="ERROR") as failures, patch.object(self.migration, "now", side_effect=RuntimeError(query)):
                result = self.api("/healthz" + query, expected=500, code="SERVICE_UNAVAILABLE")
            logging.getLogger("uvicorn.access").info('%s - "%s %s HTTP/%s" %d ' + query,
                                                     "local", "GET", "/?refresh_token=" + access, "1.1", 200)
            try:
                raise RuntimeError(ticket)
            except RuntimeError:
                logging.getLogger("uvicorn").exception("Request failed %s", query)
        output = "\n".join(requests.output + errors.output + failures.output) + str(result)
        self.assertNotIn(access, output)
        self.assertNotIn(ticket, output)
        self.assertIn("Request failed [REDACTED]", output)
        for path in ("/healthz", "/readyz"):
            self.assertIn("GET " + path + masked, output)
        self.assertIn("refresh_token=[REDACTED]", output)
        self.assertIn("Request failed " + masked, output)

    def configure_production(self):
        (self.root / 'media').mkdir(exist_ok=True)
        os.environ['RAG_MEDIA_DIR'] = str(self.root / 'media')
        from Crypto.PublicKey import RSA
        private = self.root / "credential"
        public = self.root / "platform"
        private.write_bytes(RSA.generate(2048).export_key(pkcs=8))
        public.write_bytes(RSA.generate(2048).public_key().export_key())
        os.environ.update(RAG_PAYMENT_PROVIDER="wechat_pay", RAG_PAYMENT_SANDBOX_ENABLED="0", WECHAT_MCH_ID=uuid4().hex,
                          WECHAT_APP_ID=uuid4().hex, WECHAT_API_V3_KEY=secrets.token_hex(16), WECHAT_PRIVATE_KEY_PATH=str(private),
                          WECHAT_CERT_SERIAL_NO=uuid4().hex, WECHAT_PLATFORM_CERT_SERIAL_NO=uuid4().hex,
                          WECHAT_PLATFORM_PUBLIC_KEY_PATH=str(public), WECHAT_NOTIFY_URL="https://notify.test/wechat")

    def test_production_origins(self):
        self.configure_production()
        valid = "https://admin.songyu.example:8443"
        invalid = ("http://admin.songyu.example", "HTTPS://admin.songyu.example", valid + "/", valid + "/path",
                   valid + "?a=1", valid + "#top", "https://user:pass@host", " https://host", "https://host ",
                   "https://ho st", "https://", "https://host:bad", "https://host:65536", "https://host:")
        with patch.dict(os.environ, RAG_ALLOWED_ORIGINS=valid):
            self.assertTrue(self.cli("preflight_check", "--env", "production", "--json")["ok"])
        for origin in invalid:
            with self.subTest(origin=origin), patch.dict(os.environ, RAG_ALLOWED_ORIGINS=origin):
                result = self.cli("preflight_check", "--env", "production", "--json", ok=False)
                self.assertEqual(result["errors"], ["RAG_ALLOWED_ORIGINS"])
        with patch.dict(os.environ, RAG_ENV="production", RAG_ALLOWED_ORIGINS=",".join((valid, *invalid))):
            status, reply = self.api("/readyz", expected=0)
            self.assertEqual((status, reply["checks"]["config"]), (503, "config_invalid"))
            for origin in (valid, *invalid, "https://host"):
                with urlopen(Request(self.base + "/healthz", headers={"Origin": origin}), timeout=5) as response:
                    self.assertEqual(response.headers.get("Access-Control-Allow-Origin"), valid if origin == valid else None)

    def test_sec_04(self):
        import app
        async def startup():
            async with app.lifespan(app.app):
                pass

        self.configure_production()
        def check(ok):
            return self.cli("preflight_check", "--env", "production", "--json", ok=ok)
        self.assertTrue(check(True)["ok"])
        with patch.dict(os.environ, RAG_ENV="production"):
            asyncio.run(startup())
            with patch.dict(os.environ, RAG_ALLOWED_ORIGINS="http://admin.example"), self.assertRaisesRegex(RuntimeError, "RAG_ALLOWED_ORIGINS"):
                asyncio.run(startup())
            with patch.dict(os.environ, RAG_PAYMENT_SANDBOX_ENABLED="1"), self.assertRaises(RuntimeError):
                asyncio.run(startup())
        for name, value in (("RAG_PAYMENT_SANDBOX_ENABLED", "1"), ("RAG_PAYMENT_WEBHOOK_SECRET", secrets.token_hex(5)),
                            ("RAG_ALLOWED_ORIGINS", "*"), ("RAG_PAYMENT_PROVIDER", "sandbox"), ("WECHAT_PRIVATE_KEY_PATH", "")):
            with patch.dict(os.environ, {name: value}):
                self.assertIn(name, check(False)["errors"])
        self.query("UPDATE store_meta SET value='2' WHERE key='schema_version'", path=self.branch_path)
        self.assertIn("store_db_invalid", check(False)["errors"])

    def test_perf_01(self):
        import app
        cache = app.StoreIndexCache()
        def search(_):
            return self.api("/search?q=AS-999")["results"]
        def version():
            return int(self.query("SELECT value FROM store_meta WHERE key='index_version'")[0]["value"])
        with patch.object(app, "index_cache", cache), patch.object(self.merchant, "settings", wraps=self.merchant.settings) as reads:
            for index in range(20):
                self.assertFalse(search(index))
            self.assertEqual(cache.stats, dict(rebuilds=1, hits=19, misses=1))
            before = version()
            self.merchant.save("articles", {"AS-999": dict(id="AS-999", title="new", text="policy", visibility="public")})
            self.assertEqual(version(), before + 1)
            with ThreadPoolExecutor(10) as pool:
                self.assertTrue(all(rows[0]["title"] == "new" for rows in pool.map(search, range(10))))
            self.assertEqual((cache.stats["rebuilds"], reads.call_count), (2, 2))
            before = version()
            self.product(name="更新商品")
            self.assertEqual(version(), before + 1)
            with patch.dict(os.environ, RAG_INDEX_CACHE_MAX_STORES="1"):
                search(0)
                self.assertFalse(self.api("/search?q=AS-999&store=" + self.sid)["results"])
                self.assertEqual(search(0)[0]["title"], "new")
                self.assertEqual(cache.stats["rebuilds"], 5)

    def test_perf_02(self):
        queries = (
            "products WHERE status='ACTIVE' ORDER BY updated_at DESC,code",
            "products WHERE status='ACTIVE' AND name>='a' AND name<'b' ORDER BY name",
            "orders WHERE store_id='default' AND customer_id='1' AND status='PAID' ORDER BY created_at DESC",
            "orders WHERE store_id='default' AND status='PAID' ORDER BY created_at DESC",
            "orders WHERE status='PENDING_PAYMENT' AND payment_deadline_at<'2030'",
            "orders WHERE status='SHIPPED' AND auto_confirm_deadline_at<'2030'",
            "after_sales WHERE store_id='default' AND customer_id='1' AND status='REJECTED' ORDER BY created_at DESC",
            "after_sales WHERE store_id='default' AND status='REJECTED' AND type='REFUND_ONLY' ORDER BY created_at DESC",
            "after_sales WHERE order_no='1' ORDER BY created_at DESC",
            "payment_transactions WHERE store_id='default' AND created_at>='2025' AND created_at<'2030' ORDER BY created_at DESC",
            "payment_transactions WHERE store_id='default' AND reconcile_status='EXCEPTION' AND exception_code='issue' ORDER BY created_at DESC",
            "refund_transactions WHERE store_id='default' AND status='SUCCEEDED' ORDER BY created_at DESC",
            "settings WHERE category='articles'",
        )
        with self.merchant.database() as db:
            db.executescript("""
                CREATE TEMP TABLE seed AS WITH RECURSIVE seq(num) AS (VALUES(1) UNION ALL SELECT num+1 FROM seq WHERE num<1200)
                    SELECT num,printf('2026-01-%02d',1+num%28) stamp FROM seq;
                INSERT INTO products(code,name,status,price_cents,created_at,updated_at)
                    SELECT num,'a'||num,CASE WHEN num%2 THEN 'ACTIVE' ELSE 'OFF_SHELF' END,100,stamp,stamp FROM seed;
                INSERT INTO orders(order_no,store_id,customer_id,client_request_id,request_payload_hash,status,subtotal_cents,
                    payable_cents,address_snapshot_json,payment_deadline_at,auto_confirm_deadline_at,created_at,updated_at)
                    SELECT num,'default',num%31,num,num,CASE num%5 WHEN 0 THEN 'PENDING_PAYMENT' WHEN 1 THEN 'SHIPPED'
                    WHEN 2 THEN 'PAID' ELSE 'COMPLETED' END,100,100,'{}',stamp,stamp,stamp,stamp FROM seed;
                INSERT INTO after_sales(after_sale_no,store_id,order_no,customer_id,type,status,refund_cents,reason_code,created_at,updated_at)
                    SELECT num,'default',num,num%31,CASE WHEN num%2 THEN 'REFUND_ONLY' ELSE 'RETURN_REFUND' END,
                    CASE WHEN num%3 THEN 'REJECTED' ELSE 'REFUNDED' END,100,'OTHER',stamp,stamp FROM seed;
                INSERT INTO payment_transactions(txn_id,store_id,order_no,provider_trade_no,callback_id,callback_nonce,callback_timestamp,
                    payload_hash,expected_cents,paid_cents,currency,status,reconcile_status,exception_code,raw_payload_json,created_at,updated_at)
                    SELECT num,'default',num,num,num,num,0,num,100,100,'CNY','SUCCEEDED',CASE WHEN num%3 THEN 'MATCHED'
                    ELSE 'EXCEPTION' END,CASE WHEN num%3 THEN NULL ELSE 'issue' END,'{}',stamp,stamp FROM seed;
                INSERT INTO refund_transactions(refund_id,store_id,order_no,payment_txn_id,trigger_source,idempotency_key,refund_cents,status,created_at,updated_at)
                    SELECT num,'default',num,num,'AFTER_SALE',num,100,CASE WHEN num%2 THEN 'SUCCEEDED' ELSE 'FAILED' END,stamp,stamp FROM seed;
                INSERT INTO settings SELECT CASE WHEN num%2 THEN 'articles' ELSE 'logistics' END,num,'{}' FROM seed;
                ANALYZE;
            """)
            self.assertEqual(len(self.migration.INDEXES), 13)
            for definition, query in zip(self.migration.INDEXES, queries, strict=True):
                plan = " ".join(row[3] for row in db.execute("EXPLAIN QUERY PLAN SELECT * FROM " + query + " LIMIT 20"))
                with self.subTest(query=query):
                    self.assertRegex(plan, rf"SEARCH {query.split()[0]} USING (COVERING )?INDEX {definition.split()[0]}\b")
                    self.assertNotRegex(plan, "SCAN |TEMP B-TREE")

    def test_prov_01(self):
        from providers.payment import payment_provider
        number = self.place()
        for name, field in (("wechat_pay", "WECHAT_MCH_ID"), ("alipay", "ALIPAY_APP_ID")):
            with patch.dict(os.environ, {"RAG_PAYMENT_PROVIDER": name, field: ""}):
                self.assertIn(field, payment_provider().validate_config("production"))
                self.intent(number, expected=503, code="PROVIDER_CONFIG_INVALID")
                self.api("/readyz", expected=503)
        with patch.dict(os.environ, RAG_PAYMENT_PROVIDER="invalid"):
            self.intent(number, expected=503, code="PROVIDER_CONFIG_INVALID")
        self.assertEqual(self.count("payment_intents"), 0)
        self.simulate(self.intent(number)["intent_id"])
        self.assertEqual(payment_provider().query_payment(None, number)["paid_cents"], 8900)

    def test_prov_02(self):
        from providers.logistics import ThirdPartyLogisticsProvider
        number = self.shipped()
        path = f"{ORDERS}/{number}/logistics"
        manual = self.api(path, token=self.a)
        self.assertEqual((manual["degraded"], manual["track_source"]), (False, "LOCAL"))
        self.assertTrue(manual["events"])
        for name, error in (("kuaidi100", TimeoutError()), ("cainiao", RuntimeError())):
            with patch.dict(os.environ, RAG_LOGISTICS_PROVIDER=name), patch.object(ThirdPartyLogisticsProvider, "fetch_tracks", side_effect=error):
                for reply in (self.order(number), self.api(path, token=self.a)):
                    self.assertEqual((reply["events"], reply["track_source"], reply["degraded"]),
                                     (manual["events"], "LOCAL_FALLBACK", True))

    def backup(self):
        return Path(self.cli("db_backup", "--output-dir", self.output, "--verify")["manifest"])

    def hashes(self):
        return {path.name: hashlib.sha256(path.read_bytes()).hexdigest() for path in self.root.glob("*.db")}

    def test_ops_01(self):
        self.api("/auth/register", dict(username="second_store", password=secrets.token_urlsafe(24), name="第二分店"), expected=201)
        stop = threading.Event()
        def writer():
            with closing(sqlite3.connect(self.main)) as db:
                db.execute("PRAGMA journal_mode=WAL")
                while not stop.wait(.01):
                    with db:
                        db.execute("INSERT INTO conversations(token) VALUES(?)", (uuid4().hex,))
        with ThreadPoolExecutor(1) as executor:
            task = executor.submit(writer)
            try:
                manifest = self.backup()
            finally:
                stop.set()
            task.result()
        files = json.loads(manifest.read_text())["files"]
        self.assertEqual(len(files), 4)
        self.assertGreater(files[0]["row_counts"]["conversations"], 0)
        self.cli("db_verify", "--manifest", manifest, "--json")
        target = manifest.parent / files[-1]["filename"]
        with target.open("r+b") as stream:
            stream.write(bytes([target.read_bytes()[0] ^ 1]))
        self.cli("db_verify", "--manifest", manifest, ok=False)
        self.cli("db_migrate", "--apply", "--backup-manifest", manifest, ok=False)
        self.cli("db_rollback", "--manifest", manifest, "--confirm-restore", ok=False)

    def test_ops_02(self):
        self.paid()
        for path in (self.main, self.branch_path):
            self.query("DROP INDEX idx_ptx_store_created", path=path)
            self.query("DROP TABLE store_meta", path=path)
            self.query("PRAGMA user_version=0", path=path)
        before = self.hashes()
        self.cli("db_migrate", "--dry-run")
        self.assertEqual(before, self.hashes())
        self.cli("db_migrate", "--apply", ok=False)
        first = self.cli("db_migrate", "--apply", "--backup-dir", self.output)
        def rows():
            result = {}
            for path in self.root.glob("*.db"):
                with closing(sqlite3.connect(path)) as db:
                    self.assertEqual(db.execute("PRAGMA user_version").fetchone()[0], 6)
                    result[path.name] = list(db.iterdump())
            return result
        baseline = rows()
        self.cli("db_migrate", "--apply", "--backup-manifest", first["manifest"])
        self.assertEqual(rows(), baseline)
        self.assertEqual(self.query("SELECT value FROM store_meta WHERE key='schema_version'"), [{"value": "6"}])

    def test_ops_03(self):
        manifest = self.backup()
        self.paid()
        self.query("UPDATE products SET stock_qty=1", path=self.branch_path)
        self.query("UPDATE tickets SET question='changed'", path=self.ticket_path)
        before = self.hashes()
        self.cli("db_rollback", "--manifest", manifest, "--dry-run")
        self.assertEqual(before, self.hashes())
        result = self.cli("db_rollback", "--manifest", manifest, "--confirm-restore")
        emergency = Path(result["emergency_manifest"])
        self.assertTrue(emergency.parent.name.startswith("pre-rollback-"))
        self.cli("db_verify", "--manifest", emergency)
        for path, role in ((self.main, "main"), (self.ticket_path, "tickets"), (self.branch_path, "store-" + self.sid)):
            self.assertEqual(path.read_bytes(), (manifest.parent / (role + ".db")).read_bytes())
            with closing(sqlite3.connect(path)) as db, closing(sqlite3.connect(manifest.parent / (role + ".db"))) as source:
                self.assertEqual(list(db.iterdump()), list(source.iterdump()))
                self.assertEqual(db.execute("PRAGMA integrity_check").fetchone()[0], "ok")
            self.assertFalse(any(Path(str(path) + suffix).exists() for suffix in ("-wal", "-shm")))


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as temp, patch.dict(os.environ, environment(Path(temp))):
        unittest.main(verbosity=2)
