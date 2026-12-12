"""Readiness math for the NPDev dashboard -- REFERENCE implementation (copy to scripts/dashboard/readiness.py unchanged).

Pure functions, stdlib only, no I/O. Everything that turns criterion states into percentages lives here and nowhere
else, so the numbers on the page have exactly one definition.

Rules (PLAN.md section "Readiness math"):
  value(state): met = 1.0, partial = 0.5, unmet = 0.0, stale = 0.0, unknown = excluded from numerator AND denominator.
  facet readiness = round(100 * sum(weight * value) / sum(weight)) over the facet's KNOWN criteria; None when it has none.
  capped: a blocking criterion whose state is ANYTHING BUT met (partial, unmet, stale, unknown) caps the facet at CAP (79).
          The same rule caps the milestone. Unknown counts here on purpose: a blocking criterion nobody can confirm (the
          milestone's own definition, a gate with no recorded run) must not let the number look almost done.
  milestone readiness = the same formula over ALL known criteria (not an average of facet percentages).
"""

from __future__ import annotations

CAP = 79
STATE_VALUE = {"met": 1.0, "partial": 0.5, "unmet": 0.0, "stale": 0.0}
RED_STATES = ("partial", "unmet", "stale", "unknown")  # for BLOCKING criteria only
STATES = ("met", "partial", "unmet", "stale", "unknown")


def _score(criteria: list[dict]) -> dict:
    known = [c for c in criteria if c["state"] != "unknown"]
    total_w = sum(c["weight"] for c in known)
    got = sum(c["weight"] * STATE_VALUE[c["state"]] for c in known)
    readiness = None if total_w == 0 else int(round(100 * got / total_w))
    blocking_red = [c["id"] for c in criteria if c["blocking"] and c["state"] in RED_STATES]
    capped = False
    if readiness is not None and blocking_red and readiness > CAP:
        readiness, capped = CAP, True
    elif blocking_red:
        capped = True  # still report the cap even when the number is already below it
    return {
        "readiness": readiness,
        "criteriaMet": sum(1 for c in criteria if c["state"] == "met"),
        "criteriaPartial": sum(1 for c in criteria if c["state"] == "partial"),
        "criteriaKnown": len(known),
        "criteriaTotal": len(criteria),
        "capped": capped,
        "blockingRed": blocking_red,
    }


def facet_scores(criteria: list[dict], facet_ids: list[str]) -> dict[str, dict]:
    """facet id -> score dict. Every facet id appears, even with no criteria (readiness None)."""
    out = {}
    for fid in facet_ids:
        out[fid] = _score([c for c in criteria if c["facet"] == fid])
    return out


def milestone_score(criteria: list[dict]) -> dict:
    return _score(criteria)


def sources_ratio(criteria: list[dict]) -> dict:
    """How many KNOWN criteria were decided by a script vs judged by a person or an AI."""
    known = [c for c in criteria if c["state"] != "unknown"]
    script = sum(1 for c in known if c["judgedBy"] == "script")
    judged = len(known) - script
    pct = 0 if not known else int(round(100 * script / len(known)))
    return {"script": script, "judged": judged, "scriptPct": pct}


def trend(previous: dict | None, current_readiness: int | None, key: str | None = None) -> int | None:
    """Delta against the previous history entry. previous = one parsed line of history.jsonl:
    {"generatedAt": ..., "milestone": 63, "facets": {"packs": 71, ...}}. key=None -> milestone, else a facet id."""
    if previous is None or current_readiness is None:
        return None
    before = previous.get("milestone") if key is None else (previous.get("facets") or {}).get(key)
    if before is None:
        return None
    return current_readiness - before


def history_entry(generated_at: str, milestone: dict, facets: dict[str, dict]) -> dict:
    """The one line appended to history.jsonl per build."""
    return {
        "generatedAt": generated_at,
        "milestone": milestone["readiness"],
        "facets": {fid: s["readiness"] for fid, s in facets.items()},
    }
