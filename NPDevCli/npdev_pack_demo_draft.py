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
# Mockuper's AI plan may point a child only at the ACTIVE rows of its parent (returns 1.0.0: "filtro do pai: sales__Customer.active = true",
# and the one Customer row drew active=false: "nenhuma linha do pai disponivel"). A parent of a few rows keeps these flags true.
ACTIVE_COLUMNS = ("active",)
FEW_ROWS = 3
MAX_PER_ROLE = 2        # identities per role (two clerks show that each sees only their own rows)
FLOW_EXECUTE_GLOB = "/api/v1/flows/*"   # Mockuper `openapi.exclude_paths`: a flow's execute route is an action, never a table to seed
ADMIN = "ADMIN"
# Mockuper's own rule (plan.py _BIRTH_NAME): a date column with such a name is generated as a birth date, BEFORE the period, and is not
# "temporal" for `after` (it refuses `after: <that column>` with "duas colunas de data locais diferentes"). Kept in step with it on purpose.
BIRTH_NAME = re.compile(r"(birth|nascimento|nacimiento|^nasc|_nasc$|^dt_nasc)", re.IGNORECASE)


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
# "totalAmount >= baseFare + distanceCharge" (ride-hailing Fare, FareTotalCoversCharges): a total that covers two charges. The two charges
# draw from LOWER_VALUES (at most 20 + 20), the total from SUM_UPPER_VALUES (at least 50): every combination holds.
SUM_GE = re.compile(r"(\w+) (>=|>) (\w+) \+ (\w+)")
SUM_LE = re.compile(r"(\w+) \+ (\w+) (<=|<) (\w+)")
SUM_UPPER_VALUES = [50, 75, 100, 150]
# "quantity * unitPrice >= discountAmount" (quotes QuoteLine, DiscountNotExceedSubtotal): a discount that never exceeds the line subtotal. The factors draw
# from PRODUCT_FACTORS (subtotal at least 1 * 30), the discount from PRODUCT_SMALL (at most 20): every combination holds.
PRODUCT_GE = re.compile(r"(\w+) \* (\w+) (>=|>) (\w+)")
# "debitAccount != creditAccount" (accounting-br JournalLine, DebitDiffersFromCredit): two references to the same table that must point at
# different rows. Mockuper draws each reference alone (2026-12-15: accounting-firm was refused 422); its `distinct_from` (v4.6) swaps the repeat.
DISTINCT_REFS = re.compile(r"(\w+) != (\w+)")
PRODUCT_QUANTITY = [1, 2, 3, 4, 5]
PRODUCT_PRICE = [30, 45, 60, 90, 120, 180, 250]
PRODUCT_SMALL = [0, 5, 10, 15, 20]
# "defaultDueDay >= 1 && defaultDueDay <= 28" (condo 1.0.0 CondoDueDayInMonth, ride-hailing RatingStarsInRange): a number between two LITERALS.
# Mockuper draws it on its own (the api-docs carry a `minimum` at most), so the field takes values spread over the range.
LITERAL_BOUND = re.compile(r"(\w+) (>=|>|<=|<) (-?\d+(?:\.\d+)?)")
NULL_GUARD = re.compile(r"(\w+) == null")
# a start/end pair of DATE-TIMES (a visit, a slot, a booking) lasts minutes, not the 1-30 days the other date orders get (Opus review 2026-12-08:
# barbershop, beauty-salon and online-booking all ended a booking 15-30 days after it started)
SPAN_START = re.compile(r"start(s|ed)?(_?(at|time))?|begins?(_?at)?|from(_?(at|time))?", re.IGNORECASE)
SPAN_END = re.compile(r"ends?(_?(at|time))?|finish(es|ed)?(_?(at|time))?|until|to(_?(at|time))?", re.IGNORECASE)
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


NEEDS_WHEN = re.compile(r"(\w+) != '(\w+)' \|\| (\w+) != null")   # F != 'V' || X != null: V needs X
ONLY_WHEN = re.compile(r"(\w+) == '(\w+)' \|\| (\w+) == null")     # F == 'V' || X == null: X only while F is V


def _presence_pairs(invariants: list[dict] | None) -> list[dict]:
    """[{field, value, target}] where the pack ties `target` to `field == value` BOTH ways: `F != 'V' || X != null` (V needs X) AND
    `F == 'V' || X == null` (X only with V): lab LabResult and radiology RadiologyReport `releasedToUserId` (a user is named when the result
    is released, nobody before). Mockuper draws each column on its own, so half the rows break one of the two; the demo keeps the rows out
    of V and X empty (naming a real user is not something Mockuper can do)."""
    needs: set[tuple] = set()
    only: set[tuple] = set()
    for inv in invariants or []:
        expr = str(inv.get("expr") or "").strip()
        if (m := NEEDS_WHEN.fullmatch(expr)):
            needs.add(m.groups())
        elif (m := ONLY_WHEN.fullmatch(expr)):
            only.add(m.groups())
    return [{"field": f, "value": v, "target": t} for f, v, t in sorted(needs & only)]


STATE_EQ = re.compile(r"(\w+) (==|!=) '(\w+)'")
NOT_NULL = re.compile(r"(\w+) != null")


def _state_test(term: str, field: str, state: str) -> bool | None:
    """Three-valued: True/False when `term` is built only from `field == 'V'` / `field != 'V'` tests (joined by && / ||, parenthesised) and
    `state` decides it; None when it holds anything else (a column test, a comparison) that the state alone cannot decide."""
    inner = _strip_outer_parens(term)
    ors = _split_top_level(inner, "||")
    if len(ors) > 1:
        seen = [_state_test(p, field, state) for p in ors]
        return True if any(v is True for v in seen) else None if any(v is None for v in seen) else False
    ands = _split_top_level(inner, "&&")
    if len(ands) > 1:
        seen = [_state_test(p, field, state) for p in ands]
        return False if any(v is False for v in seen) else None if any(v is None for v in seen) else True
    m = STATE_EQ.fullmatch(inner)
    if not m or m.group(1) != field:
        return None
    return (state == m.group(3)) == (m.group(2) == "==")


def _state_needs(invariants: list[dict] | None, lifecycle: dict | None) -> dict[str, list[str]]:
    """{column: [states]}: the states of the concept's lifecycle in which a pack invariant of the shape `<state tests> || (X != null && ...)`
    (`status != 'ACTIVE' || signedOn != null`, `status == 'DRAFT' || (signedOn != null && signedByName != null)`, `(status != 'A' && status !=
    'B') || (estimatedCost != null && approvedOn != null)`) forces X to hold a value. The draft used to guess that from the column's NAME
    (`signedOn` -> the one state called SIGN...), so a lease that was ACTIVE, ENDED or TERMINATED had no signing date and the server refused
    the transition (rentals, repair-shop, aesthetics: 422 on the climb, one local override each)."""
    field = (lifecycle or {}).get("statusField")
    states = [s.get("value") for s in (lifecycle or {}).get("states") or [] if isinstance(s, dict) and s.get("value")]
    out: dict[str, list[str]] = {}
    if not field or not states:
        return out
    for inv in invariants or []:
        terms = [_strip_outer_parens(p) for p in _split_top_level(str(inv.get("expr") or ""), "||")]
        for state in states:
            verdicts = [_state_test(t, field, state) for t in terms]
            rest = [t for t, v in zip(terms, verdicts) if v is None]
            if any(v is True for v in verdicts) or len(rest) != 1:
                continue
            for part in _split_top_level(rest[0], "&&"):
                m = NOT_NULL.fullmatch(_strip_outer_parens(part))
                if m and state not in out.setdefault(m.group(1), []):
                    out[m.group(1)].append(state)
    return {col: found for col, found in out.items() if found}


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
    return {"kind": kinds.pop(), "later": later, "earlier": earlier, "strict": op in (">", "<"), "guarded": guarded,
            "datetime": types[later] == "datetime" and types[earlier] == "datetime"}


