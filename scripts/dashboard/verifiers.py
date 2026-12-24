"""Criterion verifiers for the NPDev dashboard -- REFERENCE implementation (copy to scripts/dashboard/verifiers.py).

verify(criterion, ctx, now) turns ONE milestone criterion (milestone.schema.json $defs.criterion) into ONE criterion
result (dashboard-status.schema.json $defs.criterionResult). Pure except for 'command' (runs a short repo script) and
file reads. Collectors load the data ONCE and pass it in ctx:

    ctx = {
        "repo": Path,                 # repo root
        "build": Path | None,         # build root (scripts/ai/npdev_ai_common.build_root())
        "items": list[dict] | None,   # ledger items (collect_ledger.load_items)
        "rules": list, "fallback": str,   # collect_ledger.compile_rules(facets_doc), facets_doc["fallbackFacet"]
        "ci": dict | None,            # ci_index(runs, workflows) -- None when gh was unavailable
        "packs": dict | None,         # the pack status board's status.json -- None when missing
        "cadence": dict | None,       # {build}/verification-cadence/verification-cadence-state.json -- None when missing
        "runCommands": bool,          # False with --no-commands
    }

States: met | partial | unmet | stale | unknown. 'unknown' = the verifier could not decide (data missing, gh offline,
command skipped). It is never a silent 'met'.
"""

from __future__ import annotations

import datetime as dt
import json
import subprocess
import sys
from pathlib import Path

import collect_ledger as cl

RUNGS = ("delivered", "valid", "composes", "secure", "probed", "populated", "browsed", "reviewed", "published")
COMPLETED_CONCLUSIONS = ("success", "failure", "timed_out", "startup_failure")  # cancelled/skipped/neutral say nothing


def parse_ts(value) -> dt.datetime | None:
    if value is None:
        return None
    if isinstance(value, dt.datetime):
        return value if value.tzinfo else value.replace(tzinfo=dt.timezone.utc)
    if isinstance(value, dt.date):
        return dt.datetime(value.year, value.month, value.day, tzinfo=dt.timezone.utc)
    text = str(value).strip().replace("Z", "+00:00")
    try:
        t = dt.datetime.fromisoformat(text)
    except ValueError:
        return None
    return t if t.tzinfo else t.replace(tzinfo=dt.timezone.utc)


def age_days(ts: dt.datetime, now: dt.datetime) -> float:
    return (now - ts).total_seconds() / 86400.0


def ci_index(runs: list[dict], workflows: list[dict]) -> dict[str, dict]:
    """workflow FILE name -> the newest run whose conclusion says something (gh run list is newest-first, but sort anyway).
    runs: `gh run list --branch main --limit 200 --json workflowDatabaseId,workflowName,conclusion,status,createdAt,url,event,headSha`
    workflows: `gh workflow list --json id,name,path,state`"""
    by_id = {w["id"]: Path(w["path"]).name for w in workflows}
    out: dict[str, dict] = {}
    for r in sorted(runs, key=lambda r: r.get("createdAt") or "", reverse=True):
        if r.get("status") != "completed" or r.get("conclusion") not in COMPLETED_CONCLUSIONS:
            continue
        name = by_id.get(r.get("workflowDatabaseId"))
        if name and name not in out:
            out[name] = r
    return out


def _result(c: dict, state: str, detail: str, judged="script", evidence=None, checked=None) -> dict:
    out = {
        "id": c["id"], "facet": c["facet"], "title": c["title"], "weight": c["weight"], "blocking": c["blocking"],
        "actor": c["actor"], "verifierKind": c["verifier"]["kind"], "state": state, "judgedBy": judged,
        "detail": detail, "evidence": evidence or [], "checkedAt": checked,
    }
    if c.get("node"):
        out["node"] = c["node"]
    return out


def _dig(data, dotted: str):
    cur = data
    for part in dotted.split("."):
        if isinstance(cur, dict) and part in cur:
            cur = cur[part]
        else:
            return None
    return cur


