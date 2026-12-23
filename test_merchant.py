import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

from fastapi import HTTPException
from pydantic import ValidationError

import app
import merchant
import shop


class MerchantTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        env = patch.dict(os.environ, {"RAG_MERCHANT_DB": str(Path(tmp.name) / "isolated.db"),
                                      "RAG_MODEL_URL": "", "RAG_LOGISTICS_URL": ""})
        env.start()
        self.addCleanup(env.stop)
        merchant.initialize()
        self.addCleanup(app.refresh_store, merchant.settings())

    def test_permissions(self):
        with self.assertRaises(HTTPException) as error:
            app.require_agent("customer")
        self.assertEqual(error.exception.status_code, 403)
        with self.assertRaises(HTTPException):
            app.edit_article("INT-01", merchant.Article(title="内部", text="内部政策", visibility="public"))
        with self.assertRaises(ValidationError):
            merchant.Product(name="品名", specs={"材质": "棉"})

    def test_import_atomic_persistent_and_unpublish(self):
        item = merchant.Product(name="紫砂壶", specs={"售价":"129 元"})
        with self.assertRaises(HTTPException):
            app.import_products({"P-99":item, "P-01":item})
        self.assertEqual(merchant.settings()["products"], {})
        app.import_products({"P-99":item})
        app.refresh_store(merchant.settings())
        self.assertIn("129 元", app.chat(app.ChatRequest(question="紫砂壶多少钱"))["answer"])
        app.edit_product("P-99", item.model_copy(update={"active":False}))
        self.assertNotIn("P-99", merchant.current.get().products)
        with self.assertRaises(HTTPException):
            app.source("P-99")
        app.edit_product("P-01", item.model_copy(update={"active":False}))
        self.assertTrue(shop.lookup_shipment("demo", "20261202001"))

    def test_visibility_and_live_index(self):
        entry = merchant.Article(title="开具发票", text="发票请在订单详情页申请。", visibility="public")
        code = app.edit_article("new", entry)["saved"][0]
        self.assertEqual(app.chat(app.ChatRequest(question="开具发票"))["answer"], entry.text)
        app.edit_article(code, entry.model_copy(update={"active":False}))
        self.assertEqual(app.search(code)["results"], [])
        private = entry.model_copy(update={"visibility":"internal", "text":"财务专属流程"})
        key = app.edit_article("new", private)["saved"][0]
        self.assertEqual(app.search(key, role="customer")["results"], [])
        self.assertEqual(app.search(key, role="agent")["results"][0]["text"], private.text)

    def test_human_takeover_and_isolation(self):
        send = Mock(return_value=shop.reply("product", "自动应答"))
        token = merchant.receive("你好", None, send)["conversation_token"]
        second = merchant.receive("新会话", None, send)["conversation_token"]
        cid = merchant.inbox()[-1]["id"]
        merchant.reception(cid, merchant.Reception(human=True, reply="人工您好"))
        result = merchant.receive("还在吗",token,send)
        self.assertEqual(result["mode"],"human")
        self.assertEqual(send.call_count,2)
        reply, = merchant.updates(token,0)["replies"]
        self.assertEqual(reply["body"],"人工您好")
        self.assertFalse(merchant.updates(second,0)["replies"])
        self.assertFalse(merchant.updates(token,reply["id"])["replies"])
        with self.assertRaises(HTTPException):
            merchant.updates("invalid",0)
        merchant.reception(cid,merchant.Reception(human=False))
        self.assertEqual(merchant.receive("恢复",token,send)["answer"],"自动应答")
        self.assertNotIn(token, str(merchant.inbox()))

    def test_takeover_during_model_request(self):
        token = merchant.receive("开始", None, lambda: shop.reply("shop","你好"))["conversation_token"]
        cid = merchant.inbox()[0]["id"]
        def delayed():
            merchant.reception(cid, merchant.Reception(human=True))
            return shop.reply("model","过期回复")
        self.assertEqual(merchant.receive("接管",token,delayed)["action"], "waiting")
        self.assertNotIn("过期回复",str(merchant.transcript(cid)))

    @patch("shop.HTTPSConnection")
    def test_shipping_data_source_and_ownership(self, connection):
        app.edit_order("20261202001", merchant.Shipment(status="已到达",events=["抵达站点"]))
        self.assertEqual(shop.lookup_shipment("demo","20261202001")["status"],"已到达")
        with self.assertRaises(HTTPException):
            app.set_logistics(True)
        with patch.dict(os.environ, {"RAG_LOGISTICS_URL":"https://example.invalid/shipment"}):
            app.set_logistics(True)
            self.assertIsNone(shop.lookup_shipment("demo","20261202003"))
            connection.assert_not_called()
            response = connection.return_value.getresponse.return_value
            response.status = 200
            response.read.return_value = '{"status":"已签收","events":["已收货"]}'.encode()
            self.assertIn("已签收",shop.shipping_reply("20261202001",None)["answer"])
            response.status = 503
            self.assertEqual(shop.shipping_reply("20261202001",None)["action"],"handoff")
