#!/usr/bin/env python3
"""T2 of the seed plan (2026-12-07): the app layer, L1, of a meta-pack (a sample app or a solution).

An app is seeded in two layers. L0 replays the demo/ of every member pack (npdev_pack_solution_demo, no AI). L1 is the demo/ of the
meta-pack ITSELF: the same Mockuper machinery, but with the app's own story (the brief: business, size, period, volumes) over the
"core" tables of the app, and it is replayed FIRST, so the tables it holds carry the app's data and the members complete the rest.

    stage_app      the meta-pack with EXACT member versions in the workshop (a sample app is built against one version of each pack,
                   the workshop would otherwise resolve every range to the newest, and a newer version may need what the app never declared)
    core_tables    the tables of the brief's corePacks, closed over their parents, at most TABLE_CAP of them
    build_l1       one mockuper.yaml + identities.json made of the core members' own drafts (their hints, uniqueness and lifecycles are
                   kept: nothing here is hand-written seed data), with more rows, the brief's demand, and the references between the
                   core packs left OPEN (a member drafted alone leaves another pack's optional reference empty; here the target exists)

The file is written to the work folder of the seed run (npdev_pack_seed.make_draft calls make_draft_app); `seed` then plans, authors with
the AI, exports the answers and installs the result as the meta-pack's demo/. English/ASCII only.
"""

from __future__ import annotations

import calendar
import copy
import json
import re
import zlib
from pathlib import Path

import npdev_pack_demo_draft as drafter
import npdev_pack_populate as pop
import npdev_pack_solution_demo as sd
import npdev_pack_workshop as ws

BRIEF_DIR = Path("seed-quality") / "briefs"
APP_PREFIX = "app-"
APPS_AREA = "apps"
TABLE_CAP = 30      # core tables of one L1 part (plan section 3: a bigger part makes the classification prompt expensive)
MAX_ROWS = 40       # demo scale: no table of the L1 part is asked for more
MIN_ROWS = 4
BRIEF_KEYS = ("app", "metaPack", "domain", "scenario", "demand", "corePacks", "chains", "locale", "period")
VERSION = re.compile(r"^\d+\.\d+\.\d+$")
PLAN_TABLE = re.compile(r"^(\S+__\S+): ~\d+ linha\(s\)[^;\n]*; (\d+) chamada", re.M)    # a line of `mockuper plan`: table, rows, LLM calls
PLAN_TOTAL = re.compile(r"Estimativa: (\d+) chamada\(s\) LLM, ~(\d+) tokens")
FIT_MARGIN = 0.85   # the cut aims below the budget: the second plan will not match the per-table sum exactly
CLASSIFY_RESERVE = 6000   # the plan of the FINAL part asks the AI classifier once (measured 2026-12-07: 4.1k-7.3k tokens): part of the budget, not of the estimate


class AppSeedError(Exception):
    """The L1 part cannot be made (no brief, a core pack without a demo, ...): the sentence says what to fix."""


# ---------------------------------------------------------------------------- the brief

def brief_path(root: Path, pack_id: str) -> Path:
    """seed-quality/briefs/<id>.json; a sample app's meta-pack is `app-<name>`, its brief is `<name>.json`."""
    folder = Path(root) / BRIEF_DIR
    names = [pack_id] + ([pack_id[len(APP_PREFIX):]] if pack_id.startswith(APP_PREFIX) else [])
    for name in names:
        if (folder / f"{name}.json").is_file():
            return folder / f"{name}.json"
    return folder / f"{names[-1]}.json"


def load_brief(root: Path, pack_id: str) -> dict:
    path = brief_path(root, pack_id)
    if not path.is_file():
        raise AppSeedError(f"{pack_id} has no brief: write {path} (seed-quality briefs: business, scenario, demand, corePacks, chains)")
    try:
        brief = json.loads(path.read_text(encoding="utf-8"))
    except ValueError as exc:
        raise AppSeedError(f"{path.name} is not valid JSON ({exc})") from exc
    missing = [k for k in BRIEF_KEYS if k not in brief]
    if missing:
        raise AppSeedError(f"{path.name} lacks {missing}")
    if not isinstance(brief["corePacks"], list) or not brief["corePacks"]:
        raise AppSeedError(f"{path.name}: corePacks must list the packs the story is about")
    volumes = brief.get("volumes")
    if volumes is not None and not (isinstance(volumes, dict) and all(
            isinstance(t, str) and isinstance(n, int) and not isinstance(n, bool) and n > 0 for t, n in volumes.items())):
        raise AppSeedError(f"{path.name}: volumes must map a table name to a whole number of rows above zero")
    return brief


