#!/usr/bin/env python3
"""Build the NPDev dashboard: status.json + index.html (+ history.jsonl) in <Build root>/dashboard.

    python scripts/dashboard/build_dashboard.py [--out DIR] [--milestone ID] [--plans-root DIR] [--gh-json-dir DIR]
            [--no-commands] [--no-history] [--public] [--digest] [--local-links] [--now ISO]

One command regenerates everything. It reads data (ledger, CI, local gate records, ptrack, the pack status board, plans)
and writes ONLY under the output folder, never into the repo. Exit codes: 0 ok, 2 the curated data is invalid, 3 the
assembled status.json does not match schemas/dashboard/dashboard-status.schema.json, 4 the template is unusable, 5 the
public page would leak something private (nothing is written for it).

Steps (the numbers appear in comments below):
  1 validate the curated data      2 load facets/milestone/content   3 run the collectors (timed, none may raise)
  4 evaluate the milestone         5 pending items                   6 facets   7 milestone + node scores
  8 waiting-for-owner + trend      9 scrub                           10 validate    11 write    12 summary

The readiness formula lives in readiness.py and nowhere else; the page never edits data (it can export, never import).
"""

from __future__ import annotations

import argparse
import contextlib
import io
import json
import sys
import time
from pathlib import Path

import dashboard_common as dc  # first: it puts scripts/ai on sys.path for build_root()

import collect_ai
import collect_ci
import collect_content
import collect_gates
import collect_ledger as cl
import collect_packs
import collect_plans
import collect_ptrack
import collect_session
import dashboard_outputs as outs
import readiness as rd
import validate_dashboard_data
import verifiers
from jsonschema import Draft202012Validator

REPO = dc.REPO
SCHEMA_VERSION = "npdev-dashboard.v1"
PLACEHOLDER = "/*__DASHBOARD_DATA__*/"
OWNER_BLOCKERS = ("owner-decision", "owner-act")
SEVERITY_RANK = {"P0": 0, "P1": 1, "HIGH": 2, "MEDIUM": 3, "LOW": 4, None: 5}
SUBSYSTEM_ORDER = ["ci", "gates", "packs", "seeds", "ai", "ptrack"]
KINDS = ("bug", "gap", "partial", "error", "boundary", "task", "decision", "criterion")
COLLECTOR_ORDER = ["session", "ledger", "ci", "gates", "ptrack", "packs", "plans", "ai", "content"]
HISTORY_KEEP = 60


# ---- collectors -----------------------------------------------------------------------------------------------------------------

def collect_ledger_adapter(ctx):
    """collect_ledger.collect has its own signature (repo, facets_doc); the raw items stay in ctx for the verifiers."""
    out = cl.collect(ctx["repo"], ctx["facets_doc"])
    ctx["items"] = out["items"]
    return {"pending": out["pending"], "subsystems": [], "ok": True, "stats": out["stats"]}


COLLECTORS = {
    "session": collect_session.collect, "ledger": collect_ledger_adapter, "ci": collect_ci.collect,
    "gates": collect_gates.collect, "ptrack": collect_ptrack.collect, "packs": collect_packs.collect,
    "plans": collect_plans.collect, "ai": collect_ai.collect, "content": collect_content.collect,
}


def run_collectors(ctx):
    """(results by name, records for status.json). A collector that raises is recorded and replaced by an empty result."""
    results, records = {}, []
    for name in COLLECTOR_ORDER:
        t0 = time.perf_counter()
        try:
            res = COLLECTORS[name](ctx)
        except Exception as exc:  # never let one source stop the build
            res = {"pending": [], "subsystems": [], "ok": False, "error": f"{type(exc).__name__}: {exc}"}
        ms = int(round((time.perf_counter() - t0) * 1000))
        rec = {"name": name, "ok": bool(res.get("ok", True)), "ms": ms, "items": len(res.get("pending", []))}
        if res.get("error"):
            rec["error"] = dc.clip(res["error"], 300)
        results[name], records = res, records + [rec]
    return results, records


