#!/usr/bin/env python3
"""`npdev pack workshop seed` -- a pack's demo/ made by Mockuper, one pack or a whole batch (P2 of the Mockuper seeds plan, REG-370).

    npdev pack workshop seed <pack>@<version> [--plan-only | --author-only | --climb-only] [--refresh] [--fresh] [--keep-draft] [--seed N]
    npdev pack workshop seed --unseeded [--only a,b] [--limit N] [--plan-only]     every pack with concepts and no demo/
    npdev pack workshop seed --ids-file batch.json                                 a JSON list of "<pack>@<version>"
    npdev pack workshop seed --summary                                             the cost table of the ledger
    npdev pack workshop seed --unseeded --accounts all                             several accounts, each Mockuper's own user

--accounts splits the packs over NPDev users: Mockuper runs each as its own user (MOCKUPER_USER, npdev_seed_accounts), with that user's
OWN provider keys. A limit is always one USER on one MODEL (each model's RPD/TPD in providers.yaml, counted by Mockuper per user): there is
no cap per account or per machine. Before a pack spends, `mockuper users quota --json` says what that user's usable models have left today.
Keys are NEVER rotated (owner rule 2026-12-08): the packs are divided over the accounts BEFORE anything runs, a pack that failed or whose
account has no day left stays with that account (it waits), and only `--assign PACK@VERSION=USER --assign-why "reason"` moves one.

It replaces the four scripts that lived outside the repo (author_demo, demo_pack, demo_batch, plan_sweep). Per pack:

  1. ladder   `workshop test <spec> --populate` under the ONE machine-wide workshop lock: boots the app and saves its /v3/api-docs
              (skipped when the api-docs are already saved; --fresh and --refresh retake them, and stop if the ladder makes no new ones)
  2. draft    mockuper.yaml + identities.json from pack.json, the probes and the api-docs (npdev_pack_demo_draft), made again every time
              from the current drafter (--keep-draft keeps the work folder's); a hand-made <root>/seed-overrides/<pack>.json is applied
              on top. A --refresh starts from the demo's own yaml, identities and answers instead
  3. plan     `mockuper plan`: structural errors and the token estimate (it may call the AI classifier once: ~1500 tokens at most, counted).
              THE COST GATE: an estimate over --budget-tokens, or one that does not fit in what the user's usable models have left
              today (`mockuper users quota`: per user AND model), stops the pack here, before the AI run
  4. author   `mockuper run` (a dry run: nothing is sent to any app) with the AI, then `cache export`, the e-mail scrub and the ASCII
              providers template. A timeout resumes from the cache (up to 3 attempts)
  5. install  <pack>/demo/ (refused when it exists) or, with --refresh, only a new demo/cache/
  6. climb    the ladder again with --populate and --screens: the pack must reach `populated` (`browsed` with screens); --climb-only
              does just this for a pack that already has a demo/

Everything lands in <root>/seed-ledger.jsonl, one JSON line per attempt (tokens estimated and spent, rows, status, seconds), so a batch
is resumable and the cost table is read from data. `tokens_spent` is measured from the answers that are new in the pack's cache, so a
run that timed out or failed still counts against the day. A batch never dies on one pack: a crash is a ledgered verdict (exit 8).
Work folders: <root>/seed-work/<pack>/.

Mockuper is a separate project and only ever started as a process: its command is $NPDEV_MOCKUPER_CMD (else `mockuper` on PATH); its
project folder (providers.yaml, .env, the quota ledger in .mockuper/) is $NPDEV_MOCKUPER_HOME, else the folder above the command's
`.venv`. This module never passes --apply and never rolls back: the only place rows are sent to an app is the workshop's own throwaway
app inside the `populate` rung. Stdlib only; English/ASCII only; no drive letter anywhere.
"""

from __future__ import annotations

import argparse
import collections
import contextlib
import glob
import json
import os
import re
import shutil
import subprocess
import sys
import time
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

import npdev_pack_populate as pop
import npdev_pack_workshop as ws

LEDGER_FILE = "seed-ledger.jsonl"
WORK_DIR = "seed-work"
OVERRIDES_DIR = "seed-overrides"
LOCK_FILE = ".workshop.lock"
LEGACY_LOCK = Path("authoring") / LOCK_FILE          # the outside-the-repo scripts' lock: held too while they still exist
TEMPLATE = Path(__file__).resolve().parent / "pack-seed-providers.template.yaml"
ENV_HOME = "NPDEV_MOCKUPER_HOME"
BUDGET_TOKENS = 21600          # one pack (owner D4 2026-12-04: 12000; 2026-12-13: +20%, then 21600 after the gate analysis: most
                               # of the 36 packs the old gate stopped were approved and rerun anyway)
APP_BUDGET_TOKENS = 36000      # one meta-pack's L1 part (seed plan 2026-12-07: 30000; owner 2026-12-13: +20% across the board)
LADDER_LIMIT, PLAN_LIMIT, AUTHOR_LIMIT, CLIMB_LIMIT, EXPORT_LIMIT = 700, 240, 280, 600, 60
# Owner decision 2026-12-16: a META-pack ladder (a sample app or a solution) may run 1800 s. Its consumer now has up to 900 s to generate,
# build and start (npdev_pack_workshop.BOOT_BUDGET_META_SECONDS) and the populate replay up to 600 s; app-small-business-erp stopped at
# TIMEOUT after 742 s under the single-pack 700 s limit. A single pack keeps LADDER_LIMIT / CLIMB_LIMIT + 120.
LADDER_LIMIT_META = 1800
AUTHOR_ATTEMPTS = 3
MAX_SCRUB_ROUNDS = 3   # extra runs after an e-mail scrub changed answers that later prompts quote (their cache keys moved)
LOCK_WAIT = 540
# exit codes of one pack (the ledger's `exit`): 0 ok, 2 refused (no pack / no api-docs), 3 plan refused, 4 authoring failed,
# 5 the climb failed, 6 over the cost gate (the plan's estimate) or stopped by the spend watch (the real spend), 7 timed out for good, 8 crashed, 75 the workshop lock stayed busy
ESTIMATE = re.compile(r"Estimativa:\s*(\d+)\s*chamada\(s\)\s*LLM,\s*~(\d+)\s*tokens(?:,\s*([\d.,]+)\s*min)?")   # "tempo desconhecido" when the provider has no tpm
TABLE = re.compile(r"^(\S+): ~(\d+) linha\(s\)(?: \([^)]*\))?; (\d+) chamada\(s\)")   # a child table says "(1-3 por <parent>)" before the `;`
COLUMN = re.compile(r"^\s+(\S+)\s+(llm_pool|llm_rows)\s+\[(\w+)\]\s*(.*)$")
AI_LINE = re.compile(r"IA:\s*(\d+)\s*chamada\(s\),\s*(\d+)\s*tokens,\s*(\d+)\s*do cache")
ROWS_LINE = re.compile(r"^linhas:\s*(.*)$", re.M)
RUN_LINE = re.compile(r"(\.mockuper[\\/]runs[\\/][^\\/\s\"']+)")   # the run FOLDER, not the file inside it
STATUS = re.compile(r"^\S+@\S+: (\w+)", re.M)
STEP = re.compile(r"^\s+(PASS|FAIL|SKIPPED)\s+(\S+)\s+([\d.]+)s\s+(.*)$", re.M)
CLIMBED = ("POPULATED", "BROWSED")


class SeedRefused(Exception):
    """A refusal with a sentence the author can act on (no such pack, no Mockuper, nothing to refresh...)."""


# ---- pure parts (tested without Mockuper, an app or a clock) ----------------------------------------------------------

def version_key(version: str) -> list:
    return [int(x) if x.isdigit() else x for x in re.split(r"[.\-]", version)]


def parse_plan(text: str) -> dict:
    """The estimate and the columns the plan sends to the AI, from `mockuper plan`'s text."""
    out = {"calls": None, "tokens": None, "minutes": None, "ai_columns": [], "tables": 0}
    table = None
    for line in text.splitlines():
        m = ESTIMATE.search(line)
        if m:
            out.update(calls=int(m.group(1)), tokens=int(m.group(2)), minutes=float(m.group(3).replace(",", ".")) if m.group(3) else None)
        t = TABLE.match(line)
        if t:
            table = t.group(1)
            out["tables"] += 1
            continue
        c = COLUMN.match(line)
        if c and table:
            out["ai_columns"].append([table, c.group(1), c.group(2), c.group(3), c.group(4).strip()])
    return out


def parse_ai_line(text: str) -> tuple[int, int, int]:
    """(AI calls, tokens, calls answered by the cache) from the `IA:` line of a Mockuper run; zeros when there is none."""
    found = AI_LINE.findall(text)
    return tuple(int(x) for x in found[-1]) if found else (0, 0, 0)


def parse_rows(text: str) -> dict[str, int]:
    """{table: rows} from the `linhas:` line of a Mockuper run."""
    m = ROWS_LINE.search(text)
    rows = {}
    for part in (m.group(1).split(",") if m else []):
        name, _, count = part.strip().partition("=")
        if count.isdigit():
            rows[name] = int(count)
    return rows


def parse_ladder(out: str) -> tuple[str, dict]:
    """(status, {step: (result, detail)}) from `workshop test` output."""
    return (STATUS.findall(out) or ["?"])[-1], {name: (res, detail) for res, name, _, detail in STEP.findall(out)}


def gate(estimate: int | None, per_pack: int, room: dict | None, calls: int = 0) -> str | None:
    """Why this pack may not spend tokens now, or None. An unknown estimate is not a pass: the plan always prints one.
    `room` is `mockuper users quota --json` of the user who pays (the limit is per user AND model; None = it could not be read,
    which is not a pass either). Its totals are None when a usable model declares no such limit: then only the models decide."""
    if estimate is None:
        return "the plan gave no token estimate"
    if estimate == 0:
        return None   # nothing for the AI to do (every column is local): a user with no model left does not stop a pack that spends none
    if estimate > per_pack:
        return f"the estimate is {estimate} tokens, over the {per_pack} a pack may spend"
    return room_short(room, estimate, calls)


