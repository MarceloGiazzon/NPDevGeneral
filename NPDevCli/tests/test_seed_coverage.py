"""`npdev pack workshop seed-coverage` (npdev_seed_coverage): the status ladder computed from files -- exceptions with a reason, only the
newest version of a pack, ACCEPTED only for the run that was reviewed, a G5 rebuild line for solutions and apps, REDO with its codes, the
day's tokens from the seed ledger -- and the scoreboard text. No AI, no app."""

from __future__ import annotations

import contextlib
import io
import json
import shutil
import sys
import tempfile
import types
import unittest
from pathlib import Path

CLI_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CLI_DIR))
import npdev_seed_audit as sa  # noqa: E402
import npdev_seed_coverage as cov  # noqa: E402

RUN = "20261207-111111"


def pack_json(root: Path, area: str, pack: str, version: str, concepts: int = 1, demo: bool = False) -> None:
    folder = root / "packs" / area / pack / version
    folder.mkdir(parents=True)
    (folder / "pack.json").write_text(json.dumps({"pack": pack, "version": version, "concepts": [{"name": f"C{i}"} for i in range(concepts)]}), encoding="utf-8")
    if demo:
        (folder / "demo").mkdir()


def populate_run(root: Path, obj_id: str) -> None:
    folder = root / "runs" / obj_id / RUN / "populate"
    folder.mkdir(parents=True)
    for name in sa.POPULATE_FILES:
        (folder / name).write_text("{}", encoding="utf-8")


class Base(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp(prefix="seed-coverage-"))
        self.addCleanup(shutil.rmtree, self.root, True)
        (self.root / "seed-quality").mkdir()

    def triage(self, *objects):
        (self.root / "seed-quality" / "triage.json").write_text(json.dumps({"objects": list(objects)}), encoding="utf-8")

    def ledger(self, *entries):
        (self.root / "seed-quality" / "ledger.jsonl").write_text("\n".join(json.dumps(e) for e in entries) + "\n", encoding="utf-8")

    def status(self, obj_id, apps_meta=None):
        return cov.build_coverage(self.root, apps_meta)["objects"][obj_id]


def audited(obj_id, triage="GREEN", kind="pack", stamp=RUN, codes=None) -> dict:
    return {"id": obj_id, "kind": kind, "stamp": stamp, "triage": triage, "rows": 5, "tables": 1, "red": 0, "amber": 0, "codes": codes or [],
            "signals": [], "latestVersion": True}


def entry(obj_id, verdict="PASS", run=RUN, gate="G3", **kw) -> dict:
    return {"id": obj_id, "run": run, "verdict": verdict, "gate": gate, "reviser": "opus-5.5", "codes": [], "actions": [], **kw}


class UniverseTests(Base):
    def test_exceptions_carry_their_reason(self):
        pack_json(self.root, "unsorted", "cpf-cnpj", "1.0.0", concepts=0)
        pack_json(self.root, "unsorted", "identity", "1.5.0", concepts=4)
        self.assertIn("no concepts", self.status("cpf-cnpj@1.0.0")["reason"])
        self.assertIn("built-in", self.status("identity@1.5.0")["reason"])
        self.assertEqual(self.status("cpf-cnpj@1.0.0")["status"], "EXCEPTION")

    def test_only_the_newest_version_of_a_pack_counts(self):
        for v in ("1.0.0", "1.0.9", "1.0.10"):
            pack_json(self.root, "sales", "leads", v)
        self.assertEqual(list(cov.build_coverage(self.root)["objects"]), ["leads@1.0.10"])

    def test_solutions_are_the_solutions_folder_and_apps_come_from_the_meta_folder(self):
        pack_json(self.root, "solutions", "barbershop-sol", "1.0.0", concepts=0)
        meta = self.root.parent / f"{self.root.name}-meta"
        (meta / "clinic-suite").mkdir(parents=True)
        (meta / "clinic-suite" / "pack.json").write_text("{}", encoding="utf-8")
        (meta / "stray").mkdir()
        self.addCleanup(shutil.rmtree, meta, True)
        objects = cov.build_coverage(self.root, meta)["objects"]
        self.assertEqual({i: o["kind"] for i, o in objects.items()}, {"barbershop-sol@1.0.0": "solution", "app-clinic-suite@1.0.0": "app"})
        self.assertEqual(objects["barbershop-sol@1.0.0"]["status"], "NONE")        # a solution needs no brief: its parts are the members


    def test_a_staged_app_is_an_app_not_a_pack_and_a_brief_moves_it_to_briefed(self):
        pack_json(self.root, "apps", "app-clinic-suite", "1.0.0", concepts=0)
        pack_json(self.root, "solutions", "barbershop-sol", "1.0.0", concepts=0)
        objects = cov.build_coverage(self.root)["objects"]
        self.assertEqual({i: o["kind"] for i, o in objects.items()}, {"app-clinic-suite@1.0.0": "app", "barbershop-sol@1.0.0": "solution"})
        self.assertEqual(objects["app-clinic-suite@1.0.0"]["status"], "NONE")     # no concepts, but not the "domain type" exception: an app is a composition
        (self.root / "seed-quality" / "briefs").mkdir()
        for brief in ("clinic-suite", "barbershop-sol"):
            (self.root / "seed-quality" / "briefs" / f"{brief}.json").write_text("{}", encoding="utf-8")
        objects = cov.build_coverage(self.root)["objects"]
        self.assertEqual([objects[i]["status"] for i in ("app-clinic-suite@1.0.0", "barbershop-sol@1.0.0")], ["BRIEFED", "BRIEFED"])

    def test_an_app_already_staged_is_not_listed_twice_from_the_meta_folder(self):
        pack_json(self.root, "apps", "app-clinic-suite", "1.0.0", concepts=0)
        meta = self.root.parent / f"{self.root.name}-meta"
        (meta / "clinic-suite").mkdir(parents=True)
        (meta / "clinic-suite" / "pack.json").write_text("{}", encoding="utf-8")
        self.addCleanup(shutil.rmtree, meta, True)
        self.assertEqual(list(cov.build_coverage(self.root, meta)["objects"]), ["app-clinic-suite@1.0.0"])


