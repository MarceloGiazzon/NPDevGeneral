"""build_health_snapshot.py (SURF-13): the npdev-health-snapshot.v1 writer. Stdlib only.

Runs against a temporary repo layout (ledger items with mixed statuses, a fake current.json) with --no-network,
so no gh, no git and no HTTP call happens. Run: python scripts/ai/test_build_health_snapshot.py
"""
from __future__ import annotations

import importlib.util
import json
import os
import re
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "build_health_snapshot.py"
spec = importlib.util.spec_from_file_location("build_health_snapshot", SCRIPT)
snap = importlib.util.module_from_spec(spec)
spec.loader.exec_module(snap)

ITEMS = {
    "REG-001.yml": "id: REG-001\nstatus: DONE\nopened: 2026-01-02\n",
    "REG-002.yml": "id: REG-002\nstatus: OPEN\nopened: 2026-03-05\n",
    "REG-003.yml": "id: REG-003\nstatus: PARTIAL\nopened: 2026-02-01\n",
    "REG-004.yml": "id: REG-004\nstatus: WONTFIX\nopened: 2025-12-01\n",
    "REG-005.yml": "id: REG-005\nstatus: OPEN\nopened: 2026-04-10\n",
}


def make_repo(tmp: Path, next_step: str = "Finish the widget.") -> Path:
    for marker in ("NPDevContract", "NPDevGenerator", "NPDevKernel"):
        (tmp / marker).mkdir(parents=True)
    items = tmp / "ledger" / "items"
    items.mkdir(parents=True)
    for name, text in ITEMS.items():
        (items / name).write_text(text, encoding="utf-8")
    state = tmp / "session-state"
    state.mkdir(parents=True)
    os.environ["NPDEV_SESSION_STATE_DIR"] = str(state)
    (state / "current.json").write_text(json.dumps({
        "nextStep": next_step, "closedAt": "2026-12-21T10:00:00Z", "head": "abc1234"}), encoding="utf-8")
    return tmp