def v_ci(c, v, ctx, now):
    if ctx.get("ci") is None:
        return _result(c, "unknown", "CI data unavailable (gh offline or not authenticated)")
    run = ctx["ci"].get(v["workflow"])
    if run is None:
        return _result(c, "unknown", f"no completed run of {v['workflow']} on {v.get('branch', 'main')} in the last 200 runs")
    ts = parse_ts(run.get("createdAt"))
    days = age_days(ts, now) if ts else None
    ev, checked = [run.get("url", "")], run.get("createdAt")
    note = "; a newer run never started on a runner" if run.get("notRun") else ""
    if run["conclusion"] != "success":
        return _result(c, "unmet", f"last run {run['conclusion']} ({days:.1f} d ago){note}", evidence=ev, checked=checked)
    if days is not None and days > v.get("maxAgeDays", 7):
        return _result(c, "stale", f"last run green but {days:.1f} d old (max {v.get('maxAgeDays', 7)}){note}",
                       evidence=ev, checked=checked)
    return _result(c, "met", f"last run green, {days:.1f} d ago{note}", evidence=ev, checked=checked)


def _matching_ids(items, where, ctx):
    ids = []
    for it in items:
        if "status" in where and it.get("status") not in where["status"]:
            continue
        if "severity" in where and it.get("severity") not in where["severity"]:
            continue
        if "type" in where and it.get("type") not in where["type"]:
            continue
        if "facet" in where and cl.facet_for_item(it, ctx["rules"], ctx["fallback"]) != where["facet"]:
            continue
        ids.append(str(it.get("id")))
    return ids


def v_ledger(c, v, ctx, now):
    if ctx.get("items") is None:
        return _result(c, "unknown", "ledger not loaded")
    ids = _matching_ids(ctx["items"], v["where"], ctx)
    n, mx, pmx = len(ids), v.get("max", 0), v.get("partialMax")
    shown = ", ".join(ids[:5]) + (" ..." if n > 5 else "")
    by_id = {str(i.get("id")): i for i in ctx["items"]}
    ev = list(dict.fromkeys(cl.item_ref(by_id[i]) for i in ids[:5]))
    if n <= mx:
        return _result(c, "met", f"{n} matching item(s) (max {mx})", evidence=ev)
    if pmx is not None and n <= pmx:
        return _result(c, "partial", f"{n} matching item(s): {shown}", evidence=ev)
    return _result(c, "unmet", f"{n} matching item(s): {shown}", evidence=ev)


def v_ledger_item(c, v, ctx, now):
    if ctx.get("items") is None:
        return _result(c, "unknown", "ledger not loaded")
    it = next((i for i in ctx["items"] if str(i.get("id")) == v["id"]), None)
    if it is None:
        return _result(c, "unknown", f"{v['id']} not found in the ledger")
    st, ev = it.get("status"), [cl.item_ref(it)]
    closed = str(it.get("closed")) if it.get("closed") else None
    if st in v["status"]:
        return _result(c, "met", f"{v['id']} is {st}", evidence=ev, checked=closed)
    if st == "PARTIAL":
        return _result(c, "partial", f"{v['id']} is PARTIAL", evidence=ev)
    return _result(c, "unmet", f"{v['id']} is {st}", evidence=ev)


def v_files(c, v, ctx, now):
    repo = ctx["repo"]
    present = [p for p in v["paths"] if (repo / p).exists()]
    missing = [p for p in v["paths"] if p not in present]
    if not missing:
        return _result(c, "met", f"all {len(present)} file(s) exist", evidence=present)
    if present:
        return _result(c, "partial", f"missing: {', '.join(missing)}", evidence=present)
    return _result(c, "unmet", f"missing: {', '.join(missing)}")


def _resolve(ctx, token_path: str) -> Path | None:
    if token_path.startswith("{repo}/"):
        return ctx["repo"] / token_path[len("{repo}/"):]
    if token_path.startswith("{build}/"):
        return None if ctx.get("build") is None else ctx["build"] / token_path[len("{build}/"):]
    return None