class LadderTests(Base):
    def test_none_authored_populated_audited(self):
        pack_json(self.root, "sales", "a", "1.0.0")
        pack_json(self.root, "sales", "b", "1.0.0", demo=True)
        pack_json(self.root, "sales", "c", "1.0.0", demo=True)
        pack_json(self.root, "sales", "d", "1.0.0", demo=True)
        populate_run(self.root, "c@1.0.0")
        populate_run(self.root, "d@1.0.0")
        self.triage(audited("d@1.0.0", "AMBER", codes=["D05"]))
        self.assertEqual([self.status(f"{p}@1.0.0")["status"] for p in "abcd"], ["NONE", "AUTHORED", "POPULATED", "AUDITED"])
        self.assertEqual(self.status("d@1.0.0")["codes"], ["D05"])

    def test_an_app_is_briefed_when_its_brief_exists(self):
        meta = self.root.parent / f"{self.root.name}-meta"
        (meta / "x").mkdir(parents=True)
        (meta / "x" / "pack.json").write_text("{}", encoding="utf-8")
        self.addCleanup(shutil.rmtree, meta, True)
        self.assertEqual(self.status("app-x@1.0.0", meta)["status"], "NONE")
        (self.root / "seed-quality" / "briefs").mkdir()
        (self.root / "seed-quality" / "briefs" / "x.json").write_text("{}", encoding="utf-8")
        self.assertEqual(self.status("app-x@1.0.0", meta)["status"], "BRIEFED")

    def test_a_pass_on_the_audited_run_is_accepted_for_a_pack(self):
        pack_json(self.root, "sales", "a", "1.0.0", demo=True)
        self.triage(audited("a@1.0.0"))
        self.ledger(entry("a@1.0.0"))
        self.assertEqual(self.status("a@1.0.0")["status"], "ACCEPTED")

    def test_a_pass_for_an_older_run_does_not_accept_a_reseeded_pack(self):
        pack_json(self.root, "sales", "a", "1.0.0", demo=True)
        self.triage(audited("a@1.0.0", stamp="20261208-222222"))
        self.ledger(entry("a@1.0.0", run=RUN))
        self.assertEqual(self.status("a@1.0.0")["status"], "AUDITED")

    def test_revise_and_reject_are_redo_with_the_codes_and_the_owner_flag(self):
        pack_json(self.root, "sales", "a", "1.0.0", demo=True)
        self.triage(audited("a@1.0.0", "AMBER"))
        self.ledger(entry("a@1.0.0", "REVISE", codes=["D06"], actions=["OVERRIDE"], decision="owner"))
        s = self.status("a@1.0.0")
        self.assertEqual((s["status"], s["codes"], s["actions"], s["decision"]), ("REDO", ["D06"], ["OVERRIDE"], "owner"))
        self.assertEqual(cov.build_coverage(self.root)["queue"]["ownerDecision"], ["a@1.0.0"])

    def test_the_latest_ledger_line_wins(self):
        pack_json(self.root, "sales", "a", "1.0.0", demo=True)
        self.triage(audited("a@1.0.0"))
        self.ledger(entry("a@1.0.0", "REVISE"), entry("a@1.0.0", "PASS"))
        self.assertEqual(self.status("a@1.0.0")["status"], "ACCEPTED")

    def test_a_solution_is_only_reviewed_until_its_g5_rebuild_passes(self):
        pack_json(self.root, "solutions", "s-sol", "1.0.0", concepts=0)
        self.triage(audited("s-sol@1.0.0", kind="solution"))
        self.ledger(entry("s-sol@1.0.0"))
        s = self.status("s-sol@1.0.0")
        self.assertEqual((s["status"], s["waiting"]), ("REVIEWED", "G5 rebuild"))
        self.ledger(entry("s-sol@1.0.0"), entry("s-sol@1.0.0", gate="G5", run="20261201-000000"))      # a rebuild of another run does not count
        self.assertEqual(self.status("s-sol@1.0.0")["status"], "REVIEWED")
        self.ledger(entry("s-sol@1.0.0"), entry("s-sol@1.0.0", gate="G5"))
        self.assertEqual(self.status("s-sol@1.0.0")["status"], "ACCEPTED")

    def test_the_g5_line_is_not_taken_for_a_review_verdict(self):
        pack_json(self.root, "solutions", "s-sol", "1.0.0", concepts=0)
        self.triage(audited("s-sol@1.0.0", kind="solution"))
        self.ledger(entry("s-sol@1.0.0", gate="G5"))                                                 # a rebuild with no review yet
        self.assertEqual(self.status("s-sol@1.0.0")["status"], "AUDITED")


