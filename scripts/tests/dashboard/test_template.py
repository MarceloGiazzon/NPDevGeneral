#!/usr/bin/env python3
"""Checks on the page template that a browser test would only catch late (dashboard plan F4).

* the JS readiness port and readiness.py agree: the cases embedded in the template (`id="selftest-cases"`) are fed
  through readiness.py here and through the JS port when the page opens with ?selftest=1;
* every string key the template asks for exists in ui-strings.json in BOTH languages;
* the page loads nothing from the network and keeps its single data placeholder.

Run: python scripts/tests/dashboard/test_template.py
"""
from __future__ import annotations

import json
import re
import sys
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(REPO / "scripts" / "dashboard"))

import readiness as rd  # noqa: E402

TEMPLATE = (REPO / "scripts" / "dashboard" / "template" / "dashboard.html").read_text(encoding="utf-8")
STRINGS = json.loads((REPO / "ledger" / "dashboard" / "ui-strings.json").read_text(encoding="utf-8"))

# keys built at run time: prefix -> the values the template can append (kept next to the code that builds them)
DYNAMIC = {
    "kind.": ["bug", "gap", "partial", "error", "boundary", "task", "decision", "criterion"],
    "state.": list(rd.STATES),
    "exists.": ["present", "partial", "absent", "unverified"],
    "queue.": ["ai", "owner", "blocked"],
    "pillar.": ["evolution", "capabilities", "philosophy"],
}


class SelfTestParity(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        m = re.search(r'<script id="selftest-cases" type="application/json">(.*?)</script>', TEMPLATE, re.S)
        assert m, "selftest-cases block missing from the template"
        cls.cases = json.loads(m.group(1))

    def test_there_are_at_least_the_five_required_cases(self):
        names = {c["name"] for c in self.cases}
        for need in ("weighted-with-partial", "unknown-excluded", "stale-zero", "blocking-caps", "blocking-unknown-caps"):
            self.assertIn(need, names)

    def test_expected_values_are_what_readiness_py_computes(self):
        for case in self.cases:
            got = rd.milestone_score(case["criteria"])
            for key, want in case["expect"].items():
                self.assertEqual(got[key], want, f"{case['name']}: {key}")

    def test_the_js_port_keeps_the_same_constants(self):
        self.assertIn(f"var CAP = {rd.CAP},", TEMPLATE)
        for state, value in rd.STATE_VALUE.items():
            self.assertRegex(TEMPLATE, rf"\b{state}: {value:g}\b")
        self.assertIn('RED = ["partial", "unmet", "stale", "unknown"]', TEMPLATE)
        self.assertEqual(rd.RED_STATES, ("partial", "unmet", "stale", "unknown"))
        self.assertIn("pyRound", TEMPLATE)  # Python's round() is half-to-even; Math.round is not


class StringKeys(unittest.TestCase):
    def test_both_languages_carry_the_same_keys(self):
        self.assertEqual(sorted(STRINGS["en"]), sorted(STRINGS["pt"]))

    def test_every_static_key_exists(self):
        keys = set(re.findall(r'\bt\("([a-zA-Z][\w.-]*\.[\w-]+)"', TEMPLATE))
        self.assertGreater(len(keys), 40)
        missing = sorted(k for k in keys if k not in STRINGS["en"])
        self.assertEqual(missing, [], "string keys used by the template but absent from ui-strings.json")

    def test_every_dynamic_key_family_exists(self):
        for prefix, values in DYNAMIC.items():
            for value in values:
                self.assertIn(prefix + value, STRINGS["en"], prefix + value)

    def test_blocker_types_all_have_a_label(self):
        schema = json.loads((REPO / "schemas" / "dashboard" / "dashboard-status.schema.json").read_text(encoding="utf-8"))
        text = json.dumps(schema)
        types = set(re.findall(r'"(owner-decision|owner-act|ai-credits|ai-paused|ai-quota|external-service|missing-asset|red-gate|red-ci|hardware|time-window|dependency|other)"', text))
        self.assertTrue(types, "no blocker types found in the status schema")
        for blocker in types:
            self.assertIn("blocker." + blocker, STRINGS["en"], blocker)

    def test_portuguese_texts_are_not_english_copies(self):
        same = [k for k, v in STRINGS["en"].items() if STRINGS["pt"][k] == v and len(v) > 24]
        self.assertEqual(same, [], "long texts identical in English and Portuguese (untranslated?)")


class OfflinePage(unittest.TestCase):
    def test_single_data_placeholder(self):
        self.assertEqual(TEMPLATE.count("/*__DASHBOARD_DATA__*/"), 1)

    def test_nothing_is_loaded_from_the_network(self):
        self.assertIsNone(re.search(r'(src|href)="https?://', TEMPLATE), "external resource in the template")
        self.assertNotIn("@import", TEMPLATE)
        self.assertNotRegex(TEMPLATE, r"fetch\(|XMLHttpRequest|new WebSocket")

    def test_no_drive_letter_in_the_template(self):
        self.assertIsNone(re.search(r"\b[A-Za-z]:[\\/]", TEMPLATE))


if __name__ == "__main__":
    unittest.main(verbosity=1)
