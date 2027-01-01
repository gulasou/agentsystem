"""SQLite schema and one-way import of the pre-account demo catalog and orders."""
from datetime import datetime, timezone
from decimal import Decimal
import json
import re

import merchant
import payment_ownership
import shop
import tickets


def now():
    return datetime.now(timezone.utc).isoformat()


def schema_statements(db, script):
    for statement in script.split(";"):
        if statement.strip():
            db.execute(statement)


def main_schema(db):
    schema_statements(db, """
        CREATE TABLE IF NOT EXISTS customers (
            id TEXT PRIMARY KEY, phone TEXT NOT NULL UNIQUE, nickname TEXT NOT NULL,
            password_hash TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'ACTIVE'
                CHECK(status IN ('ACTIVE','DISABLED')), created_at TEXT NOT NULL, updated_at TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS customer_sessions (
            id TEXT PRIMARY KEY, customer_id TEXT NOT NULL REFERENCES customers(id),
            token_hash TEXT NOT NULL UNIQUE, device_label TEXT, expires_at TEXT NOT NULL,
            revoked_at TEXT, created_at TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS customer_addresses (
            id TEXT PRIMARY KEY, customer_id TEXT NOT NULL REFERENCES customers(id),
            recipient_name TEXT NOT NULL, recipient_phone TEXT NOT NULL, province TEXT NOT NULL,
            city TEXT NOT NULL, district TEXT NOT NULL, detail_address TEXT NOT NULL,
            is_default INTEGER NOT NULL DEFAULT 0 CHECK(is_default IN (0,1)),
            is_deleted INTEGER NOT NULL DEFAULT 0 CHECK(is_deleted IN (0,1)),
            created_at TEXT NOT NULL, updated_at TEXT NOT NULL
        );
        CREATE INDEX IF NOT EXISTS idx_addr_customer ON customer_addresses(customer_id,is_deleted);
        CREATE UNIQUE INDEX IF NOT EXISTS one_default ON customer_addresses(customer_id)
            WHERE is_default=1 AND is_deleted=0;
        CREATE TABLE IF NOT EXISTS device_claim_logs (
            id TEXT PRIMARY KEY, customer_id TEXT NOT NULL REFERENCES customers(id), store_id TEXT NOT NULL,
            legacy_device_hash TEXT NOT NULL, claimed_order_count INTEGER NOT NULL, created_at TEXT NOT NULL
        );
    """)
    columns = {row["name"] for row in db.execute("PRAGMA table_info(sessions)")}
    if "digest" in columns:
        db.execute("ALTER TABLE sessions RENAME COLUMN digest TO token_hash")
    if "revoked_at" not in columns:
        db.execute("ALTER TABLE sessions ADD COLUMN revoked_at TEXT")
    merchant.bootstrap(db)