def check_shape(test: unittest.TestCase, doc: dict) -> None:
    """Inline check of the npdev-health-snapshot.v1 contract (the schema itself lives outside the repo)."""
    test.assertEqual({"schema", "generatedAt", "ci", "ledger", "branches", "validator", "nextStep"}, set(doc))
    test.assertEqual("npdev-health-snapshot.v1", doc["schema"])
    test.assertRegex(doc["generatedAt"], r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$")
    test.assertIn(doc["ci"]["status"], {"passing", "failing", "running", "unknown"})
    for wf in doc["ci"]["workflows"]:
        test.assertIn(wf["conclusion"], {"success", "failure", "cancelled", "running", "unknown"})
    test.assertIsInstance(doc["ledger"]["open"], int)
    test.assertIsInstance(doc["ledger"]["partial"], int)
    test.assertTrue(all(isinstance(v, int) for v in doc["ledger"]["byStatus"].values()))
    test.assertIn(doc["validator"]["status"], {"online", "offline", "unknown"})
    test.assertIsInstance(doc["branches"]["remote"], list)
    test.assertIn(doc["branches"]["onlyMain"], {True, False, None})


class RootByContents(unittest.TestCase):
    def test_the_root_is_found_by_its_markers_not_its_name(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_repo(Path(tmp) / "whatever-the-checkout-is-called")
            deep = root / "scripts" / "ai"
            deep.mkdir(parents=True)
            self.assertEqual(root, snap.find_root(deep))

    def test_a_folder_without_the_markers_is_not_a_root(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertIsNone(snap.find_root(Path(tmp)))

    def test_no_root_is_exit_2_and_writes_nothing(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "snap.json"
            self.assertEqual(2, snap.main(["--root", tmp, "--no-network", "--out", str(out)]))
            self.assertFalse(out.exists())


class Snapshot(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = make_repo(Path(self._tmp.name) / "repo")

    def tearDown(self):
        self._tmp.cleanup()

    def _run(self, *extra: str) -> dict:
        out = Path(self._tmp.name) / "snap.json"
        code = snap.main(["--root", str(self.root), "--no-network", "--out", str(out), *extra])
        self.assertEqual(0, code)
        return json.loads(out.read_text(encoding="utf-8"))

    def test_no_network_gives_unknown_sections_with_an_error_and_exit_0(self):
        doc = self._run()
        check_shape(self, doc)
        self.assertEqual("unknown", doc["ci"]["status"])
        self.assertIn("error", doc["ci"])
        self.assertIsNone(doc["branches"]["onlyMain"])
        self.assertIn("error", doc["branches"])
        self.assertEqual("unknown", doc["validator"]["status"])
        self.assertIn("error", doc["validator"])

    def test_ledger_counts_by_status_and_partial_is_not_open(self):
        ledger = self._run()["ledger"]
        self.assertEqual({"DONE": 1, "OPEN": 2, "PARTIAL": 1, "WONTFIX": 1}, ledger["byStatus"])
        self.assertEqual(2, ledger["open"])  # two OPEN; the PARTIAL one is counted in `partial`
        self.assertEqual(1, ledger["partial"])
        self.assertEqual("REG-005", ledger["newestOpen"])  # newest opened among OPEN/PARTIAL

    def test_closed_lines_are_counted_by_status(self):
        (self.root / "ledger" / "closed.yml").write_text(
            '# header\nREG-900: {closed: 2026-01-02, status: DONE, note: "a fix"}\n', encoding="utf-8")
        ledger = self._run()["ledger"]
        self.assertEqual(2, ledger["byStatus"]["DONE"])
        self.assertEqual(2, ledger["open"])

    def test_a_ledger_with_only_closed_lines_is_not_an_error(self):
        for item in (self.root / "ledger" / "items").glob("*.yml"):
            item.unlink()
        (self.root / "ledger" / "items").rmdir()
        (self.root / "ledger" / "closed.yml").write_text(
            'REG-900: {closed: 2026-01-02, status: WONTFIX, note: "kept as is"}\n', encoding="utf-8")
        ledger = self._run()["ledger"]
        self.assertNotIn("error", ledger)
        self.assertEqual({"WONTFIX": 1}, ledger["byStatus"])
        self.assertEqual(0, ledger["open"])

    def test_next_step_comes_from_current_json(self):
        nxt = self._run()["nextStep"]
        self.assertEqual("Finish the widget.", nxt["text"])
        self.assertEqual("2026-12-21T10:00:00Z", nxt["closedAt"])
        self.assertEqual("abc1234", nxt["head"])

    def test_a_missing_ledger_is_an_error_in_that_section_only(self):
        for item in (self.root / "ledger" / "items").glob("*.yml"):
            item.unlink()
        (self.root / "ledger" / "items").rmdir()
        doc = self._run()
        check_shape(self, doc)
        self.assertIn("error", doc["ledger"])
        self.assertEqual("unknown", doc["ci"]["status"])

    def test_the_mcp_secret_path_is_refused_and_never_probed(self):
        doc = self._run("--validator-health-url", "https://example.invalid/mcp/SECRET-VALUE")
        self.assertEqual("unknown", doc["validator"]["status"])
        self.assertIn("refused", doc["validator"]["error"])
        self.assertIsNone(doc["validator"]["checkedUrl"])
        self.assertNotIn("SECRET-VALUE", json.dumps(doc))

    def test_the_health_url_is_recorded_but_not_probed_with_no_network(self):
        doc = self._run("--validator-health-url", "https://example.invalid/api/health")
        self.assertEqual("https://example.invalid/api/health", doc["validator"]["checkedUrl"])
        self.assertEqual("unknown", doc["validator"]["status"])

    def test_the_default_is_the_public_health_url_and_empty_skips_the_check(self):
        default = self._run()["validator"]["checkedUrl"]
        self.assertEqual(snap.VALIDATOR_HEALTH_URL, default)
        self.assertRegex(default, r"^https://[^/]+/api/health$")
        skipped = self._run("--validator-health-url", "")["validator"]
        self.assertEqual("unknown", skipped["status"])
        self.assertIsNone(skipped["checkedUrl"])

    def test_stdout_mode_prints_the_same_json_shape(self):
        import contextlib
        import io

        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            code = snap.main(["--root", str(self.root), "--no-network"])
        self.assertEqual(0, code)
        check_shape(self, json.loads(buf.getvalue()))


class Hygiene(unittest.TestCase):
    def test_the_script_reads_no_markdown_file(self):
        code = SCRIPT.read_text(encoding="utf-8")
        self.assertIsNone(re.search(r"""['"][^'"\n]*\.md['"]""", code))


if __name__ == "__main__":
    unittest.main()
