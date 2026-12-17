"""The composer's contract: every prompt is recognised as an echo by ingest, follow-ups exist for
exactly the AI-fixable outcomes, and a simulated perfect answer to round 1 comes back PARSED."""
from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

import npdev_relay_ingest as ri  # noqa: E402
import npdev_relay_prompts as rp  # noqa: E402

P = rp.load_prompts()
POLICY = ri.load_policy()
KNOWLEDGE = "# NPDev core authoring context\n...contract...\n## Golden example: one\n{...}\n"
MODEL = json.dumps({"namespace": "t.x", "version": "1.0", "concepts": [
    {"name": "Item", "fields": [{"name": "id", "type": "uuid", "id": True, "required": True}]}]}, indent=2)


class PackLanguageTests(unittest.TestCase):
    """REG-334, 2026-11-20: a pack asked for in a Portuguese Manager came back with Portuguese ui.labels and was published to the
    public catalog that way. A pack's text is English whatever the Manager's language; only the explanation follows the person."""

    def _prompts(self):
        return [
            rp.compose_round1(P, code="K7Q2", intent="pack", ask="ratings", language="Portuguese (Brazil)", knowledge=KNOWLEDGE),
            rp.compose_fresh_chat(P, code="K7Q2", rnd=3, ask="ratings", language="Portuguese (Brazil)", knowledge=KNOWLEDGE,
                                  model="", errors="x", trail=["a"], intent="pack"),
        ]

    def test_a_pack_prompt_asks_for_english_text_in_the_file_and_the_explanation_in_the_persons_language(self):
        for text in self._prompts():
            self.assertIn("explanation in Portuguese (Brazil)", text)
            self.assertIn("in English, whatever language I write in", text)
            self.assertNotIn("Write every user-visible label of the app", text)

    def test_the_submission_sentences_follow_the_persons_language_but_an_english_prompt_is_unchanged(self):
        # Owner's real round: "A IA presumiu: Imported contacts ..." -- English inside a Portuguese frame.
        sentence = "Write every sentence you put in npdev-submission.json (assumptions, securityChanges, couldNotExpress) in Portuguese (Brazil) too."
        for text in self._prompts():
            self.assertIn(sentence, text)
        english = rp.compose_round1(P, code="K7Q2", intent="create", ask="A shop", language="English", knowledge=KNOWLEDGE)
        self.assertNotIn("couldNotExpress) in", english)
        app_pt = rp.compose_round1(P, code="K7Q2", intent="create", ask="A shop", language="Portuguese (Brazil)", knowledge=KNOWLEDGE)
        self.assertIn(sentence, app_pt)

    def test_an_app_prompt_still_asks_for_labels_in_the_persons_language(self):
        text = rp.compose_round1(P, code="K7Q2", intent="create", ask="A shop", language="Portuguese (Brazil)", knowledge=KNOWLEDGE)
        self.assertIn("Write every user-visible label of the app (ui.label, enum display labels, page and menu titles) in Portuguese (Brazil)", text)