def room_short(room: dict | None, tokens: int = 1, calls: int = 1) -> str | None:
    """Why the user's models cannot take `tokens`/`calls` more today, or None."""
    if room is None:
        return "could not read the user's quota from Mockuper (`mockuper users quota --json`)"
    user, totals = room.get("user", "?"), room.get("totals") or {}
    if not totals.get("usable_models"):
        return f"user {user} has no model left today (each is spent, without the user's key, or paid and off); it resets at 00:00 UTC"
    left_tokens, left_calls = totals.get("left_tokens"), totals.get("left_requests")
    if left_tokens is not None and tokens > left_tokens:
        return f"user {user}'s usable models have {left_tokens} tokens left today and this pack needs ~{tokens}"
    if left_calls is not None and calls > left_calls:
        return f"user {user}'s usable models have {left_calls} requests left today and this pack needs ~{calls}"
    return None


def day_spent(records: list[dict], day: str, account: str | None = None) -> int:
    """Tokens one account's seeds spent on a UTC day, for the messages only (no limit is per account: see gate). A record without an
    `account` belongs to the master."""
    return sum(int(r.get("tokens_spent") or 0) for r in records
               if str(r.get("at", ""))[:10] == day and (r.get("account") or None) == (account or None))


def spec_of(rec: dict) -> str:
    return f"{rec['pack']}@{rec['version']}"


def newest_by_spec(records: list[dict]) -> dict[str, dict]:
    return {spec_of(r): r for r in records}   # the newest line of a pack wins


def history_by_spec(records: list[dict]) -> dict[str, list[dict]]:
    out: dict[str, list[dict]] = {}
    for r in records:
        out.setdefault(spec_of(r), []).append(r)
    return out


def plan_view(records: list[dict]) -> dict[str, dict]:
    """One line per pack for the cost table: its newest line that ran a plan, else its newest line (so a later failed attempt
    never hides a plan that worked, and a refused re-run never makes a seeded pack look unseeded)."""
    out: dict[str, dict] = {}
    for r in records:
        if spec_of(r) not in out or r.get("plan_exit") is not None or out[spec_of(r)].get("plan_exit") is None:
            out[spec_of(r)] = r
    return out


# which ledger modes finish which kind of run (a kind is the mode of a run, except --author-only, which is its own kind: it installs
# nothing, so it must never stand in for a seed)
DONE_BY = {"author": ("author", "seed"), "seed": ("seed",), "refresh": ("refresh",), "climb": ("seed", "refresh", "climb")}


def finished(history: list[dict], kind: str) -> bool:
    """Is this pack done for `kind`, given ALL its ledger lines? A plan counts once any plan ran; the others once a line of a mode that
    finishes them exited 0. Looking at every line, not just the newest, keeps a refused re-run from undoing a finished pack."""
    if kind == "plan":
        return any(r.get("plan_exit") is not None for r in history)
    return any(r.get("exit") == 0 and r.get("mode") in DONE_BY.get(kind, ()) for r in history)


OVERRIDE_KEYS = {"why", "columns", "per_parent", "rows", "unique", "unique_drop", "as", "as_parent", "demand", "scope_depth"}
CREATOR_SPEC = re.compile(r"(?<![\w])(?:as_parent: [^,}\s]+|as: \{[^}]*\})")           # the creator spec inside a ONE-LINE entry
CREATOR_LINE = re.compile(r"^(        )(?:as_parent: \S+|as: \{[^}]*\})(?:\s*#.*)?$")   # the creator spec as a line of a BLOCK entry
AUTHOR_MARK = "   # author override"


def _output_entry(lines: list[str], table: str) -> tuple[int, int]:
    """[start, end) of `table`'s entry under output.api.tables. The drafter writes it as ONE line (`      <table>: {path: .., as: {..}}`)
    or, for a table with a lifecycle, as a BLOCK (`      <table>:` then `        path:` / `        as:` / `        body:` ..., the block
    runs until a line that is not indented by 8). The generation rules' own `tables:` (column 0) is never searched."""
    out = next((i for i, l in enumerate(lines) if l == "output:"), None)
    head = None if out is None else next((i for i in range(out + 1, len(lines)) if lines[i] == "    tables:"), None)
    if head is None:
        raise SeedRefused("the draft has no output.api.tables block: an `as` / `as_parent` override has nothing to change")
    for i in range(head + 1, len(lines)):
        line = lines[i]
        if line.strip() and not line.startswith("      "):          # the next key of `output:` (or the end of it)
            break
        if line.startswith(f"      {table}: {{"):
            return i, i + 1
        if line.rstrip() == f"      {table}:":
            end = next((j for j in range(i + 1, len(lines)) if lines[j].strip() and not lines[j].startswith("        ")), len(lines))
            return i, end
    raise SeedRefused(f"the override names {table}, which the draft has no output.api.tables entry for")


def _set_creator(lines: list[str], table: str, spec: str) -> None:
    """Replace the entry's creator (`as: {..}` or `as_parent: X`, whichever the draft wrote) by `spec`, in either layout."""
    start, end = _output_entry(lines, table)
    if end == start + 1:
        base = re.sub(r"\s+# author override$", "", lines[start])            # applying twice must not stack the marker
        if not CREATOR_SPEC.search(base):
            raise SeedRefused(f"{table}: the draft wrote neither `as` nor `as_parent` for this table, so there is nothing to override")
        lines[start] = CREATOR_SPEC.sub(lambda _m: spec, base, count=1) + AUTHOR_MARK
        return
    for i in range(start + 1, end):
        m = CREATOR_LINE.match(lines[i])
        if m:
            lines[i] = m.group(1) + spec + AUTHOR_MARK
            return
        if lines[i].rstrip() == "        as:":         # the map written as nested lines (`          admin: 10`), which the drafter does next to an `omit:` list
            stop = next((j for j in range(i + 1, end) if lines[j].strip() and not lines[j].startswith("          ")), end)
            lines[i:stop] = ["        " + spec + AUTHOR_MARK]
            return
    raise SeedRefused(f"{table}: the draft wrote neither `as` nor `as_parent` in this table's block, so there is nothing to override")


def _entry_tail(lines: list[str], at: int, indent: int) -> int:
    """How many lines after `lines[at]` still belong to the same YAML entry: a key written in block style keeps its value on the lines
    below it, deeper than the key or a `- ` item at the key's own indent. Replacing only the key line leaves them as orphans, and the
    file is no longer YAML (barbershop-sol, a `percent:` with its `values:` list)."""
    pad = " " * indent
    n = 0
    while at + 1 + n < len(lines):
        line = lines[at + 1 + n]
        if not line.strip() or not (line.startswith(pad + " ") or line.startswith(pad + "- ")):
            break
        n += 1
    return n


def _set_per_parent(lines: list[str], table: str, spec) -> None:
    """{"<child table>": {"<parent table>": {"min": a, "max": b}}}: the child has between a and b rows per row of the parent. It replaces the
    draft's `per_parent:` (or `rows:`) line of the table, because Mockuper takes one of the two. With the config's `parent_where` on the
    reference column, only the parent rows that pass it receive children (one decision for each DECIDED request)."""
    ok = isinstance(spec, dict) and len(spec) == 1 and isinstance(next(iter(spec.values())), dict)
    by = None
    if ok:
        (parent, bounds), = spec.items()
        low, high = bounds.get("min"), bounds.get("max")
        by = bounds.get("by")
        ok = (set(bounds) <= {"min", "max", "by"} and {"min", "max"} <= set(bounds)
              and all(isinstance(v, int) and not isinstance(v, bool) for v in (low, high)) and 0 <= low <= high
              and ("by" not in bounds or _per_parent_by_ok(by)))
    if not ok:
        raise SeedRefused(f"override 'per_parent' for {table} must be {{<parent table>: {{min: a, max: b}}}} with whole numbers, 0 <= a <= b "
                          f"(and optionally `by: {{column: <parent column>, map: {{<value>: {{min: a, max: b}}}}}}`)")
    if not any(l == f"  {parent}:" for l in lines):
        raise SeedRefused(f"the override's per_parent parent {parent} is not a table of the draft")
    tail = "" if by is None else f", by: {json.dumps(by, ensure_ascii=False)}"
    _put_size_line(lines, table, f"    per_parent: {{{parent}: {{min: {low}, max: {high}{tail}}}}}{AUTHOR_MARK}")


def _per_parent_by_ok(by) -> bool:
    """`by` = {"column": "<a column of the parent>", "map": {"<its value>": {"min": a, "max": b}, ..}}: how many children a parent gets,
    keyed by one of its own columns (a parent whose value has no entry keeps the plain min/max)."""
    if not (isinstance(by, dict) and set(by) == {"column", "map"} and isinstance(by["column"], str) and by["column"]):
        return False
    rules = by["map"]
    return (isinstance(rules, dict) and bool(rules) and all(
        isinstance(k, str) and k and isinstance(v, dict) and set(v) == {"min", "max"}
        and all(isinstance(n, int) and not isinstance(n, bool) for n in v.values()) and 0 <= v["min"] <= v["max"]
        for k, v in rules.items()))


def _set_scope_depth(lines: list[str], table: str, depth) -> None:
    """{"<table>": 2}: how many foreign-key hops Mockuper walks up to find the ancestor two foreign keys of a row must share (1 = today's rule,
    2 = a lesson that belongs to the module of the course the enrolment is in). Written right under the table's name."""
    if isinstance(depth, bool) or depth not in (1, 2):
        raise SeedRefused(f"override 'scope_depth' for {table} must be 1 or 2 (got {depth!r})")
    head, end = _table_span(lines, table)
    new = f"    scope_depth: {depth}{AUTHOR_MARK}"
    at = next((i for i in range(head + 1, end) if lines[i].startswith("    scope_depth:")), None)
    if at is None:
        lines.insert(head + 1, new)
    else:
        lines[at] = new


def _table_span(lines: list[str], table: str) -> tuple[int, int]:
    """[head, end) of `table`'s entry under the draft's `tables:` (head is its `  <table>:` line, end the first line not indented by 4)."""
    head = next((i for i, l in enumerate(lines) if l == f"  {table}:"), None)
    if head is None:
        raise SeedRefused(f"the override names {table}, which the draft does not have")
    end = next((i for i in range(head + 1, len(lines)) if lines[i] and not lines[i].startswith("    ")), len(lines))
    return head, end


def _put_size_line(lines: list[str], table: str, new: str) -> None:
    """Replace the table's `rows:` / `per_parent:` line (Mockuper takes one of the two, and a block-style per_parent loses its nested lines
    too), or put `new` right under the table's name when the draft wrote neither."""
    head, end = _table_span(lines, table)
    at = next((i for i in range(head + 1, end) if lines[i].startswith(("    per_parent:", "    rows:"))), None)
    if at is None:
        lines.insert(head + 1, new)
    else:
        lines[at:at + 1 + _entry_tail(lines, at, 4)] = [new]


