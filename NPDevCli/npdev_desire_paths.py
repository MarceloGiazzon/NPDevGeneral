"""Desire paths: rewrite the shapes AI authors keep guessing into canonical model.json.

Every rule here comes from `scripts/ai/bench/run_bench.py mine` -- a construct several models wrote
the same wrong way, where the canonical meaning is unambiguous. The rewrite is deterministic and
fully reported: each change is one {"rule", "path", "wrote", "now"} entry, so a human (or the AI on
its next turn) sees exactly what NPDev changed. Anything without one clear canonical reading is left
alone for the validator to report -- above all anything security-relevant (a flow's requiredRole is
never dropped).
"""

from __future__ import annotations

import copy
import json
import re
from pathlib import Path
from typing import Any

MODE_SYNONYMS = {
    "list": "query", "read": "query", "get": "query", "find": "query", "search": "query",
    "browse": "query", "view": "query", "lookup": "query", "fetch": "query", "retrieve": "query",
    "add": "create", "new": "create", "insert": "create",
    "edit": "update", "patch": "update", "modify": "update",
    "remove": "delete", "destroy": "delete",
}

# role operation verbs -> the four the DSL knows. Anything not listed reads as a state change of an
# existing row (approve, resolve, decide...), which is an update.
READ_VERBS = {"read", "list", "view", "get", "search", "find", "query", "browse"}
CREATE_VERBS = {"create", "add", "new", "insert", "submit", "report", "open", "request"}
DELETE_VERBS = {"delete", "remove", "destroy"}
CRUD_ORDER = ["read", "create", "update", "delete"]


def _key(name: str) -> str:
    return re.sub(r"[^a-z0-9]", "", str(name).lower())


def _op(verb: str) -> str:
    v = _key(verb.split("-")[0].split("_")[0]) if verb else ""
    if v in READ_VERBS:
        return "read"
    if v in CREATE_VERBS:
        return "create"
    if v in DELETE_VERBS:
        return "delete"
    return "update"


def _ops(verbs) -> list[str]:
    found = {_op(str(v)) for v in verbs if str(v).strip()}
    return [o for o in CRUD_ORDER if o in found]


class _Concepts:
    def __init__(self, model: dict):
        self.names = [c["name"] for c in model.get("concepts", []) or []
                      if isinstance(c, dict) and isinstance(c.get("name"), str)]

    def match(self, written: str) -> str | None:
        """Exact (case/punctuation-insensitive), else the one concept the word prefixes or is in."""
        k = _key(written)
        if not k:
            return None
        for name in self.names:
            if _key(name) == k:
                return name
        for test in (lambda n: n.startswith(k), lambda n: k in n):
            hits = [n for n in self.names if test(_key(n))]
            if len(hits) == 1:
                return hits[0]
        return None


def fix_model(model: Any) -> tuple[Any, list[dict]]:
    """Return (a fixed deep copy, the list of fixes). A non-object model comes back untouched."""
    if not isinstance(model, dict):
        return model, []
    model = copy.deepcopy(model)
    fixes: list[dict] = []

    def note(rule: str, path: str, wrote, now) -> None:
        fixes.append({"rule": rule, "path": path, "wrote": wrote, "now": now})

    _fix_removed_root_keys(model, note)
    _fix_pack_provides(model, note)
    _fix_provides_named_items(model, note)
    _fix_nested_role_bindings(model, note)
    concepts = _Concepts(model)
    _fix_flow_modes(model, note)
    _fix_flow_input_concept(model, note)
    _fix_roles(model, concepts, note)
    _fix_lifecycles(model, note)
    _fix_enum_fields(model, note)
    _fix_concept_ui(model, note)
    _fix_experiences(model, note)
    _fix_screens(model, note)
    _fix_screen_columns(model, note)
    _fix_data_sources(model, concepts, note)
    _fix_queries(model, note)
    _fix_rollups(model, note)
    _fix_field_types(model, note)
    _fix_field_derived(model, note)
    _fix_flow_steps(model, note)
    return model, fixes


# FORM P3-T9/T11: root keys the DSL no longer accepts. Only the rewrites with one clear canonical reading
# live here; `webhooks`, `orchestrations`/`orchestrationRules`, `fragments` and `procedures` need a human
# (the parser refuses each with a LEGACY_* diagnostic that says what to write instead).
_DEFAULT_ADAPTERS = {"persistence": "repository", "eventbus": "inproc"}
_NOTIFICATION_DEFAULT = "notification-inproc"
# Every earlier DSL generation an AI may still remember; the field is optional, so dropping it is the whole fix.
_OLD_DSL_VERSIONS = {"1", "1.0", "1.0.0", "2", "2.0", "2.0.0"}


def _fix_removed_root_keys(model: dict, note) -> None:
    if "model" in model and isinstance(model["model"], str):
        if "namespace" not in model:
            model["namespace"] = model.pop("model")
            note("root-model-to-namespace", "$.model", "model", "namespace")
        elif model["namespace"] == model["model"]:
            del model["model"]
            note("root-model-to-namespace", "$.model", "model", "(dropped, same as namespace)")
    if isinstance(model.get("contexts"), list) and "modules" not in model:
        model["modules"] = model.pop("contexts")
        note("root-contexts-to-modules", "$.contexts", "contexts", "modules")
    if isinstance(model.get("dslVersion"), str) and model["dslVersion"].strip() in _OLD_DSL_VERSIONS:
        old = model.pop("dslVersion")
        note("root-old-dsl-version-dropped", "$.dslVersion", f"dslVersion {old}", "(optional, defaults to the current DSL)")
    if "ruleProfiles" in model:
        del model["ruleProfiles"]
        note("root-rule-profiles-removed", "$.ruleProfiles", "ruleProfiles", "(removed, it never changed behaviour)")
    if isinstance(model.get("bindings"), list):
        _fix_bindings(model, note)


