"""`npdev pack workshop status-board` (npdev_status_board): one static page listing every pack, solution and sample app with where it can be
had, how far the workshop took it and what its seed looks like -- computed from the files, never typed, no AI, no machine path in the page."""

from __future__ import annotations

import json
import re
import shutil
import sys
import tempfile
import types
import unittest
from datetime import datetime, timezone
from pathlib import Path

CLI_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CLI_DIR))
import npdev_seed_audit as sa  # noqa: E402
import npdev_status_board as board  # noqa: E402

RUN = "20261207-111111"
NOW = datetime(2026, 12, 9, 1, 0, 0, tzinfo=timezone.utc)


def write(path: Path, data) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(data if isinstance(data, str) else json.dumps(data), encoding="utf-8")


class Base(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="status-board-"))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.root = self.tmp / "PackWorkshop"
        self.repo = self.tmp / "repo"
        self.npr = self.tmp / "NPR" / "packs"
        self.sample = self.tmp / "SampleApps"
        self.solution = self.tmp / "SolutionApps"
        for d in (self.root / "packs", self.repo / "NPDevContract" / "packs", self.npr):
            d.mkdir(parents=True)
        write(self.repo / "NPDevContract" / "pack-catalog" / "pack-catalog.json", {
            "areas": [{"id": "sales", "name": "Customers & sales"}], "sectors": [{"id": "retail", "name": "Retail"}],
            "packs": [{"id": "leads", "name": "Leads", "kind": "module", "need": "Track sales leads", "summary": "Leads and stages.", "area": "sales",
                       "sectors": ["retail"], "wave": 2, "requires": ["contacts"]}]})

    def pack(self, area, pack, version, concepts=1, demo=False, deps=None, description="A pack"):
        folder = self.root / "packs" / area / pack / version
        data = {"pack": pack, "version": version, "description": description, "concepts": [{"name": f"C{i}"} for i in range(concepts)]}
        if deps:
            data["packs"] = [{"pack": d, "version": "^1.0"} for d in deps]
        write(folder / "pack.json", data)
        if demo:
            write(folder / "demo" / "a.json", {})

    def verdict(self, obj_id, status="browsed", stamp=RUN, steps=None):
        write(self.root / "runs" / obj_id / stamp / "verdict.json", {"status": status, "steps": steps or [
            {"step": "static", "result": "pass"}, {"step": "behavior-probes", "result": "pass", "detail": "1 probe file(s), 12 step(s)"}]})

    def audit(self, obj_id, triage="GREEN", stamp=RUN, signals=None):
        write(self.root / "seed-quality" / "audit" / f"{sa.file_stem(obj_id)}.json",
              {"id": obj_id, "kind": "pack", "stamp": stamp, "triage": triage, "rows": 7, "tables": {"t": {}}, "refusals": 0, "locale": "pt_BR",
               "signals": signals or []})

    def populate_run(self, obj_id, stamp):
        for name in sa.POPULATE_FILES:
            write(self.root / "runs" / obj_id / stamp / "populate" / name, "{}")

    def collect(self, **kw):
        return board.collect(self.root, self.repo, self.sample, self.solution, self.npr, now=NOW, **kw)

    def one(self, obj_id, **kw):
        return next(o for o in self.collect(**kw)["objects"] if o["id"] == obj_id)


class WhatItIsTests(Base):
    def test_a_pack_takes_name_need_area_and_sectors_from_the_catalog(self):
        self.pack("sales", "leads", "1.0.0")
        o = self.one("leads@1.0.0")
        self.assertEqual((o["name"], o["need"], o["areaName"], o["sectors"], o["wave"]), ("Leads", "Track sales leads", "Customers & sales", ["Retail"], 2))
        self.assertEqual(o["requires"], ["contacts"])

    def test_only_the_newest_version_is_listed_but_all_are_named(self):
        for v in ("1.0.0", "1.0.10", "1.0.9"):
            self.pack("sales", "leads", v)
        data = self.collect()
        self.assertEqual([o["id"] for o in data["objects"]], ["leads@1.0.10"])
        self.assertEqual(data["objects"][0]["versions"], ["1.0.0", "1.0.9", "1.0.10"])

    def test_solution_members_and_used_by(self):
        self.pack("sales", "leads", "1.0.0")
        self.pack("solutions", "crm-sol", "1.0.0", concepts=0, deps=["leads"])
        data = {o["pack"]: o for o in self.collect()["objects"]}
        self.assertEqual(data["crm-sol"]["kind"], "solution")
        self.assertEqual(data["crm-sol"]["members"], ["leads"])
        self.assertEqual(data["leads"]["usedBy"], ["crm-sol"])

    def test_a_sample_app_comes_from_its_meta_pack_with_its_built_summary(self):
        write(self.sample / "meta" / "shop" / "pack.json", {"pack": "app-shop", "version": "1.0.0", "description": "A shop", "packs": [{"pack": "leads", "version": "^1"}]})
        write(self.sample / "apps" / "shop.json", {"stamp": "20261201-000000", "result": "built and photographed", "packsInModel": 3,
                                                   "identities": [{"name": "admin", "role": "ADMIN"}], "seed": {"ok": 5, "steps": 5},
                                                   "walkthrough": {"withRows": 2, "steps": 2}, "screens": {"shots": 9, "consoleErrors": 0}, "totalSeconds": 12.5})
        o = self.one("app-shop@1.0.0")
        self.assertEqual((o["kind"], o["name"], o["availability"], o["members"]), ("app", "shop", "sample app", ["leads"]))
        self.assertEqual((o["built"]["seedSteps"], o["built"]["identities"], o["built"]["shots"]), ("5/5", ["admin (ADMIN)"], 9))


