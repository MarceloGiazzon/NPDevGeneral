#!/usr/bin/env python3
"""Workshop rung 'populated' for a SOLUTION: a meta-pack whose `packs[]` are other packs and that ships no demo/ of its own.

A solution is seeded from the demo/ folders of its members, with ZERO AI calls. Mockuper's `run -c a.yaml -c b.yaml` (M18, 2026-12-06)
keeps every part's own cache keys, so each member's cached answers are replayed against ONE app that holds all the members:

    1. load_solution_demo   (before the app boots) reads every member's demo/, unions the identities the app must be started with,
                            and refuses what cannot be replayed (a member that needs a demo and has none, clashing identities, a
                            cache entry two members hold with different bytes, models that disagree on what enters a cache key)
    2. prepare              (after the app is up) writes, under the run folder, one yaml per member (its own yaml + the extra
                            `openapi.exclude_paths` the SUM's /v3/api-docs needs), the merged cache and the merged providers

What goes wrong without care, measured on the 31 solutions (2026-12-06):
  * a table several members declare is created by the FIRST `-c` that has it, and the later parts' foreign keys can only point at ITS
    rows: a UNIQUE reference needs as many target rows as it has rows (small-factory: mrp `contacts__Organization` rows 1 before sales
    rows 5 -> 8 UNIQUE violations). owner_first_order puts the member that declares the most rows of a table before the others.
  * the document of the sum has routes no single member's own document had: each member's yaml excludes the routes of the others.

PyYAML is needed here (the members' yamls are read and written as data); without it the rung is skipped, never failed. The run only
ever targets the throwaway app (npdev_pack_populate refuses any other host). English/ASCII only.
"""

from __future__ import annotations

import copy
import hashlib
import json
import shutil
from pathlib import Path

import npdev_pack_populate as pop

BUILTIN_PACKS = ("identity", "workspace", "tracing")   # administrator-only concepts every app has: no demo, never seeded, routes excluded
FLOWS_GLOB = "/api/v1/flows/*"
FLOWS_PREFIX = "/api/v1/flows/"
# The workshop consumer adds a `Probe` concept of its own to every app. A part replayed with that route in the document misses the cache
# (barbershop-sol, 2026-12-06, dry-run exit 4 on pool.v1|contacts__Organization|legalName; exit 0 once the route is out), so it is
# excluded from every member like a built-in pack's routes. A pack's own demo never needed this: it is replayed alone.
WORKSHOP_ROUTES = ("/api/concepts/probes",)
MEMBERS_DIR = "members"
MERGED_PROVIDERS = "providers.merged.yaml"
SUMMARY_FILE = "solution.json"
ADMIN_FIRST = "admin"   # Mockuper's default identity is the first one listed


class SolutionDemoUnavailable(Exception):
    """The rung cannot be climbed for this solution (no PyYAML, a member without demo/, members that disagree): skipped."""


def _yaml():
    try:
        import yaml
    except ImportError as exc:
        raise SolutionDemoUnavailable("PyYAML is not installed, and a solution's member yamls are read and written as data") from exc
    return yaml


def _canon(value) -> str:
    return json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":"))


def is_solution(pack_doc: dict) -> bool:
    """A meta-pack: it lists packs and declares no concept of its own."""
    return bool(pack_doc.get("packs")) and not pack_doc.get("concepts")


# ---------------------------------------------------------------------------- the members

def resolve_members(pack_doc: dict, finder) -> list[dict]:
    """Each `packs[]` entry resolved through `finder(pack id) -> pack.json path | None` (the finder that composes the app, so these ARE the
    versions in the app). status: builtin | has-demo | concept-free | needs-demo."""
    out = []
    for dep in pack_doc.get("packs", []):
        pack_id = dep["pack"]
        path = finder(pack_id)
        if path is None:
            raise SolutionDemoUnavailable(f"member {pack_id} was not found next to the solution")
        doc = json.loads(Path(path).read_text(encoding="utf-8"))
        folder = Path(path).parent
        entry = {"pack": pack_id, "version": doc.get("version"), "dir": folder}
        if pack_id in BUILTIN_PACKS:
            entry["status"] = "builtin"
        elif pop.demo_dir(folder) is not None:
            problems = pop.static_problems(folder)
            if problems:
                raise SolutionDemoUnavailable(f"member {pack_id}@{entry['version']}: {problems[0]}")
            entry["status"] = "has-demo"
        elif not doc.get("concepts"):
            entry["status"] = "concept-free"
        else:
            entry["status"] = "needs-demo"
        out.append(entry)
    return out