# ---- queue ----------------------------------------------------------------------------------------------------------------------

def columns_of(item: dict) -> list[str]:
    """Work-queue columns of a pending item (PLAN 4.3). actor `none` (boundaries) belongs to no column."""
    if item["actor"] == "none":
        return []
    b = item.get("blocker")
    owner_type = b is not None and b["type"] in OWNER_BLOCKERS
    cols = []
    if b is None and item["actor"] in ("ai", "both"):
        cols.append("ai")
    if item["actor"] in ("owner", "both") and (b is None or owner_type):
        cols.append("owner")
    if b is not None and not owner_type:
        cols.append("blocked")
    return cols


def queue_sort_key(item: dict):
    return (SEVERITY_RANK.get(item.get("severity"), 5), item.get("openedAt") or "9999", item["id"])


# ---- assembly -------------------------------------------------------------------------------------------------------------------

def read_history(path: Path) -> list[dict]:
    out = []
    try:
        for line in path.read_text(encoding="utf-8").splitlines():
            if line.strip():
                try:
                    out.append(json.loads(line))
                except ValueError:
                    continue
    except OSError:
        pass
    return out


def pick_milestone(repo: Path, wanted: str | None):
    files = sorted((repo / "ledger" / "dashboard" / "milestones").glob("*.yml"))
    docs = [(f, dc.load_yaml(f)) for f in files]
    docs = [(f, d) for f, d in docs if isinstance(d, dict)]
    if wanted:
        docs = [(f, d) for f, d in docs if d.get("id") == wanted]
        if not docs:
            raise SystemExit(f"no milestone with id {wanted!r} in ledger/dashboard/milestones/")
    if len(docs) != 1:
        raise SystemExit("several milestones in ledger/dashboard/milestones/: pass --milestone ID" if docs else "no milestone file found")
    return docs[0][1]


def criterion_pending(c: dict, res: dict, milestone_id: str):
    """A queue item for a criterion that is unmet, stale, partial, or unknown with a person to act (None otherwise)."""
    state = res["state"]
    if state not in ("unmet", "stale", "partial") and not (state == "unknown" and c["actor"] in ("owner", "both")):
        return None
    manual_owner = c["actor"] == "owner" and c["verifier"]["kind"] == "manual"
    blocker = {"type": "owner-decision", "ref": c["id"]} if manual_owner else None
    return dc.pending_item(
        f"milestone:{c['id']}", "criterion", c["title"], c["facet"], c["actor"], "milestone", f"{milestone_id}/{c['id']}",
        severity="HIGH" if c["blocking"] else None, blocker=blocker, opened=res.get("checkedAt"), detail=res["detail"], node=c.get("node"))


def node_scores(criteria: list[dict]) -> dict:
    out = {}
    for nid in sorted({c["node"] for c in criteria if c.get("node")}):
        s = rd.milestone_score([c for c in criteria if c.get("node") == nid])
        out[nid] = {"readiness": s["readiness"], "criteriaMet": s["criteriaMet"], "criteriaTotal": s["criteriaTotal"]}
    return out


