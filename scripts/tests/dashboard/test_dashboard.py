"""Tests for the reference modules (readiness, collect_ledger, verifiers). unittest only (pytest is not installed).

Run from anywhere:   python <kit>/reference/test_reference.py
In the repo (phase F1) this file becomes scripts/tests/dashboard/test_dashboard.py with KIT paths replaced by the
repo copies of the fixtures (scripts/tests/dashboard/fixtures/...). Keep every assertion.
"""

from __future__ import annotations

import datetime as dt
import json
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]  # scripts/tests/dashboard/<this> -> repo root (arithmetic, never a name)
sys.path.insert(0, str(REPO / "scripts" / "dashboard"))
sys.path.insert(0, str(HERE))

import tempfile  # noqa: E402

import yaml  # noqa: E402

import collect_ledger as cl  # noqa: E402
import fixture_mini  # noqa: E402
import readiness as rd  # noqa: E402
import verifiers as vf  # noqa: E402

_TMP = tempfile.TemporaryDirectory(prefix="npdev-dashboard-test-")
MINI = fixture_mini.materialize(Path(_TMP.name))
NOW = dt.datetime(2026, 12, 11, 12, 0, tzinfo=dt.timezone.utc)
FACETS = yaml.safe_load((REPO / "ledger" / "dashboard" / "facets.yml").read_text(encoding="utf-8"))


def crit(cid, facet="core-quality", weight=1, blocking=False, state="met", judged="script"):
    return {"id": cid, "facet": facet, "weight": weight, "blocking": blocking, "state": state, "judgedBy": judged}


class ReadinessMath(unittest.TestCase):
    def test_weighted_with_partial(self):
        s = rd.milestone_score([crit("A1", weight=3, state="met"), crit("A2", weight=1, state="partial")])
        self.assertEqual(s["readiness"], 88)  # (3 + 0.5) / 4 = 87.5 -> 88
        self.assertEqual((s["criteriaMet"], s["criteriaPartial"], s["criteriaKnown"], s["criteriaTotal"]), (1, 1, 2, 2))

    def test_unknown_is_excluded_not_zero(self):
        s = rd.milestone_score([crit("A1", state="met"), crit("A2", state="unknown")])
        self.assertEqual(s["readiness"], 100)
        self.assertEqual(s["criteriaKnown"], 1)

    def test_stale_counts_as_zero(self):
        self.assertEqual(rd.milestone_score([crit("A1"), crit("A2", state="stale")])["readiness"], 50)

    def test_blocking_red_caps_at_79(self):
        cs = [crit(f"A{i}", weight=5) for i in range(1, 10)] + [crit("B1", blocking=True, state="unmet")]
        s = rd.milestone_score(cs)
        self.assertEqual(s["readiness"], 79)
        self.assertTrue(s["capped"])
        self.assertEqual(s["blockingRed"], ["B1"])

    def test_blocking_unknown_or_partial_also_caps(self):
        many = [crit(f"A{i}", weight=5) for i in range(1, 10)]
        s = rd.milestone_score(many + [crit("T3", blocking=True, state="unknown")])
        self.assertEqual((s["readiness"], s["capped"], s["blockingRed"]), (79, True, ["T3"]))
        s = rd.milestone_score(many + [crit("C1", blocking=True, state="partial")])
        self.assertEqual((s["readiness"], s["capped"]), (79, True))
        s = rd.milestone_score(many + [crit("C1", blocking=False, state="unknown")])
        self.assertEqual((s["readiness"], s["capped"]), (100, False))

    def test_cap_reported_even_below_79(self):
        s = rd.milestone_score([crit("A1", state="unmet"), crit("B1", blocking=True, state="unmet")])
        self.assertEqual(s["readiness"], 0)
        self.assertTrue(s["capped"])

    def test_no_known_criteria_is_none(self):
        self.assertIsNone(rd.milestone_score([crit("A1", state="unknown")])["readiness"])
        self.assertIsNone(rd.facet_scores([], ["hosting"])["hosting"]["readiness"])

    def test_facets_are_independent(self):
        out = rd.facet_scores([crit("A1", facet="ai"), crit("B1", facet="packs", state="unmet")], ["ai", "packs", "seeds"])
        self.assertEqual((out["ai"]["readiness"], out["packs"]["readiness"], out["seeds"]["readiness"]), (100, 0, None))

    def test_sources_ratio(self):
        r = rd.sources_ratio([crit("A"), crit("B", judged="owner"), crit("C", judged="ai"), crit("D", state="unknown")])
        self.assertEqual(r, {"script": 1, "judged": 2, "scriptPct": 33})

    def test_trend(self):
        prev = {"milestone": 60, "facets": {"ai": 50}}
        self.assertEqual(rd.trend(prev, 63), 3)
        self.assertEqual(rd.trend(prev, 40, "ai"), -10)
        self.assertIsNone(rd.trend(prev, 40, "packs"))
        self.assertIsNone(rd.trend(None, 40))