def _set_rows(lines: list[str], table: str, count) -> None:
    """{"<table>": N}: the table has N rows. It replaces the draft's `rows:` (or `per_parent:`) line, because Mockuper takes one of the two.
    This is how a ROOT table (no parent to count against: a contact, a payment method, a room) gets more than the drafter's one row."""
    if isinstance(count, bool) or not isinstance(count, int) or count < 1:
        raise SeedRefused(f"override 'rows' for {table} must be a whole number >= 1 (got {count!r})")
    _put_size_line(lines, table, f"    rows: {count}{AUTHOR_MARK}")


UNIQUE_LINE = re.compile(r"^    unique: (\[.*\])\s*(?:#.*)?$")      # the drafter writes the list on ONE line, as JSON
BLOCK_UNIQUE_ITEM = re.compile(r"^    - ([A-Za-z_][A-Za-z0-9_]*)\s*(?:#.*)?$")   # one plain name of a block-style `unique:`


def _read_unique(lines: list[str], table: str) -> tuple[int, int, int | None, list, int | None]:
    """(head, end, line of `unique:` or None, its groups, last line of it): the table's `unique:` as the drafter wrote it (one-line JSON list, or a
    block list of plain names)."""
    head, end = _table_span(lines, table)
    at = next((i for i in range(head + 1, end) if lines[i].startswith("    unique:")), None)
    groups: list = []
    block_end = at
    if at is not None:
        m = UNIQUE_LINE.match(lines[at])
        try:
            groups = json.loads(m.group(1)) if m else None
        except ValueError:
            groups = None
        if groups is None and lines[at].rstrip() == "    unique:":   # a block list of plain names ("    - code"), as a re-dumped draft has it
            names, i = [], at + 1
            while i < end and (item := BLOCK_UNIQUE_ITEM.match(lines[i])):
                names.append(item.group(1))
                i += 1
            if names:
                groups, block_end = names, i - 1
        if not isinstance(groups, list):
            raise SeedRefused(f"{table}: the draft's `unique:` is not a one-line JSON list, so there is nothing safe to add to")
    return head, end, at, groups, block_end


def _drop_unique(lines: list[str], table: str, spec) -> None:
    """{"<table>": ["kind"]}: take these PLAIN columns out of the table's `unique:`. For a column the member's own small demo locked (three
    payment methods, one of each kind) that the app part now repeats on purpose (16 methods, six of them cards). A column the server holds
    UNIQUE stays enforced anyway: the draft's `unique_extensions: [x-npdev-unique]` makes Mockuper read it from the api-docs. A name that is
    not a plain entry of the list raises, so a typo (or a draft that no longer has the lock) is never silent."""
    if not (isinstance(spec, list) and spec and all(isinstance(c, str) and c for c in spec)):
        raise SeedRefused(f"override 'unique_drop' for {table} must be a non-empty list of column names (got {spec!r})")
    head, end, at, groups, block_end = _read_unique(lines, table)
    missing = [c for c in spec if c not in groups]
    if at is None or missing:
        raise SeedRefused(f"override 'unique_drop' for {table}: {missing or spec} is not a plain entry of the draft's `unique:` ({groups})")
    kept = [g for g in groups if g not in spec]
    lines[at:block_end + 1] = [f"    unique: {json.dumps(kept, ensure_ascii=False)}{AUTHOR_MARK}"] if kept else []


def _set_unique(lines: list[str], table: str, spec) -> None:
    """{"<table>": ["name", ["a", "b"]]}: ADD these UNIQUE constraints to the table (a string is one column, a list is one group that must be
    unique together). The draft's own `unique:` (the pack's unique fields: the code, the sku) stays, so an override can never lift one, and
    asking for one that is already there changes nothing. Mockuper keeps a unique AI column distinct by asking again and a local one by drawing
    again, so a name no longer repeats."""
    groups_ok = isinstance(spec, list) and bool(spec) and all(
        (isinstance(g, str) and g) or (isinstance(g, list) and g and all(isinstance(c, str) and c for c in g)) for g in spec)
    if not groups_ok:
        raise SeedRefused(f"override 'unique' for {table} must be a non-empty list of column names or of lists of column names (got {spec!r})")
    head, end, at, groups, block_end = _read_unique(lines, table)

    def key(group):
        return frozenset([group]) if isinstance(group, str) else frozenset(group)

    have = {key(g) for g in groups}
    added = [g for g in spec if key(g) not in have]
    if not added:
        return
    new = f"    unique: {json.dumps(groups + added, ensure_ascii=False)}{AUTHOR_MARK}"
    if at is not None:
        lines[at:block_end + 1] = [new]
        return
    size = next((i for i in range(head + 1, end) if lines[i].startswith(("    per_parent:", "    rows:"))), None)
    lines.insert(head + 1 if size is None else size + 1 + _entry_tail(lines, size, 4), new)


def apply_overrides(yaml_text: str, overrides: dict) -> str:
    """Put the author's hand-made rules into the drafted mockuper.yaml:
      {"columns":   {"<table>": {"<column>": "<flow value>"}}}   a column rule (a column the draft wrote is replaced; a table with no
                                                                  `columns:` block gets one)
      {"per_parent": {"<table>": {"<parent>": {"min": a, "max": b}}}}  how many rows each parent row gets (replaces the draft's
                                                                  `per_parent` or `rows`)
                                                                  Optionally {"min": a, "max": b, "by": {"column": "<parent column>",
                                                                  "map": {"<value>": {"min": a, "max": b}}}}: counts keyed by a parent column
      {"scope_depth": {"<table>": 1|2}}                            2 = the sibling scope of two foreign keys goes up two hops (a lesson of the
                                                                  course the enrolment is in); needs Mockuper with `scope_depth`
      {"rows":      {"<table>": N}}                              the table has N rows (replaces the draft's `rows` or `per_parent`; this is how a
                                                                  root table gets more than the drafter's one row). Not together with `per_parent`
                                                                  for the same table
      {"unique":    {"<table>": ["col", ["a", "b"]]}}           ADD UNIQUE constraints (a name, or a group unique together) to the draft's
                                                                  `unique:`, which stays; asking twice changes nothing
      {"unique_drop": {"<table>": ["col"]}}                        take a plain column out of the draft's `unique:` (a lock the member's small demo
                                                                  put there; the server's own UNIQUE columns stay enforced by Mockuper)
      {"as":        {"<table>": {"<identity>": <rows>}}}          WHO creates the rows (replaces the draft's `as` or `as_parent`)
      {"as_parent": {"<table>": "<parent table>"}}                every row is created by the identity that created the parent row it
                                                                  points to (replaces the draft's `as` or `as_parent`)
    `as` / `as_parent` work on a one-line entry AND on a block entry (a table with a lifecycle has `body:`). Anything that cannot be placed
    raises: an unknown key, an unknown table, both `as` and `as_parent` for one table, a parent table that is not in the draft. The line
    ending of the input (LF or CRLF) is kept."""
    unknown = sorted(set(overrides) - OVERRIDE_KEYS)
    if unknown:
        raise SeedRefused(f"unknown override key(s) {unknown}: understood are {sorted(OVERRIDE_KEYS - {'why'})} (anything else would be dropped silently)")
    both = sorted(set(overrides.get("as") or {}) & set(overrides.get("as_parent") or {}))
    if both:
        raise SeedRefused(f"the override gives both `as` and `as_parent` for {both}: pick one")
    newline = "\r\n" if "\r\n" in yaml_text else "\n"
    lines = yaml_text.replace("\r\n", "\n").split("\n")
    for table, cols in (overrides.get("columns") or {}).items():
        head = next((i for i, l in enumerate(lines) if l == f"  {table}:"), None)
        if head is None:
            raise SeedRefused(f"the override names {table}, which the draft does not have")
        end = next((i for i in range(head + 1, len(lines)) if lines[i] and not lines[i].startswith("    ")), len(lines))
        block = lines[head + 1:end]
        if "    columns:" not in block:
            block.append("    columns:")
        at = block.index("    columns:")
        for col, value in cols.items():
            new = f"      {col}: {value}   # author override"
            hit = next((i for i in range(at + 1, len(block)) if block[i].startswith(f"      {col}:")), None)
            if hit is None:
                block.insert(at + 1, new)
            else:
                block[hit:hit + 1 + _entry_tail(block, hit, 6)] = [new]     # a column the draft wrote in block style loses its nested lines too
        lines[head + 1:end] = block
    clash = sorted(set(overrides.get("rows") or {}) & set(overrides.get("per_parent") or {}))
    if clash:
        raise SeedRefused(f"the override gives both `rows` and `per_parent` for {clash}: Mockuper takes one of the two, pick one")
    for table, spec in (overrides.get("per_parent") or {}).items():
        _set_per_parent(lines, table, spec)
    for table, count in (overrides.get("rows") or {}).items():
        _set_rows(lines, table, count)
    for table, spec in (overrides.get("unique_drop") or {}).items():
        _drop_unique(lines, table, spec)
    for table, spec in (overrides.get("unique") or {}).items():
        _set_unique(lines, table, spec)
    for table, depth in (overrides.get("scope_depth") or {}).items():
        _set_scope_depth(lines, table, depth)
    for table, who in (overrides.get("as") or {}).items():
        if not isinstance(who, dict) or not who:
            raise SeedRefused(f"override 'as' for {table} must be a non-empty {{identity: rows}} object")
        _set_creator(lines, table, "as: {" + ", ".join(f"{k}: {v}" for k, v in who.items()) + "}")
    for table, parent in (overrides.get("as_parent") or {}).items():
        _output_entry(lines, parent)       # the parent must be a table of this demo, or Mockuper fails at plan time
        _set_creator(lines, table, f"as_parent: {parent}")
    extra = str(overrides.get("demand") or "").strip()
    if extra:
        at = next((i for i, l in enumerate(lines) if l.startswith('demand: "') and l.rstrip().endswith('"')), None)
        if at is None:
            raise SeedRefused("the override has a `demand` sentence, but the draft has no one-line `demand: \"...\"` to add it to")
        piece = json.dumps(extra, ensure_ascii=True)[1:-1]
        if piece not in lines[at]:         # applying the same override twice adds the sentence once
            lines[at] = lines[at].rstrip()[:-1] + " " + piece + '"'
    return newline.join(lines)


