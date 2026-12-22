#!/usr/bin/env python3
"""2.E ledger migration (docs/REMEDIATION_PLAN.md R-P1, complete 2026-07-29): regenerate
OPEN_ITEMS.md from ledger/items/*.yml (open work) and ledger/closed.yml (one line per closed item) -- the
single source of truth for tracked items.

Never hand-edit the generated file -- it is a projection, the same discipline
NPDevMcp/knowledge/platform-status.json already uses relative to the gaps ledger
(scripts/ai/extract_platform_status.py).

MIGRATION COMPLETE (see ledger/README.md): all 64 tracked ids are migrated.
docs/NPDEV_OPEN_ITEMS_REGISTER.md was archived-in-place, then moved out of the repo entirely by
md-zero-2026-08-11 PLAN.md Phase 2 (git history keeps it; __OutsideRepo/md-zero-2026-08-11/
archived-programme-docs/ keeps a working copy) -- every item's `detail:` field in ledger/items/*.yml
is self-sufficient on its own, and the `legacyDetailRef` pointer each item used to carry (a link
into that doc's `#reg-N` anchors) was removed in the same commit rather than left pointing at a
path this repo no longer has.

md-zero-2026-08-11 PLAN.md Phase 6 (Group G): OPEN_ITEMS.md is no longer committed to the repo at
all -- it was a generated doc whose only reader was `--check`, comparing a fresh render against
committed content purely to catch a hand-edit. "Nothing to drift-check because nothing is stored"
(the plan's own words): this now always writes fresh, to the external Build root
(docs/BUILD_OUTPUT_LOCATION_POLICY.md's existing rule for every other build artifact), never
inside this repo. `--check` is gone with it -- there is nothing left to compare against.

    python scripts/quality/generate_open_items.py           # writes <Build>/docs/OPEN_ITEMS.md
"""
from __future__ import annotations

import sys
from pathlib import Path

import yaml

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "ai"))
from npdev_ai_common import build_root  # noqa: E402

sys.path.insert(0, str(Path(__file__).resolve().parent))
import ledger_closed  # noqa: E402

REQUIRED_FIELDS = ("id", "title", "type", "severity", "status", "opened", "source", "surface", "detail")
VALID_TYPES = {"GAP", "BUG", "PROCESS", "BOUNDARY", "FEATURE"}
VALID_SEVERITIES = {"LOW", "MEDIUM", "HIGH", "P0", "P1", None}
VALID_STATUSES = {"OPEN", "PARTIAL", "DONE", "WONTFIX", "OBSOLETE"}
VALID_VERIFICATION = {"NOT_VERIFIED", "UNIT_TESTED", "LOCAL_PROOF_DONE", "VERIFIED_LIVE", None}


def load_items(ledger_dir: Path) -> list[dict]:
    items = []
    for path in sorted((ledger_dir / "items").glob("*.yml")):
        item = yaml.safe_load(path.read_text(encoding="utf-8"))
        errors = validate_item(item, path)
        if errors:
            raise ValueError(f"{path}: " + "; ".join(errors))
        items.append(item)
    return items


def validate_item(item: dict, path: Path) -> list[str]:
    errors = []
    for field in REQUIRED_FIELDS:
        # severity is required to be PRESENT but is allowed to be null for type: BOUNDARY
        # (ledger/README.md's own schema doc) -- checked properly below instead of here, where
        # every other field's blanket None-means-missing rule still applies. REG-7/REG-8 (2026-07-29,
        # docs/REMEDIATION_PLAN.md R-P1) were the first BOUNDARY items ever migrated and the first to
        # actually exercise this path -- until then this was a latent, never-triggered bug.
        if field == "severity":
            continue
        if field not in item or item[field] in (None, ""):
            errors.append(f"missing required field '{field}'")
    if "severity" not in item:
        errors.append("missing required field 'severity'")
    if item.get("id") and item["id"] != path.stem:
        errors.append(f"id '{item.get('id')}' does not match filename '{path.stem}'")
    if item.get("type") not in VALID_TYPES:
        errors.append(f"type '{item.get('type')}' not in {sorted(VALID_TYPES)}")
    if item.get("severity") not in VALID_SEVERITIES:
        errors.append(f"severity '{item.get('severity')}' not in {sorted(s for s in VALID_SEVERITIES if s)}")
    if item.get("severity") is None and item.get("type") != "BOUNDARY":
        errors.append("severity: null is only valid for type: BOUNDARY")
    if item.get("status") not in VALID_STATUSES:
        errors.append(f"status '{item.get('status')}' not in {sorted(VALID_STATUSES)}")
    if item.get("status") in {"DONE", "WONTFIX", "OBSOLETE"} and not item.get("closed"):
        errors.append(f"status: {item.get('status')} requires a 'closed' date")
    if item.get("status") in {"WONTFIX", "OBSOLETE"} and not item.get("decision"):
        errors.append(f"status: {item.get('status')} requires a 'decision' one-line reason")
    if item.get("decision") and not isinstance(item["decision"], str):
        errors.append("'decision' must be a string")
    if item.get("verification") not in VALID_VERIFICATION:
        errors.append(f"verification '{item.get('verification')}' not in {sorted(v for v in VALID_VERIFICATION if v)}")
    if "guard" in item and item["guard"] is not None:
        errors.extend(validate_guard(item["guard"]))
    return errors