def v_json(c, v, ctx, now):
    path = _resolve(ctx, v["file"])
    if path is None or not path.is_file():
        return _result(c, "unknown", f"{v['file']} not found")
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        return _result(c, "unknown", f"{v['file']} unreadable: {exc}")
    x = _dig(data, v["path"])
    if x is None:
        return _result(c, "unknown", f"{v['path']} absent in {v['file']}")
    ev = [v["file"]]
    op, want = v["op"], v["value"]
    if op == "age-days<=":
        ts = parse_ts(x)
        if ts is None:
            return _result(c, "unknown", f"{v['path']}={x!r} is not a timestamp")
        d = age_days(ts, now)
        state = "met" if d <= want else "stale"
        return _result(c, state, f"{d:.1f} d old (max {want})", evidence=ev, checked=str(x))
    try:
        x = float(x)
    except (TypeError, ValueError):
        return _result(c, "unknown", f"{v['path']}={x!r} is not a number")
    ok = {">=": x >= want, "<=": x <= want, "==": x == want}[op]
    if ok:
        return _result(c, "met", f"{v['path']} = {x:g} ({op} {want:g})", evidence=ev)
    if op == ">=" and v.get("partialValue") is not None and x >= v["partialValue"]:
        return _result(c, "partial", f"{v['path']} = {x:g} (target {want:g})", evidence=ev)
    return _result(c, "unmet", f"{v['path']} = {x:g} (target {op} {want:g})", evidence=ev)


def v_packs(c, v, ctx, now):
    board = ctx.get("packs")
    if not board:
        return _result(c, "unknown", "pack status board not found (run: npdev pack workshop status-board)")
    w, n = v["where"], 0
    floor = RUNGS.index(w["rungAtLeast"]) if "rungAtLeast" in w else None
    for o in board.get("objects", []):
        if "kind" in w and o.get("kind") != w["kind"]:
            continue
        if floor is not None:
            rung = (o.get("workshop") or {}).get("rung")
            if rung not in RUNGS or RUNGS.index(rung) < floor:
                continue
        if "seedTriage" in w and (o.get("seed") or {}).get("triage") != w["seedTriage"]:
            continue
        n += 1
    checked = board.get("generatedAt")
    ev = ["{build}/pack-status/status.json"]
    if n >= v["min"]:
        return _result(c, "met", f"{n} object(s) match (min {v['min']})", evidence=ev, checked=checked)
    if v.get("partialMin") is not None and n >= v["partialMin"]:
        return _result(c, "partial", f"{n} object(s) match (min {v['min']})", evidence=ev, checked=checked)
    return _result(c, "unmet", f"{n} object(s) match (min {v['min']})", evidence=ev, checked=checked)


def v_command(c, v, ctx, now):
    if not ctx.get("runCommands", True):
        return _result(c, "unknown", "command verifiers skipped (--no-commands)")
    argv = v["argv"]
    script = ctx["repo"] / argv[1]
    if argv[0] != "python" or not argv[1].startswith("scripts/quality/") or not script.is_file():
        return _result(c, "unknown", f"refused command {' '.join(argv)}")
    try:
        proc = subprocess.run([sys.executable, str(script), *argv[2:]], cwd=ctx["repo"], capture_output=True, text=True,
                              encoding="utf-8", errors="replace", timeout=v.get("timeoutSec", 60))
    except subprocess.TimeoutExpired:
        return _result(c, "unknown", f"timed out after {v.get('timeoutSec', 60)} s")
    tail = ((proc.stdout or "") + (proc.stderr or "")).strip().splitlines()
    last = tail[-1][:200] if tail else ""
    state = "met" if proc.returncode == 0 else "unmet"
    return _result(c, state, f"exit {proc.returncode}: {last}", evidence=[argv[1]], checked=now.isoformat())