def _read_member(entry: dict) -> dict:
    yaml = _yaml()
    folder = pop.demo_dir(entry["dir"])
    cfg = yaml.safe_load((folder / pop.CONFIG_FILE).read_text(encoding="utf-8")) or {}
    ident = json.loads((folder / pop.IDENTITIES_FILE).read_text(encoding="utf-8"))
    providers_file = folder / pop.CACHE_DIR / "providers.yaml"
    providers = (yaml.safe_load(providers_file.read_text(encoding="utf-8")) or None) if providers_file.is_file() else None
    return {**entry, "demo": folder, "cfg": cfg, "ident": ident, "providers": providers}


def _tables(member: dict) -> dict:
    return member["cfg"].get("tables") or {}


def _mapped_paths(member: dict) -> set[str]:
    api = ((member["cfg"].get("output") or {}).get("api") or {})
    return {spec["path"] for spec in (api.get("tables") or {}).values() if isinstance(spec, dict) and spec.get("path")}


def _excluded(member: dict) -> list[str]:
    return list((member["cfg"].get("openapi") or {}).get("exclude_paths") or [])


# ---------------------------------------------------------------------------- merging

def owner_first_order(members: list[dict]) -> tuple[list[dict], bool]:
    """A member may come next only if, for every table nobody placed has yet, it declares the MOST rows of that table (a table sized per
    parent counts as the most; a tie lets either go first). Returns (members in replay order, True if no order satisfies that and the
    original order was kept)."""
    n = len(members)
    tables_of = [_tables(m) for m in members]

    def rows_of(i: int, key: str) -> int:
        rows = (tables_of[i][key] or {}).get("rows")
        return rows if isinstance(rows, int) else 10 ** 6   # per_parent: as many as its parents need

    best = {k: max(rows_of(i, k) for i in range(n) if k in tables_of[i]) for k in {k for t in tables_of for k in t}}
    order: list[int] = []
    placed: set[int] = set()
    owned: set[str] = set()
    while len(order) < n:
        ready = [i for i in range(n) if i not in placed and all(rows_of(i, k) == best[k] for k in tables_of[i] if k not in owned)]
        if not ready:
            return list(members), True
        order.append(ready[0])
        placed.add(ready[0])
        owned.update(tables_of[ready[0]])
    return [members[i] for i in order], False


def merge_identities(members: list[dict]) -> dict:
    """The union of the members' demo/identities.json (demo.schema.json shape), admin first. A name two members share must carry the same
    role and the same key variable; one variable may belong to one name only."""
    by_name: dict[str, dict] = {}
    problems: list[str] = []
    targets = sorted({m["ident"].get("targetUrlEnv") for m in members})
    if len(targets) > 1:
        problems.append(f"the members read the app URL from different variables {targets}")
    for m in members:
        for ident in m["ident"]["identities"]:
            have = by_name.setdefault(ident["name"], dict(ident))
            if have.get("role") != ident.get("role"):
                problems.append(f"identity '{ident['name']}' is {have.get('role')} in one member and {ident.get('role')} in {m['pack']}")
            elif have.get("keyEnv") != ident.get("keyEnv"):
                problems.append(f"identity '{ident['name']}' uses {have.get('keyEnv')} in one member and {ident.get('keyEnv')} in {m['pack']}")
    owner: dict[str, str] = {}
    for name, ident in by_name.items():
        if owner.setdefault(ident.get("keyEnv"), name) != name:
            problems.append(f"identities '{owner[ident.get('keyEnv')]}' and '{name}' share the key variable {ident.get('keyEnv')}")
    if problems:
        raise SolutionDemoUnavailable("the members' identities clash: " + "; ".join(problems[:4]))
    names = sorted(by_name, key=lambda n: n != ADMIN_FIRST)   # stable: admin first, the rest in the members' order
    return {"schemaVersion": members[0]["ident"].get("schemaVersion"), "targetUrlEnv": targets[0], "identities": [by_name[n] for n in names]}


