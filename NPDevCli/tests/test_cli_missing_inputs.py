"""A missing model / config file is a clean, named error -- not a traceback, not a 61 s Gradle start,
and not a message about some other file.

Found by the 2026-12-21 improvement swarm (report 12, M4 + Q3): `validate model --structural-only
/nonexistent/model.json` ended in a Python traceback; `dev --model /nonexistent/model.json` said
CONFIG_NOT_FOUND ("no config.json beside the model (/nonexistent)"); `generate app` with bad paths spent
~61 s inside Gradle before `java.io.IOException: Config file not found`. And the same defect ("the schema
validator found errors") exited 1 under `--structural-only` but 2 under the full `validate model`.

Exit-code rule the CLI already follows (main(), run_author_diff_gate, run_app): 0 = ok; 2 = the command
ran and reported a real problem in what it was given (validation errors, a diagnosed run failure);
1 = a refusal / usage problem (a missing file, a broken toolchain) or an unexpected error.

Run with:
    python -m unittest NPDevCli.tests.test_cli_missing_inputs -v
"""

from __future__ import annotations

import argparse
import contextlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402


def _main(argv: list[str]) -> tuple[int, str, str]:
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = npdev_cli.main(argv)
    return code, out.getvalue(), err.getvalue()


class MissingModelFileTest(unittest.TestCase):
    def test_resolve_split_model_raises_a_named_error_not_file_not_found(self):
        with tempfile.TemporaryDirectory() as tmp:
            missing = Path(tmp) / "nope" / "model.json"
            with self.assertRaises(npdev_cli.CliError) as ctx:
                npdev_cli.resolve_split_model(missing)
            self.assertIn("model not found", str(ctx.exception))
            self.assertIn("model.json", str(ctx.exception))

            with self.assertRaises(npdev_cli.CliError) as ctx:
                npdev_cli.resolve_split_model(Path(tmp))
            self.assertIn("not a file", str(ctx.exception))

    def test_structural_only_on_a_missing_model_is_a_one_line_error_and_exit_1(self):
        with tempfile.TemporaryDirectory() as tmp:
            code, out, err = _main(["validate", "model", str(Path(tmp) / "missing.json"), "--structural-only"])
        self.assertEqual(1, code)
        self.assertEqual("", out)
        self.assertIn("npdev: model not found:", err)
        self.assertNotIn("Traceback", err)

    def test_full_validate_agrees_on_a_missing_model(self):
        with tempfile.TemporaryDirectory() as tmp:
            code, _, err = _main(["validate", "model", str(Path(tmp) / "missing.json")])
        self.assertEqual(1, code)
        self.assertIn("model not found", err)


class StructuralOnlyExitCodeTest(unittest.TestCase):
    """Schema errors in the model exit 2, like the full `validate model`; a broken toolchain exits 1."""

    def test_schema_errors_exit_2_and_say_so_in_json(self):
        invalid = npdev_cli.ModelSchemaInvalid("canonical model schema validation failed: /concepts/0 required")
        with mock.patch.object(npdev_cli, "validate_official_model", side_effect=invalid):
            code, out, err = _main(["validate", "model", "m.json", "--structural-only", "--json"])
        self.assertEqual(2, code)
        self.assertIn("schema validation failed", err)
        self.assertEqual(2, json.loads(out)["exitCode"])
        self.assertFalse(json.loads(out)["ok"])

    def test_a_missing_npm_or_crashed_validator_still_exits_1(self):
        broken = npdev_cli.CliError("npm is required to install the canonical JSON Schema validator dependencies")
        with mock.patch.object(npdev_cli, "validate_official_model", side_effect=broken):
            code, _, err = _main(["validate", "model", "m.json", "--structural-only"])
        self.assertEqual(1, code)
        self.assertIn("npm is required", err)

    def test_a_valid_model_still_exits_0(self):
        with mock.patch.object(npdev_cli, "validate_official_model", return_value=None):
            code, out, _ = _main(["validate", "model", "m.json", "--structural-only"])
        self.assertEqual(0, code)
        self.assertIn("schema validation passed", out)


