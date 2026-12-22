"""The two smaller views of the assembled dashboard data (dashboard plan F5): the plain-text digest and the public page.

* digest_lines(): at most 30 lines of ASCII, taken from the SAME data dict the page embeds, so the milestone % and the
  capped-by ids can never differ from the page. This is what an AI session reads instead of opening the ledger.
* public_data(): the same data with everything private removed (pending items, plans, subsystems, criteria, percentages,
  ledger item paths, commit subject). The page template switches to its public mode when `data.public` is true.
* public_leaks(): the guard build_dashboard runs on the finished public page; a hit means nothing is written.

Pure functions, no I/O.
"""

from __future__ import annotations

import copy
import re

MAX_DIGEST_LINES = 30
LIST_SIZE = 5
LINE_WIDTH = 140
PUBLIC_FORBIDDEN = ("ledger/items", "ledger/closed", "github.com")
DRIVE_RE = re.compile(r"(?<![A-Za-z0-9])[A-Za-z]:[\\/]")
PUBLIC_FACET_KEYS = ("id", "index", "word", "title", "titlePt", "summary", "summaryPt", "lens", "color")


def _clip(text, width: int) -> str:
    text = " ".join(str(text).split())
    return text if len(text) <= width else text[: width - 3] + "..."


def _arrow(trend) -> str:
    if not trend:
        return ""
    return f" ^{trend}" if trend > 0 else f" v{abs(trend)}"


SKIPPED_DETAIL = "command verifiers skipped (--no-commands)"  # verifiers.v_command's detail when commands are off


def _skipped_note(data: dict) -> str:
    """A fast build leaves the command criteria unknown; the digest must say its % is not the full one."""
    n = sum(1 for c in data.get("criteria", []) if c.get("detail") == SKIPPED_DETAIL)
    return f" (fast build: {n} command check(s) not run, so this % can differ from the full build)" if n else ""


def digest_lines(data: dict, columns_of, sort_key) -> list[str]:
    """`columns_of(item)` and `sort_key(item)` are the work-queue rule and order of build_dashboard (one definition)."""
    m = data["milestone"]
    pct = "n/a" if m["readiness"] is None else f"{m['readiness']}%"
    lines = [
        f"NPDev dashboard digest - {data['generatedAt']} - {(data['repoHead'].get('sha') or '')[:9]}",
        f"{m['title']}: {pct}{' (capped)' if m['capped'] else ''}{_arrow(m.get('trend'))} - {m['criteriaMet']} met / {m['criteriaKnown']} known / "
        f"{m['criteriaTotal']} criteria, {data['sourcesRatio']['scriptPct']}% decided by scripts",
        "capped by: " + (" ".join(m["blockingRed"]) or "nothing") + _skipped_note(data),
    ]
    for f in data["facets"]:
        fpct = "   -" if f["readiness"] is None else f"{f['readiness']:>3}%"
        unk = f.get("criteriaTotal", 0) - f.get("criteriaKnown", 0)
        unk_txt = f" ?{unk}" if unk > 0 and f["readiness"] is not None else ""
        lines.append(f"  {f['index']:02d} {f['word']:<10} {fpct}{unk_txt}{' locked' if f['capped'] else ''}{_arrow(f.get('trend'))}{'  FOCUS' if f['focus'] == 'focus' else ''}")
    by_id = {i["id"]: i for i in data["pending"]}
    waiting = [by_id[i] for i in data["waitingForOwner"] if i in by_id]
    lines.append(f"waiting for owner ({len(waiting)}{', first ' + str(LIST_SIZE) if len(waiting) > LIST_SIZE else ''}):" + ("" if waiting else " none"))
    lines += [f"  - {_clip(i['title'], 110)}" for i in waiting[:LIST_SIZE]]
    blocked = sorted((i for i in data["pending"] if "blocked" in columns_of(i)), key=sort_key)
    lines.append(f"blocked ({len(blocked)}{', first ' + str(LIST_SIZE) if len(blocked) > LIST_SIZE else ''}):" + ("" if blocked else " none"))
    lines += [f"  - {_clip(i['title'], 100)} [{i['blocker']['type']}]" for i in blocked[:LIST_SIZE]]
    red = [i["title"] for i in data["pending"] if i["kind"] == "error" and i["id"].startswith(("ci:", "gate:"))]
    lines.append("red CI/gates: " + ("none" if not red else "; ".join(_clip(t, 40) for t in red[:3]) + (f"; +{len(red) - 3} more" if len(red) > 3 else "")))
    oq = [c for c in data["criteria"] if c.get("ownerQuestion")]
    if oq:
        n = lambda *states: sum(1 for c in oq if c["state"] in states)  # noqa: E731
        lines.append(f"owner questions ({len(oq)}): {n('met')} yes, {n('partial')} partly, {n('unmet')} no, "
                     f"{n('stale')} to re-verify, {n('unknown')} unanswered")
    plans = [f"{_clip(p['title'], 40)} {p['pct']}% ({p['tasksDone']}/{p['tasksTotal']})" for p in data["plans"]]
    lines.append("plans: " + (" | ".join(plans[:3]) if plans else "none"))
    lines = [_clip(line, LINE_WIDTH) if not line.startswith("  ") else line[:LINE_WIDTH] for line in lines]
    if len(lines) > MAX_DIGEST_LINES:  # cannot happen with LIST_SIZE 5 and 12 facets; kept so the promise is a fact, not a hope
        lines = lines[: MAX_DIGEST_LINES - 1] + ["... (digest truncated)"]
    return lines


