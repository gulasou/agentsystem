import io
import json
import os
import unittest
from unittest.mock import patch

from app import ChatRequest, chat, source


def fake_completion(answer, quote):
    body = {"choices": [{"message": {"content": json.dumps({"answer": answer, "quote": quote}, ensure_ascii=False)}}]}
    return io.BytesIO(json.dumps(body, ensure_ascii=False).encode())


@patch.dict(os.environ, {"RAG_MODEL_URL": ""})
class ChatTest(unittest.TestCase):
    def test_policy_questions_and_citations(self):
        cases = [
            ("退东西邮资谁出？", "clarify", "AS-04", "原因"),
            ("发错货了，运费呢？", "answer", "AS-04", "商家"),
            ("包装拆了还能退吗？", "clarify", "AS-02", "类别|品类|哪[类种]"),
            ("密封耗材拆封后能退吗？", "answer", "AS-02", "质量问题"),
            ("我的退款到账了吗？", "handoff", "AS-06", "人工"),
            ("退款一般多久到账？", "answer", "AS-06", "未规定|没有规定|未明确|没有统一|未给出"),
        ]
        for question, action, article_id, expected_text in cases:
            with self.subTest(question=question):
                reply = chat(ChatRequest(question=question))
                self.assertEqual(reply["mode"], "policy")
                self.assertEqual(reply["action"], action)
                self.assertRegex(reply["answer"], expected_text)
                self.assertIn(article_id, [item["id"] for item in reply["citations"]])
                for item in reply["citations"]:
                    self.assertEqual(item["source"], f"/articles/{item['id']}")
                    self.assertTrue(item["text"].strip())
                    self.assertIn(item["text"], source(item["id"]))
                if article_id == "AS-06":
                    self.assertNotRegex(reply["answer"], r"[\d一二三四五六七八九十]+\s*(?:个工作日|天|小时)")

    def test_uncovered_questions(self):
        for question in ["退货可以开电子发票吗？", "商品保修多久？"]:
            with self.subTest(question=question):
                reply = chat(ChatRequest(question=question))
                self.assertEqual(reply["action"], "handoff")
                self.assertEqual(reply["citations"], [])
                self.assertIn("人工", reply["answer"])

    def test_follow_up_and_direct_lookup(self):
        first = chat(ChatRequest(question="退东西邮资谁出？"))
        self.assertEqual(first["follow_up_to"], "AS-04")
        second = chat(ChatRequest(question="商品有问题", follow_up_to=first["follow_up_to"]))
        self.assertEqual(second["action"], "answer")
        self.assertEqual(second["citations"][0]["id"], "AS-04")

        still_unclear = chat(ChatRequest(question="不太确定", follow_up_to="AS-02"))
        self.assertEqual(still_unclear["action"], "clarify")
        resolved = chat(ChatRequest(question="耗材", follow_up_to="AS-02"))
        self.assertEqual(resolved["action"], "answer")
        self.assertEqual(resolved["citations"][0]["id"], "AS-02")

        direct = chat(ChatRequest(question="帮我查 as-04"))
        self.assertEqual(direct["action"], "answer")
        self.assertEqual(direct["citations"][0]["id"], "AS-04")


@patch.dict(os.environ, {"RAG_MODEL_NAME": ""})
class ChatModelTest(unittest.TestCase):
    @patch.dict(os.environ, {"RAG_MODEL_URL": "http://model.local/v1/chat/completions",
                             "RAG_MODEL_NAME": "qwen2.5", "RAG_MODEL_API_KEY": "sk-test"})
    @patch("app.urlopen")
    def test_model_answer_and_verified_quote(self, mock_urlopen):
        quote = "商品质量问题或商家发错货，由商家承担寄回运费。"
        mock_urlopen.return_value = fake_completion("商家发错货由商家承担寄回运费。", quote)
        reply = chat(ChatRequest(question="发错货了", follow_up_to="AS-04"))
        self.assertEqual(reply["mode"], "model")
        self.assertEqual(reply["action"], "answer")
        self.assertEqual(reply["citations"][0]["quote"], quote)
        self.assertIn(quote, source("AS-04"))
        req = mock_urlopen.call_args.args[0]
        self.assertEqual(req.get_header("Authorization"), "Bearer sk-test")
        self.assertEqual(json.loads(req.data)["model"], "qwen2.5")

    @patch.dict(os.environ, {"RAG_MODEL_URL": "http://model.local/v1/chat/completions"})
    @patch("app.urlopen")
    def test_model_empty_evidence_handoffs(self, mock_urlopen):
        mock_urlopen.return_value = fake_completion("", "")
        reply = chat(ChatRequest(question="发错货了，运费呢？"))
        self.assertEqual(reply["mode"], "model")
        self.assertEqual(reply["action"], "handoff")
        self.assertEqual(reply["citations"], [])

    @patch.dict(os.environ, {"RAG_MODEL_URL": "http://model.local/v1/chat/completions"})
    @patch("app.urlopen")
    def test_model_invalid_quote_or_error_falls_back(self, mock_urlopen):
        mock_urlopen.return_value = fake_completion("3天内免费退", "3天内免费退")
        bad_quote = chat(ChatRequest(question="发错货了，运费呢？"))
        self.assertEqual(bad_quote["mode"], "policy_fallback")
        self.assertEqual(bad_quote["citations"][0]["id"], "AS-04")

        mock_urlopen.side_effect = OSError("connection refused")
        offline = chat(ChatRequest(question="发错货了，运费呢？"))
        self.assertEqual(offline["mode"], "policy_fallback")
        self.assertEqual(offline["citations"][0]["id"], "AS-04")
