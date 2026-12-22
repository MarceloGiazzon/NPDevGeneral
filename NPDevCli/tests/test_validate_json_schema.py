"""Tests for validate_json_schema's REG-165 fix: a crashed validator subprocess must surface its
own stderr instead of reading as an unexplained "0 errors, still failed", and a present-but-broken
node_modules/ajv install must self-heal instead of being silently trusted.

Stdlib-only (unittest + unittest.mock), matching this repo's convention for CLI-adjacent tests.
    python -m unittest NPDevCli.tests.test_validate_json_schema -v
"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import npdev_cli  # noqa: E402


class _FakeCompletedProcess:
    def __init__(self, stdout: str, stderr: str, returncode: int):
        self.stdout = stdout
        self.stderr = stderr
        self.returncode = returncode


def _install_validator_deps(node_modules: Path) -> None:
    """The layout a real `npm install` leaves for this validator: ajv 8.x declares `main:
    dist/ajv.js` and ships NO index.js; ajv-formats 3.x declares `main: dist/index.js`."""
    for package, main, files in (
        ("ajv", "dist/ajv.js", ("dist/ajv.js", "dist/2020.js")),
        ("ajv-formats", "dist/index.js", ("dist/index.js",)),
    ):
        package_dir = node_modules / package
        package_dir.mkdir(parents=True, exist_ok=True)
        (package_dir / "package.json").write_text(json.dumps({"name": package, "main": main}), encoding="utf-8")
        for name in files:
            (package_dir / name).parent.mkdir(parents=True, exist_ok=True)
            (package_dir / name).write_text("// stub\n", encoding="utf-8")


class ValidatorDepsReadyTest(unittest.TestCase):
    """The decision `validate_json_schema` makes before running `npm install`: it used to test for
    node_modules/ajv/index.js, which ajv does not ship, so `npm install` ran on EVERY call."""

    def test_a_real_install_layout_is_ready_and_has_no_index_js(self):
        with tempfile.TemporaryDirectory() as tmp:
            node_modules = Path(tmp) / "node_modules"
            _install_validator_deps(node_modules)
            self.assertFalse((node_modules / "ajv" / "index.js").exists())
            self.assertTrue(npdev_cli._json_schema_validator_deps_ready(node_modules))

    def test_missing_or_interrupted_installs_are_not_ready(self):
        with tempfile.TemporaryDirectory() as tmp:
            node_modules = Path(tmp) / "node_modules"
            self.assertFalse(npdev_cli._json_schema_validator_deps_ready(node_modules), "no node_modules")
            (node_modules / "ajv").mkdir(parents=True)
            (node_modules / "ajv" / "LICENSE").write_text("MIT\n", encoding="utf-8")
            self.assertFalse(npdev_cli._json_schema_validator_deps_ready(node_modules), "LICENSE only (REG-165)")

    def test_a_package_whose_declared_entry_file_is_missing_is_not_ready(self):
        for missing in ("ajv/dist/ajv.js", "ajv/dist/2020.js", "ajv-formats/dist/index.js",
                        "ajv-formats/package.json"):
            with self.subTest(missing=missing), tempfile.TemporaryDirectory() as tmp:
                node_modules = Path(tmp) / "node_modules"
                _install_validator_deps(node_modules)
                (node_modules / missing).unlink()
                self.assertFalse(npdev_cli._json_schema_validator_deps_ready(node_modules))

    def test_the_entry_comes_from_the_package_main_not_from_a_guessed_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            node_modules = Path(tmp) / "node_modules"
            _install_validator_deps(node_modules)
            (node_modules / "ajv-formats" / "package.json").write_text(
                json.dumps({"main": "lib/entry"}), encoding="utf-8")
            self.assertFalse(npdev_cli._json_schema_validator_deps_ready(node_modules))
            (node_modules / "ajv-formats" / "lib").mkdir()
            (node_modules / "ajv-formats" / "lib" / "entry.js").write_text("//\n", encoding="utf-8")  # implied .js
            self.assertTrue(npdev_cli._json_schema_validator_deps_ready(node_modules))


class ValidateJsonSchemaInstallDecisionTest(unittest.TestCase):
    """validate_json_schema runs `npm install` only when the dependencies are not really there."""

    def _run(self, install_deps: bool) -> list:
        install_calls = []

        def fake_run(cmd, **kwargs):
            if "install" in cmd:
                install_calls.append(cmd)
                return _FakeCompletedProcess("", "", 0)
            return _FakeCompletedProcess('{"status": "passed"}', "", 0)

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            validator_root = root / "scripts" / "quality" / "json-schema-validator"
            validator_root.mkdir(parents=True)
            (validator_root / "validate-json-schema.mjs").write_text("// stub\n", encoding="utf-8")
            if install_deps:
                _install_validator_deps(validator_root / "node_modules")
            schema, instance = root / "schema.json", root / "instance.json"
            schema.write_text("{}", encoding="utf-8")
            instance.write_text("{}", encoding="utf-8")
            with patch.object(npdev_cli, "repo_root", return_value=root), \
                 patch.object(npdev_cli.shutil, "which", return_value="npm"), \
                 patch.object(subprocess, "run", side_effect=fake_run):
                npdev_cli.validate_json_schema(schema, instance)
        return install_calls

    def test_no_npm_install_when_the_dependencies_are_installed(self):
        self.assertEqual([], self._run(install_deps=True))

    def test_npm_install_runs_once_when_they_are_not(self):
        self.assertEqual(1, len(self._run(install_deps=False)))

    def test_validation_errors_are_a_distinct_error_type_from_a_crashed_validator(self):
        """`validate model --structural-only` exits 2 for the first (ran, reported errors) and 1 for the
        second (tooling failure); both stay CliError for every other caller."""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            validator_root = root / "scripts" / "quality" / "json-schema-validator"
            validator_root.mkdir(parents=True)
            (validator_root / "validate-json-schema.mjs").write_text("// stub\n", encoding="utf-8")
            _install_validator_deps(validator_root / "node_modules")
            schema, instance = root / "schema.json", root / "instance.json"
            schema.write_text("{}", encoding="utf-8")
            instance.write_text("{}", encoding="utf-8")
            reported = _FakeCompletedProcess(
                '{"status": "failed", "errors": [{"path": "/a", "keyword": "required", "message": "m"}]}', "", 1)
            crashed = _FakeCompletedProcess("", "Error: Cannot find package 'ajv'\n", 1)
            silent = _FakeCompletedProcess("", "", 1)
            with patch.object(npdev_cli, "repo_root", return_value=root):
                with patch.object(subprocess, "run", return_value=reported):
                    with self.assertRaises(npdev_cli.ModelSchemaInvalid):
                        npdev_cli.validate_json_schema(schema, instance)
                for tooling in (crashed, silent):
                    with patch.object(subprocess, "run", return_value=tooling):
                        with self.assertRaises(npdev_cli.CliError) as ctx:
                            npdev_cli.validate_json_schema(schema, instance)
                        self.assertNotIsInstance(ctx.exception, npdev_cli.ModelSchemaInvalid)
            self.assertTrue(issubclass(npdev_cli.ModelSchemaInvalid, npdev_cli.CliError))


class ValidateJsonSchemaCrashDetailTest(unittest.TestCase):
    """A crashed subprocess (empty stdout) must surface stderr, not a bare, unexplained failure."""

    def test_empty_stdout_with_stderr_surfaces_the_crash_text(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            validator_root = root / "scripts" / "quality" / "json-schema-validator"
            _install_validator_deps(validator_root / "node_modules")
            (validator_root / "validate-json-schema.mjs").write_text("// stub\n", encoding="utf-8")
            schema = root / "schema.json"
            instance = root / "instance.json"
            schema.write_text("{}", encoding="utf-8")
            instance.write_text("{}", encoding="utf-8")

            crash_stderr = (
                "file:///validate-json-schema.mjs:1\nError: Cannot find package 'ajv'\n"
                "    at some/stack/frame\n"
            )

            with patch.object(npdev_cli, "repo_root", return_value=root), \
                 patch.object(subprocess, "run", return_value=_FakeCompletedProcess("", crash_stderr, 1)):
                with self.assertRaises(npdev_cli.CliError) as ctx:
                    npdev_cli.validate_json_schema(schema, instance)

            message = str(ctx.exception)
            self.assertIn("validator subprocess crashed", message)
            self.assertIn("Cannot find package 'ajv'", message)

    def test_real_validation_failure_still_reports_field_detail_not_stderr(self):
        """A genuine schema failure (real errors[], clean exit) must keep reporting field-level
        detail -- the stderr fallback must never mask real validation output."""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            validator_root = root / "scripts" / "quality" / "json-schema-validator"
            _install_validator_deps(validator_root / "node_modules")
            (validator_root / "validate-json-schema.mjs").write_text("// stub\n", encoding="utf-8")
            schema = root / "schema.json"
            instance = root / "instance.json"
            schema.write_text("{}", encoding="utf-8")
            instance.write_text("{}", encoding="utf-8")

            stdout = (
                '{"status": "failed", "errors": '
                '[{"path": "/concepts/0/name", "keyword": "required", "message": "is missing"}]}'
            )

            with patch.object(npdev_cli, "repo_root", return_value=root), \
                 patch.object(subprocess, "run", return_value=_FakeCompletedProcess(stdout, "", 1)):
                with self.assertRaises(npdev_cli.CliError) as ctx:
                    npdev_cli.validate_json_schema(schema, instance)

            message = str(ctx.exception)
            self.assertIn("/concepts/0/name", message)
            self.assertNotIn("validator subprocess crashed", message)


class ValidateJsonSchemaSelfHealTest(unittest.TestCase):
    """A present-but-broken node_modules/ajv (no index.js) must trigger a reinstall, not be
    silently trusted as already-installed."""

    def test_corrupted_ajv_install_triggers_npm_install(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            validator_root = root / "scripts" / "quality" / "json-schema-validator"
            corrupted_ajv_dir = validator_root / "node_modules" / "ajv"
            corrupted_ajv_dir.mkdir(parents=True)
            (corrupted_ajv_dir / "LICENSE").write_text("MIT\n", encoding="utf-8")
            (validator_root / "validate-json-schema.mjs").write_text("// stub\n", encoding="utf-8")
            schema = root / "schema.json"
            instance = root / "instance.json"
            schema.write_text("{}", encoding="utf-8")
            instance.write_text("{}", encoding="utf-8")

            install_calls = []

            def fake_run(cmd, **kwargs):
                if "install" in cmd:
                    install_calls.append(cmd)
                    return _FakeCompletedProcess("", "", 0)
                return _FakeCompletedProcess('{"status": "passed"}', "", 0)

            with patch.object(npdev_cli, "repo_root", return_value=root), \
                 patch.object(npdev_cli.shutil, "which", return_value="npm"), \
                 patch.object(subprocess, "run", side_effect=fake_run):
                npdev_cli.validate_json_schema(schema, instance)

            self.assertEqual(len(install_calls), 1, "a corrupted ajv install must trigger exactly one npm install")


if __name__ == "__main__":
    unittest.main()
