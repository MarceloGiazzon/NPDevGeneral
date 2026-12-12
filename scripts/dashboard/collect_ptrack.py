"""ptrack collector: the owner's tracker of long-running jobs (`ptrack list --all --json`).

Window: jobs that started in the last 48 h, plus any job still running. For every label only the NEWEST job counts (a
failed run followed by a passing rerun is not an error). Only the fields the page needs are kept: a job's command line,
prompt and working folder never leave this module.

Read-only: it never calls `ptrack stop`, `pause`, `resume` or `rerun`.
"""

from __future__ import annotations

import json

import verifiers
from dashboard_common import empty_result, pending_item, run, subsystem_row

WINDOW_HOURS = 48
MAX_FAILED_ITEMS = 10  # more failed jobs than this collapse into ONE aggregated item (the tracker also records deliberate RED runs)
FACET_BY_PROJECT = {
    "NPDev_General": "core-quality", "Mockuper": "seeds", "app-builder": "seeds",
    "ScrapForAI": "extensibility", "ProcessTrackerForAI": "extensibility",
}


def collect(ctx) -> dict:
    rc, stdout, stderr = run(["ptrack", "list", "--all", "--json"], timeout=15)
    if rc != 0:
        reason = (stderr.strip().splitlines() or ["no output"])[-1]
        return empty_result(ok=False, error=f"ptrack list failed (rc {rc}): {reason}"[:300])
    try:
        jobs = json.loads(stdout)
    except ValueError:
        return empty_result(ok=False, error="ptrack list printed invalid JSON")
    if not isinstance(jobs, list):
        return empty_result(ok=False, error="ptrack list printed an unexpected document")
    return from_jobs(jobs, ctx["now"])


def from_jobs(jobs: list, now) -> dict:
    newest: dict[str, tuple] = {}
    for j in jobs:
        ts = verifiers.parse_ts(j.get("started_at"))
        if ts is None:
            continue
        running = j.get("state") == "running"
        if not running and verifiers.age_days(ts, now) * 24 > WINDOW_HOURS:
            continue
        key = str(j.get("label") or j.get("id"))
        if key not in newest or ts > newest[key][0]:
            newest[key] = (ts, j)
    healthy = warning = failing = 0
    pending, overflow = [], []
    for _key, (ts, j) in sorted(newest.items(), key=lambda kv: kv[1][0], reverse=True):
        state, label = j.get("state"), str(j.get("label") or j.get("id"))
        facet = FACET_BY_PROJECT.get(j.get("project"), "core-quality")
        if state == "passed":
            healthy += 1
        elif state == "running":
            warning += 1
            if j.get("activity") == "stalled?":
                hours = verifiers.age_days(ts, now) * 24
                pending.append(pending_item(
                    f"ptrack:{j['id']}", "error", f"Long run looks stalled: {label} ({hours:.1f} h)", facet, "ai", "ptrack",
                    str(j["id"]), severity="MEDIUM", opened=j.get("started_at"),
                    detail=f"project {j.get('project')}; running since {j.get('started_at')} with no recent output"))
        elif state in ("failed", "lost"):
            failing += 1
            if failing > MAX_FAILED_ITEMS:
                overflow.append(j)
                continue
            pending.append(pending_item(
                f"ptrack:{j['id']}", "error", f"Long run failed: {label}",
                facet, "ai", "ptrack", str(j["id"]), severity="MEDIUM", opened=j.get("started_at"),
                detail=f"project {j.get('project')}; state {state}, exit code {j.get('exit_code')}, started {j.get('started_at')}"))
    if overflow:
        pending.append(pending_item(
            "ptrack:older-failures", "error", f"{len(overflow)} more long runs failed in the last {WINDOW_HOURS} h", "core-quality",
            "ai", "ptrack", "ptrack list --all --json", severity="LOW", opened=overflow[0].get("started_at"),
            detail=f"only the newest {MAX_FAILED_ITEMS} failed runs are listed one by one; run `ptrack list --all` for the rest"))
    summary = f"{healthy} passed · {warning} running · {failing} failed/lost (last {WINDOW_HOURS} h)"
    row = subsystem_row("ptrack", "ptrack", "core-quality", healthy, warning, failing, summary, "ptrack list --all --json")
    return {"pending": pending, "subsystems": [row], "ok": True}
