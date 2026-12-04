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


def creator_steps(probe_docs: list[dict]) -> dict[str, list[tuple[str, frozenset]]]:
    """{route last segment: [(role, the body fields sent)]} of every POST that got a 201. The body matters: a row that points at another
    pack's row can only be made by a role that may READ that row (staff: the HR manager cannot read a Person, so the probe makes the
    Employee that references one as ADMIN)."""
    found: dict[str, list[tuple[str, frozenset]]] = {}
    for doc in probe_docs:
        roles = {u["name"]: str(u.get("role") or "").upper() for u in doc.get("users", []) if isinstance(u, dict) and u.get("name")}
        for step in doc.get("steps", []):
            if str(step.get("method", "")).upper() != "POST" or (step.get("expect") or {}).get("status") != 201:
                continue
            role = roles.get(step.get("as") or "", "")
            path = str(step.get("path") or "")
            if role and path and not path.rstrip("/").endswith("/batch"):
                body = step.get("body")
                found.setdefault(_last_segment(path), []).append((role, frozenset(body) if isinstance(body, dict) else frozenset()))
    return found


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


# An ordering invariant between two fields: "validTo == null || validFrom == null || validTo >= validFrom", "startsOn == null || dueOn >=
# startsOn", "horizonTo >= horizonFrom" (dates: ~25 in the catalogue: bom, production, mrp, e-signature, lots-serials...) or
# "salePrice == null || salePrice <= price" (numbers: ecommerce). Mockuper draws each column on its own, so half the rows break it
# (bom 1.0.0: 422 BomValidToNotBeforeFrom). Dates get `after:`; for numbers the optional field that must stay below is left empty.
ORDER_TAIL = re.compile(r"(\w+) (>=|>|<=|<) (\w+)")
NULL_GUARD = re.compile(r"(\w+) == null")
DATE_TYPES = {"date", "datetime"}
NUMBER_TYPES = {"integer", "int", "long", "decimal", "number", "money", "double", "float"}


# "parentField('run', 'status') == 'OPEN'": a child row can be written only while its parent is in that state (mrp PlannedOrder: the planner
# firms an order only while the run is OPEN). Mockuper makes every transition AFTER every creation, so a parent that moved on locks its children.
PARENT_STATE = re.compile(r"parentField\('(\w+)',\s*'(\w+)'\)\s*==\s*'(\w+)'")
LOWER_VALUES = [5, 10, 15, 20]    # two REQUIRED numbers with `later >= earlier` (ecommerce OrderTotalCoversItems): disjoint ranges keep it true
UPPER_VALUES = [25, 50, 75, 100]


STATE_TEST = re.compile(r"(\w+) == '(\w+)'")
EMPTY_TEST = re.compile(r"(\w+) != null")
ZERO_TEST = re.compile(r"(\w+) == 0")


def _state_limit(expr: str) -> dict | None:
    """{field, values, needs} for `F == 'A' || F == 'B' || ... || X != null`: only A, B... are valid while X is empty. Mockuper cannot always
    fill X (shipping: the carrier must belong to the shipment's organization, and there may be none), so the rows are kept in A, B..."""
    parts = [p.strip() for p in str(expr or "").split("||")]
    if len(parts) < 2:
        return None
    last = EMPTY_TEST.fullmatch(parts[-1])
    states = [STATE_TEST.fullmatch(p) for p in parts[:-1]]
    if not last or any(s is None for s in states) or len({s.group(1) for s in states}) != 1:
        return None
    return {"field": states[0].group(1), "values": [s.group(2) for s in states], "needs": last.group(1)}


def _zero_sides(expr: str) -> list[str] | None:
    """The two fields of `A == 0 || B == 0` (payroll-br PayItem OneSideOnly: an item is an earning OR a deduction), else None."""
    parts = [p.strip() for p in str(expr or "").split("||")]
    found = [ZERO_TEST.fullmatch(p) for p in parts]
    return [m.group(1) for m in found] if len(parts) == 2 and all(found) else None