def store_schema(db, store_id):
    schema_statements(db, """
        CREATE TABLE IF NOT EXISTS products (
            code TEXT PRIMARY KEY, name TEXT NOT NULL, summary TEXT NOT NULL DEFAULT '',
            unit_spec TEXT NOT NULL DEFAULT '',
            price_cents INTEGER NOT NULL CHECK(typeof(price_cents)='integer' AND price_cents>=0),
            stock_qty INTEGER NOT NULL DEFAULT 0 CHECK(typeof(stock_qty)='integer' AND stock_qty>=0),
            status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK(status IN ('ACTIVE','OFF_SHELF')),
            primary_image_url TEXT NOT NULL DEFAULT '', gallery_urls_json TEXT NOT NULL DEFAULT '[]'
                CHECK(json_type(gallery_urls_json)='array' AND json_array_length(gallery_urls_json)<=9),
            version INTEGER NOT NULL DEFAULT 1, created_at TEXT NOT NULL, updated_at TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS orders (
            order_no TEXT PRIMARY KEY, store_id TEXT NOT NULL, customer_id TEXT, legacy_device_hash TEXT,
            client_request_id TEXT NOT NULL, request_payload_hash TEXT NOT NULL,
            status TEXT NOT NULL CHECK(status IN ('PENDING_PAYMENT','CANCELED','PAID','SHIPPED',
                'COMPLETED','AFTER_SALE_OPEN','REFUNDED')),
            currency TEXT NOT NULL DEFAULT 'CNY', subtotal_cents INTEGER NOT NULL CHECK(subtotal_cents>=0),
            shipping_cents INTEGER NOT NULL DEFAULT 0 CHECK(shipping_cents>=0),
            payable_cents INTEGER NOT NULL CHECK(payable_cents>=0), address_snapshot_json TEXT NOT NULL,
            logistics_company TEXT, logistics_no TEXT, logistics_status TEXT
                CHECK(logistics_status IN ('PENDING_SHIP','IN_TRANSIT','DELIVERED')),
            payment_deadline_at TEXT NOT NULL, canceled_reason TEXT, paid_at TEXT, shipped_at TEXT,
            completed_at TEXT, canceled_at TEXT, created_at TEXT NOT NULL, updated_at TEXT NOT NULL,
            legacy_status TEXT, logistics_events_json TEXT NOT NULL DEFAULT '[]',
            UNIQUE(store_id,customer_id,client_request_id)
        );
        CREATE INDEX IF NOT EXISTS idx_orders_customer_created ON orders(store_id,customer_id,created_at DESC);
        CREATE INDEX IF NOT EXISTS idx_orders_legacy_claim ON orders(store_id,legacy_device_hash,customer_id);
        CREATE TABLE IF NOT EXISTS order_items (
            id INTEGER PRIMARY KEY AUTOINCREMENT, order_no TEXT NOT NULL REFERENCES orders(order_no),
            product_code TEXT NOT NULL, product_name_snapshot TEXT NOT NULL,
            product_image_snapshot TEXT NOT NULL DEFAULT '', unit_price_cents_snapshot INTEGER NOT NULL
                CHECK(unit_price_cents_snapshot>=0), qty INTEGER NOT NULL CHECK(qty>0),
            line_total_cents INTEGER NOT NULL CHECK(line_total_cents=unit_price_cents_snapshot*qty)
        );
        CREATE INDEX IF NOT EXISTS idx_order_items_order ON order_items(order_no);
        CREATE TABLE IF NOT EXISTS order_status_logs (
            id INTEGER PRIMARY KEY AUTOINCREMENT, order_no TEXT NOT NULL REFERENCES orders(order_no),
            from_status TEXT, to_status TEXT NOT NULL, operator_type TEXT NOT NULL
                CHECK(operator_type IN ('CUSTOMER','MERCHANT','SYSTEM')),
            operator_id TEXT NOT NULL, reason TEXT, created_at TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS payment_intents (
            intent_id TEXT PRIMARY KEY, store_id TEXT NOT NULL, order_no TEXT NOT NULL REFERENCES orders(order_no),
            customer_id TEXT NOT NULL, client_request_id TEXT NOT NULL, provider TEXT NOT NULL DEFAULT 'SANDBOX',
            amount_cents INTEGER NOT NULL CHECK(amount_cents>=0), currency TEXT NOT NULL DEFAULT 'CNY',
            status TEXT NOT NULL, expires_at TEXT NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL,
            UNIQUE(store_id,customer_id,client_request_id)
        );
        CREATE INDEX IF NOT EXISTS idx_pi_order ON payment_intents(order_no,status);
        CREATE TABLE IF NOT EXISTS payment_transactions (
            txn_id TEXT PRIMARY KEY, store_id TEXT NOT NULL, order_no TEXT NOT NULL REFERENCES orders(order_no),
            intent_id TEXT REFERENCES payment_intents(intent_id), provider TEXT NOT NULL DEFAULT 'SANDBOX',
            provider_trade_no TEXT NOT NULL UNIQUE, callback_id TEXT NOT NULL UNIQUE, callback_nonce TEXT NOT NULL,
            callback_timestamp INTEGER NOT NULL, payload_hash TEXT NOT NULL, expected_cents INTEGER NOT NULL,
            paid_cents INTEGER NOT NULL CHECK(paid_cents>=0), currency TEXT NOT NULL, status TEXT NOT NULL,
            reconcile_status TEXT NOT NULL, exception_code TEXT, raw_payload_json TEXT NOT NULL,
            paid_at TEXT, created_at TEXT NOT NULL, updated_at TEXT NOT NULL
        );
        CREATE INDEX IF NOT EXISTS idx_ptx_order ON payment_transactions(order_no,status);
        CREATE INDEX IF NOT EXISTS idx_ptx_reconcile ON payment_transactions(reconcile_status,created_at DESC);
        CREATE UNIQUE INDEX IF NOT EXISTS one_order_payment ON payment_transactions(order_no) WHERE status='SUCCEEDED';
        CREATE TABLE IF NOT EXISTS order_shipment_events (
            id INTEGER PRIMARY KEY AUTOINCREMENT, order_no TEXT NOT NULL REFERENCES orders(order_no),
            logistics_company TEXT NOT NULL, logistics_no TEXT NOT NULL, event_status TEXT NOT NULL,
            description TEXT NOT NULL, operator_type TEXT NOT NULL, operator_id TEXT NOT NULL,
            occurred_at TEXT NOT NULL, created_at TEXT NOT NULL
        );
        CREATE INDEX IF NOT EXISTS idx_ship_events_order ON order_shipment_events(order_no,occurred_at DESC);
        CREATE TABLE IF NOT EXISTS after_sales (
            after_sale_no TEXT PRIMARY KEY, store_id TEXT NOT NULL, order_no TEXT NOT NULL REFERENCES orders(order_no),
            customer_id TEXT NOT NULL, type TEXT NOT NULL, status TEXT NOT NULL,
            refund_cents INTEGER NOT NULL CHECK(refund_cents>0), reason_code TEXT NOT NULL,
            reason_text TEXT NOT NULL DEFAULT '', evidence_urls_json TEXT NOT NULL DEFAULT '[]',
            merchant_reject_reason TEXT, return_address_json TEXT, return_logistics_company TEXT,
            return_logistics_no TEXT, return_shipped_at TEXT, return_received_at TEXT, refunded_at TEXT,
            created_at TEXT NOT NULL, updated_at TEXT NOT NULL
        );
        CREATE UNIQUE INDEX IF NOT EXISTS idx_after_sales_one_active ON after_sales(order_no)
            WHERE status IN ('REQUESTED','AWAITING_RETURN_SHIPMENT','RETURN_IN_TRANSIT',
                             'RETURN_RECEIVED','REFUNDING','REFUND_FAILED');
        CREATE TABLE IF NOT EXISTS after_sale_logs (
            id INTEGER PRIMARY KEY AUTOINCREMENT, after_sale_no TEXT NOT NULL REFERENCES after_sales(after_sale_no),
            from_status TEXT, to_status TEXT NOT NULL, operator_type TEXT NOT NULL, operator_id TEXT NOT NULL,
            note TEXT, created_at TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS refund_transactions (
            refund_id TEXT PRIMARY KEY, store_id TEXT NOT NULL, order_no TEXT NOT NULL REFERENCES orders(order_no),
            after_sale_no TEXT REFERENCES after_sales(after_sale_no),
            payment_txn_id TEXT NOT NULL REFERENCES payment_transactions(txn_id),
            trigger_source TEXT NOT NULL, idempotency_key TEXT NOT NULL UNIQUE, provider_refund_no TEXT UNIQUE,
            refund_cents INTEGER NOT NULL CHECK(refund_cents>0), currency TEXT NOT NULL DEFAULT 'CNY',
            status TEXT NOT NULL, failure_reason TEXT, attempt_count INTEGER NOT NULL DEFAULT 1,
            refunded_at TEXT, created_at TEXT NOT NULL, updated_at TEXT NOT NULL
        );
        CREATE INDEX IF NOT EXISTS idx_rtx_order ON refund_transactions(order_no,status);
        CREATE INDEX IF NOT EXISTS idx_rtx_payment ON refund_transactions(payment_txn_id,status);
    """)
    columns = {r["name"] for r in db.execute("PRAGMA table_info(orders)")}
    for name, definition in {
        "paid_amount_cents": "INTEGER NOT NULL DEFAULT 0 CHECK(paid_amount_cents>=0)",
        "refunded_amount_cents": "INTEGER NOT NULL DEFAULT 0 CHECK(refunded_amount_cents>=0)",
        "auto_confirm_deadline_at": "TEXT", "after_sale_deadline_at": "TEXT",
        "refunded_at": "TEXT", "pre_after_sale_status": "TEXT",
        "inventory_restored": "INTEGER NOT NULL DEFAULT 0", "payment_exception_flag": "INTEGER NOT NULL DEFAULT 0",
    }.items():
        if name not in columns:
            db.execute(f"ALTER TABLE orders ADD COLUMN {name} {definition}")
    if "inventory_restored" not in columns:
        db.execute("""UPDATE orders SET inventory_restored=1 WHERE status='CANCELED'
                      AND canceled_reason IS NOT 'LEGACY_DEMO'""")
    catalog = {} if store_id else shop.BASE_PRODUCTS.copy()
    for row in db.execute("SELECT * FROM settings WHERE category IN ('product','products') ORDER BY category"):
        catalog[row["code"]] = json.loads(row["data"])
    for code, item in catalog.items():
        if not db.execute("SELECT 1 FROM products WHERE code=?", (code,)).fetchone():
            insert_product(db, code, item, store_id)
    for row in db.execute("""SELECT code,data FROM settings WHERE category IN ('order','orders')
                             AND NOT EXISTS (SELECT 1 FROM orders WHERE order_no=settings.code)"""):
        order = json.loads(row["data"])
        device = order.get("legacy_device_hash") or order.get("customer", "")
        if re.fullmatch("[0-9a-f]{64}", device):
            import_order(db, store_id or "default", row["code"], order, device)
    upgrade_store(db)