def assemble(repo: Path, build: Path, out_dir: Path, opts: dict, now) -> tuple[dict, dict]:
    """(status dict, extras). extras: history entry, previous history line, command stats."""
    facets_doc = dc.load_yaml(repo / "ledger" / "dashboard" / "facets.yml")
    milestone = pick_milestone(repo, opts.get("milestone"))
    strings = dc.load_json(repo / "ledger" / "dashboard" / "ui-strings.json") or {}
    facet_ids = [f["id"] for f in facets_doc["facets"]]
    ctx = {
        "repo": repo, "build": build, "now": now, "options": opts, "facets_doc": facets_doc, "criteria": milestone["criteria"],
        "rules": cl.compile_rules(facets_doc), "fallback": facets_doc["fallbackFacet"], "runCommands": not opts.get("no_commands"),
        "items": None, "ci": None, "packs": None, "cadence": None,
    }
    results, records = run_collectors(ctx)  # 3

    oq_defs = collect_content.owner_question_criteria(repo)  # the owner's own questions: listed with the criteria, never scored
    all_defs = milestone["criteria"] + oq_defs
    criteria, cmd_ms, cmd_n = [], 0, 0  # 4
    for c in all_defs:
        t0 = time.perf_counter()
        res = verifiers.verify(c, ctx, now)
        if c["verifier"]["kind"] == "command" and ctx["runCommands"]:
            cmd_ms, cmd_n = cmd_ms + int((time.perf_counter() - t0) * 1000), cmd_n + 1
        if c.get("notes"):
            res["notes"] = c["notes"]
        res["verifier"] = c["verifier"]
        criteria.append(res)
    records.append({"name": "commands", "ok": True, "ms": cmd_ms, "items": cmd_n})

    pending, seen = [], set()  # 5
    for name in COLLECTOR_ORDER:
        pending.extend(results[name]["pending"])
    for c, res in zip(all_defs, criteria):
        item = criterion_pending(c, res, milestone["id"])
        if item:
            pending.append(item)
    unique = []
    for item in pending:
        if item["id"] not in seen:
            seen.add(item["id"])
            unique.append(item)
    pending = unique

    history = read_history(out_dir / "history.jsonl")  # 6
    # A --no-commands run leaves the command criteria unknown, so it is not comparable with a full run: no trend from it.
    previous = history[-1] if history and not opts.get("no_commands") else None
    machine = [c for c in criteria if c["verifierKind"] != "owner-question"]  # a question is a judgement: no percentage
    scores = rd.facet_scores(machine, facet_ids)
    columns = {item["id"]: columns_of(item) for item in pending}
    facets = []
    for f in facets_doc["facets"]:
        counts = {k: 0 for k in KINDS}
        counts["blocked"] = 0
        for item in pending:
            if item["facet"] == f["id"]:
                counts[item["kind"]] += 1
                if "blocked" in columns[item["id"]]:
                    counts["blocked"] += 1
        s = scores[f["id"]]
        row = {k: f[k] for k in ("id", "index", "word", "title", "titlePt", "summary", "summaryPt", "lens", "color", "focusNote") if k in f}
        row.update({"focus": f.get("focus", "normal"), "readiness": s["readiness"], "criteriaMet": s["criteriaMet"],
                    "criteriaKnown": s["criteriaKnown"], "criteriaTotal": s["criteriaTotal"], "capped": s["capped"],
                    "trend": rd.trend(previous, s["readiness"], f["id"]), "counts": counts})
        facets.append(row)

    ms = rd.milestone_score(machine)  # 7
    milestone_out = {"id": milestone["id"], "title": milestone["title"], "targetDate": milestone.get("targetDate"), **ms,
                     "trend": rd.trend(previous, ms["readiness"])}

    waiting = [i["id"] for i in sorted(pending, key=queue_sort_key) if "owner" in columns[i["id"]]]  # 8
    series = [{"generatedAt": h.get("generatedAt"), "milestone": h.get("milestone")} for h in history[-HISTORY_KEEP:]]
    content = results["content"]
    subsystems = [s for r in results.values() for s in r["subsystems"]]
    subsystems.sort(key=lambda s: SUBSYSTEM_ORDER.index(s["id"]) if s["id"] in SUBSYSTEM_ORDER else 99)
    session = results["session"]
    data = {
        "schemaVersion": SCHEMA_VERSION, "generatedAt": dc.iso(now),
        "repoHead": session.get("repoHead") or {"sha": "", "subject": ""}, "milestone": milestone_out,
        "sourcesRatio": rd.sources_ratio(machine), "facets": facets, "criteria": criteria, "pending": pending,
        "plans": results["plans"].get("plans", []), "subsystems": subsystems, "waitingForOwner": waiting,
        "next": session.get("next") or {"text": "", "source": "History/session-state/current.json", "writtenAt": None},
        "collectors": records, "philosophy": content["philosophy"], "philosophyApproved": content["philosophyApproved"],
        "capabilities": content["capabilities"], "nodeScores": node_scores(machine), "trendSeries": series,
        "lenses": facets_doc.get("lenses", []), "links": facets_doc.get("links", []), "strings": strings,
    }
    entry = rd.history_entry(data["generatedAt"], milestone_out, {f["id"]: {"readiness": f["readiness"]} for f in facets})
    entry["sha"] = data["repoHead"].get("sha", "")
    return dc.scrub(data), {"entry": entry, "previous": previous, "history": history}


