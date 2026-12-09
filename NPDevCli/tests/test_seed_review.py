"""`npdev pack workshop seed-review` (npdev_seed_review): who the reviewer reads, the prompt built from rubric.json, and above all the
validation of the answer -- a verdict must follow the scores and the hard failures, every REVISE/REJECT needs a defect code and an action,
invented evidence is reported, and a bad answer records NOTHING. Also the ledger, the third-REVISE rule and the machine acceptance of the
GREEN packs the sample skipped. No AI, no network."""

from __future__ import annotations

import contextlib
import copy
import io
import json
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
import npdev_seed_review as sr  # noqa: E402

RUBRIC_FILE = Path(__file__).resolve().parent / "fixtures" / "seed_review" / "rubric.json"
NOW = datetime(2026, 12, 8, 9, 0, tzinfo=timezone.utc)
GOOD = {"C1": 3, "C2": 3, "C3": 3, "C4": 2, "C5": 2, "C6": 3, "C7": None, "C8": 3}
GOOD_APP = dict(GOOD, C7=3)


def finding(**kw) -> dict:
    base = {"code": "D06", "table": "t__T", "column": "c", "evidence": "minAmount 103.81", "fix": "OVERRIDE", "suggestion": "hint a range per tier"}
    return {**base, **kw}


def answer(obj_id="a@1.0.0", verdict="PASS", scores=None, findings=None, **kw) -> dict:
    return {"id": obj_id, "verdict": verdict, "scores": dict(scores or GOOD), "findings": findings or [], "notes": "ok", **kw}


class Workshop:
    def __init__(self, test: unittest.TestCase, objects: list[dict] | None = None):
        self.root = Path(tempfile.mkdtemp(prefix="seed-review-"))
        test.addCleanup(shutil.rmtree, self.root, True)
        quality = self.root / "seed-quality"
        (quality / "digest").mkdir(parents=True)
        shutil.copy2(RUBRIC_FILE, quality / "rubric.json")
        self.objects = objects or []
        self.write_triage()

    def write_triage(self):
        (self.root / "seed-quality" / "triage.json").write_text(json.dumps({"objects": self.objects}), encoding="utf-8")
        for o in self.objects:
            (self.root / "seed-quality" / "digest" / f"{sa.file_stem(o['id'])}.json").write_text(
                json.dumps({"id": o["id"], "triage": o["triage"], "samples": {"t__T": [{"minAmount": 103.81, "approverRole": "Chefe de Departamento"}]}}),
                encoding="utf-8")


def obj(obj_id, triage="AMBER", kind="pack", stamp="20261207-000001", latest=True) -> dict:
    return {"id": obj_id, "kind": kind, "stamp": stamp, "triage": triage, "rows": 10, "tables": 2, "red": 0, "amber": 1, "codes": [],
            "signals": [], "latestVersion": latest}


def load_rubric() -> dict:
    rubric = json.loads(RUBRIC_FILE.read_text(encoding="utf-8"))
    rubric["_digest"] = "test0000"
    return rubric


class RubricFileTests(unittest.TestCase):
    def test_the_rubric_covers_every_code_the_audit_can_emit(self):
        rubric = load_rubric()
        for signal, (defect, _) in sa.SIGNALS.items():
            self.assertIn(defect, rubric["defects"], signal)
        for h in rubric["hardFailures"]:
            self.assertIn(h["defect"], rubric["defects"])
        for d in rubric["defects"].values():
            for action in [d["default"], *d["alternatives"]]:
                self.assertIn(action, rubric["actions"])
        self.assertEqual(sorted(rubric["criteria"]), list(sr.CRITERIA))

    def test_load_rubric_refuses_a_missing_or_broken_file(self):
        ws = Workshop(self)
        (ws.root / "seed-quality" / "rubric.json").write_text("{not json", encoding="utf-8")
        with self.assertRaises(sr.ReviewError):
            sr.load_rubric(ws.root)
        (ws.root / "seed-quality" / "rubric.json").write_text("{}", encoding="utf-8")
        with self.assertRaisesRegex(sr.ReviewError, "lacks"):
            sr.load_rubric(ws.root)
        (ws.root / "seed-quality" / "rubric.json").unlink()
        with self.assertRaisesRegex(sr.ReviewError, "no rubric.json"):
            sr.load_rubric(ws.root)