def _sum_rule(expr: str, types: dict[str, str]) -> dict | None:
    """{total, parts} when `expr` is exactly `total >= a + b` (or `>`, or `a + b <= total`) over three DIFFERENT number fields; else None."""
    text = str(expr or "").strip()
    found = SUM_GE.fullmatch(text)
    if found:
        total, parts = found.group(1), [found.group(3), found.group(4)]
    else:
        found = SUM_LE.fullmatch(text)
        if not found:
            return None
        total, parts = found.group(4), [found.group(1), found.group(2)]
    names = [total, *parts]
    if len(set(names)) != 3 or any(types.get(c) not in NUMBER_TYPES for c in names):
        return None
    return {"total": total, "parts": parts}


def _distinct_rule(expr: str, targets: dict[str, str]) -> dict | None:
    """{first, second} when `expr` is exactly `a != b` over two DIFFERENT reference fields to the same table; else None."""
    found = DISTINCT_REFS.fullmatch(str(expr or "").strip())
    if not found:
        return None
    first, second = found.groups()
    if first == second or not targets.get(first) or targets.get(first) != targets.get(second):
        return None
    return {"first": first, "second": second}


def _product_rule(expr: str, types: dict[str, str]) -> dict | None:
    """{factors, bound} when `expr` is exactly `a * b >= c` (or `>`) over three DIFFERENT number fields; else None."""
    found = PRODUCT_GE.fullmatch(str(expr or "").strip())
    if not found:
        return None
    a, b, _, c = found.groups()
    if len({a, b, c}) != 3 or any(types.get(x) not in NUMBER_TYPES for x in (a, b, c)):
        return None
    return {"factors": [a, b], "bound": c}


def _conjunction_bounds(text: str, types: dict[str, str]) -> dict[str, dict[str, float]]:
    """{field: {lo, hi}} from the literal bounds of the `&&`-joined conjuncts over NUMBER fields (a strict bound moves one in); a conjunct
    that is not such a bound is skipped."""
    bounds: dict[str, dict[str, float]] = {}
    for part in text.split("&&"):
        found = LITERAL_BOUND.fullmatch(part.strip())
        if not found or types.get(found.group(1)) not in NUMBER_TYPES:
            continue
        name, op, number = found.groups()
        side = bounds.setdefault(name, {})
        if op in (">=", ">"):
            side["lo"] = float(number) + (1 if op == ">" else 0)
        else:
            side["hi"] = float(number) - (1 if op == "<" else 0)
    return bounds


def _literal_union(text: str, types: dict[str, str]) -> list[dict]:
    """`a <= x <= b || c <= x <= d || ...` over ONE number field, every disjunct bounded below AND above (dental ToothRecord.toothNumber,
    ToothNumberIsFdi: eight ranges, 11-18 ... 81-85): the lowest value of each range, up to eight. Anything else (parentheses, another
    field, a disjunct with one bound) is left alone: []."""
    firsts: list[int] = []
    field = ""
    for part in text.split("||"):
        bounds = _conjunction_bounds(part.strip(), types)
        if len(bounds) != 1:
            return []
        name, side = next(iter(bounds.items()))
        if "lo" not in side or "hi" not in side or side["hi"] < side["lo"] or field not in ("", name):
            return []
        field = name
        firsts.append(int(side["lo"]))
    return [{"field": field, "values": sorted(set(firsts))[:8]}] if field else []


def _literal_ranges(expr: str, types: dict[str, str]) -> list[dict]:
    """[{field, values}] for a plain conjunction (no `||`, but for an `x == null ||` guard on the field itself) that bounds a NUMBER field by
    literals: below AND above gives up to four whole numbers spread over the range (a strict bound moves one in); an UPPER bound alone
    (condo Assembly.quorumPercent: `quorumPercent == null || quorumPercent <= 100`, drawn above 100) gives quarter steps up to it. A conjunct
    that is not such a bound is left to the other rules; a LOWER bound alone is left to Mockuper (not measured to fail yet)."""
    text = str(expr or "").strip()
    guard = re.fullmatch(r"(\w+) == null \|\| (.+)", text)
    if guard:
        bound = LITERAL_BOUND.fullmatch(guard.group(2).strip())
        if bound and bound.group(1) == guard.group(1):
            text = guard.group(2).strip()
    if "||" in text:
        return _literal_union(text, types)
    out = []
    for name, side in _conjunction_bounds(text, types).items():
        if "lo" in side and "hi" in side and side["hi"] >= side["lo"]:
            lo, hi = side["lo"], side["hi"]
            out.append({"field": name, "values": sorted({int(round(lo + (hi - lo) * k / 3)) for k in range(4)})})
        elif "hi" in side and "lo" not in side and side["hi"] >= 4:
            out.append({"field": name, "values": [int(round(side["hi"] * k / 4)) for k in (1, 2, 3, 4)]})
    return out


def _order_rules(expr: str, types: dict[str, str], required: set[str]) -> list[dict]:
    """Every ordering `_order_rule` finds in `expr`: one, or, for a plain conjunction with no `||` (grades 1.0.0 GradeWithinMaximum:
    `score >= 0 && score <= maxScore`, Mockuper drew a score above the maximum, 422), one per conjunct that compares two FIELDS -- a conjunct
    against a literal (`score >= 0`) is no order and gives none."""
    text = str(expr or "")
    parts = [p.strip() for p in text.split("&&")] if "||" not in text and "&&" in text else [text]
    return [rule for rule in (_order_rule(part, types, required) for part in parts) if rule]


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


def _split_top_level(expression: str, operator: str) -> list[str]:
    """Splits on `operator` at parenthesis depth 0 and outside quotes, every part trimmed (the twin of OpenApiSeedHints.splitTopLevel)."""
    parts: list[str] = []
    depth, quote, start, i = 0, "", 0, 0
    while i < len(expression):
        c = expression[i]
        if quote:
            if c == quote:
                quote = ""
        elif c in "'\"":
            quote = c
        elif c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
        elif depth == 0 and expression.startswith(operator, i):
            parts.append(expression[start:i].strip())
            i += len(operator)
            start = i
            continue
        i += 1
    parts.append(expression[start:].strip())
    return parts


def _strip_outer_parens(text: str) -> str:
    """`((a || b))` to `a || b`; a text whose first parenthesis closes before the end is left alone (the twin of
    OpenApiSeedHints.stripOuterParens)."""
    current = text.strip()
    while len(current) >= 2 and current[0] == "(" and current[-1] == ")":
        depth, quote, wraps = 0, "", True
        for i, c in enumerate(current):
            if quote:
                if c == quote:
                    quote = ""
            elif c in "'\"":
                quote = c
            elif c == "(":
                depth += 1
            elif c == ")":
                depth -= 1
                if depth == 0 and i < len(current) - 1:
                    wraps = False
                    break
        if not wraps:
            break
        current = current[1:-1].strip()
    return current