def period_range(period: str) -> str:
    """'2026-06/2026-11' -> '2026-06-01/2026-11-30' (Mockuper wants days); a value that already has days is kept."""
    m = re.fullmatch(r"(\d{4})-(\d{2})/(\d{4})-(\d{2})", period.strip())
    if not m:
        return period
    y1, m1, y2, m2 = (int(g) for g in m.groups())
    return f"{y1:04d}-{m1:02d}-01/{y2:04d}-{m2:02d}-{calendar.monthrange(y2, m2)[1]:02d}"


# ---------------------------------------------------------------------------- the pinned meta-pack

def _latest_status(root: Path, pack_id: str, version: str) -> str | None:
    last = None
    for verdict in sorted((Path(root) / "runs" / f"{pack_id}@{version}").glob("*/verdict.json")):
        try:
            last = json.loads(verdict.read_text(encoding="utf-8")).get("status")
        except (OSError, ValueError):
            continue
    return last


def pick_version(root: Path, pack_id: str) -> str | None:
    """The newest workshop version of a pack whose last ladder run was not `rejected` (a version never tried counts: it is the author's
    last word); None when the workshop has no such pack (a built-in one: the repo carries it)."""
    found = []
    for folder in (Path(root) / "packs").glob(f"*/{pack_id}/*"):
        if (folder / "pack.json").is_file() and VERSION.match(folder.name):
            found.append((ws._semver(folder.name), folder.name))
    for _, version in sorted(found, reverse=True):
        if _latest_status(root, pack_id, version) != "rejected":
            return version
    return None


def pin_meta(root: Path, meta_doc: dict) -> tuple[dict, list[str]]:
    """The meta-pack with an exact version on every entry the workshop knows, and on every pack those need, in the meta's own order first.
    Returns (document, notes). A pack the workshop does not hold (a built-in one) keeps its entry as it was."""
    notes: list[str] = []
    chosen: dict[str, str] = {}
    order: list[str] = [e["pack"] for e in meta_doc.get("packs", []) if isinstance(e, dict) and "pack" in e]
    todo = list(order)
    while todo:
        pack_id = todo.pop(0)
        if pack_id in chosen:
            continue
        version = pick_version(root, pack_id)
        if version is None:
            continue
        chosen[pack_id] = version
        doc = json.loads((ws.find_pack_dir(Path(root), pack_id, version) / "pack.json").read_text(encoding="utf-8"))
        for dep in doc.get("packs") or []:
            if isinstance(dep, dict) and "pack" in dep:
                todo.append(dep["pack"])
                if dep["pack"] not in order:
                    order.append(dep["pack"])
    entries = []
    original = {e["pack"]: e for e in meta_doc.get("packs", []) if isinstance(e, dict) and "pack" in e}
    for pack_id in order:
        if pack_id in chosen:
            entries.append({**original.get(pack_id, {}), "pack": pack_id, "version": chosen[pack_id]})
        elif pack_id in original:
            entries.append(original[pack_id])
            notes.append(f"{pack_id}: not in the workshop, entry kept as it was")
    return {**meta_doc, "packs": entries}, notes


def stage_app(root: Path, meta_file: Path) -> tuple[Path, list[str]]:
    """packs/apps/app-<name>/<version>/pack.json from a SampleApps meta pack.json, versions pinned. Overwrites the staged copy only
    (a demo/ beside it, the app's L1 part, is never touched)."""
    meta = json.loads(Path(meta_file).read_text(encoding="utf-8"))
    pinned, notes = pin_meta(root, meta)
    folder = Path(root) / "packs" / APPS_AREA / meta["pack"] / meta["version"]
    folder.mkdir(parents=True, exist_ok=True)
    (folder / "pack.json").write_text(json.dumps(pinned, indent=2, ensure_ascii=False) + "\n", encoding="utf-8", newline="\n")
    return folder, notes


