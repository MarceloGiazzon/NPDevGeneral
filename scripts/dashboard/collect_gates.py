"""Local gate collector: what the gate runners recorded on this machine.

Reads <build>/verification-cadence/verification-cadence-state.json (written by scripts/quality/cadence_state.py through
run-all-gates.ps1 and the other gate runners). The CI workflow that would say the same thing for pull requests never
runs on main, so this local record is the only gate evidence there is.

collect(ctx) puts `ctx["cadence"]` (the document, or None) for the `gate-cadence` verifiers and returns the `gates`
subsystem row plus one `error` pending item for every recorded run whose result is not `passed`. A missing file is not an
error: it means no gate has run on this machine.

Only run-all-gates.ps1 records these six gates, so running a gate script by itself leaves the old `failed` record. A
failed record with newer passing evidence of the SAME script is therefore not red: it becomes a `task` (refresh the
record). The evidence is the gate's own report file, or a green CI run of the workflow that runs that script, on a commit
made after the failed one. The `gate-cadence` criteria still read the record itself and are not affected.
"""

from __future__ import annotations

import verifiers
from dashboard_common import empty_result, load_json, pending_item, run, subsystem_row

STATE_REL = "verification-cadence/verification-cadence-state.json"
FRESH_DAYS = 7
# gate id -> the CI workflow that runs the same gate script (collect_ci.py fills ctx["ci"] before this collector)
CI_TWIN = {"aiKnowledge": "ai-knowledge-gate.yml", "runtimeHost": "npdev-ci-validation.yml"}
# gate id -> the report its script writes on every run, direct or not
GATE_REPORT = {"betaRelease": "scripts/reports/out/beta-release-gate-report.json"}


def superseded_by(ctx, record) -> str | None:
    """Why this failed record no longer describes the gate, or None when it still does."""
    failed_at = verifiers.parse_ts(record.get("lastRun"))
    if failed_at is None:
        return None
    gid = str(record.get("id"))
    rel = GATE_REPORT.get(gid)
    if rel:
        report = load_json(ctx["repo"] / rel)
        if isinstance(report, dict) and report.get("status") == "passed":
            at = verifiers.parse_ts(report.get("generatedAt"))
            if at is not None and at > failed_at:
                return f"its report passed on {str(report.get('generatedAt'))[:10]} ({rel})"
    ci_run = (ctx.get("ci") or {}).get(CI_TWIN.get(gid, ""))
    if ci_run and ci_run.get("conclusion") == "success":
        at = verifiers.parse_ts(ci_run.get("createdAt"))
        base, head = str(record.get("commit") or ""), str(ci_run.get("headSha") or "")
        # the same commit is not enough: the failure may have come from changes that were never committed
        if at is not None and at > failed_at and base and head and base != head:
            rc, _, _ = run(["git", "merge-base", "--is-ancestor", base, head], timeout=15, cwd=ctx["repo"])
            if rc == 0:
                return f"CI ran the same script green on {str(ci_run.get('createdAt'))[:10]} at {head[:9]}"
    return None


def collect(ctx) -> dict:
    build = ctx.get("build")
    doc = load_json(build / STATE_REL) if build is not None else None
    if not isinstance(doc, dict) or not isinstance(doc.get("runs"), list):
        ctx["cadence"] = None
        return empty_result(ok=True)
    ctx["cadence"] = doc
    now = ctx["now"]
    healthy = warning = failing = superseded = 0
    pending = []
    for r in sorted(doc["runs"], key=lambda r: str(r.get("id"))):
        gid, tier = str(r.get("id")), r.get("tier") or "?"
        ts = verifiers.parse_ts(r.get("lastRun"))
        if r.get("result") == "passed":
            if ts is not None and verifiers.age_days(ts, now) <= FRESH_DAYS:
                healthy += 1
            else:
                warning += 1
            continue
        opened = str(r.get("lastRun")) if r.get("lastRun") else None
        detail = f"last run {str(r.get('lastRun'))[:10]} at {str(r.get('commit'))[:9]}; result {r.get('result')}"
        newer = superseded_by(ctx, r)
        if newer:
            warning += 1
            superseded += 1
            pending.append(pending_item(
                f"gate:{gid}", "task", f"Local gate record is out of date: {gid} ({tier})", "core-quality", "ai", "gate", gid,
                severity="LOW", opened=opened,
                detail=f"{detail}; {newer}. Refresh: run-all-gates.ps1 -Only {gid}"))
            continue
        failing += 1
        pending.append(pending_item(
            f"gate:{gid}", "error", f"Local gate failed: {gid} ({tier})", "core-quality", "ai", "gate", gid,
            severity="HIGH" if tier in ("T2", "T3") else "MEDIUM", opened=opened, detail=detail))
    summary = f"{healthy} passed (≤ {FRESH_DAYS} d) · {failing} failed · {warning} old"
    if superseded:
        summary += f" ({superseded} of them a superseded failure)"
    row = subsystem_row("gates", "Local gates", "core-quality", healthy, warning, failing, summary,
                        STATE_REL.replace("verification-cadence", "{build}/verification-cadence", 1), doc.get("generatedAt"))
    return {"pending": pending, "subsystems": [row], "ok": True}
