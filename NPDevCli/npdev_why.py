"""`npdev why <validator code>`: plain words, a minimal wrong model and the fixed one.

The text and the examples live in validator-code-explanations.json (proven against the validator by
tests/test_why_codes.py). Accepted-boundary ids/codes are answered by npdev_cli.run_why itself; this module only
covers validator diagnostic codes, and says nothing about a code it has no entry for. Stdlib only.
"""

from __future__ import annotations

import json
from pathlib import Path

DATA_FILE = Path(__file__).resolve().parent / "validator-code-explanations.json"
_data: dict | None = None


def _load() -> dict:
    global _data
    if _data is None:
        try:
            _data = json.loads(DATA_FILE.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            _data = {"base": {}, "codes": {}}
    return _data


def known_codes() -> list[str]:
    return sorted(_load()["codes"])


def resolve_code(token: str) -> str | None:
    """The explained code `token` means: the code itself, any capitalisation, or a helpKey
    (`validation.semantic.<code>`)."""
    raw = (token or "").strip().strip("'\"")
    if raw.lower().startswith("validation."):
        raw = raw.rsplit(".", 1)[-1]
    by_lower = {code.lower(): code for code in _load()["codes"]}
    return by_lower.get(raw.lower())


def model_of(code: str, which: str) -> dict:
    """The full runnable example: the shared `base` keys, overridden by the entry's `wrong`/`fixed`."""
    data = _load()
    return {**data["base"], **data["codes"][code][which]}


def explain(token: str) -> dict | None:
    code = resolve_code(token)
    if code is None:
        return None
    entry = _load()["codes"][code]
    return {"code": code, "meaning": entry["meaning"], "fix": entry["fix"],
            "wrong": model_of(code, "wrong"), "fixed": model_of(code, "fixed")}


def compact_json(value, indent: int = 0, width: int = 96) -> str:
    """JSON that keeps any object or list fitting the line on one line (fewer tokens than indent=2)."""
    flat = json.dumps(value)
    if len(flat) + indent <= width or not isinstance(value, (dict, list)) or not value:
        return flat
    pad = " " * (indent + 1)
    if isinstance(value, dict):
        rows = [f"{pad}{json.dumps(k)}: {compact_json(v, indent + 1, width)}" for k, v in value.items()]
        return "{\n" + ",\n".join(rows) + "\n" + " " * indent + "}"
    rows = [pad + compact_json(v, indent + 1, width) for v in value]
    return "[\n" + ",\n".join(rows) + "\n" + " " * indent + "]"


def render_text(explanation: dict) -> str:
    return "\n".join([
        explanation["code"],
        "=" * 60,
        explanation["meaning"],
        "",
        "Fix: " + explanation["fix"],
        "",
        "Wrong:",
        compact_json(explanation["wrong"]),
        "",
        "Fixed:",
        compact_json(explanation["fixed"]),
    ])


def add_pointers(report: dict) -> int:
    """Set diagnostic["why"] on the first diagnostic of each explained code, so a reader learns the command."""
    seen: set = set()
    added = 0
    for diagnostic in report.get("diagnostics") or []:
        if not isinstance(diagnostic, dict):
            continue
        code = resolve_code(str(diagnostic.get("code") or ""))
        if code and code not in seen:
            seen.add(code)
            diagnostic["why"] = f"npdev why {code}"
            added += 1
    return added
