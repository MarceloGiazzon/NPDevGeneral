#!/usr/bin/env python3
"""Write an npdev-health-snapshot.v1 JSON for the NPDev health widget (SURF-13). Stdlib only.

    python -I scripts/ai/build_health_snapshot.py                       # print to stdout
    python -I scripts/ai/build_health_snapshot.py --out snapshot.json
    python -I scripts/ai/build_health_snapshot.py --validator-health-url https://<domain>/api/health   # another one
    python -I scripts/ai/build_health_snapshot.py --no-network          # ci/branches/validator -> unknown

Sections (each fails on its own: status/value 'unknown' or null plus 'error'; exit code stays 0):
  ci         latest run per workflow on main, from `gh run list` (gh must be authenticated)
  ledger     counts by status from ledger/items/*.yml (top-level 'status:' / 'id:' / 'opened:' lines)
  branches   remote heads from `git ls-remote --heads origin`; onlyMain = the only head is main
  validator  GET of the HEALTH url only (never the /mcp/<secret> path); default: the public online validator
  nextStep   <workspace>/History/session-state/current.json (nextStep, closedAt, head)
The repo root is found by contents (NPDevContract + NPDevGenerator + NPDevKernel), never by name.
Reads no Markdown file. Prints no secret. Exit 2 only when the repo root cannot be found.
"""
from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "quality"))
import ledger_closed  # noqa: E402

CLOSED = {"DONE", "WONTFIX", "OBSOLETE"}
MARKERS = ("NPDevContract", "NPDevGenerator", "NPDevKernel")
VALIDATOR_HEALTH_URL = "https://npdev-validator.npdev-app.workers.dev/api/health"


def now_iso() -> str:
    return dt.datetime.now(dt.timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def find_root(start: Path) -> Path | None:
    for cand in [start, *start.parents]:
        if all((cand / m).is_dir() for m in MARKERS):
            return cand
    return None


def run(cmd: list[str], cwd: Path, timeout: int = 60) -> str:
    out = subprocess.run(cmd, cwd=cwd, capture_output=True, text=True, timeout=timeout, check=False)
    if out.returncode != 0:
        first = (out.stderr or out.stdout or "").strip().splitlines()[:1]
        raise RuntimeError(f"{cmd[0]} exited {out.returncode}: {first[0] if first else ''}"[:200])
    return out.stdout


def short_error(e: Exception) -> str:
    return (type(e).__name__ + ": " + str(e))[:200]


# ---------------------------------------------------------------------------- sections

def ci_section(root: Path, network: bool) -> dict:
    if not network:
        return {"status": "unknown", "workflows": [], "error": "skipped (--no-network)"}
    try:
        raw = run(["gh", "run", "list", "--branch", "main", "--limit", "100",
                   "--json", "name,workflowName,conclusion,status,updatedAt,url,headBranch"], root)
        runs = json.loads(raw)
    except FileNotFoundError:
        return {"status": "unknown", "workflows": [], "error": "gh is not installed"}
    except Exception as e:  # noqa: BLE001 -- one source down must not stop the snapshot
        return {"status": "unknown", "workflows": [], "error": short_error(e)}
    latest: dict[str, dict] = {}
    for r in runs:  # gh lists newest first
        if r.get("headBranch") != "main":
            continue
        name = r.get("workflowName") or r.get("name") or "?"
        latest.setdefault(name, r)
    workflows = []
    for name, r in sorted(latest.items()):
        if r.get("status") != "completed":
            conclusion, finished = "running", None
        else:
            c = (r.get("conclusion") or "").lower()
            conclusion = c if c in ("success", "failure", "cancelled") else ("failure" if c in ("timed_out", "startup_failure") else "unknown")
            finished = r.get("updatedAt")
        workflows.append({"name": name, "conclusion": conclusion, "finishedAt": finished, "url": r.get("url")})
    if not workflows:
        status = "unknown"
    elif any(w["conclusion"] == "failure" for w in workflows):
        status = "failing"
    elif any(w["conclusion"] == "running" for w in workflows):
        status = "running"
    else:
        status = "passing"
    return {"status": status, "workflows": workflows}


FIELD_RE = {k: re.compile(rf"^{k}:\s*['\"]?([^'\"#\n]*)", re.M) for k in ("id", "status", "opened")}


def ledger_section(root: Path) -> dict:
    """Open items are files in ledger/items/; closed ones are lines in ledger/closed.yml."""
    items_dir = root / "ledger" / "items"
    if not items_dir.is_dir() and not (root / "ledger" / "closed.yml").is_file():
        return {"open": 0, "partial": 0, "byStatus": {}, "newestOpen": None, "error": "ledger/items not found"}
    by_status: dict[str, int] = {}
    open_items: list[tuple[str, str]] = []
    try:
        for f in sorted(items_dir.glob("*.yml")):
            text = f.read_text(encoding="utf-8")
            fields = {k: (m.group(1).strip() if (m := rx.search(text)) else "") for k, rx in FIELD_RE.items()}
            status = fields["status"].upper() or "UNKNOWN"
            by_status[status] = by_status.get(status, 0) + 1
            if status not in CLOSED:
                open_items.append((fields["opened"], fields["id"] or f.stem))
        for entry in ledger_closed.load_entries(root / "ledger"):
            by_status[entry["status"]] = by_status.get(entry["status"], 0) + 1
    except Exception as e:  # noqa: BLE001
        return {"open": 0, "partial": 0, "byStatus": by_status, "newestOpen": None, "error": short_error(e)}
    partial = by_status.get("PARTIAL", 0)
    newest = max(open_items)[1] if open_items else None
    return {"open": len(open_items) - partial, "partial": partial, "byStatus": dict(sorted(by_status.items())),
            "newestOpen": newest}


def branches_section(root: Path, network: bool) -> dict:
    if not network:
        return {"onlyMain": None, "remote": [], "error": "skipped (--no-network)"}
    try:
        raw = run(["git", "ls-remote", "--heads", "origin"], root)
    except Exception as e:  # noqa: BLE001
        return {"onlyMain": None, "remote": [], "error": short_error(e)}
    heads = sorted(line.split("refs/heads/", 1)[1] for line in raw.splitlines() if "refs/heads/" in line)
    return {"onlyMain": heads == ["main"], "remote": heads}


def validator_section(url: str | None, network: bool) -> dict:
    if not url:
        return {"status": "unknown", "httpStatus": None, "checkedUrl": None, "error": "no --validator-health-url given"}
    if "/mcp/" in url:
        return {"status": "unknown", "httpStatus": None, "checkedUrl": None,
                "error": "refused: give the health URL, never the /mcp/<secret> path"}
    if not network:
        return {"status": "unknown", "httpStatus": None, "checkedUrl": url, "error": "skipped (--no-network)"}
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "npdev-health-snapshot"})
        with urllib.request.urlopen(req, timeout=8) as r:
            code = r.status
    except urllib.error.HTTPError as e:
        code = e.code
    except Exception as e:  # noqa: BLE001
        return {"status": "offline", "httpStatus": None, "checkedUrl": url, "error": short_error(e)}
    return {"status": "online" if 200 <= code < 300 else "offline", "httpStatus": code, "checkedUrl": url}


