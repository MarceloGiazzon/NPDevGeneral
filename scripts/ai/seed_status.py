#!/usr/bin/env python3
"""One short digest of the seed stream: tracked jobs, the last seed-ledger verdicts and the seed-audit triage.

Replaces the `ptrack list` / `tail seed-ledger.jsonl` / `seed-audit` round trips an agent makes while a seed batch runs,
so each check costs one call and a few hundred bytes of context. Read-only: never starts, stops or writes anything
(except that `seed-audit` itself is run, which reads the saved populate files only: no app, no AI, no network).

    python scripts/ai/seed_status.py                         # jobs + last 8 ledger lines + audit of their packs
    python scripts/ai/seed_status.py vet@1.0.0 pet-hotel@1.0.0
    python scripts/ai/seed_status.py --job yhpnwv            # one job: state, age, last log line
    python scripts/ai/seed_status.py --ledger 20 --no-audit

Used by the `seed-pack` skill (.claude/skills/seed-pack/SKILL.md). Stdlib only; ASCII output.
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
CLI_DIR = REPO / "NPDevCli"

# The seed ledger's `exit` codes (NPDevCli/npdev_pack_seed.py, "exit codes of one pack").
EXIT_MEANING = {
    0: "ok",
    1: "batch had failures",
    2: "refused (no pack / no api-docs)",
    3: "plan refused",
    4: "authoring failed",
    5: "climb failed (demo installed: --climb-only)",
    6: "over the cost gate / spend watch (ask owner for --budget-tokens)",
    7: "timed out for good (resume: same account, same model)",
    8: "crashed",
    75: "workshop lock busy",
}


def _short(text, width):
    text = " ".join(str(text or "").split())
    return text if len(text) <= width else text[: width - 3] + "..."


def _age(ms):
    if not ms:
        return "?"
    minutes = (time.time() * 1000 - ms) / 60000
    return f"{minutes:.0f}m" if minutes < 120 else f"{minutes / 60:.1f}h"


def _workshop_root(override):
    if override:
        return Path(override).expanduser().resolve()
    sys.path.insert(0, str(CLI_DIR))
    import npdev_cli  # noqa: E402  (NPDevCli is not a package)
    import npdev_pack_workshop as ws  # noqa: E402

    return ws.workshop_root(npdev_cli)


def _ptrack_jobs():
    exe = shutil.which("ptrack")
    if not exe:
        return None, "ptrack not on PATH"
    try:
        out = subprocess.run([exe, "list", "--json"], capture_output=True, text=True, encoding="utf-8",
                             errors="replace", timeout=60)
        return json.loads(out.stdout or "[]"), None
    except (subprocess.SubprocessError, json.JSONDecodeError) as exc:
        return None, f"ptrack list failed: {exc}"


def _is_seed_job(job):
    cmd = " ".join(job.get("command") or [])
    return "pack workshop seed" in cmd or "seed-audit" in cmd or "seed" in (job.get("label") or "").lower()


def section_jobs(only_job, recent):
    jobs, err = _ptrack_jobs()
    print("== jobs")
    if err:
        print("  " + err)
        return
    if only_job:
        jobs = [j for j in jobs if j.get("id") == only_job]
        if not jobs:
            print(f"  no job {only_job}")
            return
    running = [j for j in jobs if j.get("state") in ("running", "stalled", "paused")]
    finished = [j for j in jobs if j not in running and _is_seed_job(j)][:recent]
    rows = jobs if only_job else running + finished
    if not rows:
        print("  none running; no recent seed job")
    for j in rows:
        state = j.get("state")
        if state == "running" and j.get("last_output_ms") and time.time() * 1000 - j["last_output_ms"] > 30 * 60000:
            state = "running, silent " + _age(j["last_output_ms"])
        code = "" if j.get("exit_code") is None else f" exit={j['exit_code']}"
        print(f"  {j.get('id')} [{state}{code}] {_age(j.get('started_ms'))} {_short(j.get('label'), 60)}")
        print(f"      last: {_short(j.get('last_line'), 150)}")
        if only_job:
            print(f"      log:  {j.get('log_path')}")


def _ledger(root):
    path = root / "seed-ledger.jsonl"
    if not path.is_file():
        return []
    rows = []
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        try:
            rows.append(json.loads(line))
        except json.JSONDecodeError:
            continue
    return rows


def section_ledger(rows, ids, count):
    print(f"== seed-ledger (last {count}{', filtered' if ids else ''})")
    if ids:
        wanted = set(ids)
        rows = [r for r in rows if f"{r.get('pack')}@{r.get('version')}" in wanted]
    rows = rows[-count:]
    if not rows:
        print("  no entries")
    for r in rows:
        code = r.get("exit")
        # `populate` is the ladder BEFORE the run; `climb_populate` / `status` are the outcome after install + climb.
        climb = r.get("climb_populate")
        climb_state = climb[0] if isinstance(climb, list) and climb else (climb or "-")
        print(f"  {r.get('at', '?')[5:16]} {r.get('pack')}@{r.get('version')} {r.get('mode', '-')} "
              f"exit={code} ({EXIT_MEANING.get(code, '?')}) status={r.get('status', '-')} populate={climb_state} "
              f"spent={r.get('tokens_spent', 0)} est={r.get('tokens', '-')}")
        if code not in (0, None) or climb_state not in ("PASS", "-"):
            print(f"      note: {_short(r.get('note'), 160)}")
        if climb_state not in ("PASS", "-") and isinstance(climb, list) and len(climb) > 1:
            print(f"      populate: {_short(climb[1], 160)}")
    return rows


def section_audit(ids):
    print("== seed-audit")
    if not ids:
        print("  nothing to audit")
        return
    cmd = [sys.executable, str(CLI_DIR / "npdev_cli.py"), "pack", "workshop", "seed-audit", "--json", *ids]
    out = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", cwd=str(REPO),
                         env={**os.environ, "PYTHONIOENCODING": "utf-8"})
    try:
        lines = json.loads(out.stdout)
    except json.JSONDecodeError:
        print("  " + _short(out.stdout or out.stderr, 300))
        return
    seen = {line.get("id") for line in lines}
    for line in lines:
        codes = ",".join(line.get("codes") or []) or "-"
        stale = "" if line.get("latestVersion", True) else " (not latest version)"
        print(f"  {line.get('triage'):5s} {line.get('id')} rows={line.get('rows')} tables={line.get('tables')} "
              f"red={line.get('red')} amber={line.get('amber')} codes={codes} run={line.get('stamp')}{stale}")
    for missing in [i for i in ids if i not in seen]:
        print(f"  ----- {missing}: no populate run to audit")
    if out.returncode not in (0, 1) and out.stderr.strip():
        print("  stderr: " + _short(out.stderr, 300))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("ids", nargs="*", help="<packId>@<version> to report on (default: the packs of the last ledger lines)")
    parser.add_argument("--job", help="one ptrack job id only (state, age, last line, log path)")
    parser.add_argument("--ledger", type=int, default=8, help="ledger lines to show (default 8)")
    parser.add_argument("--recent-jobs", type=int, default=3, help="finished seed jobs to show (default 3)")
    parser.add_argument("--no-audit", action="store_true", help="skip the seed-audit section")
    parser.add_argument("--root", help="workshop root (default: as the workshop resolves it)")
    args = parser.parse_args(argv)

    section_jobs(args.job, args.recent_jobs)
    if args.job:
        return 0
    rows = section_ledger(_ledger(_workshop_root(args.root)), args.ids, args.ledger)
    if not args.no_audit:
        ids = args.ids or list(dict.fromkeys(
            f"{r.get('pack')}@{r.get('version')}" for r in rows if r.get("exit") == 0))
        section_audit(ids)
    return 0


if __name__ == "__main__":
    sys.exit(main())
