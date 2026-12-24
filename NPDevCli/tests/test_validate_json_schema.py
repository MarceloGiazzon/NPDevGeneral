"""Tests for validate_json_schema's REG-165 fix: a crashed validator subprocess must surface its
own stderr instead of reading as an unexplained "0 errors, still failed", and a present-but-broken
node_modules/ajv install must self-heal instead of being silently trusted.

Stdlib-only (unittest + unittest.mock), matching this repo's convention for CLI-adjacent tests.
    python -m unittest NPDevCli.tests.test_validate_json_schema -v
"""

from __future__ import annotations

import contextlib
import io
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


REPO = Path(__file__).resolve().parents[2]
_VALIDATOR = Path("scripts") / "quality" / "json-schema-validator"
_VALID_MODEL = {
    "dslVersion": "3.0.0",
    "namespace": "demo",
    "version": "1.0.0",
    "concepts": [{"name": "Task", "fields": [{"name": "id", "type": "uuid", "id": True},
                                             {"name": "title", "type": "string"}]}],
}
_INVALID_MODEL = {
    "dslVersion": "3.0.0",
    "namespace": "demo",
    "concepts": [{"name": "Task", "fields": [{"name": "id", "type": "uuid", "id": True},
                                             {"name": "title", "type": "no-such-type", "nmae": "x"},
                                             {"type": "string"}]}],
}