class SelectionTests(unittest.TestCase):
    def setUp(self):
        self.rubric = load_rubric()
        self.objects = [obj("red@1.0.0", "RED"), obj("amber@1.0.0", "AMBER"), obj("old@1.0.0", "AMBER", latest=False),
                        obj("green@1.0.0", "GREEN"), obj("sol@1.0.0", "GREEN", kind="solution"), obj("app:clinic-suite", "GREEN", kind="app")]

    def ids(self, **kw):
        return [p["id"] for p in sr.select_for_review(self.objects, self.rubric, kw.pop("ledger", []), **kw)]

    def test_red_waits_amber_and_apps_are_read_old_versions_are_not(self):
        self.assertEqual(self.ids(), ["amber@1.0.0", "app:clinic-suite", "sol@1.0.0"])
        self.assertEqual(sr.red_waiting(self.objects, []), ["red@1.0.0"])
        self.assertEqual(self.ids(include_red=True)[0], "red@1.0.0")

    def test_the_green_sample_is_a_stable_hash_of_the_id(self):
        self.rubric["sampling"]["greenFraction"] = 1.0
        self.assertIn("green@1.0.0", self.ids())
        self.rubric["sampling"]["greenFraction"] = 0.0
        self.assertNotIn("green@1.0.0", self.ids())
        self.assertEqual(sr.green_sampled("x@1.0.0", 0.5), sr.green_sampled("x@1.0.0", 0.5))
        share = sum(sr.green_sampled(f"pack{i}@1.0.0", 0.15) for i in range(2000)) / 2000
        self.assertTrue(0.10 < share < 0.20, share)

    def test_a_listed_first_release_pack_is_always_read(self):
        self.rubric["sampling"]["alwaysReviewIds"] = ["green@1.0.0"]
        self.assertIn("green@1.0.0", self.ids())

    def test_an_audited_run_with_a_ledger_line_is_not_asked_again(self):
        ledger = [{"id": "amber@1.0.0", "run": "20261207-000001"}]
        self.assertNotIn("amber@1.0.0", self.ids(ledger=ledger))
        self.assertIn("amber@1.0.0", self.ids(ledger=ledger, again=True))
        self.objects[1]["stamp"] = "20261208-000002"            # reseeded: a new run is read again
        self.assertIn("amber@1.0.0", self.ids(ledger=ledger))

    def test_batches(self):
        self.assertEqual([len(b) for b in sr.batches_of(list(range(17)), 8)], [8, 8, 1])


class PromptTests(unittest.TestCase):
    def test_pack_summary_is_short_and_reads_roles(self):
        pack = {"pack": "approval-tiers", "version": "1.0.1", "category": "finance", "description": "x" * 400,
                "concepts": [{"name": "Tier", "fields": [{"name": "code", "type": "string", "required": True}, {"name": "max", "type": "decimal"}],
                              "access": {"read": "$user.roles.contains(role('tierManager'))", "write": "$user.roles.contains(role('tierManager'))"}}]}
        summary = sr.summarize_pack(pack)
        self.assertEqual(len(summary["description"]), 200)
        self.assertEqual(summary["concepts"][0], {"name": "Tier", "fields": ["code:string*", "max:decimal"], "roles": ["tierManager"]})

    def test_prompt_carries_the_rubric_the_rules_and_every_object(self):
        rubric = load_rubric()
        items = [{"id": "a@1.0.0", "kind": "pack", "digest": {"id": "a@1.0.0"}, "pack": {"pack": "a"}},
                 {"id": "app:x", "kind": "app", "digest": {"id": "app:x"}, "brief": {"app": "x", "scenario": "clinica"}}]
        text = sr.build_prompt(items, rubric)
        for needle in ("C1 domain realism", "C7 story", "HARD FAILURES", "H3 (D07)", "VERDICT RULE", "D09 no story (apps) -> BRIEF",
                       "OVERRIDE:", "### OBJECT 1/2: a@1.0.0 (kind: pack)", "### OBJECT 2/2: app:x (kind: app)", "brief: ", "ONLY a JSON array",
                       "RUBRIC VERSION: test0000", "\"#\" is the row's own number", "Scores are INTEGERS 0-3"):
            self.assertIn(needle, text)
        self.assertNotIn("brief: ", text.split("### OBJECT 1/2")[1].split("### OBJECT 2/2")[0])   # a pack has no brief

    def test_brief_of_reads_the_brief_of_an_app_or_a_solution_and_nothing_for_a_pack(self):
        ws = Workshop(self)
        briefs = ws.root / "seed-quality" / "briefs"
        briefs.mkdir(parents=True)
        (briefs / "clinic-suite.json").write_text('{"app": "clinic-suite"}', encoding="utf-8")
        (briefs / "barbershop-sol.json").write_text('{"app": "barbershop-sol"}', encoding="utf-8")
        self.assertEqual(sr.brief_of(ws.root, "app-clinic-suite@1.0.0"), {"app": "clinic-suite"})
        self.assertEqual(sr.brief_of(ws.root, "barbershop-sol@1.0.0"), {"app": "barbershop-sol"})
        self.assertIsNone(sr.brief_of(ws.root, "assets@1.0.0"))

    def test_load_item_needs_the_digest(self):
        ws = Workshop(self, [obj("a@1.0.0")])
        item = sr.load_item(ws.root, "a@1.0.0", "pack")
        self.assertEqual(item["digest"]["id"], "a@1.0.0")
        with self.assertRaisesRegex(sr.ReviewError, "no digest"):
            sr.load_item(ws.root, "ghost@1.0.0", "pack")

    def test_find_pack_json_by_id(self):
        ws = Workshop(self)
        folder = ws.root / "packs" / "finance" / "tiers" / "1.0.1"
        folder.mkdir(parents=True)
        (folder / "pack.json").write_text("{}", encoding="utf-8")
        self.assertEqual(sr.find_pack_json(ws.root, "tiers@1.0.1"), folder / "pack.json")
        self.assertIsNone(sr.find_pack_json(ws.root, "tiers@9.9.9"))
        self.assertIsNone(sr.find_pack_json(ws.root, "app:x"))