# What the app satisfies for a pack (`provides`) belongs to the APP, so the schema only accepts it at the model root; a pack
# entry (`packs[]`) takes `from`/`$ref`, `as` and `allowSideBySide`. AIs write it next to the pack it serves anyway (18 of 31
# stored pack models, c5 bench 2026-12-19) and the validator then says the app binds none of the pack's roles.
_PROVIDES_LISTS = ("roles", "capabilities", "network")


def _merge_provides(root: dict, nested: dict) -> dict | None:
    """`root` with `nested` merged in, or None when the merge has more than one reading: a key the schema does not know,
    a value of the wrong shape, or one role bound to two different app roles."""
    out = dict(root)
    for key, value in nested.items():
        if key in _PROVIDES_LISTS:
            current = out.get(key, [])
            if not (isinstance(value, list) and all(isinstance(x, str) and x for x in value) and isinstance(current, list)):
                return None
            out[key] = current + [x for x in value if x not in current]
        elif key == "roleBindings":
            current = out.get(key, {})
            if not (isinstance(value, dict) and all(isinstance(k, str) and isinstance(v, str) and v for k, v in value.items())
                    and isinstance(current, dict)):
                return None
            if any(k in current and current[k] != v for k, v in value.items()):
                return None
            out[key] = {**current, **value}
        else:
            return None
    return out


def _fix_pack_provides(model: dict, note) -> None:
    packs = model.get("packs")
    root = model.get("provides")
    if not isinstance(packs, list) or not (root is None or isinstance(root, dict)):
        return
    for i, entry in enumerate(packs):
        nested = entry.get("provides") if isinstance(entry, dict) else None
        if not isinstance(nested, dict) or not nested:
            continue
        merged = _merge_provides(root or {}, nested)
        if merged is None:
            continue  # more than one reading: the author decides, the validator still says what is wrong
        root = model["provides"] = merged
        del entry["provides"]
        note("pack-provides-to-root", f"$.packs[{i}].provides", f"packs[{i}].provides", "$.provides (the app's own, at the model root)")


def _fix_provides_named_items(model: dict, note) -> None:
    """`provides.roles|capabilities|network` are plain lists of names (`["sendMail"]`). An AI writes each item as an
    object (`{"name": "sendMail", "type": "email"}`), the resolver does not see the name, and the pack then "requires
    capability 'sendMail'" three rounds in a row (n-intake, c5-glm-2). An object whose `name` is a non-empty text has ONE
    reading -- that name; the schema has no place for the other keys, so only they are dropped. A missing, non-text or
    empty name, or any other item, has more than one reading and stays for the author."""
    provides = model.get("provides")
    if not isinstance(provides, dict):
        return
    for key in _PROVIDES_LISTS:
        items = provides.get(key)
        if not isinstance(items, list) or not any(isinstance(item, dict) for item in items):
            continue
        names = [item.get("name") if isinstance(item, dict) else item for item in items]
        if not all(isinstance(name, str) and name for name in names):
            continue
        provides[key] = list(dict.fromkeys(names))
        note("provides-items-to-names", f"$.provides.{key}", f"{key}[{{name, ...}}]", f"{key}[names only]")


def _fix_nested_role_bindings(model: dict, note) -> None:
    """`provides.roleBindings` is FLAT: each role an imported pack uses maps to one of the app's own roles
    (`{"accountant": "ShopAccountant"}`). An AI groups it by pack (`{"sales": {"accountant": "ShopAccountant"}}`), the
    app then binds no pack role at all and the same refusal comes back in every round (c5-glm-1 rep2 n-sales-steer and
    c5-glm-3 rep1 n-sales-with: 6 stored answers, 3 rounds each, never self-corrected). When EVERY value is a non-empty
    object of text -> text and no role is bound to two different app roles, there is one reading: merge the inner objects.
    A mix of flat and nested entries, a non-text value or a role bound twice differently stays for the author."""
    provides = model.get("provides")
    bindings = provides.get("roleBindings") if isinstance(provides, dict) else None
    if not isinstance(bindings, dict) or not bindings:
        return
    if not all(isinstance(inner, dict) and inner for inner in bindings.values()):
        return
    flat: dict = {}
    for inner in bindings.values():
        for role, app_role in inner.items():
            if not (isinstance(role, str) and role and isinstance(app_role, str) and app_role):
                return
            if flat.setdefault(role, app_role) != app_role:
                return
    provides["roleBindings"] = flat
    note("role-bindings-flatten", "$.provides.roleBindings", "roleBindings{pack: {role: appRole}}", "roleBindings{role: appRole}")


def _fix_bindings(model: dict, note) -> None:
    caps = model.get("capabilities")
    if not isinstance(caps, list):
        caps = model["capabilities"] = []
    by_name = {str(c.get("name", "")).lower(): c for c in caps if isinstance(c, dict)}
    leftover = []
    for i, binding in enumerate(model["bindings"]):
        path = f"$.bindings[{i}]"
        if not (isinstance(binding, dict) and isinstance(binding.get("capability"), str)
                and isinstance(binding.get("adapter"), str)):
            leftover.append(binding)
            continue
        name, adapter = binding["capability"], binding["adapter"]
        cap = by_name.get(name.lower())
        is_default = (_DEFAULT_ADAPTERS.get(name.lower()) == adapter
                      or (cap is not None and str(cap.get("type", "")).lower() == "notificationcapability"
                          and adapter == _NOTIFICATION_DEFAULT))
        if is_default:
            note("binding-default-dropped", path, f"{name} -> {adapter}", "(derived by the compiler)")
        elif cap is None:
            caps.append({"name": name, "adapter": adapter})
            by_name[name.lower()] = caps[-1]
            note("binding-to-capability-adapter", path, f"{name} -> {adapter}", f"capabilities[{name}].adapter")
        elif cap.get("adapter") in (None, adapter):
            cap["adapter"] = adapter
            note("binding-to-capability-adapter", path, f"{name} -> {adapter}", f"capabilities[{name}].adapter")
        else:
            leftover.append(binding)  # two different adapters for one capability: the author decides
    if leftover:
        model["bindings"] = leftover  # still refused by the parser, which says why
    else:
        del model["bindings"]
    if not caps:
        del model["capabilities"]


