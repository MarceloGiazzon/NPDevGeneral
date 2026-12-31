"""npdev_docs: NPDev explained, one section at a time. Run with: python -m unittest NPDevMcp/tests/test_docs_tool.py"""

from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import doc_library  # noqa: E402
import server  # noqa: E402

SCHEMA = json.loads((Path(__file__).resolve().parents[2] / "NPDevContract/schemas/model.schema.json").read_text(encoding="utf-8"))


def _docs(**arguments) -> tuple[str, bool]:
    message = {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": "npdev_docs", "arguments": arguments}}
    result = server.handle_request(message)["result"]
    return result["content"][0]["text"], result["isError"]


class DocsToolTest(unittest.TestCase):
    def test_without_arguments_it_says_what_npdev_is_and_lists_every_guide(self):
        text, is_error = _docs()
        self.assertFalse(is_error)
        self.assertTrue(text.startswith("# NPDev"))
        self.assertNotIn("badge.svg", text)
        for guide in (*(g[0] for g in doc_library.GUIDES), "keywords"):
            self.assertIn(f"## {guide}: ", text)

    def test_every_listed_section_opens_and_says_something(self):
        for guide in doc_library.library():
            self.assertGreater(len(guide["sections"]), 3, guide["id"])
            for section in guide["sections"]:
                text, is_error = _docs(topic=section["id"])
                self.assertFalse(is_error, section["id"])
                self.assertIn(section["text"][:200], text)
                self.assertGreater(len(section["text"]), 40, section["id"])

    def test_every_object_kind_of_the_schema_has_its_keywords(self):
        for kind in SCHEMA["$defs"]:
            text, is_error = _docs(topic=f"keywords/{kind}")
            self.assertFalse(is_error, kind)
            self.assertIn(f"# {kind} ", text)
        self.assertEqual(_docs(topic="Flow"), _docs(topic="keywords/flow"))

    def test_a_question_finds_the_section_about_it(self):
        self.assertIn("(keywords/lifecycle)", _docs(query="lifecycle", limit=5)[0])
        self.assertIn("(features/11)", _docs(query="themes display menu", limit=1)[0])
        self.assertIn("Nothing about 'zzqx'", _docs(query="zzqx")[0])

    def test_an_unknown_topic_is_an_error_that_says_what_to_do(self):
        text, is_error = _docs(topic="nope")
        self.assertTrue(is_error)
        self.assertIn("no arguments", text)


if __name__ == "__main__":
    unittest.main()
