#!/usr/bin/env python3
"""Draft a pack's `demo/` (identities.json + mockuper.yaml) from what the pack already declares. Stdlib only, no network.

The pilot (accounting-br 1.0.1) showed how much of `demo/mockuper.yaml` is mechanical: who the data is created as, which routes
create which concept, which fields the server owns (rollups, stamped owner), how many rows. This module derives exactly that,
from three sources, and leaves the part that needs judgement to the author (and to Mockuper's AI, which writes the cache):

    pack.json   concepts, fields (unique, required, reference, defaultExpression), rollups
    probes      who may create each concept: a POST that expects 201, and the role of the identity that made it
    api-docs    the running app's saved /v3/api-docs: the POST route of each concept and its lifecycle (x-npdev-lifecycle)

What it does NOT decide (the draft says so in `notes`): which AI hint makes a column read well, a seed whose structure the pack
accepts, and any rule between two columns (debit differs from credit). The first load with the AI reveals those.

`draft(...)` is pure; the workshop calls `write(...)` to put the files in a run folder, never in the pack.
"""

from __future__ import annotations

import json
import re
from pathlib import Path

SCHEMA_VERSION = "npdev-pack-demo.v1"
TARGET_URL_ENV = "TARGET_API_URL"
ROOT_ROWS = 10          # rows of a concept nobody else points at
PARENT_ROWS = 8         # rows of a concept other concepts of the pack point at
FOREIGN_ROWS = 5        # rows of another pack's concept the pack points at (it must exist for the reference to resolve)
CHILD_PER_PARENT = (1, 3)
MAX_PER_ROLE = 2        # identities per role (two clerks show that each sees only their own rows)
ADMIN = "ADMIN"
BRAZIL_MARKERS = ("-br", "cep", "cpf", "cnpj", "pix", "boleto", "nfe", "lgpd", "tiss", "condo")


def _slug(text: str) -> str:
    return re.sub(r"[^a-z0-9]+", "", text.lower())


def _env_name(role: str, index: int) -> str:
    return "DEMO_" + re.sub(r"[^A-Z0-9]+", "_", role.upper()).strip("_") + ("" if index == 1 else f"_{index}") + "_KEY"


def _quote(text: str) -> str:
    return json.dumps(text, ensure_ascii=True)


def _flow(value) -> str:
    """A YAML flow value (JSON is valid YAML): scalars, lists and small maps on one line."""
    return json.dumps(value, ensure_ascii=True)


def _last_segment(path: str) -> str:
    return path.rstrip("/").rsplit("/", 1)[-1]


def concept_table_names(pack_doc: dict) -> list[str]:
    return [c["name"] for c in pack_doc.get("concepts", [])]


def table_key(pack_id: str, concept: str) -> str:
    """The name Mockuper gives a table read from the OpenAPI: the schema component, `<pack>__<Concept>`."""
    return f"{pack_id}__{concept}"


def creators_from_probes(probe_docs: list[dict]) -> dict[str, set[str]]:
    """{route last segment: roles that created a row there with a 201}. ADMIN counts like any role; a user with no role is ignored."""
    found: dict[str, set[str]] = {}
    for doc in probe_docs:
        roles = {u["name"]: str(u.get("role") or "").upper() for u in doc.get("users", []) if isinstance(u, dict) and u.get("name")}
        for step in doc.get("steps", []):
            if str(step.get("method", "")).upper() != "POST" or (step.get("expect") or {}).get("status") != 201:
                continue
            role = roles.get(step.get("as") or "", "")
            path = str(step.get("path") or "")
            if role and path and not path.rstrip("/").endswith("/batch"):
                found.setdefault(_last_segment(path), set()).add(role)
    return found


def identities_for(creators: dict[str, set[str]], probe_docs: list[dict], wanted_roles: set[str]) -> list[dict]:
    """One identity per wanted role, two for a role the probes use with two users (each clerk sees only their own rows)."""
    users_per_role: dict[str, set[str]] = {}
    for doc in probe_docs:
        for user in doc.get("users", []):
            role = str(user.get("role") or "").upper() if isinstance(user, dict) else ""
            if role:
                users_per_role.setdefault(role, set()).add(user.get("name"))
    out: list[dict] = []
    for role in sorted(wanted_roles):
        count = min(MAX_PER_ROLE, max(1, len(users_per_role.get(role, ()))))
        for index in range(1, count + 1):
            out.append({"name": _slug(role) + ("" if index == 1 else str(index)), "role": role, "keyEnv": _env_name(role, index)})
    return out


