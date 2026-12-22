#!/usr/bin/env python3
"""Closed ledger items, one line each in ledger/closed.yml -- the one reader and writer of that format.

Open work is one file per item (ledger/items/<ID>.yml). Once an item is DONE, WONTFIX or OBSOLETE it is
history: its full text leaves the repo (History/ledger/<ID>.yml, beside the repo) and one line stays:

    REG-349: {closed: 2026-11-20, status: DONE, note: "...", proof: "script:scripts/quality/check-ui-i18n.py"}

`proof` is the item's `guard:` as "<kind>:<ref>", cut down to what check-done-item-guards.py can verify, so
a DONE claim stays falsifiable after the item file is gone. Every line is valid YAML, and is also strict
enough to read with this regular expression, so readers without PyYAML (and `git show` text) use it too.
"""
from __future__ import annotations

import json
import re
from pathlib import Path

CLOSED_STATUSES = ("DONE", "WONTFIX", "OBSOLETE")
GUARD_KINDS = ("test", "script", "manual", "live", "local", "validate")
CLOSED_FILE = "closed.yml"
NOTE_MAX_CHARS = 200
_TITLE_CHARS = 160

HEADER = (
    "# Closed ledger items (DONE, WONTFIX, OBSOLETE), one line each. Grep for an id; do not read it whole.\n"
    "# Full text of each: History/ledger/<ID>.yml, beside the repository. Rules: ledger/README.md.\n"
)

_STRING = r'"(?:[^"\\]|\\.)*"'
LINE_RE = re.compile(
    r"^(?P<id>[A-Za-z0-9][A-Za-z0-9._-]*): \{closed: (?P<closed>\d{4}-\d{2}-\d{2}), "
    r"status: (?P<status>DONE|WONTFIX|OBSOLETE), note: (?P<note>" + _STRING + r")"
    r"(?:, proof: (?P<proof>" + _STRING + r"))?\}$"
)

# What a guard.ref can be checked against. check-done-item-guards.py resolves with these same definitions,
# so what a proof keeps is exactly what the checker would have looked at.
REPO_TOP_LEVEL_DIRS = (
    "scripts/", "NPDevContract/", "NPDevGenerator/", "NPDevKernel/", "NPDevRuntimeHost/",
    "NPDevSamples/", "NPDevCli/", "NPDevMcp/", "NPDevManager/",
    "ledger/", "docs/", ".github/", "schemas/",
)
# Fully-qualified Java class name: lowercase package segments, final segment starting uppercase.
FQCN_RE = re.compile(r"^(?:[a-z][a-z0-9_]*\.)+[A-Z][A-Za-z0-9_]*$")
# A Gradle task path, e.g. ":NPDevContract:dsl:test".
GRADLE_TASK_PATH_RE = re.compile(r"^:[A-Za-z0-9_]+(?::[A-Za-z0-9_]+)+$")
TEST_REF_RE = re.compile(r"^([^#]+?)(?:#([A-Za-z_][A-Za-z0-9_]*))?(?:\s*\(.*\))?$")
MANUAL_PATH_TOKEN_RE = re.compile(
    r"[A-Za-z0-9_./\\-]+\.(?:py|ps1|sh|java|ts|tsx|json|ya?ml|md|mustache|html|xml|sql|gradle)\b")


def script_anchors(ref: str) -> list[tuple[str, str]]:
    """(kind, value) for every concrete anchor in a script-like guard ref."""
    # ':' is deliberately NOT in the strip set -- a Gradle task path's leading colon must survive.
    tokens = [t.strip().strip("`'\"(),.;") for t in re.split(r"[;\s]+", ref) if t.strip()]
    anchors: list[tuple[str, str]] = []
    for token in tokens:
        if re.search(r"\.(py|ps1|sh)$", token) and token.startswith(REPO_TOP_LEVEL_DIRS):
            anchors.append(("file", token))
        elif FQCN_RE.match(token):
            anchors.append(("class", token))
        elif GRADLE_TASK_PATH_RE.match(token):
            anchors.append(("gradle-task", token))
    return anchors


def _flat(text: object) -> str:
    return "".join(c for c in " ".join(str(text or "").split()) if c.isprintable())