class VerdictRuleTests(unittest.TestCase):
    def test_the_verdict_follows_the_scores(self):
        rubric = load_rubric()
        self.assertEqual(sr.expected_verdict(GOOD, False, rubric), "PASS")
        self.assertEqual(sr.expected_verdict(dict(GOOD, C4=1), False, rubric), "REVISE")        # a score below 1.5 blocks PASS
        self.assertEqual(sr.expected_verdict({**GOOD, "C1": 1, "C2": 1, "C3": 1, "C4": 1, "C5": 1, "C6": 3, "C8": 3}, False, rubric), "REVISE")
        self.assertEqual(sr.expected_verdict({**GOOD, "C1": 1, "C2": 1, "C3": 1, "C4": 1, "C5": 1, "C6": 1, "C8": 1}, False, rubric), "REJECT")
        self.assertEqual(sr.expected_verdict(GOOD, True, rubric), "REJECT")                     # a hard failure always rejects
        self.assertEqual(sr.expected_verdict({**GOOD, "C4": 2, "C5": 2}, False, rubric), "PASS")   # mean 2.57, min 2


class ValidationTests(unittest.TestCase):
    def setUp(self):
        self.rubric = load_rubric()
        self.kinds = {"a@1.0.0": "pack", "app:x": "app"}

    def check(self, entries, kinds=None, digests=None, require_all=False):
        return sr.validate_verdicts(json.dumps(entries), kinds or {"a@1.0.0": "pack"}, self.rubric, digests, require_all)

    def test_a_clean_pass_is_accepted(self):
        good, errors, warnings = self.check([answer()])
        self.assertEqual((len(good), errors, warnings), (1, [], []))

    def test_fences_and_prose_around_the_array_are_tolerated(self):
        text = "Here is my review:\n```json\n" + json.dumps([answer()]) + "\n```\nDone."
        good, errors, _ = sr.validate_verdicts(text, {"a@1.0.0": "pack"}, self.rubric)
        self.assertEqual((len(good), errors), (1, []))
        with self.assertRaisesRegex(sr.ReviewError, "no JSON array"):
            sr.validate_verdicts("I could not do it", {"a@1.0.0": "pack"}, self.rubric)
        with self.assertRaisesRegex(sr.ReviewError, "not valid JSON"):
            sr.validate_verdicts("[{broken]", {"a@1.0.0": "pack"}, self.rubric)

    def test_revise_and_reject_need_a_finding_with_a_code_and_an_action(self):
        scores = dict(GOOD, C4=1)
        _, errors, _ = self.check([answer(verdict="REVISE", scores=scores)])
        self.assertTrue(any("without a finding" in e for e in errors), errors)
        good, errors, _ = self.check([answer(verdict="REVISE", scores=scores, findings=[finding()])])
        self.assertEqual((len(good), errors), (1, []))
        _, errors, _ = self.check([answer(verdict="REVISE", scores=scores, findings=[finding(code="D99", fix="MAGIC")])])
        self.assertTrue(any("D99" in e for e in errors) and any("MAGIC" in e for e in errors), errors)

    def test_the_verdict_must_follow_the_scores(self):
        _, errors, _ = self.check([answer(verdict="PASS", scores=dict(GOOD, C4=1), findings=[finding()])])
        self.assertTrue(any("does not follow the rubric" in e and "REVISE" in e for e in errors), errors)

    def test_a_hard_finding_forces_reject(self):
        hard = finding(code="D08", hard=True)
        _, errors, _ = self.check([answer(verdict="REVISE", scores=dict(GOOD, C4=1), findings=[hard])])
        self.assertTrue(any("hard failure" in e and "REJECT" in e for e in errors), errors)
        good, errors, _ = self.check([answer(verdict="REJECT", scores=dict(GOOD, C4=1), findings=[hard])])
        self.assertEqual((len(good), good[0]["hard"], errors), (1, True, []))

    def test_c7_is_scored_for_apps_and_null_for_packs(self):
        _, errors, _ = self.check([answer("a@1.0.0", scores=GOOD_APP)])
        self.assertTrue(any("C7 must be null for kind pack" in e for e in errors), errors)
        _, errors, _ = self.check([answer("app:x", scores=GOOD)], kinds={"app:x": "app"})
        self.assertTrue(any("C7 must be an integer" in e for e in errors), errors)
        good, errors, _ = self.check([answer("app:x", scores=GOOD_APP)], kinds={"app:x": "app"})
        self.assertEqual((len(good), errors), (1, []))

    def test_scores_shape_limits_and_types(self):
        _, errors, _ = self.check([answer(scores={"C1": 3})])
        self.assertTrue(any("exactly C1..C8" in e for e in errors))
        _, errors, _ = self.check([answer(scores=dict(GOOD, C2=4))])
        self.assertTrue(any("C2 must be an integer 0-3" in e for e in errors))
        _, errors, _ = self.check([answer(scores=dict(GOOD, C2=True))])
        self.assertTrue(any("C2" in e for e in errors))
        many = [finding() for _ in range(6)]
        _, errors, _ = self.check([answer(verdict="REVISE", scores=dict(GOOD, C4=1), findings=many)])
        self.assertTrue(any("6 findings, at most 5" in e for e in errors))
        _, errors, _ = self.check([answer(verdict="REVISE", scores=dict(GOOD, C4=1), findings=[finding(evidence="x" * 200)])])
        self.assertTrue(any("evidence must be" in e for e in errors))
        _, errors, _ = self.check([answer(notes="n" * 400)])
        self.assertTrue(any("notes must be" in e for e in errors))

    def test_invented_evidence_is_a_warning_with_the_object_id(self):
        digest = json.dumps({"samples": [{"minAmount": 103.81}]})
        _, _, warnings = self.check([answer(verdict="REVISE", scores=dict(GOOD, C4=1), findings=[finding(evidence="minAmount 103.81")])],
                                    digests={"a@1.0.0": digest.lower()})
        self.assertEqual(warnings, [])
        _, _, warnings = self.check([answer(verdict="REVISE", scores=dict(GOOD, C4=1), findings=[finding(evidence="valor 999,99 inventado")])],
                                    digests={"a@1.0.0": digest.lower()})
        self.assertTrue(warnings and warnings[0].startswith("a@1.0.0: finding 1 evidence not found"), warnings)

    def test_unknown_duplicate_and_missing_objects(self):
        _, errors, _ = self.check([answer("zzz@1.0.0")])
        self.assertTrue(any("unknown object id" in e for e in errors))
        _, errors, _ = self.check([answer(), answer()])
        self.assertTrue(any("answered twice" in e for e in errors))
        _, errors, _ = self.check([answer()], kinds=self.kinds, require_all=True)
        self.assertEqual(errors, ["app:x: no answer"])

    def test_one_bad_object_does_not_hide_the_good_one(self):
        good, errors, _ = self.check([answer(), answer("app:x", verdict="PASS", scores=GOOD)], kinds=self.kinds)
        self.assertEqual([g["id"] for g in good], ["a@1.0.0"])
        self.assertTrue(errors and errors[0].startswith("app:x:"))


