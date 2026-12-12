"""Shared helpers for the dashboard scripts: paths, YAML/JSON loading, clock, scrub, subprocess, page embedding.

Nothing here knows about a particular collector. Every function is total: a missing file, a bad document or a missing
binary yields a value (None / rc 127), never an exception, because one broken source must not stop the whole build.

Rules this module carries (see the recipe in docs/maintainers/SUBSYSTEM_CONTRACTS.md, "Dashboard"):
  * REPO is found by path arithmetic (scripts/dashboard/<this> -> repo root), never by a directory name.
  * The Build root comes from scripts/ai/npdev_ai_common.build_root(): imported, never re-implemented here.
  * No drive letter or UNC path may reach status.json or the page: scrub().
"""

from __future__ import annotations

import datetime as dt
import json
import re
import subprocess
import sys
from pathlib import Path

import yaml

REPO = Path(__file__).resolve().parents[2]  # scripts/dashboard/<this> -> repo root (arithmetic, never a name)

sys.path.insert(0, str(REPO / "scripts" / "ai"))
from npdev_ai_common import build_root  # noqa: E402,F401  (re-exported on purpose: collectors import it from here)

# A drive letter ("C:\" or "C:/") that does not belong to a longer word (so "https://" is left alone), or a UNC path.
PATH_RE = re.compile(r"(?:(?<![A-Za-z0-9])[A-Za-z]:[\\/]|(?<![\\\w])\\\\)[^\s\"'<>|,;)]*")


def jsonable(value):
    """YAML turns 2026-12-11 into a date object; JSON and the schemas expect strings."""
    if isinstance(value, (dt.date, dt.datetime)):
        return value.isoformat()
    if isinstance(value, dict):
        return {k: jsonable(v) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [jsonable(v) for v in value]
    return value


def load_yaml(path):
    """Parsed YAML as plain JSON-able data, or None when the file is missing or does not parse."""
    try:
        return jsonable(yaml.safe_load(Path(path).read_text(encoding="utf-8")))
    except (OSError, yaml.YAMLError, UnicodeDecodeError):
        return None


def load_json(path):
    """Parsed JSON, or None when the file is missing or invalid."""
    try:
        return json.loads(Path(path).read_text(encoding="utf-8"))
    except (OSError, ValueError, UnicodeDecodeError):
        return None


def utc_now(override: str | None = None) -> dt.datetime:
    """Timezone-aware 'now' in UTC; `override` is an ISO timestamp (the --now option, for tests)."""
    if override:
        t = dt.datetime.fromisoformat(str(override).strip().replace("Z", "+00:00"))
        return t if t.tzinfo else t.replace(tzinfo=dt.timezone.utc)
    return dt.datetime.now(dt.timezone.utc)


def iso(ts: dt.datetime) -> str:
    return ts.astimezone(dt.timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def scrub(value):
    """No drive letter or UNC path may reach the page: such a path becomes `<local-path>/<last segment>`."""
    if isinstance(value, str):
        return PATH_RE.sub(lambda m: "<local-path>/" + re.split(r"[\\/]", m.group(0).rstrip("\\/"))[-1], value)
    if isinstance(value, list):
        return [scrub(v) for v in value]
    if isinstance(value, dict):
        return {k: scrub(v) for k, v in value.items()}
    return value


def run(argv, timeout: float = 30, cwd=None, env=None):
    """Run a command and return (rc, stdout, stderr). Never raises: a missing binary is rc 127, a timeout rc 124."""
    try:
        proc = subprocess.run([str(a) for a in argv], cwd=str(cwd) if cwd else None, env=env, capture_output=True,
                              text=True, encoding="utf-8", errors="replace", timeout=timeout, stdin=subprocess.DEVNULL)
    except FileNotFoundError as exc:
        return 127, "", f"{argv[0]}: not found ({exc})"
    except subprocess.TimeoutExpired:
        return 124, "", f"{argv[0]}: timed out after {timeout:g} s"
    except OSError as exc:
        return 126, "", f"{argv[0]}: {exc}"
    return proc.returncode, proc.stdout or "", proc.stderr or ""


def embed(data) -> str:
    """JSON for a <script type="application/json"> block. Every `<` becomes the JSON escape \\u003c, so neither a
    `</script>` nor a `<!--` inside a string can change how the HTML parser reads the block (JSON.parse decodes it back)."""
    return json.dumps(data, ensure_ascii=False).replace("<", "\\u003c")


def write_json(path, data, indent=1) -> None:
    p = Path(path)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(json.dumps(data, indent=indent, ensure_ascii=False) + "\n", encoding="utf-8")


DETAIL_MAX = 400


def clip(text, limit: int = DETAIL_MAX) -> str:
    """One line, at most `limit` characters (the schema's detail limit)."""
    t = " ".join(str(text or "").split())
    return t if len(t) <= limit else t[: limit - 3] + "..."


def pending_item(id_, kind, title, facet, actor, source_kind, source_ref, *, severity=None, blocker=None,
                 inferred=False, url=None, opened=None, detail="", node=None) -> dict:
    """One PendingItem (dashboard-status.schema.json $defs.pendingItem) in the key order the page expects."""
    item = {
        "id": id_, "kind": kind, "title": " ".join(str(title).split()), "facet": facet, "actor": actor,
        "actorInferred": inferred, "blocker": blocker, "severity": severity,
        "source": {"kind": source_kind, "ref": source_ref}, "openedAt": opened, "detail": clip(detail),
    }
    if url:
        item["url"] = url
    if node:
        item["node"] = node
    return item


def subsystem_row(id_, label, facet, healthy, warning, failing, summary, source, collected=None) -> dict:
    """One subsystem row (strip under the header). total = healthy + warning + failing."""
    return {
        "id": id_, "label": label, "facet": facet, "healthy": healthy, "warning": warning, "failing": failing,
        "total": healthy + warning + failing, "summary": summary, "source": source, "collectedAt": collected,
    }


def empty_result(ok: bool = True, error: str = "") -> dict:
    """What a collector returns when its source is missing: nothing to report, with the reason."""
    out = {"pending": [], "subsystems": [], "ok": ok}
    if error:
        out["error"] = error
    return out