def _collect_open_roles(expression: str, open_roles: set[str]) -> None:
    for term in _split_top_level(expression, "||"):
        inner = _strip_outer_parens(term)
        if len(_split_top_level(inner, "||")) > 1:   # `(A || B)`: the disjuncts of the group are read the same way
            _collect_open_roles(inner, open_roles)
            continue
        if len(_split_top_level(inner, "&&")) > 1:   # a role AND a condition, `(A || B) && cond` included: conditional, never open
            continue
        open_roles |= {m.upper() for m in re.findall(r"role\('([^']+)'\)", inner)}
        if "'ADMIN'" in inner:
            open_roles.add(ADMIN)


def _open_readers(rule: str) -> set[str] | None:
    """The roles that read EVERY row of a concept, from its `access.read`: a disjunct that names the role and adds no condition (an
    owner-scoped `role && ownerId == $user.id`, or anything with `&&` at its own level, parenthesised group included, is NOT open).
    `&&` binds tighter than `||` and parentheses group, as in OpenApiSeedHints.collectRoles. ADMIN counts only when the rule names it.
    None = no read rule at all, so nobody is held out. A REQUIRED reference a role writes must point at a row that role reads (REG-336),
    and a technician who reads only his own work orders cannot link a cleaning job to another technician's (home-cleaning, barbershop)."""
    text = (rule or "").strip()
    if not text or text.lower() == "true":
        return None
    open_roles: set[str] = set()
    _collect_open_roles(text, open_roles)
    return open_roles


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
                         "concept": target.split("::")[-1],
                         # reference.linkWithoutRead: its writers need NOT read the target (they link a row they cannot see)
                         "link_without_read": (f.get("reference") or {}).get("linkWithoutRead") is True})
    domain = {f["name"]: f["domainType"] for f in fields if f.get("domainType")}
    types = {f["name"]: str(f.get("type") or "") for f in fields}
    ref_targets = {f["name"]: str((f.get("reference") or {}).get("target") or "") for f in fields if f.get("type") == "reference"}
    required = {f["name"] for f in fields if f.get("required")}
    rules = [r for inv in concept.get("invariants") or [] for r in _order_rules(inv.get("expr"), types, required)]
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
            "open_readers": _open_readers(str((concept.get("access") or {}).get("read") or "")),
            "orders": [r for r in rules if r["kind"] == "date"], "pins": pins,
            "open_writers": _open_readers(str((concept.get("access") or {}).get("write") or "")),
            "admin_may_write": (str((concept.get("access") or {}).get("write") or "").strip() in ("", "true")
                                or "'ADMIN'" in str((concept.get("access") or {}).get("write") or "")),
            "numeric_nulls": sorted({c for r in rules if r["kind"] == "number" for c in r["guarded"]}),
            "numeric_pairs": [(r["earlier"], r["later"]) for r in rules if r["kind"] == "number" and not r["guarded"]],
            "numeric_sums": [s for s in (_sum_rule(inv.get("expr"), types) for inv in concept.get("invariants") or []) if s],
            "numeric_products": [s for s in (_product_rule(inv.get("expr"), types) for inv in concept.get("invariants") or []) if s],
            "distinct_refs": [s for s in (_distinct_rule(inv.get("expr"), ref_targets) for inv in concept.get("invariants") or []) if s],
            "literal_ranges": [r for inv in concept.get("invariants") or [] for r in _literal_ranges(inv.get("expr"), types)],
            "state_limits": [s for s in (_state_limit(inv.get("expr")) for inv in concept.get("invariants") or [])
                             if s and s["needs"] not in required],
            "zero_sides": [z for z in (_zero_sides(inv.get("expr")) for inv in concept.get("invariants") or []) if z],
            "presence_pairs": _presence_pairs(concept.get("invariants")),
            "state_needs": _state_needs(concept.get("invariants"), concept.get("lifecycle"))}


def _example_values(api_docs: dict, table: str, unique: list[str]) -> dict[str, list]:
    """{column: the examples of its domain type} (`x-npdev-examples` in the api-docs): values the server accepts by construction, so
    Mockuper picks from them instead of inventing a PixKey or a CEP it can only learn the shape of from a 422, and spends no AI.
    A UNIQUE column is left out: a short list could not fill it without repeats."""
    props = ((((api_docs.get("components") or {}).get("schemas") or {}).get(table) or {}).get("properties")) or {}
    return {col: list(prop["x-npdev-examples"]) for col, prop in props.items()
            if col not in unique and isinstance(prop.get("x-npdev-examples"), list) and prop["x-npdev-examples"]}


LONG_TEXT = 512   # a column this long is a payload or a note, not something a person reads closely: the AI gains nothing, costs tokens


HUMAN_TEXT = re.compile(r"(body|message|msg|text|content|comment|note|description|summary|reply|answer|template|bio|about)", re.IGNORECASE)
URL_LIKE = re.compile(r"(url|uri|href|link)", re.IGNORECASE)


def _long_text_local(api_docs: dict, table: str, taken: set[str]) -> dict[str, str]:
    """{column: Faker provider} for free-text columns of 512+ characters (payments PixCharge.brCode, a Pix copy-and-paste payload): the
    AI's answer for such a column is often refused by Mockuper ("invalid response after retry"), and a sentence does as well.
    A column a PERSON writes (a message body, a template, a description) is NOT made here, however long its limit is: Mockuper's local
    sentence is the same neutral business filler on every row ("O cliente revisou a documentação..." in a WhatsApp inbox), and a limit of
    4096 does not make the text long. The AI writes those, with the table's story. A URL gets a URL, not a sentence."""
    props = ((((api_docs.get("components") or {}).get("schemas") or {}).get(table) or {}).get("properties")) or {}
    return {col: ("uri" if URL_LIKE.search(col) else "sentence") for col, prop in props.items()
            if col not in taken and prop.get("type") == "string" and not (prop.get("format") or prop.get("enum") or prop.get("readOnly"))
            and isinstance(prop.get("maxLength"), int) and prop["maxLength"] >= LONG_TEXT
            and (URL_LIKE.search(col) or not HUMAN_TEXT.search(col))}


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
        if EMAIL_LIKE.search(col) and not (high and high < 16):
            out[col] = "safe_email"   # an e-mail that is unique is still an e-mail: ean8 gave "72641958" in a PortalAccount (Opus, 2026-12-08)
            continue
        out[col] = "word" if NAME_LIKE.search(col) or (high and high < 8) else "ean8"
    return out


TAX_ID_COLUMN = re.compile(r"^tax_?id$", re.IGNORECASE)
# the tax id of the other party of a payment or fiscal document ("payerDocument", "recipientTaxId"): left to the AI it was "12345678909" on every row
PARTY_DOCUMENT_COLUMN = re.compile(r"^(payer|payee|recipient|beneficiary|holder|buyer|customer|sender|owner|issuer)_?(tax_?id|document|doc|cpf_?cnpj)$",
                                   re.IGNORECASE)
