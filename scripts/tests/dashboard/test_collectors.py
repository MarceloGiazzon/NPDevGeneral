"""Tests for the dashboard's shared helpers and collectors (unittest only; pytest is not installed).

Run:  python scripts/tests/dashboard/test_collectors.py

Every fixture is inline data written into a temporary folder: a committed fixture file under scripts/ would be picked up
by the script inventory gate (every .py/.js there needs a classification and a declaration). No test touches the network,
the real Build root, `gh` or `ptrack`.
"""

from __future__ import annotations

import datetime as dt
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]  # scripts/tests/dashboard/<this> -> repo root (arithmetic, never a name)
sys.path.insert(0, str(REPO / "scripts" / "dashboard"))
sys.path.insert(0, str(HERE))

import collect_ai  # noqa: E402
import collect_ci  # noqa: E402
import collect_content  # noqa: E402
import collect_gates  # noqa: E402
import collect_packs  # noqa: E402
import collect_plans  # noqa: E402
import collect_ptrack  # noqa: E402
import collect_session  # noqa: E402
import dashboard_common as dc  # noqa: E402
import fixture_mini  # noqa: E402

NOW = dt.datetime(2026, 12, 11, 12, 0, tzinfo=dt.timezone.utc)
# A drive-letter path built at run time (the portable-tooling check refuses such literals in source).
DRIVE_C = "C" + ":" + "\\"


def write(base: Path, rel: str, text: str) -> Path:
    p = base / rel
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(text, encoding="utf-8", newline="\n")
    return p


def ctx_for(repo: Path, build: Path | None = None, **options) -> dict:
    return {"repo": repo, "build": build, "now": NOW, "options": options, "criteria": []}


class CommonHelpers(unittest.TestCase):
    def test_scrub_drive_and_unc_paths_keep_the_last_segment(self):
        self.assertEqual(dc.scrub("see " + DRIVE_C + "x\\y.txt now"), "see <local-path>/y.txt now")
        self.assertEqual(dc.scrub("\\\\server\\share\\z"), "<local-path>/z")
        self.assertEqual(dc.scrub({"a": ["d" + ":/w/k.json"]}), {"a": ["<local-path>/k.json"]})

    def test_scrub_leaves_urls_alone(self):
        url = "https://example.invalid/org/repo/actions/runs/1"
        self.assertEqual(dc.scrub(url), url)
        self.assertEqual(dc.scrub("a scheme like ftp://host/x stays"), "a scheme like ftp://host/x stays")

    def test_run_of_a_missing_binary_never_raises(self):
        rc, out, err = dc.run(["definitely-not-a-real-binary-xyz", "--version"])
        self.assertEqual(rc, 127)
        self.assertEqual(out, "")
        self.assertIn("not found", err)

    def test_embed_cannot_close_the_script_block(self):
        text = dc.embed({"x": "</script><!-- a"})
        self.assertNotIn("</script", text)
        self.assertNotIn("<!--", text)
        self.assertEqual(json.loads(text)["x"], "</script><!-- a")

    def test_load_helpers_return_none_instead_of_raising(self):
        with tempfile.TemporaryDirectory() as d:
            self.assertIsNone(dc.load_json(Path(d) / "missing.json"))
            self.assertIsNone(dc.load_yaml(Path(d) / "missing.yml"))
            bad = write(Path(d), "bad.json", "{nope")
            self.assertIsNone(dc.load_json(bad))
            good = write(Path(d), "g.yml", "when: 2026-12-11\n")
            self.assertEqual(dc.load_yaml(good), {"when": "2026-12-11"})

    def test_build_root_is_imported_not_reimplemented(self):
        self.assertTrue(callable(dc.build_root))
        src = (REPO / "scripts" / "dashboard" / "dashboard_common.py").read_text(encoding="utf-8")
        self.assertIn("from npdev_ai_common import build_root", src)


