from contextlib import closing
import logging
import os
import re
import sqlite3
import tempfile
from pathlib import Path
from urllib.parse import urlsplit

from fastapi import HTTPException
from fastapi.responses import JSONResponse

import merchant
import migration
import payment_ownership
import tickets
from providers.logistics import logistics_provider
from providers.payment import PROVIDERS, enabled_providers, weak
from providers.gateway import placeholder


PROBES = ("/healthz", "/readyz")
HEADER = re.compile(r"(?i)(\b(?:authorization|x-ticket-token|x-agent-token|x-sandbox-signature|(?:set-)?cookie)\b['\"]?\s*[:=,]\s*)[^\r\n]+")
QUERY = re.compile(r"(?i)(\b(?:[a-z0-9_]*token|password|secret)=)[^&\s]+")
DB_PATH = re.compile(r"(?i)(?:[a-z]:[\\/]|/)[^\r\n'\"]*?\.(?:db|sqlite3?)(?=\b)")


def redact(text):
    text = QUERY.sub(r"\1[REDACTED]", HEADER.sub(r"\1[REDACTED]", text))
    for key, value in os.environ.items():
        if (value and key.startswith(("RAG_", "WECHAT_", "ALIPAY_", "KUAIDI100_"))
                and key.endswith(("SECRET", "TOKEN", "KEY", "PASSWORD", "_PATH", "_DB", "CUSTOMER"))):
            text = text.replace(value, "[REDACTED]")
    return DB_PATH.sub("[REDACTED]", text)


class RedactFilter(logging.Filter):
    def filter(self, record):
        if record.name == "uvicorn.access" and isinstance(record.args, tuple) and len(record.args) == 5:
            record.msg = redact(str(record.msg))
            record.args = tuple(redact(arg) if isinstance(arg, str) else arg for arg in record.args)
        else:
            record.msg, record.args = redact(record.getMessage()), ()
        record.exc_info = record.exc_text = record.stack_info = None
        return True


def install_filters():
    for name in (None, "uvicorn", "uvicorn.access", "uvicorn.error", "app", "httpx", "payments", "merchant"):
        logger = logging.getLogger(name)
        for target in (logger, *logger.handlers):
            if not any(isinstance(item, RedactFilter) for item in target.filters):
                target.addFilter(RedactFilter())


def valid_origin(value, require_https):
    if require_https and not value.startswith("https://"):
        return False
    if re.search(r"[\s\x00-\x1f\x7f?#]", value):
        return False
    try:
        origin = urlsplit(value)
        return (origin.scheme in ("http", "https") and bool(origin.hostname) and origin.port != 0
                and origin.username is None and origin.password is None and not origin.path
                and re.fullmatch(r"(?:(?:[\w-]+\.)*[\w-]+\.?|\[[0-9a-fA-F:.]+\])(?::\d+)?", origin.netloc, re.ASCII) is not None)
    except ValueError:
        return False


def origins():
    production = os.getenv("RAG_ENV") == "production"
    values = os.getenv("RAG_ALLOWED_ORIGINS", "").split(",")
    if not production:
        values = map(str.strip, values)
    return {value for value in values if valid_origin(value, production)}


def in_repository(path):
    return any((parent / '.git').exists() for parent in (path, *path.parents))


def media_root():
    path = Path(os.getenv('RAG_MEDIA_DIR') or merchant.account_path().parent / 'media').resolve()
    if in_repository(path):
        raise ValueError('RAG_MEDIA_DIR')
    return path


def media_limit():
    return int(os.getenv('RAG_MEDIA_MAX_BYTES', '5242880'))


def review_window():
    return int(os.getenv('RAG_REVIEW_WINDOW_DAYS', '30'))


def review_limit():
    return int(os.getenv('RAG_REVIEW_MAX_IMAGES', '3'))


def sync_limit():
    return int(os.getenv('RAG_PAYMENT_SYNC_MAX_INTENTS', '5'))


