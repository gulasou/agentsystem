import io
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from fastapi import HTTPException

from app import (
    ChatRequest,
    TicketCreateRequest,
    TicketReplyRequest,
    chat,
    create_ticket_endpoint,
    get_role,
    get_ticket_endpoint,
    list_tickets_endpoint,
    reply_ticket_endpoint,
    search,
    source,
)


def fake_completion(answer: str, quote: str):
    body = {"choices": [{"message": {"content": json.dumps({"answer": answer, "quote": quote}, ensure_ascii=False)}}]}
    return io.BytesIO(json.dumps(body, ensure_ascii=False).encode("utf-8"))


class PermissionFilteringTest(unittest.TestCase):
    @patch.dict(os.environ, {"RAG_AGENT_TOKEN": "test-merchant"})
    def test_role_authentication(self):
        self.assertEqual(get_role(None), "customer")
        self.assertEqual(get_role("  "), "customer")
        self.assertEqual(get_role("test-merchant"), "agent")
        with self.assertRaises(HTTPException):
            get_role("demo-agent-token")
        with self.assertRaises(HTTPException) as ctx:
            get_role("wrong-token")
        self.assertEqual(ctx.exception.status_code, 401)

    def test_pre_retrieval_permission_filtering(self):
        for query in ["赔付上限", "INT-01", "财务加急"]:
            with self.subTest(query=query):
                self.assertEqual(search(query, role="customer")["results"], [])
        with self.assertRaises(HTTPException) as ctx:
            source("INT-01", role="customer")
        self.assertEqual(ctx.exception.status_code, 404)

        agent_hits = search("赔付上限", role="agent")["results"]
        self.assertEqual(agent_hits[0]["id"], "INT-01")
        self.assertEqual(agent_hits[0]["visibility"], "internal")
        doc_text = source("INT-01", role="agent")
        self.assertIn("30 元", doc_text)
        self.assertIn("客服内部处理手册", doc_text)

    @patch.dict(os.environ, {"RAG_MODEL_URL": "http://model.local/v1/chat/completions", "RAG_MODEL_NAME": ""})
    @patch("app.urlopen")
    def test_internal_docs_never_enter_model_context_for_customer(self, mock_urlopen):
        no_hit = chat(ChatRequest(question="小额赔付上限是多少？"), role="customer")
        self.assertEqual(no_hit["action"], "handoff")
        self.assertEqual(no_hit["citations"], [])
        mock_urlopen.assert_not_called()

        mock_urlopen.return_value = fake_completion("请联系人工核实", "普通商品从签收次日起，七天内可以申请退货。")
        chat(ChatRequest(question="退货赔付上限是多少？"), role="customer")
        for call in mock_urlopen.call_args_list:
            sent = call.args[0].data.decode("utf-8")
            self.assertNotIn("INT-01", sent)
            self.assertNotIn("30 元", sent)
            self.assertNotIn("内部参考", sent)

        mock_urlopen.reset_mock()
        quote = "一线客服可直接批准不超过 30 元的运费补贴或优惠券安抚"
        mock_urlopen.return_value = fake_completion("一线客服最高可批 30 元运费补贴或优惠券。", quote)
        agent_reply = chat(ChatRequest(question="小额赔付上限是多少？"), role="agent")
        self.assertEqual(agent_reply["mode"], "model")
        self.assertEqual(agent_reply["citations"][0]["id"], "INT-01")
        self.assertEqual(agent_reply["citations"][0]["quote"], quote)


class TicketWorkflowTest(unittest.TestCase):
    def test_ticket_lifecycle_and_access_control(self):
        with tempfile.TemporaryDirectory() as tmp:
            db_path = str(Path(tmp) / "tickets.db")
            with patch.dict(os.environ, {"RAG_TICKETS_DB": db_path}):
                created = create_ticket_endpoint(
                    TicketCreateRequest(
                        question="我的退款到账了吗？",
                        summary="客户询问个人退款进度，系统提示转人工。",
                        checked_articles=["AS-06", "INT-01"],
                        contact="订单 20261202001",
                    ),
                    role="customer",
                )
                self.assertEqual(created["ticket_id"], "TK-0001")
                self.assertEqual(created["status"], "open")
                self.assertTrue(created["access_token"])
                self.assertEqual(created["checked_articles"], ["AS-06"])

                with self.assertRaises(HTTPException) as list_err:
                    list_tickets_endpoint(role="customer")
                self.assertEqual(list_err.exception.status_code, 403)

                with self.assertRaises(HTTPException) as reply_err:
                    reply_ticket_endpoint("TK-0001", TicketReplyRequest(reply="已核实"), role="customer")
                self.assertEqual(reply_err.exception.status_code, 403)

                with self.assertRaises(HTTPException) as bad_tok:
                    get_ticket_endpoint("TK-0001", token="wrong", role="customer")
                self.assertEqual(bad_tok.exception.status_code, 403)

                inbox = list_tickets_endpoint(role="agent")["tickets"]
                self.assertEqual(len(inbox), 1)
                self.assertEqual(inbox[0]["question"], "我的退款到账了吗？")
                self.assertEqual(inbox[0]["checked_articles"], ["AS-06"])

                resolved = reply_ticket_endpoint(
                    "TK-0001",
                    TicketReplyRequest(reply="已为您联系财务加急核实，将在今天内原路退回。", resolve=True),
                    role="agent",
                )
                self.assertEqual(resolved["status"], "resolved")
                self.assertIn("加急核实", resolved["agent_reply"])

                fetched = get_ticket_endpoint("TK-0001", token=created["access_token"], role="customer")
                self.assertEqual(fetched["status"], "resolved")
                self.assertEqual(fetched["agent_reply"], resolved["agent_reply"])