# ---- output ---------------------------------------------------------------------------------------------------------------------

def validate_status(data: dict, repo: Path) -> list[str]:
    schema = dc.load_json(repo / "schemas" / "dashboard" / "dashboard-status.schema.json")
    if schema is None:
        return ["schemas/dashboard/dashboard-status.schema.json missing or invalid"]
    errs = sorted(Draft202012Validator(schema).iter_errors(data), key=lambda e: list(map(str, e.path)))
    return [f"{'/'.join(map(str, e.path)) or '<root>'}: {e.message[:200]}" for e in errs]


def render_page(data: dict, template: Path) -> str:
    text = template.read_text(encoding="utf-8")
    if text.count(PLACEHOLDER) != 1:
        raise ValueError(f"the template must contain exactly one {PLACEHOLDER}")
    return text.replace(PLACEHOLDER, dc.embed(data))


def milestone_line(data: dict) -> str:
    m = data["milestone"]
    pct = "n/a" if m["readiness"] is None else f"{m['readiness']}%"
    lock = " (capped)" if m["capped"] else ""
    return f"{m['title']}: {pct}{lock} - {m['criteriaMet']} met / {m['criteriaKnown']} known / {m['criteriaTotal']} criteria, {data['sourcesRatio']['scriptPct']}% decided by scripts"


def summary_lines(data: dict, size: int, total_ms: int, out: Path) -> list[str]:
    m = data["milestone"]
    lines = [milestone_line(data)]
    if m["blockingRed"]:
        lines.append("capped by: " + " ".join(m["blockingRed"]))
    for f in data["facets"]:
        pct = "  - " if f["readiness"] is None else f"{f['readiness']:>3}%"
        lines.append(f"  {f['index']:02d} {f['word']:<10} {pct}{' locked' if f['capped'] else ''}{'  FOCUS' if f['focus'] == 'focus' else ''}")
    blocked = sum(1 for i in data["pending"] if "blocked" in columns_of(i))
    lines.append(f"waiting for owner: {len(data['waitingForOwner'])} | blocked: {blocked} | pending items: {len(data['pending'])}")
    bad = [c["name"] for c in data["collectors"] if not c["ok"]]
    lines.append("collectors: " + ", ".join(f"{c['name']} {c['ms']} ms" for c in data["collectors"]) + (f" | FAILED: {', '.join(bad)}" if bad else ""))
    lines.append(f"page {size / 1024:.0f} KB | total {total_ms / 1000:.1f} s | {out}")
    return lines


def parse_args(argv):
    ap = argparse.ArgumentParser(description=(__doc__ or "").splitlines()[0])
    ap.add_argument("--out", default=None, help="output folder (default: <Build root>/dashboard)")
    ap.add_argument("--milestone", default=None, help="milestone id (default: the only file in ledger/dashboard/milestones)")
    ap.add_argument("--plans-root", default=None, help="folder holding plan.yml files (default: env NPDEV_PLANS_ROOT; none -> no plans)")
    ap.add_argument("--gh-json-dir", default=None, help="read workflows.json and runs.json from here instead of calling gh")
    ap.add_argument("--no-commands", action="store_true", help="command verifiers become unknown (fast run)")
    ap.add_argument("--no-history", action="store_true", help="do not append to history.jsonl")
    ap.add_argument("--public", action="store_true", help="also write public/index.html: philosophy + capabilities only")
    ap.add_argument("--digest", action="store_true", help="print the plain-text digest (<= 30 lines) instead of the summary")
    ap.add_argument("--local-links", action="store_true", help="evidence paths become file:// links (puts a drive letter on the page)")
    ap.add_argument("--now", default=None, help="fixed clock (ISO timestamp) for tests")
    return ap.parse_args(argv)