COMPANY_TABLE = re.compile(r"(organi[sz]ation|company|firm|supplier|vendor|employer|merchant|business|entity|bank|institution)", re.IGNORECASE)


def _tax_id_local(api_docs: dict, table: str, taken: set[str]) -> dict[str, str]:
    """{column: `cnpj` or `cpf`} for the catalogue's `taxId` text column: made locally, with valid check digits. Left to the AI it became
    "12.345.678/0001-90" on every row (the shape of an example, invalid digits); as a UNIQUE column it became an 8-digit ean8
    (person Person.taxId "57765280"). A company table (Organization, ClientCompany, Supplier...) holds a CNPJ, any other a CPF."""
    props = ((((api_docs.get("components") or {}).get("schemas") or {}).get(table) or {}).get("properties")) or {}
    provider = "cnpj" if COMPANY_TABLE.search(table.rpartition("__")[2]) else "cpf"
    digits = 14 if provider == "cnpj" else 11
    return {col: provider for col, prop in props.items()
            if col not in taken and (TAX_ID_COLUMN.match(col) or PARTY_DOCUMENT_COLUMN.match(col)) and prop.get("type") == "string"
            and not (prop.get("format") or prop.get("enum") or prop.get("readOnly") or "x-npdev-ref" in prop)
            and not (isinstance(prop.get("maxLength"), int) and prop["maxLength"] < digits)}   # too short for the digits: the unique/AI rules decide


CURRENCY_COLUMN = re.compile(r"^(currency|currency_?code|moeda)$", re.IGNORECASE)
BODY_TABLE = re.compile(r"(measure|patient|body|anthrop|athlete|member|student|person|client)", re.IGNORECASE)
# (column, tables it applies to or None for every table, plausible values) of a small Brazilian business. Left to the AI these became a 667 kg
# patient, a table of 959 diners, a vehicle of 2050 and a commission of the year 2097 (2026-12-14 review of 9 solutions); the audit does not see them.
PLAUSIBLE_NUMBERS = (
    (re.compile(r"^weight_?kg$", re.IGNORECASE), BODY_TABLE, [52.4, 58.9, 63.5, 68.2, 72.8, 79.1, 84.6, 91.3]),
    (re.compile(r"^height_?cm$", re.IGNORECASE), BODY_TABLE, [152, 158, 163, 168, 172, 177, 182, 188]),
    (re.compile(r"^body_?fat(_?percent)?$", re.IGNORECASE), BODY_TABLE, [14.5, 18.2, 22.6, 26.1, 29.8, 33.4]),
    (re.compile(r"^(kcal|calories)$", re.IGNORECASE), re.compile(r"(meal|diet|food|menu|nutrition|recipe|plate)", re.IGNORECASE),
     [120, 180, 250, 320, 420, 560, 680]),
    (re.compile(r"^floor$", re.IGNORECASE), None, [0, 1, 2, 3, 4, 5, 6, 8, 10, 12]),
    (re.compile(r"^bedrooms$", re.IGNORECASE), None, [1, 2, 2, 3, 3, 4]),
    (re.compile(r"^area_?m2$", re.IGNORECASE), None, [38, 45, 54, 62, 72, 85, 98, 120]),
    (re.compile(r"^covers$", re.IGNORECASE), None, [1, 2, 2, 3, 4, 4, 5, 6, 8]),
    (re.compile(r"^food_?cost_?percent$", re.IGNORECASE), None, [24.5, 27.8, 30.2, 32.6, 35.1]),
    (re.compile(r"^total_?hours$", re.IGNORECASE), None, [4, 6, 8, 12, 16, 20, 24, 40]),
    (re.compile(r"^(period|reference|competence|fiscal)_?year$", re.IGNORECASE), None, [2026]),
    (re.compile(r"^(model_?)?year$", re.IGNORECASE), re.compile(r"(vehicle|car|truck|machine|equipment|asset|fleet)", re.IGNORECASE),
     [2016, 2018, 2019, 2020, 2021, 2022, 2023, 2024]),
)


def _semantic_values(api_docs: dict, table: str, taken: set[str]) -> dict[str, list]:
    """{column: fixed list of plausible values} for a currency (always BRL: the demos are Brazilian) and for the numbers in PLAUSIBLE_NUMBERS.
    Only a plain column: not a reference, enum, readOnly or formatted one, and not one something else already decided. The schema's own
    minimum/maximum still filter the list, and a column left without a value keeps its old rule."""
    props = ((((api_docs.get("components") or {}).get("schemas") or {}).get(table) or {}).get("properties")) or {}
    name = table.rpartition("__")[2]
    out: dict[str, list] = {}
    for col, prop in props.items():
        if col in taken or prop.get("enum") or prop.get("readOnly") or prop.get("format") or "x-npdev-ref" in prop:
            continue
        kind = prop.get("type")
        if kind == "string" and CURRENCY_COLUMN.match(col):
            if not (isinstance(prop.get("maxLength"), int) and prop["maxLength"] < 3):
                out[col] = ["BRL"]
        elif kind in ("integer", "number"):
            for pattern, tables, values in PLAUSIBLE_NUMBERS:
                if not pattern.match(col) or (tables is not None and not tables.search(name)):
                    continue
                values = [int(round(v)) for v in values] if kind == "integer" else list(values)
                lo, hi = prop.get("minimum"), prop.get("maximum")
                values = [v for v in values if (lo is None or v >= lo) and (hi is None or v <= hi)]
                if values:
                    out[col] = list(dict.fromkeys(values))
                break
    return out


# "decidedBy", "decisionComment", "approvedAt", "cancelledReason": who/when/why a request left its first state. A request still in that
# state has none of them, and a reader who sees "PENDING" next to a decision comment sees a seed that contradicts itself.
DECISION_COLUMN = re.compile(r"^(decided|decision|approved|approval|rejected|rejection|resolved|resolution|completed|closed|cancell?ed|"
                             r"cancell?ation|reviewed|released|withdrawn|expired|settled|signed|confirmed|paid|refunded|finali[sz]ed)"
                             r"(by|at|on|date|comments?|reason|notes?|user|userid)$", re.IGNORECASE)
# the state(s) a column belongs to, by the word it starts with ("rejectedBy" -> REJECTED/DENIED); without a match, every state after the first
STATE_WORDS = {"approv": ("APPROV",), "reject": ("REJECT", "DENIED"), "cancel": ("CANCEL",), "expire": ("EXPIR",), "withdraw": ("WITHDRAW",),
               "sign": ("SIGN",), "paid": ("PAID",), "refund": ("REFUND",), "releas": ("RELEAS",), "complet": ("COMPLET",),
               "confirm": ("CONFIRM",)}


NOT_A_DECISION = ("EXPIR", "CANCEL", "WITHDRAW", "TIMEOUT", "TIMED_OUT")
PERSON_COLUMN = re.compile(r"(by|name|nome)$", re.IGNORECASE)   # a column that names the person an invariant requires: made locally, never left empty by the AI


