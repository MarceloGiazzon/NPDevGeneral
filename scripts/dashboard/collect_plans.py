"""Plans collector: every `plan.yml` under the plans root (a plan as DATA, never a markdown document).

The plans root is NEVER a default and never written into a repo file: it comes from `--plans-root DIR` or the
environment variable NPDEV_PLANS_ROOT. With neither, there are no plans and the page says so.

Each plan.yml is validated against schemas/dashboard/plan.schema.json; an invalid one is skipped and named in the
collector's error text (the collector itself stays ok). Only plans with status active or paused are summarised; only the
tasks of ACTIVE plans that are todo, doing or blocked become pending items.
"""

from __future__ import annotations

import os
from pathlib import Path

from jsonschema import Draft202012Validator

from dashboard_common import clip, load_json, load_yaml, pending_item

MAX_DEPTH = 3
SKIP_DIRS = {".git", "node_modules", "__pycache__", ".venv"}
OPEN_STATES = ("todo", "doing", "blocked")


def find_plan_files(root: Path) -> list[Path]:
    """Every plan.yml at most MAX_DEPTH folders below root (root itself counts as depth 0), sorted."""
    found: list[Path] = []

    def walk(directory: Path, depth: int):
        try:
            entries = sorted(os.scandir(directory), key=lambda e: e.name)
        except OSError:
            return
        for e in entries:
            if e.is_file() and e.name == "plan.yml":
                found.append(Path(e.path))
            elif e.is_dir(follow_symlinks=False) and depth < MAX_DEPTH and e.name not in SKIP_DIRS:
                walk(Path(e.path), depth + 1)

    walk(root, 0)
    return found


def summarise(plan: dict, source: str) -> dict:
    tasks = [t for t in plan["tasks"] if t["state"] != "dropped"]
    done = sum(1 for t in tasks if t["state"] == "done")
    nxt = next((t for t in tasks if t["state"] in ("todo", "doing")), None)
    return {
        "id": plan["id"], "title": plan["title"], "status": plan["status"], "facet": plan["facet"],
        "tasksDone": done, "tasksTotal": len(tasks), "pct": 0 if not tasks else int(round(100 * done / len(tasks))),
        "blocked": sum(1 for t in tasks if t["state"] == "blocked"),
        "nextTask": None if nxt is None else f"{nxt['id']} {nxt['title']}", "source": source,
    }


def pending_from_plan(plan: dict, source: str) -> list[dict]:
    out = []
    for t in plan["tasks"]:
        if t["state"] not in OPEN_STATES:
            continue
        blocker = t.get("blocker")
        out.append(pending_item(
            f"plan:{plan['id']}/{t['id']}", "decision" if t.get("kind") == "decision" else "task", t["title"],
            t.get("facet") or plan["facet"], t["actor"], "plan", source, blocker=dict(blocker) if blocker else None,
            opened=plan.get("started"), node=t.get("node"), detail=t.get("doneWhen") or f"task {t['id']} of plan {plan['id']}"))
    return out


def collect(ctx) -> dict:
    opts = ctx.get("options") or {}
    root_text = opts.get("plans_root") or os.environ.get("NPDEV_PLANS_ROOT")
    if not root_text:
        return {"pending": [], "subsystems": [], "plans": [], "ok": True}
    root = Path(root_text)
    if not root.is_dir():
        return {"pending": [], "subsystems": [], "plans": [], "ok": False, "error": "plans root is not a folder"}
    schema = load_json(ctx["repo"] / "schemas" / "dashboard" / "plan.schema.json")
    if schema is None:
        return {"pending": [], "subsystems": [], "plans": [], "ok": False, "error": "schemas/dashboard/plan.schema.json missing or invalid"}
    validator = Draft202012Validator(schema)
    plans, pending, skipped = [], [], []
    for f in find_plan_files(root):
        source = f.relative_to(root).as_posix()
        doc = load_yaml(f)
        errors = ["not valid YAML"] if doc is None else [e.message for e in sorted(validator.iter_errors(doc), key=lambda e: list(e.path))]
        if errors:
            skipped.append(f"{source}: {clip(errors[0], 120)}")
            continue
        if doc["status"] not in ("active", "paused"):
            continue
        plans.append(summarise(doc, source))
        if doc["status"] == "active":
            pending.extend(pending_from_plan(doc, source))
    out = {"pending": pending, "subsystems": [], "plans": plans, "ok": True}
    if skipped:
        out["error"] = "skipped invalid plan.yml: " + "; ".join(skipped)
    return out