INDEXES = (
    "idx_products_status_updated ON products(status, updated_at DESC, code)",
    "idx_products_status_name ON products(status, name)",
    "idx_orders_store_cust_status_created ON orders(store_id, customer_id, status, created_at DESC)",
    "idx_orders_store_status_created ON orders(store_id, status, created_at DESC)",
    "idx_orders_pending_deadline ON orders(status, payment_deadline_at) WHERE status = 'PENDING_PAYMENT'",
    "idx_orders_shipped_autoconfirm ON orders(status, auto_confirm_deadline_at) WHERE status = 'SHIPPED'",
    "idx_after_sales_cust_status_created ON after_sales(store_id, customer_id, status, created_at DESC)",
    "idx_after_sales_store_status_type_created ON after_sales(store_id, status, type, created_at DESC)",
    "idx_after_sales_order_created ON after_sales(order_no, created_at DESC)",
    "idx_ptx_store_created ON payment_transactions(store_id, created_at DESC)",
    "idx_ptx_store_recon_created ON payment_transactions(store_id, reconcile_status, exception_code, created_at DESC)",
    "idx_rtx_store_status_created ON refund_transactions(store_id, status, created_at DESC)",
    "idx_settings_category ON settings(category)",
)


SCHEMA_VERSION = 6

CATALOG_INDEXES = (
    "INDEX idx_products_status_cat_price ON products(status,category,price_cents ASC,code ASC)",
    "INDEX idx_products_status_cat_sales ON products(status,category,sold_count DESC,updated_at DESC,code ASC)",
    "INDEX idx_products_status_created ON products(status,created_at DESC,code ASC)",
    "INDEX idx_pimg_product_sort ON product_images(product_code,is_primary DESC,sort_order ASC,id ASC)",
    "UNIQUE INDEX idx_pimg_primary_unique ON product_images(product_code) WHERE is_primary=1",
    "INDEX idx_psku_product_status_sort ON product_skus(product_code,status,sort_order ASC,sku_id ASC)",
    "UNIQUE INDEX idx_psku_default_unique ON product_skus(product_code) WHERE is_default=1",
    "INDEX idx_cart_store_cust_updated ON cart_items(store_id,customer_id,updated_at DESC)",
)


