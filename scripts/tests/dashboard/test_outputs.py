#!/usr/bin/env python3
"""Digest and public render (dashboard plan F5): a synthetic unit part and one end-to-end run of build_dashboard.

The end-to-end run reads the real repo data (ledger, session state) but never calls gh (captured files) and never runs a
command verifier (`--no-commands`); it writes only into a temporary folder.

Run: python scripts/tests/dashboard/test_outputs.py
"""
from __future__ import annotations

import contextlib
import io
import json
import re
import sys
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(REPO / "scripts" / "dashboard"))

import build_dashboard as bd  # noqa: E402
import dashboard_outputs as outs  # noqa: E402


def facet(i, readiness=80, capped=False, focus="normal", trend=None):
    return {"id": f"f{i}", "index": i, "word": f"WORD{i}", "title": f"Title {i}", "titlePt": f"Titulo {i}", "summary": "s", "summaryPt": "sp",
            "lens": "core", "color": "#112233", "focus": focus, "readiness": readiness, "criteriaMet": 1, "criteriaKnown": 1, "criteriaTotal": 2,
            "capped": capped, "trend": trend, "counts": {"bug": 1}, "focusNote": "private note"}


def item(i, kind="task", actor="ai", blocker=None, title=None):
    return {"id": i, "kind": kind, "title": title or f"item {i}", "facet": "f1", "actor": actor, "actorInferred": False, "blocker": blocker,
            "severity": None, "source": {"kind": "ledger", "ref": f"ledger/items/{i}.yml"}, "openedAt": "2026-12-01"}


def synthetic():
    pending = [item(f"o{n}", actor="owner", title=f"owner thing {n}") for n in range(9)]
    pending += [item(f"b{n}", blocker={"type": "red-ci", "ref": "x"}, title=f"blocked thing {n}") for n in range(8)]
    pending += [item("gate:generator", kind="error", title="Local gate failed: generator (T2)"), item("ci:firstrun", kind="error", title="CI red: firstrun")]
    return {
        "schemaVersion": "npdev-dashboard.v1", "generatedAt": "2026-12-11T20:00:00Z", "repoHead": {"sha": "0123456789abcdef", "subject": "secret subject"},
        "milestone": {"id": "m", "title": "Public beta", "targetDate": None, "readiness": 77, "criteriaMet": 5, "criteriaPartial": 0, "criteriaKnown": 8,
                      "criteriaTotal": 9, "capped": True, "blockingRed": ["C1", "T3"], "trend": 2},
        "sourcesRatio": {"script": 3, "judged": 1, "scriptPct": 75},
        "facets": [facet(i, capped=(i == 3), focus="focus" if i == 3 else "normal", trend=(-4 if i == 3 else None)) for i in range(1, 13)],
        "criteria": [{"id": "C1", "facet": "f1", "title": "t", "weight": 1, "blocking": True, "state": "unmet"}],
        "pending": pending, "waitingForOwner": [i["id"] for i in pending if i["actor"] == "owner"],
        "plans": [{"title": "A plan", "pct": 50, "tasksDone": 1, "tasksTotal": 2, "source": "x", "blocked": 0, "nextTask": ""}],
        "subsystems": [], "next": {"text": "do x", "source": "History/session-state/current.json", "writtenAt": None}, "collectors": [],
        "philosophy": [{"id": "ax", "code": "AX-01", "boundaries": [{"id": "B1", "title": "a limit"}]}], "philosophyApproved": None,
        "capabilities": {"quickFaqs": [], "coverage": {}, "facets": [{"facet": "f1", "nodes": [
            {"id": "n1", "title": "N", "exists": "present", "evidence": ["README.md", "ledger/items/REG-1.yml"], "children": [
                {"id": "n2", "title": "M", "exists": "partial", "evidence": ["ledger/items/REG-2.yml"]}]}],
            "faq": [{"id": "faq-x", "node": "n2", "question": "q", "answer": "a", "provenBy": ["README.md", "ledger/items/REG-3.yml"], "proof": {"state": "proven", "files": ["README.md", "ledger/items/REG-3.yml"], "missing": []}}]}]},
        "nodeScores": {}, "trendSeries": [], "lenses": [], "links": [], "strings": {"en": {}, "pt": {}},
    }