class RecordTests(unittest.TestCase):
    def setUp(self):
        self.ws = Workshop(self, [obj("a@1.0.0", stamp="20261207-111111"), obj("b@1.0.0", "GREEN", stamp="20261207-222222")])
        self.rubric = load_rubric()
        (self.ws.root / "seed-ledger.jsonl").write_text(
            json.dumps({"pack": "a", "version": "1.0.0", "tokens_spent": 1200}) + "\n" + json.dumps({"pack": "a", "version": "1.0.0", "tokens_spent": 300}) + "\n"
            + json.dumps({"pack": "a", "version": "1.0.1", "tokens_spent": 9}) + "\n", encoding="utf-8")

    def verdict(self, obj_id="a@1.0.0", kind="REVISE"):
        scores = dict(GOOD, C4=1) if kind == "REVISE" else GOOD
        return {"id": obj_id, "verdict": kind, "scores": scores, "findings": [finding()] if kind == "REVISE" else [], "notes": "n", "hard": False}

    def test_record_writes_the_verdict_file_and_the_ledger_line(self):
        lines = sr.record_verdicts(self.ws.root, [self.verdict(), self.verdict("b@1.0.0", "PASS")], self.rubric, "opus-5.5", NOW, tokens=7000)
        self.assertEqual([l["verdict"] for l in lines], ["REVISE", "PASS"])
        a = lines[0]
        self.assertEqual((a["run"], a["codes"], a["actions"], a["tokensReview"], a["tokensSeed"], a["reviseRound"], a["decision"]),
                         ("20261207-111111", ["D06"], ["OVERRIDE"], 3500, 1500, 1, None))
        self.assertEqual(lines[1]["tokensSeed"], None)
        saved = json.loads((self.ws.root / "seed-quality" / "verdict" / "a@1.0.0-20261207-111111.json").read_text(encoding="utf-8"))
        self.assertEqual((saved["verdict"], saved["reviewer"], saved["run"]), ("REVISE", "opus-5.5", "20261207-111111"))
        self.assertEqual(len(sr.read_ledger(self.ws.root)), 2)

    def test_the_third_revise_goes_to_the_owner(self):
        for n in range(3):
            lines = sr.record_verdicts(self.ws.root, [self.verdict()], self.rubric, "opus-5.5", NOW)
            self.assertEqual((lines[0]["reviseRound"], lines[0]["decision"]), (n + 1, "owner" if n == 2 else None))

    def test_a_pass_in_between_does_not_reset_the_count_of_revises(self):
        sr.record_verdicts(self.ws.root, [self.verdict()], self.rubric, "opus-5.5", NOW)
        sr.record_verdicts(self.ws.root, [self.verdict(kind="PASS")], self.rubric, "opus-5.5", NOW)
        self.assertEqual(sr.revise_rounds(sr.read_ledger(self.ws.root), "a@1.0.0"), 1)