def config_errors(mode):
    errors = []
    if mode not in ("development", "staging", "production"):
        errors.append("RAG_ENV")
    key = os.getenv("RAG_PAYMENT_WEBHOOK_SECRET", "")
    if not key.strip() or (mode == "production" and (weak(key) or placeholder(key))):
        errors.append("RAG_PAYMENT_WEBHOOK_SECRET")
    if mode == "production":
        if os.getenv("RAG_PAYMENT_SANDBOX_ENABLED", "0") != "0":
            errors.append("RAG_PAYMENT_SANDBOX_ENABLED")
        allowed = os.getenv("RAG_ALLOWED_ORIGINS", "")
        if allowed and (placeholder(allowed) or not all(valid_origin(value, True) for value in allowed.split(","))):
            errors.append("RAG_ALLOWED_ORIGINS")
        if os.getenv("RAG_AGENT_TOKEN") and (weak(os.environ["RAG_AGENT_TOKEN"]) or placeholder(os.environ["RAG_AGENT_TOKEN"])):
            errors.append("RAG_AGENT_TOKEN")
    for name, default in (("RAG_INDEX_CACHE_MAX_STORES", "64"), ("RAG_PAYMENT_SIGN_WINDOW_SECONDS", "300")):
        try:
            if int(os.getenv(name, default)) < 1:
                errors.append(name)
        except ValueError:
            errors.append(name)
    if os.getenv('RAG_COUPON_RETURN_ON_REFUND', '0') not in ('0', '1'):
        errors.append('RAG_COUPON_RETURN_ON_REFUND')
    for name, setting, low, high in [('RAG_REVIEW_WINDOW_DAYS', review_window, 0, float('inf')),
                                     ('RAG_REVIEW_MAX_IMAGES', review_limit, 1, 5),
                                     ('RAG_MEDIA_MAX_BYTES', media_limit, 65536, 10485760),
                                     ('RAG_PAYMENT_SYNC_MAX_INTENTS', sync_limit, 1, 10)]:
        try:
            if not low <= setting() <= high:
                errors.append(name)
        except ValueError:
            errors.append(name)
    return errors


def provider_errors(mode):
    errors = []
    for name in enabled_providers():
        if name not in PROVIDERS or (mode == "production" and name == "sandbox"):
            errors.append("RAG_PAYMENT_ENABLED_PROVIDERS" if os.getenv("RAG_PAYMENT_ENABLED_PROVIDERS") else "RAG_PAYMENT_PROVIDER")
        else:
            errors.extend(PROVIDERS[name]().validate_config(mode))
    try:
        errors.extend(logistics_provider().validate_config(mode))
    except (HTTPException, ValueError, OSError):
        errors.append("RAG_LOGISTICS_PROVIDER")
    return errors


def connect(path, mode="ro"):
    return closing(sqlite3.connect(path.resolve().as_uri() + "?mode=" + mode, uri=True, timeout=2))


def databases(main=None):
    main = main or merchant.account_path()
    paths = {"main": main, "tickets": tickets._db_path()}
    with connect(main) as db:
        for (sid,) in db.execute("SELECT store_id FROM accounts WHERE store_id<>''"):
            if not re.fullmatch(r"[a-zA-Z0-9_-]+", sid):
                raise ValueError("store_id")
            paths["store-" + sid] = merchant.Store(sid).db_path
    if len({path.resolve() for path in paths.values()}) != len(paths):
        raise ValueError("database layout")
    return paths


def integrity(db):
    if db.execute("PRAGMA integrity_check").fetchall() != [("ok",)] or db.execute("PRAGMA foreign_key_check").fetchone():
        raise ValueError("integrity")


def preflight(mode):
    errors = config_errors(mode) + provider_errors(mode)
    if mode == 'production':
        try:
            path = media_root()
            if not os.getenv('RAG_MEDIA_DIR') or not path.is_dir() or not os.access(path, os.R_OK | os.W_OK):
                raise ValueError('RAG_MEDIA_DIR')
            with tempfile.TemporaryFile(dir=path):
                pass
        except (OSError, ValueError):
            errors.append('RAG_MEDIA_DIR')
    try:
        paths = databases()
    except (OSError, ValueError, sqlite3.Error):
        return errors + ["main_db_unavailable"]
    for role, path in paths.items():
        try:
            with connect(path, "rw") as db:
                db.execute("BEGIN IMMEDIATE")
                integrity(db)
                if db.execute("PRAGMA user_version").fetchone()[0] != migration.SCHEMA_VERSION:
                    raise ValueError("schema")
                if role != "tickets":
                    if db.execute("SELECT value FROM store_meta WHERE key='schema_version'").fetchone() != (str(migration.SCHEMA_VERSION),):
                        raise ValueError("schema")
                    indexes = {row[0] for row in db.execute("SELECT name FROM sqlite_master WHERE type='index'")}
                    if any(definition.split()[0] not in indexes for definition in migration.INDEXES):
                        raise ValueError("indexes")
                    row = db.execute("SELECT value FROM store_meta WHERE key='index_version'").fetchone()
                    if not row or int(row[0]) < 1:
                        raise ValueError("index_version")
                    db.execute("SELECT payment_exception_flag FROM orders LIMIT 0")
                    db.execute("SELECT payment_txn_id FROM refund_transactions LIMIT 0")
                    db.execute("SELECT provider_channel,provider_out_trade_no FROM payment_intents LIMIT 0")
                    payment_ownership.intent_index(db)
                    migration.check_catalog(db)
                    migration.check_mall(db)
                    if role == "main":
                        payment_ownership.reconcile(db, payment_ownership.branches(paths))
                if role != "main":
                    db.execute("SELECT messages_json FROM tickets LIMIT 0")
        except payment_ownership.Conflict as exc:
            errors.extend([role.split("-")[0] + "_db_invalid", str(exc)])
        except (OSError, ValueError, sqlite3.Error):
            errors.append(role.split("-")[0] + "_db_invalid")
    return errors