def _fix_flow_modes(model: dict, note) -> None:
    for i, flow in enumerate(model.get("flows") or []):
        inp = flow.get("input") if isinstance(flow, dict) else None
        if not isinstance(inp, dict) or not isinstance(inp.get("mode"), str):
            continue
        written = inp["mode"]
        canonical = MODE_SYNONYMS.get(written.strip().lower())
        if canonical:
            inp["mode"] = canonical
            note("flow-input-mode", f"$.flows[{i}].input.mode", written, canonical)


def _fix_flow_input_concept(model: dict, note) -> None:
    """`input` needs `concept`; a flow that already names its `concept` and wrote `input: {mode}` alone means that same concept."""
    for i, flow in enumerate(model.get("flows") or []):
        if not isinstance(flow, dict) or not isinstance(flow.get("input"), dict):
            continue
        concept = flow.get("concept")
        if "concept" not in flow["input"] and isinstance(concept, str) and concept.strip():
            wrote = dict(flow["input"])
            flow["input"]["concept"] = concept
            note("flow-input-concept", f"$.flows[{i}].input", wrote, dict(flow["input"]))


def _fix_roles(model: dict, concepts: _Concepts, note) -> None:
    for i, role in enumerate(model.get("roles") or []):
        if not isinstance(role, dict):
            continue
        base = f"$.roles[{i}]"
        if "name" not in role:
            for alias in ("roleId", "id", "role", "roleName"):
                if isinstance(role.get(alias), str):
                    role["name"] = role.pop(alias)
                    note("role-name", f"{base}.{alias}", alias, "name")
                    break
        if "description" in role:
            note("role-description", f"{base}.description", role.pop("description"), None)

        access: dict[str, set] = {}
        raw = role.get("concepts")
        if isinstance(raw, list):
            role.pop("concepts")
            if all(isinstance(x, str) for x in raw):
                # ["read","create"] with no concept: the role's operations on every concept
                for name in concepts.names:
                    access.setdefault(name, set()).update(_ops(raw))
            else:
                for entry in raw:
                    if not isinstance(entry, dict):
                        continue
                    name = concepts.match(entry.get("concept") or entry.get("name") or "")
                    verbs = entry.get("permissions") or entry.get("operations") or entry.get("ops") or []
                    if name:
                        access.setdefault(name, set()).update(_ops(verbs))
            note("role-concepts-list", f"{base}.concepts", raw, None)
        elif isinstance(raw, dict):
            for written, verbs in raw.items():
                name = concepts.match(written) or written
                verbs = verbs if isinstance(verbs, list) else [verbs] if isinstance(verbs, str) else []
                ops = _ops(verbs)
                access.setdefault(name, set()).update(ops)
                if name != written:
                    note("role-concept-name", f"{base}.concepts.{written}", written, name)
                if sorted(map(str, verbs)) != sorted(ops):
                    note("role-concept-ops", f"{base}.concepts.{written}", verbs, ops)

        # "concept:verb" strings, in permissions[] or wrongly in grants[] (grants are platform
        # Permission names such as EXECUTE_FLOW; boot rejects anything else)
        for key in ("permissions", "grants"):
            items = role.get(key)
            if not isinstance(items, list):
                continue
            keep = []
            moved = []
            for item in items:
                if isinstance(item, str) and ":" in item:
                    prefix, verb = item.split(":", 1)
                    name = concepts.match(prefix)
                    if name:
                        access.setdefault(name, set()).add(_op(verb))
                        moved.append(item)
                        continue
                if key == "grants":
                    keep.append(item)
            if key == "permissions":
                role.pop("permissions")
                note("role-permissions", f"{base}.permissions", items, "concepts")
            elif moved:
                if keep:
                    role["grants"] = keep
                else:
                    role.pop("grants")
                note("role-grants-concept-ops", f"{base}.grants", moved, "concepts")

        if access:
            merged = {name: [o for o in CRUD_ORDER if o in ops] for name, ops in access.items()}
            merged = {name: ops for name, ops in merged.items() if ops}
            if merged:
                role["concepts"] = merged
            elif "concepts" in role and not role["concepts"]:
                role.pop("concepts")


def _fix_lifecycles(model: dict, note) -> None:
    for ci, concept in enumerate(model.get("concepts") or []):
        lc = concept.get("lifecycle") if isinstance(concept, dict) else None
        if not isinstance(lc, dict):
            continue
        base = f"$.concepts[{ci}].lifecycle"
        for alias in ("field", "statusFieldName", "stateField"):
            if alias in lc and "statusField" not in lc:
                lc["statusField"] = lc.pop(alias)
                note("lifecycle-status-field", f"{base}.{alias}", alias, "statusField")

        transitions = []
        for ti, t in enumerate(lc.get("transitions") or []):
            if not isinstance(t, dict):
                transitions.append(t)
                continue
            tpath = f"{base}.transitions[{ti}]"
            if "name" in t:
                name = t.pop("name")
                if "event" not in t:
                    t["event"] = name
                note("lifecycle-transition-name", f"{tpath}.name", "name", "event")
            if isinstance(t.get("action"), str):
                action = t.pop("action")
                t.setdefault("event", action)
                note("lifecycle-transition-action", f"{tpath}.action", action, "event")
            src = t.get("from")
            if isinstance(src, list):
                for one in src:
                    transitions.append({**t, "from": one})
                note("lifecycle-transition-from-list", f"{tpath}.from", src, f"{len(src)} transitions")
            else:
                transitions.append(t)
        if "transitions" in lc:
            lc["transitions"] = transitions

        states = lc.get("states")
        if isinstance(states, list) and any(isinstance(s, str) for s in states):
            lc["states"] = [{"value": s} if isinstance(s, str) else s for s in states]
            note("lifecycle-states-strings", f"{base}.states", states, "objects")
        _fix_state_keys(lc, base, transitions, note)
        initial = lc.pop("initial", None) if not isinstance(lc.get("initial"), bool) else None
        terminal: list = []
        for alias in ("final", "terminal", "finalStates", "terminalStates"):
            if alias in lc:
                value = lc.pop(alias)
                terminal += value if isinstance(value, list) else [value]
                note("lifecycle-terminal", f"{base}.{alias}", value, "states[].terminal")
        if initial is not None:
            note("lifecycle-initial", f"{base}.initial", initial, "states[].initial")
        if initial is None and not terminal:
            continue
        if not isinstance(lc.get("states"), list):
            order = [initial] if isinstance(initial, str) else []
            for t in transitions:
                if isinstance(t, dict):
                    order += [t.get("from"), t.get("to")]
            order += terminal
            seen = []
            for value in order:
                if isinstance(value, str) and value != "*" and value not in seen:
                    seen.append(value)
            lc["states"] = [{"value": v} for v in seen]
        for state in lc["states"]:
            if not isinstance(state, dict):
                continue
            if isinstance(initial, str) and state.get("value") == initial:
                state["initial"] = True
            if state.get("value") in terminal:
                state["terminal"] = True