def _public_path(path: str) -> bool:
    return not path.startswith(("ledger/items/", "ledger/closed."))


def _clean_faq(faq: dict) -> None:
    for key in ("provenBy", "answerSources"):
        if key in faq:
            faq[key] = [p for p in faq[key] if _public_path(p)]
    proof = faq.get("proof")
    if proof:
        proof["files"] = [p for p in proof.get("files", []) if _public_path(p)]
        proof["missing"] = [p for p in proof.get("missing", []) if _public_path(p)]


def _clean_nodes(nodes: list) -> None:
    for node in nodes:
        node["evidence"] = [p for p in node.get("evidence", []) if _public_path(p)]
        _clean_nodes(node.get("children", []))


def public_data(data: dict) -> dict:
    caps = copy.deepcopy(data["capabilities"])
    for facet in caps.get("facets", []):
        _clean_nodes(facet.get("nodes", []))
        for faq in facet.get("faq", []):
            _clean_faq(faq)
    m = data["milestone"]
    return {
        "public": True, "schemaVersion": data["schemaVersion"], "generatedAt": data["generatedAt"],
        "repoHead": {"sha": "", "subject": ""},
        "milestone": {"id": m["id"], "title": "NPDev", "targetDate": None, "readiness": None, "criteriaMet": 0, "criteriaPartial": 0,
                      "criteriaKnown": 0, "criteriaTotal": 0, "capped": False, "blockingRed": [], "trend": None},
        "sourcesRatio": {"script": 0, "judged": 0, "scriptPct": 0},
        "facets": [{**{k: f[k] for k in PUBLIC_FACET_KEYS if k in f}, "focus": "normal"} for f in data["facets"]],
        "criteria": [], "pending": [], "plans": [], "subsystems": [], "waitingForOwner": [],
        "next": {"text": "", "source": "", "writtenAt": None}, "collectors": [],
        "philosophy": copy.deepcopy(data["philosophy"]), "philosophyApproved": data["philosophyApproved"],
        "capabilities": caps, "nodeScores": {}, "trendSeries": [], "lenses": data["lenses"], "links": data["links"], "strings": data["strings"],
    }


def public_leaks(page: str) -> list[str]:
    """What must never be in the public page; an empty list means it is clean."""
    found = [token for token in PUBLIC_FORBIDDEN if token in page]
    if DRIVE_RE.search(page):
        found.append("a path with a drive letter")
    return found