class AcceptGreenTests(unittest.TestCase):
    def setUp(self):
        self.rubric = load_rubric()
        self.rubric["sampling"].update(greenFraction=0.0, acceptGreenMinSample=2, acceptGreenMinPassRate=0.9)
        self.objects = [obj(f"g{i}@1.0.0", "GREEN", stamp=f"2026120{i}-000000") for i in range(1, 6)] + [
            obj("amber@1.0.0", "AMBER"), obj("sol@1.0.0", "GREEN", kind="solution"), obj("g0@0.9.0", "GREEN", latest=False)]
        self.ws = Workshop(self, self.objects)

    def review(self, ids, verdict="PASS"):
        scores = GOOD if verdict == "PASS" else dict(GOOD, C4=1)
        verdicts = [{"id": i, "verdict": verdict, "scores": scores, "findings": [] if verdict == "PASS" else [finding()], "notes": "", "hard": False}
                    for i in ids]
        sr.record_verdicts(self.ws.root, verdicts, self.rubric, "opus-5.5", NOW)

    def test_refuses_until_enough_green_objects_were_reviewed(self):
        self.review(["g1@1.0.0"])
        with self.assertRaisesRegex(sr.ReviewError, "1 GREEN object.*2 are needed"):
            sr.accept_green(self.ws.root, self.rubric, NOW)

    def test_refuses_when_the_reviewed_sample_does_not_pass(self):
        self.review(["g1@1.0.0"])
        self.review(["g2@1.0.0"], "REVISE")
        with self.assertRaisesRegex(sr.ReviewError, "passed 50%"):
            sr.accept_green(self.ws.root, self.rubric, NOW)

    def test_accepts_only_the_plain_unreviewed_green_packs(self):
        self.review(["g1@1.0.0", "g2@1.0.0"])
        lines, note = sr.accept_green(self.ws.root, self.rubric, NOW, dry_run=True)
        self.assertEqual(sorted(l["id"] for l in lines), ["g3@1.0.0", "g4@1.0.0", "g5@1.0.0"])     # not amber, solution, old version, reviewed
        self.assertEqual(len(sr.read_ledger(self.ws.root)), 2)                                    # dry run wrote nothing
        lines, note = sr.accept_green(self.ws.root, self.rubric, NOW)
        self.assertEqual(len(sr.read_ledger(self.ws.root)), 5)
        self.assertTrue(all(l["reviser"] == sr.MACHINE_REVIEWER and l["verdict"] == "PASS" for l in lines))
        self.assertIn("3 GREEN pack(s) accepted", note)
        again, _ = sr.accept_green(self.ws.root, self.rubric, NOW)
        self.assertEqual(again, [])                                                               # nothing is accepted twice

    def test_machine_lines_do_not_count_as_the_reviewed_sample(self):
        self.review(["g1@1.0.0", "g2@1.0.0"])
        sr.accept_green(self.ws.root, self.rubric, NOW)
        self.assertEqual(len({e["id"] for e in sr.read_ledger(self.ws.root) if e["reviser"] != sr.MACHINE_REVIEWER}), 2)


