"""Validator diagnostics carry file, line, column and a caret snippet -- in the right file, or not at all.

The end-to-end class runs the real validator over a split model ($ref fragment, context, pack); it needs the staged
npdev-ai-tools.jar and is skipped without it. The rest is pure Python.
"""

from __future__ import annotations

import argparse
import io
import json
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import npdev_cli  # noqa: E402
import npdev_locate  # noqa: E402

BASE = '{\n  "namespace": "demo",\n  "dslVersion": "3.0.0",\n  "version": "1.0",\n'


def write(root: Path, files: dict[str, str]) -> Path:
    for name, text in files.items():
        path = root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(text.encode("utf-8"))
    return root / "model.json"


def locate(model: Path, **diagnostic) -> dict | None:
    report = {"diagnostics": [{"severity": "error", **diagnostic}]}
    npdev_locate.add_locations(report, model)
    return report["diagnostics"][0].get("location")


def at(location: dict | None) -> tuple | None:
    return (location["file"], location["line"], location["column"]) if location else None


class LocateTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)

    def test_bom_crlf_and_tabs_keep_line_and_column(self) -> None:
        text = "﻿" + BASE + '\t"concepts": [\n\t\t{ "name": "Task", "label": "x" }\n\t]\n}\n'
        model = write(self.root, {"model.json": text.replace("\n", "\r\n")})
        found = locate(model, code="json_schema_additionalproperties", path="$.concepts[0]",
                       message="$.concepts[0]: property 'label' is not defined in the schema")
        self.assertEqual(("model.json", 6, 21), at(found))
        first, caret = found["snippet"].split("\n")
        self.assertEqual(first.index('"label"'), caret.index("^"))

    def test_an_index_past_a_fragment_lands_in_the_fragment_file(self) -> None:
        model = write(self.root, {
            "model.json": BASE + '  "concepts": [\n    {"$ref": "parts/two.json"},\n    {"name": "C"}\n  ]\n}\n',
            "parts/two.json": '{"concepts": [\n  {"name": "A"},\n  {"name": "B", "zz": 1}\n]}\n'})
        found = locate(model, code="json_schema_additionalproperties", path="$.concepts[1]",
                       message="$.concepts[1]: property 'zz' is not defined")
        self.assertEqual(("parts/two.json", 3, 17), at(found))
        self.assertEqual(("model.json", 7), at(locate(model, code="x", path="$.concepts[2]", message=""))[:2])

    def test_a_missing_fragment_means_no_location_past_it(self) -> None:
        model = write(self.root, {
            "model.json": BASE + '  "concepts": [\n    {"name": "A"},\n    {"$ref": "gone.json"},\n    {"name": "C"}\n  ]\n}\n'})
        self.assertIsNotNone(locate(model, code="x", path="$.concepts[0]", message=""))
        self.assertIsNone(locate(model, code="x", path="$.concepts[2]", message=""))

    def test_a_ref_outside_the_model_folder_is_never_quoted(self) -> None:
        (self.root / "secret.json").write_text('{"name": "S", "token": "do-not-print"}', encoding="utf-8")
        model = write(self.root / "app", {"model.json": BASE + '  "concepts": [{"$ref": "../secret.json"}]\n}\n'})
        report = {"diagnostics": [{"code": "x", "path": "$.concepts[0]", "message": ""}]}
        npdev_locate.add_locations(report, model)
        self.assertNotIn("do-not-print", json.dumps(report))

    def test_an_ambiguous_name_gives_no_location_but_a_duplicate_points_at_the_second(self) -> None:
        model = write(self.root, {"model.json": BASE + '  "concepts": [\n    {"name": "T"},\n    {"name": "T"}\n  ]\n}\n'})
        self.assertIsNone(locate(model, code="concept_error", path="concepts[T]", message="Concept T: broken"))
        found = locate(model, code="semantic_validation_error",
                       message="CONFLICT_DUPLICATE_MEMBER: Duplicate concept name: T")
        self.assertEqual(("model.json", 7), at(found)[:2])

    def test_an_unknown_name_gives_no_location(self) -> None:
        model = write(self.root, {"model.json": BASE + '  "concepts": [{"name": "T"}]\n}\n'})
        self.assertIsNone(locate(model, code="x", path="concepts[Nope]", message=""))
        self.assertIsNone(locate(model, code="x", message="Model declares no roles"))

    def test_a_field_that_is_not_written_points_at_the_enclosing_element(self) -> None:
        model = write(self.root, {"model.json": BASE + '  "concepts": [{"name": "T", "fields": []}]\n}\n'})
        found = locate(model, code="x", path="concepts[T].fields[ghost]", message="")
        self.assertEqual("enclosing", found["precision"])

    def test_broken_json_is_located_in_the_file_that_is_broken(self) -> None:
        model = write(self.root, {
            "model.json": BASE + '  "concepts": [{"$ref": "c.json"}]\n}\n',
            "c.json": '{"name": "T",\n "fields": [ {"name": "a" "type": "string"} ]}\n'})
        found = locate(model, code="STRUCTURAL_ERROR", message="Unexpected character ('\"' (code 34))")
        self.assertEqual(("c.json", 2, 27), at(found))
        self.assertEqual("c.json", npdev_locate.syntax_diagnostics(model)[0]["location"]["file"])

    def test_a_long_line_is_windowed_around_the_caret(self) -> None:
        doc = npdev_locate.Doc(Path("x"), "a" * 300 + "BAD" + "b" * 300)
        line, caret = npdev_locate.snippet(doc, 300).split("\n")
        self.assertLess(len(line), 120)
        self.assertEqual(line.index("BAD"), caret.index("^"))

    def test_structural_only_prints_the_location_and_keeps_the_json_fields(self) -> None:
        model = write(self.root, {"model.json": '{"namespace": "demo",\n "concepts": [\n  {"name": "A" "x": 1}\n ]}\n'})
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = npdev_cli.main(["validate", "model", str(model), "--structural-only", "--json"])
        payload = json.loads(out.getvalue())
        self.assertEqual((1, False), (code, payload["ok"]))
        self.assertEqual(3, payload["diagnostics"][0]["location"]["line"])
        self.assertIn("at model.json:3:16", err.getvalue())