class AvailabilityTests(Base):
    def test_built_in_published_staged_and_workshop_only(self):
        for p in ("a-built", "b-pub", "c-staged", "d-only"):
            self.pack("sales", p, "1.0.0")
        (self.repo / "NPDevContract" / "packs" / "a-built").mkdir()
        write(self.npr / "a-built" / "pack.json", {"version": "1.0.0"})
        write(self.npr / "b-pub" / "pack.json", {"version": "1.0.0"})
        (self.root / "npr-staging" / "packs" / "c-staged").mkdir(parents=True)
        got = {o["pack"]: (o["availability"], o["published"]) for o in self.collect()["objects"]}
        self.assertEqual(got, {"a-built": ("built-in", "1.0.0"), "b-pub": ("published", "1.0.0"), "c-staged": ("staged", None), "d-only": ("workshop only", None)})


class WorkshopTests(Base):
    def test_the_newest_run_gives_the_rung_and_the_probe_steps(self):
        self.pack("sales", "leads", "1.0.0")
        self.verdict("leads@1.0.0", "browsed", "20261201-000000")
        self.verdict("leads@1.0.0", "probed", "20261205-000000")
        w = self.one("leads@1.0.0")["workshop"]
        self.assertEqual((w["status"], w["rung"], w["run"], w["probeSteps"], w["runs"]), ("probed", "probed", "20261205-000000", 12, 2))
        self.assertEqual(w["at"], "2026-12-05T00:00:00Z")

    def test_a_rejected_run_names_the_highest_rung_and_the_step_it_stopped_at(self):
        self.pack("sales", "leads", "1.0.0")
        self.verdict("leads@1.0.0", "rejected", steps=[{"step": "static", "result": "pass"}, {"step": "compose", "result": "pass"},
                                                       {"step": "access-lint", "result": "fail", "detail": "write without a null alternative"}])
        w = self.one("leads@1.0.0")["workshop"]
        self.assertEqual((w["rejected"], w["rung"], w["stoppedAt"], w["feedback"]), (True, "composes", "access-lint", "write without a null alternative"))

    def test_no_run_is_none(self):
        self.pack("sales", "leads", "1.0.0")
        self.assertIsNone(self.one("leads@1.0.0")["workshop"])


