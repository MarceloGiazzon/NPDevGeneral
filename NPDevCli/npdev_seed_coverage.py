#!/usr/bin/env python3
"""`npdev pack workshop seed-coverage` -- the scoreboard of the complete-seed plan (T4): one status per pack, solution and app.

    npdev pack workshop seed-coverage [--json] [--no-write] [--apps-meta DIR]

Reads only what the other tools left behind and writes <root>/seed-quality/coverage.json plus day-<date>.json (the AI tokens the seed
ledger shows for that UTC day). Nothing is called, nothing is run.

The ladder (plan section 1), computed from the files, never typed by hand:

    NONE -> BRIEFED (apps only: a brief exists) -> AUTHORED (the pack has a demo/) -> POPULATED (a populate run saved its requests)
         -> AUDITED (seed-audit triaged that run) -> REVIEWED (a PASS in ledger.jsonl for that same run, a solution/app still waiting
            for its rebuild) -> ACCEPTED
    side exits: EXCEPTION (no seed by design, with the reason) and REDO (the latest review of the current run was REVISE or REJECT)

ACCEPTED is a PASS ledger line whose `run` is the run seed-audit triaged last (a reseeded object is AUDITED again until it is reviewed
again); a solution or app also needs a G5 line (`gate: G5`, verdict PASS: rebuilt, walkthrough green, captures redone) for that run.
Only the newest version of each pack counts. Stdlib only; English/ASCII only.
"""

from __future__ import annotations

import collections
import json
from datetime import datetime, timezone
from pathlib import Path

import npdev_seed_audit as sa
import npdev_seed_review as sr

COVERAGE_FILE = "coverage.json"
LADDER = ("NONE", "BRIEFED", "AUTHORED", "POPULATED", "AUDITED", "REVIEWED", "ACCEPTED")
STATUSES = LADDER + ("REDO", "EXCEPTION")
BUILTIN = {"identity", "workspace", "tracing"}
SCHEMA_VERSION = "npdev-seed-coverage.v1"


def newest_packs(root: Path) -> dict[str, dict]:
    """{pack id: {version, area, dir, concepts, solution}} for the newest version of every pack in <root>/packs/<area>/<pack>/<version>/."""
    best: dict[str, dict] = {}
    base = root / "packs"
    if not base.is_dir():
        return best
    for pack_json in base.glob("*/*/*/pack.json"):
        version_dir = pack_json.parent
        pack_id, version, area = version_dir.parent.name, version_dir.name, version_dir.parent.parent.name
        if pack_id in best and sa.version_key(version) <= sa.version_key(best[pack_id]["version"]):
            continue
        try:
            data = json.loads(pack_json.read_text(encoding="utf-8"))
        except ValueError:
            data = {}
        best[pack_id] = {"version": version, "area": area, "dir": version_dir, "concepts": len(data.get("concepts") or []),
                         "solution": area == "solutions"}
    return best


def app_names(apps_meta: Path | None) -> list[str]:
    return sorted(d.name for d in apps_meta.iterdir() if d.is_dir() and (d / "pack.json").is_file()) if apps_meta and apps_meta.is_dir() else []


def latest_entries(ledger: list[dict], gate: str = "G3") -> dict[str, dict]:
    out: dict[str, dict] = {}
    for entry in ledger:
        if entry.get("gate", "G3") == gate:
            out[entry["id"]] = entry
    return out


