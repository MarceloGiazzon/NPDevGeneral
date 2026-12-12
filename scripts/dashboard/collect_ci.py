"""CI collector: the newest conclusive run of every workflow on main, from `gh` (or from captured JSON files).

collect(ctx) puts `ctx["ci"]` (workflow FILE name -> its newest conclusive run; None when gh was unavailable) for the
`ci-workflow` verifiers, and returns the `ci` subsystem row plus one `error` pending item per workflow that is red.

Never raises, never prompts for a login: gh missing, not authenticated or too slow means `ci = None` (every ci-workflow
criterion becomes unknown) and `ok = False` with the reason.
"""

from __future__ import annotations

import json
from pathlib import Path

import verifiers
from dashboard_common import empty_result, load_json, pending_item, run, subsystem_row

WORKFLOW_FIELDS = "id,name,path,state"
RUN_FIELDS = "workflowDatabaseId,workflowName,conclusion,status,createdAt,url,event,headSha"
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
    index = verifiers.ci_index(runs, workflows)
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
        elif days > OLD_DAYS:
            warning += 1
        else:
            healthy += 1
    summary = f"{healthy} green · {failing} red · {warning} old"
    row = subsystem_row("ci", "CI", "core-quality", healthy, warning, failing, summary, "gh run list --branch main")
    return {"pending": pending, "subsystems": [row], "ok": True}
