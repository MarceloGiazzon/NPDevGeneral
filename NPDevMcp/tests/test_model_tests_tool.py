"""`npdev_test_model` and the taught example (fixtures/model-tests): what an AI is told about model tests must be
what the runner does. The CLI is mocked here; the fixture runs for real in run-fast-gate.ps1.

Stdlib-only: python -m unittest discover -s NPDevMcp/tests
"""

from __future__ import annotations

import ast
import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import server  # noqa: E402

FIXTURE = Path(__file__).resolve().parent / "fixtures" / "model-tests"
CARD = ROOT / "NPDevMcp" / "knowledge" / "cards" / "recipe-model-tests.json"

GOOD = {"name": "t", "when": {"flow": "F"}, "then": [{"path": "$.ok", "equals": True}]}


def _payload(result: dict) -> dict:
    return json.loads(result["content"][0]["text"])


class ModelTestsToolTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.dir = Path(self._tmp.name)

    def _write(self, **scenarios) -> None:
        for name, scenario in scenarios.items():
            (self.dir / f"{name}.scenario.json").write_text(json.dumps(scenario), encoding="utf-8")

    def _call(self) -> dict:
        return server.tool_test_model({"model_path": "/m/model.json", "scenarios": str(self.dir)})

    def _run(self, rows: list[dict], observed: dict[str, dict]) -> tuple[dict, list[str]]:
        observed_file = self.dir / "observed.json"
        observed_file.write_text(json.dumps(
            {"scenarios": [{"file": f, "observed": o} for f, o in observed.items()]}), encoding="utf-8")
        report = {"ok": True, "boot": {"ok": True, "observedFile": str(observed_file)}, "scenarios": rows}
        with patch.object(server, "run_cli", return_value={"ok": True, "stdout": json.dumps(report)}) as cli:
            result = self._call()
        self.assertFalse(result["isError"], result)
        return _payload(result), cli.call_args.args[0]

    def test_shape_faults_are_refused_before_the_runner_starts(self):
        self._write(a={**GOOD, "then": []},
                    b={**GOOD, "then": [{"path": "$.ok", "contains": "x"}]},
                    c={**GOOD, "when": {"save": "Expense"}},
                    d={**GOOD, "then": [{"path": "ok", "equals": True}]},
                    e=GOOD)
        (self.dir / "f.scenario.json").write_text("{", encoding="utf-8")
        with patch.object(server, "run_cli") as cli:
            result = self._call()
        cli.assert_not_called()
        self.assertTrue(result["isError"])
        self.assertEqual([f"{n}.scenario.json" for n in "abcdf"], sorted(_payload(result)["invalidTests"]))

    def test_no_test_files_and_missing_arguments_are_errors(self):
        with patch.object(server, "run_cli") as cli:
            self.assertTrue(self._call()["isError"])
            self.assertTrue(server.tool_test_model({"model_path": "/m/model.json"})["isError"])
        cli.assert_not_called()

    def test_runs_in_process_and_reports_every_pass(self):
        self._write(a=GOOD)
        payload, argv = self._run([{"file": "a.scenario.json", "outcome": "PASS", "assertions": []}],
                                  {"a.scenario.json": {"ok": True, "failureMessage": None}})
        self.assertEqual(["acceptance", "run", "--in-process", "--model", "/m/model.json",
                          "--scenarios", str(self.dir)], argv)
        self.assertEqual((True, 1, 0), (payload["ok"], payload["passed"], payload["notPassed"]))

    def test_a_refusal_test_that_never_reached_the_rule_is_not_a_pass(self):
        refusal = {**GOOD, "then": [{"path": "$.ok", "equals": False}]}
        self._write(typo=refusal, stub=refusal, real=refusal)
        row = {"outcome": "PASS", "assertions": [{"path": "$.ok", "passed": True}]}
        payload, _ = self._run(
            [{"file": f"{n}.scenario.json", **row} for n in ("typo", "stub", "real")],
            {"typo.scenario.json": {"failureMessage": "Flow not found: Aprove"},
             "stub.scenario.json": {"failureMessage": 'in-process acceptance: no stubs["persistence.save"] in the scenario'},
             "real.scenario.json": {"failureMessage": "Concept Gateway denied row-level write access for concept Expense"}})
        self.assertFalse(payload["ok"])
        self.assertEqual(["INVALID", "INVALID", "PASS"], [t["outcome"] for t in payload["tests"]])

    def test_an_unapproved_failure_still_makes_the_run_not_ok(self):
        # The CLI leaves unapproved tests out of its verdict (ok: true above); the author must still see the failure.
        self._write(a=GOOD)
        payload, _ = self._run(
            [{"file": "a.scenario.json", "approved": False, "outcome": "FAIL", "error": None, "assertions": [
                {"path": "$.ok", "operator": "equals", "expected": True, "actual": False, "passed": False}]}],
            {"a.scenario.json": {"failureMessage": "why it failed"}})
        self.assertFalse(payload["ok"])
        self.assertEqual("why it failed", payload["tests"][0]["failureMessage"])
        self.assertEqual([{"path": "$.ok", "operator": "equals", "expected": True, "actual": False}],
                         payload["tests"][0]["failed"])

    def test_only_skipped_tests_is_not_ok(self):
        self._write(a={**GOOD, "when": {"method": "GET", "path": "/api/concepts/x"}})
        payload, _ = self._run([{"file": "a.scenario.json", "outcome": "SKIPPED", "error": "http"}], {})
        self.assertEqual((False, 1), (payload["ok"], payload["skipped"]))

    def test_a_runner_that_did_not_start_is_an_error(self):
        self._write(a=GOOD)
        report = {"ok": False, "boot": {"ok": False, "error": "Model validation failed: x"}, "scenarios": []}
        with patch.object(server, "run_cli", return_value={"ok": True, "stdout": json.dumps(report)}):
            result = self._call()
        self.assertTrue(result["isError"])
        self.assertIn("Model validation failed", result["content"][0]["text"])

    def test_operators_are_the_runners_own(self):
        source = (ROOT / "NPDevCli" / "npdev_cli.py").read_text(encoding="utf-8")
        line = next(x for x in source.splitlines() if x.startswith("_ACCEPTANCE_OPERATORS"))
        self.assertEqual(server.TEST_OPERATORS, ast.literal_eval(line.split("=", 1)[1].strip()))


