#!/usr/bin/env python3
"""`npdev pack workshop status-board` -- ONE static web page that lists every pack, solution and sample app with its full status.

    npdev pack workshop status-board [--out DIR] [--local-links] [--json] [--root DIR]
                                     [--sample-apps DIR] [--solution-apps DIR] [--npr DIR]

A guide for the owner and for anyone who wants to check where a pack or an app stands: what it is, where it can be had (built in,
published in the NPR, staged, workshop only), how far the workshop ladder took it (valid ... browsed ... published), what its seed
data looks like (the seed ladder, the machine audit, the review, the AI tokens it cost), and the evidence of the built app.

Written by this script from the files the other tools left behind -- the pack catalog, the workshop (packs/, runs/, seed-quality/,
seed-ledger.jsonl, seed-overrides/), the NPR clone and the two sample-app folders. No AI, no app, no network, nothing is executed.
The page is one HTML file with its data embedded (also written as status.json); it needs no server. Evidence appears as names
relative to the workshop; `--local-links` adds file:// links that only work on the machine that holds the folders.
Stdlib only; English/ASCII only.
"""

from __future__ import annotations

import collections
import json
import re
from datetime import datetime, timezone
from pathlib import Path

import npdev_seed_audit as sa
import npdev_seed_coverage as cov
import npdev_seed_review as sr

SCHEMA_VERSION = "npdev-status-board.v1"
OUT_NAME = "pack-status"
RUNGS = ("delivered", "valid", "composes", "secure", "probed", "populated", "browsed", "reviewed", "published")
KIND_ORDER = {"pack": 0, "solution": 1, "app": 2}
MAX_SIGNALS = 12
MAX_TEXT = 700
AREA_LABELS = {"apps": "Sample apps", "solutions": "Solutions", "unsorted": "Unsorted"}


# ---- small readers -----------------------------------------------------------------------------------------------------------

def read_json(path: Path):
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None


def clip(value, limit: int = MAX_TEXT):
    if not isinstance(value, str):
        return value
    value = " ".join(value.split())
    return value if len(value) <= limit else value[: limit - 3] + "..."


def stamp_to_iso(stamp: str | None) -> str | None:
    m = re.fullmatch(r"(\d{4})(\d{2})(\d{2})-(\d{2})(\d{2})(\d{2})", stamp or "")
    return f"{m[1]}-{m[2]}-{m[3]}T{m[4]}:{m[5]}:{m[6]}Z" if m else None


def rel_name(root: Path, path: Path) -> str:
    """A path as the page shows it: relative to the folder that holds the workshop, never a drive letter."""
    try:
        return f"{root.name}/{path.relative_to(root).as_posix()}"
    except ValueError:
        return path.name


# ---- the catalog, the ledgers --------------------------------------------------------------------------------------------------

def load_catalog(repo: Path) -> dict:
    data = read_json(repo / "NPDevContract" / "pack-catalog" / "pack-catalog.json") or {}
    return {"packs": {p["id"]: p for p in data.get("packs", []) if isinstance(p, dict) and p.get("id")},
            "areas": {a["id"]: a.get("name", a["id"]) for a in data.get("areas", []) if isinstance(a, dict) and a.get("id")},
            "sectors": {s["id"]: s.get("name", s["id"]) for s in data.get("sectors", []) if isinstance(s, dict) and s.get("id")}}


def seed_ledger(root: Path) -> dict[str, dict]:
    """Per `pack@version`: how many seed attempts, the AI tokens they cost, the last one."""
    out: dict[str, dict] = {}
    path = root / "seed-ledger.jsonl"
    if not path.is_file():
        return out
    for line in path.read_text(encoding="utf-8").splitlines():
        try:
            row = json.loads(line)
        except ValueError:
            continue
        key = f"{row.get('pack')}@{row.get('version')}"
        e = out.setdefault(key, {"attempts": 0, "tokens": 0, "lastAt": None, "lastStatus": None, "account": None, "tables": None, "rows": None})
        e["attempts"] += 1
        e["tokens"] += int(row.get("tokens_spent") or 0)
        e["lastAt"] = row.get("at") or e["lastAt"]
        if row.get("status"):
            e["lastStatus"] = row["status"]
        if row.get("account"):
            e["account"] = row["account"]
        if isinstance(row.get("rows"), dict):
            e["rows"], e["tables"] = sum(row["rows"].values()), len(row["rows"])
    return out


def defect_names(root: Path) -> dict[str, str]:
    rubric = read_json(root / sa.SEED_QUALITY / "rubric.json") or {}
    return {code: d.get("name", code) for code, d in (rubric.get("defects") or {}).items() if isinstance(d, dict)}


def all_versions(root: Path) -> dict[str, list[str]]:
    versions: dict[str, list[str]] = collections.defaultdict(list)
    for pack_json in (root / "packs").glob("*/*/*/pack.json"):
        versions[pack_json.parent.parent.name].append(pack_json.parent.name)
    return {k: sorted(v, key=sa.version_key) for k, v in versions.items()}


# ---- one object's facts ----------------------------------------------------------------------------------------------------------