def _order_rule(expr: str, types: dict[str, str], required: set[str]) -> dict | None:
    """{kind: date|number, later, earlier, strict, guarded} when `expr` is `<`X == null` guards> || a >= b` (or > <= <) over two FIELDS of the
    same kind; None otherwise. `guarded` lists the compared fields the invariant tolerates being empty AND the pack lets be empty."""
    parts = [p.strip() for p in str(expr or "").split("||")]
    tail = ORDER_TAIL.fullmatch(parts[-1])
    if not tail:
        return None
    left, op, right = tail.groups()
    later, earlier = (left, right) if op in (">=", ">") else (right, left)
    if later not in types or earlier not in types:
        return None
    guards = [NULL_GUARD.fullmatch(p) for p in parts[:-1]]
    if any(g is None or g.group(1) not in (later, earlier) for g in guards):
        return None
    kinds = {"date" if types[c] in DATE_TYPES else "number" if types[c] in NUMBER_TYPES else "" for c in (later, earlier)}
    if len(kinds) != 1 or "" in kinds:
        return None
    guarded = [g.group(1) for g in guards if g.group(1) not in required]
    return {"kind": kinds.pop(), "later": later, "earlier": earlier, "strict": op in (">", "<"), "guarded": guarded}


def _api_props(api_docs: dict, table: str) -> dict:
    return ((((api_docs.get("components") or {}).get("schemas") or {}).get(table) or {}).get("properties")) or {}


def _api_readonly(api_docs: dict, table: str) -> set[str]:
    """The columns the api-docs marks `readOnly` (the id, a derived field, a rollup): the server owns them."""
    props = ((((api_docs.get("components") or {}).get("schemas") or {}).get(table) or {}).get("properties")) or {}
    return {col for col, prop in props.items() if isinstance(prop, dict) and prop.get("readOnly") is True}


def _api_unique(api_docs: dict, table: str) -> list[str]:
    """The columns the server holds UNIQUE (`x-npdev-unique` in the api-docs): known for another pack's table too, which pack.json of THIS
    pack cannot say (e-signature 1.1.0: Mockuper repeated a documents::Document.documentNumber, 409)."""
    props = ((((api_docs.get("components") or {}).get("schemas") or {}).get(table) or {}).get("properties")) or {}
    return [col for col, prop in props.items() if isinstance(prop, dict) and prop.get("x-npdev-unique") is True]


def _api_refs(api_docs: dict, table: str) -> list[tuple[str, str, bool]]:
    """[(column, target table, required)] of the references a table has, read from the api-docs (`x-npdev-ref`), so the other packs'
    tables are covered too."""
    schema = ((api_docs.get("components") or {}).get("schemas") or {}).get(table) or {}
    required = set(schema.get("required") or [])
    return [(col, prop["x-npdev-ref"], col in required) for col, prop in (schema.get("properties") or {}).items()
            if isinstance(prop, dict) and isinstance(prop.get("x-npdev-ref"), str)]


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
    types = {f["name"]: str(f.get("type") or "") for f in fields}
    required = {f["name"] for f in fields if f.get("required")}
    rules = [r for r in (_order_rule(inv.get("expr"), types, required) for inv in concept.get("invariants") or []) if r]
    writers = {}
    for f in fields:
        rule = str(((f.get("access") or {}).get("write")) or "")
        named = {m.upper() for m in re.findall(r"role\('([^']+)'\)", rule)} | ({ADMIN} if "'ADMIN'" in rule else set())
        if named:
            writers[f["name"]] = named   # the roles the rule names; no named role (an owner rule) = nobody is held out
    composite: list[list[str]] = []
    for item in [*(concept.get("invariants") or []), *(concept.get("indexes") or [])]:
        names = item.get("fields") if isinstance(item, dict) else None
        if isinstance(names, list) and names and (item.get("type") == "unique" or item.get("unique") is True):
            if len(names) == 1:
                if names[0] not in unique:
                    unique.append(names[0])
            elif names not in composite:
                composite.append(list(names))
    invariant_fields = {name for inv in concept.get("invariants") or [] for name in re.findall(r"[A-Za-z_]\w*", str(inv.get("expr") or ""))}
    access_text = " ".join([str((concept.get("access") or {}).get("write") or "")] + [str(((f.get("access") or {}).get("write")) or "") for f in fields])
    pins = [{"ref": m[0], "field": m[1], "value": m[2]} for m in dict.fromkeys(PARENT_STATE.findall(access_text))]
    return {"name": concept["name"], "fields": [f["name"] for f in fields], "rollups": rollups, "stamped": stamped,
            "unique": unique, "composite": composite, "invariant_fields": invariant_fields, "refs": refs, "domain": domain, "required": sorted(required), "writers": writers,
            "orders": [r for r in rules if r["kind"] == "date"], "pins": pins,
            "numeric_nulls": sorted({c for r in rules if r["kind"] == "number" for c in r["guarded"]}),
            "numeric_pairs": [(r["earlier"], r["later"]) for r in rules if r["kind"] == "number" and not r["guarded"]],
            "state_limits": [s for s in (_state_limit(inv.get("expr")) for inv in concept.get("invariants") or [])
                             if s and s["needs"] not in required],
            "zero_sides": [z for z in (_zero_sides(inv.get("expr")) for inv in concept.get("invariants") or []) if z]}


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
        if (prop.get("type") != "string" or prop.get("format") or prop.get("enum") or prop.get("readOnly") or col in hinted
                or "x-npdev-ref" in prop):
            continue   # a UNIQUE reference is one-to-one with its target: Mockuper picks the target's ids, never Faker
        high = prop.get("maxLength")
        out[col] = "word" if NAME_LIKE.search(col) or (high and high < 8) else "ean8"
    return out