class RunAppPathInferenceTest(unittest.TestCase):
    """`npdev dev` / `run app`: say WHICH file is missing and how to fix it."""

    def args(self, **values: object) -> argparse.Namespace:
        base = dict(model=None, config=None, output=None)
        base.update(values)
        return argparse.Namespace(**base)

    def test_a_missing_model_is_reported_as_the_model_not_as_a_missing_config(self):
        with tempfile.TemporaryDirectory() as tmp:
            missing = Path(tmp) / "nope" / "model.json"
            diagnostic = npdev_cli._infer_run_app_paths(self.args(model=str(missing)))
        self.assertEqual("MODEL_NOT_FOUND", diagnostic["code"])
        self.assertIn("model not found", diagnostic["message"])
        self.assertIn("model.json", diagnostic["message"])
        self.assertNotIn("config", diagnostic["message"].lower())

    def test_a_missing_config_names_the_file_it_looked_for_and_how_to_fix_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            model = Path(tmp) / "model.json"
            model.write_text("{}", encoding="utf-8")
            diagnostic = npdev_cli._infer_run_app_paths(self.args(model=str(model)))
        self.assertEqual("CONFIG_NOT_FOUND", diagnostic["code"])
        expected = str((Path(tmp).resolve() / "config.json"))
        self.assertIn(expected, diagnostic["message"])
        self.assertIn(expected, diagnostic["suggestedFix"])
        self.assertIn("--config", diagnostic["suggestedFix"])
        self.assertIn("npdev init", diagnostic["suggestedFix"])

    def test_an_explicit_config_that_does_not_exist_is_caught_here_too(self):
        with tempfile.TemporaryDirectory() as tmp:
            model = Path(tmp) / "model.json"
            model.write_text("{}", encoding="utf-8")
            diagnostic = npdev_cli._infer_run_app_paths(
                self.args(model=str(model), config=str(Path(tmp) / "other" / "config.json")))
        self.assertEqual("CONFIG_NOT_FOUND", diagnostic["code"])
        self.assertIn("config.json", diagnostic["message"])

    def test_both_present_infers_the_rest_as_before(self):
        with tempfile.TemporaryDirectory() as tmp:
            app = Path(tmp) / "my-app"
            app.mkdir()
            (app / "model.json").write_text("{}", encoding="utf-8")
            (app / "config.json").write_text("{}", encoding="utf-8")
            args = self.args(model=str(app / "model.json"))
            self.assertIsNone(npdev_cli._infer_run_app_paths(args))
            self.assertEqual(str(app.resolve() / "config.json"), str(Path(args.config).resolve()))
            self.assertEqual(str(app.resolve().parent / "my-app-app"), str(Path(args.output).resolve()))

    def test_dev_reports_the_missing_model_as_json_with_exit_2(self):
        with tempfile.TemporaryDirectory() as tmp:
            code, out, _ = _main(["dev", "--model", str(Path(tmp) / "model.json")])
        self.assertEqual(2, code)
        self.assertEqual("MODEL_NOT_FOUND", json.loads(out)["diagnostics"][0]["code"])


class GenerateChecksInputsBeforeGradleTest(unittest.TestCase):
    """`generate app` spent ~61 s starting Gradle before reporting a missing file."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name) / "clone"
        generator = self.root / "NPDevGenerator"
        generator.mkdir(parents=True)
        (generator / "gradlew").write_text("#!/bin/sh\n", encoding="utf-8")
        (generator / "gradlew.bat").write_text("@echo off\n", encoding="utf-8")
        (self.root / "NPDevRuntimeHost").mkdir()
        self.work = Path(self._tmp.name) / "work"
        self.work.mkdir()
        self.model = self.work / "model.json"
        self.model.write_text("{}", encoding="utf-8")
        self.config = self.work / "config.json"
        self.config.write_text("{}", encoding="utf-8")

    def args(self, model: Path, config: Path) -> argparse.Namespace:
        return argparse.Namespace(model=str(model), config=str(config), output=str(self.work / "app"),
                                  require_db_definition=False, web_assets=None)

    def no_process(self):
        boom = AssertionError("a child process (Gradle) must not start for a missing input file")
        return (mock.patch.object(npdev_cli.subprocess, "Popen", side_effect=boom),
                mock.patch.object(npdev_cli.subprocess, "run", side_effect=boom))

    def test_missing_model_raises_before_any_process_starts(self):
        popen, run = self.no_process()
        with mock.patch.object(npdev_cli, "repo_root", return_value=self.root), popen, run:
            with self.assertRaises(npdev_cli.CliError) as ctx:
                npdev_cli.run_generate(self.args(self.work / "missing" / "model.json", self.config))
        self.assertIn("model not found", str(ctx.exception))

    def test_missing_config_names_the_file_and_the_fix(self):
        popen, run = self.no_process()
        with mock.patch.object(npdev_cli, "repo_root", return_value=self.root), popen, run:
            with self.assertRaises(npdev_cli.CliError) as ctx:
                npdev_cli.run_generate(self.args(self.model, self.work / "gone" / "config.json"))
        message = str(ctx.exception)
        self.assertIn("config not found", message)
        self.assertIn("config.json", message)
        self.assertIn("--config", message)

    def test_the_captured_generate_that_dev_and_run_use_refuses_the_same_way(self):
        popen, run = self.no_process()
        with popen, run:
            ok, message = npdev_cli._generate_phase_captured(
                self.root, self.args(self.model, self.work / "gone" / "config.json"),
                self.work / "app", float("inf"))
        self.assertFalse(ok)
        self.assertIn("config not found", message)


if __name__ == "__main__":
    unittest.main()