def _fix_state_keys(lc: dict, base: str, transitions: list, note) -> None:
    """A state is `{value, label?, initial?, terminal?, allowedActions?}`. Two measured misspellings with one reading each:
    `name` is the state's `value`; and `transitions: ["start"]` INSIDE a state repeats what the top-level `transitions[]`
    already says (same `from` state, same `event`), so it is dropped only then, never when it would lose information."""
    states = lc.get("states")
    if not isinstance(states, list):
        return
    for si, state in enumerate(states):
        if not isinstance(state, dict):
            continue
        path = f"{base}.states[{si}]"
        if isinstance(state.get("name"), str) and "value" not in state:
            state["value"] = state.pop("name")
            note("lifecycle-state-name", f"{path}.name", "name", "value")
        inside = state.get("transitions")
        if isinstance(inside, list) and inside and all(isinstance(e, str) for e in inside):
            events_from_here = {t.get("event") for t in transitions if isinstance(t, dict) and t.get("from") == state.get("value")}
            if all(e in events_from_here for e in inside):
                del state["transitions"]
                note("lifecycle-state-transitions-redundant", f"{path}.transitions", inside, "(already in transitions[])")


def _is_string_type(written) -> bool:
    """`string`, or a spelling the field-type table maps to it (text, varchar, ...)."""
    key = written.strip().lower() if isinstance(written, str) else ""
    return key == "string" or FIELD_TYPE_ALIASES.get(key) == "string"


def _fix_enum_fields(model: dict, note) -> None:
    """A text field that lists `enumValues` IS an enum (the validator refuses enumValues on any other type), and a lifecycle's
    `statusField` must be an enum whose values are the states (it refuses a text field there). Both have one reading.
    Left alone: a non-text type (an array/reference/number with enumValues is a different mistake), a field that already has
    values, a derived one, a default that is not a state, a duplicated state, or a statusField that names no/two fields."""
    for ci, concept in enumerate(model.get("concepts") or []):
        if not isinstance(concept, dict) or not isinstance(concept.get("fields"), list):
            continue
        fields = concept["fields"]
        for fi, field in enumerate(fields):
            values = field.get("enumValues") if isinstance(field, dict) else None
            if isinstance(values, list) and values and _is_string_type(field.get("type")):
                written = field["type"]
                field["type"] = "enum"
                note("field-enum-values-type", f"$.concepts[{ci}].fields[{fi}].type", written, "enum")
        lifecycle = concept.get("lifecycle")
        status = lifecycle.get("statusField") if isinstance(lifecycle, dict) else None
        if not isinstance(status, str) or not status.strip() or not isinstance(lifecycle.get("states"), list):
            continue
        states = [s.get("value") if isinstance(s, dict) else s for s in lifecycle["states"]]
        if not states or not all(isinstance(s, str) and s.strip() for s in states) or len(set(states)) != len(states):
            continue
        hits = [fi for fi, f in enumerate(fields) if isinstance(f, dict) and f.get("name") == status.strip()]
        if len(hits) != 1:
            continue
        field = fields[hits[0]]
        if (not _is_string_type(field.get("type")) or field.get("enumValues") or "derivedExpression" in field
                or "defaultExpression" in field or (field.get("default") is not None and field["default"] not in states)):
            continue
        written = field["type"]
        field["type"] = "enum"
        field["enumValues"] = list(states)
        note("lifecycle-status-field-enum", f"$.concepts[{ci}].fields[{hits[0]}]", {"type": written},
             {"type": "enum", "enumValues": list(states)})


def _fix_concept_ui(model: dict, note) -> None:
    """`ui.pluralLabel` has no slot in the schema; when `ui.label` already names the concept the plural is simply dropped
    (a lone `pluralLabel` stays: turning it into `label` would put a plural where the singular goes)."""
    for ci, concept in enumerate(model.get("concepts") or []):
        ui = concept.get("ui") if isinstance(concept, dict) else None
        if not isinstance(ui, dict) or not isinstance(ui.get("label"), str) or not ui["label"].strip():
            continue
        for key in CONCEPT_UI_DROPPED_KEYS:
            if key in ui:
                note("concept-ui-plural-label", f"$.concepts[{ci}].ui.{key}", f"{key}: {ui.pop(key)}",
                     "(dropped, ui.label is the one display name)")


