"""Unit tests for the bench division plan (ONE TASK, ONE ACCOUNT). Stdlib only; no model call, no network.
Run: python -m unittest discover -s scripts/ai/bench -p "test_division.py"
"""
from __future__ import annotations

import argparse
import contextlib
import io
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))

import backends  # noqa: E402
import division  # noqa: E402
import run_bench  # noqa: E402

users = division._users()

MODEL = "openrouter:google/gemma-4-26b-a4b-it:free"
BARE = "google/gemma-4-26b-a4b-it:free"


def document(*, active=None, pack_users=("pack-builder",)):
    """A users document where the `bench` role belongs to profile `pack` (its users: `pack_users`)."""
    doc = users.empty()
    users.add_profile(doc, "pack")
    users.assign_role(doc, "pack", "bench")
    users.add_profile(doc, "app")
    for name in pack_users:
        users.add_user(doc, name, profile="pack")
    users.add_user(doc, "app-builder", profile="app")
    users.add_user(doc, "checker", profile="app")
    doc["active"] = active
    return doc


def plan(*assignments, exceptions=None):
    return {"schema": division.SCHEMA, "batch": "t1", "madeAt": "2026-12-21T06:00:00",
            "assignments": list(assignments or [{"model": MODEL, "cases": ["n-sales", "n-intake"],
                                                  "user": "pack-builder", "why": "one weak model, one account"}]),
            "exceptions": exceptions or []}


class DivisionBase(unittest.TestCase):
    def setUp(self):
        self._dir = tempfile.TemporaryDirectory()
        self.addCleanup(self._dir.cleanup)
        self.root = Path(self._dir.name)

    def write_plan(self, value=None, **kw):
        division.plan_path(self.root).write_text(json.dumps(value or plan(**kw)), encoding="utf-8")

    def guard(self, run_id="r1", cases=("n-sales", "n-intake"), doc=None, models=(MODEL, BARE), folder=None):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            return division.guard(bench_root=self.root, run_dir=folder or self.root / "relay-f4" / run_id, run_id=run_id,
                                  model_keys=list(models), cases=list(cases), document=doc or document(), environ={})


class GuardTests(DivisionBase):
    def test_no_plan_refuses_the_run(self):
        with self.assertRaises(division.DivisionRefused) as ctx:
            self.guard()
        self.assertIn("no division plan", str(ctx.exception))
        self.assertFalse((self.root / "relay-f4" / "r1" / division.RUN_FILE).exists())

    def test_the_planned_user_passes_and_the_run_is_written_down(self):
        self.write_plan()
        got = self.guard()
        self.assertEqual((got.user, got.model, got.batch), ("pack-builder", MODEL, "t1"))
        run = json.loads((self.root / "relay-f4" / "r1" / division.RUN_FILE).read_text(encoding="utf-8"))
        self.assertEqual((run["user"], run["model"], run["runId"], run["cases"]), ("pack-builder", MODEL, "r1", ["n-intake", "n-sales"]))
        self.assertEqual(len(run["planSha256"]), 64)

    def test_the_run_prints_which_account_pays(self):
        self.write_plan()
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            division.guard(bench_root=self.root, run_dir=self.root / "r", run_id="r", model_keys=[MODEL], cases=["n-sales"],
                           document=document(), environ={})
        self.assertIn(f"DIVISION: {MODEL} -> pack-builder (batch t1: one weak model, one account)", out.getvalue())

    def test_a_different_user_than_the_plan_is_refused(self):
        self.write_plan()
        with self.assertRaises(division.DivisionRefused) as ctx:
            self.guard(doc=document(active="app-builder"))
        message = str(ctx.exception)
        self.assertIn("'pack-builder'", message)
        self.assertIn("'app-builder'", message)
        self.assertIn("never moves a run to another account", message)

    def test_a_model_outside_the_plan_is_refused(self):
        self.write_plan()
        with self.assertRaises(division.DivisionRefused) as ctx:
            self.guard(models=("groq:openai/gpt-oss-120b",))
        self.assertIn("not in the division plan", str(ctx.exception))

    def test_a_case_outside_the_plan_is_refused_and_a_star_covers_every_case(self):
        self.write_plan()
        with self.assertRaises(division.DivisionRefused) as ctx:
            self.guard(cases=("n-sales", "n-workorder"))
        self.assertIn("n-workorder", str(ctx.exception))
        self.write_plan(plan({"model": MODEL, "cases": ["*"], "user": "pack-builder", "why": "everything"}))
        self.assertEqual(self.guard(cases=("n-workorder", "x")).user, "pack-builder")

    def test_the_plan_may_name_the_bare_model_id(self):
        self.write_plan(plan({"model": BARE, "cases": ["*"], "user": "pack-builder", "why": "bare id"}))
        self.assertEqual(self.guard().model, BARE)

    def test_nobody_named_as_payer_is_refused(self):
        self.write_plan()
        with self.assertRaises(division.DivisionRefused) as ctx:
            self.guard(doc=users.empty())
        self.assertIn("no account resolved", str(ctx.exception))

    def test_a_profile_with_two_users_is_refused_until_one_is_chosen(self):
        self.write_plan()
        with self.assertRaises(division.DivisionRefused) as ctx:
            self.guard(doc=document(pack_users=("pack-builder", "pack-two")))
        self.assertIn("One call is paid by exactly one account", str(ctx.exception))

    def test_one_model_split_between_two_users_is_refused_at_load(self):
        self.write_plan(plan({"model": MODEL, "cases": ["n-sales"], "user": "pack-builder", "why": "a"},
                             {"model": MODEL, "cases": ["n-intake"], "user": "checker", "why": "b"}))
        with self.assertRaises(division.DivisionRefused) as ctx:
            self.guard()
        self.assertIn("split between users", str(ctx.exception))

    def test_a_plan_with_the_wrong_schema_or_no_reason_is_refused(self):
        bad = plan()
        bad["schema"] = "other"
        self.write_plan(bad)
        with self.assertRaises(division.DivisionRefused):
            self.guard()
        bad = plan()
        bad["assignments"][0]["why"] = " "
        self.write_plan(bad)
        with self.assertRaises(division.DivisionRefused) as ctx:
            self.guard()
        self.assertIn("why", str(ctx.exception))