def _reachable(transitions: list[dict], seeds: list[str], initial: str) -> list[str]:
    """`seeds` and every state a lifecycle transition leads to from them, in discovery order, the first state never included: a row that ENDS
    in a later state went through the one the invariant names, so it holds the same value (an ENDED lease was ACTIVE, hence signed)."""
    found = [s for s in seeds if s != initial]
    i = 0
    while i < len(found):
        for t in transitions:
            if t.get("from") == found[i] and t.get("to") and t["to"] != initial and t["to"] not in found:
                found.append(t["to"])
        i += 1
    return found


def _decision_columns(api_docs: dict, table: str, taken: set[str], needs: dict[str, list[str]] | None = None) -> dict[str, tuple[str, list[str]]]:
    """{column: (status field, the states it may hold a value in)} for the optional decision columns of a table with a lifecycle. Mockuper
    draws each column alone, so a PENDING request got a decider and a comment (approvals 3.0.0, the Opus review of 2026-12-07); `only_when`
    leaves them NULL in the first state. Required, read-only, reference and `taken` columns are left alone. `needs` ({column: states}, from
    the pack's own invariants: `_state_needs`) beats the name guess: the column holds a value exactly in those states and in the ones a row
    reaches from them, whatever it is called (`signedByName`, which no decision name matches, included)."""
    life = _lifecycle(api_docs, table)
    if not life or not life.get("initial") or not life.get("field"):
        return {}
    initial, field = life["initial"], life["field"]
    later = list(dict.fromkeys(t.get("to") for t in life["transitions"] if t.get("to") and t.get("to") != initial))
    schema = ((api_docs.get("components") or {}).get("schemas") or {}).get(table) or {}
    required = set(schema.get("required") or [])
    out: dict[str, tuple[str, list[str]]] = {}
    for col, prop in (schema.get("properties") or {}).items():
        m = DECISION_COLUMN.match(col)
        needed = _reachable(life["transitions"], list((needs or {}).get(col) or []), initial) if later else []
        if (not later or not (m or needed) or col in taken or col in required or col == field or prop.get("type") != "string"
                or prop.get("readOnly") or "x-npdev-ref" in prop or prop.get("enum")):
            continue
        needed = [s for s in later if s in needed]
        prefix = m.group(1).lower() if m else ""
        words = next((w for k, w in STATE_WORDS.items() if prefix.startswith(k)), None) if m else None
        decider = prefix in ("decided", "decision")
        if needed and not decider:   # the pack's states replace a guess that matches by substring ("sign" is also in AWAITING_SIGNATURE)
            out[col] = (field, needed)
            continue
        if words:
            mine = [s for s in later if any(w in str(s).upper() for w in words)]
        elif decider:   # a person decides: a time-out or a withdrawal is no decision
            mine = [s for s in later if not any(w in str(s).upper() for w in NOT_A_DECISION)]
        else:
            mine = later
        # a generic decider (`decidedOn`) is sound in every deciding state: the invariant (ACCEPTED needs it) only ADDS states to the guess
        out[col] = (field, [s for s in later if s in mine or s in needed] if needed else (mine or later))
    return out


def _with_clause(line: str, clause: str) -> str:
    """Put one more `key: value` into the flow mapping a drafted column line already holds (before its trailing `# comment`)."""
    cut = line.find("}   #")
    end = cut if cut >= 0 else line.rstrip().rfind("}")
    return line[:end] + ", " + clause + line[end:]


NAME_LIKE = re.compile(r"(name|title|label|nome|titulo)", re.IGNORECASE)
EMAIL_LIKE = re.compile(r"e_?mail", re.IGNORECASE)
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


def _with_inherited_invariants(concept: dict, dep_docs: list[dict]) -> dict:
    """`concept` with the invariants of the concepts it `specializes` (`other-pack::Base`, and its bases) put first: the pack.json does not
    repeat them, and the server enforces them (food-delivery FoodOrder specializes delivery::DeliveryOrder, whose CourierRequiredOnceAssigned
    refused the move to ASSIGNED). Fields are NOT merged: the api-docs carry them, and the body/omit logic reads only the pack's own."""
    inherited: list[dict] = []
    seen: set[str] = set()
    current = concept.get("specializes")
    while isinstance(current, str) and "::" in current and current not in seen:
        seen.add(current)
        base_pack, base_name = current.split("::", 1)
        base = next((c for doc in dep_docs if doc.get("pack") == base_pack for c in doc.get("concepts", []) if c.get("name") == base_name), None)
        if base is None:
            break
        inherited = [*(base.get("invariants") or []), *inherited]
        current = base.get("specializes")
    if not inherited:
        return concept
    return {**concept, "invariants": [*inherited, *(concept.get("invariants") or [])]}