def _fix_screen_columns(model: dict, note) -> None:
    """screens[].columns[] objects are `{value, label?, format?, ...}`; `name` / `field` is the `value` (the field the column shows).
    Both written at once is ambiguous and stays."""
    for si, screen in enumerate(model.get("screens") or []):
        columns = screen.get("columns") if isinstance(screen, dict) else None
        if not isinstance(columns, list):
            continue
        for ci, column in enumerate(columns):
            if not isinstance(column, dict) or "value" in column:
                continue
            hits = [a for a in COLUMN_KEY_ALIASES if isinstance(column.get(a), str) and column[a].strip()]
            if len(hits) == 1 and not any(a in column for a in COLUMN_KEY_ALIASES if a != hits[0]):
                columns[ci] = {("value" if k == hits[0] else k): v for k, v in column.items()}
                note("screen-column-value-alias", f"$.screens[{si}].columns[{ci}].{hits[0]}", hits[0], "value")


_EXPERIENCE_NAME = re.compile(r"^[a-z][a-z0-9-]*$")


def _kebab(name: str) -> str:
    """`VisitorExperience` / `Visitor Experience` / `visitor_experience` -> `visitor-experience`; `HRPortal` -> `hr-portal`."""
    text = re.sub(r"(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])", "-", name.strip())
    return re.sub(r"[^A-Za-z0-9]+", "-", text).strip("-").lower()


def _fix_experiences(model: dict, note) -> None:
    """experiences[]: `for` is a LIST of role names (a lone string is wrapped; `role` is the same key spelled the way people say it),
    `name` is a URL segment (lower-case kebab), a navigation entry is `{screen, label?}` (a bare string is the screen; `title` is
    the `label`). Every one has a single reading; anything else is left to the validator."""
    experiences = model.get("experiences")
    if not isinstance(experiences, list):
        return
    names = [e.get("name") for e in experiences if isinstance(e, dict)]
    for ei, exp in enumerate(experiences):
        if not isinstance(exp, dict):
            continue
        base = f"$.experiences[{ei}]"
        if isinstance(exp.get("role"), str) and "for" not in exp and "," not in exp["role"]:
            exp["for"] = [exp.pop("role")]
            note("experience-role-to-for", f"{base}.role", "role", "for")
        elif isinstance(exp.get("for"), str) and "," not in exp["for"]:
            written = exp["for"]
            exp["for"] = [written]
            note("experience-for-string", f"{base}.for", written, [written])
        name = exp.get("name")
        if isinstance(name, str) and not _EXPERIENCE_NAME.match(name):
            kebab = _kebab(name)
            if _EXPERIENCE_NAME.match(kebab) and kebab not in names:
                exp["name"] = kebab
                names.append(kebab)
                note("experience-name-kebab", f"{base}.name", name, kebab)
        _fix_navigation(exp.get("navigation"), f"{base}.navigation", "screen", note)
        admin = exp.get("admin")
        if isinstance(admin, dict):
            _fix_navigation(admin.get("navigation"), f"{base}.admin.navigation", None, note)


def _fix_navigation(items, base: str, bare_key: str | None, note) -> None:
    """`title` -> `label` on a navigation entry; for an experience (not the admin one) a bare string is `{screen: <it>}`."""
    if not isinstance(items, list):
        return
    for ni, item in enumerate(items):
        path = f"{base}[{ni}]"
        if isinstance(item, str) and bare_key:
            items[ni] = {bare_key: item}
            note("experience-navigation-string", path, item, {bare_key: item})
        elif isinstance(item, dict) and isinstance(item.get("title"), str) and "label" not in item:
            item["label"] = item.pop("title")
            note("experience-navigation-title-to-label", f"{path}.title", "title", "label")


def _fix_screens(model: dict, note) -> None:
    """screens[]: the title lives on the screen (`title`), not in a `ui` block (the answer that reached READY moved it itself); a panel's
    `dataSources` is a list of `{name, ...}`, so an object keyed by name is the same list written the other way round."""
    for si, screen in enumerate(model.get("screens") or []):
        if not isinstance(screen, dict):
            continue
        ui = screen.get("ui")
        if isinstance(ui, dict) and isinstance(ui.get("title"), str) and "title" not in screen:
            screen["title"] = ui.pop("title")
            if not ui:
                del screen["ui"]
            note("screen-ui-title", f"$.screens[{si}].ui.title", "ui.title", "title")
        panel = screen.get("panel")
        sources = panel.get("dataSources") if isinstance(panel, dict) else None
        if isinstance(sources, dict) and sources and all(isinstance(v, dict) and v.get("name", k) == k for k, v in sources.items()):
            panel["dataSources"] = [{"name": k, **{a: b for a, b in v.items() if a != "name"}} for k, v in sources.items()]
            note("panel-datasources-object", f"$.screens[{si}].panel.dataSources", "object keyed by name", "list of {name, ...}")


def _fix_data_sources(model: dict, concepts: _Concepts, note) -> None:
    # D-1 phase 3: a hand-written panel is the `panel` block of a screens[] entry
    for pi, screen in enumerate(model.get("screens") or []):
        panel = screen.get("panel") if isinstance(screen, dict) else None
        for di, ds in enumerate((panel or {}).get("dataSources") or [] if isinstance(panel, dict) else []):
            if not isinstance(ds, dict) or "kind" not in ds or "concept" in ds:
                continue
            if str(ds["kind"]).lower() in ("entity", "concept") and isinstance(ds.get("name"), str):
                name = concepts.match(ds["name"])
                if name:
                    ds.pop("kind")
                    ds["concept"] = name
                    note("datasource-kind-entity", f"$.screens[{pi}].panel.dataSources[{di}].kind", "entity",
                         f"concept: {name}")


# queries[].where / orderBy / groupBy are strings (`where: "stock < 5"`, `orderBy: ["stock desc"]`,
# `groupBy: ["stylist"]`); models keep writing them as {field, op, value} / {field, direction} objects
# (bench tier 3, 2026-11-01). Only the unambiguous shapes are rewritten.
WHERE_OPS = {"eq": "==", "==": "==", "=": "==", "ne": "!=", "neq": "!=", "!=": "!=", "lt": "<", "<": "<",
             "lte": "<=", "<=": "<=", "gt": ">", ">": ">", "gte": ">=", ">=": ">="}