def merge_providers(members: list[dict]) -> dict | None:
    """The union of the members' exported cache/providers.yaml: the models that can answer the cached entries. One model id must agree
    across members on what enters a cache key (capabilities, reasoning_effort); None when no member exported one."""
    providers: dict[str, dict] = {}
    problems: list[str] = []
    defaults = routing = None
    seen = False
    for m in members:
        doc = m["providers"]
        if not doc:
            continue
        if not seen:
            defaults, routing, seen = doc.get("defaults"), doc.get("routing"), True
        elif _canon((doc.get("defaults") or {}).get("temperature")) != _canon((defaults or {}).get("temperature")):
            problems.append(f"{m['pack']} caches answers with another temperature")
        for p in doc.get("providers") or []:
            # every provider-level key travels (a keyless provider such as Kilo has `keyless: true` and NO api_key_env: dropping it made
            # the merged file invalid, 2026-12-07); the older yamls carry name, base_url and api_key_env only
            cur = providers.setdefault(p["name"], {**{k: v for k, v in p.items() if k != "models"}, "models": {}})
            for model in p.get("models") or []:
                have = cur["models"].get(model["id"])
                if have is None:
                    cur["models"][model["id"]] = copy.deepcopy(model)
                    continue
                for field in ("capabilities", "reasoning_effort"):
                    if _canon(have.get(field)) != _canon(model.get(field)):
                        problems.append(f"model {p['name']}/{model['id']}: {field} differs in {m['pack']}")
                roles = list(have.get("roles") or [])
                roles.extend(r for r in model.get("roles") or [] if r not in roles)
                if roles:
                    have["roles"] = roles
    if problems:
        raise SolutionDemoUnavailable("the members' cached answers cannot share one providers file: " + "; ".join(problems[:4]))
    if not providers:
        return None
    return {"schema_version": 2, "providers": [{**{k: v for k, v in p.items() if k != "models"}, "models": list(p["models"].values())} for p in providers.values()],
            "routing": routing, "defaults": defaults}


def check_cache(members: list[dict]) -> list[Path]:
    """Every cache/*.json of every member, once. The same file name with different bytes in two members is a clash: a key is the hash of the
    whole prompt, so equal names are equal questions and must hold equal answers."""
    seen: dict[str, tuple[str, str]] = {}
    files: list[Path] = []
    for m in members:
        for f in sorted((m["demo"] / pop.CACHE_DIR).glob("*.json")):
            digest = hashlib.sha256(f.read_bytes()).hexdigest()
            if f.name in seen:
                if seen[f.name][0] != digest:
                    raise SolutionDemoUnavailable(f"cache entry {f.name} has different bytes in {seen[f.name][1]} and {m['pack']}")
                continue
            seen[f.name] = (digest, m["pack"])
            files.append(f)
    return files


# ---------------------------------------------------------------------------- the two steps the workshop calls

def load_solution_demo(pack_dir: Path, finder) -> dict | None:
    """None when this pack is not a solution. Otherwise the same shape as pop.load_demo plus `solution` (the parts, in replay order):
    everything the workshop needs BEFORE the app boots. Raises SolutionDemoUnavailable.

    A meta-pack with a demo/ of its own (seed plan 2026-12-07, layer L1: the app's own story, made by Mockuper from a brief) replays that
    demo FIRST, then its members' demos: the tables the L1 part holds are created once, by it, and the members complete the rest. The L1
    part is placed first by rule, not by row counts, so a member with a per-parent table can never push it back."""
    pack_doc = json.loads((Path(pack_dir) / "pack.json").read_text(encoding="utf-8"))
    if not is_solution(pack_doc):
        return None
    entries = resolve_members(pack_doc, finder)
    lacking = [f"{e['pack']}@{e['version']}" for e in entries if e["status"] == "needs-demo"]
    if lacking:
        raise SolutionDemoUnavailable(f"{len(lacking)} member(s) have concepts and no demo/ yet: {', '.join(lacking[:6])}")
    members = [_read_member(e) for e in entries if e["status"] == "has-demo"]
    layer = None
    if pop.demo_dir(Path(pack_dir)) is not None:
        problems = pop.static_problems(Path(pack_dir))
        if problems:
            raise SolutionDemoUnavailable(f"the app's own demo/: {problems[0]}")
        layer = _read_member({"pack": pack_doc["pack"], "version": pack_doc.get("version"), "dir": Path(pack_dir), "status": "own"})
    if not members and layer is None:
        raise SolutionDemoUnavailable("no member has a demo/ to replay")
    parts = ([layer] if layer else []) + members
    ident = merge_identities(parts)
    merge_providers(parts)
    check_cache(parts)
    ordered, cycle = owner_first_order(members) if members else ([], False)
    return {"folder": Path(pack_dir) / pop.DEMO_DIR, "targetUrlEnv": ident["targetUrlEnv"], "identities": ident["identities"],
            "solution": {"members": ([layer] if layer else []) + ordered, "builtin": [e["pack"] for e in entries if e["status"] == "builtin"],
                         "ownerOrderCycle": cycle, "ownLayer": layer["pack"] if layer else None,
                         "skipped": [{"pack": e["pack"], "status": e["status"]} for e in entries if e["status"] in ("concept-free",)]}}


