"""Local gate collector: what the gate runners recorded on this machine.

Reads <build>/verification-cadence/verification-cadence-state.json (written by scripts/quality/cadence_state.py through
run-all-gates.ps1 and the other gate runners). The CI workflow that would say the same thing for pull requests never
runs on main, so this local record is the only gate evidence there is.

collect(ctx) puts `ctx["cadence"]` (the document, or None) for the `gate-cadence` verifiers and returns the `gates`
subsystem row plus one `error` pending item for every recorded run whose result is not `passed`. A missing file is not an
error: it means no gate has run on this machine.
"""

from __future__ import annotations

import verifiers
from dashboard_common import empty_result, load_json, pending_item, subsystem_row

STATE_REL = "verification-cadence/verification-cadence-state.json"
FRESH_DAYS = 7


def collect(ctx) -> dict:
    build = ctx.get("build")
    doc = load_json(build / STATE_REL) if build is not None else None
    if not isinstance(doc, dict) or not isinstance(doc.get("runs"), list):
        ctx["cadence"] = None
        return empty_result(ok=True)
    ctx["cadence"] = doc
    now = ctx["now"]
    healthy = warning = failing = 0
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
        failing += 1
        pending.append(pending_item(
            f"gate:{gid}", "error", f"Local gate failed: {gid} ({tier})", "core-quality", "ai", "gate", gid,
            severity="HIGH" if tier in ("T2", "T3") else "MEDIUM", opened=str(r.get("lastRun")) if r.get("lastRun") else None,
            detail=f"last run {str(r.get('lastRun'))[:10]} at {str(r.get('commit'))[:9]}; result {r.get('result')}"))
    summary = f"{healthy} passed (≤ {FRESH_DAYS} d) · {failing} failed · {warning} old"
    row = subsystem_row("gates", "Local gates", "core-quality", healthy, warning, failing, summary,
                        STATE_REL.replace("verification-cadence", "{build}/verification-cadence", 1), doc.get("generatedAt"))
    return {"pending": pending, "subsystems": [row], "ok": True}