ORDER_DIRECTIONS = {"asc": "", "ascending": "", "desc": " desc", "descending": " desc"}
_IDENT = re.compile(r"[A-Za-z_][A-Za-z0-9_.]*")


def _where_literal(value) -> str | None:
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, (int, float)):
        return json.dumps(value)
    if isinstance(value, str) and "'" not in value:
        return f"'{value}'"
    return None


# A query `where` is the expression grammar (QueryPredicateGrammar): `&&` `||` `!`, fields, literals, `$params.<name>`,
# `$user.id|actorId|tenantId`, and the clock functions `today()` / `now()`. SQL-minded authors write `AND`, `$currentUser.id`,
# `currentDate()` or a bare `today`; each has exactly one reading. Text inside a quoted literal is never touched.
_WHERE_WORD_OPS = ((re.compile(r"(?<![\w$.])and(?![\w.])", re.IGNORECASE), "&&"),
                   (re.compile(r"(?<![\w$.])or(?![\w.])", re.IGNORECASE), "||"))
_WHERE_USER = re.compile(r"\$(?:currentUser|me)(?:\.(id|actorId|tenantId))?(?![\w.])")
# `status IN ('Open', 'Done')` (SQL) -> `status in ['Open', 'Done']`; only a plain field and quoted literals, so NOT IN stays.
_WHERE_IN_LIST = re.compile(r"(?<![\w$.])(?!not\b)([A-Za-z_]\w*)\s+in\s*\(\s*(\x00\d+\x00(?:\s*,\s*\x00\d+\x00)*)\s*\)", re.IGNORECASE)
# `dueDate < new Date()` -> today() for a `date` field, now() for a `datetime` one; any other field type has two readings.
_WHERE_NEW_DATE = re.compile(r"(?<![\w$.])([A-Za-z_]\w*)(\s*(?:<=|>=|<|>|==|!=)\s*)new\s+Date\s*\(\s*\)")
_WHERE_CLOCK_FOR_TYPE = {"date": "today()", "datetime": "now()"}
_WHERE_DATE = re.compile(r"(?<![\w$.])(?:currentDate|current_date)(?:\s*\(\s*\))?(?![\w.(])", re.IGNORECASE)
_WHERE_CLOCK_WORD = re.compile(r"(?<![\w$.])(today|now)(?![\w.])(?!\s*\()")


def _where_chunks(text: str) -> list[tuple[bool, str]] | None:
    """`text` split into (is_quoted_literal, chunk); `'` or `"` opens a literal the same char closes (no escapes, as the
    expression lexer reads it). None when a quote is never closed -- then nothing is rewritten."""
    chunks: list[tuple[bool, str]] = []
    start = 0
    i = 0
    while i < len(text):
        if text[i] in "'\"":
            end = text.find(text[i], i + 1)
            if end < 0:
                return None
            if i > start:
                chunks.append((False, text[start:i]))
            chunks.append((True, text[i:end + 1]))
            start = i = end + 1
        else:
            i += 1
    if start < len(text):
        chunks.append((False, text[start:]))
    return chunks


def _where_in_lists(where: str) -> str:
    """`field IN ('a', 'b')` -> `field in ['a', 'b']`. The quoted literals are lifted out first so the list can be matched
    as one piece; text inside them is never touched."""
    chunks = _where_chunks(where)
    if chunks is None or not any(quoted for quoted, _ in chunks):
        return where
    literals: list[str] = []
    parts = []
    for quoted, chunk in chunks:
        if quoted:
            parts.append(f"\x00{len(literals)}\x00")
            literals.append(chunk)
        else:
            parts.append(chunk)
    def as_list(m) -> str:
        ids = re.findall(r"\x00(\d+)\x00", m.group(2))
        return m.group(1) + " in [" + ", ".join("\x00" + i + "\x00" for i in ids) + "]"

    masked = _WHERE_IN_LIST.sub(as_list, "".join(parts))
    return re.sub(r"\x00(\d+)\x00", lambda m: literals[int(m.group(1))], masked)


def _where_dialect(where: str, fields: set[str] | None, types: dict[str, str] | None = None) -> str:
    """`where` with the SQL-flavoured spellings turned into the grammar's own, outside quoted literals only.
    `fields` = the lower-cased field names of the query's concept; a word that is one of them is a field, never rewritten.
    None = the concept is unknown, so the bare `today` / `now` rewrite (which a field of that name would make wrong) is skipped.
    `types` = lower-cased field name -> lower-cased type, for the `new Date()` rewrite."""
    where = _where_in_lists(where)
    chunks = _where_chunks(where)
    if chunks is None:
        return where
    taken = fields or set()
    out = []
    for quoted, chunk in chunks:
        if not quoted:
            if types:
                chunk = _WHERE_NEW_DATE.sub(
                    lambda m: m.group(0) if m.group(1).lower() not in types or types[m.group(1).lower()] not in _WHERE_CLOCK_FOR_TYPE
                    else m.group(1) + m.group(2) + _WHERE_CLOCK_FOR_TYPE[types[m.group(1).lower()]], chunk)
            for pattern, symbol in _WHERE_WORD_OPS:
                chunk = pattern.sub(lambda m, s=symbol: m.group(0) if m.group(0).lower() in taken else s, chunk)
            chunk = _WHERE_USER.sub(lambda m: "$user." + (m.group(1) or "id"), chunk)
            chunk = _WHERE_DATE.sub(lambda m: m.group(0) if m.group(0).lower().rstrip("() ") in taken else "today()", chunk)
            if fields is not None:
                chunk = _WHERE_CLOCK_WORD.sub(lambda m: m.group(0) if m.group(1) in taken else m.group(1) + "()", chunk)
        out.append(chunk)
    return "".join(out)