# ---------------------------------------------------------------------------- the core tables

def _refs_of(api_docs: dict, table: str) -> list[str]:
    return [target for _col, target, _req in drafter._api_refs(api_docs, table)]


def _rows_of(spec: dict) -> int:
    rows = (spec or {}).get("rows")
    return rows if isinstance(rows, int) else 10 ** 6    # per_parent: as many as its parents need


def core_tables(core_members: list[dict], api_docs: dict, chains: list[list[str]], cap: int = TABLE_CAP) -> list[str]:
    """The tables of the L1 part, parents before children. All the tables of the core members' own drafts (each draft already holds the
    parents its tables need); over TABLE_CAP, the tables on the brief's chains come first, each with the ancestors it needs, then the
    rest in the core packs' order, and what no longer fits is left out. `cap` is TABLE_CAP unless the brief sets its own `tableCap`."""
    ordered: list[str] = []
    for m in core_members:
        for table in sd._tables(m):
            if table not in ordered:
                ordered.append(table)
    own = set(ordered)

    def ancestors(table: str, seen: set[str]) -> set[str]:
        parents = set(_refs_of(api_docs, table)) & own
        for m in core_members:
            spec = sd._tables(m).get(table) or {}
            parents |= set((spec.get("per_parent") or {})) & own
        parents.discard(table)
        for p in sorted(parents - seen):
            seen.add(p)
            ancestors(p, seen)
        return seen

    if len(ordered) > cap:
        wanted = [t for chain in chains for t in chain if t in own] + ordered
        keep: set[str] = set()
        for table in wanted:
            need = ancestors(table, {table})
            if len(keep | need) <= cap:
                keep |= need
        ordered = [t for t in ordered if t in keep]
    return _parents_first(ordered, api_docs, core_members)


def _parents_first(tables: list[str], api_docs: dict, core_members: list[dict]) -> list[str]:
    inside = set(tables)
    deps: dict[str, set[str]] = {}
    for t in tables:
        parents = set(_refs_of(api_docs, t)) & inside
        for m in core_members:
            parents |= set(((sd._tables(m).get(t) or {}).get("per_parent") or {})) & inside
        deps[t] = parents - {t}
    out: list[str] = []
    while len(out) < len(tables):
        ready = [t for t in tables if t not in out and deps[t] <= set(out)]
        out.extend(ready or [t for t in tables if t not in out][:1])   # a cycle is broken at the first table left
    return out


# ---------------------------------------------------------------------------- L1

def scaled_rows(rows: int) -> int:
    """More rows than the member's own demo (so the L1 part is the one that carries the app), at demo scale."""
    return rows if rows >= MAX_ROWS else max(MIN_ROWS, min(MAX_ROWS, rows * 2))


