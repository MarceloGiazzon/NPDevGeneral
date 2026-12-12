"""The seed audit against the cases it SHARES with Mockuper's self-critique (Mockuper M25, owner decision D3, 2026-12-11).

`fixtures/seed_audit/critic-cases.json` is a copy of Mockuper's `tests/fixtures/critic-cases.json`; Mockuper's `tests/test_critic.py`
checks its own copy of the rules against the same cases. A rule changed on one side must change on the other and in both files.
"""

from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path

CLI_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CLI_DIR))
import npdev_seed_audit as audit  # noqa: E402

CASES = json.loads((Path(__file__).resolve().parent / "fixtures" / "seed_audit" / "critic-cases.json").read_text(encoding="utf-8"))
# the signals Mockuper's text rule returns (group A); the audit's column-level text signals are compared in their own cases
SHARED_TEXT = {"junk", "placeholder", "lorem", "mojibake", "secret", "email", "cpf", "cnpj", "cpf_cnpj", "phone", "cep", "plate", "pix"}


def text_signals(column: str, values: list[str]) -> list[dict]:
    found: list[dict] = []
    audit.check_text_column(found, "t", column, {"type": "string", "maxLength": 200}, values, "pt_BR")
    return found


class SharedCriticCases(unittest.TestCase):
    def test_text_cases(self):
        for case in CASES["text"]:
            with self.subTest(column=case["column"], value=case["value"]):
                got = sorted({f["signal"] for f in text_signals(case["column"], [case["value"]])} & SHARED_TEXT)
                self.assertEqual(got, sorted(case["signals"]))

    def test_sequence_cases(self):
        for case in CASES["sequence"]:
            with self.subTest(column=case["column"], flagged=case["flagged"]):
                got = any(f["signal"] == "sequence" for f in text_signals(case["column"], case["values"]))
                self.assertIs(got, case["flagged"])

    def test_pair_cases(self):
        for case in CASES["pairs"]:
            early, late = case["columns"]
            with self.subTest(columns=case["columns"]):
                found: list[dict] = []
                props = {early: {"type": "string"}, late: {"type": "string"}}
                rows = [{"body": {early: "2026-02-01", late: "2026-01-01"}}]
                audit.check_pairs(found, "t", props, rows)
                got = [*found[0]["column"].split("/"), found[0]["signal"]] if found else None
                expected = case["pair"]
                if expected and expected[2] == "range_order":   # numbers, not dates, for a min/max pair
                    found = []
                    audit.check_pairs(found, "t", props, [{"body": {early: 9, late: 1}}])
                    got = [*found[0]["column"].split("/"), found[0]["signal"]] if found else None
                self.assertEqual(got, expected)


if __name__ == "__main__":
    unittest.main()