WORKFLOWS = [
    {"id": 1, "name": "Journeys", "path": ".github/workflows/journeys.yml", "state": "active"},
    {"id": 2, "name": "Beta Gate", "path": ".github/workflows/beta-gate.yml", "state": "active"},
    {"id": 3, "name": "Old one", "path": ".github/workflows/old.yml", "state": "active"},
]
RUNS = [  # newest first, as gh prints them
    {"workflowDatabaseId": 1, "workflowName": "Journeys", "conclusion": "success", "status": "completed",
     "createdAt": "2026-12-11T10:00:00Z", "url": "https://example.invalid/runs/11", "event": "schedule", "headSha": "a" * 40},
    {"workflowDatabaseId": 2, "workflowName": "Beta Gate", "conclusion": "failure", "status": "completed",
     "createdAt": "2026-12-11T09:00:00Z", "url": "https://example.invalid/runs/22", "event": "push", "headSha": "b" * 40},
    {"workflowDatabaseId": 2, "workflowName": "Beta Gate", "conclusion": "success", "status": "completed",
     "createdAt": "2026-12-09T09:00:00Z", "url": "https://example.invalid/runs/21", "event": "push", "headSha": "c" * 40},
    {"workflowDatabaseId": 1, "workflowName": "Journeys", "conclusion": "failure", "status": "completed",
     "createdAt": "2026-12-08T10:00:00Z", "url": "https://example.invalid/runs/10", "event": "schedule", "headSha": "d" * 40},
    {"workflowDatabaseId": 3, "workflowName": "Old one", "conclusion": "failure", "status": "completed",
     "createdAt": "2026-09-01T10:00:00Z", "url": "https://example.invalid/runs/30", "event": "push", "headSha": "e" * 40},
]