MALL_INDEXES = (
    "INDEX idx_ctpl_store_status_created ON coupon_templates(store_id,status,created_at DESC)",
    "INDEX idx_ucpn_store_cust_status_until ON user_coupons(store_id,customer_id,status,valid_until ASC)",
    "INDEX idx_ucpn_store_cust_tpl ON user_coupons(store_id,customer_id,template_id)",
    "INDEX idx_ucpn_used_order ON user_coupons(used_order_no) WHERE used_order_no != ''",
    "INDEX idx_fav_store_cust_created ON customer_favorites(store_id,customer_id,created_at DESC)",
    "INDEX idx_rev_store_prod_status_created ON product_reviews(store_id,product_code,status,created_at DESC)",
    "INDEX idx_rev_store_cust_created ON product_reviews(store_id,customer_id,created_at DESC)",
    "INDEX idx_rimg_review_sort ON review_images(review_id,sort_order ASC,id ASC)",
)

MALL_TABLES = ('coupon_templates', 'user_coupons', 'customer_favorites', 'product_reviews', 'review_images', 'cart_merge_logs')
COUPON_COLUMNS = {
    'user_coupon_id': "TEXT NOT NULL DEFAULT ''",
    'coupon_template_id': "TEXT NOT NULL DEFAULT ''",
    'coupon_name_snapshot': "TEXT NOT NULL DEFAULT ''",
    'coupon_discount_cents': "INTEGER NOT NULL DEFAULT 0 CHECK(coupon_discount_cents>=0)",
}