def status_of(obj_id: str, kind: str, facts: dict) -> dict:
    """The status of one object from the facts gathered about it. Pure: the ladder lives here and nowhere else."""
    if facts.get("exception"):
        return {"status": "EXCEPTION", "reason": facts["exception"]}
    triage = facts.get("triage")
    review, rebuild = facts.get("review"), facts.get("rebuild")
    if triage and review and review.get("run") == triage["stamp"]:
        base = {"triage": triage["triage"], "verdict": review["verdict"], "reviser": review.get("reviser")}
        if review["verdict"] == "PASS":
            if kind == "pack" or (rebuild and rebuild.get("run") == triage["stamp"] and rebuild.get("verdict") == "PASS"):
                return {"status": "ACCEPTED", **base}
            return {"status": "REVIEWED", **base, "waiting": "G5 rebuild"}
        return {"status": "REDO", **base, "codes": review.get("codes", []), "actions": review.get("actions", []),
                "decision": review.get("decision")}
    if triage:
        return {"status": "AUDITED", "triage": triage["triage"], "codes": triage.get("codes", [])}
    if facts.get("populated"):
        return {"status": "POPULATED"}
    if facts.get("demo"):
        return {"status": "AUTHORED"}
    if facts.get("brief"):
        return {"status": "BRIEFED"}
    return {"status": "NONE"}


def exception_reason(pack_id: str, kind: str, concepts: int) -> str | None:
    """Why a pack is closed with no seed of its own (None when it needs one). Shared with the status board."""
    if pack_id in BUILTIN:
        return "built-in pack: the administrator's tables, no seed of their own by design"
    if kind == "pack" and concepts == 0:
        return "no concepts: a domain type or a capability, checked inside the packs that use it"
    return None