def _clip(text: str, limit: int) -> str:
    if len(text) <= limit:
        return text
    cut = text[: limit - 1]
    if " " in cut[limit // 2:]:
        cut = cut[: cut.rindex(" ")]
    return cut.rstrip(" ,;:-") + "…"


def proof_from_guard(guard: dict) -> str:
    kind, ref = str(guard["kind"]), _flat(guard["ref"])
    if kind == "test":
        match = TEST_REF_RE.match(ref)
        if match:
            ref = match.group(1).strip() + (f"#{match.group(2)}" if match.group(2) else "")
    elif kind in ("script", "local"):
        ref = " ".join(dict.fromkeys(value for _, value in script_anchors(ref))) or _clip(ref, 100)
    else:  # manual, live, validate: only repo-rooted paths are ever checked
        paths = [t for t in MANUAL_PATH_TOKEN_RE.findall(ref)
                 if t.replace("\\", "/").startswith(REPO_TOP_LEVEL_DIRS)]
        ref = " ".join(dict.fromkeys(paths)) or _clip(ref, 100)
    return f"{kind}:{ref}"


def guard_from_proof(proof: str | None) -> dict | None:
    if not proof:
        return None
    kind, sep, ref = proof.partition(":")
    if not sep or kind not in GUARD_KINDS or not ref.strip():
        raise ValueError(f"proof must be '<kind>:<ref>' with kind in {', '.join(GUARD_KINDS)}: {proof!r}")
    return {"kind": kind, "ref": ref}


def note_from_item(item: dict) -> str:
    head = _flat(item.get("title"))
    if " -- " in head and len(head.split(" -- ", 1)[0]) >= 30:
        head = head.split(" -- ", 1)[0]
    decision = _flat(item.get("decision"))
    if item.get("status") in ("WONTFIX", "OBSOLETE") and decision:
        return _clip(f"{_clip(head, 90)} -- {decision}", NOTE_MAX_CHARS)
    return _clip(head, _TITLE_CHARS)


def entry_from_item(item: dict) -> dict:
    """The closed.yml entry for a closed item file's content."""
    guard = item.get("guard")
    entry = {
        "id": str(item["id"]),
        "closed": str(item.get("closed"))[:10],
        "status": str(item["status"]),
        "note": note_from_item(item),
        "proof": proof_from_guard(guard) if guard else None,
    }
    if not LINE_RE.match(format_line(entry)):
        raise ValueError(f"{entry['id']}: cannot be written as a closed line (status {entry['status']}, "
                         f"closed {item.get('closed')!r} must be a YYYY-MM-DD date)")
    return entry


def format_line(entry: dict) -> str:
    line = (f"{entry['id']}: {{closed: {entry['closed']}, status: {entry['status']}, "
            f"note: {json.dumps(entry['note'], ensure_ascii=False)}")
    if entry.get("proof"):
        line += f", proof: {json.dumps(entry['proof'], ensure_ascii=False)}"
    return line + "}"


def sort_key(item_id: str) -> list:
    return [(0, int(part), "") if part.isdigit() else (1, 0, part) for part in re.split(r"(\d+)", item_id)]


def render(entries: list[dict]) -> str:
    return HEADER + "".join(format_line(e) + "\n" for e in sorted(entries, key=lambda e: sort_key(e["id"])))


def parse(text: str, where: str = "ledger/closed.yml") -> list[dict]:
    """Every entry in `text`. A line that is not a comment, blank or a well-formed entry is an error."""
    entries: list[dict] = []
    seen: set[str] = set()
    for number, line in enumerate(text.split("\n"), 1):
        line = line.rstrip("\r")
        if not line.strip() or line.startswith("#"):
            continue
        match = LINE_RE.match(line)
        if not match:
            raise ValueError(f"{where}:{number}: not a closed-item line: {line[:120]!r}")
        entry = match.groupdict()
        if entry["id"] in seen:
            raise ValueError(f"{where}:{number}: {entry['id']} appears twice")
        seen.add(entry["id"])
        entry["note"] = json.loads(entry["note"])
        entry["proof"] = json.loads(entry["proof"]) if entry["proof"] else None
        guard_from_proof(entry["proof"])
        entries.append(entry)
    return entries


def as_item(entry: dict) -> dict:
    """An entry in the shape the item readers expect (no type, severity, surface or detail: history has them)."""
    item = {"id": entry["id"], "status": entry["status"], "closed": entry["closed"],
            "title": entry["note"], "closed_line": True}
    guard = guard_from_proof(entry.get("proof"))
    if guard:
        item["guard"] = guard
    return item


def load_entries(ledger_dir: Path) -> list[dict]:
    path = ledger_dir / CLOSED_FILE
    return parse(path.read_text(encoding="utf-8"), str(path)) if path.is_file() else []


def load_closed(ledger_dir: Path) -> list[dict]:
    """The closed lines as item-shaped dicts; [] when there is no closed.yml."""
    return [as_item(e) for e in load_entries(ledger_dir)]