def upgrade_mall(db):
    schema_statements(db, '''
        CREATE TABLE IF NOT EXISTS coupon_templates (
            id TEXT PRIMARY KEY, store_id TEXT NOT NULL, name TEXT NOT NULL,
            min_spend_cents INTEGER NOT NULL CHECK(min_spend_cents>=2),
            discount_cents INTEGER NOT NULL CHECK(discount_cents>=1 AND discount_cents<min_spend_cents),
            total_quota INTEGER NOT NULL CHECK(total_quota BETWEEN 1 AND 100000),
            claimed_count INTEGER NOT NULL DEFAULT 0 CHECK(claimed_count BETWEEN 0 AND total_quota),
            per_user_limit INTEGER NOT NULL DEFAULT 1 CHECK(per_user_limit BETWEEN 1 AND 20 AND per_user_limit<=total_quota),
            validity_type TEXT NOT NULL CHECK(validity_type IN ('FIXED_RANGE','DAYS_AFTER_CLAIM')),
            valid_from TEXT, valid_until TEXT, valid_days INTEGER CHECK(valid_days BETWEEN 1 AND 365),
            status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK(status IN ('ACTIVE','DISABLED')),
            created_at TEXT NOT NULL, updated_at TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS user_coupons (
            id TEXT PRIMARY KEY, store_id TEXT NOT NULL, customer_id TEXT NOT NULL, template_id TEXT NOT NULL,
            coupon_name TEXT NOT NULL, min_spend_cents INTEGER NOT NULL, discount_cents INTEGER NOT NULL,
            status TEXT NOT NULL DEFAULT 'AVAILABLE' CHECK(status IN ('AVAILABLE','USED','EXPIRED')),
            valid_from TEXT NOT NULL, valid_until TEXT NOT NULL, used_order_no TEXT NOT NULL DEFAULT '',
            used_at TEXT, claimed_at TEXT NOT NULL, updated_at TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS customer_favorites (
            id INTEGER PRIMARY KEY AUTOINCREMENT, store_id TEXT NOT NULL, customer_id TEXT NOT NULL,
            product_code TEXT NOT NULL, created_at TEXT NOT NULL, UNIQUE(store_id,customer_id,product_code)
        );
        CREATE TABLE IF NOT EXISTS product_reviews (
            id TEXT PRIMARY KEY, store_id TEXT NOT NULL, product_code TEXT NOT NULL, order_no TEXT NOT NULL,
            order_item_id INTEGER NOT NULL, customer_id TEXT NOT NULL, author_name_snapshot TEXT NOT NULL,
            sku_name_snapshot TEXT NOT NULL DEFAULT '', rating INTEGER NOT NULL CHECK(rating BETWEEN 1 AND 5),
            content TEXT NOT NULL DEFAULT '', is_anonymous INTEGER NOT NULL DEFAULT 0 CHECK(is_anonymous IN (0,1)),
            status TEXT NOT NULL DEFAULT 'VISIBLE' CHECK(status IN ('VISIBLE','HIDDEN')), hidden_reason TEXT NOT NULL DEFAULT '',
            merchant_reply TEXT NOT NULL DEFAULT '', merchant_replied_at TEXT, created_at TEXT NOT NULL, updated_at TEXT NOT NULL,
            UNIQUE(order_no,order_item_id)
        );
        CREATE TABLE IF NOT EXISTS review_images (
            id TEXT PRIMARY KEY, store_id TEXT NOT NULL, customer_id TEXT NOT NULL, review_id TEXT NOT NULL DEFAULT '',
            file_name TEXT NOT NULL UNIQUE, url TEXT NOT NULL, mime_type TEXT NOT NULL,
            size_bytes INTEGER NOT NULL CHECK(size_bytes>0), width INTEGER NOT NULL DEFAULT 0, height INTEGER NOT NULL DEFAULT 0,
            sha256 TEXT NOT NULL, sort_order INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS cart_merge_logs (
            id INTEGER PRIMARY KEY AUTOINCREMENT, store_id TEXT NOT NULL, customer_id TEXT NOT NULL,
            merge_request_id TEXT NOT NULL, payload_hash TEXT NOT NULL, response_json TEXT NOT NULL, created_at TEXT NOT NULL,
            UNIQUE(store_id,customer_id,merge_request_id)
        );
    ''')
    columns = {row[1] for row in db.execute('PRAGMA table_info(orders)')}
    for name, definition in COUPON_COLUMNS.items():
        if name not in columns:
            db.execute(f'ALTER TABLE orders ADD COLUMN {name} {definition}')
    for definition in MALL_INDEXES:
        db.execute('CREATE ' + definition.replace('INDEX ', 'INDEX IF NOT EXISTS ', 1))
    check_mall(db)