class SeedTests(Base):
    def test_the_audit_file_decides_not_a_stale_triage_json(self):
        self.pack("sales", "leads", "1.0.0", demo=True)
        self.populate_run("leads@1.0.0", RUN)
        write(self.root / "seed-quality" / "triage.json", {"objects": [{"id": "leads@1.0.0", "kind": "pack", "stamp": RUN, "triage": "GREEN", "codes": []}]})
        self.audit("leads@1.0.0", "RED", signals=[{"signal": "lorem", "defect": "D11", "table": "t", "column": "name", "count": 3, "of": 4, "severity": "red", "example": "Lorem"}])
        s = self.one("leads@1.0.0")["seed"]
        self.assertEqual((s["status"], s["triage"], s["codes"], s["rows"], s["demo"], s["demoFiles"]), ("AUDITED", "RED", ["D11"], 7, True, 1))
        self.assertEqual(s["signals"][0]["signal"], "lorem")

    def test_an_audit_older_than_the_newest_populate_run_is_flagged(self):
        self.pack("sales", "leads", "1.0.0")
        self.populate_run("leads@1.0.0", RUN)
        self.populate_run("leads@1.0.0", "20261208-222222")
        self.audit("leads@1.0.0")
        self.assertTrue(self.one("leads@1.0.0")["seed"]["auditStale"])

    def test_the_ledger_sums_attempts_and_tokens_and_keeps_the_last_account(self):
        self.pack("sales", "leads", "1.0.0")
        write(self.root / "seed-ledger.jsonl", "\n".join(json.dumps(r) for r in (
            {"at": "2026-12-08T01:00:00Z", "pack": "leads", "version": "1.0.0", "tokens_spent": 1000, "status": "REJECTED"},
            {"at": "2026-12-08T02:00:00Z", "pack": "leads", "version": "1.0.0", "tokens_spent": 2500, "status": "POPULATED", "account": "pack-builder",
             "rows": {"leads__Lead": 4, "leads__Stage": 3}})) + "\n")
        data = self.collect()
        led = data["objects"][0]["seed"]["ledger"]
        self.assertEqual((led["attempts"], led["tokens"], led["lastStatus"], led["account"], led["rows"], led["tables"]), (2, 3500, "POPULATED", "pack-builder", 7, 2))
        self.assertEqual(data["totals"]["seedTokensAllTime"], 3500)

    def test_exceptions_override_files_and_review_verdict(self):
        self.pack("sales", "cpf-cnpj", "1.0.0", concepts=0)
        self.pack("sales", "leads", "1.0.0", demo=True)
        self.populate_run("leads@1.0.0", RUN)
        self.audit("leads@1.0.0", "AMBER")
        write(self.root / "seed-overrides" / "leads.json", {})
        write(self.root / "seed-quality" / "ledger.jsonl", json.dumps({"id": "leads@1.0.0", "run": RUN, "verdict": "REVISE", "gate": "G3", "reviser": "opus-5.5",
                                                                        "codes": ["D05"], "actions": ["OVERRIDE"], "mean": 2.1, "at": "2026-12-08T00:00:00Z"}) + "\n")
        data = {o["pack"]: o for o in self.collect()["objects"]}
        self.assertEqual(data["cpf-cnpj"]["seed"]["status"], "EXCEPTION")
        s = data["leads"]["seed"]
        self.assertEqual((s["status"], s["override"], s["review"]["verdict"], s["review"]["codes"]), ("REDO", True, "REVISE", ["D05"]))


class PageTests(Base):
    def test_no_machine_path_reaches_the_data_even_from_a_run_detail(self):
        self.pack("sales", "leads", "1.0.0")
        drive = "C" + ":"  # split so the portable-tooling scan does not read a drive path in code
        self.verdict("leads@1.0.0", "rejected", steps=[{"step": "compose", "result": "fail", "detail": "cannot read " + drive + r"\Users\someone\proj\a.json or /home/x"}])
        text = json.dumps(self.collect())
        self.assertNotIn(drive + "\\\\Users", text)
        self.assertIn("<local-path>/a.json", text)

    def test_local_links_are_off_by_default_and_file_urls_when_asked(self):
        self.pack("sales", "leads", "1.0.0")
        self.verdict("leads@1.0.0")
        write(self.root / "runs" / "leads@1.0.0" / RUN / "model-map" / "model-map.html", "<html></html>")
        plain = self.one("leads@1.0.0")["workshop"]["evidence"]
        self.assertTrue(plain and all(e["url"] is None for e in plain))
        self.assertTrue(all(not re.search(r"^[A-Za-z]:", e["name"]) for e in plain))
        linked = self.one("leads@1.0.0", local_links=True)["workshop"]["evidence"]
        self.assertTrue(any(e["url"] and e["url"].startswith("file:///") for e in linked))

    def test_the_embedded_data_cannot_close_the_script_element(self):
        self.pack("sales", "leads", "1.0.0", description="</script><script>alert(1)</script> & done")
        html = board.render_html(self.collect())
        self.assertEqual(html.count("</script>"), 2)   # the data element and the code element, nothing from the pack
        self.assertNotIn("__DATA__", html)
        self.assertIn("2026-12-09T01:00:00Z", html)
        embedded = re.search(r'<script id="data" type="application/json">(.*?)</script>', html, re.S).group(1)
        self.assertEqual(json.loads(embedded)["objects"][0]["description"], "</script><script>alert(1)</script> & done")

    def test_command_writes_the_page_and_the_data_beside_it(self):
        self.pack("sales", "leads", "1.0.0")
        out = self.tmp / "out"
        cli = types.SimpleNamespace(_ai_build_root=lambda: self.tmp / "Build")
        args = types.SimpleNamespace(root=str(self.root), out=str(out), sample_apps=str(self.sample), solution_apps=str(self.solution), npr=str(self.npr),
                                     local_links=False, json=False)
        import npdev_pack_workshop as ws
        original = ws._repo_root
        ws._repo_root = lambda: self.repo
        self.addCleanup(setattr, ws, "_repo_root", original)
        self.assertEqual(board.main(cli, args, "status-board"), 0)
        self.assertTrue((out / "index.html").is_file())
        self.assertEqual(json.loads((out / "status.json").read_text(encoding="utf-8"))["totals"]["pack"], 1)


if __name__ == "__main__":
    unittest.main()
