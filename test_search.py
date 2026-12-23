import unittest
from pathlib import Path

from app import search, source


class SearchTest(unittest.TestCase):
    def test_acceptance_questions(self):
        cases = Path(__file__).with_name("acceptance.md").read_text(encoding="utf-8")
        policy = (Path(__file__).parent / "knowledge" / "after-sales.md").read_text(encoding="utf-8")
        for row in cases.splitlines():
            if not row.startswith("| "):
                continue
            question, expected, _ = (cell.strip() for cell in row.strip("|").split("|"))
            if expected == "预期首条":
                continue
            with self.subTest(question=question):
                hits = search(question)["results"]
                self.assertEqual(hits[0]["id"] if hits else "无", expected)
                for hit in hits:
                    self.assertIn(hit["text"], policy)
                    self.assertIn(hit["text"], source(hit["id"]))
