"""CI collector: the newest conclusive run of every workflow on main, from `gh` (or from captured JSON files).

collect(ctx) puts `ctx["ci"]` (workflow FILE name -> its newest conclusive run; None when gh was unavailable) for the
`ci-workflow` verifiers, and returns the `ci` subsystem row plus one `error` pending item per workflow that is red.

One `gh run list` of the newest 200 runs covers only a few days of pushes, so a workflow with no conclusive run in it
(path-filtered, weekly, monthly, manual) is read by itself: without that its red disappears and its green is unknown.
A run that GitHub marks failed although no job ran a single step (no hosted runner picked the job up) says nothing about
the code: the previous conclusive run is judged instead and the run is noted as `notRun`.

Never raises, never prompts for a login: gh missing, not authenticated or too slow means `ci = None` (every ci-workflow
criterion becomes unknown) and `ok = False` with the reason.
"""

from __future__ import annotations

import json
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import verifiers
from dashboard_common import empty_result, load_json, pending_item, run, subsystem_row

WORKFLOW_FIELDS = "id,name,path,state"
RUN_FIELDS = "databaseId,workflowDatabaseId,workflowName,conclusion,status,createdAt,url,event,headSha"
FAILED = ("failure", "timed_out", "startup_failure")
WINDOW_DAYS = 30  # a workflow whose newest conclusive run is older than this is not reported as red or green
OLD_DAYS = 7      # green but older than this counts as a warning ("old")


def _read_gh(ctx):
    """(workflows, runs, error). Captured files win over gh when --gh-json-dir was given."""
    gh_dir = (ctx.get("options") or {}).get("gh_json_dir")
    if gh_dir:
        workflows, runs = load_json(Path(gh_dir) / "workflows.json"), load_json(Path(gh_dir) / "runs.json")
        if not isinstance(workflows, list) or not isinstance(runs, list):
            return None, None, f"workflows.json / runs.json not found or invalid in {gh_dir}"
        return workflows, runs, ""
    repo = ctx["repo"]
    out = []
    for argv in (["gh", "workflow", "list", "--limit", "200", "--json", WORKFLOW_FIELDS],
                 ["gh", "run", "list", "--branch", "main", "--limit", "200", "--json", RUN_FIELDS]):
        rc, stdout, stderr = run(argv, timeout=30, cwd=repo)
        if rc != 0:
            reason = (stderr.strip().splitlines() or ["no output"])[-1]
            return None, None, f"{' '.join(argv[:3])} failed (rc {rc}): {reason}"[:300]
        try:
            out.append(json.loads(stdout))
        except ValueError:
            return None, None, f"{' '.join(argv[:3])} printed invalid JSON"
    return out[0], out[1], ""


def _gh_json(repo, argv):
    """The parsed output of one extra gh call, or None: an extra call that fails only means less detail."""
    rc, stdout, _ = run(argv, timeout=30, cwd=repo)
    if rc != 0:
        return None
    try:
        return json.loads(stdout)
    except ValueError:
        return None


def _never_ran(repo, run_id) -> bool:
    """True when every job that did not succeed was cancelled before its first step: the code was never evaluated."""
    doc = _gh_json(repo, ["gh", "run", "view", str(run_id), "--json", "jobs"])
    jobs = doc.get("jobs") if isinstance(doc, dict) else None
    bad = [j for j in jobs or [] if j.get("conclusion") not in ("success", "skipped")]
    return bool(bad) and all(j.get("conclusion") == "cancelled" and not j.get("steps") for j in bad)


def _resolve(ctx, workflows, runs):
    """(workflow file -> newest run that judged the code, workflow file -> newer run that never started)."""
    repo, now = ctx["repo"], ctx["now"]
    filled, checked, dead, never = set(), set(), set(), {}

    def own_runs(w):
        return _gh_json(repo, ["gh", "run", "list", "--workflow", str(w["id"]), "--branch", "main", "--limit", "20",
                               "--json", RUN_FIELDS])

    def red_and_unchecked(r):
        ts = verifiers.parse_ts(r.get("createdAt"))
        return (r.get("conclusion") in FAILED and r.get("databaseId") is not None and r["databaseId"] not in checked
                and ts is not None and verifiers.age_days(ts, now) <= WINDOW_DAYS)

    with ThreadPoolExecutor(max_workers=8) as pool:
        while True:
            index = verifiers.ci_index([r for r in runs if r.get("databaseId") not in dead], workflows)
            missing = [w for w in workflows if Path(w["path"]).name not in index and w["id"] not in filled]
            if missing:  # outside the 200-run window
                for own in pool.map(own_runs, missing):
                    runs = runs + (own if isinstance(own, list) else [])
                filled.update(w["id"] for w in missing)
                continue
            red = [(file, r) for file, r in index.items() if red_and_unchecked(r)]
            gone = list(pool.map(lambda item: _never_ran(repo, item[1]["databaseId"]), red))
            checked.update(r["databaseId"] for _, r in red)
            for (file, r), never_started in zip(red, gone):
                if never_started:
                    dead.add(r["databaseId"])
                    never.setdefault(file, r)
            if not any(gone):
                break
    for file, r in never.items():
        if file in index:
            index[file] = dict(index[file], notRun={"createdAt": r.get("createdAt"), "url": r.get("url")})
    return index, never


def _criterion_facets(ctx) -> dict[str, str]:
    """workflow file -> the facet of the criterion that names it (first one wins)."""
    out: dict[str, str] = {}
    for c in ctx.get("criteria") or []:
        v = c.get("verifier") or {}
        if v.get("kind") == "ci-workflow" and v.get("workflow") and v["workflow"] not in out:
            out[v["workflow"]] = c.get("facet")
    return out


def collect(ctx) -> dict:
    workflows, runs, error = _read_gh(ctx)
    if workflows is None:
        ctx["ci"] = None
        return empty_result(ok=False, error=error)
    if (ctx.get("options") or {}).get("gh_json_dir"):  # captured files: no further gh calls
        index, never = verifiers.ci_index(runs, workflows), {}
    else:
        index, never = _resolve(ctx, workflows, runs)
    ctx["ci"] = index
    now = ctx["now"]
    facets = _criterion_facets(ctx)
    names = {Path(w["path"]).name: w.get("name") for w in workflows}
    healthy = warning = failing = 0
    pending = []
    for file, r in sorted(index.items()):
        ts = verifiers.parse_ts(r.get("createdAt"))
        days = verifiers.age_days(ts, now) if ts else None
        if days is None or days > WINDOW_DAYS:
            continue
        if r.get("conclusion") in FAILED:
            failing += 1
            name = names.get(file) or r.get("workflowName") or file
            pending.append(pending_item(
                f"ci:{file}", "error", f"CI red: {name}", facets.get(file) or "core-quality", "ai", "ci", file,
                severity="HIGH", url=r.get("url"), opened=r.get("createdAt"),
                detail=f"last run {r.get('conclusion')} {days:.1f} d ago at {str(r.get('headSha'))[:9]} ({r.get('event')})"))
        elif days > OLD_DAYS or file in never:
            warning += 1
        else:
            healthy += 1
    summary = f"{healthy} green · {failing} red · {warning} old"
    if never:
        summary += f" · {len(never)} newest run(s) never started: {', '.join(sorted(never))}"
    row = subsystem_row("ci", "CI", "core-quality", healthy, warning, failing, summary, "gh run list --branch main")
    return {"pending": pending, "subsystems": [row], "ok": True}