class TaughtExampleTest(unittest.TestCase):
    """The card shows the fixture's own files, so a change to one without the other fails here."""

    def test_the_fixture_tests_are_well_formed(self):
        files = sorted((FIXTURE / "tests").glob("*.scenario.json"))
        self.assertGreaterEqual(len(files), 3)
        for file in files:
            self.assertEqual([], server._test_file_problems(json.loads(file.read_text(encoding="utf-8"))), file.name)

    def test_the_card_shows_the_fixture_tests_verbatim(self):
        body = json.loads(CARD.read_text(encoding="utf-8"))["body"]
        blocks = [json.loads(part.split("```")[0]) for part in body.split("```json\n")[1:]]
        fixtures = [json.loads(f.read_text(encoding="utf-8"))
                    for f in sorted((FIXTURE / "tests").glob("*.scenario.json"))]
        for fixture in fixtures:  # approved so that the gate counts them; an author leaves the key to the owner
            self.assertIs(True, fixture.pop("approved"))
        self.assertGreaterEqual(len(blocks), 2)
        for block in blocks:
            self.assertIn(block, fixtures)


class ConfigSchemaTest(unittest.TestCase):
    """The generator validates config.json against NPDevContract/schemas/config.schema.json and refuses the
    ai-generator-config.v1 shape, so no tool may teach that shape."""

    def test_get_schema_config_is_the_one_the_generator_enforces(self):
        served = _payload(server.tool_get_schema({"schema_name": "config"}))
        real = json.loads((ROOT / "NPDevContract" / "schemas" / "config.schema.json").read_text(encoding="utf-8"))
        self.assertEqual(real, served)
        self.assertNotIn("config", _payload(server.tool_list_schemas({}))["aliases"])

    def test_no_tool_offers_the_refused_shape(self):
        self.assertNotIn("ai-generator-config", json.dumps(server.TOOLS))


if __name__ == "__main__":
    unittest.main()
