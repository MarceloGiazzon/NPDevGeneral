"""Pack collector: the status board written by `npdev pack workshop status-board` (<build>/pack-status/status.json).

This module only READS the board; it never runs the board command (that reads the whole workshop). A missing board is
not an error: `ctx["packs"]` stays None and the `pack-count` criteria become unknown.

Rows:
  packs  over objects of kind pack and solution (apps have no workshop ladder; they are named in the summary):
         healthy = rung browsed or higher, warning = rung secure..populated, failing = rejected, below secure, or no workshop.
  seeds  over objects whose seed has a triage: GREEN healthy, AMBER (YELLOW) warning, RED failing.
Pending: ONE aggregated `error` item while RED seeds exist (hundreds of rows would bury the queue).
"""

from __future__ import annotations

import verifiers
from dashboard_common import empty_result, load_json, pending_item, subsystem_row

BOARD_REL = "pack-status/status.json"
RUNGS = verifiers.RUNGS
WARNING_RUNGS = ("secure", "probed", "populated")


def collect(ctx) -> dict:
    build = ctx.get("build")
    board = load_json(build / BOARD_REL) if build is not None else None
    if not isinstance(board, dict) or not isinstance(board.get("objects"), list):
        ctx["packs"] = None
        return empty_result(ok=True)
    ctx["packs"] = board
    objects = board["objects"]
    now = ctx["now"]
    healthy = warning = failing = 0
    published = apps = 0
    seeds = {"GREEN": 0, "AMBER": 0, "RED": 0}
    for o in objects:
        if o.get("published") or (o.get("workshop") or {}).get("rung") == "published":
            published += 1
        triage = (o.get("seed") or {}).get("triage")
        triage = "AMBER" if triage == "YELLOW" else triage
        if triage in seeds:
            seeds[triage] += 1
        if o.get("kind") == "app":
            apps += 1
            continue
        w = o.get("workshop") or {}
        rung = w.get("rung")
        if w.get("rejected") or rung not in RUNGS or RUNGS.index(rung) < RUNGS.index("secure"):
            failing += 1
        elif rung in WARNING_RUNGS:
            warning += 1
        else:
            healthy += 1
    ts = verifiers.parse_ts(board.get("generatedAt"))
    age = f"board {verifiers.age_days(ts, now):.0f} d old" if ts else "board age unknown"
    summary = f"{healthy} browsed+ · {published} published · {apps} apps · {age}"
    source = "{build}/" + BOARD_REL
    rows = [
        subsystem_row("packs", "Packs", "packs", healthy, warning, failing, summary, source, board.get("generatedAt")),
        subsystem_row("seeds", "Seeds", "seeds", seeds["GREEN"], seeds["AMBER"], seeds["RED"],
                      f"{seeds['GREEN']} GREEN · {seeds['AMBER']} AMBER · {seeds['RED']} RED", source, board.get("generatedAt")),
    ]
    pending = []
    if seeds["RED"] > 0:
        pending.append(pending_item(
            "pack-status:seeds-red", "error", f"{seeds['RED']} objects carry a RED seed", "seeds", "ai", "pack-status",
            "pack-status/status.json", severity="LOW", opened=board.get("generatedAt"),
            detail="aggregated on purpose: packs and seeds are not the owner's current priority; see the seed triage in the status board"))
    return {"pending": pending, "subsystems": rows, "ok": True}