def workshop_facts(root: Path, obj_id: str, local_links: bool) -> dict | None:
    base = root / "runs" / obj_id
    stamps = sorted((d.name for d in base.iterdir() if d.is_dir() and (d / "verdict.json").is_file()), reverse=True) if base.is_dir() else []
    if not stamps:
        return None
    run = base / stamps[0]
    import npdev_pack_workshop as ws   # lazy: the workshop module registers this one, so an import at the top would be circular
    verdict = read_json(run / "verdict.json") or {}
    steps = [{"step": s.get("step"), "result": s.get("result"), "detail": clip(s.get("detail") or "", 240), "seconds": s.get("seconds")}
             for s in verdict.get("steps", []) if isinstance(s, dict)]
    probe = next((s for s in steps if s["step"] == "behavior-probes" and s["result"] == "pass"), None)
    m = re.search(r"(\d+) step", probe["detail"]) if probe else None
    evidence = []
    for label, sub in (("Model map", "model-map/model-map.html"), ("Screens folder", "screens"), ("Probe results", "probes.json"),
                       ("Exposure matrix", "exposure-matrix.json")):
        if (run / sub).exists():
            evidence.append({"label": label, "name": rel_name(root, run / sub), "url": (run / sub).resolve().as_uri() if local_links else None})
    rejected = verdict.get("status") == "rejected"
    return {"status": verdict.get("status"), "rung": ws.highest_rung(verdict) if verdict else "delivered", "rejected": rejected,
            "stoppedAt": ws.failed_step(verdict) if rejected else "",
            "feedback": (next((s["detail"] for s in steps if s["result"] == "fail" and s["detail"]), "") or clip((verdict.get("feedbackForAi") or [""])[0], 400)) if rejected else "",
            "run": stamps[0], "at": stamp_to_iso(stamps[0]), "steps": steps, "probeSteps": int(m[1]) if m else None, "runs": len(stamps), "evidence": evidence}


def audit_facts(root: Path, obj_id: str, names: dict[str, str]) -> dict | None:
    audit = read_json(root / sa.SEED_QUALITY / sa.AUDIT_DIR / f"{sa.file_stem(obj_id)}.json")
    if not audit:
        return None
    signals = [s for s in audit.get("signals", []) if isinstance(s, dict) and s.get("severity") in ("red", "amber")]
    codes = sorted({s.get("defect") for s in signals if s.get("defect")})
    latest = sa.latest_populate_run(root / "runs", obj_id)
    return {"stamp": audit.get("stamp"), "triage": audit.get("triage"), "codes": codes, "rows": audit.get("rows"),
            "tables": len(audit.get("tables") or {}), "refusals": audit.get("refusals"), "locale": audit.get("locale"),
            "stale": bool(latest and latest[0] != audit.get("stamp")),
            "signals": [{k: s.get(k) for k in ("signal", "defect", "table", "column", "count", "of", "severity", "example")}
                        for s in sorted(signals, key=lambda s: (s["severity"] != "red", -(s.get("count") or 0)))[:MAX_SIGNALS]],
            }


def review_facts(entry: dict | None) -> dict | None:
    if not entry:
        return None
    return {"verdict": entry.get("verdict"), "reviser": entry.get("reviser"), "at": entry.get("at"), "mean": entry.get("mean"),
            "codes": entry.get("codes") or [], "actions": entry.get("actions") or [], "run": entry.get("run"), "round": entry.get("reviseRound")}


def built_facts(summary: dict | None) -> dict | None:
    if not summary:
        return None
    shots = summary.get("screens") or {}
    seed = summary.get("seed") or {}
    walk = summary.get("walkthrough") or {}
    return {"stamp": summary.get("stamp"), "result": summary.get("result"), "packsInModel": summary.get("packsInModel"),
            "identities": [i.get("name") + " (" + str(i.get("role")) + ")" for i in summary.get("identities", []) if isinstance(i, dict)],
            "seedSteps": f"{seed.get('ok')}/{seed.get('steps')}" if seed else None,
            "walkthrough": f"{walk.get('withRows')}/{walk.get('steps')} pages with rows" if walk else None,
            "shots": shots.get("shots"), "consoleErrors": shots.get("consoleErrors"), "seconds": summary.get("totalSeconds"),
            "modelMap": summary.get("modelMap")}


def pack_dependencies(pack_json: dict) -> list[str]:
    out = []
    for item in pack_json.get("packs") or []:
        name = item.get("pack") if isinstance(item, dict) else item
        if isinstance(name, str):
            out.append(name)
    return out


PATH_RE = re.compile(r"(?:[A-Za-z]:[\\/]|\\\\)[^\s\"'<>|,;)]*")


def scrub(value):
    """No drive letter or UNC path may reach the page: a path becomes `<local-path>/<last segment>`."""
    if isinstance(value, str):
        return PATH_RE.sub(lambda m: "<local-path>/" + re.split(r"[\\/]", m.group(0).rstrip("\\/"))[-1], value)
    if isinstance(value, list):
        return [scrub(v) for v in value]
    if isinstance(value, dict):
        return {k: (v if k == "url" else scrub(v)) for k, v in value.items()}   # `url` only exists when --local-links asked for it
    return value


# ---- collect ---------------------------------------------------------------------------------------------------------------------