class LedgerCollector(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.out = cl.collect(MINI, FACETS)
        cls.by_id = {p["id"]: p for p in cls.out["pending"]}

    def test_only_open_and_partial_items_and_open_boundaries(self):
        self.assertEqual(sorted(self.by_id), ["boundary:B1", "ledger:REG-1", "ledger:REG-2", "ledger:REG-4"])

    def test_explicit_actor_and_blocker(self):
        p = self.by_id["ledger:REG-1"]
        self.assertEqual((p["actor"], p["actorInferred"], p["kind"], p["facet"]), ("owner", False, "bug", "manager"))
        self.assertEqual(p["blocker"], {"type": "owner-decision", "ref": "D7", "since": "2026-12-02"})

    def test_inferred_actor_partial_kind_and_surface_rule(self):
        p = self.by_id["ledger:REG-2"]
        self.assertEqual((p["actor"], p["actorInferred"], p["kind"], p["facet"]), ("ai", True, "partial", "packs"))

    def test_explicit_facet_wins(self):
        self.assertEqual(self.by_id["ledger:REG-4"]["facet"], "hosting")

    def test_boundary(self):
        p = self.by_id["boundary:B1"]
        self.assertEqual((p["kind"], p["actor"], p["severity"]), ("boundary", "none", None))

    def test_stats(self):
        self.assertEqual(self.out["stats"], {"items": 5, "open": 2, "partial": 1, "boundaries": 2, "boundariesOpen": 1})

    def test_output_is_json_serializable(self):
        json.dumps(self.out["pending"])  # dates must already be strings


class Verifiers(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        runs = [
            {"workflowDatabaseId": 1, "conclusion": "success", "status": "completed", "createdAt": "2026-12-11T08:00:00Z", "url": "u1"},
            {"workflowDatabaseId": 1, "conclusion": "failure", "status": "completed", "createdAt": "2026-12-10T08:00:00Z", "url": "u0"},
            {"workflowDatabaseId": 2, "conclusion": "cancelled", "status": "completed", "createdAt": "2026-12-11T09:00:00Z", "url": "u3"},
            {"workflowDatabaseId": 2, "conclusion": "failure", "status": "completed", "createdAt": "2026-12-09T09:00:00Z", "url": "u2"},
            {"workflowDatabaseId": 3, "conclusion": "success", "status": "completed", "createdAt": "2026-11-01T09:00:00Z", "url": "u4"},
        ]
        wfs = [{"id": 1, "path": ".github/workflows/firstrun-harness.yml"}, {"id": 2, "path": ".github/workflows/journeys.yml"},
               {"id": 3, "path": ".github/workflows/old.yml"}]
        cls.ctx = {
            "repo": MINI, "build": MINI / "build", "items": cl.load_items(MINI),
            "rules": cl.compile_rules(FACETS), "fallback": FACETS["fallbackFacet"],
            "ci": vf.ci_index(runs, wfs),
            "packs": json.loads((MINI / "build" / "pack-status" / "status.json").read_text(encoding="utf-8")),
            "cadence": json.loads((MINI / "build" / "verification-cadence" / "verification-cadence-state.json").read_text(encoding="utf-8")),
            "runCommands": True,
        }

    def run_v(self, verifier, **kw):
        c = {"id": "X1", "facet": "core-quality", "title": "fixture criterion", "weight": 1, "blocking": False, "actor": "ai",
             "verifier": verifier, **kw}
        return vf.verify(c, self.ctx, NOW)

    def test_ci_newest_success_is_met(self):
        r = self.run_v({"kind": "ci-workflow", "workflow": "firstrun-harness.yml", "maxAgeDays": 7})
        self.assertEqual((r["state"], r["evidence"]), ("met", ["u1"]))

    def test_ci_cancelled_is_skipped_failure_is_unmet(self):
        self.assertEqual(self.run_v({"kind": "ci-workflow", "workflow": "journeys.yml"})["state"], "unmet")

    def test_ci_old_success_is_stale(self):
        self.assertEqual(self.run_v({"kind": "ci-workflow", "workflow": "old.yml", "maxAgeDays": 7})["state"], "stale")

    def test_ci_unknown_workflow_and_offline(self):
        self.assertEqual(self.run_v({"kind": "ci-workflow", "workflow": "nope.yml"})["state"], "unknown")
        saved, self.ctx["ci"] = self.ctx["ci"], None
        try:
            self.assertEqual(self.run_v({"kind": "ci-workflow", "workflow": "journeys.yml"})["state"], "unknown")
        finally:
            self.ctx["ci"] = saved

    def test_ledger_query(self):
        r = self.run_v({"kind": "ledger", "where": {"status": ["OPEN", "PARTIAL"], "severity": ["P0", "HIGH"]}, "max": 0})
        self.assertEqual((r["state"], r["evidence"]), ("unmet", ["ledger/items/REG-1.yml"]))
        r = self.run_v({"kind": "ledger", "where": {"status": ["OPEN", "PARTIAL"]}, "max": 0, "partialMax": 3})
        self.assertEqual(r["state"], "partial")
        self.assertEqual(self.run_v({"kind": "ledger", "where": {"facet": "seeds"}})["state"], "met")

    def test_ledger_item(self):
        self.assertEqual(self.run_v({"kind": "ledger-item", "id": "REG-3", "status": ["DONE"]})["state"], "met")
        self.assertEqual(self.run_v({"kind": "ledger-item", "id": "REG-2", "status": ["DONE"]})["state"], "partial")
        self.assertEqual(self.run_v({"kind": "ledger-item", "id": "REG-1", "status": ["DONE"]})["state"], "unmet")
        self.assertEqual(self.run_v({"kind": "ledger-item", "id": "REG-99", "status": ["DONE"]})["state"], "unknown")

    def test_a_closed_line_is_still_a_ledger_item(self):
        r = self.run_v({"kind": "ledger-item", "id": "REG-5", "status": ["DONE"]})
        self.assertEqual((r["state"], r["evidence"]), ("met", ["ledger/closed.yml"]))

    def test_files(self):
        self.assertEqual(self.run_v({"kind": "file-exists", "paths": ["docs/HOSTING.md"]})["state"], "met")
        self.assertEqual(self.run_v({"kind": "file-exists", "paths": ["docs/HOSTING.md", "docs/NO.md"]})["state"], "partial")
        self.assertEqual(self.run_v({"kind": "file-exists", "paths": ["docs/NO.md"]})["state"], "unmet")

    def test_json_metric(self):
        f = "{build}/pack-status/status.json"
        self.assertEqual(self.run_v({"kind": "json-metric", "file": f, "path": "totals.published", "op": ">=", "value": 1})["state"], "met")
        self.assertEqual(self.run_v({"kind": "json-metric", "file": f, "path": "totals.objects", "op": ">=", "value": 10, "partialValue": 3})["state"], "partial")
        self.assertEqual(self.run_v({"kind": "json-metric", "file": f, "path": "generatedAt", "op": "age-days<=", "value": 7})["state"], "met")
        self.assertEqual(self.run_v({"kind": "json-metric", "file": f, "path": "generatedAt", "op": "age-days<=", "value": 1})["state"], "stale")
        self.assertEqual(self.run_v({"kind": "json-metric", "file": "{build}/missing.json", "path": "x", "op": ">=", "value": 1})["state"], "unknown")

    def test_pack_count(self):
        self.assertEqual(self.run_v({"kind": "pack-count", "where": {"kind": "pack", "rungAtLeast": "browsed"}, "min": 2})["state"], "met")
        self.assertEqual(self.run_v({"kind": "pack-count", "where": {"seedTriage": "GREEN"}, "min": 3, "partialMin": 2})["state"], "partial")
        self.assertEqual(self.run_v({"kind": "pack-count", "where": {"kind": "app", "rungAtLeast": "delivered"}, "min": 1})["state"], "unmet")

    def test_command(self):
        self.assertEqual(self.run_v({"kind": "command", "argv": ["python", "scripts/quality/check-ok.py"]})["state"], "met")
        r = self.run_v({"kind": "command", "argv": ["python", "scripts/quality/check-bad.py"]})
        self.assertEqual(r["state"], "unmet")
        self.assertIn("1 problem", r["detail"])
        self.assertEqual(self.run_v({"kind": "command", "argv": ["cmd", "/c", "dir"]})["state"], "unknown")
        self.ctx["runCommands"] = False
        try:
            self.assertEqual(self.run_v({"kind": "command", "argv": ["python", "scripts/quality/check-ok.py"]})["state"], "unknown")
        finally:
            self.ctx["runCommands"] = True

    def test_manual(self):
        r = self.run_v({"kind": "manual", "judgedBy": "owner", "state": "met", "date": "2026-12-01", "note": "owner saw it work", "maxAgeDays": 30})
        self.assertEqual((r["state"], r["judgedBy"]), ("met", "owner"))
        r = self.run_v({"kind": "manual", "judgedBy": "ai", "state": "met", "date": "2026-09-01", "note": "judged long ago", "maxAgeDays": 30})
        self.assertEqual(r["state"], "stale")
        r = self.run_v({"kind": "manual", "judgedBy": "ai", "state": "unmet", "date": "2026-01-01", "note": "unmet never goes stale"})
        self.assertEqual(r["state"], "unmet")

    def test_gate_cadence(self):
        r = self.run_v({"kind": "gate-cadence", "gates": ["generator", "kernel"], "maxAgeDays": 7})
        self.assertEqual(r["state"], "unmet")
        self.assertIn("generator failed", r["detail"])
        self.assertEqual(self.run_v({"kind": "gate-cadence", "gates": ["kernel"], "maxAgeDays": 7})["state"], "met")
        self.assertEqual(self.run_v({"kind": "gate-cadence", "gates": ["check-ui-i18n"], "maxAgeDays": 7})["state"], "stale")
        self.assertEqual(self.run_v({"kind": "gate-cadence", "gates": ["kernel", "nope"], "maxAgeDays": 7})["state"], "stale")
        self.assertEqual(self.run_v({"kind": "gate-cadence", "gates": ["nope"]})["state"], "unknown")
        saved, self.ctx["cadence"] = self.ctx["cadence"], None
        try:
            self.assertEqual(self.run_v({"kind": "gate-cadence", "gates": ["kernel"]})["state"], "unknown")
        finally:
            self.ctx["cadence"] = saved

    def test_crash_is_unknown_not_exception(self):
        self.assertEqual(self.run_v({"kind": "json-metric", "file": "{build}/pack-status/status.json", "path": "totals",
                                     "op": "nope", "value": 1})["state"], "unknown")


if __name__ == "__main__":
    unittest.main(verbosity=1)
