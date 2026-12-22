#!/usr/bin/env python3
"""Single fan-out builder for the NPDev AI knowledge substrate.

Reads the committed sources of truth --
  - NPDevMcp/knowledge/cards/*.json          (durable findings: gotcha|gap|constraint|error-fix|recipe)
  - NPDevMcp/knowledge/platform-status.json  (derived projection of the gaps ledger)
  - NPDevSamples/ai-scenarios/*/          (negative scenarios: broken model + expected failure class)
-- validates them, and fans them out into the three build artifacts the MCP tools consume, under
<Build>/npdev-ai/ (never committed, per the build-output policy):

  - rag-index.json       (via build_rag_index -- now includes knowledge cards)  [idea 1]
  - failure-index.json   (signature -> precedent fix)                            [idea 2]
  - capabilities.json    (platform status items + constraint/gap cards)          [idea 3]

Usage:
    python scripts/ai/build_knowledge.py            # build everything
    python scripts/ai/build_knowledge.py --validate-only   # just check cards, no artifacts
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any

import build_rag_index
from failure_signatures import normalize
from npdev_ai_common import KNOWLEDGE_REL, ai_out_dir, cards_dir, knowledge_dir, repo_root

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "quality"))
import ledger_closed  # noqa: E402

CARD_TYPES = {"gotcha", "gap", "constraint", "error-fix", "recipe"}
CARD_STATUS = {"active", "superseded"}


# ---------------------------------------------------------------------------
# Card loading + lightweight (dependency-free) validation
# ---------------------------------------------------------------------------

def load_cards(root: Path) -> tuple[list[dict[str, Any]], list[str]]:
    directory = cards_dir(root)
    cards: list[dict[str, Any]] = []
    errors: list[str] = []
    if not directory.is_dir():
        errors.append(f"knowledge cards directory not found: {directory} "
                      f"(expected {KNOWLEDGE_REL}/cards -- did it move again?)")
        return cards, errors
    ids: set[str] = set()
    for path in sorted(directory.glob("*.json")):
        rel = path.relative_to(root).as_posix()
        try:
            card = json.loads(path.read_text(encoding="utf-8"))
        except json.JSONDecodeError as exc:
            errors.append(f"{rel}: invalid JSON: {exc}")
            continue
        for problem in _validate_card(card):
            errors.append(f"{rel}: {problem}")
        cid = card.get("id")
        if cid in ids:
            errors.append(f"{rel}: duplicate card id '{cid}'")
        if isinstance(cid, str):
            ids.add(cid)
        cards.append(card)
    if not cards and not errors:
        errors.append(f"0 knowledge cards loaded from {directory} -- an empty card set is a "
                      "broken path, not a valid state (every consumer would index nothing)")
    return cards, errors


def _validate_card(card: dict[str, Any]) -> list[str]:
    problems: list[str] = []
    if card.get("schemaVersion") != "knowledge-card.v1":
        problems.append("schemaVersion must be 'knowledge-card.v1'")
    for key in ("id", "title", "body"):
        if not isinstance(card.get(key), str) or not card[key].strip():
            problems.append(f"missing/blank required string '{key}'")
    if card.get("type") not in CARD_TYPES:
        problems.append(f"type must be one of {sorted(CARD_TYPES)}")
    if card.get("status", "active") not in CARD_STATUS:
        problems.append(f"status must be one of {sorted(CARD_STATUS)}")
    if isinstance(card.get("body"), str) and len(card["body"]) > 4000:
        problems.append("body exceeds 4000 chars (RAG chunk cap)")
    if card.get("type") == "error-fix":
        if not card.get("signature"):
            problems.append("type 'error-fix' requires a non-empty 'signature'")
        if not card.get("fix"):
            problems.append("type 'error-fix' requires a non-empty 'fix'")
    if card.get("status") == "superseded" and not card.get("supersededBy"):
        problems.append("status 'superseded' requires 'supersededBy'")
    return problems


def active(cards: list[dict[str, Any]]) -> list[dict[str, Any]]:
    return [c for c in cards if c.get("status", "active") == "active"]


# ---------------------------------------------------------------------------
# Artifact 2: failure-signature index
# ---------------------------------------------------------------------------

def build_failure_index(root: Path, cards: list[dict[str, Any]]) -> dict[str, Any]:
    by_sig: dict[str, dict[str, Any]] = {}

    def add(signature: str, message: str, fix: str, source: str) -> None:
        sig = normalize(signature)
        if not sig:
            return
        entry = by_sig.setdefault(sig, {"signature": sig, "examples": []})
        entry["examples"].append({"message": message, "fix": fix, "sourceRef": source})

    # (a) error-fix knowledge cards -- authored signature + real fix.
    for card in cards:
        if card.get("type") == "error-fix" and card.get("signature") and card.get("fix"):
            add(card["signature"], card["title"], card["fix"],
                "; ".join(card.get("sourceRefs") or []) or f"card:{card.get('id')}")

    # (b) negative golden scenarios -- coarse class signatures pointing at the broken example.
    scen_dir = root / "NPDevSamples/ai-scenarios"
    for manifest_path in sorted(scen_dir.glob("*/scenario.manifest.json")):
        try:
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        except json.JSONDecodeError:
            continue
        if manifest.get("kind") != "negative":
            continue
        sid = manifest.get("scenarioId", manifest_path.parent.name)
        expected_class = ""
        eb_name = (manifest.get("files") or {}).get("expectedBehavior")
        if eb_name:
            eb_path = manifest_path.parent / eb_name
            if eb_path.exists():
                with __import__("contextlib").suppress(json.JSONDecodeError):
                    expected_class = json.loads(eb_path.read_text(encoding="utf-8")).get("expectedClass", "")
        stage = manifest.get("expectedFailureStage", "")
        signature = (expected_class or sid).replace("_", " ").replace("-", " ")
        fix = (
            f"This class of model is rejected at the '{stage or 'validation'}' stage. "
            f"See NPDevSamples/ai-scenarios/{sid}/ for a minimal broken example; correct the model so it no "
            f"longer trips this rule, then re-validate."
        )
        add(signature, expected_class or sid, fix, f"NPDevSamples/ai-scenarios/{sid}")

    entries = sorted(by_sig.values(), key=lambda e: e["signature"])
    return {"schemaVersion": "failure-index.v1", "count": len(entries), "signatures": entries}


# ---------------------------------------------------------------------------
# Artifact 3: capabilities (platform status + constraint/gap cards)
# ---------------------------------------------------------------------------

def _flat(text: Any) -> str:
    return " ".join(str(text or "").split())


def ledger_capability_items(root: Path) -> list[dict[str, Any]]:
    """Project ledger/items/*.yml, ledger/closed.yml and ledger/boundaries/*.yml into capability items.

    npdev_check_support scores these on id/title/notes/category. platform-status.json cannot carry
    them (it projects ledger/gaps.yml, which is empty by design), so the projection lives here and
    only reaches <Build>/npdev-ai/capabilities.json, never a committed file.
    """
    try:
        import yaml
    except ImportError:
        # PyYAML is a dev-only dependency (scripts/requirements.txt); `npdev setup` runs this script
        # on machines that only have the stdlib, so the ledger projection degrades instead of failing.
        print("build_knowledge: PyYAML not installed -- skipping the ledger capability projection", file=sys.stderr)
        return []

    items: list[dict[str, Any]] = []

    def load(sub: str) -> list[tuple[Path, dict[str, Any]]]:
        out: list[tuple[Path, dict[str, Any]]] = []
        for path in sorted((root / "ledger" / sub).glob("*.yml")):
            data = yaml.safe_load(path.read_text(encoding="utf-8"))
            if isinstance(data, dict) and data.get("id"):
                out.append((path, data))
        return out

    for path, d in load("items"):
        items.append({
            "id": d["id"],
            "title": _flat(d.get("title")),
            "status": d.get("status"),
            "category": f"{d.get('type', '')}/{d.get('surface', '')}",
            "priority": d.get("severity"),
            "notes": _flat(d.get("resolution") or d.get("detail"))[:400],
            "source": path.relative_to(root).as_posix(),
        })
    # A closed item is one line: the note is all the repo keeps (its full text is history).
    for entry in ledger_closed.load_entries(root / "ledger"):
        items.append({
            "id": entry["id"],
            "title": entry["note"],
            "status": entry["status"],
            "category": "closed-item",
            "priority": None,
            "notes": (entry["proof"] or "")[:400],
            "source": "ledger/closed.yml",
        })
    for path, d in load("boundaries"):
        lifted = str(d.get("classification", "")).upper().startswith("LIFTED")
        items.append({
            "id": d["id"],
            "title": _flat(d.get("title")),
            "status": "LIFTED" if lifted else "BOUNDARY",
            "category": "boundary",
            "priority": None,
            "notes": _flat(d.get("codeLinkedNote"))[:400],
            "source": path.relative_to(root).as_posix(),
        })
    if not items:
        raise RuntimeError("ledger projection is empty -- ledger/items moved?")
    return items


def build_capabilities(root: Path, cards: list[dict[str, Any]]) -> dict[str, Any]:
    status_path = knowledge_dir(root) / "platform-status.json"
    if not status_path.exists():
        raise FileNotFoundError(status_path)
    status = json.loads(status_path.read_text(encoding="utf-8"))
    items: list[dict[str, Any]] = []
    seen: set[str] = set()
    for item in list(status.get("items", [])) + ledger_capability_items(root):
        if item.get("id") in seen:
            continue
        seen.add(item.get("id"))
        items.append(item)
    constraint_cards = [
        {
            "id": c["id"],
            "type": c["type"],
            "title": c["title"],
            "body": c["body"],
            "keywords": c.get("keywords", []),
            "appliesTo": c.get("appliesTo", []),
            "sourceRefs": c.get("sourceRefs", []),
        }
        for c in cards
        if c.get("type") in ("gap", "constraint")
    ]
    return {
        "schemaVersion": "capabilities.v1",
        "generatedFrom": [
            "NPDevMcp/knowledge/platform-status.json",
            "NPDevMcp/knowledge/cards/*.json",
            "ledger/items/*.yml",
            "ledger/closed.yml",
            "ledger/boundaries/*.yml",
        ],
        "items": items,
        "cards": constraint_cards,
    }


# ---------------------------------------------------------------------------

def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--validate-only", action="store_true")
    args = parser.parse_args(argv)

    root = repo_root()
    cards, errors = load_cards(root)
    if errors:
        sys.stderr.write("knowledge-card validation FAILED:\n  - " + "\n  - ".join(errors) + "\n")
        return 1
    live = active(cards)

    if args.validate_only:
        print(f"validated {len(cards)} card(s), {len(live)} active -- OK")
        return 0

    out = ai_out_dir()

    failure_index = build_failure_index(root, cards)
    (out / "failure-index.json").write_text(
        json.dumps(failure_index, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    capabilities = build_capabilities(root, cards)
    (out / "capabilities.json").write_text(
        json.dumps(capabilities, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    rag_rc = build_rag_index.main([])  # writes rag-index.json (now card-aware, see build_rag_index)

    cand_dir = ai_out_dir("capture", "candidates")
    pending = len(list(cand_dir.glob("*.json"))) if cand_dir.exists() else 0
    if pending:
        sys.stderr.write(
            f"note: {pending} validate/fix capture candidate(s) pending -- run "
            "python scripts/ai/promote_candidates.py to review draft cards.\n")

    print(json.dumps({
        "cards": {"total": len(cards), "active": len(live)},
        "failureIndex": {"signatures": failure_index["count"], "path": str(out / "failure-index.json")},
        "capabilities": {"items": len(capabilities["items"]), "cards": len(capabilities["cards"]),
                          "path": str(out / "capabilities.json")},
        "ragIndexExit": rag_rc,
    }, indent=2))
    return rag_rc


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
