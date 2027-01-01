from contextlib import ExitStack
from datetime import datetime, timedelta, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

import merchant
import migration
import payment_ownership
import production


def run(command, args):
    try:
        result = command(args)
    except payment_ownership.Conflict as exc:
        result = {"ok": False, "error": str(exc)}
    except (OSError, sqlite3.Error, KeyError, TypeError, ValueError, AttributeError, OverflowError) as exc:
        result = {"ok": False, "error": type(exc).__name__}
    print(json.dumps(result, ensure_ascii=False, indent=None if getattr(args, "json", False) else 2))
    raise SystemExit(0 if result["ok"] else 1)


def check(condition):
    if not condition:
        raise ValueError("invalid database or manifest")


def inspect_db(path, verify=False):
    with production.connect(path) as db:
        if verify:
            production.integrity(db)
        tables = {row[0] for row in db.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        counts = {name: db.execute(f"SELECT count(*) FROM {name}").fetchone()[0] for name in (
            "accounts", "sessions", "customers", "customer_addresses", "settings", "products", "orders", "order_items",
            "product_skus", "product_images", "cart_items", *migration.MALL_TABLES,
            "order_status_logs", "after_sales", "after_sale_logs", "payment_intents", "payment_transactions",
            "refund_transactions", "payment_ownership", "order_shipment_events", "tickets", "conversations", "messages") if name in tables}
        version = db.execute("PRAGMA user_version").fetchone()[0]
        if "store_meta" in tables:
            row = db.execute("SELECT value FROM store_meta WHERE key='schema_version'").fetchone()
            if row:
                version = int(row[0])
    return dict(schema_version=version, row_counts=counts)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def snapshot(source, destination):
    with production.connect(source) as src, production.connect(destination, "rwc") as dst:
        src.backup(dst, pages=256)
        dst.execute("PRAGMA journal_mode=DELETE")


def media_files(root, paths, check_references=True):
    stores = {'default': paths['main']} | {role[6:]: db for role, db in paths.items() if role.startswith('store-')}
    files = {}
    check(root.resolve() == root.absolute())
    for store, path in stores.items():
        folder = root / store
        check(folder.resolve() == folder.absolute())
        for image in sorted(folder.glob('*')):
            check(image.is_file() and image.resolve() == image.absolute()
                  and re.fullmatch(r'[a-zA-Z0-9_-]+\.(png|jpg|webp)', image.name))
            files[store + '/' + image.name] = digest(image)
        if not check_references:
            continue
        with production.connect(path) as db:
            for table in ('product_images', 'review_images'):
                if db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (table,)).fetchone():
                    for name, sha in db.execute(f'SELECT file_name,sha256 FROM {table}'):
                        check(files.get(store + '/' + name) == sha)
    return files


def verify(manifest, include_media=False, *, emergency=False):
    data = json.loads(manifest.read_text(encoding="utf-8"))
    check(data["service"] == "songyu-mall" and isinstance(data["files"], list))
    check(datetime.fromisoformat(data["created_at"]).utcoffset() == timedelta(0))
    paths = {}
    for entry in data["files"]:
        role = entry["role"]
        check(re.fullmatch(r"main|tickets|store-[a-zA-Z0-9_-]+", role) and role not in paths)
        check(entry["filename"] == role + ".db")
        path = manifest.parent / entry["filename"]
        check(path.is_file() and not path.is_symlink() and path.stat().st_size == entry["bytes"])
        check(digest(path) == entry["sha256"])
        check(not any(Path(str(path) + suffix).exists() for suffix in ("-wal", "-journal")))
        metadata = inspect_db(path, True)
        check(all(metadata[key] == entry[key] for key in metadata))
        if role != "main":
            check("tickets" in metadata["row_counts"])
        if role != "tickets":
            check({"settings", "products", "orders"}.issubset(metadata["row_counts"]))
        paths[role] = path
    check(paths.keys() == production.databases(paths["main"]).keys())
    check(data["schema_version"] == inspect_db(paths["main"])["schema_version"])
    if include_media or 'media_files' in data:
        media = manifest.parent / 'media'
        check(media.is_dir() and data['media_files'] == media_files(media, paths, check_references=not emergency))
        check({path.relative_to(media).as_posix() for path in media.rglob('*') if not path.is_dir()}
              == set(data['media_files']))
    return paths