def readiness():
    mode = os.getenv("RAG_ENV", "development")
    checks = {}
    for name, path in (("main_db", merchant.account_path()), ("tickets_db", tickets._db_path())):
        try:
            with connect(path) as db:
                db.execute("SELECT 1").fetchone()
                db.execute("PRAGMA schema_version").fetchone()
            checks[name] = "ok"
        except (OSError, ValueError, sqlite3.Error):
            checks[name] = "db_unavailable"
    invalid = config_errors(mode) or os.getenv("RAG_MAINTENANCE_MODE") == "1"
    checks["config"] = "config_invalid" if invalid else "ok"
    checks["provider"] = "config_invalid" if provider_errors(mode) else "ok"
    ready = all(value == "ok" for value in checks.values())
    return JSONResponse(dict(status="ready" if ready else "not_ready", checks=checks), status_code=200 if ready else 503)


def unavailable(status=503):
    return JSONResponse({"error": {"code": "SERVICE_UNAVAILABLE", "message": "服务暂不可用，请稍后再试", "details": {}}},
                        status_code=status)


async def secure_response(request, call_next):
    path = request.url.path
    origin = request.headers.get("origin")
    allowed = origin in origins()
    preflight_request = request.method == "OPTIONS" and "access-control-request-method" in request.headers
    if os.getenv("RAG_ENV") == "production" and (path.rstrip("/") == "/api/v1/payments/sandbox/webhook"
            or re.fullmatch(r"/api/v1/sandbox/payments/[^/]+/simulate/?", path)):
        response = JSONResponse({"error": {"code": "PAYMENT_SANDBOX_DISABLED", "message": "沙箱支付未启用", "details": {}}}, 403)
    elif path not in PROBES and os.getenv("RAG_MAINTENANCE_MODE") == "1":
        response = unavailable()
    elif preflight_request:
        response = JSONResponse({}, status_code=200 if allowed else 403)
        if allowed:
            response.headers["Access-Control-Allow-Methods"] = "GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS"
            response.headers["Access-Control-Allow-Headers"] = "Authorization, Content-Type, X-Agent-Token, X-Ticket-Token, X-Sandbox-Signature, X-Sandbox-Timestamp, X-Sandbox-Nonce"
    else:
        try:
            response = await call_next(request)
        except Exception:
            logging.error("Request failed [REDACTED]")
            response = unavailable(500)
    if allowed:
        response.headers["Access-Control-Allow-Origin"] = origin
        response.headers.add_vary_header("Origin")
    response.headers.update({"X-Content-Type-Options": "nosniff", "X-Frame-Options": "DENY",
                             "Referrer-Policy": "no-referrer",
                             "Permissions-Policy": "camera=(), microphone=(), geolocation=()"})
    if not path.startswith("/static/") and not (response.status_code == 200 and re.fullmatch(
            r'/api/v1/stores/[A-Za-z0-9_-]+/media/[a-f0-9]{32}\.(png|jpg|webp)', path)):
        response.headers["Cache-Control"] = "no-store"
    if os.getenv("RAG_HSTS_ENABLED") == "1" or os.getenv("RAG_ENV") == "production":
        response.headers["Strict-Transport-Security"] = "max-age=31536000; includeSubDomains"
    if path in ("/admin", "/static/admin.html"):
        response.headers["Content-Security-Policy"] = ("default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
                                                       "img-src 'self' https:; connect-src 'self'; form-action 'self'; "
                                                       "base-uri 'none'; frame-ancestors 'none'")
    return response