NAME_LIKE = re.compile(r"(name|title|label|nome|titulo)", re.IGNORECASE)
HASH_LIKE = re.compile(r"(checksum|sha\d*|hash|digest)", re.IGNORECASE)


def _hash_local(api_docs: dict, table: str, taken: set[str]) -> dict[str, str]:
    """{column: `sha256`} for checksum/hash/digest text columns: the AI cannot write 64 hex characters (documents DocumentVersion.checksumSha256:
    "invalid response after retry" from both models)."""
    props = ((((api_docs.get("components") or {}).get("schemas") or {}).get(table) or {}).get("properties")) or {}
    return {col: "sha256" for col, prop in props.items()
            if col not in taken and prop.get("type") == "string" and not (prop.get("format") or prop.get("enum") or prop.get("readOnly"))
            and HASH_LIKE.search(col)}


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
    split = {name: base + (1 if i < extra else 0) for i, name in enumerate(identities)}
    return {name: n for name, n in split.items() if n} or {identities[0]: total}


def load_dependency_docs(run_dir: Path, own_pack: str) -> list[dict]:
    """The pack.json of every OTHER pack the workshop composed for a run (`<run>/compose/packs/<id>/pack.json`): their invariants, unique
    fields and field-write rules reach the draft, which the api-docs cannot carry (e-signature 1.1.0 inside rentals: CompletedNotBeforeSent)."""
    docs: list[dict] = []
    for path in sorted((Path(run_dir) / "compose" / "packs").glob("*/pack.json")):
        try:
            doc = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        if isinstance(doc, dict) and doc.get("pack") and doc["pack"] != own_pack:
            docs.append(doc)
    return docs