def check_mall(db):
    check_indexes(db, MALL_INDEXES)
    for table, columns in (
        ('customer_favorites', ['store_id', 'customer_id', 'product_code']),
        ('product_reviews', ['order_no', 'order_item_id']),
        ('review_images', ['file_name']),
        ('cart_merge_logs', ['store_id', 'customer_id', 'merge_request_id']),
    ):
        check_unique(db, table, columns)
    db.execute('SELECT user_coupon_id,coupon_template_id,coupon_name_snapshot,coupon_discount_cents FROM orders LIMIT 0')
    db.execute('SELECT id,name,min_spend_cents,discount_cents,total_quota,claimed_count,per_user_limit,'
               'validity_type,valid_from,valid_until,valid_days,updated_at FROM coupon_templates LIMIT 0')
    db.execute('SELECT id,coupon_name,min_spend_cents,discount_cents,valid_from,used_at,claimed_at,updated_at FROM user_coupons LIMIT 0')
    db.execute('SELECT id,author_name_snapshot,sku_name_snapshot,rating,content,is_anonymous,hidden_reason,'
               'merchant_reply,merchant_replied_at,updated_at FROM product_reviews LIMIT 0')
    db.execute('SELECT store_id,customer_id,url,mime_type,size_bytes,width,height,sha256,created_at FROM review_images LIMIT 0')
    db.execute('SELECT payload_hash,response_json,created_at FROM cart_merge_logs LIMIT 0')


def check_indexes(db, definitions):
    for definition in definitions:
        name = definition.split(' ON ')[0].split()[-1]
        row = db.execute("SELECT sql FROM sqlite_master WHERE type='index' AND name=?", (name,)).fetchone()
        if not row or ''.join(row[0].lower().split()) != 'create' + ''.join(definition.lower().split()):
            raise ValueError(name)


def check_unique(db, table, columns):
    if not any([col[2] for col in db.execute('SELECT * FROM pragma_index_info(?)', (idx[1],))]
               == columns for idx in db.execute(f'PRAGMA index_list({table})')
               if idx[2] and not idx[4]):
        raise ValueError(table)


def check_catalog(db):
    check_indexes(db, CATALOG_INDEXES)
    check_unique(db, 'cart_items', ['store_id', 'customer_id', 'sku_id'])
    db.execute('SELECT category,sold_count FROM products LIMIT 0')
    db.execute('SELECT sku_id,sku_name_snapshot,sku_image_snapshot FROM order_items LIMIT 0')
    db.execute('SELECT file_name,url,mime_type,size_bytes,width,height,sha256 FROM product_images LIMIT 0')
    db.execute('SELECT spec_name,spec_attrs_json,price_cents,stock_qty,image_url,version,retired FROM product_skus LIMIT 0')
    db.execute('SELECT product_code,qty,selected FROM cart_items LIMIT 0')