def _creatable_routes(api_docs: dict, pack_id: str) -> list[str]:
    prefix = "/api/concepts/" + pack_id.replace("-", "_") + "_"
    return sorted(p for p, ops in (api_docs.get("paths") or {}).items()
                  if p.startswith(prefix) and "post" in ops and "{" not in p and not p.endswith("/batch"))


def _maps_a_flow_route(member: dict) -> bool:
    return any(p.startswith(FLOWS_PREFIX) for p in _mapped_paths(member))


def extra_excludes(members: list[dict], builtin_routes: list[str]) -> dict[str, list[str]]:
    """Per member: the routes the document of the SUM has that the member's own document did not. The union of what every member excluded
    or maps, plus the built-in packs' routes, minus what the member already excludes or maps itself.

    A flow's execute route (`/api/v1/flows/<name>/execute`) is an action, never a table to seed, and the sum's document has the flows of
    EVERY member, so every part excludes the glob. The members drafted before the draft generator wrote it (56 of 173 demos, among them
    cost-centers and time-clock) do not have it: the other member's flow became one more table of THEIR filtered schema, the classification
    prompt changed, and `--cache-only` missed (back-office, 2026-12-07, Mockuper's RETORNO_M19). Only a part that SEEDS a flow route keeps it."""
    union: set[str] = set(builtin_routes)
    for m in members:
        union |= set(_excluded(m)) | _mapped_paths(m)
    union.discard(FLOWS_GLOB)
    extras: dict[str, list[str]] = {}
    for m in members:
        own, mapped = set(_excluded(m)), _mapped_paths(m)
        wanted = {r for r in union if r not in own and r not in mapped}
        if FLOWS_GLOB not in own and not _maps_a_flow_route(m):
            wanted.add(FLOWS_GLOB)
        extras[m["pack"]] = sorted(wanted)
    return extras


def prepare(demo: dict, api_docs: dict, out: Path) -> dict:
    """Write, under `out`, what `mockuper run -c m1 -c m2 ...` needs and return the demo the populate rung runs with:
    `configs` (one yaml per member, in replay order), `cacheDir` (merged) and `providers` (merged, or None). Nothing leaves `out`."""
    yaml = _yaml()
    info = demo["solution"]
    members = info["members"]
    out = Path(out)
    folder = out / MEMBERS_DIR
    folder.mkdir(parents=True, exist_ok=True)
    builtin_routes = [r for pack_id in info["builtin"] for r in _creatable_routes(api_docs, pack_id)]
    builtin_routes += [r for r in WORKSHOP_ROUTES if r in (api_docs.get("paths") or {})]
    extras = extra_excludes(members, builtin_routes)
    configs: list[Path] = []
    for order, m in enumerate(members, 1):
        cfg = copy.deepcopy(m["cfg"])
        openapi = cfg.setdefault("openapi", {})
        have = list(openapi.get("exclude_paths") or [])
        openapi["exclude_paths"] = have + [r for r in extras[m["pack"]] if r not in have]
        path = folder / f"{order:02d}-{m['pack']}.yaml"
        path.write_text(yaml.safe_dump(cfg, sort_keys=False, allow_unicode=True, width=10_000), encoding="utf-8", newline="\n")
        configs.append(path)
    cache = out / pop.CACHE_DIR
    cache.mkdir(exist_ok=True)
    for f in check_cache(members):
        shutil.copy2(f, cache / f.name)
    providers = merge_providers(members)
    providers_path = None
    if providers is not None:
        providers_path = out / MERGED_PROVIDERS
        providers_path.write_text(yaml.safe_dump(providers, sort_keys=False, allow_unicode=True, width=10_000), encoding="utf-8", newline="\n")
    summary = {"members": [{"pack": m["pack"], "version": m["version"], "extraExcludePaths": len(extras[m["pack"]])} for m in members],
               "builtinRoutes": len(builtin_routes), "mergedCacheEntries": len(list(cache.glob("*.json"))), "ownerOrderCycle": info["ownerOrderCycle"]}
    (out / SUMMARY_FILE).write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    return {**demo, "configs": configs, "cacheDir": cache, "providers": providers_path}
