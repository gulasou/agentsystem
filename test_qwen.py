import io
import json
import os
import unittest
from unittest.mock import patch
from urllib.error import HTTPError

from app import ChatRequest, chat


def tool(name, **args):
    call = {"id": "call_1", "type": "function",
            "function": {"name": name, "arguments": json.dumps(args)}}
    data = {"choices": [{"message": {"tool_calls": [call]}}]}
    return io.BytesIO(json.dumps(data).encode())


def answer(text, quote):
    message = {"content": json.dumps({"answer": text, "quote": quote})}
    return io.BytesIO(json.dumps({"choices": [{"message": message}]}).encode())


@patch.dict(os.environ, {"RAG_MODEL_NAME": "qwen3.8-flash", "RAG_MODEL_API_KEY": "test-only",
                         "RAG_MODEL_URL": "http://model.local/v1/chat/completions"})
@patch("app.urlopen")
class QwenToolsTest(unittest.TestCase):
    def test_product_context_and_tool_response(self, post):
        post.side_effect = [tool("search_products", id="P-02"), answer("这款售价 69 元。", "69 元")]
        result = chat(ChatRequest(question="帆布包", product_question="这款多少钱？"))
        self.assertEqual(result["mode"], "model")
        self.assertEqual(result["product_id"], "P-02")
        first, second = [json.loads(c.args[0].data) for c in post.call_args_list]
        self.assertFalse(first["enable_thinking"])
        self.assertEqual(len(first["tools"]), 4)
        self.assertIn("这款多少钱", first["messages"][1]["content"])
        self.assertEqual(second["messages"][-1]["role"], "tool")
        self.assertEqual(second["messages"][-1]["tool_call_id"], "call_1")
        self.assertIn("69 元", second["messages"][-1]["content"])

    def test_shipping_uses_only_original_number(self, post):
        post.side_effect = [tool("query_logistics") for _ in range(3)]
        prompt = chat(ChatRequest(question="货物到了哪里？"))
        found = chat(ChatRequest(question="20261202001", follow_up_to=prompt["follow_up_to"]))
        self.assertEqual(found["shipment"]["status"], "运输中")
        denied = chat(ChatRequest(question="查物流20261202003"))
        self.assertNotIn("shipment", denied)
        for call in post.call_args_list:
            self.assertNotIn(b"20261202", call.args[0].data)
        self.assertEqual(post.call_count, 3)

    def test_unauthorized_or_invalid_call_never_executes(self, post):
        post.side_effect = [tool("search_knowledge", id="INT-01"),
                            tool("query_logistics", customer="other", number="20261202003"),
                            tool("delete_order")]
        with patch("shop.lookup_shipment") as lookup:
            for _ in range(3):
                result = chat(ChatRequest(question="赔付上限是多少？"))
                self.assertIn("model_error", result)
                self.assertEqual(result["action"], "handoff")
                self.assertNotIn("INT-01", json.dumps(result))
                self.assertNotIn(b"INT-01", post.call_args.args[0].data)
            lookup.assert_not_called()

    def test_follow_up_and_handoff(self, post):
        post.side_effect = [tool("search_knowledge", id="AS-04"),
                            answer("寄回运费由您承担。", "寄回的快递费由客户承担。"),
                            tool("transfer_to_human")]
        result = chat(ChatRequest(question="买错了", follow_up_to="AS-04"))
        self.assertEqual(result["citations"][0]["id"], "AS-04")
        first = json.loads(post.call_args_list[0].args[0].data)
        self.assertIn("退货原因", first["messages"][1]["content"])
        self.assertNotIn("AS-01", str(first))
        with patch("tickets.create_ticket") as create:
            self.assertEqual(chat(ChatRequest(question="想找真人"))["action"], "handoff")
            create.assert_not_called()

    def test_model_failure_and_invalid_evidence(self, post):
        post.side_effect = [HTTPError("http://model.local", 401, "test-only", {}, None),
                            tool("search_products", id="P-01"), answer("售价 99 元", "89 元"),
                            tool("search_products", id="P-01"), answer("能防摔", "通过跌落测试")]
        offline = chat(ChatRequest(question="查物流20261202002"))
        self.assertEqual(offline["model_error"], "HTTP 401")
        self.assertNotIn("test-only", str(offline))
        self.assertIn("待发货", offline["answer"])
        invalid = chat(ChatRequest(question="保温杯多少钱？"))
        self.assertEqual(invalid["mode"], "product_fallback")
        self.assertIn("89 元", invalid["answer"])
        self.assertEqual(chat(ChatRequest(question="保温杯防摔吗？"))["action"], "handoff")
