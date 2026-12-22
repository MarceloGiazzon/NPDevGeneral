"""Session collector: the NEXT line the last handoff left (History/session-state/current.json) and the repo head.

`next` is data written by scripts/ai/Close-Session.ps1 (structured JSON, never a prose status file). `repoHead` comes
from two short git calls; a missing git or a 5 s timeout leaves the fields empty rather than failing the build.
"""

from __future__ import annotations

import os
from pathlib import Path

from dashboard_common import load_json, run

SOURCE = "History/session-state/current.json"


def _git(repo, *args):
    rc, out, _err = run(["git", *args], timeout=5, cwd=repo)
    return out.strip() if rc == 0 else ""


def collect(ctx) -> dict:
    repo = ctx["repo"]
    state = Path(os.environ.get("NPDEV_SESSION_STATE_DIR") or repo.parent / "History" / "session-state")
    doc = load_json(state / "current.json") or {}
    nxt = {"text": " ".join(str(doc.get("nextStep") or "").split()), "source": SOURCE, "writtenAt": doc.get("closedAt")}
    status = _git(repo, "status", "--porcelain")
    head = {
        "sha": _git(repo, "rev-parse", "HEAD"), "subject": _git(repo, "log", "-1", "--format=%s"),
        "dirty": len([line for line in status.splitlines() if line.strip()]),
    }
    return {"pending": [], "subsystems": [], "next": nxt, "repoHead": head, "ok": True}