def scrub_emails(text: str, allowed: re.Pattern) -> tuple[str, int]:
    """Every e-mail the AI invented gets the same local part at example.com (the public-site scrub accepts only reserved domains).
    The cache key is the hash of the PROMPT, so editing an answer's text keeps the entry valid."""
    count = 0

    def fix(m):
        nonlocal count
        if allowed.search(m.group(2)):
            return m.group(0)
        count += 1
        return f"{m.group(1)}@example.com"
    return re.sub(r"([A-Za-z0-9._%+-]+)@([A-Za-z0-9.-]+\.[A-Za-z]{2,})", fix, text), count


def read_ledger(path: Path) -> list[dict]:
    """Every readable line of the ledger, oldest first. A truncated line (a process killed mid-write) is skipped, never fatal: the gate,
    the batch and --summary all read this."""
    if not path.is_file():
        return []
    records = []
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        try:
            rec = json.loads(line)
        except ValueError:
            continue
        if isinstance(rec, dict) and "pack" in rec and "version" in rec:
            records.append(rec)
    return records


def cache_tokens(folder: Path) -> dict[str, int]:
    """{answer file: tokens} of a Mockuper cache folder: prompt + completion of the call that made each answer. This is the measure of
    what a run SPENT, whatever happened to it (a timeout or a failure prints no `IA:` line, but its answers are already in the cache)."""
    out: dict[str, int] = {}
    for path in (sorted(folder.glob("*.json")) if folder.is_dir() else []):
        try:
            usage = json.loads(path.read_text(encoding="utf-8")).get("usage")
        except (OSError, ValueError, AttributeError):
            continue
        if isinstance(usage, dict):
            out[path.name] = int(usage.get("prompt_tokens") or 0) + int(usage.get("completion_tokens") or 0)
    return out


class SpendMeter:
    """The tokens of the answers that are NEW in a cache folder since `before` (cache_tokens' measure), read incrementally: a file is
    opened once, when it first shows up, so the spend watch can look every few seconds at a cache of thousands of answers."""

    def __init__(self, folder: Path, before: set[str]):
        self.folder, self.seen, self.spent = folder, set(before), 0

    def __call__(self) -> int:
        if self.folder.is_dir():
            for path in self.folder.glob("*.json"):
                if path.name in self.seen:
                    continue
                try:
                    usage = json.loads(path.read_text(encoding="utf-8")).get("usage")
                except (OSError, ValueError, AttributeError):
                    continue        # a file being written: read again at the next look
                self.seen.add(path.name)
                if isinstance(usage, dict):
                    self.spent += int(usage.get("prompt_tokens") or 0) + int(usage.get("completion_tokens") or 0)
        return self.spent


def read_batch_file(path: Path) -> list[str]:
    doc = json.loads(path.read_text(encoding="utf-8"))
    specs = doc.get("packs") if isinstance(doc, dict) else doc
    if not isinstance(specs, list) or not all(isinstance(s, str) and re.fullmatch(r"[a-z][a-z0-9-]*@\d+\.\d+\.\d+", s) for s in specs):
        raise SeedRefused(f"{path.name} must be a JSON list of \"<pack>@<version>\" (or {{\"packs\": [...]}})")
    return specs


def summary_lines(records: list[dict], per_pack: int = BUDGET_TOKENS) -> list[str]:
    recs = list(plan_view(records).values())
    planned = [r for r in recs if r.get("plan_exit") == 0 and r.get("tokens") is not None]
    lines = [f"packs recorded {len(recs)}; planned ok {len(planned)}; plan refused "
             f"{sum(1 for r in recs if r.get('plan_exit') not in (None, 0))}; no plan at all (no api-docs, or it crashed) "
             f"{sum(1 for r in recs if r.get('plan_exit') is None)}"]
    if planned:
        tokens = sorted(r["tokens"] for r in planned)
        lines.append(f"estimated tokens: total {sum(tokens)}, mean {sum(tokens) // len(tokens)}, median {tokens[len(tokens) // 2]}, max {tokens[-1]}")
        over = [r for r in planned if r["tokens"] > per_pack]
        lines.append(f"over the {per_pack} per-pack gate: {len(over)} ({', '.join(r['pack'] for r in over[:12])})")
        by_cat: dict[str, int] = collections.defaultdict(int)
        cols, why = collections.Counter(), collections.Counter()
        for r in planned:
            by_cat[r.get("category", "?")] += r["tokens"]
            for _table, col, strategy, source, _ in r.get("ai_columns", []):
                cols[col] += 1
                why[(strategy, source)] += 1
        lines.append(f"by category: {dict(sorted(by_cat.items()))}")
        lines.append(f"AI columns, most frequent: {cols.most_common(25)}")
        lines.append(f"strategy/source: {why.most_common(8)}")
    seeded = [spec for spec, history in history_by_spec(records).items() if finished(history, "seed") or finished(history, "refresh")]
    spent = sum(int(r.get("tokens_spent") or 0) for r in records)   # every attempt counts, the failed ones spent tokens too
    if seeded or spent:
        lines.append(f"seeded ok {len(seeded)}; tokens spent in all attempts {spent}")
    refused = [r for r in recs if r.get("plan_exit") not in (None, 0)]
    if refused:
        kinds = collections.Counter(re.sub(r"[\w.-]+__\w+|\d+", "#", r.get("note", ""))[:90] for r in refused)
        lines.append(f"refusal kinds: {kinds.most_common(10)}")
    return lines


# ---- the workshop's files ---------------------------------------------------------------------------------------------

def find_pack(root: Path, pack: str, version: str) -> Path:
    found = glob.glob(str(root / "packs" / "*" / pack / version))
    if not found:
        raise SeedRefused(f"pack {pack}@{version} is not in the workshop")
    return Path(found[0])


def saved_docs(root: Path, spec: str) -> list[Path]:
    """The api-docs the workshop ladder saved for this pack, oldest first."""
    return [Path(p) for p in sorted(glob.glob(str(root / "runs" / spec / "*" / "populate" / "api-docs.json")))]


def unseeded_packs(root: Path, unreadable: list[str] | None = None) -> list[dict]:
    """The newest version of every workshop pack that has concepts and no demo/, ordered by category then id. A pack.json that cannot be
    read is left out and named in `unreadable` (one bad file must not hide the other 136)."""
    by_id: dict[str, list] = {}
    for pj in glob.glob(str(root / "packs" / "*" / "*" / "*" / "pack.json")):
        folder = Path(pj).parent
        by_id.setdefault(folder.parent.name, []).append((folder.name, folder, folder.parent.parent.name))
    found = []
    for pack_id, versions in by_id.items():
        versions.sort(key=lambda v: version_key(v[0]))
        version, folder, category = versions[-1]
        try:
            doc = json.loads((folder / "pack.json").read_text(encoding="utf-8"))
        except (OSError, ValueError):
            if unreadable is not None:
                unreadable.append(f"{pack_id}@{version}")
            continue
        if isinstance(doc, dict) and doc.get("concepts") and not (folder / "demo").is_dir():
            found.append({"pack": pack_id, "version": version, "category": category, "concepts": len(doc["concepts"])})
    return sorted(found, key=lambda p: (p["category"], p["pack"]))