def _post_routes(api_docs: dict) -> dict[str, str]:
    """{table key: POST route} from the operation ids `create<table>` of the app's api-docs."""
    routes: dict[str, str] = {}
    for path, ops in (api_docs.get("paths") or {}).items():
        post = ops.get("post") if isinstance(ops, dict) else None
        if post and "{" not in path and not path.rstrip("/").endswith("/batch"):
            op = str(post.get("operationId") or "")
            if op.startswith("create"):
                routes[op[len("create"):]] = path
    return routes


def _lifecycle(api_docs: dict, table: str) -> dict | None:
    schema = ((api_docs.get("components") or {}).get("schemas") or {}).get(table) or {}
    life = schema.get("x-npdev-lifecycle")
    return life if isinstance(life, dict) and life.get("transitions") else None


def _concept_facts(pack_id: str, concept: dict, own: set[str]) -> dict:
    fields = concept.get("fields", [])
    rollups = [r["field"] for r in concept.get("rollups", []) if isinstance(r, dict) and r.get("field")]
    stamped = [f["name"] for f in fields if "$user" in str(f.get("defaultExpression") or "")]
    unique = [f["name"] for f in fields if f.get("unique")]
    refs = []
    for f in fields:
        target = ((f.get("reference") or {}).get("target") or "") if f.get("type") == "reference" else ""
        if target:
            refs.append({"field": f["name"], "required": bool(f.get("required")),
                         "pack": target.split("::")[0] if "::" in target else pack_id,
                         "concept": target.split("::")[-1]})
    domain = {f["name"]: f["domainType"] for f in fields if f.get("domainType")}
    return {"name": concept["name"], "fields": [f["name"] for f in fields], "rollups": rollups, "stamped": stamped,
            "unique": unique, "refs": refs, "domain": domain}


def _example_values(api_docs: dict, table: str, unique: list[str]) -> dict[str, list]:
    """{column: the examples of its domain type} (`x-npdev-examples` in the api-docs): values the server accepts by construction, so
    Mockuper picks from them instead of inventing a PixKey or a CEP it can only learn the shape of from a 422, and spends no AI.
    A UNIQUE column is left out: a short list could not fill it without repeats."""
    props = ((((api_docs.get("components") or {}).get("schemas") or {}).get(table) or {}).get("properties")) or {}
    return {col: list(prop["x-npdev-examples"]) for col, prop in props.items()
            if col not in unique and isinstance(prop.get("x-npdev-examples"), list) and prop["x-npdev-examples"]}


LONG_TEXT = 512   # a column this long is a payload or a note, not something a person reads closely: the AI gains nothing, costs tokens


def _long_text_local(api_docs: dict, table: str, taken: set[str]) -> dict[str, str]:
    """{column: Faker provider} for free-text columns of 512+ characters (payments PixCharge.brCode, a Pix copy-and-paste payload): the
    AI's answer for such a column is often refused by Mockuper ("invalid response after retry"), and a sentence does as well."""
    props = ((((api_docs.get("components") or {}).get("schemas") or {}).get(table) or {}).get("properties")) or {}
    return {col: "sentence" for col, prop in props.items()
            if col not in taken and prop.get("type") == "string" and not (prop.get("format") or prop.get("enum") or prop.get("readOnly"))
            and isinstance(prop.get("maxLength"), int) and prop["maxLength"] >= LONG_TEXT}


def _unique_local(api_docs: dict, table: str, unique: list[str], hinted: set[str]) -> dict[str, str]:
    """{column: Faker provider} for the free-text columns the pack declares UNIQUE: Mockuper stops the whole run when the AI repeats a
    value ("only 1 distinct value of 2 needed", payments PaymentMethod.code), and a code reads fine as a number. A column that also
    has an exact size keeps its AI hint (a Faker number would not fit the size): the author sees it in the notes."""
    props = ((((api_docs.get("components") or {}).get("schemas") or {}).get(table) or {}).get("properties")) or {}
    out: dict[str, str] = {}
    for col in unique:
        prop = props.get(col) or {}
        if prop.get("type") != "string" or prop.get("format") or prop.get("enum") or prop.get("readOnly") or col in hinted:
            continue
        high = prop.get("maxLength")
        out[col] = "ean8" if not high or high >= 8 else "word"
    return out