def main(argv=None) -> int:
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8")
        except (AttributeError, ValueError):
            pass
    args = parse_args(argv)
    t0 = time.perf_counter()
    repo = REPO
    buf = io.StringIO()  # 1
    with contextlib.redirect_stdout(buf):
        rc = validate_dashboard_data.main(["--repo", str(repo)])
    if rc != 0:
        print(buf.getvalue().rstrip())
        print("build_dashboard: the curated data is invalid; nothing was rendered", file=sys.stderr)
        return 2
    build = dc.build_root()
    out_dir = Path(args.out) if args.out else build / "dashboard"
    now = dc.utc_now(args.now)
    opts = {"milestone": args.milestone, "plans_root": args.plans_root, "gh_json_dir": args.gh_json_dir, "no_commands": args.no_commands}
    data, extras = assemble(repo, build, out_dir, opts, now)  # 2-9
    errors = validate_status(data, repo)  # 10
    if errors:
        print(f"build_dashboard: status.json does not match the schema ({len(errors)} error(s)); first 10:", file=sys.stderr)
        for e in errors[:10]:
            print("  " + e, file=sys.stderr)
        return 3
    if args.local_links:
        data["localRoot"] = repo.as_uri()
    template = Path(__file__).resolve().parent / "template" / "dashboard.html"
    try:
        page = render_page(data, template)  # 11
    except (OSError, ValueError) as exc:
        print(f"build_dashboard: {exc}", file=sys.stderr)
        return 4
    out_dir.mkdir(parents=True, exist_ok=True)
    dc.write_json(out_dir / "status.json", data)
    (out_dir / "index.html").write_text(page, encoding="utf-8")
    prev, entry = extras["previous"], extras["entry"]
    same = prev is not None and prev.get("sha") == entry["sha"] and prev.get("milestone") == entry["milestone"] and prev.get("facets") == entry["facets"]
    if not args.no_history and not args.no_commands and not same:  # history holds full runs only (trend compares like with like)
        with (out_dir / "history.jsonl").open("a", encoding="utf-8", newline="\n") as fh:
            fh.write(json.dumps(entry, ensure_ascii=False) + "\n")
    size = len(page.encode("utf-8"))
    total_ms = int((time.perf_counter() - t0) * 1000)
    rc = 0
    public_note = []
    if args.public:  # F5.2: pillars 02 and 03 only, built from stripped data, written only when the leak guard is clean
        public_page = render_page(outs.public_data(data), template)
        leaks = outs.public_leaks(public_page)
        if leaks:
            print("build_dashboard: the public page would contain " + ", ".join(leaks) + "; it was NOT written", file=sys.stderr)
            rc = 5
        else:
            (out_dir / "public").mkdir(parents=True, exist_ok=True)
            (out_dir / "public" / "index.html").write_text(public_page, encoding="utf-8")
            public_note.append(f"public page {len(public_page.encode('utf-8')) / 1024:.0f} KB | {out_dir / 'public' / 'index.html'}")
    if args.digest:  # F5.1: what an AI session reads instead of opening the ledger
        digest = outs.digest_lines(data, columns_of, queue_sort_key)
        (out_dir / "digest.txt").write_text("\n".join(digest) + "\n", encoding="utf-8")
        print("\n".join(digest))
    else:
        print("\n".join(summary_lines(data, size, total_ms, out_dir / "index.html") + public_note))
    return rc


if __name__ == "__main__":
    sys.exit(main())