class ResumeAndSiblingTests(DivisionBase):
    def test_resuming_a_run_under_another_user_is_refused(self):
        self.write_plan(plan({"model": MODEL, "cases": ["*"], "user": "pack-builder", "why": "w"}))
        folder = self.root / "relay-f4" / "r1"
        folder.mkdir(parents=True)
        (folder / division.RUN_FILE).write_text(json.dumps({"schema": division.RUN_SCHEMA, "user": "checker", "model": MODEL,
                                                           "cases": ["n-sales"]}), encoding="utf-8")
        with self.assertRaises(division.DivisionRefused) as ctx:
            self.guard()
        self.assertIn("already ran as 'checker'", str(ctx.exception))

    def test_resuming_under_the_same_user_is_fine(self):
        self.write_plan()
        self.guard()
        self.assertEqual(self.guard().user, "pack-builder")

    def test_a_second_run_of_the_same_model_and_cases_on_another_user_is_refused(self):
        self.write_plan()
        other = self.root / "relay-f4" / "earlier"
        other.mkdir(parents=True)
        (other / division.RUN_FILE).write_text(json.dumps({"schema": division.RUN_SCHEMA, "user": "checker", "model": MODEL,
                                                          "cases": ["n-sales"]}), encoding="utf-8")
        with self.assertRaises(division.DivisionRefused) as ctx:
            self.guard(cases=("n-sales",))
        self.assertIn("spread similar tasks over two accounts", str(ctx.exception))

    def test_other_runs_on_other_cases_or_other_models_do_not_conflict(self):
        self.write_plan()
        other = self.root / "earlier"
        other.mkdir()
        (other / division.RUN_FILE).write_text(json.dumps({"schema": division.RUN_SCHEMA, "user": "checker", "model": MODEL,
                                                          "cases": ["n-other"]}), encoding="utf-8")
        self.assertEqual(self.guard(cases=("n-sales",)).user, "pack-builder")


class ExceptionTests(DivisionBase):
    def test_an_exception_needs_a_written_reason(self):
        self.write_plan()
        with self.assertRaises(division.DivisionRefused) as ctx:
            division.add_exception(self.root, run_id="r1", model=MODEL, to_user="checker", why="  ")
        self.assertIn("--assign-why", str(ctx.exception))
        self.assertEqual(json.loads(division.plan_path(self.root).read_text(encoding="utf-8"))["exceptions"], [])

    def test_an_exception_moves_only_that_run_and_is_append_only(self):
        self.write_plan(exceptions=[{"run": "old", "model": MODEL, "from": "pack-builder", "to": "checker", "why": "earlier", "at": "x"}])
        item = division.add_exception(self.root, run_id="r1", model=MODEL, to_user="Checker", why="the owner's order of 2026-12-21")
        self.assertEqual((item["from"], item["to"], item["run"]), ("pack-builder", "checker", "r1"))
        saved = json.loads(division.plan_path(self.root).read_text(encoding="utf-8"))["exceptions"]
        self.assertEqual([e["run"] for e in saved], ["old", "r1"])
        self.assertEqual(self.guard(run_id="r1", doc=document(active="checker")).user, "checker")
        with self.assertRaises(division.DivisionRefused):
            self.guard(run_id="r2", doc=document(active="checker"))

    def test_an_exception_for_an_unknown_model_is_refused(self):
        self.write_plan()
        with self.assertRaises(division.DivisionRefused):
            division.add_exception(self.root, run_id="r1", model="groq:x", to_user="checker", why="because")

    def test_assign_flag_parses_model_equals_user(self):
        self.write_plan()
        ap = argparse.ArgumentParser()
        division.add_arguments(ap)
        args = ap.parse_args(["--assign", f"{MODEL}=checker", "--assign-why", "owner order"])
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            division.apply_assign(args, self.root, "r9")
        self.assertIn("DIVISION EXCEPTION written", out.getvalue())
        self.assertEqual(json.loads(division.plan_path(self.root).read_text(encoding="utf-8"))["exceptions"][0]["to"], "checker")
        with self.assertRaises(division.DivisionRefused):
            division.apply_assign(ap.parse_args(["--assign", "no-equals-sign"]), self.root, "r9")

    def test_no_assign_flag_is_a_no_op(self):
        ap = argparse.ArgumentParser()
        division.add_arguments(ap)
        division.apply_assign(ap.parse_args([]), self.root, "r9")        # no plan on disk, nothing to do, no error