def next_step_section(root: Path) -> dict:
    path = Path(os.environ.get("NPDEV_SESSION_STATE_DIR") or root.parent / "History" / "session-state") / "current.json"
    try:
        d = json.loads(path.read_text(encoding="utf-8-sig"))
    except Exception:  # noqa: BLE001
        return {"text": None, "closedAt": None, "head": None}
    text = d.get("nextStep")
    return {"text": (str(text)[:400] if text else None), "closedAt": d.get("closedAt"), "head": d.get("head")}


def build(root: Path, network: bool, validator_url: str | None) -> dict:
    return {
        "schema": "npdev-health-snapshot.v1",
        "generatedAt": now_iso(),
        "ci": ci_section(root, network),
        "ledger": ledger_section(root),
        "branches": branches_section(root, network),
        "validator": validator_section(validator_url, network),
        "nextStep": next_step_section(root),
    }


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="Write an npdev-health-snapshot.v1 JSON")
    ap.add_argument("--root", help="repo root (default: found from this file, then the current folder)")
    ap.add_argument("--out", help="write here instead of stdout")
    ap.add_argument("--validator-health-url", default=VALIDATOR_HEALTH_URL,
                    help="default: %(default)s (never the /mcp/ path; '' skips the check)")
    ap.add_argument("--no-network", action="store_true", help="skip gh, git ls-remote and the validator probe")
    a = ap.parse_args(argv)
    root = Path(a.root).resolve() if a.root else (find_root(Path(__file__).resolve().parent) or find_root(Path.cwd()))
    if root is None or not all((root / m).is_dir() for m in MARKERS):
        print("repo root not found (needs NPDevContract, NPDevGenerator and NPDevKernel folders)", file=sys.stderr)
        return 2
    snap = build(root, not a.no_network, a.validator_health_url)
    text = json.dumps(snap, indent=2, ensure_ascii=False) + "\n"
    if a.out:
        Path(a.out).write_text(text, encoding="utf-8")
    else:
        sys.stdout.write(text)
    return 0


if __name__ == "__main__":
    sys.exit(main())