def collect(root: Path, repo: Path, sample_apps: Path | None, solution_apps: Path | None, npr: Path | None,
            local_links: bool = False, now: datetime | None = None) -> dict:
    now = now or datetime.now(timezone.utc)
    catalog = load_catalog(repo)
    names = defect_names(root)
    ledger = seed_ledger(root)
    review_rows = sr.read_ledger(root)
    reviews, rebuilds = cov.latest_entries(review_rows, "G3"), cov.latest_entries(review_rows, "G5")
    newest, versions = cov.newest_packs(root), all_versions(root)
    builtin = {d.name for d in (repo / "NPDevContract" / "packs").iterdir() if d.is_dir()} if (repo / "NPDevContract" / "packs").is_dir() else set()
    published = {}
    for d in (npr.iterdir() if npr and npr.is_dir() else []):
        data = read_json(d / "pack.json")
        if data:
            published[d.name] = data.get("version")
    staged = {d.name for d in (root / "npr-staging" / "packs").iterdir() if d.is_dir()} if (root / "npr-staging" / "packs").is_dir() else set()
    overrides = {p.stem for p in (root / "seed-overrides").glob("*.json")} if (root / "seed-overrides").is_dir() else set()
    app_runs = {}
    for folder in (sample_apps, solution_apps):
        for f in (folder / "apps").glob("*.json") if folder and (folder / "apps").is_dir() else []:
            data = read_json(f)
            if isinstance(data, dict):
                app_runs[f.stem] = data
    meta_dirs = {}
    for folder in (sample_apps, solution_apps):
        for d in (folder / "meta").iterdir() if folder and (folder / "meta").is_dir() else []:
            if (d / "pack.json").is_file():
                meta_dirs[d.name] = d
    objects: dict[str, dict] = {}
    for pack_id, info in sorted(newest.items()):
        obj_id = f"{pack_id}@{info['version']}"
        pj = read_json(info["dir"] / "pack.json") or {}
        handoff = read_json(info["dir"] / "handoff.json") or {}
        is_app = info["area"] == sa.APPS_AREA
        kind = "app" if is_app else ("solution" if info["solution"] else "pack")
        cat = catalog["packs"].get(pack_id, {})
        meta = pj.get("metadata") if isinstance(pj.get("metadata"), dict) else {}
        deps = pack_dependencies(pj)
        objects[obj_id] = {
            "id": obj_id, "pack": pack_id, "version": info["version"], "versions": versions.get(pack_id, [info["version"]]), "kind": kind,
            "type": cat.get("kind"), "name": cat.get("name") or (pack_id[4:] if is_app else pack_id), "area": cat.get("area") or info["area"],
            "areaName": catalog["areas"].get(cat.get("area") or info["area"]) or AREA_LABELS.get(info["area"], info["area"].capitalize()),
            "sectors": [catalog["sectors"].get(s, s) for s in cat.get("sectors", [])], "wave": cat.get("wave"),
            "need": cat.get("need"), "summary": clip(cat.get("summary") or meta.get("summary")), "description": clip(pj.get("description")),
            "concepts": [c.get("name") for c in pj.get("concepts", []) if isinstance(c, dict)][:40],
            "counts": {"concepts": len(pj.get("concepts") or []), "events": len(pj.get("events") or []), "queries": len(pj.get("queries") or []),
                       "screens": len(pj.get("screens") or [])},
            "capabilities": cat.get("capabilities") or [], "requires": sorted(set((cat.get("requires") or []) + (deps if kind == "pack" else []))),
            "members": deps if kind in ("solution", "app") else [], "usedBy": [], "limits": [clip(x, 300) for x in (handoff.get("limits") or [])][:8],
            "availability": "sample app" if is_app else ("built-in" if pack_id in builtin else "published" if pack_id in published
                                                          else "staged" if pack_id in staged else "workshop only"),
            "published": published.get(pack_id), "dir": info["dir"], "demoDir": info["dir"] / "demo",
        }
    for name, d in sorted(meta_dirs.items()):   # a sample app that is not staged in the workshop yet
        obj_id = f"{sa.APP_PREFIX}{name}@1.0.0"
        if sa.APP_PREFIX + name in newest or name.startswith("solution-"):
            continue
        pj = read_json(d / "pack.json") or {}
        objects[obj_id] = {"id": obj_id, "pack": sa.APP_PREFIX + name, "version": "1.0.0", "versions": ["1.0.0"], "kind": "app", "type": None, "name": name,
                           "area": "apps", "areaName": "Sample apps", "sectors": [], "wave": None, "need": None, "summary": None,
                           "description": clip(pj.get("description")), "concepts": [], "counts": {"concepts": 0, "events": 0, "queries": 0, "screens": 0},
                           "capabilities": [], "requires": [], "members": pack_dependencies(pj), "usedBy": [], "limits": [],
                           "availability": "sample app", "published": None, "dir": None, "demoDir": None}
    for obj in objects.values():   # the app a sample app / a solution was built into, and the apps' own description
        if obj["kind"] == "app":
            name = obj["pack"][len(sa.APP_PREFIX):]
            pj = read_json(meta_dirs[name] / "pack.json") if name in meta_dirs else None
            obj["name"] = name
            obj["description"] = obj["description"] or clip((pj or {}).get("description"))
            run = app_runs.get(name)
        elif obj["kind"] == "solution":
            run = app_runs.get(f"solution-{obj['pack']}")
        else:
            run = None
        obj["built"] = built_facts(run)
    for obj in objects.values():
        for dep in set(obj["requires"]) | set(obj["members"]):
            for other in objects.values():
                if other["pack"] == dep and obj["pack"] not in other["usedBy"]:
                    other["usedBy"].append(obj["pack"])
    for obj in objects.values():
        obj_id = obj["id"]
        exception = cov.exception_reason(obj["pack"], obj["kind"], obj["counts"]["concepts"])
        audit = audit_facts(root, obj_id, names)
        triage = {"stamp": audit["stamp"], "triage": audit["triage"], "codes": audit["codes"]} if audit else None
        brief = obj["kind"] in ("app", "solution") and (root / sa.SEED_QUALITY / "briefs" / f"{sa.brief_name(obj['pack'])}.json").is_file()
        facts = {"exception": exception, "triage": triage, "review": reviews.get(obj_id), "rebuild": rebuilds.get(obj_id),
                 "populated": sa.latest_populate_run(root / "runs", obj_id) is not None, "demo": bool(obj["demoDir"] and obj["demoDir"].is_dir()), "brief": brief}
        status = cov.status_of(obj_id, obj["kind"], facts)
        led = ledger.get(obj_id)
        demo_files = len([p for p in obj["demoDir"].rglob("*") if p.is_file()]) if obj["demoDir"] and obj["demoDir"].is_dir() else 0
        obj["seed"] = {"status": status["status"], "reason": status.get("reason"), "triage": audit["triage"] if audit else None,
                       "codes": audit["codes"] if audit else [], "demo": facts["demo"], "demoFiles": demo_files,
                       "rows": audit["rows"] if audit else (led or {}).get("rows"), "tables": audit["tables"] if audit else (led or {}).get("tables"),
                       "refusals": audit["refusals"] if audit else None, "locale": audit["locale"] if audit else None, "auditRun": audit["stamp"] if audit else None,
                       "auditStale": audit["stale"] if audit else False, "signals": audit["signals"] if audit else [], "review": review_facts(reviews.get(obj_id)),
                       "ledger": led, "override": obj["pack"] in overrides, "brief": brief, "waiting": status.get("waiting")}
        obj["workshop"] = workshop_facts(root, obj_id, local_links)
        if local_links and obj["demoDir"] and obj["demoDir"].is_dir() and obj["workshop"] is not None:
            obj["workshop"]["evidence"].append({"label": "Seed data (demo/)", "name": rel_name(root, obj["demoDir"]), "url": obj["demoDir"].resolve().as_uri()})
        obj["dir"] = obj["demoDir"] = None
    roadmap = []
    have = {o["pack"] for o in objects.values()}
    for pack_id, cat in sorted(catalog["packs"].items()):
        if pack_id not in have:
            roadmap.append({"id": pack_id, "name": cat.get("name"), "kind": cat.get("kind"), "area": catalog["areas"].get(cat.get("area"), cat.get("area")),
                            "need": cat.get("need"), "status": cat.get("status"), "wave": cat.get("wave")})
    rows = sorted(objects.values(), key=lambda o: (KIND_ORDER[o["kind"]], o["pack"]))
    day = cov.day_tokens(root, now.strftime("%Y-%m-%d"))
    totals = collections.Counter(o["kind"] for o in rows)
    return scrub({"schemaVersion": SCHEMA_VERSION, "generatedAt": now.strftime("%Y-%m-%dT%H:%M:%SZ"), "objects": rows, "notBuilt": roadmap,
            "defects": names, "rungs": list(RUNGS), "ladder": list(cov.LADDER),
            "totals": {"objects": len(rows), **{k: totals.get(k, 0) for k in KIND_ORDER}, "notBuilt": len(roadmap),
                       "seedTokensAllTime": sum(e["tokens"] for e in ledger.values()), "seedTokensToday": day["tokensSeed"], "today": day["date"],
                       "published": len(published), "builtIn": len(builtin)}})