def v_gates(c, v, ctx, now):
    """Local gate results recorded by the gate runners (scripts/quality/cadence_state.py) in
    {build}/verification-cadence/verification-cadence-state.json -> runs[]: {id, tier, lastRun, result, commit, ...}."""
    state_doc = ctx.get("cadence")
    if not state_doc:
        return _result(c, "unknown", "verification-cadence-state.json not found (no gate has run on this machine)")
    runs = {r.get("id"): r for r in state_doc.get("runs", [])}
    failed, stale, missing, ok, newest = [], [], [], [], None
    for gid in v["gates"]:
        r = runs.get(gid)
        if r is None:
            missing.append(gid)
            continue
        ts = parse_ts(r.get("lastRun"))
        if ts and (newest is None or ts > newest):
            newest = ts
        if r.get("result") != "passed":
            failed.append(f"{gid} {r.get('result')} {str(r.get('lastRun'))[:10]} @{str(r.get('commit'))[:9]}")
        elif ts is None or age_days(ts, now) > v.get("maxAgeDays", 7):
            stale.append(f"{gid} {age_days(ts, now):.0f} d" if ts else gid)
        else:
            ok.append(gid)
    ev = ["{build}/verification-cadence/verification-cadence-state.json"]
    checked = newest.isoformat() if newest else None
    if failed:
        return _result(c, "unmet", "failed: " + "; ".join(failed), evidence=ev, checked=checked)
    if missing and not ok and not stale:
        return _result(c, "unknown", "never recorded: " + ", ".join(missing), evidence=ev)
    if stale or missing:
        parts = (["stale: " + ", ".join(stale)] if stale else []) + (["never recorded: " + ", ".join(missing)] if missing else [])
        return _result(c, "stale", "; ".join(parts), evidence=ev, checked=checked)
    return _result(c, "met", f"{len(ok)} gate(s) passed within {v.get('maxAgeDays', 7)} d", evidence=ev, checked=checked)


def v_manual(c, v, ctx, now):
    judged = v["judgedBy"]
    ts = parse_ts(v["date"])
    state = v["state"]
    if state in ("met", "partial") and ts and age_days(ts, now) > v.get("maxAgeDays", 30):
        return _result(c, "stale", f"judged {state} on {v['date']}, older than {v.get('maxAgeDays', 30)} d: {v['note']}",
                       judged=judged, checked=str(v["date"]))
    return _result(c, state, v["note"], judged=judged, checked=str(v["date"]))


OQ_STATE = {"met": "met", "partial": "partial", "unmet": "unmet"}  # not yes/no: YAML reads a bare yes/no as a boolean


def v_owner_question(c, v, ctx, now):
    """An owner question (ledger/dashboard/owner-questions.yml): the stored answer IS the verdict, until the owner asks
    for a re-verification (recheck: true -> stale). It never expires by age and never enters a percentage."""
    q = c["oq"]
    ans = q.get("answer")
    if not ans:
        res = _result(c, "unknown", "not answered yet: ask the AI to answer it", judged="ai")
    else:
        when = str(ans["answeredOn"]) + (f" @{str(ans['atCommit'])[:9]}" if ans.get("atCommit") else "")
        ev, checked = ans.get("evidence"), str(ans["answeredOn"])
        if q.get("recheck"):
            res = _result(c, "stale", f"re-verification requested (last answer: {ans['verdict']}, {when})", judged="ai", evidence=ev, checked=checked)
        else:
            res = _result(c, OQ_STATE[ans["verdict"]], f"{ans['summary']} ({when})", judged="ai", evidence=ev, checked=checked)
    res["ownerQuestion"] = {"askedOn": str(q.get("askedOn")), "recheck": bool(q.get("recheck")), "answer": ans, "history": q.get("history") or []}
    if c.get("titlePt"):
        res["titlePt"] = c["titlePt"]
    return res


KINDS = {
    "owner-question": v_owner_question,
    "ci-workflow": v_ci, "gate-cadence": v_gates, "ledger": v_ledger, "ledger-item": v_ledger_item, "file-exists": v_files,
    "json-metric": v_json, "pack-count": v_packs, "command": v_command, "manual": v_manual,
}


def verify(criterion: dict, ctx: dict, now: dt.datetime) -> dict:
    v = criterion["verifier"]
    fn = KINDS.get(v["kind"])
    if fn is None:
        return _result(criterion, "unknown", f"unknown verifier kind {v['kind']}")
    try:
        return fn(criterion, v, ctx, now)
    except Exception as exc:  # a broken verifier must never kill the page; it shows as unknown with the reason
        return _result(criterion, "unknown", f"verifier crashed: {type(exc).__name__}: {exc}"[:300])