def _rescale_as(counts: dict, total: int) -> dict:
    """The identities that create a table keep their share of the new row count; the first ones take the remainder."""
    old = sum(v for v in counts.values() if isinstance(v, int))
    if not old or not counts:
        return counts
    names = list(counts)
    split = {n: (counts[n] * total) // old for n in names}
    for n in names:
        if sum(split.values()) >= total:
            break
        split[n] += 1
    return {n: v for n, v in split.items() if v} or {names[0]: total}


def _owner(table: str, core_members: list[dict]) -> dict | None:
    """The core member whose draft declares the table with the most rows (a tie: the first in the brief's order) and that can say who
    creates it (`output.api.tables`)."""
    having = [m for m in core_members if table in sd._tables(m) and table in (((m["cfg"].get("output") or {}).get("api") or {}).get("tables") or {})]
    best = max((_rows_of(sd._tables(m)[table]) for m in having), default=None)
    return next((m for m in having if _rows_of(sd._tables(m)[table]) == best), None)


def _unique_reference_floors(entries: list[dict], out_tables: dict, api_docs: dict) -> dict[str, int]:
    """{table of the part: rows it needs} so that a child's UNIQUE reference column has a different parent for every child row. A member that
    is not in the part still runs with its own rows (sales__Customer: 5 rows, `unique: [organizationId]`), while the part holds the parent
    (contacts__Organization: 4): Mockuper then repeated a parent in the 5th customer, `UNIQUE ... repete a linha 2` (app-clinic-suite, 2026-12-15)."""
    rows: dict[str, int] = {}
    unique: dict[str, set[str]] = {}
    for m in entries:
        for table, spec in sd._tables(m).items():
            if isinstance((spec or {}).get("rows"), int):
                rows[table] = max(rows.get(table, 0), spec["rows"])
            unique.setdefault(table, set()).update(c for c in (spec or {}).get("unique") or [] if isinstance(c, str))
    for table, spec in out_tables.items():
        if isinstance(spec.get("rows"), int):
            rows[table] = spec["rows"]            # the part decides the tables it holds
    floors: dict[str, int] = {}
    for table, count in rows.items():
        for col, target, _req in drafter._api_refs(api_docs, table):
            parent = out_tables.get(target)
            if col in unique.get(table, ()) and parent is not None and isinstance(parent.get("rows"), int) and parent["rows"] < count:
                floors[target] = max(floors.get(target, 0), count)
    return floors


def _admin_chains(out_tables: dict, mapped: dict, chains: list[list[str]], api_docs: dict) -> set[str]:
    """Who creates what in the part, and which references may be opened -- edits `out_tables` and `mapped` in place.

    A reference can only be filled when the identity that CREATES the row can READ the row it points to: the app answers 422
    `bond_target_not_found` otherwise (clinic-suite pilot, 2026-12-07: a customer's Appointment pointing at an admin's Resource). ADMIN
    reads every row, so the tables on the brief's chains -- with the parents they hang from, since a per_parent table is created by its
    parent's creator -- are created by `admin`, and only those (and the tables below them) open their references to tables of the part.
    Every other table stays as its own pack's draft made it. Returns the tables whose rows admin creates."""
    def parent_of(table: str) -> str | None:
        api = mapped.get(table) or {}
        if isinstance(api.get("as_parent"), str):
            return api["as_parent"]
        return next(iter((out_tables.get(table) or {}).get("per_parent") or {}), None)

    admin = {t for chain in chains for t in chain if t in out_tables}
    todo = list(admin)
    while todo:
        parent = parent_of(todo.pop())
        if parent in out_tables and parent not in admin:
            admin.add(parent)
            todo.append(parent)
    for table in sorted(admin):
        api = mapped[table]
        rows = out_tables[table].get("rows")
        if isinstance(api.get("as_parent"), str):
            continue                      # its creator is its parent's, which is admin now
        if isinstance(rows, int):
            api.pop("as", None)
            api["as"] = {"admin": rows}
        elif parent_of(table) in out_tables:
            api.pop("as", None)
            api["as_parent"] = parent_of(table)
    effective = set(admin)
    grew = True
    while grew:
        grew = False
        for table, api in mapped.items():
            if table not in effective and isinstance(api.get("as_parent"), str) and api["as_parent"] in effective:
                effective.add(table)
                grew = True
    for table in sorted(effective):
        out_tables[table] = _open_refs(out_tables[table], table, api_docs, set(out_tables))
    return effective


def _open_refs(spec: dict, table: str, api_docs: dict, inside: set[str]) -> dict:
    """A reference to a table that is part of L1 is no longer left empty: the draft of a pack alone nulls another pack's optional
    reference (null_rate 1), and the brief's chains cross exactly those."""
    columns = spec.get("columns")
    if not columns:
        return spec
    refs = {col for col, target, _req in drafter._api_refs(api_docs, table) if target in inside}
    for col in refs:
        rule = columns.get(col)
        if isinstance(rule, dict) and rule.get("null_rate") == 1:
            rule = {k: v for k, v in rule.items() if k != "null_rate"}
            if rule:
                columns[col] = rule
            else:
                del columns[col]
    if not columns:
        del spec["columns"]
    return spec


def plan_calls(plan_text: str) -> tuple[dict[str, int], int, int]:
    """({table: LLM calls}, total calls, total tokens) read from the text of `mockuper plan`; ({}, 0, 0) when it has no estimate."""
    total = PLAN_TOTAL.search(plan_text)
    if not total:
        return {}, 0, 0
    return {m.group(1): int(m.group(2)) for m in PLAN_TABLE.finditer(plan_text)}, int(total.group(1)), int(total.group(2))


def choose_keep(tables: dict, plan_text: str, chains: list[list[str]], api_docs: dict, budget_tokens: int, reserve: int = CLASSIFY_RESERVE) -> list[str] | None:
    """The tables of an L1 part that fit the token budget, or None (no estimate, nothing to cut, or not even one table fits).
    The cost is the plan's own LLM calls per table (a table with 4 rows and 13 AI columns costs more than one with 60 rows and none).
    Tables go in by priority -- the brief's chains first, in chain order, then the rest -- each with the ancestors it needs, while the
    sum stays under FIT_MARGIN of the budget minus the classifier's reserve; one that does not fit is skipped and a cheaper one after
    it may still go in."""
    per_table, calls, tokens = plan_calls(plan_text)
    target = budget_tokens - reserve
    if not calls or not tokens or tokens <= target or target <= 0:
        return None
    allowed = target * FIT_MARGIN / (tokens / calls)
    names = list(tables)
    inside = set(names)

    def parents(table: str) -> set[str]:
        found = set(_refs_of(api_docs, table)) | set(((tables.get(table) or {}).get("per_parent") or {}))
        return (found & inside) - {table}

    def ancestors(table: str) -> set[str]:
        seen: set[str] = set()
        todo = [table]
        while todo:
            for p in parents(todo.pop()):
                if p not in seen:
                    seen.add(p)
                    todo.append(p)
        return seen

    keep: set[str] = set()
    spent = 0
    for table in dict.fromkeys([t for chain in chains for t in chain if t in inside] + names):
        add = (ancestors(table) | {table}) - keep
        cost = sum(per_table.get(t, 0) for t in add)
        if spent + cost <= allowed:
            keep |= add
            spent += cost
    if not keep or keep == inside:
        return None
    return [t for t in names if t in keep]


def _member_facts(owner: dict | None, table: str) -> dict:
    """The drafter's facts (invariants read as rules) of `table`'s concept, from the member's own pack.json; {} when it cannot be read. The
    api-docs carry no invariants, so a rule a member draft older than the drafter lacks has to come from here."""
    folder = (owner or {}).get("dir")
    if not folder:
        return {}
    try:
        doc = json.loads((Path(folder) / "pack.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}
    concept = next((c for c in doc.get("concepts") or [] if c.get("name") == table.split("__", 1)[-1]), None)
    return drafter._concept_facts(owner["pack"], concept, set()) if concept else {}


def _distinct_columns(owner: dict | None, table: str) -> dict[str, str]:
    """{column: the reference it must differ from} for an invariant `debitAccount != creditAccount` (accounting-firm, 2026-12-15: two references
    to the same table drawn alone repeated the row, 422 DebitDiffersFromCredit). Mockuper's `distinct_from` (v4.6) swaps the repeat."""
    return {r["second"]: r["first"] for r in _member_facts(owner, table).get("distinct_refs") or []}


def _product_columns(owner: dict | None, table: str) -> dict[str, list]:
    """{column: values} that keep a pack invariant of the shape `quantity * unitPrice >= discountAmount` true for every row. The api-docs do not
    carry invariants, so they are read from the member's own pack.json (the drafter's `_product_rule`): a member draft older than the rule left
    the three columns to the AI, and repair-shop-sol's quote lines were refused 422 `DiscountNotExceedSubtotal` on the climb (2026-12-15)."""
    out: dict[str, list] = {}
    for rule in _member_facts(owner, table).get("numeric_products") or []:
        first, second = rule["factors"]
        out.update({first: list(drafter.PRODUCT_QUANTITY), second: list(drafter.PRODUCT_PRICE), rule["bound"]: list(drafter.PRODUCT_SMALL)})
    return out


def _widen_only_when(columns: dict, api_docs: dict, table: str) -> None:
    """A column kept only while the status is in a list (`approvedOn: only_when status in [APPROVED, IN_REPAIR, READY, DELIVERED]`) must also hold
    its value in every state a row reaches FROM those: a repair order that ends ABANDONED went READY -> ABANDONED, hence through APPROVED, and the
    app refused the move into APPROVED (422 ApprovedRepairNeedsEstimateAndDate, repair-shop-sol 2026-12-15) because the draft's list stopped at
    DELIVERED. The pack's own draft passed on 2026-12-12 only because no row ended ABANDONED."""
    life = drafter._lifecycle(api_docs, table)
    if not life or not life.get("initial") or not life.get("field"):
        return
    for col, rule in list(columns.items()):
        when = (rule or {}).get("only_when") if isinstance(rule, dict) else None
        if not isinstance(when, dict) or when.get("column") != life["field"] or not isinstance(when.get("in"), list):
            continue
        widened = list(dict.fromkeys([*when["in"], *drafter._reachable(life["transitions"], list(when["in"]), life["initial"])]))
        if widened != when["in"]:
            columns[col] = {**rule, "only_when": {**when, "in": widened}}


def _local_columns(spec: dict, api_docs: dict, table: str, owner: dict | None = None) -> None:
    """The catalogue's `taxId` (and a payer's or recipient's document) is made locally with valid check digits (the pack drafter's rule), even when
    the member's draft is older than the rule: the part copies the member's spec, and left to the AI a company table got "12.345.678/0001-90" on
    every row (the shape of an example). The same for the plausible domains of a currency and of the numbers the AI got wrong (a 667 kg patient,
    a 2097 year): a column the member already ruled (values, weights, after, a strategy) keeps its rule. The three columns of a product invariant
    (`quantity * unitPrice >= discountAmount`) are set together, and only when none of them has a rule of the member's."""
    columns = spec.get("columns") or {}
    _widen_only_when(columns, api_docs, table)
    for col, other in _distinct_columns(owner, table).items():
        if not (columns.get(col) or {}).get("distinct_from"):
            columns = spec.setdefault("columns", {})
            columns[col] = {**(columns.get(col) or {}), "distinct_from": other}
    product = _product_columns(owner, table)
    if product and all(set(columns.get(col) or {}) <= {"null_rate"} for col in product):
        columns = spec.setdefault("columns", {})
        for col, values in product.items():
            columns[col] = {**(columns.get(col) or {}), "values": values}
    wanted = {col: provider for col, provider in drafter._tax_id_local(api_docs, table, set()).items()
              if (columns.get(col) or {}).get("faker") != provider}
    if wanted:
        columns = spec.setdefault("columns", {})
        for col, provider in wanted.items():
            columns[col] = {**{k: v for k, v in (columns.get(col) or {}).items() if k == "null_rate"}, "strategy": "local", "faker": provider}
    plausible = {col: values for col, values in drafter._semantic_values(api_docs, table, set(wanted)).items()
                 if set(columns.get(col) or {}) <= {"null_rate"}}
    if plausible:
        columns = spec.setdefault("columns", {})
        for col, values in plausible.items():
            columns[col] = {**(columns.get(col) or {}), "values": values}


def build_l1(brief: dict, entries: list[dict], api_docs: dict, builtin_routes: list[str], keep: list[str] | None = None) -> tuple[dict, dict, dict]:
    """(mockuper config, identities document, report) of the app's L1 part. `entries` are the meta-pack's members read with
    sd.resolve_members + sd._read_member (status has-demo). `keep` (the seed's cost cut) limits the part to those core tables.
    Raises AppSeedError."""
    by_pack = {m["pack"]: m for m in entries}
    core = [by_pack[p] for p in brief["corePacks"] if p in by_pack]
    missing = [p for p in brief["corePacks"] if p not in by_pack]
    if missing:
        raise AppSeedError(f"core pack(s) {missing} are not members with a demo/ of this app: the L1 part is made of their drafts")
    cap = brief.get("tableCap")
    tables = core_tables(core, api_docs, brief.get("chains") or [], cap if isinstance(cap, int) and 0 < cap <= 60 else TABLE_CAP)
    trimmed = [t for t in tables if keep is not None and t not in keep]
    tables = [t for t in tables if keep is None or t in keep]
    inside = set(tables)
    base = copy.deepcopy(core[0]["cfg"])
    out_tables: dict = {}
    mapped: dict = {}
    dropped: list[str] = []
    for table in tables:
        owner = _owner(table, core)
        if owner is None:
            dropped.append(table)
            continue
        spec = copy.deepcopy(sd._tables(owner)[table])
        _local_columns(spec, api_docs, table, owner)
        rows = spec.get("rows")
        if isinstance(rows, int):
            wanted = (brief.get("volumes") or {}).get(table)
            # the brief's own volume for a table wins, and MAX_ROWS does not clip it (a table with `per_parent` takes its count from its parent)
            spec["rows"] = wanted if isinstance(wanted, int) and wanted > 0 else scaled_rows(rows)
            # a UNIQUE column with a fixed list of N values cannot fill more than N rows: an author override `name: {values: ["Sala 101"]}` scaled
            # from 1 row to 4 made Mockuper refuse the plan (school-sol, 2026-12-14)
            for col in spec.get("unique") or []:
                fixed = ((spec.get("columns") or {}).get(col) or {}).get("values") if isinstance(col, str) else None
                if isinstance(fixed, list) and fixed:
                    spec["rows"] = min(spec["rows"], len(fixed))
        out_tables[table] = spec
        api = copy.deepcopy(owner["cfg"]["output"]["api"]["tables"][table])
        if isinstance(spec.get("rows"), int) and isinstance(api.get("as"), dict):
            api["as"] = _rescale_as(api["as"], spec["rows"])
        mapped[table] = api
    for table, floor in _unique_reference_floors(entries, out_tables, api_docs).items():
        out_tables[table]["rows"] = floor
        if isinstance(mapped[table].get("as"), dict):
            mapped[table]["as"] = _rescale_as(mapped[table]["as"], floor)
    created_by_admin = _admin_chains(out_tables, mapped, brief.get("chains") or [], api_docs)
    identities: dict = {}
    for m in core:
        for name, ident in (((m["cfg"].get("output") or {}).get("api") or {}).get("identities") or {}).items():
            identities.setdefault(name, ident)
    cfg = base
    cfg["demand"] = f"{brief['scenario'].strip()} {brief['demand'].strip()}"
    cfg["seed"] = zlib.crc32(str(brief["app"]).encode("utf-8")) % 900 + 100
    cfg["locale"] = brief["locale"]
    cfg["local_text"] = "pt" if str(brief["locale"]).lower().replace("-", "_").startswith("pt") else "legacy"   # no Latin lorem in the app story
    cfg["period"] = period_range(brief["period"])
    cfg["tables"] = out_tables
    cfg["output"]["api"]["tables"] = mapped
    cfg["output"]["api"]["identities"] = identities
    cfg.setdefault("openapi", {})["exclude_paths"] = []
    # The part copies the first member's config, whose draft may predate `name_prefix: false`: with the prefix match on, `taxId` became a
    # foreign key to fiscal-br's TaxProfile and got a UUID (retail-sol, 2026-12-14). The part never matches columns to tables by prefix.
    cfg["openapi"]["name_prefix"] = False
    # A small pool group never repeats a name (Mockuper v4.6 `pool_spread`): 2 PIX names for 2 PIX rows repeated half of the time, audit RED D05
    # on payments__PaymentMethod (gym-sol, repair-shop-sol, 2026-12-15). Only a row that would repeat changes; the member drafts predate the key.
    cfg["pool_spread"] = True
    pseudo = {"pack": brief["metaPack"].split("@")[0], "cfg": cfg}
    cfg["openapi"]["exclude_paths"] = sd.extra_excludes([pseudo] + list(entries), builtin_routes)[pseudo["pack"]]
    ident_doc = sd.merge_identities(core)
    off_chain = sorted({t for chain in brief.get("chains") or [] for t in chain if t not in out_tables})
    report = {"tables": len(out_tables), "dropped": dropped, "trimmed": trimmed, "chainTablesOutside": off_chain,
              "createdByAdmin": sorted(created_by_admin),
              "rows": {t: s.get("rows", "per_parent") for t, s in out_tables.items()}}
    return cfg, ident_doc, report


def _builtin_routes(statuses: list[dict], api_docs: dict) -> list[str]:
    routes = [r for e in statuses if e["status"] == "builtin" for r in sd._creatable_routes(api_docs, e["pack"])]
    return routes + [r for r in sd.WORKSHOP_ROUTES if r in (api_docs.get("paths") or {})]


def fit_plan(root: Path, pack_id: str, yaml_path: Path, api_docs: dict, plan_text: str, budget_tokens: int) -> list[str] | None:
    """The tables to keep when the plan of the L1 part in `yaml_path` is over the budget (see choose_keep), else None."""
    tables = sd._yaml().safe_load(Path(yaml_path).read_text(encoding="utf-8")).get("tables") or {}
    return choose_keep(tables, plan_text, load_brief(root, pack_id).get("chains") or [], api_docs, budget_tokens)


def chain_tables_cut(root: Path, pack_id: str, yaml_path: Path, keep: list[str]) -> list[str]:
    """The tables of the brief's chains that the L1 part in `yaml_path` holds and `keep` would drop. The seed never cuts these
    (owner 2026-12-13): a story with half a chain is what the audit flags RED, and the redraft that follows spends the budget twice."""
    tables = sd._yaml().safe_load(Path(yaml_path).read_text(encoding="utf-8")).get("tables") or {}
    kept = set(keep)
    chains = load_brief(root, pack_id).get("chains") or []
    return list(dict.fromkeys(t for chain in chains for t in chain if t in tables and t not in kept))


def make_draft_app(root: Path, pack_dir: Path, work: Path, api_docs: dict, finder, say=print, keep: list[str] | None = None) -> dict:
    """Write work/mockuper.yaml and work/identities.json of the app's L1 part (seed's draft step for a meta-pack). Returns the report."""
    yaml = sd._yaml()
    pack_doc = json.loads((Path(pack_dir) / "pack.json").read_text(encoding="utf-8"))
    if not sd.is_solution(pack_doc):
        raise AppSeedError(f"{pack_doc.get('pack')} is not a meta-pack (it has concepts of its own): seed it as a pack")
    brief = load_brief(root, pack_doc["pack"])
    statuses = sd.resolve_members(pack_doc, finder)
    lacking = [f"{e['pack']}@{e['version']}" for e in statuses if e["status"] == "needs-demo"]
    if lacking:
        raise AppSeedError(f"{len(lacking)} member(s) have concepts and no demo/: {', '.join(lacking[:6])} -- seed them first")
    members = [sd._read_member(e) for e in statuses if e["status"] == "has-demo"]
    cfg, ident, report = build_l1(brief, members, api_docs, _builtin_routes(statuses, api_docs), keep)
    header = (f"# L1 part of {pack_doc['pack']}: made by npdev_seed_app from the brief and the drafts of {', '.join(brief['corePacks'])}.\n"
              "# The author runs Mockuper once with the AI and exports the answers to demo/cache; nothing here is seed data.\n")
    work = Path(work)
    work.mkdir(parents=True, exist_ok=True)
    (work / "mockuper.yaml").write_text(header + yaml.safe_dump(cfg, sort_keys=False, allow_unicode=True, width=10_000), encoding="utf-8", newline="\n")
    (work / "identities.json").write_text(json.dumps(ident, indent=2) + "\n", encoding="utf-8", newline="\n")
    say(f"    L1: {report['tables']} core table(s)" + (f" ({len(report['trimmed'])} cut to fit the budget)" if report["trimmed"] else "")
        + f"; {len(ident['identities'])} identities; chain tables outside the part: {report['chainTablesOutside'] or 'none'}")
    return report