def draft(pack_doc: dict, probe_docs: list[dict], api_docs: dict, dep_docs: list[dict] | None = None) -> dict:
    """{"identities": <identities.json doc>, "yaml": <mockuper.yaml text>, "notes": [what the author must still decide]}."""
    pack_id = pack_doc["pack"]
    version = pack_doc.get("version", "")
    notes: list[str] = []
    own = {c["name"] for c in pack_doc.get("concepts", [])}
    facts = {c["name"]: _concept_facts(pack_id, _with_inherited_invariants(c, dep_docs or []), own) for c in pack_doc.get("concepts", [])}
    all_facts = {table_key(pack_id, name): f for name, f in facts.items()}
    for doc in dep_docs or []:
        for concept in doc.get("concepts", []):
            all_facts[table_key(doc["pack"], concept["name"])] = _concept_facts(doc["pack"], _with_inherited_invariants(concept, dep_docs or []), set())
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
    def uniq_of(table: str) -> list[str]:
        facts_unique = all_facts[table]["unique"] if table in all_facts else []
        return list(dict.fromkeys(facts_unique + _api_unique(api_docs, table)))

    # EXCEPT a UNIQUE one (church ChurchMember.person, barbershop, studio-classes, property-sales): Mockuper reads the uniqueness from the
    # api-docs and refuses a null rule on such a column, so it must be a real link. Its rows are then made by ADMIN, a role that can read
    # the target (the strict-read rule of a bond, REG-336).
    nulled: dict[str, list[str]] = {}
    linked_unique: dict[str, list[str]] = {}
    for table in tables + foreign_tables:
        needed = all_facts[table]["invariant_fields"] if table in all_facts else set()   # an invariant may require the reference later
        cols = [col for col, target, required in _api_refs(api_docs, table)
                if not required and target not in own_tables and col not in needed]
        keep = [c for c in cols if c in uniq_of(table)]
        cols = [c for c in cols if c not in keep]
        if cols:
            nulled[table] = cols
        if keep:
            linked_unique[table] = keep
            notes.append(f"{table}.{', '.join(keep)}: a unique optional reference to another pack's table cannot be left empty (Mockuper refuses "
                         f"a null rule on a unique column): it is linked, and the rows are created as ADMIN, who can read the target")

    steps_by_route = creator_steps(probe_docs)
    seen_notes: set[tuple[str, str]] = set()

    def roles_for(table: str) -> list[str]:
        """Who creates this table's rows: the roles of the probe POSTs that sent every REQUIRED reference to another pack's table (those
        roles can read the target); with none such, every role that created one. A non-admin role wins over ADMIN. A table with a linked
        UNIQUE reference to another pack's table is made by ADMIN alone."""
        if table in linked_unique:
            return [ADMIN]
        steps = steps_by_route.get(_last_segment(routes[table]), [])
        need = {col for col, target, required in _api_refs(api_docs, table) if required and target not in own_tables}
        pool = list(dict.fromkeys([role for role, keys in steps if need <= keys] or [role for role, _keys in steps]))
        # a reference flagged linkWithoutRead exists for writers who do NOT read the target (live-tracking PositionPing.vehicleId): it holds
        # nobody out, so it is no reason to drop the roles that really make the row for ADMIN (the api-docs carry x-npdev-ref, not the flag)
        free = {r["field"] for r in (all_facts.get(table) or {}).get("refs", []) if r.get("link_without_read")}
        targets = [t for col, t, required in _api_refs(api_docs, table) if required and t not in own_tables and col not in free]

        def reads_every_target(role: str) -> bool:
            return all(((all_facts.get(t) or {}).get("open_readers") is None) or role in all_facts[t]["open_readers"] for t in targets)

        if targets and not all(reads_every_target(r) for r in pool):
            # a role that reads only ITS rows of the target (owner-scoped) cannot link a row it did not make, and Mockuper picks the target at random
            readers = [r for r in pool if reads_every_target(r)] or ([ADMIN] if reads_every_target(ADMIN) else [])
            if readers and ("narrow", table) not in seen_notes:
                seen_notes.add(("narrow", table))
                notes.append(f"{table}: made by {', '.join(readers)} only: the target of its required reference to another pack's table is "
                             f"read in full by those roles, while the others read just their own rows (a link they did not make is refused)")
            pool = readers or pool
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

    def parent_creator(table: str) -> str | None:
        """The parent table whose creators also make this table's rows (`as_parent`), or None. An owner-scoped child is added by whoever made its
        parent (who may create it too), and so is a child whose write rule lets the parent's creators write ANY row (`open_writers`): the role the
        probe used for the child (a rider, a driver, a clinician) reads and owns only its own rows, so it is refused a parent somebody else made
        (ride-hailing TripRating and fleet FuelLog: 422 bond_target_not_found; physiotherapy PlanExercise: 403 ROW_SCOPE_DENIED)."""
        child_of, f = parent_of.get(table), all_facts.get(table)
        if (child_of and f and f["stamped"] and child_of in routes
                and (set(roles_for(child_of)) <= set(roles_for(table))
                     or (f["open_writers"] is not None and set(roles_for(child_of)) <= f["open_writers"]))):
            return child_of
        return None

    def blind(role: str, target: str) -> bool:
        """`role` can read NO row of `target` (a table of this pack): it neither reads every row nor makes any (an owner-scoped reader of
        its own rows is not blind)."""
        readers = (all_facts.get(target) or {}).get("open_readers")
        return readers is not None and role not in readers and role not in roles_for(target)

    def makers_of(table: str) -> list[str]:
        """The roles that make this table's rows in the demo: `roles_for`, but a role that can read no row of a REQUIRED reference's target in
        this pack is held out (delivery ProofOfDelivery: the courier reads only the orders assigned to them, and the customers made these).
        Mockuper picks the parent at random, so the server would refuse the link (422 bond_target_not_found, REG-336). With none left, ADMIN
        makes them when the pack lets ADMIN write the table and read the targets. A child made by its parent's creators is not held out."""
        roles = roles_for(table)
        targets = [t for _col, t, required in _api_refs(api_docs, table) if required and t in own_tables and t != table]
        if not targets or parent_creator(table) or not any(blind(r, t) for r in roles for t in targets):
            return roles
        sighted = [r for r in roles if not any(blind(r, t) for t in targets)]
        f = all_facts.get(table)
        admin_writes = f is None or f["admin_may_write"]   # a conditional `ADMIN && parent is not DELIVERED` counts: the demo meets it
        admin_reads = all((all_facts.get(t) or {}).get("open_readers") is None or ADMIN in all_facts[t]["open_readers"] for t in targets)
        held_out = [r for r in roles if r not in sighted]
        if sighted or (admin_writes and admin_reads):
            if ("held", table) not in seen_notes:
                seen_notes.add(("held", table))
                notes.append(f"{table}: made by {', '.join(sighted or [ADMIN])}, not by {', '.join(held_out)}: they can read no row of the table it "
                             f"points at, and the server refuses a link to a row they cannot read")
            return sighted or [ADMIN]
        return roles

    # An OPTIONAL reference to a table of THIS pack that a creating role can read NO row of (delivery DeliveryOrder.courierId: the customer
    # who makes the order neither reads every Courier nor makes one): the server refuses the link (422 bond_target_not_found, REG-336) and
    # Mockuper picks the target at random, so it is left empty. A role that makes rows of the target too keeps the link, and so does a child
    # made by its parent's creators (fleet FuelLog.driverId). An invariant that needs it later only needs it in states the demo never reaches.
    for table in tables:
        makers = [r for r in makers_of(parent_creator(table) or table) if r != ADMIN]

        cols = [(col, [r for r in makers if blind(r, target)]) for col, target, required in _api_refs(api_docs, table)
                if not required and target in own_tables and col not in uniq_of(table) and col not in nulled.get(table, [])]
        cols = [(col, who) for col, who in cols if who]
        if makers and cols:
            nulled[table] = nulled.get(table, []) + [col for col, _who in cols]
            for col, who in cols:
                notes.append(f"{table}.{col}: left empty, because {', '.join(who)} (who make the rows) can read no row of the target and the server "
                             f"refuses a link to a row they cannot read")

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
        # Mockuper's local free text falls back to Latin lorem ipsum in pt_BR; this key writes Portuguese (opt-in: it is part of the cache key)
        "local_text: pt",
        # a small group (PIX: 2 rows, a pool of 2 names) must not repeat a name: Mockuper draws a pool WITH replacement unless told otherwise
        # (gym-sol and repair-shop-sol audit RED D05 on payments__PaymentMethod); only the row that would repeat changes (Mockuper v4.6)
        "pool_spread: true",
        'period: "2026-01-01/2026-11-15"',
        "cache_dir: cache",
        "",
        "openapi:",
        "  ref_extensions: [x-npdev-ref]",
        "  lifecycle_extensions: [x-npdev-lifecycle]",
        "  ref_description_patterns: ['^id of (\\S+)$']",
        "  unique_extensions: [x-npdev-unique]",
        # every reference of an NPDev app is DECLARED (x-npdev-ref, or the description above): Mockuper's guess by the START of a column name
        # only errs, e.g. `taxId` (a CNPJ) became a foreign key to fiscal-br's TaxProfile by the prefix "tax" and got a UUID (fiscal-br audit D03).
        # The EXACT match (`userId` -> User) stays: it leaves the column unset when that table has no rows, which is what the demos rely on.
        "  name_prefix: false",
    ]
    # A flow's execute route is an ACTION, not an entity: Mockuper otherwise treats `/api/v1/flows/<flow>/execute` as a table to seed and
    # POSTs it an empty body, which the flow's own invariants refuse (leave::RequestLeave, approvals::RequestApproval: 422
    # INVARIANT_FAILED). What a flow creates is seeded through the concept's own route.
    excluded = [FLOW_EXECUTE_GLOB]
    if skipped:
        # `rows: 0` is not enough: Mockuper still insists that the PARENT of an empty child has rows. An excluded route is no entity at all.
        lines.append("  # a flow is an action, and the other packs' tables nothing here must point at: no entity, no rows")
        excluded += [routes[t] for t in skipped]
    else:
        lines.append("  # a flow is an action, not an entity: its execute route is never seeded")
    lines.append("  exclude_paths: " + _flow(excluded))
    lines += ["", "tables:"]

    # A CHILD with a UNIQUE reference to a `light` table (the ONE row added only to satisfy an optional link) is one-to-one with it: one
    # child per parent, and the light table needs as many rows as there are parents (property-sales PropertyShowing.appointment: 1-3
    # showings per listing but ONE appointment row, and Mockuper refused: "UNIQUE declarado, mas so ha 1 valor possivel para 8
    # linha(s)"). A target that already has its usual rows is left alone: marketplace SellerListing.listing seeds fine as it is.
    one_to_one_children: dict[str, list[str]] = {}
    for t in tables:
        if t in parent_of:
            for col, target, _required in _api_refs(api_docs, t):
                if col in uniq_of(t) and target in light and target != parent_of[t]:
                    one_to_one_children.setdefault(target, []).append(t)
    single_children = {c for kids in one_to_one_children.values() for c in kids}
    # A child whose UNIQUE reference is to its OWN parent has at most one row per parent (e-signature SignatureEvidence.signatureRequest:
    # 1-3 per request broke the uniqueness).
    single_children |= {t for t in tables if t in parent_of
                        and any(col in uniq_of(t) and target == parent_of[t] for col, target, _required in _api_refs(api_docs, t))}

    def rows_of(table: str) -> int | None:
        """Rows to make (None: a child, its count comes from per_parent). A UNIQUE reference is one-to-one: never more rows than its target."""
        if table in parent_of:
            return None
        rows = 1 if table in light else FOREIGN_ROWS if table in foreign_tables else (PARENT_ROWS if table in pointed_at else ROOT_ROWS)
        for col, target, _required in _api_refs(api_docs, table):
            if col in uniq_of(table) and target in linked:
                rows = min(rows, 1 if target in light else FOREIGN_ROWS if target in foreign_tables else PARENT_ROWS)
        for child in one_to_one_children.get(table, []):
            rows = max(rows, total_rows(child))
        return rows

    def total_rows(table: str) -> int:
        """An upper bound of the rows a table ends with: a root's own rows, a child's parents times its most per parent."""
        if table in parent_of:
            return total_rows(parent_of[table]) * (1 if table in single_children else CHILD_PER_PARENT[1])
        return rows_of(table) or 1

    output_tables: list[str] = []
    for table in foreign_tables + tables:
        is_foreign = table in foreign_tables
        f = all_facts.get(table)
        life = None if is_foreign else _lifecycle(api_docs, table)
        child_of = parent_of.get(table)
        lines.append(f"  {table}:")
        if child_of:
            most = 1 if table in single_children else CHILD_PER_PARENT[1]
            lines.append(f"    per_parent: {{{child_of}: {{min: {CHILD_PER_PARENT[0]}, max: {most}}}}}")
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
        tax_ids = _tax_id_local(api_docs, table, set(examples) | set(hints))   # before the UNIQUE rule: that one would give a taxId an 8-digit ean8
        local_unique = _unique_local(api_docs, table, list(dict.fromkeys(uniq + group_cols)), set(hints) | set(tax_ids))
        local_unique.update(tax_ids)
        local_unique.update(_hash_local(api_docs, table, set(examples) | set(hints) | set(local_unique)))
        local_unique.update(_long_text_local(api_docs, table, set(examples) | set(hints) | set(local_unique)))
        semantic = _semantic_values(api_docs, table, set(examples) | set(hints) | set(local_unique))
        for col in uniq:
            if col in hints:
                notes.append(f"{table}.{col} is unique AND has an exact size: the AI writes it, and may repeat a value (Mockuper then stops)")
        ordered = {o["later"]: o for o in (f["orders"] if f else [])
                   if o["later"] not in set(examples) | set(hints) | set(local_unique) | set(server_owned)
                   and not BIRTH_NAME.search(o["earlier"])}
        for o in (f["orders"] if f else []):   # Mockuper already puts a birth date before the period, so the order holds without a rule
            if BIRTH_NAME.search(o["earlier"]) and o["later"] not in set(examples) | set(hints) | set(local_unique) | set(server_owned):
                notes.append(f"{table}.{o['later']} is not before {o['earlier']} (the pack's invariant): no `after` rule, because Mockuper "
                             f"generates {o['earlier']} as a birth date, before the period")
        taken = set(examples) | set(hints) | set(local_unique) | set(server_owned) | set(ordered) | set(nulled.get(table, []))
        needed_refs: list[str] = []
        state_cols = {s["field"]: s["values"] for s in (f["state_limits"] if f else [])
                      if s["field"] not in taken and s["field"] in _api_props(api_docs, table)}
        zero_cols = [z[1] for z in (f["zero_sides"] if f else []) if z[1] not in taken and z[1] not in blocked_fields(table)]
        taken |= set(state_cols) | set(zero_cols)
        pins_here = {c: v for c, v in pinned.get(table, {}).items() if c not in taken and c in _api_props(api_docs, table)}
        presence = []
        for p in (f["presence_pairs"] if f else []):
            props_here = _api_props(api_docs, table)
            others = [v for v in (props_here.get(p["field"]) or {}).get("enum") or [] if v != p["value"]]
            if (others and p["target"] in props_here and not ({p["field"], p["target"]} & (taken | set(pins_here) | set(blocked_fields(table))))):
                presence.append({**p, "others": others})
                taken |= {p["field"], p["target"]}
                notes.append(f"{table}: no {p['value']} rows, because the pack names {p['target']} exactly when {p['field']} is {p['value']} and "
                             f"Mockuper cannot name a real user: the rows stay {'/'.join(others)} and {p['target']} stays empty")
        few_rows = rows_of(table)
        active_cols =[c for c in ACTIVE_COLUMNS if (table in light or table in pointed_at or is_foreign) and few_rows is not None
                       and few_rows <= FEW_ROWS and c not in taken and c not in pins_here and c not in blocked_fields(table)
                       and _api_props(api_docs, table).get(c, {}).get("type") == "boolean"]
        pairs = [(lo, up) for lo, up in (f["numeric_pairs"] if f else []) if lo not in taken and up not in taken
                 and lo not in blocked_fields(table) and up not in blocked_fields(table)]
        sums = [s for s in (f["numeric_sums"] if f else [])
                if not ({s["total"], *s["parts"]} & (taken | {c for pair in pairs for c in pair} | set(blocked_fields(table))))]
        products = [r for r in (f["numeric_products"] if f else [])
                    if not ({*r["factors"], r["bound"]} & (taken | {c for pair in pairs for c in pair} | {c for s in sums for c in (s["total"], *s["parts"])}
                                                           | set(blocked_fields(table))))]
        ranges = [r for r in (f["literal_ranges"] if f else []) if r["field"] in _api_props(api_docs, table)
                  and r["field"] not in (taken | {c for pair in pairs for c in pair} | {c for s in sums for c in (s["total"], *s["parts"])}
                                         | set(blocked_fields(table)))]
        distincts = [r for r in (f["distinct_refs"] if f else []) if r["second"] not in (taken | set(blocked_fields(table)))
                     and {r["first"], r["second"]} <= set(_api_props(api_docs, table))]
        taken |= (set(pins_here) | set(active_cols) | {c for pair in pairs for c in pair} | {c for s in sums for c in (s["total"], *s["parts"])}
                  | {c for r in products for c in (*r["factors"], r["bound"])} | {r["field"] for r in ranges} | {r["second"] for r in distincts})
        numeric_nulls = [c for c in (f["numeric_nulls"] if f else []) if c not in taken and c not in blocked_fields(table)]
        # an ordered date (`completedOn after dueOn`) is a decision column too: it keeps its `after` rule and gains the `only_when` (lgpd-retention)
        state_needs = (f["state_needs"] if f else {})
        decision_cols = _decision_columns(api_docs, table, (taken - set(examples) - set(hints) - set(local_unique) - set(ordered))
                                          | set(blocked_fields(table)) | set(uniq) | set(group_cols) | set(numeric_nulls), state_needs)
        state_cols = {c: v for c, v in state_cols.items() if c not in pins_here}
        if (server_owned or hints or local_unique or examples or nulled.get(table) or ordered or numeric_nulls or pins_here or pairs
                or state_cols or zero_cols or active_cols or sums or products or distincts or ranges or presence or decision_cols or semantic):
            lines.append("    columns:")
            columns_at = len(lines)
            for p in presence:
                weights = ", ".join(f"{v}: 1" for v in p["others"])
                lines.append(f"      {p['field']}: {{weights: {{{weights}}}}}   # the pack names {p['target']} only while {p['field']} is {p['value']}: the rows stay in the other states")
                lines.append(f"      {p['target']}: {{null_rate: 1}}   # left empty: nobody is named before {p['value']}")
            for col, values in state_cols.items():
                weights = ", ".join(f"{v}: 1" for v in values)
                lines.append(f"      {col}: {{weights: {{{weights}}}}}   # the pack's invariant needs a field Mockuper cannot always fill in the other states")
            for col in zero_cols:
                lines.append(f"      {col}: {{values: [0]}}   # the pack's invariant: one of two amounts is always zero")
            for col in active_cols:
                lines.append(f"      {col}: {{values: [true]}}   # a parent of few rows: the AI plan may point children only at the active ones")
            for col, value in pins_here.items():
                lines.append(f"      {col}: {{weights: {{{value}: 1}}}}   # the children's write rule needs this state: the rows stay in it")
            for lo, up in pairs:
                lines.append(f"      {lo}: {{values: {_flow(LOWER_VALUES)}}}   # the pack's invariant keeps {up} >= {lo}")
                lines.append(f"      {up}: {{values: {_flow(UPPER_VALUES)}}}")
            for s in sums:
                for part in s["parts"]:
                    lines.append(f"      {part}: {{values: {_flow(LOWER_VALUES)}}}   # the pack's invariant keeps {s['total']} >= {' + '.join(s['parts'])}")
                lines.append(f"      {s['total']}: {{values: {_flow(SUM_UPPER_VALUES)}}}")
            for r in products:
                first, second = r["factors"]
                lines.append(f"      {first}: {{values: {_flow(PRODUCT_QUANTITY)}}}   # the pack's invariant keeps {first} * {second} >= {r['bound']}")
                lines.append(f"      {second}: {{values: {_flow(PRODUCT_PRICE)}}}")
                lines.append(f"      {r['bound']}: {{values: {_flow(PRODUCT_SMALL)}}}")
            for r in distincts:
                lines.append(f"      {r['second']}: {{distinct_from: {r['first']}}}   # the pack's invariant: {r['first']} != {r['second']} (two different rows)")
            for r in ranges:
                lines.append(f"      {r['field']}: {{values: {_flow(r['values'])}}}   # the pack's invariant keeps it between {r['values'][0]} and {r['values'][-1]}")
            for col in numeric_nulls:
                lines.append(f"      {col}: {{null_rate: 1}}   # the pack's invariant keeps it below another number: left empty")
            for col, o in ordered.items():
                if o.get("datetime") and SPAN_END.fullmatch(col) and SPAN_START.fullmatch(o["earlier"]):
                    lines.append(f"      {col}: {{after: {o['earlier']}, gap_minutes: {{min: 30, max: 90}}, gap_step_minutes: 15}}"
                                 f"   # the pack's invariant: {col} is not before {o['earlier']}; the span is minutes, not days")
                    continue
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
            for col, values in semantic.items():
                if not any(line.startswith(f"      {col}: {{") for line in lines[columns_at:]):   # a rule an invariant already wrote stays
                    lines.append(f"      {col}: {{values: {_flow(values)}}}   # a plausible domain: left to the AI it became foreign currencies and impossible numbers")
            for col, (status_field, states) in decision_cols.items():
                clause = f"only_when: {{column: {status_field}, in: {_flow(states)}}}"
                at = next((i for i in range(columns_at, len(lines)) if lines[i].startswith(f"      {col}: {{")), None)
                if at is None and col in state_needs and PERSON_COLUMN.search(col):
                    lines.append(f"      {col}: {{strategy: local, faker: name, {clause}}}   # the pack's invariant needs a person here: made locally, never left empty")
                elif at is None:
                    why = ("the pack's invariant needs a value in these states (and in the ones a row reaches from them), none before"
                           if col in state_needs else "a decision is recorded only once the row has left its first state")
                    lines.append(f"      {col}: {{{clause}}}   # {why}")
                else:
                    lines[at] = _with_clause(lines[at], clause)
        output_tables.append(table)

    lines += ["", "output:", "  api:", f"    base_url_env: {TARGET_URL_ENV}", "    rps: 20", "    identities:"]
    for ident in identities:
        lines.append(f"      {ident['name']}: {{type: header, header_name: X-Api-Key, value_env: {ident['keyEnv']}, roles: [{ident['role']}]}}")
    lines.append("    tables:")
    for table in output_tables:
        is_foreign = table in foreign_tables
        route = routes[table]
        roles = makers_of(table)
        names = [n for r in roles for n in by_role.get(r, [])] or [identities[0]["name"]]
        f = all_facts.get(table)
        life = None if is_foreign else _lifecycle(api_docs, table)
        child_of = parent_of.get(table)
        server_owned = [c for c in ((f["rollups"] + f["stamped"]) if f else []) if c not in _api_readonly(api_docs, table)]
        parts = [f"path: {route}"]
        if parent_creator(table):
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
            # A concept that `specializes` another one inherits fields the pack.json does not list (food-delivery FoodOrder: dropoffAddress, fleet
            # Driver: personId; the server answered 400 "Required field is missing"). The api-docs name them: the REQUIRED, writable ones are sent too.
            required_api = ((((api_docs.get("components") or {}).get("schemas") or {}).get(table) or {}).get("required")) or []
            inherited = [c for c in required_api if c in _api_props(api_docs, table) and c not in f["fields"] and c != "id"
                         and c not in _api_readonly(api_docs, table)]
            for col in [*f["fields"], *inherited]:
                if col in skip:
                    continue
                lines.append(f"          {col}: {_quote('{' + col + '}')}")
            if life_field and life_field not in f["fields"] and life_field not in inherited:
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