class Digest(unittest.TestCase):
    def setUp(self):
        self.data = synthetic()
        self.lines = outs.digest_lines(self.data, bd.columns_of, bd.queue_sort_key)

    def test_at_most_thirty_lines_even_with_many_items(self):
        self.assertLessEqual(len(self.lines), outs.MAX_DIGEST_LINES)

    def test_milestone_number_and_capped_by_are_the_data_ones(self):
        self.assertIn("Public beta: 77% (capped)", self.lines[1])
        self.assertEqual(self.lines[2], "capped by: C1 T3")

    def test_one_line_per_facet_with_lock_and_trend_and_focus(self):
        facet_lines = [line for line in self.lines if re.match(r"  \d\d WORD", line)]
        self.assertEqual(len(facet_lines), 12)
        three = next(line for line in facet_lines if "WORD3 " in line)
        self.assertIn("locked", three)
        self.assertIn("v4", three)
        self.assertIn("FOCUS", three)

    def test_a_facet_with_unverified_criteria_says_how_many(self):
        # unknown criteria are left out of the %, so "100%" alone would read as done (review 2026-12-11)
        data = synthetic()
        data["facets"][1].update(criteriaKnown=2, criteriaTotal=2)
        data["facets"][2].update(readiness=None, criteriaKnown=0)
        lines = outs.digest_lines(data, bd.columns_of, bd.queue_sort_key)
        by_word = {re.match(r"  \d\d (WORD\d+)", line).group(1): line for line in lines if re.match(r"  \d\d WORD", line)}
        self.assertIn(" 80% ?1", by_word["WORD1"])
        self.assertNotIn("?", by_word["WORD2"])
        self.assertNotIn("?", by_word["WORD3"])  # no % at all: nothing to qualify

    def test_a_fast_build_says_its_command_checks_did_not_run(self):
        self.assertEqual(self.lines[2], "capped by: C1 T3")  # full build: no note
        data = synthetic()
        data["criteria"].append({"id": "U3", "facet": "f1", "title": "t", "weight": 1, "blocking": True, "state": "unknown",
                                 "detail": outs.SKIPPED_DETAIL})
        lines = outs.digest_lines(data, bd.columns_of, bd.queue_sort_key)
        self.assertTrue(lines[2].startswith("capped by: C1 T3 (fast build: 1 command check(s) not run"), lines[2])

    def test_lists_are_capped_and_say_how_many_there_are(self):
        self.assertIn("waiting for owner (9, first 5):", self.lines)
        self.assertIn("blocked (8, first 5):", self.lines)
        self.assertEqual(sum(1 for line in self.lines if line.startswith("  - owner thing")), 5)
        self.assertTrue(any(line.startswith("  - blocked thing") and line.endswith("[red-ci]") for line in self.lines))

    def test_red_ci_and_plans_lines(self):
        self.assertTrue(any(line.startswith("red CI/gates: ") and "generator" in line for line in self.lines))
        self.assertIn("plans: A plan 50% (1/2)", self.lines)

    def test_ascii_only(self):
        for line in self.lines:
            line.encode("ascii")


class PublicData(unittest.TestCase):
    def setUp(self):
        self.data = synthetic()
        self.pub = outs.public_data(self.data)

    def test_nothing_private_is_left(self):
        text = json.dumps(self.pub)
        self.assertEqual(outs.public_leaks(text), [])
        for gone in ("secret subject", "private note", "0123456789abcdef"):
            self.assertNotIn(gone, text)
        self.assertEqual((self.pub["pending"], self.pub["plans"], self.pub["criteria"], self.pub["waitingForOwner"]), ([], [], [], []))
        self.assertIsNone(self.pub["milestone"]["readiness"])
        self.assertTrue(self.pub["public"])

    def test_original_data_is_untouched(self):
        self.assertIn("ledger/items/REG-1.yml", json.dumps(self.data))
        self.assertEqual(self.data["milestone"]["readiness"], 77)

    def test_public_paths_stay_and_ledger_item_paths_go(self):
        node = self.pub["capabilities"]["facets"][0]["nodes"][0]
        self.assertEqual(node["evidence"], ["README.md"])
        faq = self.pub["capabilities"]["facets"][0]["faq"][0]
        self.assertEqual(faq["provenBy"], ["README.md"])
        self.assertEqual(faq["proof"]["files"], ["README.md"])

    def test_philosophy_keeps_its_boundary_titles(self):
        self.assertEqual(self.pub["philosophy"][0]["boundaries"][0]["title"], "a limit")

    def test_the_leak_guard_catches_each_forbidden_thing(self):
        self.assertEqual(outs.public_leaks("see ledger/items/REG-1.yml"), ["ledger/items"])
        self.assertEqual(outs.public_leaks("https://github.com/x/y"), ["github.com"])
        self.assertEqual(outs.public_leaks("C" + ":\\Users\\x"), ["a path with a drive letter"])
        self.assertEqual(outs.public_leaks("D" + ":/WorkSpace/x"), ["a path with a drive letter"])
        self.assertEqual(outs.public_leaks("see https://example.org/page and docs/README.md"), [])


class EndToEnd(unittest.TestCase):
    def test_one_run_writes_page_digest_and_a_clean_public_page(self):
        with tempfile.TemporaryDirectory() as tmp:
            gh = Path(tmp) / "gh"
            gh.mkdir()
            (gh / "workflows.json").write_text("[]", encoding="utf-8")
            (gh / "runs.json").write_text("[]", encoding="utf-8")
            out = Path(tmp) / "out"
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = bd.main(["--out", str(out), "--no-commands", "--no-history", "--public", "--digest", "--gh-json-dir", str(gh)])
            self.assertEqual(rc, 0, buf.getvalue())
            digest = (out / "digest.txt").read_text(encoding="utf-8").splitlines()
            self.assertLessEqual(len(digest), outs.MAX_DIGEST_LINES)
            self.assertEqual(buf.getvalue().rstrip().splitlines(), digest)  # --digest prints the digest instead of the summary
            status = json.loads((out / "status.json").read_text(encoding="utf-8"))
            pct = status["milestone"]["readiness"]
            self.assertIn(f"{pct}%" if pct is not None else "n/a", digest[1])
            self.assertTrue(digest[2].startswith("capped by: " + (" ".join(status["milestone"]["blockingRed"]) or "nothing") + " (fast build: "),
                            digest[2])  # this run used --no-commands, so the digest must say its % is not the full one
            page = (out / "index.html").read_text(encoding="utf-8")
            public = (out / "public" / "index.html").read_text(encoding="utf-8")
            self.assertEqual(outs.public_leaks(public), [])
            self.assertIn('"public": true', public)
            self.assertNotIn('"public": true', page)
            self.assertLess(len(public), len(page))


if __name__ == "__main__":
    unittest.main(verbosity=1)