def _fix_queries(model: dict, note) -> None:
    concept_fields = {c["name"]: {str(f["name"]).lower() for f in c.get("fields") or [] if isinstance(f, dict) and isinstance(f.get("name"), str)}
                      for c in model.get("concepts") or [] if isinstance(c, dict) and isinstance(c.get("name"), str)}
    concept_types = {c["name"]: {str(f["name"]).lower(): str(f.get("type", "")).lower() for f in c.get("fields") or []
                                 if isinstance(f, dict) and isinstance(f.get("name"), str)}
                     for c in model.get("concepts") or [] if isinstance(c, dict) and isinstance(c.get("name"), str)}
    for qi, query in enumerate(model.get("queries") or []):
        if not isinstance(query, dict):
            continue
        for alias, canonical in QUERY_KEY_ALIASES.items():
            if alias in query and canonical not in query and isinstance(query[alias], (str, dict)):
                query[canonical] = query.pop(alias)
                note("query-key-alias", f"$.queries[{qi}].{alias}", alias, canonical)
        where = query.get("where")
        if isinstance(where, dict) and set(where) <= {"field", "op", "operator", "value"} and "field" in where:
            op = WHERE_OPS.get(str(where.get("op", where.get("operator", "eq"))).strip().lower())
            literal = _where_literal(where.get("value"))
            if op and literal is not None and isinstance(where["field"], str) and _IDENT.fullmatch(where["field"]):
                now = f"{where['field']} {op} {literal}"
                query["where"] = now
                note("query-where-object", f"$.queries[{qi}].where", where, now)
        where = query.get("where")
        if isinstance(where, str):
            of = query.get("concept") if isinstance(query.get("concept"), str) else None
            dialect = _where_dialect(where, concept_fields.get(of) if of else None, concept_types.get(of) if of else None)
            if dialect != where:
                query["where"] = dialect
                note("query-where-dialect", f"$.queries[{qi}].where", where, dialect)
        order = query.get("orderBy")
        if isinstance(order, list):
            for oi, item in enumerate(order):
                if not isinstance(item, dict) or "field" not in item or not isinstance(item["field"], str):
                    continue
                if set(item) == {"field", "desc"} and isinstance(item["desc"], bool):  # {field, desc: true} -- measured, c4-1 approval
                    order[oi] = item["field"] + (" desc" if item["desc"] else "")
                    note("query-orderby-object", f"$.queries[{qi}].orderBy[{oi}]", item, order[oi])
                    continue
                direction = str(item.get("direction", item.get("dir", item.get("order", "asc")))).strip().lower()
                if set(item) <= {"field", "direction", "dir", "order"} and direction in ORDER_DIRECTIONS:
                    order[oi] = item["field"] + ORDER_DIRECTIONS[direction]
                    note("query-orderby-object", f"$.queries[{qi}].orderBy[{oi}]", item, order[oi])
        group = query.get("groupBy")
        if isinstance(group, list):
            for gi, item in enumerate(group):
                if isinstance(item, dict) and set(item) == {"field"} and isinstance(item["field"], str):
                    group[gi] = item["field"]
                    note("query-groupby-object", f"$.queries[{qi}].groupBy[{gi}]", item, group[gi])
        elif isinstance(group, str) and _IDENT.fullmatch(group.strip()):  # `queries[].groupBy` is always a list (only screens take a string)
            query["groupBy"] = [group.strip()]
            note("query-groupby-string", f"$.queries[{qi}].groupBy", group, query["groupBy"])


# Spellings of rollups / field types, shared with
# npdev_validation_hints through one measured table (run_bench mine).
with open(Path(__file__).resolve().parent / "desire-path-aliases.json", encoding="utf-8") as _fh:
    _ALIASES = {o["id"]: o for o in json.load(_fh)["objects"]}
ROLLUP_KEY_ALIASES = _ALIASES["rollup"]["keyAliases"]
FIELD_TYPE_ALIASES = _ALIASES["fieldType"]["valueAliases"]
FIELD_DERIVED_ALIASES = _ALIASES["fieldDerived"]["keyAliases"]
FLOW_STEP_TYPE_ALIASES = _ALIASES["flowStepType"]["valueAliases"]
FLOW_STEP_KEY_ALIASES = _ALIASES["flowStep"]["keyAliases"]
QUERY_KEY_ALIASES = _ALIASES["query"]["keyAliases"]
COLUMN_KEY_ALIASES = _ALIASES["screenColumn"]["keyAliases"]
CONCEPT_UI_DROPPED_KEYS = _ALIASES["conceptUi"]["droppedKeys"]
SCOPED_STEP_TYPES = {"createConcept", "updateConcept"}
FIELD_TYPES = {"string", "uuid", "int", "integer", "long", "decimal", "boolean", "date", "datetime",
               "enum", "reference", "object", "array", "file"}
ROLLUP_FNS = {"count", "sum", "min", "max", "avg"}
ROLLUP_KEYS = set(_ALIASES["rollup"]["canonicalKeys"])


def _reference_target(field: dict) -> str | None:
    ref = field.get("reference")
    if isinstance(ref, dict):
        ref = ref.get("target")
    return ref if isinstance(ref, str) else None


def _lower_camel(name: str) -> str:
    return name[:1].lower() + name[1:]