@unittest.skipUnless(npdev_cli._default_ai_tools_jar() and npdev_cli.java_launcher(),
                     "no staged npdev-ai-tools.jar / java")
class EndToEndSplitModelTest(unittest.TestCase):
    """The real validator's paths, mapped back to the file that was actually written."""

    MODEL = BASE + """  "packs": [{"$ref": "packs/crm/pack.json"}],
  "modules": [{"name": "billing", "$ref": "contexts/billing.json"}],
  "concepts": [
    {"$ref": "parts/task.json"}
  ]
}
"""
    TASK = """{"concepts": [
  {"name": "Task", "fields": [
    {"name": "owner", "type": "reference",
     "reference": {"target": "Persn"}}
  ]}
]}
"""
    PACK = """{
  "pack": "crm",
  "version": "1.0.0",
  "dslVersion": "3.0.0",
  "concepts": [
    {"name": "Person", "fields": [
      {"name": "name", "type": "string"}
    ]}
  ]
}
"""
    BILLING = """{
  "pack": "billing",
  "version": "1.0.0",
  "dslVersion": "3.0.0",
  "concepts": [
    {"name": "Invoice", "fields": [{"name": "total", "type": "decimal"}]}
  ]
}
"""

    def run_validator(self, changes: dict[str, tuple[str, str]]) -> list:
        files = {"model.json": self.MODEL, "parts/task.json": self.TASK, "packs/crm/pack.json": self.PACK,
                 "contexts/billing.json": self.BILLING}
        for name, (old, new) in changes.items():
            self.assertIn(old, files[name])
            files[name] = files[name].replace(old, new)
        with tempfile.TemporaryDirectory() as tmp:
            model = write(Path(tmp), files)
            report = Path(tmp) / "report.json"
            npdev_cli.run_validate_semantic(model, report, quiet=True)
            return [d for d in json.loads(report.read_text(encoding="utf-8"))["diagnostics"] if d["severity"] == "error"]

    def only_location(self, changes: dict) -> tuple:
        errors = self.run_validator(changes)
        self.assertTrue(errors)
        places = {at(d.get("location")) for d in errors}
        self.assertEqual(1, len(places), errors)
        return places.pop()

    def test_semantic_error_in_a_fragment(self) -> None:
        self.assertEqual(("parts/task.json", 4, 30), self.only_location({}))

    def test_schema_error_in_a_fragment_uses_the_composed_index(self) -> None:
        place = self.only_location({"parts/task.json": ('"type": "reference",', '"type": "reference", "zz": 1,')})
        self.assertEqual(("parts/task.json", 3), place[:2])

    def test_schema_error_in_a_pack_or_context_file(self) -> None:
        fine = {"parts/task.json": ('"Persn"', '"crm::Person"')}
        self.assertEqual([], self.run_validator(fine))
        self.assertEqual(("packs/crm/pack.json", 7), self.only_location(
            {**fine, "packs/crm/pack.json": ('"type": "string"', '"type": "strin"')})[:2])
        self.assertEqual(("contexts/billing.json", 6), self.only_location(
            {**fine, "contexts/billing.json": ('"type": "decimal"', '"type": "decimall"')})[:2])

    def test_semantic_error_on_a_pack_contributed_concept(self) -> None:
        place = self.only_location({
            "parts/task.json": ('"Persn"', '"crm::Person"'),
            "contexts/billing.json": ('"type": "decimal"', '"type": "string", "enumValues": ["A"]')})
        self.assertEqual(("contexts/billing.json", 6), place[:2])

    def test_human_output_shows_the_caret(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            model = write(Path(tmp), {"model.json": BASE + '  "concepts": [{"name": "T", "fields": '
                                      '[{"name": "a", "type": "text"}]}]\n}\n'})
            out = io.StringIO()
            with redirect_stdout(out), redirect_stderr(io.StringIO()):
                npdev_cli.run_validate_semantic(model, None, human=True)
        self.assertIn("at model.json:5:", out.getvalue())
        self.assertIn("^", out.getvalue())
        self.assertIn("npdev why json_schema_enum", out.getvalue())


if __name__ == "__main__":
    unittest.main()