def validate_guard(guard: object) -> list[str]:
    # F6/R11 (MASTER-ROADMAP.md): optional, but when present must be a real proof pointer, not prose.
    if not isinstance(guard, dict):
        return ["'guard' must be a mapping with kind/ref/asserts/provenRed"]
    errors = []
    if guard.get("kind") not in {"test", "script", "manual", "live", "local", "validate"}:
        errors.append(f"guard.kind '{guard.get('kind')}' not in "
                       f"['test', 'script', 'manual', 'live', 'local', 'validate']")
    if not isinstance(guard.get("ref"), str) or not guard.get("ref"):
        errors.append("guard.ref must be a non-empty string")
    if not isinstance(guard.get("asserts"), str) or not guard.get("asserts"):
        errors.append("guard.asserts must be a non-empty string")
    if not isinstance(guard.get("provenRed"), bool):
        errors.append("guard.provenRed must be a boolean")
    return errors


def render_summary_table(items: list[dict]) -> list[str]:
    lines = ["| ID | Title | Type | Sev | Status | Opened |", "|---|---|---|---|---|---|"]
    for item in items:
        sev = item["severity"] or "—"
        lines.append(
            f"| {item['id']} | {item['title']} | {item['type']} | {sev} | "
            f"{item['status']} | {item['opened']} |"
        )
    return lines


def render_item_detail(item: dict) -> list[str]:
    lines = [f"### {item['id']} — {item['title']}", ""]
    sev = item["severity"] or "—"
    lines.append(f"**Type:** {item['type']} · **Severity:** {sev} · **Status:** {item['status']}"
                 + (f" ({item['closed']})" if item.get("closed") else ""))
    if item.get("verification"):
        lines.append(f"**Verification:** {item['verification']}")
    if item.get("decision"):
        lines.append(f"**Decision:** {item['decision']}")
    lines.append(f"**Source:** {item['source']}")
    lines.append(f"**Surface:** `{item['surface']}`")
    if item.get("files"):
        lines.append("**Files:**")
        for f in item["files"]:
            lines.append(f"- `{f}`")
    if item.get("guard"):
        guard = item["guard"]
        red = "proven RED first" if guard.get("provenRed") else "no RED capture recorded"
        lines.append(f"**Guard:** {guard.get('kind')} · `{guard.get('ref')}` — {guard.get('asserts')} ({red})")
    lines.append("")
    lines.append(item["detail"].strip())
    lines.append("")
    if item.get("legacyDetailRef"):
        lines.append(f"*Full historical narrative:* `{item['legacyDetailRef']}`")
        lines.append("")
    return lines


def render_closed_table(closed: list[dict]) -> list[str]:
    lines = ["| ID | Status | Closed | Note |", "|---|---|---|---|"]
    for item in sorted(closed, key=lambda i: ledger_closed.sort_key(i["id"])):
        note = item["title"].replace("|", "\\|")
        lines.append(f"| {item['id']} | {item['status']} | {item['closed']} | {note} |")
    return lines


def render(items: list[dict], closed: list[dict] | tuple = ()) -> str:
    # F7 (FIRST_IMPRESSION_SPEC.md I6): 451 KB / 5,915 lines for 2 open items -- both the old
    # summary table and the "## Detail" section sorted EVERY item (open and done mixed) purely by
    # id, so the 2 open items were buried somewhere inside 128 closed ones instead of leading. This
    # still generates the FULL record (nothing is dropped) -- it just leads with what's actionable
    # and pushes the closed archive behind a <details> fold instead of leading with it.
    # WONTFIX/OBSOLETE are closed dispositions, not open work -- grouping them with OPEN/PARTIAL
    # would silently re-inflate the one open-count this whole generator exists to keep honest.
    CLOSED_STATUSES = {"DONE", "WONTFIX", "OBSOLETE"}
    open_items = sorted((i for i in items if i["status"] not in CLOSED_STATUSES), key=lambda i: i["id"])
    done_items = sorted((i for i in items if i["status"] in CLOSED_STATUSES), key=lambda i: i["id"])

    n_closed = len(done_items) + len(closed)

    lines = [
        "# Open Items — generated",
        "",
        "> **GENERATED FILE — do not hand-edit.** Source: `ledger/items/*.yml` (open work) and",
        "> `ledger/closed.yml` (closed items, one line each). Regenerate with",
        "> `python scripts/quality/generate_open_items.py`. See `ledger/README.md` for the schema and for",
        "> where a closed item's full text is.",
        "",
        f"**{len(items) + len(closed)} item(s): {len(open_items)} open/partial, {n_closed} closed.**",
        "",
        "## Open / partial",
        "",
    ]

    if open_items:
        lines.extend(render_summary_table(open_items))
        lines.append("")
        lines.append("### Detail")
        lines.append("")
        for item in open_items:
            lines.extend(render_item_detail(item))
    else:
        lines.append("None currently open.")
        lines.append("")

    lines.append(f"## Closed ({n_closed})")
    lines.append("")
    lines.append("<details>")
    lines.append("<summary>Expand the closed-item table and full detail archive</summary>")
    lines.append("")
    if done_items:
        lines.extend(render_summary_table(done_items))
        lines.append("")
        lines.append("### Detail")
        lines.append("")
        for item in done_items:
            lines.extend(render_item_detail(item))
        lines.append("")
    if closed:
        lines.extend(render_closed_table(list(closed)))
    lines.append("</details>")
    lines.append("")

    return "\n".join(lines) + "\n"


def main() -> int:
    repo_root = Path(__file__).resolve().parents[2]
    ledger_dir = repo_root / "ledger"
    out_dir = build_root() / "docs"
    out_dir.mkdir(parents=True, exist_ok=True)
    out_path = out_dir / "OPEN_ITEMS.md"

    try:
        items = load_items(ledger_dir)
        closed = ledger_closed.load_closed(ledger_dir)
    except ValueError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2

    rendered = render(items, closed)

    out_path.write_text(rendered, encoding="utf-8")
    print(f"wrote {out_path} ({len(items)} item file(s), {len(closed)} closed line(s))")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