class CommandTests(unittest.TestCase):
    def run_cli(self, ws, **kw):
        base = dict(action="select", items=[], batch_size=None, batch=None, name=None, out=None, reviewer="opus-5.5", tokens=None, again=False,
                    include_red=False, dry_run=False, json=False, root=str(ws.root))
        args = types.SimpleNamespace(**{**base, **kw})
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = sr.main(None, args, "seed-review")
        return code, out.getvalue()

    def test_select_prompt_record_round_trip(self):
        ws = Workshop(self, [obj("a@1.0.0"), obj("b@1.0.0"), obj("r@1.0.0", "RED")])
        code, text = self.run_cli(ws)
        self.assertEqual(code, 0)
        self.assertIn("2 object(s) to review in 1 batch(es)", text)
        self.assertIn("1 RED object(s) wait", text)
        code, text = self.run_cli(ws, action="prompt", batch="1")
        self.assertEqual(code, 0)
        prompt = (ws.root / "seed-quality" / "batches" / "b01.prompt.txt").read_text(encoding="utf-8")
        self.assertIn("### OBJECT 2/2: b@1.0.0", prompt)
        reply = ws.root / "reply.json"
        reply.write_text(json.dumps([answer("a@1.0.0")]), encoding="utf-8")
        code, text = self.run_cli(ws, action="record", items=[str(reply)], batch="b01")          # b@1.0.0 is missing: nothing recorded
        self.assertEqual(code, 2)
        self.assertIn("b@1.0.0: no answer", text)
        self.assertEqual(sr.read_ledger(ws.root), [])
        reply.write_text(json.dumps([answer("a@1.0.0"), answer("b@1.0.0")]), encoding="utf-8")
        code, text = self.run_cli(ws, action="record", items=[str(reply)], batch="b01", tokens=4000)
        self.assertEqual(code, 0)
        self.assertIn("recorded 2 verdict(s)", text)
        self.assertEqual([e["tokensReview"] for e in sr.read_ledger(ws.root)], [2000, 2000])
        code, text = self.run_cli(ws)
        self.assertIn("0 object(s) to review", text)

    def test_prompt_for_named_ids_and_refusals(self):
        ws = Workshop(self, [obj("a@1.0.0")])
        code, _ = self.run_cli(ws, action="prompt", items=["a@1.0.0"])
        self.assertEqual(code, 0)
        code, text = self.run_cli(ws, action="prompt", items=["ghost@1.0.0"])
        self.assertEqual((code, "not in triage.json" in text), (2, True))
        code, text = self.run_cli(ws, action="prompt")
        self.assertEqual(code, 2)
        code, text = self.run_cli(ws, action="prompt", batch="9")
        self.assertEqual((code, "--batch must be 1..1" in text), (2, True))
        code, text = self.run_cli(ws, action="record", items=["-", "extra"])
        self.assertEqual(code, 2)

    def test_accept_green_refusal_is_a_refusal_not_a_crash(self):
        ws = Workshop(self, [obj("g@1.0.0", "GREEN")])
        code, text = self.run_cli(ws, action="accept-green")
        self.assertEqual((code, "refused" in text), (2, True))


if __name__ == "__main__":
    unittest.main()