def upgrade_catalog(db):
    schema_statements(db, """
        CREATE TABLE IF NOT EXISTS product_images (
            id TEXT PRIMARY KEY, product_code TEXT NOT NULL REFERENCES products(code), file_name TEXT NOT NULL UNIQUE,
            url TEXT NOT NULL, mime_type TEXT NOT NULL, size_bytes INTEGER NOT NULL CHECK(size_bytes>0),
            width INTEGER NOT NULL DEFAULT 0, height INTEGER NOT NULL DEFAULT 0, sha256 TEXT NOT NULL,
            is_primary INTEGER NOT NULL DEFAULT 0 CHECK(is_primary IN (0,1)), sort_order INTEGER NOT NULL DEFAULT 0,
            created_at TEXT NOT NULL, updated_at TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS product_skus (
            sku_id TEXT PRIMARY KEY, product_code TEXT NOT NULL REFERENCES products(code), spec_name TEXT NOT NULL,
            spec_attrs_json TEXT NOT NULL DEFAULT '{}', price_cents INTEGER NOT NULL CHECK(price_cents>=0),
            stock_qty INTEGER NOT NULL DEFAULT 0 CHECK(stock_qty>=0),
            status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK(status IN ('ACTIVE','OFF_SHELF')), image_url TEXT NOT NULL DEFAULT '',
            is_default INTEGER NOT NULL DEFAULT 0 CHECK(is_default IN (0,1)), sort_order INTEGER NOT NULL DEFAULT 0,
            version INTEGER NOT NULL DEFAULT 1, created_at TEXT NOT NULL, updated_at TEXT NOT NULL,
            retired INTEGER NOT NULL DEFAULT 0 CHECK(retired IN (0,1))
        );
        CREATE TABLE IF NOT EXISTS cart_items (
            id INTEGER PRIMARY KEY AUTOINCREMENT, store_id TEXT NOT NULL, customer_id TEXT NOT NULL,
            product_code TEXT NOT NULL, sku_id TEXT NOT NULL, qty INTEGER NOT NULL CHECK(qty BETWEEN 1 AND 99),
            selected INTEGER NOT NULL DEFAULT 1 CHECK(selected IN (0,1)), created_at TEXT NOT NULL, updated_at TEXT NOT NULL,
            UNIQUE(store_id,customer_id,sku_id)
        );
    """)
    columns = {row[1] for row in db.execute('PRAGMA table_info(products)')}
    if 'category' not in columns:
        db.execute("ALTER TABLE products ADD COLUMN category TEXT NOT NULL DEFAULT '其他'")
    if 'sold_count' not in columns:
        db.execute('ALTER TABLE products ADD COLUMN sold_count INTEGER NOT NULL DEFAULT 0 CHECK(sold_count>=0)')
        db.execute("""WITH sales AS (SELECT product_code,sum(qty) qty FROM order_items JOIN orders USING(order_no)
                      WHERE paid_at IS NOT NULL AND status NOT IN ('REFUNDED','CANCELED') GROUP BY product_code)
                      UPDATE products SET sold_count=sales.qty FROM sales WHERE products.code=sales.product_code""")
    fields = {row[1] for row in db.execute('PRAGMA table_info(order_items)')}
    for field in ('sku_id', 'sku_name_snapshot', 'sku_image_snapshot'):
        if field not in fields:
            db.execute(f"ALTER TABLE order_items ADD COLUMN {field} TEXT NOT NULL DEFAULT ''")
    for definition in CATALOG_INDEXES:
        db.execute('CREATE ' + definition.replace('INDEX ', 'INDEX IF NOT EXISTS ', 1))
    check_catalog(db)
    populate_skus(db)
    db.execute("UPDATE products SET stock_qty=0 WHERE status='OFF_SHELF' AND stock_qty>0 AND NOT EXISTS"
               "(SELECT 1 FROM product_skus WHERE product_code=products.code AND status='ACTIVE')")


def populate_skus(db, code=None):
    db.execute("""INSERT INTO product_skus(sku_id,product_code,spec_name,price_cents,stock_qty,status,is_default,created_at,updated_at)
                  SELECT 'sku_'||code||'_default',code,coalesce(nullif(unit_spec,''),'默认规格'),price_cents,stock_qty,
                         status,1,created_at,updated_at FROM products
                  WHERE """ + ('code=?' if code else 'NOT EXISTS(SELECT 1 FROM product_skus WHERE product_code=products.code)'),
               (code,) if code else ())


def upgrade_store(db):
    db.execute("CREATE TABLE IF NOT EXISTS store_meta(key TEXT PRIMARY KEY, value TEXT NOT NULL, updated_at TEXT NOT NULL)")
    db.execute("INSERT OR IGNORE INTO store_meta VALUES('index_version','1',?)", (now(),))
    upgrade_catalog(db)
    upgrade_mall(db)
    previous = db.execute("SELECT sql FROM sqlite_master WHERE name='bump_products_UPDATE'").fetchone()
    if previous and 'UPDATE OF' not in previous[0]:
        db.execute('DROP TRIGGER bump_products_UPDATE')
    db.execute("""CREATE TRIGGER IF NOT EXISTS bump_products_UPDATE AFTER UPDATE OF name,summary,unit_spec,price_cents,status,
                  primary_image_url,gallery_urls_json,category ON products BEGIN UPDATE store_meta SET value=value+1,
                  updated_at=strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE key='index_version'; END""")
    for definition in INDEXES:
        db.execute("CREATE INDEX IF NOT EXISTS " + definition)
    for table in ("settings", "products"):
        for operation in ("INSERT", "UPDATE", "DELETE"):
            db.execute(f"""CREATE TRIGGER IF NOT EXISTS bump_{table}_{operation} AFTER {operation} ON {table}
                           BEGIN UPDATE store_meta SET value=value+1, updated_at=strftime('%Y-%m-%dT%H:%M:%fZ','now')
                           WHERE key='index_version'; END""")
    columns = {row[1] for row in db.execute("PRAGMA table_info(payment_intents)")}
    for name in ("provider_channel", "provider_out_trade_no"):
        if name not in columns:
            db.execute(f"ALTER TABLE payment_intents ADD COLUMN {name} TEXT")
    payment_ownership.intent_index(db, create="provider_out_trade_no" not in columns)
    db.execute("""INSERT INTO store_meta VALUES('schema_version',?,?) ON CONFLICT(key) DO UPDATE
                  SET value=excluded.value,updated_at=excluded.updated_at WHERE value<>excluded.value""",
               (str(SCHEMA_VERSION), now()))
    db.execute(f"PRAGMA user_version={SCHEMA_VERSION}")


