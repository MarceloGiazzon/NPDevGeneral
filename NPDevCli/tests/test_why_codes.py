"""`npdev why <validator code>`: every example is proven against the validator, and the lookup is honest.

The proof runs the real validator (the warm npdev-ai-tools.jar, else Gradle). Without the jar it is skipped rather
than starting one Gradle build per example.
"""

from __future__ import annotations

import argparse
import io
import json
import sys
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import redirect_stdout
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import npdev_cli  # noqa: E402
import npdev_why  # noqa: E402


def _validate(model: dict) -> list:
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "model.json"
        path.write_text(json.dumps(model, indent=1), encoding="utf-8")
        report = Path(tmp) / "report.json"
        npdev_cli.run_validate_semantic(path, report, quiet=True)
        return json.loads(report.read_text(encoding="utf-8"))["diagnostics"]


def _why(token: str, as_json: bool = False) -> tuple[int, str]:
    out = io.StringIO()
    with redirect_stdout(out):
        code = npdev_cli.run_why(argparse.Namespace(token=token, json=as_json))
    return code, out.getvalue()


@unittest.skipUnless(npdev_cli._default_ai_tools_jar() and npdev_cli.java_launcher(),
                     "no staged npdev-ai-tools.jar / java: the validator proof needs them")
class ExamplesAreProvenTest(unittest.TestCase):
    def test_every_wrong_example_raises_its_code_and_every_fixed_one_is_clean(self) -> None:
        codes = npdev_why.known_codes()
        self.assertGreater(len(codes), 15)
        with ThreadPoolExecutor(max_workers=4) as pool:
            results = {(c, w): pool.submit(_validate, npdev_why.model_of(c, w))
                       for c in codes for w in ("wrong", "fixed")}
        for code in codes:
            with self.subTest(code=code):
                wrong = results[(code, "wrong")].result()
                fixed = results[(code, "fixed")].result()
                self.assertIn(code, [d.get("code") for d in wrong])
                self.assertNotIn(code, [d.get("code") for d in fixed])
                self.assertEqual([], [d["message"] for d in fixed if d["severity"] == "error"])
                # and the wrong one says where
                raised = [d for d in wrong if d.get("code") == code]
                if code != "semantic_validation_warning":   # the no-roles warning is about the whole model
                    self.assertTrue(all("location" in d for d in raised), raised)


class LookupTest(unittest.TestCase):
    def test_code_help_key_and_case_all_resolve(self) -> None:
        for token in ("unknown_reference_target", "validation.semantic.unknown_reference_target",
                      "UNKNOWN_REFERENCE_TARGET", "'unknown_reference_target'"):
            self.assertEqual("unknown_reference_target", npdev_why.resolve_code(token), token)

    def test_why_prints_the_meaning_and_both_examples(self) -> None:
        code, output = _why("json_schema_required")
        self.assertEqual(0, code)
        for part in ("missing a property", "Fix:", "Wrong:", "Fixed:", "enumValues"):
            self.assertIn(part, output)

    def test_why_json_carries_the_runnable_examples(self) -> None:
        code, output = _why("validation.structural.json_schema_enum", as_json=True)
        payload = json.loads(output)
        self.assertEqual((0, True, "json_schema_enum"), (code, payload["ok"], payload["diagnostic"]["code"]))
        self.assertEqual("demo", payload["diagnostic"]["wrong"]["namespace"])

    def test_an_unexplained_code_says_so(self) -> None:
        code, output = _why("some_code_nobody_wrote_about")
        self.assertEqual(1, code)
        self.assertIn("no accepted boundary matches", output)
        self.assertIn("no explanation is written for it yet", output)
        code, output = _why("some_code_nobody_wrote_about", as_json=True)
        self.assertIn("unknown_reference_target", json.loads(output)["knownCodes"])

    def test_a_boundary_still_answers_first(self) -> None:
        npdev_cli._ACCEPTED_BOUNDARIES_CACHE = None
        code, output = _why("B13")
        self.assertEqual(0, code)
        self.assertTrue(output.startswith("B13 -- "), output[:80])

    def test_pointers_are_added_once_per_explained_code(self) -> None:
        report = {"diagnostics": [{"code": "json_schema_enum"}, {"code": "json_schema_enum"}, {"code": "nope"}]}
        self.assertEqual(1, npdev_why.add_pointers(report))
        self.assertEqual("npdev why json_schema_enum", report["diagnostics"][0]["why"])
        self.assertNotIn("why", report["diagnostics"][1])


if __name__ == "__main__":
    unittest.main()