# ---- the page -----------------------------------------------------------------------------------------------------------------------

def embed(data: dict) -> str:
    return json.dumps(data, ensure_ascii=True, separators=(",", ":")).replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")


def render_html(data: dict) -> str:
    return PAGE.replace("__DATA__", embed(data)).replace("__GENERATED__", data["generatedAt"])


PAGE = r"""<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>NPDev packs, solutions and apps - status board</title>
<style>
:root{color-scheme:light dark;--bg:#f6f7f9;--card:#fff;--ink:#1c2430;--mute:#5d6877;--line:#d9dee6;--accent:#2a5fd0;--green:#1c7c4a;--amber:#a86a00;--red:#b3261e;--grey:#6b7480;--chip:#eef1f6}
@media(prefers-color-scheme:dark){:root{--bg:#12161c;--card:#1a2029;--ink:#e6eaf0;--mute:#9aa5b4;--line:#2c3541;--accent:#7aa2ff;--green:#4cc38a;--amber:#e0a43a;--red:#ff7b72;--grey:#8a95a5;--chip:#232b36}}
*{box-sizing:border-box}body{margin:0;font:14px/1.45 system-ui,-apple-system,"Segoe UI",sans-serif;background:var(--bg);color:var(--ink)}
header{padding:18px 22px 6px}h1{margin:0 0 4px;font-size:20px}h2{font-size:15px;margin:18px 0 8px}h3{font-size:13px;margin:14px 0 6px;color:var(--mute);text-transform:uppercase;letter-spacing:.04em}
.sub{color:var(--mute);max-width:980px}main{padding:0 22px 40px}
.tiles{display:flex;flex-wrap:wrap;gap:8px;margin:10px 0}.tile{background:var(--card);border:1px solid var(--line);border-radius:8px;padding:8px 12px;min-width:104px;cursor:pointer;text-align:left;color:inherit;font:inherit}
.tile b{display:block;font-size:20px}.tile span{color:var(--mute);font-size:12px}.tile:hover,.tile.on{border-color:var(--accent)}
.bar{display:flex;gap:8px;flex-wrap:wrap;align-items:center;margin:10px 0}.bar input,.bar select{padding:6px 8px;border:1px solid var(--line);border-radius:6px;background:var(--card);color:var(--ink);font:inherit}
.bar input{min-width:240px}button.link{background:none;border:0;color:var(--accent);cursor:pointer;font:inherit;padding:0}
table{width:100%;border-collapse:collapse;background:var(--card);border:1px solid var(--line);border-radius:8px;overflow:hidden}
th,td{padding:7px 9px;border-bottom:1px solid var(--line);text-align:left;vertical-align:top}th{position:sticky;top:0;background:var(--card);cursor:pointer;white-space:nowrap;font-size:12px;color:var(--mute);z-index:1}
tr.row{cursor:pointer}tr.row:hover td{background:var(--chip)}tr.open td{background:var(--chip)}td.num,th.num{text-align:right;font-variant-numeric:tabular-nums}
.chip{display:inline-block;padding:1px 7px;border-radius:10px;background:var(--chip);border:1px solid var(--line);font-size:12px;margin:0 3px 2px 0;white-space:nowrap}
.k-pack{border-color:var(--accent)}.k-solution{border-color:var(--green)}.k-app{border-color:var(--amber)}
.GREEN,.ACCEPTED,.pass,.browsed,.reviewed,.published{color:var(--green)}.AMBER,.skipped,.populated{color:var(--amber)}.RED,.REDO,.fail,.rejected{color:var(--red)}.EXCEPTION,.NONE{color:var(--grey)}
.dot{display:inline-block;width:9px;height:9px;border-radius:50%;background:currentColor;margin-right:5px}
.detail td{padding:0;background:var(--card)}.pane{padding:14px 18px;display:grid;grid-template-columns:repeat(auto-fit,minmax(310px,1fr));gap:14px 26px}
.pane dl{margin:0;display:grid;grid-template-columns:130px 1fr;gap:3px 10px}.pane dt{color:var(--mute)}.pane dd{margin:0;overflow-wrap:anywhere}
.ladder{display:flex;gap:3px;margin:4px 0 8px;flex-wrap:wrap}.ladder i{font-style:normal;font-size:11px;padding:1px 6px;border-radius:4px;background:var(--chip);color:var(--mute)}.ladder i.hit{background:var(--accent);color:#fff}
.mini{width:100%;border:0;font-size:12px}.mini td,.mini th{padding:2px 6px;border:0;border-bottom:1px solid var(--line);position:static;cursor:default}
details{margin:8px 0}summary{cursor:pointer;color:var(--accent)}.note{color:var(--mute);font-size:12px}a{color:var(--accent)}
footer{padding:16px 22px;color:var(--mute);font-size:12px}
</style>
</head>
<body>
<header>
<h1>NPDev packs, solutions and apps - status board</h1>
<div class="sub">One line per pack, solution and sample app, with where it can be had, how far the workshop took it and what its seed data looks like.
Written by a script from the files the workshop left behind (no AI, no app run): generated <span id="gen">__GENERATED__</span>.
Click a row for everything known about it; a link such as <code>#approvals@3.0.0</code> opens that row directly.</div>
</header>
<main>
<div class="tiles" id="tiles"></div>
<details><summary>How to read the columns</summary>
<div class="sub" id="legend"></div></details>
<div class="bar" id="bar"></div>
<table id="grid"><thead></thead><tbody></tbody></table>
<h2 id="nb-title"></h2><div id="notbuilt" class="sub"></div>
</main>
<footer id="foot"></footer>
<script id="data" type="application/json">__DATA__</script>
<script>
"use strict";
const D = JSON.parse(document.getElementById("data").textContent);
const $ = (s, r = document) => r.querySelector(s);
function h(tag, props, ...kids) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(props || {})) {
    if (v == null || v === false) continue;
    if (k === "class") e.className = v; else if (k === "text") e.textContent = v; else if (k.startsWith("on")) e.addEventListener(k.slice(2), v); else e.setAttribute(k, v);
  }
  for (const kid of kids.flat()) if (kid != null && kid !== false) e.append(kid.nodeType ? kid : document.createTextNode(String(kid)));
  return e;
}
const fmt = n => n == null ? "-" : Number(n).toLocaleString("en-US");
const state = {q: "", kind: "", avail: "", ws: "", seed: "", triage: "", area: "", sort: "pack", dir: 1, open: new Set()};
const COLS = [
  ["pack", "Name"], ["kind", "Kind"], ["area", "Area"], ["avail", "Available as"], ["ws", "Workshop"], ["seed", "Seed"], ["rows", "Rows", true], ["tokens", "AI tokens", true], ["concepts", "Concepts", true]];
const LEGEND = [
  ["Kind", "pack = a reusable module; solution = a pack made only of other packs (installable alone); app = a sample app built from several packs."],
  ["Available as", "built-in = ships with NPDev; published = in the public NPR; staged = ready for the NPR but not published; workshop only = authored and checked, not staged; sample app = an app built to prove the packs together."],
  ["Workshop", "How far the pack climbed the workshop ladder: " + D.rungs.join(" > ") + ", read from its NEWEST run (the same as `npdev pack workshop status`). 'rejected' means a check failed in that run. A seed run is a separate run: see the Seed column."],
  ["Seed", "The seed ladder: " + D.ladder.join(" > ") + ". EXCEPTION = no seed by design; REDO = the last review asked for a change. The colored dot is the machine audit: GREEN good, AMBER weak variety, RED a defect."],
  ["Rows / AI tokens", "Rows the seed loaded into a real app; AI tokens spent writing it (all attempts, from the seed ledger)."],
  ["Defect codes", Object.entries(D.defects).map(([c, n]) => c + " " + n).join("; ")]];
function derived(o) {
  const ledger = o.seed.ledger || {};
  return {pack: o.pack, kind: o.kind, area: o.areaName || o.area, avail: o.availability, ws: o.workshop ? (o.workshop.rejected ? "rejected" : o.workshop.rung) : "none", seed: o.seed.status, triage: o.seed.triage || "none",
          rows: o.seed.rows, tokens: ledger.tokens || 0, concepts: o.counts.concepts};
}
D.objects.forEach(o => o._d = derived(o));
function matches(o) {
  const d = o._d, q = state.q.toLowerCase();
  if (state.kind && d.kind !== state.kind) return false;
  if (state.avail === "installable" ? !["built-in", "published"].includes(d.avail) : state.avail && d.avail !== state.avail) return false;
  if (state.ws && d.ws !== state.ws) return false;
  if (state.seed && d.seed !== state.seed) return false;
  if (state.triage && d.triage !== state.triage) return false;
  if (state.area && d.area !== state.area) return false;
  if (!q) return true;
  return [o.id, o.name, o.need, o.summary, o.description, o.areaName, ...(o.concepts || []), ...(o.sectors || []), ...(o.requires || []), ...(o.members || [])].filter(Boolean).join(" ").toLowerCase().includes(q);
}
function count(key) { const m = new Map(); D.objects.forEach(o => m.set(o._d[key], (m.get(o._d[key]) || 0) + 1)); return [...m.entries()].sort(); }
function tile(label, value, apply) {
  return h("button", {class: "tile", type: "button", onclick: apply}, h("b", {text: fmt(value)}), h("span", {text: label}));
}
function drawTiles() {
  const t = D.totals, box = $("#tiles");
  box.replaceChildren(
    tile("objects", t.objects, () => reset()), tile("packs", t.pack, () => set({kind: "pack"})), tile("solutions", t.solution, () => set({kind: "solution"})), tile("sample apps", t.app, () => set({kind: "app"})),
    tile("built in", D.objects.filter(o => o.availability === "built-in").length, () => set({avail: "built-in"})),
    tile("installable today", D.objects.filter(o => ["built-in", "published"].includes(o.availability)).length, () => set({avail: "installable"})),
    tile("seed GREEN", D.objects.filter(o => o._d.triage === "GREEN").length, () => set({triage: "GREEN"})),
    tile("seed AMBER", D.objects.filter(o => o._d.triage === "AMBER").length, () => set({triage: "AMBER"})),
    tile("seed RED", D.objects.filter(o => o._d.triage === "RED").length, () => set({triage: "RED"})),
    tile("no seed yet", D.objects.filter(o => o._d.seed === "NONE" || o._d.seed === "BRIEFED").length, () => set({seed: "NONE"})),
    tile("rejected in workshop", D.objects.filter(o => o._d.ws === "rejected").length, () => set({ws: "rejected"})),
    tile("AI tokens spent on seeds (all attempts)", t.seedTokensAllTime, () => reset()), tile("AI tokens on " + t.today, t.seedTokensToday, () => reset()));
}
function select(key, label, entries) {
  const s = h("select", {onchange: e => { state[key] = e.target.value; draw(); }}, h("option", {value: "", text: label}), entries.map(([v, n]) => h("option", {value: v, text: v + " (" + n + ")"})));
  s.value = state[key]; s.dataset.key = key; return s;
}
function drawBar() {
  const bar = $("#bar");
  const inp = h("input", {type: "search", placeholder: "Search name, need, concept, dependency...", value: state.q, oninput: e => { state.q = e.target.value; draw(true); }});
  bar.replaceChildren(inp, select("kind", "all kinds", count("kind")), select("avail", "available as: any", count("avail")), select("ws", "workshop: any", count("ws")),
    select("seed", "seed status: any", count("seed")), select("triage", "audit: any", count("triage")), select("area", "area: any", count("area")),
    h("button", {class: "link", type: "button", onclick: () => reset(), text: "clear filters"}), h("span", {class: "note", id: "shown"}));
}
function reset() { Object.assign(state, {q: "", kind: "", avail: "", ws: "", seed: "", triage: "", area: ""}); drawBar(); draw(); }
function set(p) { Object.assign(state, {q: "", kind: "", avail: "", ws: "", seed: "", triage: "", area: ""}, p); drawBar(); draw(); }
function drawHead() {
  const tr = h("tr", {}, COLS.map(([k, label, num]) => h("th", {class: num ? "num" : "", onclick: () => { state.dir = state.sort === k ? -state.dir : 1; state.sort = k; draw(); }, text: label + (state.sort === k ? (state.dir > 0 ? " ▲" : " ▼") : "")})));
  $("#grid thead").replaceChildren(tr);
}
function statusChip(label, cls) { return h("span", {class: "chip " + cls}, h("span", {class: "dot"}), label); }
function seedCell(o) {
  const s = o.seed, out = [statusChip(s.status, s.triage || s.status)];
  if (s.triage) out.push(h("span", {class: "chip " + s.triage, text: s.triage}));
  (s.codes || []).forEach(c => out.push(h("span", {class: "chip", title: D.defects[c] || c, text: c})));
  if (s.override) out.push(h("span", {class: "chip", title: "a hand-written override of the seed exists", text: "override"}));
  return out;
}
function rowOf(o) {
  const d = o._d, led = o.seed.ledger || {};
  const tr = h("tr", {class: "row" + (state.open.has(o.id) ? " open" : ""), id: o.id, onclick: () => toggle(o.id)},
    h("td", {}, h("b", {text: o.pack}), " ", h("span", {class: "note", text: "v" + o.version}), h("div", {class: "note", text: o.need || o.summary || o.description || ""})),
    h("td", {}, h("span", {class: "chip k-" + o.kind, text: o.kind + (o.type && o.type !== o.kind ? " / " + o.type : "")})),
    h("td", {text: d.area}), h("td", {}, o.availability, o.published && o.availability === "built-in" ? h("div", {class: "note", text: "NPR " + o.published}) : null),
    h("td", {}, o.workshop ? [statusChip(o.workshop.rejected ? "rejected" : o.workshop.rung, o.workshop.rejected ? "rejected" : o.workshop.rung),
      o.workshop.rejected ? h("div", {class: "note", text: "reached " + o.workshop.rung + ", stopped at " + o.workshop.stoppedAt}) : null] : h("span", {class: "note", text: "not run"})),
    h("td", {}, seedCell(o)), h("td", {class: "num", text: fmt(o.seed.rows)}), h("td", {class: "num", text: led.tokens ? fmt(led.tokens) : "-"}), h("td", {class: "num", text: fmt(o.counts.concepts)}));
  return tr;
}
function link(id) {
  const target = D.objects.find(o => o.pack === id || o.id === id);
  return target ? h("a", {href: "#" + target.id, onclick: e => { e.stopPropagation(); }, text: id}) : h("span", {text: id});
}
function dl(pairs) {
  const d = h("dl");
  pairs.filter(p => p[1] != null && p[1] !== "" && !(Array.isArray(p[1]) && !p[1].length)).forEach(([k, v]) => d.append(h("dt", {text: k}), h("dd", {}, v)));
  return d;
}
function ladderOf(o) {
  const at = D.ladder.indexOf(o.seed.status);
  return h("div", {class: "ladder"}, D.ladder.map((n, i) => h("i", {class: i <= at ? "hit" : "", text: n})), o.seed.status === "REDO" || o.seed.status === "EXCEPTION" ? h("i", {class: "hit", text: o.seed.status}) : null);
}
function detail(o) {
  const w = o.workshop, s = o.seed, led = s.ledger, rev = s.review, b = o.built;
  const about = h("div", {}, h("h3", {text: "What it is"}), dl([["Need", o.need], ["Summary", o.summary], ["Description", o.description], ["Area", o.areaName], ["Sectors", o.sectors.join(", ")],
    ["Wave", o.wave], ["Versions", o.versions.join(", ")], ["Concepts", o.concepts.join(", ") + (o.counts.concepts > o.concepts.length ? " ..." : "")],
    ["Events / queries / screens", o.counts.events + " / " + o.counts.queries + " / " + o.counts.screens], ["Capabilities", (o.capabilities || []).join(", ")],
    ["Needs", o.requires.length ? o.requires.map(link).flatMap(x => [x, " "]) : null], ["Made of", o.members.length ? o.members.map(link).flatMap(x => [x, " "]) : null],
    ["Used by", o.usedBy.length ? o.usedBy.map(link).flatMap(x => [x, " "]) : null], ["Limits", o.limits.length ? h("ul", {}, o.limits.map(x => h("li", {text: x}))) : null]]));
  const ws = h("div", {}, h("h3", {text: "Workshop"}), w ? [dl([["Highest rung climbed", w.rung], ["Last run result", w.rejected ? "rejected at " + w.stoppedAt : w.status], ["Feedback", w.feedback], ["Last run", w.run + (w.at ? " (" + w.at + ")" : "")], ["Runs kept", w.runs], ["Probe steps", w.probeSteps],
      ["Available as", o.availability + (o.published ? " (NPR " + o.published + ")" : "")]]),
    h("table", {class: "mini"}, h("tbody", {}, w.steps.map(st => h("tr", {}, h("td", {text: st.step}), h("td", {class: st.result, text: st.result}), h("td", {class: "note", text: st.detail || ""}))))),
    w.evidence.length ? h("div", {}, w.evidence.map(ev => ev.url ? h("div", {}, h("a", {href: ev.url, target: "_blank", rel: "noopener", text: ev.label}), " ", h("span", {class: "note", text: ev.name}))
      : h("div", {class: "note", text: ev.label + ": " + ev.name}))) : null] : h("div", {class: "note", text: "No workshop run on record for this version."}));
  const seed = h("div", {}, h("h3", {text: "Seed data"}), ladderOf(o), dl([["Status", s.status + (s.reason ? " - " + s.reason : "") + (s.waiting ? " (waiting: " + s.waiting + ")" : "")], ["Machine audit", s.triage ? s.triage + (s.codes.length ? " " + s.codes.map(c => c + " " + (D.defects[c] || "")).join("; ") : "") : "not audited"],
    ["Loaded", s.rows != null ? fmt(s.rows) + " rows in " + fmt(s.tables) + " tables, " + fmt(s.refusals) + " refusals" : null], ["Audit run", s.auditRun ? s.auditRun + (s.auditStale ? " (a newer run exists: audit again)" : "") : null],
    ["Seed files", s.demo ? s.demoFiles + " files in demo/" : "no demo/ folder"], ["Hand-written override", s.override ? "yes" : null], ["Brief", s.brief ? "yes" : null], ["Locale", s.locale],
    ["Review", rev ? rev.verdict + " by " + rev.reviser + " (" + (rev.at || "") + (rev.mean != null ? ", mean " + rev.mean : "") + (rev.codes.length ? ", " + rev.codes.join(" ") : "") + ")" : null],
    ["Seed attempts", led ? led.attempts + " attempts, " + fmt(led.tokens) + " AI tokens, last " + (led.lastAt || "?") + (led.lastStatus ? " (" + led.lastStatus + ")" : "") + (led.account ? ", account " + led.account : "") : null]]),
    s.signals.length ? h("table", {class: "mini"}, h("thead", {}, h("tr", {}, ["signal", "code", "where", "count", "example"].map(x => h("th", {text: x})))), h("tbody", {}, s.signals.map(g => h("tr", {}, h("td", {class: g.severity === "red" ? "RED" : "AMBER", text: g.signal}), h("td", {text: g.defect}),
      h("td", {text: (g.table || "") + (g.column ? "." + g.column : "")}), h("td", {text: g.count + "/" + g.of}), h("td", {class: "note", text: g.example == null ? "" : String(g.example).slice(0, 40)}))))) : null);
  const built = b ? h("div", {}, h("h3", {text: "Built app"}), dl([["Result", b.result + (b.stamp ? " (" + b.stamp + ")" : "")], ["Packs in the model", b.packsInModel], ["Identities", b.identities.join(", ")], ["Seed replay", b.seedSteps ? b.seedSteps + " steps ok" : null],
    ["Walkthrough", b.walkthrough], ["Screenshots", b.shots != null ? b.shots + (b.consoleErrors != null ? ", " + b.consoleErrors + " console errors" : "") : null], ["Model map", b.modelMap ? b.modelMap.concepts + " concepts, " + b.modelMap.packs + " packs" : null], ["Build time", b.seconds ? b.seconds + " s" : null]])) : null;
  return h("tr", {class: "detail"}, h("td", {colspan: COLS.length}, h("div", {class: "pane"}, about, ws, seed, built)));
}
function toggle(id) { state.open.has(id) ? state.open.delete(id) : state.open.add(id); draw(); }
function cmp(a, b) {
  const x = a._d[state.sort], y = b._d[state.sort];
  const r = typeof x === "number" || typeof y === "number" ? (x || 0) - (y || 0) : String(x).localeCompare(String(y));
  return r * state.dir || a.pack.localeCompare(b.pack);
}
let drawn = 0;
function draw(keepFocus) {
  drawHead();
  const rows = D.objects.filter(matches).sort(cmp), body = $("#grid tbody");
  body.replaceChildren(...rows.flatMap(o => state.open.has(o.id) ? [rowOf(o), detail(o)] : [rowOf(o)]));
  $("#shown").textContent = rows.length + " of " + D.objects.length + " shown";
}
function fromHash() {
  const id = decodeURIComponent(location.hash.slice(1));
  const o = D.objects.find(x => x.id === id || x.pack === id);
  if (!o) return;
  reset(); state.open.add(o.id); draw(); const row = document.getElementById(o.id); if (row) row.scrollIntoView({block: "center"});
}
$("#legend").append(h("dl", {}, LEGEND.flatMap(([k, v]) => [h("dt", {}, h("b", {text: k})), h("dd", {text: v})])));
const nb = D.notBuilt;
$("#nb-title").textContent = nb.length ? "In the catalog but not built (" + nb.length + ")" : "";
$("#notbuilt").textContent = nb.map(x => x.id + (x.status ? " [" + x.status + "]" : "")).join(", ");
$("#foot").textContent = "Schema " + D.schemaVersion + " - " + D.totals.objects + " objects - generated " + D.generatedAt + " by npdev pack workshop status-board. Audit and review data are as of their own run stamps (see each row).";
drawTiles(); drawBar(); draw();
window.addEventListener("hashchange", fromHash); if (location.hash) fromHash();
</script>
</body>
</html>
"""


