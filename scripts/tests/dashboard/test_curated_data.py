#!/usr/bin/env python3
"""Checks on the curated capabilities tree that the schema cannot express (dashboard plan F2).

* every evidence / provenBy path exists in the repo;
* a present/partial node always names evidence (an `unverified` node is allowed: it is drawn dotted until someone looks);
* a FAQ snippet is copied VERBATIM from one of its provenBy files;
* an ANSWERED FAQ names its proof files, stays within 120 words and has its Portuguese twin; a PENDING one
  (answer: null, registered by the owner before anyone wrote the answer) only needs its Portuguese question
  and may not carry a half-written answer;
* every quick-FAQ button points at a real FAQ.

Run: python scripts/tests/dashboard/test_curated_data.py
"""
from __future__ import annotations

import sys
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(REPO / "scripts" / "dashboard"))

from dashboard_common import load_yaml  # noqa: E402

MAX_WORDS = 120


def _nodes(nodes):
    for node in nodes:
        yield node
        yield from _nodes(node.get("children") or [])


class CapabilitiesData(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.data = load_yaml(REPO / "ledger" / "dashboard" / "capabilities.yml")
        cls.nodes = [n for f in cls.data["facets"] for n in _nodes(f["nodes"])]
        cls.faqs = [q for f in cls.data["facets"] for q in (f.get("faq") or [])]

    def test_evidence_paths_exist(self):
        for node in self.nodes:
            for rel in node.get("evidence") or []:
                self.assertTrue((REPO / rel).exists(), f"{node['id']}: evidence not found: {rel}")

    def test_present_or_partial_nodes_name_evidence(self):
        for node in self.nodes:
            if node["exists"] in ("present", "partial"):
                self.assertTrue(node.get("evidence"), f"{node['id']} is {node['exists']} but names no evidence")

    def test_faq_proof_files_exist(self):
        for faq in self.faqs:
            if faq.get("answer") is not None:
                self.assertTrue(faq.get("provenBy"), f"{faq['id']} has no provenBy")
            for rel in faq.get("provenBy") or []:
                self.assertTrue((REPO / rel).exists(), f"{faq['id']}: provenBy not found: {rel}")

    def test_snippet_is_verbatim_from_a_proof_file(self):
        for faq in self.faqs:
            snippet = faq.get("snippet")
            if not snippet:
                continue
            found = any(
                (REPO / rel).is_file() and snippet in (REPO / rel).read_text(encoding="utf-8", errors="replace")
                for rel in faq["provenBy"]
            )
            self.assertTrue(found, f"{faq['id']}: snippet is not verbatim in any provenBy file: {snippet!r}")

    def test_answers_are_short_and_bilingual(self):
        for faq in self.faqs:
            self.assertTrue(faq.get("questionPt"), f"{faq['id']} has no questionPt")
            if faq.get("answer") is None:
                self.assertIsNone(faq.get("answerPt"), f"{faq['id']} is pending but has an answerPt")
                continue
            self.assertTrue(faq.get("answer"), f"{faq['id']} has no answer")
            self.assertTrue(faq.get("answerPt"), f"{faq['id']} has no answerPt")
            words = len(faq["answer"].split())
            self.assertLessEqual(words, MAX_WORDS, f"{faq['id']}: {words} words")

    def test_step_and_option_lists_are_paired(self):
        for faq in self.faqs:
            for plain, pt in (("steps", "stepsPt"), ("options", "optionsPt")):
                if faq.get(plain) or faq.get(pt):
                    self.assertEqual(len(faq.get(plain) or []), len(faq.get(pt) or []), f"{faq['id']}: {plain}/{pt}")

    def test_faq_node_is_a_node_of_the_same_facet(self):
        for facet in self.data["facets"]:
            ids = {n["id"] for n in _nodes(facet["nodes"])}
            for faq in facet.get("faq") or []:
                if faq.get("node"):
                    self.assertIn(faq["node"], ids, f"{faq['id']}: node {faq['node']} is not in facet {facet['facet']}")

    def test_faq_lives_on_the_facet_only(self):
        for node in self.nodes:
            self.assertNotIn("faq", node, f"{node['id']}: FAQ exist on the facet only (owner 2026-12-12)")

    def test_every_facet_has_a_faq_group(self):
        for facet in self.data["facets"]:
            self.assertTrue(facet.get("faq"), f"facet {facet['facet']} has no FAQ")

    def test_quick_faqs_point_at_real_faqs(self):
        ids = {q["id"] for q in self.faqs}
        for quick in self.data.get("quickFaqs") or []:
            self.assertIn(quick["faq"], ids)
            self.assertTrue(quick.get("labelPt"), quick["faq"])


if __name__ == "__main__":
    unittest.main(verbosity=1)
