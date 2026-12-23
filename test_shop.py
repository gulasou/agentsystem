import os
import unittest
from unittest.mock import patch

from app import ChatRequest, chat, source
import shop


def ask(question, **context):
    return chat(ChatRequest(question=question, **context))


@patch.dict(os.environ, {"RAG_MODEL_URL": "", "RAG_MODEL_NAME": ""})
class ShopTest(unittest.TestCase):
    def test_product_and_follow_up(self):
        cup = ask("保温杯多少钱，容量多大？")
        self.assertIn("89 元", cup["answer"])
        self.assertIn("480 毫升", cup["answer"])
        self.assertNotIn("清洗", cup["answer"])
        self.assertIn(cup["citations"][0]["text"], source(cup["product_id"]))
        colors = ask("有几种颜色？", product_id=cup["product_id"])
        self.assertIn("云白、松绿", colors["answer"])
        bag = ask("帆布包多大？", product_id=cup["product_id"])
        self.assertIn("36 厘米", bag["answer"])
        self.assertNotIn("480", bag["answer"])

    def test_missing_product_and_missing_data(self):
        self.assertEqual(ask("这款多少钱？")["action"], "clarify")
        self.assertEqual(ask("保温杯和帆布包哪个便宜？")["action"], "clarify")
        self.assertEqual(ask("保温杯防漏吗？")["action"], "handoff")
        self.assertEqual(ask("帆布包有货吗？")["action"], "handoff")
        self.assertEqual(ask("保温杯能放洗碗机吗？")["action"], "answer")

    @patch("shop.lookup_shipment", wraps=shop.lookup_shipment)
    @patch("app.urlopen")
    @patch.dict(os.environ, {"RAG_MODEL_URL": "http://model.local"})
    def test_shipping_calls_tool_after_clarification(self, urlopen, lookup):
        prompt = ask("我的快递到哪了？")
        self.assertEqual(prompt["action"], "clarify")
        lookup.assert_not_called()
        result = ask("20261202001", follow_up_to=prompt["follow_up_to"])
        lookup.assert_called_once_with("demo", "20261202001")
        self.assertIn("杭州", result["answer"])
        self.assertEqual(result["shipment"]["status"], "运输中")
        self.assertNotIn("customer", result["shipment"])
        self.assertEqual(ask("查 sf000000000001")["shipment"], result["shipment"])
        urlopen.assert_not_called()

    def test_pending_and_not_owned(self):
        pending = ask("订单20261202002发货了吗？")
        self.assertIn("待发货", pending["answer"])
        self.assertIsNone(pending["shipment"]["tracking"])
        missing = ask("查物流 20261202999")
        self.assertEqual(ask("查物流 20261202003", customer="other"), missing)
        self.assertEqual(ask("查物流 ZT000000000003"), missing)
        self.assertNotIn("shipment", missing)
        self.assertNotIn("20261202003", str(shop.demo_shop()))

    def test_switch_topics(self):
        self.assertEqual(ask("退货快递费谁出？")["citations"][0]["id"], "AS-04")
        self.assertEqual(ask("我的退款到哪了？")["action"], "handoff")
        self.assertEqual(ask("保温杯多少钱？", follow_up_to="shipping")["mode"], "product")
        self.assertEqual(ask("查物流", follow_up_to="AS-04")["mode"], "shipping")
        self.assertEqual(ask("保温杯拆封还能退吗？")["mode"], "policy")
        self.assertEqual(ask("普通商品签收后几天可以申请退货？")["citations"][0]["id"], "AS-01")

    def test_order_intent(self):
        for question in ["我的货呢", "我的订单呢", "订单发了吗", "快递什么时候到？"]:
            with self.subTest(question=question):
                self.assertEqual(ask(question)["follow_up_to"], "shipping")
        returned = ask("我的退货物流到哪了 20261202001")
        self.assertEqual(returned["action"], "handoff")
        self.assertNotIn("shipment", returned)