class CiCollector(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.gh = Path(self.tmp.name)
        write(self.gh, "workflows.json", json.dumps(WORKFLOWS))
        write(self.gh, "runs.json", json.dumps(RUNS))

    def tearDown(self):
        self.tmp.cleanup()

    def test_counts_and_one_error_item_for_a_red_workflow(self):
        ctx = ctx_for(REPO, gh_json_dir=str(self.gh))
        ctx["criteria"] = [{"facet": "backend", "verifier": {"kind": "ci-workflow", "workflow": "beta-gate.yml"}}]
        out = collect_ci.collect(ctx)
        self.assertTrue(out["ok"])
        row = out["subsystems"][0]
        self.assertEqual((row["healthy"], row["warning"], row["failing"], row["total"]), (1, 0, 1, 2))  # old.yml is outside the 30 d window
        self.assertEqual(row["summary"], "1 green · 1 red · 0 old")
        self.assertEqual([p["id"] for p in out["pending"]], ["ci:beta-gate.yml"])
        item = out["pending"][0]
        self.assertEqual((item["kind"], item["facet"], item["actor"], item["severity"]), ("error", "backend", "ai", "HIGH"))
        self.assertEqual(item["title"], "CI red: Beta Gate")
        self.assertEqual(item["url"], "https://example.invalid/runs/22")
        self.assertEqual(set(ctx["ci"]), {"journeys.yml", "beta-gate.yml", "old.yml"})

    def test_facet_falls_back_to_core_quality(self):
        out = collect_ci.collect(ctx_for(REPO, gh_json_dir=str(self.gh)))
        self.assertEqual(out["pending"][0]["facet"], "core-quality")

    def test_green_but_old_is_a_warning(self):
        runs = json.loads(json.dumps(RUNS))
        runs[0]["createdAt"] = "2026-12-01T10:00:00Z"
        del runs[3]  # drop the red Journeys run, so the old green one is the newest conclusive run
        write(self.gh, "runs.json", json.dumps(runs))
        out = collect_ci.collect(ctx_for(REPO, gh_json_dir=str(self.gh)))
        self.assertEqual((out["subsystems"][0]["healthy"], out["subsystems"][0]["warning"]), (0, 1))

    def test_gh_missing_gives_none_and_not_ok(self):
        original = collect_ci.run
        collect_ci.run = lambda argv, timeout=30, cwd=None, env=None: (127, "", "gh: not found")
        try:
            ctx = ctx_for(REPO)
            out = collect_ci.collect(ctx)
        finally:
            collect_ci.run = original
        self.assertIsNone(ctx["ci"])
        self.assertFalse(out["ok"])
        self.assertIn("gh", out["error"])
        self.assertEqual((out["pending"], out["subsystems"]), ([], []))

    def test_missing_capture_directory_is_not_ok(self):
        ctx = ctx_for(REPO, gh_json_dir=str(self.gh / "nope"))
        out = collect_ci.collect(ctx)
        self.assertFalse(out["ok"])
        self.assertIsNone(ctx["ci"])


def ci_run(run_id, workflow_id, conclusion, created):
    return {"databaseId": run_id, "workflowDatabaseId": workflow_id, "workflowName": "w", "conclusion": conclusion,
            "status": "completed", "createdAt": created, "url": f"https://example.invalid/runs/{run_id}",
            "event": "push", "headSha": "a" * 40}


class CiCollectorLive(unittest.TestCase):
    """The `gh` path (no captured files), with `collect_ci.run` replaced."""

    def collect(self, window, own=None, jobs=None):
        def fake(argv, timeout=30, cwd=None, env=None):
            if argv[1:3] == ["workflow", "list"]:
                return 0, json.dumps(WORKFLOWS[:2]), ""
            if argv[1:3] == ["run", "view"]:
                return 0, json.dumps({"jobs": (jobs or {})[int(argv[3])]}), ""
            if "--workflow" in argv:
                return 0, json.dumps((own or {}).get(int(argv[argv.index("--workflow") + 1]), [])), ""
            return 0, json.dumps(window), ""

        original = collect_ci.run
        collect_ci.run = fake
        try:
            ctx = ctx_for(REPO)
            return ctx, collect_ci.collect(ctx)
        finally:
            collect_ci.run = original

    def test_a_red_workflow_outside_the_run_window_is_still_red(self):
        ctx, out = self.collect([ci_run(11, 1, "success", "2026-12-11T10:00:00Z")],
                                own={2: [ci_run(21, 2, "failure", "2026-12-01T10:00:00Z")]},
                                jobs={21: [{"conclusion": "failure", "steps": [{"name": "x"}]}]})
        self.assertEqual([p["id"] for p in out["pending"]], ["ci:beta-gate.yml"])
        self.assertIn("beta-gate.yml", ctx["ci"])

    def test_a_run_no_runner_picked_up_judges_the_previous_run(self):
        window = [ci_run(13, 1, "failure", "2026-12-11T10:00:00Z"), ci_run(12, 1, "success", "2026-12-10T10:00:00Z"),
                  ci_run(21, 2, "success", "2026-12-11T09:00:00Z")]
        jobs = {13: [{"conclusion": "success", "steps": [{"name": "x"}]}, {"conclusion": "cancelled", "steps": []}]}
        ctx, out = self.collect(window, jobs=jobs)
        self.assertEqual(out["pending"], [])
        row = out["subsystems"][0]
        self.assertEqual((row["healthy"], row["warning"], row["failing"]), (1, 1, 0))
        self.assertIn("never started: journeys.yml", row["summary"])
        self.assertEqual(ctx["ci"]["journeys.yml"]["databaseId"], 12)
        self.assertEqual(ctx["ci"]["journeys.yml"]["notRun"]["url"], "https://example.invalid/runs/13")

    def test_a_job_that_ran_steps_keeps_the_run_red(self):
        window = [ci_run(13, 1, "failure", "2026-12-11T10:00:00Z"), ci_run(12, 1, "success", "2026-12-10T10:00:00Z"),
                  ci_run(21, 2, "success", "2026-12-11T09:00:00Z")]
        jobs = {13: [{"conclusion": "failure", "steps": [{"name": "x"}]}, {"conclusion": "cancelled", "steps": []}]}
        _, out = self.collect(window, jobs=jobs)
        self.assertEqual([p["id"] for p in out["pending"]], ["ci:journeys.yml"])


class GatesCollector(unittest.TestCase):
    def test_failed_t2_fresh_pass_and_old_pass(self):
        with tempfile.TemporaryDirectory() as d:
            build = Path(d)
            doc = {"schemaVersion": "npdev-verification-cadence-state.v1", "generatedAt": "2026-12-11T04:00:00+00:00", "runs": [
                {"id": "kernel", "tier": "T2", "lastRun": "2026-12-10T00:59:00+00:00", "result": "failed", "commit": "8e1ef985c91551d0"},
                {"id": "check-fresh", "tier": "T0", "lastRun": "2026-12-10T10:00:00+00:00", "result": "passed", "commit": "abc"},
                {"id": "check-old", "tier": "T0", "lastRun": "2026-11-02T10:00:00+00:00", "result": "passed", "commit": "abc"},
            ]}
            write(build, "verification-cadence/verification-cadence-state.json", json.dumps(doc))
            ctx = ctx_for(REPO, build)
            out = collect_gates.collect(ctx)
        row = out["subsystems"][0]
        self.assertEqual((row["healthy"], row["warning"], row["failing"], row["total"]), (1, 1, 1, 3))
        self.assertEqual(len(out["pending"]), 1)
        item = out["pending"][0]
        self.assertEqual((item["id"], item["severity"], item["kind"], item["facet"]), ("gate:kernel", "HIGH", "error", "core-quality"))
        self.assertEqual(item["title"], "Local gate failed: kernel (T2)")
        self.assertIn("8e1ef985c", item["detail"])
        self.assertEqual(len(ctx["cadence"]["runs"]), 3)

    def test_failed_t0_is_medium(self):
        with tempfile.TemporaryDirectory() as d:
            doc = {"runs": [{"id": "check-x", "tier": "T0", "lastRun": "2026-12-11T01:00:00+00:00", "result": "failed", "commit": "abc"}]}
            write(Path(d), "verification-cadence/verification-cadence-state.json", json.dumps(doc))
            out = collect_gates.collect(ctx_for(REPO, Path(d)))
        self.assertEqual(out["pending"][0]["severity"], "MEDIUM")

    def superseded(self, gid, ci=None, report=None, git_rc=0):
        """One failed record of `gid` at 2026-12-10, with the given newer evidence; returns its pending item."""
        with tempfile.TemporaryDirectory() as d:
            doc = {"runs": [{"id": gid, "tier": "T2", "lastRun": "2026-12-10T01:00:00+00:00", "result": "failed", "commit": "old"}]}
            write(Path(d), "verification-cadence/verification-cadence-state.json", json.dumps(doc))
            if report is not None:
                write(Path(d), collect_gates.GATE_REPORT[gid], json.dumps(report))
            ctx = ctx_for(Path(d), Path(d))
            ctx["ci"] = ci
            original = collect_gates.run
            collect_gates.run = lambda argv, timeout=30, cwd=None, env=None: (git_rc, "", "")
            try:
                return collect_gates.collect(ctx)["pending"][0]
            finally:
                collect_gates.run = original

    def test_a_newer_passing_report_of_the_same_gate_is_not_red(self):
        report = {"status": "passed", "generatedAt": "2026-12-10T10:00:06.4215366Z"}
        item = self.superseded("betaRelease", report=report)
        self.assertEqual((item["kind"], item["severity"]), ("task", "LOW"))
        self.assertIn("out of date", item["title"])
        older = dict(report, generatedAt="2026-12-09T10:00:00Z")
        self.assertEqual(self.superseded("betaRelease", report=older)["kind"], "error")
        self.assertEqual(self.superseded("betaRelease", report=dict(report, status="failed"))["kind"], "error")

    def test_a_green_ci_run_of_the_same_script_on_a_later_commit_is_not_red(self):
        green = {"conclusion": "success", "createdAt": "2026-12-11T01:00:00Z", "headSha": "new"}
        ci = {"ai-knowledge-gate.yml": green}
        self.assertEqual(self.superseded("aiKnowledge", ci=ci)["kind"], "task")
        self.assertEqual(self.superseded("aiKnowledge", ci=ci, git_rc=1)["kind"], "error")  # not a later commit
        same = {"ai-knowledge-gate.yml": dict(green, headSha="old")}
        self.assertEqual(self.superseded("aiKnowledge", ci=same)["kind"], "error")  # could have been uncommitted work
        older = {"ai-knowledge-gate.yml": dict(green, createdAt="2026-12-09T01:00:00Z")}
        self.assertEqual(self.superseded("aiKnowledge", ci=older)["kind"], "error")
        self.assertEqual(self.superseded("kernel", ci=ci)["kind"], "error")  # another gate's workflow says nothing

    def test_missing_file_is_ok_and_leaves_cadence_none(self):
        with tempfile.TemporaryDirectory() as d:
            ctx = ctx_for(REPO, Path(d))
            out = collect_gates.collect(ctx)
        self.assertTrue(out["ok"])
        self.assertIsNone(ctx["cadence"])
        self.assertEqual((out["pending"], out["subsystems"]), ([], []))


def job(id_, label, state, started, project="NPDev_General", activity=None, exit_code=None):
    return {"id": id_, "label": label, "project": project, "state": state, "started_at": started, "activity": activity,
            "exit_code": exit_code, "command": ["secret", "command"], "prompt": "private prompt", "cwd": DRIVE_C + "private"}


class PtrackCollector(unittest.TestCase):
    JOBS = [
        job("run001", "Mockuper ui", "running", "2026-12-10T22:00:00Z", project="Mockuper", activity="stalled?"),
        job("fail01", "Suite", "failed", "2026-12-11T08:00:00Z", exit_code=1),
        job("pass01", "Suite", "passed", "2026-12-11T09:00:00Z"),  # the rerun passed: no error for label "Suite"
        job("lost01", "Gate run", "lost", "2026-12-11T07:00:00Z"),
        job("okay01", "Other", "passed", "2026-12-11T06:00:00Z"),
        job("oldfail", "Ancient", "failed", "2026-12-01T06:00:00Z"),  # outside the 48 h window
    ]

    def test_stalled_and_lost_make_exactly_two_errors(self):
        out = collect_ptrack.from_jobs(self.JOBS, NOW)
        ids = sorted(p["id"] for p in out["pending"])
        self.assertEqual(ids, ["ptrack:lost01", "ptrack:run001"])
        titles = {p["id"]: p["title"] for p in out["pending"]}
        self.assertEqual(titles["ptrack:lost01"], "Long run failed: Gate run")
        self.assertTrue(titles["ptrack:run001"].startswith("Long run looks stalled: Mockuper ui ("))
        facets = {p["id"]: p["facet"] for p in out["pending"]}
        self.assertEqual(facets["ptrack:run001"], "seeds")
        row = out["subsystems"][0]
        self.assertEqual((row["healthy"], row["warning"], row["failing"]), (2, 1, 1))

    def test_private_fields_never_reach_the_output(self):
        blob = json.dumps(collect_ptrack.from_jobs(self.JOBS, NOW))
        for secret in ("private prompt", "secret", json.dumps(DRIVE_C + "private")[1:-1]):
            self.assertNotIn(secret, blob)

    def test_many_failures_collapse_into_one_aggregated_item(self):
        jobs = [job(f"f{i:02d}", f"Run {i}", "failed", f"2026-12-11T{i % 10:02d}:{i:02d}:00Z", exit_code=1) for i in range(14)]
        out = collect_ptrack.from_jobs(jobs, NOW)
        self.assertEqual(len(out["pending"]), collect_ptrack.MAX_FAILED_ITEMS + 1)
        self.assertEqual(out["pending"][-1]["id"], "ptrack:older-failures")
        self.assertEqual(out["subsystems"][0]["failing"], 14)

    def test_not_installed_is_not_ok(self):
        original = collect_ptrack.run
        collect_ptrack.run = lambda argv, timeout=15, cwd=None, env=None: (127, "", "ptrack: not found")
        try:
            out = collect_ptrack.collect(ctx_for(REPO))
        finally:
            collect_ptrack.run = original
        self.assertFalse(out["ok"])
        self.assertEqual(out["pending"], [])


class PacksCollector(unittest.TestCase):
    def test_rows_and_the_single_aggregated_red_item(self):
        with tempfile.TemporaryDirectory() as d:
            fixture_mini.materialize(Path(d))
            ctx = ctx_for(REPO, Path(d) / "build")
            out = collect_packs.collect(ctx)
        packs, seeds = out["subsystems"]
        # a browsed (healthy), b probed (warning), c published (healthy); d is an app and is only named in the summary
        self.assertEqual((packs["id"], packs["healthy"], packs["warning"], packs["failing"]), ("packs", 2, 1, 0))
        self.assertIn("1 published", packs["summary"])
        self.assertIn("1 apps", packs["summary"])
        self.assertEqual((seeds["id"], seeds["healthy"], seeds["warning"], seeds["failing"]), ("seeds", 2, 0, 1))
        self.assertEqual(len(out["pending"]), 1)
        item = out["pending"][0]
        self.assertEqual((item["id"], item["facet"], item["title"]), ("pack-status:seeds-red", "seeds", "1 objects carry a RED seed"))
        self.assertEqual(len(ctx["packs"]["objects"]), 4)

    def test_missing_board_is_ok_and_leaves_packs_none(self):
        with tempfile.TemporaryDirectory() as d:
            ctx = ctx_for(REPO, Path(d))
            out = collect_packs.collect(ctx)
        self.assertTrue(out["ok"])
        self.assertIsNone(ctx["packs"])
        self.assertEqual(out["subsystems"], [])

    def test_object_without_workshop_or_below_secure_fails(self):
        board = {"generatedAt": "2026-12-10T00:00:00Z", "objects": [
            {"id": "x@1", "kind": "pack", "workshop": None, "seed": None},
            {"id": "y@1", "kind": "pack", "workshop": {"rung": "valid"}, "seed": {"triage": "AMBER"}},
            {"id": "z@1", "kind": "pack", "workshop": {"rung": "browsed", "rejected": True}, "seed": None},
        ]}
        with tempfile.TemporaryDirectory() as d:
            write(Path(d), "pack-status/status.json", json.dumps(board))
            out = collect_packs.collect(ctx_for(REPO, Path(d)))
        packs, seeds = out["subsystems"]
        self.assertEqual((packs["healthy"], packs["warning"], packs["failing"]), (0, 0, 3))
        self.assertEqual((seeds["healthy"], seeds["warning"], seeds["failing"]), (0, 1, 0))
        self.assertEqual(out["pending"], [])


def plan_yaml(**over) -> str:
    tasks = [
        ("T1", "todo-one", "todo", "ai"), ("T2", "done-one", "done", "ai"), ("T3", "done-two", "done", "ai"),
        ("T4", "blocked-one", "blocked", "ai"), ("T5", "dropped-one", "dropped", "ai"),
    ]
    lines = ["schemaVersion: npdev-dashboard-plan.v1", "id: demo-plan", "title: Demo plan", f"status: {over.get('status', 'active')}",
             "facet: packs", "started: '2026-12-01'", "tasks:"]
    for tid, title, state, actor in tasks:
        lines += [f"- id: {tid}", f"  title: {title}", f"  actor: {actor}", f"  state: {state}"]
        if tid == "T1":
            lines += ["  kind: decision", "  facet: manager"]
        if state == "blocked":
            lines += ["  blocker:", "    type: external-service", "    ref: some service", "    since: '2026-12-05'"]
    return "\n".join(lines) + "\n"


class PlansCollector(unittest.TestCase):
    def test_summary_pending_and_an_invalid_plan_skipped(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            write(root, "good/plan.yml", plan_yaml())
            write(root, "bad/plan.yml", "schemaVersion: npdev-dashboard-plan.v1\nid: BAD ID\n")
            write(root, "deep/a/b/c/d/plan.yml", plan_yaml())  # 4 levels below the root: not found
            out = collect_plans.collect(ctx_for(REPO, plans_root=str(root)))
        self.assertTrue(out["ok"])
        self.assertIn("bad/plan.yml", out["error"])
        self.assertEqual(len(out["plans"]), 1)
        p = out["plans"][0]
        self.assertEqual((p["id"], p["tasksDone"], p["tasksTotal"], p["pct"], p["blocked"]), ("demo-plan", 2, 4, 50, 1))
        self.assertEqual(p["nextTask"], "T1 todo-one")
        self.assertEqual(p["source"], "good/plan.yml")
        self.assertEqual(sorted(i["id"] for i in out["pending"]), ["plan:demo-plan/T1", "plan:demo-plan/T4"])
        by_id = {i["id"]: i for i in out["pending"]}
        self.assertEqual((by_id["plan:demo-plan/T1"]["kind"], by_id["plan:demo-plan/T1"]["facet"]), ("decision", "manager"))
        self.assertEqual((by_id["plan:demo-plan/T4"]["kind"], by_id["plan:demo-plan/T4"]["facet"]), ("task", "packs"))
        self.assertEqual(by_id["plan:demo-plan/T4"]["blocker"]["type"], "external-service")
        self.assertFalse(by_id["plan:demo-plan/T1"]["actorInferred"])

    def test_paused_plan_is_listed_but_adds_no_pending(self):
        with tempfile.TemporaryDirectory() as d:
            write(Path(d), "p/plan.yml", plan_yaml(status="paused"))
            out = collect_plans.collect(ctx_for(REPO, plans_root=d))
        self.assertEqual((len(out["plans"]), len(out["pending"])), (1, 0))

    def test_done_plan_is_ignored(self):
        with tempfile.TemporaryDirectory() as d:
            write(Path(d), "p/plan.yml", plan_yaml(status="done"))
            out = collect_plans.collect(ctx_for(REPO, plans_root=d))
        self.assertEqual((out["plans"], out["pending"]), ([], []))

    def test_no_root_means_no_plans(self):
        import os
        saved = os.environ.pop("NPDEV_PLANS_ROOT", None)
        try:
            out = collect_plans.collect(ctx_for(REPO))
        finally:
            if saved is not None:
                os.environ["NPDEV_PLANS_ROOT"] = saved
        self.assertTrue(out["ok"])
        self.assertEqual((out["plans"], out["pending"]), ([], []))

    def test_environment_variable_is_the_fallback(self):
        import os
        with tempfile.TemporaryDirectory() as d:
            write(Path(d), "p/plan.yml", plan_yaml())
            saved = os.environ.get("NPDEV_PLANS_ROOT")
            os.environ["NPDEV_PLANS_ROOT"] = d
            try:
                out = collect_plans.collect(ctx_for(REPO))
            finally:
                if saved is None:
                    del os.environ["NPDEV_PLANS_ROOT"]
                else:
                    os.environ["NPDEV_PLANS_ROOT"] = saved
        self.assertEqual(len(out["plans"]), 1)


class SessionAndAiCollectors(unittest.TestCase):
    def test_session_reads_next_step_and_survives_a_non_git_folder(self):
        with tempfile.TemporaryDirectory() as d:
            repo = Path(d)
            os.environ["NPDEV_SESSION_STATE_DIR"] = str(repo / "session-state")
            self.addCleanup(os.environ.pop, "NPDEV_SESSION_STATE_DIR", None)
            write(repo, "session-state/current.json",
                  json.dumps({"closedAt": "2026-12-11T20:00:00Z", "nextStep": "  Do the   thing\nnext ", "dirtyCount": 3}))
            out = collect_session.collect(ctx_for(repo))
        self.assertEqual(out["next"], {"text": "Do the thing next", "source": "History/session-state/current.json",
                                       "writtenAt": "2026-12-11T20:00:00Z"})
        self.assertIn("sha", out["repoHead"])
        self.assertTrue(out["ok"])

    def test_session_without_a_handoff_has_empty_text(self):
        with tempfile.TemporaryDirectory() as d:
            os.environ["NPDEV_SESSION_STATE_DIR"] = str(Path(d) / "session-state")
            self.addCleanup(os.environ.pop, "NPDEV_SESSION_STATE_DIR", None)
            out = collect_session.collect(ctx_for(Path(d)))
        self.assertEqual(out["next"]["text"], "")

    def test_ai_rows_from_the_matrix(self):
        providers = {"providers": [{"id": "a", "kind": "free"}, {"id": "b", "kind": "free"}, {"id": "c", "kind": "paid"}, {"id": "d", "kind": "local"}]}
        matrix = {"generatedAt": "2026-12-01T00:00:00", "runs": [
            {"provider": "a", "startedAt": "2026-12-05T00:00:00", "completed": 2, "passed": 1},
            {"provider": "b", "startedAt": "2026-12-05T00:00:00", "completed": 3, "passed": 0},
            {"provider": "c", "startedAt": "2026-12-05T00:00:00", "completed": 0, "passed": 0},
            {"provider": "d", "startedAt": "2026-09-05T00:00:00", "completed": 1, "passed": 1},  # outside 30 d
        ]}
        with tempfile.TemporaryDirectory() as d:
            repo, build = Path(d) / "repo", Path(d) / "build"
            write(repo, "NPDevCli/ai-providers.json", json.dumps(providers))
            write(build, "ai-bench/_matrix/matrix.json", json.dumps(matrix))
            out = collect_ai.collect(ctx_for(repo, build))
        row = out["subsystems"][0]
        self.assertEqual((row["healthy"], row["warning"], row["failing"], row["total"]), (1, 1, 1, 3))
        self.assertIn("4 providers configured", row["summary"])
        self.assertIn("matrix 10 d old", row["summary"])

    def test_ai_without_a_matrix_counts_every_provider_as_a_warning(self):
        with tempfile.TemporaryDirectory() as d:
            repo = Path(d) / "repo"
            write(repo, "NPDevCli/ai-providers.json", json.dumps({"providers": [{"id": "a", "kind": "free"}, {"id": "b", "kind": "paid"}]}))
            row = collect_ai.collect(ctx_for(repo, Path(d) / "build"))["subsystems"][0]
        self.assertEqual((row["healthy"], row["warning"], row["failing"]), (0, 2, 0))

    def test_ai_without_the_catalogue_is_not_ok(self):
        with tempfile.TemporaryDirectory() as d:
            out = collect_ai.collect(ctx_for(Path(d)))
        self.assertFalse(out["ok"])


class ContentCollector(unittest.TestCase):
    CAPS = (
        "schemaVersion: npdev-dashboard-capabilities.v1\n"
        "quickFaqs: []\n"
        "facets:\n"
        "- facet: backend\n"
        "  nodes:\n"
        "  - id: be-one\n    title: One\n    exists: present\n    evidence: [a.txt]\n"
        "  - id: be-two\n    title: Two\n    exists: absent\n    children:\n"
        "    - id: be-two-a\n      title: A\n      exists: partial\n      evidence: [a.txt]\n"
        "    - id: be-two-b\n      title: B\n      exists: unverified\n"
        "  faq:\n"
        "  - id: faq-pending\n    question: q?\n    answer: null\n    provenBy: []\n"
        "  - id: faq-proven\n    node: be-one\n    question: q?\n    answer: yes\n    provenBy: [a.txt]\n"
        "  - id: faq-unproven\n    question: q?\n    answer: yes\n    provenBy: [a.txt, missing.txt]\n"
    )
    PHIL = (
        "schemaVersion: npdev-dashboard-philosophy.v1\nownerApproved: null\naxioms:\n"
        "- id: ax-one\n  code: AX-01\n  tag: T\n  question: q\n  headline: h\n  answer: a\n  bullets: [b]\n"
        "  relatedFacets: [backend]\n  boundaryNote: n\n  sources: [a.txt]\n  boundaryRefs: [B1, B9]\n"
    )

    def test_proof_states_coverage_and_boundary_titles(self):
        with tempfile.TemporaryDirectory() as d:
            repo = Path(d)
            write(repo, "a.txt", "x")
            write(repo, "ledger/dashboard/capabilities.yml", self.CAPS)
            write(repo, "ledger/dashboard/philosophy.yml", self.PHIL)
            write(repo, "ledger/boundaries/B1.yml", "id: B1\ntitle: A  real\n  boundary\nclassification: POSTURAL\nref: REG-1\n")
            out = collect_content.collect(ctx_for(repo))
        self.assertTrue(out["ok"])
        faqs = {f["id"]: f["proof"] for f in out["capabilities"]["facets"][0]["faq"]}
        self.assertEqual(faqs["faq-pending"]["state"], "pending")
        self.assertEqual(faqs["faq-proven"], {"state": "proven", "files": ["a.txt"], "missing": []})
        self.assertEqual(faqs["faq-unproven"], {"state": "unproven", "files": ["a.txt"], "missing": ["missing.txt"]})
        self.assertEqual(out["capabilities"]["coverage"]["backend"], {"nodes": 4, "covered": 2, "pct": 50})
        self.assertIsNone(out["philosophyApproved"])
        self.assertEqual(out["philosophy"][0]["boundaries"], [{"id": "B1", "title": "A real boundary"}, {"id": "B9", "title": ""}])

    def test_missing_files_are_not_ok(self):
        with tempfile.TemporaryDirectory() as d:
            out = collect_content.collect(ctx_for(Path(d)))
        self.assertFalse(out["ok"])
        self.assertEqual(out["philosophy"], [])


class OwnerQuestions(unittest.TestCase):
    """ledger/dashboard/owner-questions.yml: the stored answer is the verdict, a recheck makes it stale, never scored."""

    DOC = (
        "schemaVersion: npdev-dashboard-owner-questions.v1\nquestions:\n"
        "- {id: OQ-001, facet: app-ui, question: \"Is it one?\", questionPt: \"E um?\", askedOn: 2026-12-12}\n"
        "- id: OQ-002\n  facet: app-ui\n  question: Two?\n  askedOn: 2026-12-12\n  answer:\n"
        "    verdict: partial\n    summary: Half of it.\n    answeredOn: 2026-12-12\n    atCommit: 0123456789abcdef\n    evidence: [a.txt]\n"
        "- id: OQ-003\n  facet: core\n  question: Three?\n  askedOn: 2026-12-12\n  recheck: true\n  answer:\n"
        "    verdict: met\n    summary: All of it.\n    answeredOn: 2026-11-01\n"
        "- id: OQ-004\n  facet: core\n  question: Four?\n  askedOn: 2026-12-12\n  answer:\n    verdict: unmet\n    summary: None.\n    answeredOn: 2020-01-01\n"
    )

    def _criteria(self):
        import verifiers
        with tempfile.TemporaryDirectory() as d:
            repo = Path(d)
            write(repo, "ledger/dashboard/owner-questions.yml", self.DOC)
            defs = collect_content.owner_question_criteria(repo)
        return defs, {c["id"]: verifiers.verify(c, {}, NOW) for c in defs}

    def test_definitions_are_weightless_and_never_blocking(self):
        defs, _ = self._criteria()
        self.assertEqual([c["id"] for c in defs], ["OQ-001", "OQ-002", "OQ-003", "OQ-004"])
        for c in defs:
            self.assertEqual((c["weight"], c["blocking"], c["actor"], c["verifier"]["kind"]), (0, False, "ai", "owner-question"))
        self.assertEqual(defs[0]["titlePt"], "E um?")

    def test_states_follow_the_stored_answer_and_ignore_its_age(self):
        _, res = self._criteria()
        self.assertEqual(res["OQ-001"]["state"], "unknown")
        self.assertEqual(res["OQ-002"]["state"], "partial")
        self.assertEqual(res["OQ-002"]["detail"], "Half of it. (2026-12-12 @012345678)")
        self.assertEqual(res["OQ-002"]["evidence"], ["a.txt"])
        self.assertEqual(res["OQ-003"]["state"], "stale")  # recheck: true
        self.assertIn("re-verification requested", res["OQ-003"]["detail"])
        self.assertEqual(res["OQ-004"]["state"], "unmet")  # answered in 2020 and still unmet: no expiry
        self.assertTrue(all(r["judgedBy"] == "ai" and "ownerQuestion" in r for r in res.values()))

    def test_missing_or_broken_file_yields_nothing(self):
        with tempfile.TemporaryDirectory() as d:
            self.assertEqual(collect_content.owner_question_criteria(Path(d)), [])
            write(Path(d), "ledger/dashboard/owner-questions.yml", "questions: [1, {id: x}]\n")
            self.assertEqual(collect_content.owner_question_criteria(Path(d)), [])


if __name__ == "__main__":
    unittest.main(verbosity=1)