def build_coverage(root: Path, apps_meta: Path | None = None) -> dict:
    quality = root / sa.SEED_QUALITY
    triage_path = quality / sa.TRIAGE_FILE
    triage = {o["id"]: o for o in json.loads(triage_path.read_text(encoding="utf-8")).get("objects", [])} if triage_path.is_file() else {}
    ledger = sr.read_ledger(root)
    review, rebuild = latest_entries(ledger, "G3"), latest_entries(ledger, "G5")
    populated = set(sa.list_audit_ids(root / "runs"))
    objects: dict[str, dict] = {}
    objects_by_pack = newest_packs(root)
    for pack_id, info in sorted(objects_by_pack.items()):
        obj_id = f"{pack_id}@{info['version']}"
        is_app = info["area"] == sa.APPS_AREA
        kind = "app" if is_app else ("solution" if info["solution"] else "pack")
        brief = (quality / "briefs" / f"{sa.brief_name(pack_id)}.json").is_file() if kind in ("app", "solution") else False
        exception = exception_reason(pack_id, kind, info["concepts"])
        facts ={"exception": exception, "triage": triage.get(obj_id), "review": review.get(obj_id), "rebuild": rebuild.get(obj_id),
                 "populated": obj_id in populated, "demo": (info["dir"] / "demo").is_dir(), "brief": brief}
        objects[obj_id] = {"kind": kind, **status_of(obj_id, kind, facts)}
    for name in app_names(apps_meta):   # a sample app not staged in the workshop yet: it has a meta-pack and maybe a brief, nothing else
        if f"{sa.APP_PREFIX}{name}" in objects_by_pack:
            continue
        obj_id = f"{sa.APP_PREFIX}{name}@1.0.0"
        facts = {"triage": triage.get(obj_id), "review": review.get(obj_id), "rebuild": rebuild.get(obj_id), "populated": obj_id in populated,
                 "brief": (quality / "briefs" / f"{name}.json").is_file()}
        objects[obj_id] = {"kind": "app", **status_of(obj_id, "app", facts)}
    totals: dict[str, dict[str, int]] = {}
    for o in objects.values():
        totals.setdefault(o["kind"], collections.Counter())[o["status"]] += 1
    totals = {k: {s: v.get(s, 0) for s in STATUSES} for k, v in totals.items()}
    queue = {"redWaiting": sum(1 for o in objects.values() if o.get("triage") == "RED" and o["status"] == "AUDITED"),
             "reviewNow": len(sr.select_for_review(list(triage.values()), _rubric_or_none(root) or _empty_rubric(), ledger)) if triage else 0,
             "redo": sum(1 for o in objects.values() if o["status"] == "REDO"),
             "ownerDecision": sorted(i for i, o in objects.items() if o.get("decision") == "owner")}
    return {"schemaVersion": SCHEMA_VERSION, "generatedAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "objects": objects, "totals": totals, "queue": queue}


def _rubric_or_none(root: Path):
    try:
        return sr.load_rubric(root)
    except sr.ReviewError:
        return None


def _empty_rubric() -> dict:
    return {"sampling": {"greenFraction": 0.0, "alwaysReviewKinds": [], "alwaysReviewIds": []}}


def day_tokens(root: Path, day: str) -> dict:
    """The AI tokens the seed ledger shows for one UTC day (`at` starts with the date), per pack."""
    path = root / "seed-ledger.jsonl"
    per_pack: dict[str, int] = {}
    attempts = 0
    if path.is_file():
        for line in path.read_text(encoding="utf-8").splitlines():
            try:
                row = json.loads(line)
            except ValueError:
                continue
            if str(row.get("at", "")).startswith(day):
                attempts += 1
                key = f"{row.get('pack')}@{row.get('version')}"
                per_pack[key] = per_pack.get(key, 0) + int(row.get("tokens_spent") or 0)
    return {"date": day, "tokensSeed": sum(per_pack.values()), "attempts": attempts, "byPack": dict(sorted(per_pack.items())),
            "byModel": None, "note": "per-model figures come from `mockuper providers profiles`; the seed ledger does not keep the model"}


def render(cov: dict, day: dict) -> list[str]:
    cols = [s for s in STATUSES if any(t.get(s) for t in cov["totals"].values())] or list(STATUSES)
    lines = [f"{'kind':10}" + "".join(f"{c:>11}" for c in cols) + f"{'total':>8}"]
    for kind, counts in sorted(cov["totals"].items()):
        lines.append(f"{kind:10}" + "".join(f"{counts[c]:>11}" for c in cols) + f"{sum(counts.values()):>8}")
    done = sum(c["ACCEPTED"] + c["EXCEPTION"] for c in cov["totals"].values())
    total = sum(sum(c.values()) for c in cov["totals"].values())
    lines.append(f"closed (ACCEPTED + EXCEPTION): {done}/{total} = {100 * done // total if total else 0}%")
    q = cov["queue"]
    lines.append(f"queue: review now {q['reviewNow']}, RED waiting for a fix {q['redWaiting']}, REDO {q['redo']}, owner decision {len(q['ownerDecision'])}")
    lines.append(f"AI tokens spent on {day['date']} (seed ledger): {day['tokensSeed']} in {day['attempts']} attempt(s)")
    return lines


def add_arguments(sub) -> None:
    sc = sub.add_parser("seed-coverage", help="The scoreboard of the complete-seed plan: a status per pack, solution and app, from the audit "
                                              "triage, the review ledger and the seed ledger. Writes seed-quality/coverage.json.")
    sc.add_argument("--apps-meta", default=None, help="folder with one <app>/pack.json per sample app (default: SampleApps/meta beside the repo)")
    sc.add_argument("--no-write", action="store_true", help="print only; do not write coverage.json and day-<date>.json")
    sc.add_argument("--json", action="store_true")
    sc.add_argument("--root", default=None, help="workshop root")


def main(cli, args, command: str) -> int:
    import npdev_pack_workshop as ws
    from npdev_definitions import workspace_sibling
    root = ws.workshop_root(cli, args.root)
    apps_meta = Path(args.apps_meta) if args.apps_meta else workspace_sibling(root, "SampleApps") / "meta"
    cov = build_coverage(root, apps_meta)
    day = day_tokens(root, datetime.now(timezone.utc).strftime("%Y-%m-%d"))
    if not args.no_write:
        (root / sa.SEED_QUALITY).mkdir(parents=True, exist_ok=True)
        (root / sa.SEED_QUALITY / COVERAGE_FILE).write_text(json.dumps(cov, indent=1, ensure_ascii=False), encoding="utf-8")
        (root / sa.SEED_QUALITY / f"day-{day['date']}.json").write_text(json.dumps(day, indent=1), encoding="utf-8")
    if args.json:
        print(json.dumps({"coverage": cov, "day": day}, indent=1, ensure_ascii=False))
    else:
        print("\n".join(render(cov, day)))
    return 0