def _fix_rollups(model: dict, note) -> None:
    by_name = {c["name"]: c for c in model.get("concepts") or []
               if isinstance(c, dict) and isinstance(c.get("name"), str)}
    for ci, concept in enumerate(model.get("concepts") or []):
        rollups = concept.get("rollups") if isinstance(concept, dict) else None
        if not isinstance(rollups, list):
            continue
        for ri, item in enumerate(rollups):
            if not isinstance(item, dict):
                continue
            path = f"$.concepts[{ci}].rollups[{ri}]"
            before = copy.deepcopy(item)
            # `field` + `name` together: the author's `field` is the aggregated child column
            aliases_field = [a for a, c in ROLLUP_KEY_ALIASES.items() if c == "field" and a in item]
            if aliases_field and "field" in item and "of" not in item:
                item["of"] = item.pop("field")
            renamed = False
            for alias, canonical in ROLLUP_KEY_ALIASES.items():
                if alias in item and canonical not in item:
                    item[canonical] = item.pop(alias)
                    renamed = True
            if renamed:
                note("rollup-key-alias", path, before, copy.deepcopy(item))
            # the child's reference field back to this concept, when exactly one exists
            if "via" not in item and isinstance(item.get("from"), str):
                child = by_name.get(item["from"])
                hits = [f.get("name") for f in (child or {}).get("fields") or []
                        if isinstance(f, dict) and f.get("type") == "reference"
                        and _reference_target(f) == concept.get("name") and isinstance(f.get("name"), str)]
                if len(hits) == 1:
                    item["via"] = hits[0]
                    note("rollup-via-inferred", f"{path}.via", None, hits[0])
            if "field" not in item and item.get("fn") in ROLLUP_FNS and isinstance(item.get("from"), str):
                if item["fn"] == "count":
                    derived = _lower_camel(item["from"]) + "Count"
                elif isinstance(item.get("of"), str) and item["of"]:
                    derived = item["fn"] + item["of"][:1].upper() + item["of"][1:]
                else:
                    derived = None
                if derived:
                    item["field"] = derived
                    note("rollup-field-derived", f"{path}.field", None, derived)


def _fix_field_types(model: dict, note) -> None:
    for ci, concept in enumerate(model.get("concepts") or []):
        for fi, field in enumerate(concept.get("fields") or [] if isinstance(concept, dict) else []):
            written = field.get("type") if isinstance(field, dict) else None
            if not isinstance(written, str) or written in FIELD_TYPES:
                continue
            canonical = FIELD_TYPE_ALIASES.get(written.strip().lower())
            if canonical:
                field["type"] = canonical
                note("field-type-alias", f"$.concepts[{ci}].fields[{fi}].type", written, canonical)


def _fix_field_derived(model: dict, note) -> None:
    """`computed` / `formula` / `calculated` -> the field's `derivedExpression` string."""
    for ci, concept in enumerate(model.get("concepts") or []):
        for fi, field in enumerate(concept.get("fields") or [] if isinstance(concept, dict) else []):
            if not isinstance(field, dict) or "derivedExpression" in field:
                continue
            for alias in FIELD_DERIVED_ALIASES:
                if alias not in field:
                    continue
                value = field[alias]
                if isinstance(value, dict) and set(value) == {"expression"}:
                    value = value["expression"]
                if isinstance(value, str) and value.strip():
                    wrote = field.pop(alias)
                    field["derivedExpression"] = value
                    note("field-derived-expression", f"$.concepts[{ci}].fields[{fi}].{alias}", wrote, value)
                break


def _fix_flow_steps(model: dict, note) -> None:
    for fi, flow in enumerate(model.get("flows") or []):
        if isinstance(flow, dict):
            _fix_step_list(flow.get("steps"), f"$.flows[{fi}].steps", note)


def _fix_step_list(steps, base: str, note) -> None:
    if not isinstance(steps, list):
        return
    for si, step in enumerate(steps):
        if not isinstance(step, dict):
            continue
        path = f"{base}[{si}]"
        written = step.get("type")
        if isinstance(written, str):
            canonical = FLOW_STEP_TYPE_ALIASES.get(written.strip().lower())
            if canonical and written != canonical:
                step["type"] = canonical
                note("flow-step-type-alias", f"{path}.type", written, canonical)
        if step.get("type") in SCOPED_STEP_TYPES:
            for alias, canonical in FLOW_STEP_KEY_ALIASES.items():
                if alias in step and canonical not in step and isinstance(step[alias], str):
                    step[canonical] = step.pop(alias)
                    note("flow-step-scope-alias", f"{path}.{alias}", alias, canonical)
        if step.get("type") == "callFlow" and "procedure" in step and "flow" not in step:
            step["flow"] = step.pop("procedure")
            note("flow-step-procedure-to-flow", f"{path}.procedure", "procedure", "flow")
        _fix_step_payloads(step, path, note)
        for nested in ("steps", "then", "else"):
            _fix_step_list(step.get(nested), f"{path}.{nested}", note)


def _fix_step_payloads(step: dict, path: str, note) -> None:
    """A step key that must be a ref or a name, written as an object: each has ONE other key that takes the object.
    Measured on the expense-approval ask (c5-1, three arms): `emitEvent.from` and `updateConcept.input` as objects."""
    kind = step.get("type")
    payload = step.get("from")
    if (kind == "emitEvent" and isinstance(payload, dict) and payload and "data" not in step
            and all(isinstance(v, str) and v.strip() for v in payload.values())):
        step["data"] = step.pop("from")  # `data`: event field -> literal or ref, which is what the object says
        note("flow-step-emit-from-object", f"{path}.from", "from (object)", "data")
    record = step.get("input")
    if (kind == "updateConcept" and isinstance(record, dict) and "id" not in step and "set" not in step
            and isinstance(record.get("id"), str) and record["id"].strip() and len(record) > 1):
        # `input` is the state name of a whole record; an object with an id and fields is "change these fields of that row"
        step["id"] = record["id"]
        step["set"] = {k: v for k, v in record.items() if k != "id"}
        del step["input"]
        note("flow-step-update-input-to-id-set", f"{path}.input", "input (object)", "id + set")


def summary_lines(fixes: list[dict], limit: int = 12) -> list[str]:
    """One short line per fix -- what the next authoring turn is told NPDev corrected."""
    lines = []
    for f in fixes[:limit]:
        now = f["now"]
        lines.append(f"- {f['path']}: {_short(f['wrote'])} -> {_short(now) if now is not None else 'removed'}")
    if len(fixes) > limit:
        lines.append(f"- ... and {len(fixes) - limit} more")
    return lines


def _short(value, width: int = 80) -> str:
    text = value if isinstance(value, str) else json.dumps(value)
    return text if len(text) <= width else text[: width - 3] + "..."