class ComposeTests(unittest.TestCase):
    def test_every_prompt_is_detected_as_echo(self):
        prompts = [
            rp.compose_round1(P, code="K7Q2", intent="create", ask="A shop", language="Portuguese (Brazil)", knowledge=KNOWLEDGE),
            rp.compose_round1(P, code="K7Q2", intent="change", ask="Add phone", language="English", knowledge=KNOWLEDGE, model=MODEL),
            rp.compose_round1(P, code="K7Q2", intent="fix", ask="", language="English", knowledge=KNOWLEDGE, model=MODEL, errors="boom"),
            rp.compose_same_chat(P, code="K7Q2", rnd=2, outcome="NEEDS_FIX", errors="x"),
            rp.compose_fresh_chat(P, code="K7Q2", rnd=3, ask="A shop", language="English", knowledge=KNOWLEDGE,
                                  model=MODEL, errors="x", trail=["missing id field"]),
        ]
        for text in prompts:
            result = ri.ingest_text(text, session="K7Q2", expected_round=1, policy=POLICY)
            self.assertEqual(result["outcome"], ri.PROMPT_ECHO)

    def test_follow_ups_only_for_ai_fixable_outcomes(self):
        for outcome in ("NEEDS_FIX", "TRUNCATED", "ELIDED", "BAD_JSON", "PARTIAL", "FILE_LINK_ONLY", "NO_FILES"):
            self.assertIsNotNone(rp.compose_same_chat(P, code="K7Q2", rnd=2, outcome=outcome))
        for outcome in ("QUESTIONS", "LIMIT_REACHED", "STALE_ROUND", "WRONG_SESSION", "PROMPT_ECHO", "READY"):
            self.assertIsNone(rp.compose_same_chat(P, code="K7Q2", rnd=2, outcome=outcome))

    def test_fresh_chat_uses_slim_knowledge(self):
        text = rp.compose_fresh_chat(P, code="K7Q2", rnd=3, ask="A", language="English", knowledge=KNOWLEDGE,
                                     model=MODEL, errors="e", trail=[])
        self.assertNotIn("Golden example", text)
        self.assertIn("...contract...", text)

    def test_a_perfect_answer_to_round_one_parses(self):
        manifest = json.dumps({"request": "A shop", "renames": [], "deliberateRemovals": [], "securityChanges": [],
                               "couldNotExpress": [], "assumptions": []})
        fence = "`" * 3
        answer = (f"NPDEV-BEGIN K7Q2-1\nDone.\nNPDEV-FILE model.json\n{fence}json\n{MODEL}\n{fence}\n"
                  f"NPDEV-FILE npdev-submission.json\n{fence}json\n{manifest}\n{fence}\nNPDEV-END K7Q2-1 files=2\n")
        self.assertEqual(ri.ingest_text(answer, session="K7Q2", expected_round=1, policy=POLICY)["outcome"], ri.PARSED)

    def test_round1_overhead_without_knowledge_stays_small(self):
        """Everything except the knowledge bundle and the user's text: keep it under ~3.5 KB so the
        measured ~16.7 KB bundle stays the bulk of the prompt (free-tier budgets, plan 4.5)."""
        text = rp.compose_round1(P, code="K7Q2", intent="create", ask="", language="English", knowledge="")
        self.assertLess(len(text.encode("utf-8")), 3500)


BUNDLE = (
    "# NPDev core authoring context\n...contract...\n"
    "## Concepts\nkeep: concepts\n"
    "## Totals, reports and reactions\ndrop: totals\n"
    "## Use a published pack\ndrop: use a pack\n"
    "## Pack catalog\ndrop: catalog\n"
    "## Invariants\nkeep: invariants\n"
    "## Golden example: one\ndrop: golden one\n{...}\n"
    "## Golden example: two\ndrop: golden two\n"
    "=== end of bundle ===\n"
)


class TrimForChangeTests(unittest.TestCase):
    """Experiment C part 3 (2026-12-17, c3-1 and c3-2): cutting these four sections from a CHANGE prompt saved 30-37% of the
    input tokens on three asks (theme; theme + page + menu + sample data; a new field) with 6 of 6 answers READY in round 1 and
    no invariant lost. create, fix and pack were not measured, so they keep the whole bundle."""

    def test_the_four_start_an_app_sections_go_and_nothing_else(self):
        text = rp.trim_for_change(BUNDLE)
        for dropped in ("drop: totals", "drop: use a pack", "drop: catalog", "drop: golden one", "drop: golden two"):
            self.assertNotIn(dropped, text)
        for kept in ("...contract...", "keep: concepts", "keep: invariants", "=== end of bundle ==="):
            self.assertIn(kept, text)

    def test_a_change_round_one_carries_the_trimmed_bundle_and_the_model(self):
        text = rp.compose_round1(P, code="K7Q2", intent="change", ask="Add phone", language="English", knowledge=BUNDLE, model=MODEL)
        self.assertNotIn("drop:", text)
        self.assertIn("keep: invariants", text)
        self.assertIn('"namespace": "t.x"', text)

    def test_create_fix_and_pack_keep_the_whole_bundle(self):
        cases = (("create", {}), ("fix", {"model": MODEL, "errors": "boom"}), ("pack", {}))
        for intent, extra in cases:
            text = rp.compose_round1(P, code="K7Q2", intent=intent, ask="A", language="English", knowledge=BUNDLE, **extra)
            for kept in ("drop: totals", "drop: catalog", "drop: golden one"):
                self.assertIn(kept, text, intent)

    def test_a_bundle_without_those_sections_comes_back_unchanged(self):
        plain = "# NPDev core authoring context\n...contract...\n## Concepts\nkeep: concepts\n=== end of bundle ===\n"
        self.assertEqual(rp.trim_for_change(plain), plain)


if __name__ == "__main__":
    unittest.main()
