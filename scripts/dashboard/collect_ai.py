"""AI collector: how many providers NPDev knows, and which of them passed a bench run recently.

Reads NPDevCli/ai-providers.json (the shipped catalogue: provider ids and kinds only) and the bench matrix
(<build>/ai-bench/_matrix/matrix.json). It never reads a key or a secret and never calls a provider.

Row `ai`, over bench runs started in the last 30 days, grouped by provider:
  healthy = a provider with at least one run where passed > 0
  failing = a provider with completed runs and no pass
  warning = a provider whose runs never completed (infrastructure: quota, output cap, timeouts)
Without a matrix every configured provider counts as a warning (nothing was measured).
"""

from __future__ import annotations

import verifiers
from dashboard_common import empty_result, load_json, subsystem_row

CATALOGUE = "NPDevCli/ai-providers.json"
MATRIX_REL = "ai-bench/_matrix/matrix.json"
WINDOW_DAYS = 30


def collect(ctx) -> dict:
    catalogue = load_json(ctx["repo"] / CATALOGUE)
    if not isinstance(catalogue, dict) or not isinstance(catalogue.get("providers"), list):
        return empty_result(ok=False, error=f"{CATALOGUE} missing or invalid")
    providers = [p for p in catalogue["providers"] if isinstance(p, dict) and p.get("id")]
    kinds: dict[str, int] = {}
    for p in providers:
        kinds[str(p.get("kind"))] = kinds.get(str(p.get("kind")), 0) + 1
    kinds_text = ", ".join(f"{n} {k}" for k, n in sorted(kinds.items()))
    now = ctx["now"]
    build = ctx.get("build")
    matrix = load_json(build / MATRIX_REL) if build is not None else None
    if not isinstance(matrix, dict) or not isinstance(matrix.get("runs"), list):
        row = subsystem_row("ai", "AI providers", "ai", 0, len(providers), 0,
                            f"{len(providers)} providers configured ({kinds_text}) · no bench matrix", CATALOGUE)
        return {"pending": [], "subsystems": [row], "ok": True}
    per: dict[str, dict] = {}
    for r in matrix["runs"]:
        ts = verifiers.parse_ts(r.get("startedAt"))
        if ts is None or verifiers.age_days(ts, now) > WINDOW_DAYS:
            continue
        s = per.setdefault(str(r.get("provider")), {"passed": 0, "completed": 0})
        s["passed"] += int(r.get("passed") or 0)
        s["completed"] += int(r.get("completed") or 0)
    healthy = sum(1 for s in per.values() if s["passed"] > 0)
    failing = sum(1 for s in per.values() if s["passed"] == 0 and s["completed"] > 0)
    warning = len(per) - healthy - failing
    gen = verifiers.parse_ts(matrix.get("generatedAt"))
    age = f"matrix {verifiers.age_days(gen, now):.0f} d old" if gen else "matrix age unknown"
    row = subsystem_row("ai", "AI providers", "ai", healthy, warning, failing,
                        f"{len(providers)} providers configured ({kinds_text}) · {age}", "{build}/" + MATRIX_REL, matrix.get("generatedAt"))
    return {"pending": [], "subsystems": [row], "ok": True}