def cents(item):
    if "price_cents" in item:
        return item["price_cents"]
    price = item.get("specs", {}).get("售价", "")
    match = re.fullmatch(r"[¥￥]?\s*(\d{1,8}(?:\.\d{1,2})?)\s*元?", price)
    return int(Decimal(match[1]) * 100) if match else None


def insert_product(db, code, item, store_id):
    price = cents(item)
    active = price is not None and item.get("active", True) and item.get("status", "ACTIVE") == "ACTIVE"
    image = f"/static/{code}.svg" if not store_id and code in ("P-01", "P-02") else ""
    stamp = now()
    db.execute("""INSERT INTO products(code,name,summary,unit_spec,price_cents,stock_qty,status,
                  primary_image_url,gallery_urls_json,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)""",
               (code, item["name"], item.get("summary", ""), item.get("unit_spec", ""), price or 0,
                item.get("stock_qty", 50), "ACTIVE" if active else "OFF_SHELF",
                item.get("primary_image_url") or image, json.dumps(item.get("gallery_urls", [])), stamp, stamp))
    if db.execute("SELECT 1 FROM sqlite_master WHERE name='product_skus'").fetchone():
        populate_skus(db, code)
        if not active:
            db.execute('UPDATE products SET stock_qty=0 WHERE code=?', (code,))


def import_order(db, store_id, number, order, device):
    # Demo orders never paid or reserved inventory. Archive without simulating payment or a restock.
    stamp = datetime.fromisoformat(order["created"]).astimezone(timezone.utc).isoformat()
    db.execute("""INSERT INTO orders(order_no,store_id,legacy_device_hash,client_request_id,
                  request_payload_hash,status,subtotal_cents,payable_cents,address_snapshot_json,
                  payment_deadline_at,canceled_reason,canceled_at,created_at,updated_at,legacy_status,
                  logistics_company,logistics_no,logistics_events_json)
                  VALUES (?,?,?,?,?,'CANCELED',?,?,'{}',?,'LEGACY_DEMO',?,?,?,?,?,?,?)""",
               (number, store_id, device, "legacy:" + number, merchant.session_digest(number).hex(),
                order["total"], order["total"], stamp, stamp, stamp, stamp, order["status"],
                order.get("carrier"), order.get("tracking"), json.dumps(order.get("events", []))))
    for item in order["items"]:
        product = db.execute("SELECT * FROM products WHERE code=?", (item["sku"],)).fetchone()
        db.execute("""INSERT INTO order_items(order_no,product_code,product_name_snapshot,
                      product_image_snapshot,unit_price_cents_snapshot,qty,line_total_cents) VALUES(?,?,?,?,?,?,?)""",
                   (number, item["sku"], product["name"] if product else item["sku"],
                    product["primary_image_url"] if product else "", item["cents"], item["quantity"],
                    item["cents"] * item["quantity"]))


def initialize():
    merchant.initialize()
    tickets.initialize(tickets._db_path())
    with merchant.database(merchant.account_path()) as db:
        stores = db.execute("SELECT store_id FROM accounts WHERE store_id<>''").fetchall()
    for row in stores:
        merchant.initialize(merchant.Store(row["store_id"]))
    paths = {"store-" + row[0]: merchant.Store(row[0]).db_path for row in stores}
    with merchant.database(merchant.account_path()) as db:
        db.execute("BEGIN IMMEDIATE")
        payment_ownership.reconcile(db, payment_ownership.branches(paths), upgrade=True)


if __name__ == "__main__":
    initialize()
