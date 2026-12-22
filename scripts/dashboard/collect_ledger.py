"""Ledger collector for the NPDev dashboard -- REFERENCE implementation (copy to scripts/dashboard/collect_ledger.py).

Reads ledger/items/*.yml (open work), ledger/closed.yml (one line per closed item) and
ledger/boundaries/*.yml (YAML, never markdown) and returns:
  - pending items (PendingItem dicts, schema dashboard-status.schema.json $defs.pendingItem) for every item whose
    status is OPEN or PARTIAL, and for every boundary classified HITTABLE or POSTURAL;
  - a count function used by the 'ledger' and 'ledger-item' verifiers.

Optional fields this collector honours on a ledger item (documented in ledger/README.md by task F0.6):
  facet:   a facet id; overrides the surface rules
  actor:   ai | owner | both
  blocker: {type, ref, since, note}  (same shape as $defs.blocker)
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

import yaml

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "quality"))
import ledger_closed  # noqa: E402

OPEN_STATUSES = ("OPEN", "PARTIAL")
OPEN_BOUNDARY_CLASSES = ("HITTABLE", "POSTURAL")
KIND_BY_TYPE = {"BUG": "bug", "GAP": "gap", "FEATURE": "task", "PROCESS": "task", "BOUNDARY": "boundary"}
OWNER_BLOCKERS = ("owner-decision", "owner-act")
DETAIL_MAX = 400


def _load_dir(directory: Path) -> list[dict]:
    out = []
    for path in sorted(directory.glob("*.yml")):
        data = yaml.safe_load(path.read_text(encoding="utf-8"))
        if isinstance(data, dict):
            data["_file"] = path.name
            out.append(data)
    return out


def load_items(repo: Path) -> list[dict]:
    """Item files plus closed lines. A closed line has id, status, closed and title only (no type/severity)."""
    return _load_dir(repo / "ledger" / "items") + ledger_closed.load_closed(repo / "ledger")


def item_ref(item: dict) -> str:
    """The repo file that holds this item."""
    return "ledger/closed.yml" if item.get("closed_line") else f"ledger/items/{item.get('_file') or item['id'] + '.yml'}"


def load_boundaries(repo: Path) -> list[dict]:
    return _load_dir(repo / "ledger" / "boundaries")


def norm(text) -> str:
    return " ".join(str(text or "").split()).lower()


def compile_rules(facets_doc: dict) -> list[tuple[re.Pattern, str]]:
    return [(re.compile(r["match"]), r["facet"]) for r in facets_doc["surfaceRules"]]


def facet_for_text(text: str, rules, fallback: str) -> tuple[str, bool]:
    """(facet, matched) -- matched False means the fallback was used."""
    t = norm(text)
    for rx, facet in rules:
        if rx.search(t):
            return facet, True
    return fallback, False


def facet_for_item(item: dict, rules, fallback: str) -> str:
    if item.get("facet"):
        return str(item["facet"])
    return facet_for_text(item.get("surface"), rules, fallback)[0]


def infer_actor(item: dict, blocker: dict | None) -> tuple[str, bool]:
    """(actor, inferred). Explicit 'actor' wins. Else: BOUNDARY -> none; an owner blocker -> owner; else ai."""
    if item.get("actor") in ("ai", "owner", "both"):
        return item["actor"], False
    if item.get("type") == "BOUNDARY":
        return "none", True
    if blocker and blocker.get("type") in OWNER_BLOCKERS:
        return "owner", True
    return "ai", True


def _clip(text) -> str:
    t = " ".join(str(text or "").split())
    return t if len(t) <= DETAIL_MAX else t[: DETAIL_MAX - 3] + "..."


def _iso(value) -> str | None:
    return None if value is None else str(value)


def pending_from_items(items: list[dict], rules, fallback: str) -> list[dict]:
    out = []
    for it in items:
        status = it.get("status")
        if status not in OPEN_STATUSES:
            continue
        blocker = it.get("blocker") if isinstance(it.get("blocker"), dict) else None
        if blocker and blocker.get("since") is not None:
            blocker = dict(blocker, since=str(blocker["since"]))
        actor, inferred = infer_actor(it, blocker)
        kind = "partial" if status == "PARTIAL" else KIND_BY_TYPE.get(it.get("type"), "gap")
        sev = it.get("severity")
        out.append({
            "id": f"ledger:{it['id']}",
            "kind": kind,
            "title": " ".join(str(it.get("title", "")).split()),
            "facet": facet_for_item(it, rules, fallback),
            "actor": actor,
            "actorInferred": inferred,
            "blocker": blocker,
            "severity": sev if sev in ("P0", "P1", "HIGH", "MEDIUM", "LOW") else None,
            "source": {"kind": "ledger", "ref": item_ref(it)},
            "openedAt": _iso(it.get("opened")),
            "detail": _clip(it.get("detail")),
        })
    return out


def pending_from_boundaries(boundaries: list[dict], rules, fallback: str) -> list[dict]:
    out = []
    for b in boundaries:
        if b.get("classification") not in OPEN_BOUNDARY_CLASSES:
            continue
        facet = b.get("facet") or facet_for_text(b.get("title"), rules, fallback)[0]
        out.append({
            "id": f"boundary:{b['id']}",
            "kind": "boundary",
            "title": " ".join(str(b.get("title", "")).split()),
            "facet": facet,
            "actor": "none",
            "actorInferred": True,
            "blocker": None,
            "severity": None,
            "source": {"kind": "boundary", "ref": f"ledger/boundaries/{b['_file']}"},
            "openedAt": None,
            "detail": _clip(f"{b.get('classification')} - {b.get('ref', '')}"),
        })
    return out


def count_matching(items: list[dict], where: dict, rules, fallback: str) -> int:
    """The 'ledger' verifier: how many items match every condition in 'where'."""
    n = 0
    for it in items:
        if "status" in where and it.get("status") not in where["status"]:
            continue
        if "severity" in where and it.get("severity") not in where["severity"]:
            continue
        if "type" in where and it.get("type") not in where["type"]:
            continue
        if "facet" in where and facet_for_item(it, rules, fallback) != where["facet"]:
            continue
        n += 1
    return n


def collect(repo: Path, facets_doc: dict) -> dict:
    rules, fallback = compile_rules(facets_doc), facets_doc["fallbackFacet"]
    items, bounds = load_items(repo), load_boundaries(repo)
    pending = pending_from_items(items, rules, fallback) + pending_from_boundaries(bounds, rules, fallback)
    return {
        "pending": pending,
        "items": items,  # kept in memory for the verifiers; never written to status.json
        "stats": {
            "items": len(items),
            "open": sum(1 for i in items if i.get("status") == "OPEN"),
            "partial": sum(1 for i in items if i.get("status") == "PARTIAL"),
            "boundaries": len(bounds),
            "boundariesOpen": sum(1 for b in bounds if b.get("classification") in OPEN_BOUNDARY_CLASSES),
        },
    }