# ---- the command -----------------------------------------------------------------------------------------------------------------------

def add_arguments(sub) -> None:
    sb = sub.add_parser("status-board", help="One web page listing every pack, solution and sample app with its full status, seed included "
                                             "(written by a script from the workshop files; no AI).")
    sb.add_argument("--root", default=None, help="workshop root")
    sb.add_argument("--out", default=None, help="output folder (default: <Build root>/pack-status)")
    sb.add_argument("--sample-apps", default=None, help="the SampleApps folder (default: Definitions/SampleApps)")
    sb.add_argument("--solution-apps", default=None, help="the SolutionApps folder (default: Definitions/SolutionApps)")
    sb.add_argument("--npr", default=None, help="the NPR clone's packs folder (default: NPR/packs beside the repo)")
    sb.add_argument("--local-links", action="store_true", help="add file:// links to the evidence (they only work on this machine)")
    sb.add_argument("--json", action="store_true", help="print the data instead of the one-line summary")


def main(cli, args, command: str) -> int:
    import npdev_pack_workshop as ws
    from npdev_definitions import workspace_sibling
    root = ws.workshop_root(cli, args.root)
    sample = Path(args.sample_apps) if args.sample_apps else workspace_sibling(root, "SampleApps")
    solution = Path(args.solution_apps) if args.solution_apps else workspace_sibling(root, "SolutionApps")
    npr = Path(args.npr) if args.npr else workspace_sibling(root, "NPR") / "packs"
    out = Path(args.out) if args.out else ws._build_root(cli) / OUT_NAME
    data = collect(root, ws._repo_root(), sample, solution, npr, local_links=args.local_links)
    out.mkdir(parents=True, exist_ok=True)
    (out / "status.json").write_text(json.dumps(data, indent=1, ensure_ascii=False), encoding="utf-8")
    (out / "index.html").write_text(render_html(data), encoding="utf-8")
    if args.json:
        print(json.dumps(data["totals"], indent=1))
    else:
        t = data["totals"]
        print(f"status board: {t['objects']} objects ({t['pack']} packs, {t['solution']} solutions, {t['app']} apps), {t['notBuilt']} catalog entries not built")
        print(f"written: {out / 'index.html'}")
    return 0