def _length_hints(api_docs: dict, table: str, domain: dict[str, str]) -> dict[str, str]:
    """{column: AI hint} for the text columns the server holds to a MINIMUM length: Mockuper respects maxLength (it reads it from the
    api-docs) but not minLength, so it writes "01001" for a CEP the server wants in 8 characters. The hint says the exact size."""
    props = ((((api_docs.get("components") or {}).get("schemas") or {}).get(table) or {}).get("properties")) or {}
    hints: dict[str, str] = {}
    for col, prop in props.items():
        low, high = prop.get("minLength"), prop.get("maxLength")
        if not isinstance(low, int) or low < 2 or prop.get("type") != "string" or prop.get("readOnly"):
            continue
        size = f"exactly {low} characters" if low == high else f"between {low} and {high} characters" if high else f"at least {low} characters"
        kind = f"a valid {domain[col]} value, " if col in domain else "a value of "
        hints[col] = f"{kind}{size}"
    return hints


def _distribute(total: int, identities: list[str]) -> dict[str, int]:
    """Split `total` rows over the identities, the first ones taking the remainder (so the sum is exact)."""
    base, extra = divmod(total, len(identities))
    return {name: base + (1 if i < extra else 0) for i, name in enumerate(identities)}


def draft(pack_doc: dict, probe_docs: list[dict], api_docs: dict) -> dict:
    """{"identities": <identities.json doc>, "yaml": <mockuper.yaml text>, "notes": [what the author must still decide]}."""
    pack_id = pack_doc["pack"]
    version = pack_doc.get("version", "")
    notes: list[str] = []
    own = {c["name"] for c in pack_doc.get("concepts", [])}
    facts = {c["name"]: _concept_facts(pack_id, c, own) for c in pack_doc.get("concepts", [])}
    routes = _post_routes(api_docs)
    creators = creators_from_probes(probe_docs)

    # which concepts are loaded: the pack's own with a route, plus the other packs' concepts they must point at
    foreign: dict[str, str] = {}   # table key -> concept name (another pack's), referenced by a required reference of an own concept
    for f in facts.values():
        for ref in f["refs"]:
            if ref["pack"] != pack_id and ref["required"]:
                foreign[table_key(ref["pack"], ref["concept"])] = ref["concept"]
    tables = [table_key(pack_id, name) for name in facts if table_key(pack_id, name) in routes]
    missing = [name for name in facts if table_key(pack_id, name) not in routes]
    if missing:
        notes.append(f"no create route in the app's api-docs for: {', '.join(missing)} (read-only or not exposed): left out")
    foreign_tables = sorted(t for t in foreign if t in routes)
    for t in sorted(set(foreign) - set(foreign_tables)):
        notes.append(f"{t} is referenced but has no create route: its rows cannot be made, so references to it stay empty")

    def roles_for(table: str) -> list[str]:
        roles = creators.get(_last_segment(routes[table]), set())
        non_admin = sorted(r for r in roles if r != ADMIN)
        return non_admin or [ADMIN]

    wanted: set[str] = set()
    for t in tables + foreign_tables:
        wanted.update(roles_for(t))
        if not creators.get(_last_segment(routes[t])):
            notes.append(f"{t}: no probe creates a row there, so the demo creates it as ADMIN (check that a real role may)")
    for t in tables:   # a transition made by a role no creator has still needs an identity of that role
        life = _lifecycle(api_docs, t)
        if life:
            for tr in life["transitions"]:
                roles = [r for r in tr.get("roles", []) if r]
                if roles and not set(roles) & wanted:
                    wanted.add(sorted(r for r in roles if r != ADMIN)[0] if [r for r in roles if r != ADMIN] else ADMIN)
    identities = identities_for(creators, probe_docs, wanted)
    by_role: dict[str, list[str]] = {}
    for ident in identities:
        by_role.setdefault(ident["role"], []).append(ident["name"])

    pointed_at = {table_key(ref["pack"], ref["concept"]) for f in facts.values() for ref in f["refs"]}
    parent_of: dict[str, str] = {}
    for name, f in facts.items():
        key = table_key(pack_id, name)
        for ref in f["refs"]:
            if ref["required"] and ref["pack"] == pack_id and ref["concept"] != name and ref["concept"] in facts:
                parent_of[key] = table_key(pack_id, ref["concept"])
                break

    locale = "pt_BR" if any(m in pack_id for m in BRAZIL_MARKERS) else "en_US"
    description = re.sub(r"\s+", " ", str(pack_doc.get("description") or pack_id)).strip()
    summary = re.sub(r"\s+", " ", str((pack_doc.get("metadata") or {}).get("summary") or description)).strip().rstrip(".")
    demand = (f"Demo data for the {pack_id} pack: {summary[0].lower() + summary[1:] if summary else pack_id}. "
              f"A small, believable set of records that shows each concept in use, some records at each stage of their life"
              f"{', texts in Brazilian Portuguese' if locale == 'pt_BR' else ''}.")

    lines: list[str] = [
        f"# Demo data for {pack_id} {version}: DRAFT made by npdev_pack_demo_draft from the pack, its probes and the app's api-docs.",
        "# The author runs Mockuper once with the AI, adjusts what reads badly (hints, seed), and exports the answers to demo/cache.",
        "schema_version: 2",
        "schema: {openapi: api-docs.json}   # the workshop passes the app's saved /v3/api-docs with --openapi",
        "",
        "demand: " + _quote(demand),
        "seed: 7",
        f"locale: {locale}",
        'period: "2026-01-01/2026-11-15"',
        "cache_dir: cache",
        "",
        "openapi:",
        "  ref_extensions: [x-npdev-ref]",
        "  lifecycle_extensions: [x-npdev-lifecycle]",
        "  ref_description_patterns: ['^id of (\\S+)$']",
        "",
        "tables:",
    ]
    output_tables: list[str] = []
    for table in foreign_tables + tables:
        is_foreign = table in foreign_tables
        concept = foreign[table] if is_foreign else table.split("__", 1)[1]
        f = facts.get(concept) if not is_foreign else None
        life = None if is_foreign else _lifecycle(api_docs, table)
        child_of = parent_of.get(table)
        lines.append(f"  {table}:")
        if child_of:
            lines.append(f"    per_parent: {{{child_of}: {{min: {CHILD_PER_PARENT[0]}, max: {CHILD_PER_PARENT[1]}}}}}")
        else:
            rows = FOREIGN_ROWS if is_foreign else (PARENT_ROWS if table in pointed_at else ROOT_ROWS)
            lines.append(f"    rows: {rows}")
        if f and f["unique"]:
            lines.append("    unique: " + _flow(f["unique"]))
        server_owned = (f["rollups"] + f["stamped"]) if f else []
        examples = _example_values(api_docs, table, f["unique"] if f else [])
        hints = {c: h for c, h in _length_hints(api_docs, table, f["domain"] if f else {}).items() if c not in examples}
        local_unique = _unique_local(api_docs, table, f["unique"] if f else [], set(hints))
        local_unique.update(_long_text_local(api_docs, table, set(examples) | set(hints) | set(local_unique)))
        for col in (f["unique"] if f else []):
            if col in hints:
                notes.append(f"{table}.{col} is unique AND has an exact size: the AI writes it, and may repeat a value (Mockuper then stops)")
        if server_owned or hints or local_unique or examples:
            lines.append("    columns:")
            for col in server_owned:
                why = "a rollup: the server computes it" if col in f["rollups"] else "stamped by the server with the caller"
                lines.append(f"      {col}: {{strategy: local, null_rate: 1}}   # {why} (never sent)")
            for col, values in examples.items():
                lines.append(f"      {col}: {{values: {_flow(values)}}}   # the examples of the field's domain type")
            for col, provider in local_unique.items():
                lines.append(f"      {col}: {{strategy: local, faker: {provider}}}   # unique or very long text: made locally, never by the AI")
            for col, hint in hints.items():
                lines.append(f"      {col}: {{strategy: llm_rows, hint: {_quote(hint)}}}   # the server refuses a shorter value; Mockuper only knows maxLength")
        output_tables.append(table)

    lines += ["", "output:", "  api:", f"    base_url_env: {TARGET_URL_ENV}", "    rps: 20", "    identities:"]
    for ident in identities:
        lines.append(f"      {ident['name']}: {{type: header, header_name: X-Api-Key, value_env: {ident['keyEnv']}, roles: [{ident['role']}]}}")
    lines.append("    tables:")
    for table in output_tables:
        is_foreign = table in foreign_tables
        route = routes[table]
        roles = roles_for(table)
        names = [n for r in roles for n in by_role.get(r, [])] or [identities[0]["name"]]
        concept = foreign[table] if is_foreign else table.split("__", 1)[1]
        f = facts.get(concept) if not is_foreign else None
        life = None if is_foreign else _lifecycle(api_docs, table)
        child_of = parent_of.get(table)
        server_owned = (f["rollups"] + f["stamped"]) if f else []
        parts = [f"path: {route}"]
        if child_of and f and f["stamped"] and child_of in routes and set(roles_for(child_of)) <= set(roles):
            parts.append(f"as_parent: {child_of}")   # an owner-scoped child is added by whoever made its parent (who may create it too)
        else:
            rows = FOREIGN_ROWS if is_foreign else (None if child_of else (PARENT_ROWS if table in pointed_at else ROOT_ROWS))
            if rows is None:
                rows = ROOT_ROWS
            parts.append("as: {" + ", ".join(f"{k}: {v}" for k, v in _distribute(rows, names).items()) + "}")
        if f and server_owned and not life:
            parts.append("omit: " + _flow(server_owned))
        if life and f:
            lines.append(f"      {table}:")
            for p in parts:
                lines.append(f"        {p}")
            lines.append("        # `body` sends only the business fields, on the create AND on the lifecycle update: `omit` would re-send the")
            lines.append("        # server-owned values as the create answered them (stale rollups), which the app's invariants may refuse (REG-371).")
            lines.append("        body:")
            skip = set(f["rollups"]) | set(f["stamped"])
            life_field = life.get("field")
            for col in f["fields"]:
                if col in skip:
                    continue
                lines.append(f"          {col}: {_quote('{' + col + '}')}")
            if life_field and life_field not in f["fields"]:
                notes.append(f"{table}: the lifecycle field {life_field} is not a field of the concept; check the body template")
        else:
            lines.append(f"      {table}: {{" + ", ".join(p for p in parts) + "}")
        if life:
            roles_needed = sorted({r for tr in life["transitions"] for r in tr.get("roles", []) if r})
            if not set(roles_needed) & {i["role"] for i in identities}:
                notes.append(f"{table}: no demo identity holds a role allowed to move it ({', '.join(roles_needed)}): its states stay at the initial one")
    for table in tables:
        f = facts[table.split("__", 1)[1]]
        if len([r for r in f["refs"] if r["required"] and r["pack"] == pack_id and r["concept"] == f["name"]]):
            notes.append(f"{table}: a required reference to itself: the first row cannot be made")
    notes.append("the AI decides each column's style: read the first dry-run's rows and add a hint where one reads badly")
    notes.append("a rule between two columns of a row (for example debit differs from credit) is not derived: choose a seed the pack accepts")
    return {"identities": {"schemaVersion": SCHEMA_VERSION, "targetUrlEnv": TARGET_URL_ENV, "identities": identities},
            "yaml": "\n".join(lines) + "\n", "notes": notes}


def write(out_dir: Path, pack_doc: dict, probe_docs: list[dict], api_docs: dict) -> dict:
    """Write the draft into `out_dir` (identities.json, mockuper.yaml, notes.txt) and return `draft()`'s result."""
    result = draft(pack_doc, probe_docs, api_docs)
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / "identities.json").write_text(json.dumps(result["identities"], indent=2) + "\n", encoding="utf-8")
    (out_dir / "mockuper.yaml").write_text(result["yaml"], encoding="utf-8")
    (out_dir / "notes.txt").write_text("\n".join(result["notes"]) + "\n", encoding="utf-8")
    return result