def draft(pack_doc: dict, probe_docs: list[dict], api_docs: dict, dep_docs: list[dict] | None = None) -> dict:
    """{"identities": <identities.json doc>, "yaml": <mockuper.yaml text>, "notes": [what the author must still decide]}."""
    pack_id = pack_doc["pack"]
    version = pack_doc.get("version", "")
    notes: list[str] = []
    own = {c["name"] for c in pack_doc.get("concepts", [])}
    facts = {c["name"]: _concept_facts(pack_id, c, own) for c in pack_doc.get("concepts", [])}
    all_facts = {table_key(pack_id, name): f for name, f in facts.items()}
    for doc in dep_docs or []:
        for concept in doc.get("concepts", []):
            all_facts[table_key(doc["pack"], concept["name"])] = _concept_facts(doc["pack"], concept, set())
    routes = _post_routes(api_docs)
    creators = creators_from_probes(probe_docs)

    # Mockuper makes rows for EVERY table of the document (the other packs' too: identity__User, person__Person...). Loaded here: the
    # pack's own tables, plus the tables a REQUIRED reference reaches (a row cannot exist without its target).
    tables = [table_key(pack_id, name) for name in facts if table_key(pack_id, name) in routes]
    own_tables = set(tables)
    missing = [name for name in facts if table_key(pack_id, name) not in routes]
    if missing:
        notes.append(f"no create route in the app's api-docs for: {', '.join(missing)} (read-only or not exposed): left out")
    foreign_tables: list[str] = []
    reached = set(tables)
    queue = list(tables)
    while queue:
        for _col, target, required in _api_refs(api_docs, queue.pop(0)):
            if required and target not in reached:
                reached.add(target)
                if target in routes:
                    foreign_tables.append(target)
                    queue.append(target)
                else:
                    notes.append(f"{target} is referenced but has no create route: its rows cannot be made")
    # Mockuper refuses an excluded table that an included one still links to (even by an optional reference), and refuses a link to a
    # table with no rows (even with null_rate: 1). So a table only an OPTIONAL reference reaches is loaded too, with ONE row (`light`:
    # the cheapest that satisfies the link); a table nothing included links to is excluded from the run altogether.
    light: set[str] = set()
    linked = set(tables) | set(foreign_tables)
    queue = list(linked)
    while queue:
        for _col, target, _required in _api_refs(api_docs, queue.pop(0)):
            if target not in linked and target in routes:
                linked.add(target)
                light.add(target)
                foreign_tables.append(target)
                queue.append(target)
    skipped = sorted(set(routes) - linked)   # no included table links to these: no entity, no rows
    # An OPTIONAL reference to another pack's table is left empty: the target must still have rows (Mockuper insists), but nothing here
    # depends on a role that can read it. (A link would need a creator that may read the target: staff's HR manager cannot read a Person.)
    nulled: dict[str, list[str]] = {}
    for table in tables + foreign_tables:
        needed = all_facts[table]["invariant_fields"] if table in all_facts else set()   # an invariant may require the reference later
        cols = [col for col, target, required in _api_refs(api_docs, table)
                if not required and target not in own_tables and col not in needed]
        if cols:
            nulled[table] = cols

    steps_by_route = creator_steps(probe_docs)

    def roles_for(table: str) -> list[str]:
        """Who creates this table's rows: the roles of the probe POSTs that sent every REQUIRED reference to another pack's table (those
        roles can read the target); with none such, every role that created one. A non-admin role wins over ADMIN."""
        steps = steps_by_route.get(_last_segment(routes[table]), [])
        need = {col for col, target, required in _api_refs(api_docs, table) if required and target not in own_tables}
        pool = [role for role, keys in steps if need <= keys] or [role for role, _keys in steps]
        non_admin = sorted({r for r in pool if r != ADMIN})
        f = all_facts.get(table)
        if f:   # a role the field rules hold out of a REQUIRED field cannot make the row at all
            can = [r for r in non_admin if all(r in f["writers"][c] for c in f["required"] if c in f["writers"])]
            non_admin = can or non_admin
        return non_admin or [ADMIN]

    def blocked_fields(table: str) -> list[str]:
        """Optional fields some creator of this table may not write (payroll-br PayrollRun: esocialStatus is for the payroll manager only):
        sending one, even empty, is FIELD_SCOPE_DENIED, so they are left out of what is sent."""
        f = all_facts.get(table)
        roles = [r for r in roles_for(table) if r != ADMIN]
        if not f or not roles:
            return []
        skip = set(f["required"]) | set(f["rollups"]) | set(f["stamped"])
        return [c for c, writers in f["writers"].items() if c not in skip and any(r not in writers for r in roles)]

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
    pinned: dict[str, dict[str, str]] = {}   # parent table -> {state field: the state its children need}
    for table in tables:
        for pin in all_facts[table]["pins"]:
            target = next((tg for col, tg, _req in _api_refs(api_docs, table) if col == pin["ref"]), None)
            if target in own_tables:
                pinned.setdefault(target, {}).setdefault(pin["field"], pin["value"])
    parent_of: dict[str, str] = {}
    for name, f in facts.items():
        key = table_key(pack_id, name)
        for ref in f["refs"]:
            if ref["required"] and ref["pack"] == pack_id and ref["concept"] != name and ref["concept"] in facts:
                parent_of[key] = table_key(pack_id, ref["concept"])
                break

    locale = "pt_BR"   # the catalogue is Brazil-first (cpf, cnpj, cep, pix) and Mockuper's Brazilian providers exist only for pt_BR
    description = re.sub(r"\s+", " ", str(pack_doc.get("description") or pack_id)).strip()
    summary = re.sub(r"\s+", " ", str((pack_doc.get("metadata") or {}).get("summary") or description)).strip().rstrip(".")
    demand = (f"Demo data for the {pack_id} pack: {summary[0].lower() + summary[1:] if summary else pack_id}. "
              f"A small, believable set of records that shows each concept in use, some records at each stage of their life"
              f", texts in Brazilian Portuguese.")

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
        "  unique_extensions: [x-npdev-unique]",
    ]
    if skipped:
        # `rows: 0` is not enough: Mockuper still insists that the PARENT of an empty child has rows. An excluded route is no entity at all.
        lines.append("  # the other packs' tables nothing here must point at: no entity, no rows")
        lines.append("  exclude_paths: " + _flow([routes[t] for t in skipped]))
    lines += ["", "tables:"]

    def uniq_of(table: str) -> list[str]:
        facts_unique = all_facts[table]["unique"] if table in all_facts else []
        return list(dict.fromkeys(facts_unique + _api_unique(api_docs, table)))

    def rows_of(table: str) -> int | None:
        """Rows to make (None: a child, its count comes from per_parent). A UNIQUE reference is one-to-one: never more rows than its target."""
        if table in parent_of:
            return None
        rows = 1 if table in light else FOREIGN_ROWS if table in foreign_tables else (PARENT_ROWS if table in pointed_at else ROOT_ROWS)
        for col, target, _required in _api_refs(api_docs, table):
            if col in uniq_of(table) and target in linked:
                rows = min(rows, 1 if target in light else FOREIGN_ROWS if target in foreign_tables else PARENT_ROWS)
        return rows

    output_tables: list[str] = []
    for table in foreign_tables + tables:
        is_foreign = table in foreign_tables
        f = all_facts.get(table)
        life = None if is_foreign else _lifecycle(api_docs, table)
        child_of = parent_of.get(table)
        lines.append(f"  {table}:")
        if child_of:
            lines.append(f"    per_parent: {{{child_of}: {{min: {CHILD_PER_PARENT[0]}, max: {CHILD_PER_PARENT[1]}}}}}")
        else:
            lines.append(f"    rows: {rows_of(table)}")
        composites = all_facts[table]["composite"] if table in all_facts else []
        if uniq_of(table) or composites:
            lines.append("    unique: " + _flow(uniq_of(table) + composites))
        # a column the api-docs marks readOnly (a rollup) is already Mockuper's `server` strategy: it refuses a null rule on it
        server_owned = [c for c in ((f["rollups"] + f["stamped"]) if f else []) if c not in _api_readonly(api_docs, table)]
        uniq = uniq_of(table)
        examples = _example_values(api_docs, table, uniq)
        hints = {c: h for c, h in _length_hints(api_docs, table, f["domain"] if f else {}).items() if c not in examples}
        group_cols = [c for group in (all_facts[table]["composite"] if table in all_facts else []) for c in group]
        local_unique = _unique_local(api_docs, table, list(dict.fromkeys(uniq + group_cols)), set(hints))
        local_unique.update(_hash_local(api_docs, table, set(examples) | set(hints) | set(local_unique)))
        local_unique.update(_long_text_local(api_docs, table, set(examples) | set(hints) | set(local_unique)))
        for col in uniq:
            if col in hints:
                notes.append(f"{table}.{col} is unique AND has an exact size: the AI writes it, and may repeat a value (Mockuper then stops)")
        ordered = {o["later"]: o for o in (f["orders"] if f else [])
                   if o["later"] not in set(examples) | set(hints) | set(local_unique) | set(server_owned)}
        taken = set(examples) | set(hints) | set(local_unique) | set(server_owned) | set(ordered) | set(nulled.get(table, []))
        needed_refs: list[str] = []
        state_cols = {s["field"]: s["values"] for s in (f["state_limits"] if f else [])
                      if s["field"] not in taken and s["field"] in _api_props(api_docs, table)}
        zero_cols = [z[1] for z in (f["zero_sides"] if f else []) if z[1] not in taken and z[1] not in blocked_fields(table)]
        taken |= set(state_cols) | set(zero_cols)
        pins_here = {c: v for c, v in pinned.get(table, {}).items() if c not in taken and c in _api_props(api_docs, table)}
        pairs = [(lo, up) for lo, up in (f["numeric_pairs"] if f else []) if lo not in taken and up not in taken
                 and lo not in blocked_fields(table) and up not in blocked_fields(table)]
        taken |= set(pins_here) | {c for pair in pairs for c in pair}
        numeric_nulls = [c for c in (f["numeric_nulls"] if f else []) if c not in taken and c not in blocked_fields(table)]
        state_cols = {c: v for c, v in state_cols.items() if c not in pins_here}
        if (server_owned or hints or local_unique or examples or nulled.get(table) or ordered or numeric_nulls or pins_here or pairs
                or state_cols or zero_cols):
            lines.append("    columns:")
            for col, values in state_cols.items():
                weights = ", ".join(f"{v}: 1" for v in values)
                lines.append(f"      {col}: {{weights: {{{weights}}}}}   # the pack's invariant needs a field Mockuper cannot always fill in the other states")
            for col in zero_cols:
                lines.append(f"      {col}: {{values: [0]}}   # the pack's invariant: one of two amounts is always zero")
            for col, value in pins_here.items():
                lines.append(f"      {col}: {{weights: {{{value}: 1}}}}   # the children's write rule needs this state: the rows stay in it")
            for lo, up in pairs:
                lines.append(f"      {lo}: {{values: {_flow(LOWER_VALUES)}}}   # the pack's invariant keeps {up} >= {lo}")
                lines.append(f"      {up}: {{values: {_flow(UPPER_VALUES)}}}")
            for col in numeric_nulls:
                lines.append(f"      {col}: {{null_rate: 1}}   # the pack's invariant keeps it below another number: left empty")
            for col, o in ordered.items():
                gap = 1 if o["strict"] else 0
                lines.append(f"      {col}: {{after: {o['earlier']}, gap_days: {{min: {gap}, max: 30}}}}   # the pack's invariant: {col} is not before {o['earlier']}")
            for col in nulled.get(table, []):
                lines.append(f"      {col}: {{null_rate: 1}}   # optional reference to another pack's table: left empty (see notes)")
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
        f = all_facts.get(table)
        life = None if is_foreign else _lifecycle(api_docs, table)
        child_of = parent_of.get(table)
        server_owned = [c for c in ((f["rollups"] + f["stamped"]) if f else []) if c not in _api_readonly(api_docs, table)]
        parts = [f"path: {route}"]
        if child_of and f and f["stamped"] and child_of in routes and set(roles_for(child_of)) <= set(roles):
            parts.append(f"as_parent: {child_of}")   # an owner-scoped child is added by whoever made its parent (who may create it too)
        else:
            rows = rows_of(table)
            if rows is None:
                rows = ROOT_ROWS
            parts.append("as: {" + ", ".join(f"{k}: {v}" for k, v in _distribute(rows, names).items()) + "}")
        blocked = blocked_fields(table)
        omitted = list(dict.fromkeys(server_owned + blocked))
        if f and omitted and not life:
            parts.append("omit: " + _flow(omitted))
        if life and f:
            lines.append(f"      {table}:")
            for p in parts:
                lines.append(f"        {p}")
            lines.append("        # `body` sends only the business fields, on the create AND on the lifecycle update: `omit` would re-send the")
            lines.append("        # server-owned values as the create answered them (stale rollups), which the app's invariants may refuse (REG-371).")
            lines.append("        body:")
            skip = set(f["rollups"]) | set(f["stamped"]) | set(blocked)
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


def write(out_dir: Path, pack_doc: dict, probe_docs: list[dict], api_docs: dict, dep_docs: list[dict] | None = None) -> dict:
    """Write the draft into `out_dir` (identities.json, mockuper.yaml, notes.txt) and return `draft()`'s result."""
    result = draft(pack_doc, probe_docs, api_docs, dep_docs)
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / "identities.json").write_text(json.dumps(result["identities"], indent=2) + "\n", encoding="utf-8")
    (out_dir / "mockuper.yaml").write_text(result["yaml"], encoding="utf-8")
    (out_dir / "notes.txt").write_text("\n".join(result["notes"]) + "\n", encoding="utf-8")
    return result