@contextlib.contextmanager
def workshop_lock(root: Path, wait: int = LOCK_WAIT):
    """The ONE machine-wide lock: every ladder boots a generated app (ports, Gradle, RAM), two at once give false failures. The OS
    releases it when the process ends, even if killed, so there are no stale locks. Raises TimeoutError after `wait` seconds."""
    paths = [root / LOCK_FILE] + ([root / LEGACY_LOCK] if (root / LEGACY_LOCK).is_file() else [])
    handles = []
    locked = []
    try:
        for path in paths:
            fh = open(path, "a+b")
            handles.append(fh)
            deadline = time.time() + wait
            while True:
                try:
                    fh.seek(0)
                    if os.name == "nt":
                        import msvcrt
                        msvcrt.locking(fh.fileno(), msvcrt.LK_NBLCK, 1)
                    else:
                        import fcntl
                        fcntl.flock(fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
                    locked.append(fh)
                    break
                except OSError:
                    if time.time() > deadline:
                        raise TimeoutError(f"the workshop lock stayed busy for {wait} s")
                    time.sleep(5)
        yield
    finally:
        for fh in locked:                  # release explicitly (an OS lock that only close() frees is easy to leak), then close
            try:
                fh.seek(0)
                if os.name == "nt":
                    import msvcrt
                    msvcrt.locking(fh.fileno(), msvcrt.LK_UNLCK, 1)
                else:
                    import fcntl
                    fcntl.flock(fh.fileno(), fcntl.LOCK_UN)
            except OSError:
                pass
        for fh in handles:
            fh.close()


# ---- the run -----------------------------------------------------------------------------------------------------------

def _text(value) -> str:
    return value.decode("utf-8", "replace") if isinstance(value, bytes) else (value or "")


STOPPED = 125            # default_runner's code when `stop` ended the run (the spend watch), as 124 is its timeout
WATCH_EVERY = 3          # seconds between two looks of the spend watch
SPEND_WATCH_FACTOR = 1.5 # the spend watch is an emergency brake at 1.5x the budget, not a second gate: a run the plan let through
                         # may spend somewhat more (pack runs: spent/estimate p90 1.33) without being killed and run twice


def default_runner(args: list[str], env: dict, limit: int, cwd: Path | None = None, stop: Callable[[], str | None] | None = None
                   ) -> tuple[int, str, str]:
    """Run one command. `stop` (the spend watch) is asked every WATCH_EVERY s while it runs: a reason ends the run with STOPPED.
    The plan's estimate is only an estimate (accounting-firm 2026-12-13: ~20150 planned, 43373 spent): the watch is the real brake."""
    if stop is not None:
        return _watched_run(args, env, limit, cwd, stop)
    try:
        done = subprocess.run(args, env=env, cwd=str(cwd) if cwd else None, capture_output=True, text=True, encoding="utf-8",
                              errors="replace", timeout=limit)
        return done.returncode, done.stdout or "", done.stderr or ""
    except subprocess.TimeoutExpired as exc:   # the provider's rate limits make a big pack slow: what was answered is in the cache, a rerun resumes
        return 124, _text(exc.stdout), f"{_text(exc.stderr)}\ntimed out after {limit} s"
    except OSError as exc:                       # a command that is missing or not executable is a verdict, not a crash
        return 127, "", f"cannot start {args[0]}: {exc}"


def _watched_run(args: list[str], env: dict, limit: int, cwd: Path | None, stop: Callable[[], str | None]) -> tuple[int, str, str]:
    try:
        proc = subprocess.Popen(args, env=env, cwd=str(cwd) if cwd else None, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
                                encoding="utf-8", errors="replace")
    except OSError as exc:
        return 127, "", f"cannot start {args[0]}: {exc}"
    deadline = time.time() + limit
    while True:
        try:
            out, err = proc.communicate(timeout=WATCH_EVERY)
            return proc.returncode, out or "", err or ""
        except subprocess.TimeoutExpired:
            pass
        why = stop()
        if why or time.time() > deadline:
            proc.kill()
            out, err = proc.communicate()
            if why:
                return STOPPED, out or "", f"{err or ''}\nstopped: {why}"
            return 124, out or "", f"{err or ''}\ntimed out after {limit} s"


def mockuper_home(command: list[str], environ=None) -> Path:
    environ = os.environ if environ is None else environ
    explicit = (environ.get(ENV_HOME) or "").strip()
    if explicit:
        return Path(explicit).expanduser().resolve()
    parts = Path(command[0]).parts
    if ".venv" in parts:
        return Path(*parts[:parts.index(".venv")])
    raise SeedRefused(f"cannot tell where the Mockuper project (providers.yaml, .env) is: set {ENV_HOME}")


@dataclass
class Ctx:
    root: Path
    command: list[str]
    home: Path
    env: dict
    run: Callable = default_runner
    lock: Callable = workshop_lock
    cli_script: Path = Path(__file__).resolve().parent / "npdev_cli.py"
    python: str = sys.executable
    now: Callable = lambda: datetime.now(timezone.utc)
    say: Callable = lambda text: print(text, flush=True)
    allowed_email: re.Pattern | None = None
    account: str | None = None    # an NPDev user whose own provider keys run this (npdev_seed_accounts); None = the master seeder

    @property
    def ledger(self) -> Path:
        return self.root / LEDGER_FILE

    def mockuper(self, args: list[str], limit: int, stop: Callable[[], str | None] | None = None) -> tuple[int, str, str]:
        if "--apply" in args or "rollback" in args:
            raise SeedRefused("refused: seeding never applies and never rolls back")
        if stop is None:
            return self.run([*self.command, *args], self.env, limit, self.home)
        return self.run([*self.command, *args], self.env, limit, self.home, stop=stop)

    def room(self) -> dict | None:
        """What this context's user has left today, per model (`mockuper users quota --json`; MOCKUPER_USER in env picks the user).
        None when it cannot be read."""
        code, out, _ = self.mockuper(["users", "quota", "--json"], PLAN_LIMIT)
        if code != 0:
            return None
        try:
            room = json.loads(out)
        except ValueError:
            return None
        return room if isinstance(room, dict) else None

    def ladder(self, spec: str, flags: list[str], meta: bool = False) -> tuple[int, str]:
        """`workshop test` as a child process, under the lock (it boots an app). `meta`: a sample app or a solution (longer limit)."""
        limit = LADDER_LIMIT_META if meta else (LADDER_LIMIT if "--screens" not in flags else CLIMB_LIMIT + 120)
        try:
            with self.lock(self.root):
                code, out, err = self.run([self.python, str(self.cli_script), "pack", "workshop", "test", spec, "--root", str(self.root), *flags],
                                          self.env, limit)
        except TimeoutError as exc:
            return 75, str(exc)
        return code, out + err


@dataclass
class Options:
    mode: str = "seed"            # plan | seed | refresh | climb
    author_only: bool = False     # author the cache and install nothing; its own ledger kind, so it never stands in for a seed
    fresh: bool = False           # retake the api-docs with a new ladder
    keep_draft: bool = False      # keep the work folder's draft (and its api-docs) instead of drafting again
    redraft: bool = False         # the pack HAS a demo/: draft it again from the current drafter, start from the demo's own answers, replace it
    seed: int | None = None
    screens: bool = True
    ladder: bool = True
    budget_tokens: int = BUDGET_TOKENS

    @property
    def kind(self) -> str:
        return "author" if self.author_only and self.mode in ("seed", "refresh") else self.mode


def make_draft(ctx: Ctx, pack_dir: Path, docs_run: Path, work: Path, keep: list[str] | None = None) -> None:
    """mockuper.yaml + identities.json from the pack, its probes (own + the ones the workshop derived in that run) and the saved api-docs."""
    import npdev_pack_demo_draft as drafter
    import npdev_pack_solution_demo as solution
    pack_doc = json.loads((pack_dir / "pack.json").read_text(encoding="utf-8"))
    api_docs = json.loads((work / "api-docs.json").read_text(encoding="utf-8"))
    if solution.is_solution(pack_doc):   # a meta-pack (sample app, solution): its L1 part is made from the brief and its members' demos
        import npdev_seed_app
        try:
            npdev_seed_app.make_draft_app(ctx.root, pack_dir, work, api_docs, ws.make_pack_finder(ctx.root, {pack_doc["pack"]: pack_doc["version"]}), ctx.say, keep)
        except (npdev_seed_app.AppSeedError, solution.SolutionDemoUnavailable) as exc:
            raise SeedRefused(str(exc))
    else:
        probes = [json.loads(Path(f).read_text(encoding="utf-8"))
                  for f in sorted(glob.glob(str(pack_dir / "probes" / "*.json"))) + sorted(glob.glob(str(docs_run / "derived-probes" / "*.json")))]
        result = drafter.write(work / "_draft", pack_doc, probes, api_docs, drafter.load_dependency_docs(docs_run, pack_doc["pack"]))
        for name in ("identities.json", "mockuper.yaml", "notes.txt"):
            shutil.copy2(work / "_draft" / name, work / name)
        ctx.say(f"    draft: {len(result['identities']['identities'])} identities; notes: {len(result['notes'])}")
    override = ctx.root / OVERRIDES_DIR / f"{pack_doc['pack']}.json"
    if override.is_file():   # what no rule of the draft can know: kept per pack, applied on every redraft
        text = apply_overrides((work / "mockuper.yaml").read_text(encoding="utf-8"), json.loads(override.read_text(encoding="utf-8")))
        (work / "mockuper.yaml").write_text(text, encoding="utf-8", newline="\n")
        ctx.say(f"    overrides applied from {override.name}")


def climb(ctx: Ctx, spec: str, opts: Options, rec: dict, meta: bool = False) -> tuple[int, str]:
    """The ladder again with --populate (and --screens): the installed demo/ must reach `populated`. Returns (exit, note)."""
    code, out = ctx.ladder(spec, ["--populate"] + (["--screens"] if opts.screens else []), meta)
    status, steps = parse_ladder(out)
    if code in (75, 124):
        status = "LOCK-BUSY" if code == 75 else "TIMEOUT"
    rec.update(status=status, climb_populate=steps.get("populate"), climb_screens=steps.get("screens"))
    ctx.say(f"[7] ladder: {status}; populate = {steps.get('populate')}; screens = {steps.get('screens')}")
    if status in CLIMBED:
        return 0, f"{status}; populate {steps.get('populate')}"
    return 5, f"the climb stopped at {status}; populate {steps.get('populate')} (the demo/ is installed: --climb-only climbs again)"


def seed_pack(ctx: Ctx, spec: str, opts: Options, division: dict | None = None) -> dict:
    """One pack, start to finish. The verdict is the returned (and ledgered) record; a crash is a verdict too (exit 8), so a batch never
    dies on one pack. `tokens_spent` is what the run really spent: the larger of Mockuper's `IA:` line (a run that finished) and the
    tokens of the answers that are NEW in this pack's cache (any run, including a timeout or a failure, which print no such line)."""
    pack, version = spec.split("@")
    started = time.time()
    work = ctx.root / WORK_DIR / pack
    cache_work = work / "cache-work"
    state = {"before": set(cache_tokens(cache_work))}   # the answers that already sat in the cache were not spent by THIS attempt
    state["meter"] = SpendMeter(cache_work, state["before"])   # the same measure, read as the run goes (the spend watch of step 4);
    #                                                            made again wherever `before` is (a refresh / redraft copies old answers in)
    rec: dict = {"at": ctx.now().strftime("%Y-%m-%dT%H:%M:%SZ"), "pack": pack, "version": version, "mode": opts.kind, "ladder": None,
                 "plan_exit": None, "exit": None, "tokens_spent": 0, "note": ""}
    if ctx.account:
        rec["account"] = ctx.account   # the day's budget is counted per account; the master has no field (older lines stay valid)
    if division:
        rec["division"] = division["how"]   # assigned (a user's order) | kept (it failed here before) | round-robin
        if division.get("why"):
            rec["assign_why"] = division["why"]

    def finish(code: int, note: str) -> dict:
        fresh = state["meter"]()
        rec["tokens_spent"] = max(int(rec["tokens_spent"]), fresh)
        rec.update(exit=code, note=note[:400], seconds=round(time.time() - started))
        with ctx.ledger.open("a", encoding="utf-8") as fh:
            fh.write(json.dumps(rec) + "\n")
        ctx.say(f"RESULT {spec}: exit {code} {note[:200]} ({rec['seconds']} s, {rec['tokens_spent']} tokens spent)")
        return rec

    try:
        return _seed(ctx, spec, opts, rec, finish, work, cache_work, state)
    except SeedRefused as exc:
        return finish(2, str(exc))
    except Exception as exc:   # noqa: BLE001 -- a malformed file, a full disk, a crashed helper: the batch goes on with the next pack
        return finish(8, f"crashed: {type(exc).__name__}: {exc}")


def _seed(ctx: Ctx, spec: str, opts: Options, rec: dict, finish: Callable, work: Path, cache_work: Path, state: dict) -> dict:
    pack, version = spec.split("@")
    pack_dir = find_pack(ctx.root, pack, version)
    demo = pack_dir / "demo"
    pack_doc = json.loads((pack_dir / "pack.json").read_text(encoding="utf-8"))
    meta = bool(pack_doc.get("packs")) and not pack_doc.get("concepts")   # a sample app or a solution
    rec.update(category=pack_dir.parent.parent.name, concepts=len(pack_doc.get("concepts") or []))
    if opts.mode in ("refresh", "climb") and not (demo / "mockuper.yaml").is_file():
        return finish(2, f"{spec} has no demo/ to {opts.mode}")
    if opts.mode == "seed" and demo.is_dir() and not opts.redraft:
        return finish(2, "demo/ already exists: --refresh redoes only its cache, --climb-only only climbs the ladder, --redraft drafts it "
                         "again from the current drafter and replaces it (the old one is kept in seed-work/_demo-backups)")
    if opts.mode == "climb":
        code, note = climb(ctx, spec, opts, rec, meta)
        return finish(code, note)

    # 1. the api-docs of the app (one ladder with --populate saves them). A forced retake that made NO new docs stops here: going on
    #    would plan, spend tokens and install from the stale ones.
    have = saved_docs(ctx.root, spec)
    forced = opts.fresh or opts.mode == "refresh"
    if (not have or forced) and opts.ladder:
        code, out = ctx.ladder(spec, ["--populate"], meta)
        status, steps = parse_ladder(out)
        rec["ladder"] = "TIMEOUT" if code == 124 else ("LOCK-BUSY" if code == 75 else status)
        rec["populate"] = steps.get("populate")
        ctx.say(f"[1] ladder: {rec['ladder']}; populate = {steps.get('populate')}")
        fresh_docs = saved_docs(ctx.root, spec)
        if forced and len(fresh_docs) <= len(have):
            return finish(75 if code == 75 else 2, f"the ladder made no new api-docs: {rec['ladder']} {rec.get('populate')}")
        have = fresh_docs
    else:
        rec["ladder"] = "reused-docs" if have else "skipped"
    if not have:
        return finish(75 if rec["ladder"] == "LOCK-BUSY" else 2, f"no api-docs after the ladder: {rec['ladder']} {rec.get('populate')}")
    docs_run = have[-1].parents[1]

    # 2. the work folder. A new demo/ is drafted again every time from the CURRENT drafter, pack, probes, newest api-docs and overrides
    #    (cheap and deterministic: a fix to any of them reaches the next pack; hand tuning belongs in seed-overrides, not in this folder;
    #    --keep-draft keeps it). A refresh starts from the demo's own yaml, identities and answers instead.
    work.mkdir(parents=True, exist_ok=True)
    yaml_path, docs_copy = work / "mockuper.yaml", work / "api-docs.json"
    if opts.mode == "refresh":
        shutil.copy2(demo / "mockuper.yaml", yaml_path)
        shutil.copy2(demo / "identities.json", work / "identities.json")
        shutil.copy2(docs_run / "populate" / "api-docs.json", docs_copy)
        cache_work.mkdir(exist_ok=True)   # an answer whose key still matches the new prompts is reused for free
        for p in sorted((demo / "cache").glob("*.json")):
            if not (cache_work / p.name).exists():
                shutil.copy2(p, cache_work / p.name)
        state["before"] = set(cache_tokens(cache_work))
        state["meter"] = SpendMeter(cache_work, state["before"])
    elif not (opts.keep_draft and yaml_path.is_file() and docs_copy.is_file()):
        shutil.copy2(docs_run / "populate" / "api-docs.json", docs_copy)
        ctx.say(f"[2] api-docs taken from {docs_run.name}")
        make_draft(ctx, pack_dir, docs_run, work)
    if opts.redraft and (demo / "cache").is_dir():
        cache_work.mkdir(exist_ok=True)   # the new draft asks the old demo's questions again: an answer whose key still matches costs nothing
        for p in sorted((demo / "cache").glob("*.json")):
            if not (cache_work / p.name).exists():
                shutil.copy2(p, cache_work / p.name)
        state["before"] = set(cache_tokens(cache_work))
        state["meter"] = SpendMeter(cache_work, state["before"])
    if opts.seed is not None:
        yaml_path.write_text(re.sub(r"(?m)^seed:\s*\d+", f"seed: {opts.seed}", yaml_path.read_text(encoding="utf-8")), encoding="utf-8", newline="\n")

    # 3. the plan and the cost gate: nothing below this line spends a token without passing it. The plan itself may call the AI
    #    classifier once (its answer lands in the cache and is counted).
    def plan_once(offline: bool = False) -> tuple[int, str, str]:
        code, out, err = ctx.mockuper(["plan", "-c", str(yaml_path), "--openapi", str(docs_copy), "--cache-dir", str(cache_work),
                                       *(["--cache-only"] if offline else [])], PLAN_LIMIT)
        (work / "plan.log").write_text(f"exit {code}\n{out}\n--- stderr\n{err}\n", encoding="utf-8")
        rec["plan_exit"] = code
        rec.update(parse_plan(out))
        for line in [l for l in out.splitlines() if l.startswith("aviso")][:3]:
            ctx.say(f"    {line}")
        return code, out, err

    # A meta-pack's L1 part is CUT to the budget, not refused (npdev_seed_app.choose_keep: the brief's chains first, then the plan's own
    # cost per table). The first estimate is `plan --cache-only`: E1 only, no AI call (the classifier asks ~4-7k tokens for every distinct
    # part, 16k for the three the clinic-suite pilot made); only the FINAL part is planned with the classifier. A part drafted by an
    # earlier run (--keep-draft, --refresh) is not cut.
    import npdev_seed_app
    is_meta = bool(pack_doc.get("packs")) and not pack_doc.get("concepts")
    cuttable = is_meta and opts.mode in ("seed", "plan") and not opts.keep_draft
    code, out, err = plan_once(offline=cuttable)
    if cuttable and code == 0:
        keep = npdev_seed_app.fit_plan(ctx.root, pack, yaml_path, json.loads(docs_copy.read_text(encoding="utf-8")), out, opts.budget_tokens)
        if keep:
            before = rec["tokens"]
            lost = npdev_seed_app.chain_tables_cut(ctx.root, pack, yaml_path, keep)
            if lost:   # never cut the story itself: stop and let the owner raise the budget (owner 2026-12-13)
                need_all = -(-(before + npdev_seed_app.CLASSIFY_RESERVE) // 1000) * 1000
                ctx.say(f"[3] STOPPED: ~{before} tokens is over the {opts.budget_tokens} budget and a cut would drop "
                        f"{len(lost)} table(s) of the brief's chains ({', '.join(lost[:5])})")
                return finish(6, f"stopped at the cost gate: the whole story needs ~{before} tokens (+{npdev_seed_app.CLASSIFY_RESERVE} "
                                 f"classifier), over the {opts.budget_tokens} budget, and a cut would drop chain table(s) {lost[:8]}: "
                                 f"rerun with --budget-tokens {need_all}")
            ctx.say(f"[3] ~{before} tokens is over the {opts.budget_tokens} budget (minus the classifier's {npdev_seed_app.CLASSIFY_RESERVE}): "
                    f"the L1 part is cut to {len(keep)} table(s)")
            make_draft(ctx, pack_dir, docs_run, work, keep=keep)
            if opts.seed is not None:
                yaml_path.write_text(re.sub(r"(?m)^seed:\s*\d+", f"seed: {opts.seed}", yaml_path.read_text(encoding="utf-8")), encoding="utf-8", newline="\n")
            rec["trimmed_from_tokens"] = before
        code, out, err = plan_once()
    if code != 0:
        tail = " | ".join(l.strip() for l in (err or out).strip().splitlines()[-4:])
        ctx.say(f"[3] PLAN REFUSED (exit {code}): {tail}")
        return finish(3, f"plan refused (exit {code}): {tail}")
    ctx.say(f"[3] plan ok; ~{rec['tokens']} tokens in {rec['calls']} call(s), ~{rec['minutes']} min")
    if opts.mode == "plan":
        return finish(0, "plan only")
    need = rec["tokens"] + (npdev_seed_app.CLASSIFY_RESERVE if cuttable else 0)
    why = gate(need, opts.budget_tokens, ctx.room() if need else {}, rec.get("calls") or 0)
    if why:
        return finish(6, f"stopped at the cost gate: {why}")

    # 4. the AI run (a dry run: nothing is sent anywhere), resumed from the cache when it times out
    run_args = ["run", "-c", str(yaml_path), "--openapi", str(docs_copy), "--target", "api", "--cache-dir", str(cache_work)]
    export = work / "cache-export"
    allowed = ctx.allowed_email
    if allowed is None:
        import npdev_pack_scrub
        allowed = npdev_pack_scrub.load_policy()["email_ok"]

    def over_budget() -> str | None:
        """The spend watch: what this pack really spent so far (plan classifier included) against its budget."""
        spent, brake = state["meter"](), int(opts.budget_tokens * SPEND_WATCH_FACTOR)
        return f"{spent} tokens spent, over {brake} ({SPEND_WATCH_FACTOR}x the {opts.budget_tokens} budget)" if spent > brake else None

    def author_round(round_no: int):
        """4 + 5: one AI run over cache-work, then the export of what it used with the e-mails the AI invented scrubbed.
        -> (a verdict when the round failed, else None; the exported answers; e-mails rewritten; the exported files the scrub changed)."""
        out = err = ""
        for attempt in range(1, AUTHOR_ATTEMPTS + 1):
            why = over_budget()   # a timed-out attempt may already have spent the budget: never start another
            if why:
                return finish(6, f"stopped by the spend watch: {why}; the answers so far are cached, a rerun with a larger "
                                 f"--budget-tokens resumes"), [], 0, []
            code, out, err = ctx.mockuper(run_args, AUTHOR_LIMIT, stop=over_budget)
            if code == STOPPED:
                ctx.say(f"[4] STOPPED by the spend watch: {err.strip().splitlines()[-1]}")
                return finish(6, f"stopped by the spend watch: {over_budget() or 'over the budget'}; the answers so far are cached, "
                                 f"a rerun with a larger --budget-tokens resumes"), [], 0, []
            (work / "dry-run.log").write_text(f"exit {code}\n--- stdout\n{out}\n--- stderr\n{err}\n", encoding="utf-8")
            if round_no == 0:   # later rounds find most answers in the cache and the IA line counts those too: `finish` measures their spend from the new files
                rec["tokens_spent"] += parse_ai_line(out)[1]
            for line in [l for l in out.splitlines() if l.startswith("aviso")][:3]:
                ctx.say(f"    {line}")
            if code != 124:
                break
            ctx.say(f"[4] attempt {attempt} timed out; resuming from the cache")
        if code == 124:
            return finish(7, f"the AI run timed out {AUTHOR_ATTEMPTS} times: the answers so far are cached, run again to resume"), [], 0, []
        if code != 0:
            tail = " | ".join(l.strip() for l in (err or out).strip().splitlines()[-3:])
            return finish(4, f"authoring failed (exit {code}): {tail}"), [], 0, []
        match = RUN_LINE.search(out + err)
        if not match:
            return finish(4, "the dry run printed no run folder"), [], 0, []
        run_dir = ctx.home / match.group(1).replace("\\", "/")
        rec["rows"] = parse_rows(out)
        ctx.say(f"[4] dry run ok: {run_dir.name}; rows {sum(rec['rows'].values())}; AI tokens spent {max(rec['tokens_spent'], state['meter']())} "
                f"(new answers in the cache, plan included)")
        if export.exists():
            shutil.rmtree(export)
        code, out, err = ctx.mockuper(["cache", "export", str(run_dir), str(export), "-c", str(yaml_path), "--cache-dir", str(cache_work)], EXPORT_LIMIT)
        if code != 0:
            return finish(4, f"cache export failed: {(err or out).strip()[-300:]}"), [], 0, []
        found = sorted(export.glob("*.json"))
        rewrote, changed = 0, []
        for p in found:
            text, n = scrub_emails(p.read_text(encoding="utf-8"), allowed)
            if n:
                json.loads(text)
                p.write_text(text, encoding="utf-8", newline="")
                rewrote += n
                changed.append(p)
        return None, found, rewrote, changed

    # 5. a later prompt quotes earlier answers (a row's context carries the values already drawn), and the cache key is the hash of the
    #    PROMPT: rewriting an invented e-mail in an answer changes the key of every prompt that quotes it, so a replay of the exported cache
    #    misses those and the populate rung is skipped -- a false green (accounting-office, 2026-12-05). So the scrubbed answers go back into
    #    the work cache and the run is repeated: the answers that quoted them are asked anew, with the scrubbed text in their prompts, until a
    #    run needs no scrub. The exported cache is then exactly what a replay looks up.
    verdict, entries, rewritten, changed = author_round(0)
    scrubbed, rounds = rewritten, 0
    while not verdict and rewritten and rounds < MAX_SCRUB_ROUNDS:
        rounds += 1
        for p in changed:
            shutil.copy2(p, cache_work / p.name)
        ctx.say(f"[5] scrub round {rounds}: {len(changed)} scrubbed answer(s) put back into the work cache; running again so the prompts that quote them are asked anew")
        verdict, entries, rewritten, changed = author_round(rounds)
        scrubbed += rewritten
    if verdict:
        return verdict
    if rewritten:
        return finish(4, f"the e-mail scrub did not settle after {MAX_SCRUB_ROUNDS} rounds: a cache exported now would not replay; "
                         "hint the e-mail columns in the pack's override (values: example.com addresses) and run again")
    # the ASCII providers template goes next to the answers
    template = TEMPLATE.read_text(encoding="utf-8")
    missing = sorted({(d.get("provider"), d.get("model")) for d in (json.loads(p.read_text(encoding="utf-8")) for p in entries)
                      if f"name: {d.get('provider')}" not in template or f"id: {d.get('model')}" not in template}, key=str)
    shutil.copy2(TEMPLATE, export / "providers.yaml")
    rec["answers"] = len(entries)
    ctx.say(f"[5] exported {len(entries)} AI answer(s); {scrubbed} invented e-mail(s) moved to example.com in {rounds + 1} run(s)")
    if missing:
        return finish(4, f"the providers template lacks {missing}: add them to {TEMPLATE.name}")
    if opts.author_only:
        return finish(0, f"authored into {work.name}/, nothing installed")

    # 6. install (a new demo/) or replace the cache only (--refresh), then climb the rung again
    if opts.mode == "refresh":
        shutil.rmtree(demo / "cache")
        (demo / "cache").mkdir()
        for p in export.iterdir():
            shutil.copy2(p, demo / "cache" / p.name)
        ctx.say(f"[6] cache of {demo} replaced ({len(entries)} answers); its mockuper.yaml and identities.json are untouched")
    else:
        if demo.exists():   # --redraft: the old demo/ goes to the workshop's backup folder and the new one takes its place
            backup = ctx.root / WORK_DIR / "_demo-backups" / f"{pack}-{version}-{ctx.now().strftime('%Y%m%dT%H%M%SZ')}"
            backup.parent.mkdir(parents=True, exist_ok=True)
            shutil.move(str(demo), str(backup))
            rec["demo_backup"] = str(backup)
            ctx.say(f"[6] the old demo/ was moved to {backup}")
        (demo / "cache").mkdir(parents=True)
        shutil.copy2(work / "identities.json", demo / "identities.json")
        shutil.copy2(yaml_path, demo / "mockuper.yaml")
        for p in export.iterdir():
            shutil.copy2(p, demo / "cache" / p.name)
        ctx.say(f"[6] installed into {demo}")
    code, note = climb(ctx, spec, opts, rec, meta)
    return finish(code, note)


def make_ctx(root: Path, environ=None) -> Ctx:
    environ = os.environ if environ is None else environ
    try:
        command = pop.resolve_command(environ)
    except pop.PopulateUnavailable as exc:
        raise SeedRefused(str(exc))
    env = dict(environ)           # the AI step needs the provider keys: the whole environment, as the scripts this replaces did
    env["PYTHONUTF8"] = "1"
    return Ctx(root=root, command=command, home=mockuper_home(command, environ), env=env)


def make_account_ctxs(base: Ctx, accounts: list[str | None]) -> list[Ctx]:
    """One Ctx per seed account (None = the master, MOCKUPER_USER=seeder when Mockuper holds its keys). An account runs in Mockuper's own folder with
    MOCKUPER_USER=<account>: Mockuper reads that user's keys and counts that user's quota itself (see npdev_seed_accounts).
    Refuses an account Mockuper holds no keys for, with the way out."""
    import dataclasses
    import npdev_seed_accounts as accounts_mod
    out = []
    for account in accounts:
        if account is None:      # the master: its Mockuper user when Mockuper holds its keys (one counter per user), else the default
            known = accounts_mod.known_to_mockuper(base.home, accounts_mod.MASTER)
            out.append(dataclasses.replace(base, env=accounts_mod.env_for(base.env, accounts_mod.MASTER)) if known else base)
            continue
        if not accounts_mod.known_to_mockuper(base.home, account):
            raise SeedRefused(f"{account}: Mockuper has no keys for this user ({base.home / accounts_mod.ENV_DIR / (account + '.env')} "
                              "is missing); `npdev ai users export-mockuper --apply` hands the users to Mockuper")
        out.append(dataclasses.replace(base, account=account, env=accounts_mod.env_for(base.env, account)))
    return out


def divide_tasks(specs: list[str], pool: list[str | None], history: dict[str, list[dict]],
                 assign: dict[str, str | None] | None = None, why: str = "") -> tuple[dict[str, dict], dict[str, str]]:
    """Which account does each task, decided BEFORE anything runs: (division {spec: {account, how, why}}, refused {spec: reason}).

    Owner rule (2026-12-08): keys are never rotated. Tasks are distributed, a task is never retried under another account. So:
      * a task whose last attempt FAILED stays with the account of that attempt ("kept"); if that account is not in this run it is refused,
        not moved;
      * `assign` ({spec: account}) moves a task only on the user's explicit order and needs a written `why` (recorded in the ledger);
      * every other task goes round-robin over the pool in order ("round-robin"), whatever the day's spending is.
    `pool` holds account names (None = the master seeder). An account without day budget left makes its task WAIT: see run_batch."""
    assign = assign or {}
    division: dict[str, dict] = {}
    refused: dict[str, str] = {}
    turn = 0
    for spec in specs:
        past = history.get(spec) or []
        failed = bool(past) and past[-1].get("exit") not in (0, None)
        previous = (past[-1].get("account") or None) if failed else None
        if spec in assign:
            target = assign[spec]
            if target not in pool:
                refused[spec] = f"--assign {spec}={target or 'seeder'}: that account is not in this run's accounts"
            elif not why.strip():
                refused[spec] = f"--assign {spec}=...: a task moves only with a written reason (--assign-why)"
            else:
                division[spec] = {"account": target, "how": "assigned", "why": why.strip()}
            continue
        if failed:
            if previous in pool:
                division[spec] = {"account": previous, "how": "kept", "why": None}
            else:
                refused[spec] = (f"its last attempt failed under account {previous or 'seeder'}, which is not in this run: a failed task is "
                                 f"not retried under another account. To move it on purpose: --assign {spec}=USER --assign-why \"reason\"")
            continue
        division[spec] = {"account": pool[turn % len(pool)], "how": "round-robin", "why": None}
        turn += 1
    return division, refused


def parse_assignments(items: list[str], why: str) -> dict[str, str | None]:
    """`--assign pack@1.0.0=user` -> {spec: user} (`seeder` = the master, None). Refuses a malformed order and any order without a reason."""
    out: dict[str, str | None] = {}
    for item in items:
        spec, sep, user = item.partition("=")
        if not sep or "@" not in spec or not user.strip():
            raise SeedRefused(f"--assign {item!r}: write PACK@VERSION=USER")
        out[spec.strip()] = None if user.strip() == "seeder" else user.strip()
    if out and not why.strip():
        raise SeedRefused("--assign moves a task to another account only with a written reason: add --assign-why \"...\"")
    return out


def run_batch(ctx: Ctx, specs: list[dict], opts: Options, redo: bool, limit: int = 0, accounts: list[Ctx] | None = None,
              assign: dict[str, str | None] | None = None, assign_why: str = "") -> int:
    """`accounts`: the Ctx of every account that may seed (see make_account_ctxs). The packs are DIVIDED over them before the first one runs
    (divide_tasks): no account takes over a task of another, not even when it failed or the other has no day left (that task waits for
    its own account's next day). Without `accounts`, `ctx` alone, as before."""
    pool = accounts or [ctx]
    history = {} if redo else history_by_spec(read_ledger(ctx.ledger))
    todo = [s for s in specs if not finished(history.get(f"{s['pack']}@{s['version']}", []), opts.kind)]
    skipped = len(specs) - len(todo)
    todo.sort(key=lambda s: bool(history.get(f"{s['pack']}@{s['version']}")))   # packs never tried first; the ones that failed before go last
    if limit:
        todo = todo[:limit]   # AFTER the ledger filter: a chunk always takes the NEXT packs, never the ones already done
    ctx.say(f"seed: {len(todo)} pack(s) to do ({skipped} already done for {opts.kind})")
    spends = opts.mode in ("seed", "refresh")
    results = []
    division, refused = divide_tasks([f"{s['pack']}@{s['version']}" for s in todo], [c.account for c in pool],
                                     history_by_spec(read_ledger(ctx.ledger)), assign, assign_why)
    by_account = {c.account: c for c in pool}
    waiting: dict[str, int] = {}
    for index, s in enumerate(todo, 1):
        name = f"{s['pack']}@{s['version']}"
        if name in refused:
            ctx.say(f"[{index}/{len(todo)}] REFUSED {name}: {refused[name]}")
            results.append({"pack": s["pack"], "version": s["version"], "exit": 2})
            continue
        task = division[name]
        chosen = by_account[task["account"]]
        label = chosen.account or "seeder"
        spent = day_spent(read_ledger(ctx.ledger), ctx.now().strftime("%Y-%m-%d"), chosen.account)
        short = room_short(chosen.room()) if spends else None
        if short:
            waiting[label] = waiting.get(label, 0) + 1
            ctx.say(f"[{index}/{len(todo)}] WAIT {name}: {short}; the task stays with account {label} and is not given to another")
            continue
        ctx.say(f"[{index}/{len(todo)}] {name}" + (f" (account {label}, {task['how']}, {spent} spent today)" if len(pool) > 1 else ""))
        results.append(seed_pack(chosen, name, opts, task))
    if waiting:
        ctx.say("STOP: tasks waiting for their own account's next day: " + ", ".join(f"{a} {n}" for a, n in sorted(waiting.items()))
                + "; run again tomorrow (the batch resumes, each task with the same account)")
    bad = [r for r in results if r["exit"] != 0]
    ctx.say(f"batch: {len(results) - len(bad)} ok, {len(bad)} not ok: " + ", ".join(f"{r['pack']}={r['exit']}" for r in bad[:20]))
    return 0 if not bad else 1


# ---- the command ------------------------------------------------------------------------------------------------------

def add_arguments(sub) -> None:
    sd = sub.add_parser("seed", help="A pack's demo/ made by Mockuper: ladder -> draft -> plan (cost gate) -> AI -> install -> climb, one pack or a "
                                     "batch, recorded in seed-ledger.jsonl. Only ever a tracked background job.")
    sd.add_argument("packs", nargs="*", help="<packId>@<version> (one or several)")
    sd.add_argument("--ids-file", default=None, help="a JSON list of \"<packId>@<version>\"")
    sd.add_argument("--unseeded", action="store_true", help="every pack with concepts and no demo/ (the newest version of each)")
    sd.add_argument("--only", default="", help="with --unseeded: comma-separated pack ids")
    sd.add_argument("--limit", type=int, default=0, help="at most N packs, taken from the ones the ledger does not show done yet")
    sd.add_argument("--redo", action="store_true", help="do packs the ledger already shows done")
    sd.add_argument("--plan-only", action="store_true", help="ladder + draft + plan, no AI run, nothing installed (the plan may call the "
                                                             "classifier once, at most ~1500 tokens)")
    sd.add_argument("--author-only", action="store_true", help="stop after the cache export: nothing installed (its own ledger kind)")
    sd.add_argument("--refresh", action="store_true", help="the pack has a demo/: keep its yaml and identities, start from its own answers, "
                                                           "redo only the cache")
    sd.add_argument("--redraft", action="store_true", help="the pack has a demo/: draft it AGAIN from the current drafter and overrides (a --refresh "
                                                           "keeps the demo's old yaml), start from the old demo's answers (a key that still matches "
                                                           "costs nothing), install the new demo/ and keep the old one in seed-work/_demo-backups")
    sd.add_argument("--climb-only", action="store_true", help="the pack has a demo/: only climb the ladder again (populate, screens)")
    sd.add_argument("--fresh", action="store_true", help="retake the api-docs with a new ladder (stops if it makes none)")
    sd.add_argument("--keep-draft", action="store_true", help="keep the work folder's draft and api-docs; by default the draft is made again "
                                                              "from the current drafter, pack, probes, api-docs and seed-overrides")
    sd.add_argument("--seed", type=int, default=None, help="set the seed of mockuper.yaml")
    sd.add_argument("--no-screens", action="store_true", help="climb to `populated` only (no photographs)")
    sd.add_argument("--no-ladder", action="store_true", help="only packs whose api-docs are already saved")
    sd.add_argument("--app", action="append", default=[], metavar="NAME",
                    help="a sample app / solution meta-pack (`app-NAME`, or NAME): its L1 part is made from seed-quality/briefs/NAME.json "
                         f"(its budget defaults to {APP_BUDGET_TOKENS}); repeatable")
    sd.add_argument("--stage-apps", default=None, metavar="META_DIR",
                    help="copy the SampleApps meta-packs (or the --app ones) into the workshop with EXACT member versions, then stop")
    sd.add_argument("--budget-tokens", type=int, default=None,
                    help=f"most tokens one pack may be estimated at (default {BUDGET_TOKENS}, {APP_BUDGET_TOKENS} with --app)")
    sd.add_argument("--accounts", default=None, metavar="USERS",
                    help="seed with several accounts: comma-separated NPDev users, or `all` (every user with a key Mockuper reads). A user of "
                         "profile `seed` is the master (its keys sit in Mockuper's .env); Mockuper runs each other one as its own user "
                         "(MOCKUPER_USER), with that user's keys and quota counter, each limited only by what its own models have left today. The packs are DIVIDED over the accounts before anything runs (in order, round-"
                         "robin); a pack that failed stays with its account, and one whose account has no day left waits: no account ever "
                         "takes over another's task (--assign moves one, on your order)")
    sd.add_argument("--assign", action="append", default=[], metavar="PACK@VERSION=USER",
                    help="your order: this pack runs under USER (`seeder` = the master) instead of the account the division gives it; "
                         "repeatable; needs --assign-why")
    sd.add_argument("--assign-why", default="", metavar="TEXT",
                    help="the written reason for the --assign orders; it is recorded in the ledger")
    sd.add_argument("--summary", action="store_true", help="print the cost table of the ledger and stop")
    sd.add_argument("--root", default=None, help="workshop root")


def effective_budget(args) -> int:
    """What --budget-tokens says; without it a pack gets BUDGET_TOKENS and a meta-pack's L1 part (--app) gets APP_BUDGET_TOKENS."""
    return args.budget_tokens or (APP_BUDGET_TOKENS if args.app else BUDGET_TOKENS)


def dedupe(specs: list[dict]) -> list[dict]:
    seen, out = set(), []
    for s in specs:
        key = (s["pack"], s["version"])
        if key not in seen:
            seen.add(key)
            out.append(s)
    return out


def main(cli, args, command: str) -> int:
    root = ws.workshop_root(cli, args.root)
    try:
        if args.summary:
            print("\n".join(summary_lines(read_ledger(root / LEDGER_FILE), args.budget_tokens or BUDGET_TOKENS)))
            return 0
        if args.stage_apps:
            import npdev_seed_app
            meta_dir = Path(args.stage_apps)
            names = [n[len(npdev_seed_app.APP_PREFIX):] if n.startswith(npdev_seed_app.APP_PREFIX) else n for n in args.app] \
                or sorted(d.name for d in meta_dir.iterdir() if (d / "pack.json").is_file())
            for name in names:
                folder, notes = npdev_seed_app.stage_app(root, meta_dir / name / "pack.json")
                print(f"staged {folder}" + (f" ({'; '.join(notes)})" if notes else ""))
            return 0
        if (args.plan_only and (args.refresh or args.author_only or args.climb_only)) or (args.climb_only and (args.refresh or args.author_only)):
            raise SeedRefused("--plan-only and --climb-only stand alone; --refresh and --author-only combine only with each other")
        if args.redraft and (args.refresh or args.climb_only or args.plan_only):
            raise SeedRefused("--redraft drafts the demo again and replaces it: it does not combine with --refresh, --climb-only or --plan-only")
        specs: list[dict] = []
        if args.unseeded:
            unreadable: list[str] = []
            specs = unseeded_packs(root, unreadable)
            if unreadable:
                print(f"note: {len(unreadable)} pack.json could not be read and are left out: {', '.join(unreadable[:10])}")
            if args.only:
                wanted = set(args.only.split(","))
                specs = [s for s in specs if s["pack"] in wanted]
        for name in args.app:
            pack_id = name if name.startswith("app-") or (root / "packs" / "solutions" / name).is_dir() else f"app-{name}"
            folder = ws.find_pack_dir(root, pack_id)
            if folder is None:
                raise SeedRefused(f"{pack_id} is not in the workshop: `seed --stage-apps <SampleApps meta folder> --app {name}` stages it")
            specs.append({"pack": pack_id, "version": folder.name})
        named = list(args.packs) + (read_batch_file(Path(args.ids_file)) if args.ids_file else [])
        for spec in named:
            if not re.fullmatch(r"[a-z][a-z0-9-]*@\d+\.\d+\.\d+", spec):
                raise SeedRefused(f"'{spec}' is not <packId>@<version>")
            specs.append({"pack": spec.split("@")[0], "version": spec.split("@")[1]})
        specs = dedupe(specs)
        if not specs:
            raise SeedRefused("nothing to do: name a pack (<packId>@<version>), or use --ids-file, --unseeded or --summary")
        mode = "plan" if args.plan_only else ("climb" if args.climb_only else ("refresh" if args.refresh else "seed"))
        opts = Options(mode=mode, author_only=args.author_only, fresh=args.fresh, keep_draft=args.keep_draft, redraft=args.redraft, seed=args.seed,
                       screens=not args.no_screens, ladder=not args.no_ladder,
                       budget_tokens=effective_budget(args))
        ctx = make_ctx(root)
        pool = None
        if args.accounts:
            import npdev_providers as prov
            import npdev_seed_accounts as accounts_mod
            import npdev_users as users
            vault = prov.Vault()
            try:
                names = accounts_mod.resolve(args.accounts, users.read(), vault.ids())
            except (accounts_mod.AccountError, users.UserError) as exc:
                raise SeedRefused(str(exc))
            pool = make_account_ctxs(ctx, names)
            ctx.say("accounts: " + ", ".join(n or "seeder (Mockuper's .env)" for n in names))
        assign = parse_assignments(args.assign, args.assign_why)
        return run_batch(ctx, specs, opts, args.redo, args.limit, pool, assign, args.assign_why)
    except (SeedRefused, ws.WorkshopError) as exc:
        print(f"refused: {exc}")
        return 2