class StampTests(unittest.TestCase):
    def test_the_paying_account_goes_on_the_cell(self):
        div = division.Division(user="pack-builder", model=MODEL, batch="t1", why="w", plan_sha256="0" * 64)
        self.assertEqual(division.stamp({"case": "n-sales"}, div), {"case": "n-sales", "account": "pack-builder"})
        self.assertEqual(division.stamp({"case": "n-sales"}, None), {"case": "n-sales"})

    def test_model_keys_name_the_provider_form_first(self):
        self.assertEqual(division.model_keys("groq", "m"), ["groq:m", "m"])
        self.assertEqual(division.model_keys(None, "m"), ["m"])


class RunBenchWiringTests(DivisionBase):
    """run_bench.main(run ...) with a catalogue-provider backend: the plan is checked before any prompt runs."""

    RESULT = {"passed": True, "loopsUsed": 0, "failingStage": None, "wallSeconds": 1, "costUsd": 0, "tokens": {"total": 1},
              "promptId": "bench-900", "tier": "simple-crud", "firstAttemptValid": True, "firstAttemptPassed": True,
              "firstAttemptFailingStage": None}

    def run_main(self, active=None):
        aicfg, _ = backends._ai_modules()
        backend = backends.build_provider_backends("groq", False, 5.0, resolve_key={"groq": "k"}.get, config=aicfg.load(use_mine=False))
        env = {"NPDEV_USERS_FILE": str(self.root / "users.json")}
        users.write(document(active=active), self.root / "users.json")
        out, err = io.StringIO(), io.StringIO()
        with mock.patch.dict(os.environ, env), mock.patch.object(run_bench, "build_backend", return_value=backend), \
                mock.patch.object(run_bench, "run_prompt", return_value=dict(self.RESULT)) as ran, \
                contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            os.environ.pop("NPDEV_AI_USER", None)
            rc = run_bench.main(["run", "--limit", "1", "--out-root", str(self.root), "--run-id", "t1"])
        return rc, ran.call_count, out.getvalue(), err.getvalue()

    def test_no_plan_stops_before_the_first_prompt(self):
        rc, ran, _, err = self.run_main(active="pack-builder")
        self.assertEqual((rc, ran), (division.EXIT_REFUSED, 0))
        self.assertIn("no division plan", err)

    def test_a_plan_with_the_right_user_runs_and_the_summary_names_the_account(self):
        self.write_plan(plan({"model": "groq:openai/gpt-oss-120b", "cases": ["*"], "user": "pack-builder", "why": "w"}))
        rc, ran, out, _ = self.run_main(active="pack-builder")
        self.assertEqual((rc, ran), (0, 1))
        self.assertIn("DIVISION: groq:openai/gpt-oss-120b -> pack-builder", out)
        self.assertEqual(json.loads((self.root / "t1" / "summary.json").read_text(encoding="utf-8"))["account"], "pack-builder")

    def test_a_plan_with_another_user_stops_before_the_first_prompt(self):
        self.write_plan(plan({"model": "groq:openai/gpt-oss-120b", "cases": ["*"], "user": "pack-builder", "why": "w"}))
        rc, ran, _, err = self.run_main(active="checker")
        self.assertEqual((rc, ran), (division.EXIT_REFUSED, 0))
        self.assertIn("never moves a run to another account", err)

    def test_dry_run_needs_no_plan(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out), mock.patch.object(run_bench, "run_prompt", return_value=dict(self.RESULT)):
            rc = run_bench.main(["run", "--dry-run", "--out-root", str(self.root), "--run-id", "d1"])
        self.assertEqual(rc, 0)


if __name__ == "__main__":
    unittest.main()