class StructuralOnlyWithoutNodePackagesTest(unittest.TestCase):
    """`validate model --structural-only` on a clone whose ajv packages are not installed: answered by the
    dependency-free validator, with nothing run and nothing written into the clone."""

    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.work = Path(tmp.name)
        self.clone = self.work / "clone"
        schema = self.clone / "NPDevContract" / "schemas" / "model.schema.json"
        schema.parent.mkdir(parents=True)
        schema.write_bytes((REPO / "NPDevContract" / "schemas" / "model.schema.json").read_bytes())
        wrapper = self.clone / _VALIDATOR / "validate-json-schema.mjs"
        wrapper.parent.mkdir(parents=True)
        wrapper.write_text("// stub\n", encoding="utf-8")

    def run_cli(self, model: dict, *extra: str) -> tuple[int, str, str]:
        path = self.work / "model.json"
        path.write_text(json.dumps(model, indent=2), encoding="utf-8")
        before = sorted(self.clone.rglob("*"))
        out, err = io.StringIO(), io.StringIO()
        with patch.object(npdev_cli, "repo_root", return_value=self.clone), \
             patch.object(subprocess, "run", side_effect=AssertionError("neither npm nor node may be started")), \
             contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = npdev_cli.main(["validate", "model", str(path), "--structural-only", *extra])
        self.assertEqual(before, sorted(self.clone.rglob("*")), "nothing is written into the clone")
        return code, out.getvalue(), err.getvalue()

    def with_a_pack(self, model: dict) -> dict:
        pack = self.work / "packs" / "p" / "pack.json"
        pack.parent.mkdir(parents=True, exist_ok=True)
        pack.write_text(json.dumps({"dslVersion": "3.0.0", "pack": "p", "version": "1.0.0", "namespace": "demo.p",
                                    "functions": [{"name": "areaBand", "returns": "integer", "body": "1"}]}),
                        encoding="utf-8")
        return {**model, "packs": [{"$ref": "packs/p/pack.json"}]}

    def test_the_name_composition_gives_a_pack_member_is_not_an_error(self):
        code, out, err = self.run_cli(self.with_a_pack(_VALID_MODEL))  # composed as p::areaBand
        self.assertEqual(code, 0, err)

    def test_a_real_error_in_a_composed_model_is_still_reported_alone(self):
        code, _, err = self.run_cli(self.with_a_pack(_INVALID_MODEL))
        self.assertEqual(code, 2, err)
        self.assertIn("must NOT have additional properties", err)
        self.assertNotIn("must match pattern", err)

    def test_a_valid_model_passes_with_the_usual_line_and_exit_0(self):
        code, out, err = self.run_cli(_VALID_MODEL)
        self.assertEqual(code, 0, err)
        self.assertIn("schema validation passed (semantic checks NOT run", out)

    def test_an_invalid_model_exits_2_with_the_same_report_shape(self):
        code, out, err = self.run_cli(_INVALID_MODEL, "--json")
        self.assertEqual(code, 2, err)
        self.assertIn("npdev: canonical model schema validation failed: / required: must have required property "
                      "'version'", err)
        self.assertIn("/concepts/0/fields/1 additionalProperties: must NOT have additional properties", err)
        self.assertIn("(allowed: 'string', 'uuid'", err)
        report = json.loads(out)
        self.assertEqual((report["ok"], report["exitCode"]), (False, 2))
        found = {d["code"]: d for d in report["diagnostics"]}
        self.assertEqual({"json_schema_required", "json_schema_enum", "json_schema_additionalproperties"}, set(found))
        extra_key = found["json_schema_additionalproperties"]
        self.assertEqual(extra_key["message"], "must NOT have additional properties: 'nmae'")
        self.assertEqual(extra_key["location"]["file"], "model.json")
        self.assertIn('"nmae"', extra_key["location"]["snippet"])

    def test_missing_node_uses_the_fallback_even_when_the_packages_are_there(self):
        _install_validator_deps(self.clone / _VALIDATOR / "node_modules")
        with patch.object(npdev_cli.shutil, "which", return_value=None):
            code, out, err = self.run_cli(_VALID_MODEL)
        self.assertEqual(code, 0, err)

    def test_installed_packages_and_node_still_mean_ajv(self):
        _install_validator_deps(self.clone / _VALIDATOR / "node_modules")
        with patch.object(npdev_cli.shutil, "which", return_value="node"):
            self.assertTrue(npdev_cli._node_validator_installed(self.clone))

    def test_schema_steps_are_taken_out_of_instance_paths(self):
        for raw, expected in (("/allOf[0]", "/"), ("/concepts/0/allOf[1]/name", "/concepts/0/name"),
                              ("/concepts/0/key<name>", "/concepts/0"), ("/a/0", "/a/0"), ("/", "/")):
            got = npdev_cli._as_ajv_error({"path": raw, "keyword": "minLength", "message": "m"})
            self.assertEqual(got["path"], expected, raw)

    def test_the_fallback_understands_every_keyword_of_the_model_schema(self):
        import npdev_jsonschema

        def keywords(node):
            if isinstance(node, list):
                for item in node:
                    yield from keywords(item)
            if not isinstance(node, dict):
                return
            for key, value in node.items():
                yield key
                if key in ("properties", "patternProperties", "$defs"):
                    for sub in value.values():
                        yield from keywords(sub)
                elif key not in ("enum", "const", "default", "examples", "required"):
                    yield from keywords(value)

        schema = json.loads((REPO / "NPDevContract" / "schemas" / "model.schema.json").read_text(encoding="utf-8"))
        self.assertEqual(set(), set(keywords(schema)) - npdev_jsonschema.SUPPORTED)

    @unittest.skipUnless(npdev_cli._node_validator_installed(REPO), "the ajv validator is not installed here")
    def test_every_fallback_error_is_one_ajv_reports_word_for_word(self):
        import npdev_jsonschema
        schema = REPO / "NPDevContract" / "schemas" / "model.schema.json"
        instance = self.work / "invalid.json"
        instance.write_text(json.dumps(_INVALID_MODEL), encoding="utf-8")
        with self.assertRaises(npdev_cli.ModelSchemaInvalid) as ctx:
            npdev_cli.validate_json_schema(schema, instance)
        ajv = [(e["path"], e["keyword"], e["message"], e["params"]) for e in ctx.exception.errors]
        ours = [npdev_cli._as_ajv_error(e) for e in
                npdev_jsonschema.validate(json.loads(schema.read_text(encoding="utf-8")), _INVALID_MODEL)]
        self.assertEqual(len(ours), 4, ours)
        for error in ours:
            self.assertIn((error["path"], error["keyword"], error["message"], error["params"]), ajv)


if __name__ == "__main__":
    unittest.main()
