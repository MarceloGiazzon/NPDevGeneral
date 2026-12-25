"""`npdev pack new` / `npdev pack lint`: the scaffold is publishable as written, and lint says what the publish gate will say.

The model validator is a stub (fast); everything else -- the gate's own check, the access lint, the schema -- is real.
Portable-tooling note: no drive-letter-looking literal in this file.
"""

from __future__ import annotations

import io
import json
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock

CLI_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CLI_DIR))

import npdev_cli  # noqa: E402
import npdev_jsonschema  # noqa: E402
import npdev_locate  # noqa: E402
import npdev_pack_author as author  # noqa: E402
import npdev_pack_push as push  # noqa: E402
import npdev_pack_workshop as ws  # noqa: E402
import npdev_relay_engine as engine  # noqa: E402
import npdev_relay_pack  # noqa: E402

PASSED = {"status": "passed", "diagnostics": []}


def _passes(*_args):
    return PASSED


class AuthorCase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        patcher = mock.patch.object(engine, "run_validation", _passes)
        patcher.start()
        self.addCleanup(patcher.stop)

    def cli(self, *argv):
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = npdev_cli.main(list(argv))
        return code, out.getvalue(), err.getvalue()

    def new(self, pack_id="expense-claims", **options) -> Path:
        return author.create(pack_id, self.root, **options)

    def lint(self, path, **options):
        return author.lint(npdev_cli, path, **options)

    def rewrite(self, path: Path, **changes):
        doc = json.loads(path.read_text(encoding="utf-8"))
        doc.update(changes)
        path.write_text(json.dumps(doc, indent=2), encoding="utf-8")


class NewTests(AuthorCase):
    def test_the_scaffold_passes_the_schema_the_gate_and_the_access_lint_as_written(self):
        code, out, err = self.cli("pack", "new", "expense-claims", "--out-dir", str(self.root), "--json")
        self.assertEqual(code, 0, err)
        path = Path(json.loads(out)["path"])
        self.assertEqual(path, (self.root / "expense-claims" / "pack.json").resolve())
        doc = json.loads(path.read_text(encoding="utf-8"))
        self.assertEqual(npdev_jsonschema.validate(npdev_locate._pack_schema(), doc), [])
        self.assertEqual(ws.lint_pack(path), ([], []))
        code, out, err = self.cli("pack", "lint", str(path.parent), "--json")
        report = json.loads(out)
        self.assertEqual((code, report["errors"], report["warnings"]), (0, [], []), err)

    def test_it_never_overwrites_and_refuses_a_name_the_workshop_cannot_take(self):
        self.new()
        before = (self.root / "expense-claims" / "pack.json").read_bytes()
        code, _out, err = self.cli("pack", "new", "expense-claims", "--out-dir", str(self.root))
        self.assertEqual(code, 1)
        self.assertIn("already exists", err)
        self.assertEqual((self.root / "expense-claims" / "pack.json").read_bytes(), before)
        for bad in ("Expense", "1st", "a_b", "../escape"):
            code, _out, _err = self.cli("pack", "new", bad, "--out-dir", str(self.root))
            self.assertEqual(code, 1, bad)
        self.assertEqual(sorted(p.name for p in self.root.iterdir()), ["expense-claims"])


class LintTests(AuthorCase):
    def test_what_the_publish_gate_refuses_is_an_error_and_exit_2(self):
        path = self.new()
        self.rewrite(path, bindings=[{"capability": "x", "adapter": "y"}])
        code, out, _err = self.cli("pack", "lint", str(path))
        self.assertEqual(code, 2)
        self.assertIn("ERROR   pack.json bindings", out)

    def test_a_property_named_like_a_secret_passes_and_a_value_written_for_it_does_not(self):
        path = self.new()
        self.rewrite(path, domainTypes=[{"name": "Charge", "paymentToken": {"digits": 44}}])
        self.assertFalse(any("key, password or token" in line for line in self.lint(path)["errors"]))
        self.assertFalse(any("key, password or token" in line for line in ws.lint_pack(path)[1]))
        self.rewrite(path, domainTypes=[{"name": "Charge", "paymentToken": {"default": "a-value-written-here"}}])
        report = self.lint(path)
        self.assertFalse(report["ok"])
        self.assertTrue(any("key, password or token" in line for line in report["errors"]), report)
        # the workshop ladder reads the same rule, so it rejects the pack before anyone tries to push it
        text = path.read_text(encoding="utf-8")
        ladder = npdev_relay_pack.static_errors(json.loads(text), "expense-claims", text)
        self.assertTrue(any("key, password or token" in line for line in ladder), ladder)

    def test_a_part_too_big_for_the_catalog_is_reported(self):
        path = self.new()
        self.rewrite(path, metadata={"summary": "x" * push.MAX_PACK_BYTES})
        self.assertTrue(any("must stay under" in line for line in self.lint(path)["errors"]))
        self.assertTrue(any("must stay under" in line for line in ws.lint_pack(path)[1]))

    def test_the_access_lint_errors_count_too(self):
        path = self.new()
        doc = json.loads(path.read_text(encoding="utf-8"))
        doc["concepts"][0]["rollups"] = [{"field": "total", "from": "Line"}]
        path.write_text(json.dumps(doc), encoding="utf-8")
        self.assertTrue(any("not pack-qualified" in line for line in self.lint(path)["errors"]))

    def test_a_byte_order_mark_or_a_list_is_answered_not_a_traceback(self):
        path = self.new()
        path.write_bytes(b"\xef\xbb\xbf" + path.read_bytes())
        self.assertEqual(self.lint(path)["errors"], [])
        path.write_text("[]", encoding="utf-8")
        report = self.lint(path)
        self.assertFalse(report["ok"])
        self.assertEqual(ws.lint_pack(path)[0], ["pack.json - it must be one JSON object - start from `npdev pack new`"])

    def test_a_validator_that_cannot_run_is_not_a_pass(self):
        path = self.new()
        report = self.lint(path, validate=lambda *_: None)
        self.assertFalse(report["ok"])
        self.assertIn("could not check", report["errors"][0])

    def test_a_missing_file_is_exit_1_not_a_finding(self):
        code, _out, err = self.cli("pack", "lint", str(self.root / "nothing"))
        self.assertEqual(code, 1)
        self.assertIn("pack.json", err)

    def test_the_same_version_with_other_content_than_the_catalog_holds(self):
        path = self.new()
        checkout = self.root / "npr"
        published = checkout / "packs" / "expense-claims" / "pack.json"
        published.parent.mkdir(parents=True)
        published.write_bytes(path.read_bytes())
        self.assertTrue(self.lint(path, npr_checkout=checkout)["ok"])  # identical content: nothing to publish, not a refusal
        self.rewrite(path, description="Changed after publishing.")
        report = self.lint(path, npr_checkout=checkout)
        self.assertTrue(any("already in the catalog with different content" in line for line in report["errors"]), report)
        self.assertTrue(report["versionChecked"])
        self.assertTrue(self.lint(path)["ok"])  # without the clone nothing can know it was published
        subprocess.run(["git", "init", "-q", str(checkout)], check=True)
        result = push.push(npdev_cli, pack_dir=path.parent, npr_checkout=checkout, dry_run=True, validate=_passes)
        self.assertEqual((result["ok"], result.get("error")), (False, "immutable-version"), result)


if __name__ == "__main__":
    unittest.main()