def backup(output, tag="backup", verify_files=True, retention_days=None, include_media=False, emergency=False):
    check(output and re.fullmatch(r"[A-Za-z0-9_-]{1,64}", tag))
    check(retention_days is None or retention_days > 0)
    root = Path(output).resolve()
    if os.getenv("RAG_ENV") == "production":
        check(not root.is_relative_to(ROOT) and not root.is_relative_to(Path(tempfile.gettempdir()).resolve()))
    stamp = datetime.now(timezone.utc)
    folder = root / (tag + "-" + stamp.strftime("%Y%m%dT%H%M%S%fZ"))
    folder.mkdir(mode=0o700, parents=True)
    snapshot(merchant.account_path(), folder / "main.db")
    files = []
    for role, source in production.databases(folder / "main.db").items():
        path = folder / (role + ".db")
        if role != "main":
            snapshot(source, path)
        files.append(dict(role=role, filename=path.name, bytes=path.stat().st_size, sha256=digest(path), **inspect_db(path)))
    manifest = folder / "manifest.json"
    data = dict(service="songyu-mall", created_at=stamp.isoformat(), schema_version=files[0]["schema_version"], files=files)
    if include_media or os.getenv('RAG_MEDIA_DIR'):
        media = production.media_root()
        check(not root.is_relative_to(media))
        snapshots = {entry['role']: folder / entry['filename'] for entry in files}
        data['media_files'] = media_files(media, snapshots, check_references=not emergency)
        (folder / 'media').mkdir()
        for name, sha in data['media_files'].items():
            destination = folder / 'media' / name
            destination.parent.mkdir(exist_ok=True)
            shutil.copyfile(media / name, destination)
            check(digest(destination) == sha)
    manifest.write_text(json.dumps(data, indent=2), encoding="utf-8")
    if verify_files or retention_days:
        verify(manifest, emergency=emergency)
    if retention_days:
        for old in root.glob("*/manifest.json"):
            if old == manifest or old.parent.is_symlink() or old.parent.resolve().parent != root:
                continue
            if not re.fullmatch(r"[A-Za-z0-9_-]+-\d{8}T\d{12}Z", old.parent.name):
                continue
            try:
                paths = verify(old)
                previous = json.loads(old.read_text(encoding='utf-8'))
                created = datetime.fromisoformat(previous['created_at'])
                expected = {*paths.values(), old}
                if 'media_files' in previous:
                    expected.add(old.parent / 'media')
                if created < stamp - timedelta(days=retention_days) and set(old.parent.iterdir()) == expected:
                    shutil.rmtree(old.parent)
            except (OSError, ValueError, sqlite3.Error, KeyError, TypeError):
                continue
    return manifest


def migrate(paths):
    changes, connections = {}, {}
    with ExitStack() as stack:
        for role, path in paths.items():
            before = inspect_db(path, True)
            check(before["schema_version"] <= migration.SCHEMA_VERSION)
            db = stack.enter_context(production.connect(path, "rw"))
            connections[role] = stack.enter_context(db)
            db.execute("PRAGMA foreign_keys=ON")
            db.execute("BEGIN IMMEDIATE")
            check(db.execute("PRAGMA user_version").fetchone()[0] <= migration.SCHEMA_VERSION)
            if role != "tickets":
                if "payment_transactions" in before["row_counts"]:
                    migration.upgrade_store(db)
                else:
                    db.row_factory = sqlite3.Row
                    migration.store_schema(db, "" if role == "main" else role.removeprefix("store-"))
                    db.row_factory = None
                check(db.execute("SELECT value FROM store_meta WHERE key='schema_version'").fetchone()
                      == (str(migration.SCHEMA_VERSION),))
            else:
                db.execute("SELECT messages_json FROM tickets LIMIT 0")
                db.execute(f"PRAGMA user_version={migration.SCHEMA_VERSION}")
            production.integrity(db)
            for name, count in before["row_counts"].items():
                actual = db.execute(f"SELECT count(*) FROM {name}").fetchone()[0]
                check(actual >= count if name == 'product_skus' else actual == count)
            check(db.execute("PRAGMA user_version").fetchone()[0] == migration.SCHEMA_VERSION)
            changes[role] = dict(before=before["schema_version"], after=migration.SCHEMA_VERSION,
                                 row_counts=before["row_counts"])
            if role != 'tickets':
                created = sorted(set(migration.MALL_TABLES) - before['row_counts'].keys())
                changes[role]['mall'] = dict(created=created, backfilled=sum(
                    db.execute(f'SELECT count(*) FROM {table}').fetchone()[0] for table in created))
                count = db.execute('SELECT count(*) FROM product_skus').fetchone()[0]
                changes[role]['catalog'] = dict(created='product_skus' not in before['row_counts'],
                                                backfilled=count - before['row_counts'].get('product_skus', 0))
        branches = ((role.removeprefix("store-"), db) for role, db in connections.items() if role.startswith("store-"))
        main = connections["main"]
        changes["main"]["payment_ownership"] = payment_ownership.reconcile(main, branches, upgrade=True)
        changes["main"]["row_counts"]["payment_ownership"] = main.execute("SELECT count(*) FROM payment_ownership").fetchone()[0]
    return changes