class ScoreboardTests(Base):
    def test_totals_queue_and_closed_percentage(self):
        pack_json(self.root, "sales", "a", "1.0.0", demo=True)
        pack_json(self.root, "sales", "b", "1.0.0", demo=True)
        pack_json(self.root, "sales", "c", "1.0.0", demo=True)
        pack_json(self.root, "unsorted", "cep", "1.0.0", concepts=0)
        self.triage(audited("a@1.0.0"), audited("b@1.0.0", "RED"), audited("c@1.0.0", "AMBER"))
        self.ledger(entry("a@1.0.0"))
        data = cov.build_coverage(self.root)
        self.assertEqual({k: v for k, v in data["totals"]["pack"].items() if v}, {"ACCEPTED": 1, "AUDITED": 2, "EXCEPTION": 1})
        self.assertEqual((data["queue"]["redWaiting"], data["queue"]["redo"]), (1, 0))
        text = "\n".join(cov.render(data, cov.day_tokens(self.root, "2026-12-07")))
        self.assertIn("closed (ACCEPTED + EXCEPTION): 2/4 = 50%", text)
        self.assertIn("RED waiting for a fix 1", text)

    def test_day_tokens_sum_the_seed_ledger_of_that_utc_day(self):
        rows = [{"at": "2026-12-07T08:00:00Z", "pack": "a", "version": "1.0.0", "tokens_spent": 1000},
                {"at": "2026-12-07T09:00:00Z", "pack": "a", "version": "1.0.0", "tokens_spent": 500},
                {"at": "2026-12-07T10:00:00Z", "pack": "b", "version": "1.0.1", "tokens_spent": None},
                {"at": "2026-12-06T23:59:59Z", "pack": "c", "version": "1.0.0", "tokens_spent": 9999}]
        (self.root / "seed-ledger.jsonl").write_text("\n".join(json.dumps(r) for r in rows) + "\nnot json\n", encoding="utf-8")
        day = cov.day_tokens(self.root, "2026-12-07")
        self.assertEqual((day["tokensSeed"], day["attempts"], day["byPack"]), (1500, 3, {"a@1.0.0": 1500, "b@1.0.1": 0}))
        self.assertEqual(cov.day_tokens(self.root, "2026-12-01")["tokensSeed"], 0)

    def test_the_command_writes_coverage_and_the_day_file(self):
        pack_json(self.root, "sales", "a", "1.0.0", demo=True)
        args = types.SimpleNamespace(apps_meta=str(self.root / "no-apps"), no_write=False, json=False, root=str(self.root))
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(cov.main(None, args, "seed-coverage"), 0)
        self.assertIn("closed (ACCEPTED + EXCEPTION): 0/1 = 0%", out.getvalue())
        written = json.loads((self.root / "seed-quality" / cov.COVERAGE_FILE).read_text(encoding="utf-8"))
        self.assertEqual(written["objects"]["a@1.0.0"]["status"], "AUTHORED")
        self.assertTrue(list((self.root / "seed-quality").glob("day-*.json")))

    def test_no_write_leaves_the_folder_alone(self):
        args = types.SimpleNamespace(apps_meta=None, no_write=True, json=True, root=str(self.root))
        with contextlib.redirect_stdout(io.StringIO()):
            cov.main(None, args, "seed-coverage")
        self.assertFalse((self.root / "seed-quality" / cov.COVERAGE_FILE).exists())


if __name__ == "__main__":
    unittest.main()
