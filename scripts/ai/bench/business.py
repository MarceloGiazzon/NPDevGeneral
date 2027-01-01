"""The business tier of the AI bench: what does the generated app DO? Stdlib only.

The other tiers ask whether an app has the concepts and answers a few REST probes. This tier takes six fixed
plain-language requests (NPDevSamples/ai-bench/business/) and scores the BEHAVIOUR of the app the AI's model
makes: a sale lowers stock, nobody sees another person's requests, a total follows its lines.

Every AI names things its own way, so each check is written on LOGICAL names (product, sale line, the person a
to-do belongs to) and `Binder` finds the real ones by shape and by name, in English or Portuguese. What it used is
recorded in the result. When it guesses wrong, say so in a `bind.json` next to the model:

    {"roles": {"manager": "Dono", "employee": "Balconista"},
     "concepts": {"product": "products::Product"},
     "fields": {"product.stock": "onHand", "leave.person": "requesterId"},
     "values": {"Product": {"category": "shampoo"}}}

A `null` says "the app has nothing for this", which is a finding about the app, not a gap in the binder.

Three states per behaviour: pass, fail, and unbound (the binder could not find what to check). Unbound never counts
as a pass: read the model, and either bind it or accept that the app does not do it. A refusal only passes next to a
control that succeeds, so an app that refuses everything scores nothing.
"""
from __future__ import annotations

import datetime
import json
import random
import re
import uuid
from dataclasses import dataclass, field

import probes

MANAGER, EMPLOYEE_A, EMPLOYEE_B = "olga", "ana", "bia"
REFUSED = (400, 401, 403, 404, 405, 409, 422)
_OMIT = object()


# ---------------------------------------------------------------------------------------------
# what the app exposes
# ---------------------------------------------------------------------------------------------

@dataclass
class Field:
    name: str
    type: str = "string"
    required: bool = False
    enum: list = field(default_factory=list)
    target: str | None = None       # the concept a reference points at
    computed: bool = False          # derived or rolled up: never written
    defaulted: bool = False         # the app fills it when left out
    initial: str | None = None      # the starting state, when this is a lifecycle's status field


@dataclass
class Concept:
    name: str                       # as the app calls it, e.g. "leave::LeaveRequest"
    base: str                       # where its records live, e.g. "/api/concepts/leave_requests"
    fields: list = field(default_factory=list)

    @property
    def short(self) -> str:
        return self.name.split("::")[-1].split(".")[-1]

    def field(self, name: str | None) -> Field | None:
        return next((f for f in self.fields if f.name == name), None) if name else None

    def refs(self) -> list:
        return [f for f in self.fields if f.target]


def _short(name: str | None) -> str:
    return str(name or "").split("::")[-1].split(".")[-1]


class App:
    """A booted app seen through REST, as four signed-in people: the super user, a manager and two employees."""

    def __init__(self, base_url: str, keys: dict, concepts: list, model: dict, manifest: dict | None = None,
                 queries: list | None = None, flows: list | None = None, http=probes.http_call):
        self.base_url, self.keys, self.concepts, self.model = base_url, keys, concepts, model or {}
        self.manifest, self.queries, self.flows, self._http = manifest or {}, queries or [], flows or [], http

    def concept(self, name: str | None) -> Concept | None:
        if not name:
            return None
        exact = next((c for c in self.concepts if c.name == name), None)
        return exact or next((c for c in self.concepts if c.short == _short(name)), None)

    def call(self, who: str, method: str, path: str, body=None):
        return self._http(self.base_url, method, path, body, self.keys.get(who) or self.keys["admin"])

    def create(self, who: str, concept: Concept, body: dict):
        return self.call(who, "POST", concept.base, body)

    def get(self, who: str, concept: Concept, rid: str):
        return self.call(who, "GET", f"{concept.base}/{rid}")

    def rows(self, who: str, concept: Concept):
        status, body = self.call(who, "GET", f"{concept.base}?limit=1000")
        return status, _rows(body)

    def current(self, concept: Concept, rid: str) -> dict:
        """The record as stored, read by whoever is allowed to: a row rule can hide it from the super user too."""
        for who in (MANAGER, "admin", EMPLOYEE_A, EMPLOYEE_B):
            status, body = self.get(who, concept, rid)
            if 200 <= status < 300 and isinstance(body, dict):
                return body
        return {}

    def every_row(self, concept: Concept) -> list:
        """All records anybody of the three (or the super user) can list."""
        found: dict = {}
        for who in (MANAGER, "admin", EMPLOYEE_A, EMPLOYEE_B):
            for row in self.rows(who, concept)[1]:
                found.setdefault(str(row.get("id")), row)
        return list(found.values())

    def ids(self, who: str, concept: Concept) -> set:
        return {str(r.get("id")) for r in self.rows(who, concept)[1]}

    def update(self, who: str, concept: Concept, rid: str, changes: dict):
        """PATCH, or a full PUT when the route has no PATCH."""
        status, body = self.call(who, "PATCH", f"{concept.base}/{rid}", changes)
        if status == 405:
            full = dict(self.current(concept, rid))
            full.update(changes)
            status, body = self.call(who, "PUT", f"{concept.base}/{rid}", full)
        return status, body

    def delete(self, who: str, concept: Concept, rid: str):
        return self.call(who, "DELETE", f"{concept.base}/{rid}")

    def query(self, who: str, name: str):
        status, body = self.call(who, "GET", f"/api/queries/{name}?limit=1000")
        return status, _rows(body)


def _rows(body) -> list:
    if isinstance(body, list):
        return [r for r in body if isinstance(r, dict)]
    if isinstance(body, dict):
        for key in ("rows", "items", "content", "data", "results"):
            if isinstance(body.get(key), list):
                return [r for r in body[key] if isinstance(r, dict)]
    return []


def _authored_concepts(model: dict) -> dict:
    return {str(c.get("name")): c for c in (model.get("concepts") or []) if isinstance(c, dict)}


def concepts_from_metadata(concepts_payload, fields_payload, model: dict, manifest: dict | None = None) -> list:
    """The app's concepts from its metadata endpoints and UI manifest; computed/defaulted flags and enum order
    from the authored model where it has the concept (a pack's concept is only in the metadata)."""
    authored = _authored_concepts(model)
    rolled = {name: {r.get("field") for r in (c.get("rollups") or [])} for name, c in authored.items()}
    by_concept: dict = {}
    for item in (fields_payload or {}).get("items") or []:
        if not isinstance(item, dict) or item.get("parentPath"):
            continue
        owner = str(item.get("concept"))
        name = str(item.get("fieldPath") or item.get("segment"))
        concept = authored.get(owner, {})
        spec = next((f for f in (concept.get("fields") or []) if f.get("name") == name), {})
        enum = [str(e.get("name") or e.get("value") or e.get("key")) if isinstance(e, dict) else str(e)
                for e in (spec.get("enumValues") or item.get("enumValues") or [])]
        enum = [e for e in enum if e and e != "None"]
        target = item.get("referenceTarget") or (spec.get("reference") or {}).get("target")
        lifecycle = concept.get("lifecycle") or {}
        initial = next((x.get("value") for x in lifecycle.get("states") or [] if x.get("initial")), None) \
            if lifecycle.get("statusField") == name else None
        by_concept.setdefault(owner, []).append(Field(
            name, str(item.get("dslType") or item.get("schemaType") or spec.get("type") or "string").lower(),
            bool(item.get("required") if item.get("required") is not None else spec.get("required")), enum,
            str(target) if target else None,
            bool(item.get("computed") or item.get("derivedExpression") or spec.get("derivedExpression")
                 or name in rolled.get(owner, set())),
            any(k in spec for k in ("default", "defaultExpression"))
            or bool(item.get("defaultExpression")) or item.get("defaultValue") not in (None, ""),
            initial))
    routes = {str(c.get("conceptName")): str(c.get("endpointBase"))
              for c in (manifest or {}).get("concepts") or [] if c.get("endpointBase")}
    out = []
    for item in (concepts_payload or {}).get("items") or []:
        name = str(item.get("name") or "")
        if not name:
            continue
        table = item.get("tableName") or probes.rest_collection_name(name.replace("::", "_"))
        out.append(Concept(name, routes.get(name) or f"/api/concepts/{table}", by_concept.get(name, [])))
    return out


# ---------------------------------------------------------------------------------------------
# binding logical names to the app's names
# ---------------------------------------------------------------------------------------------

CONCEPT_NAMES = {
    "product": ["product", "produto", "part", "spare part", "peca", "peça", "item", "article", "material",
                "catalog item", "inventory item", "stock item", "mercadoria"],
    "sale": ["sale", "venda", "order", "sales order", "invoice", "receipt", "ticket", "pedido", "checkout"],
    "job": ["repair job", "job", "work order", "repair", "repair order", "service order", "ordem servico",
            "ordem", "service ticket", "ticket"],
    "appointment": ["appointment", "agendamento", "booking", "consultation", "consulta", "session", "visit",
                    "horario", "atendimento"],
    "leave": ["leave request", "vacation request", "vacation", "leave", "time off request", "time off",
              "holiday request", "ferias", "pedido ferias", "solicitacao ferias", "solicitacao", "pedido"],
    "todo": ["todo item", "to do item", "todo", "to do", "task", "tarefa", "my task", "action item"],
}
INTAKE_WORDS = ["stock entry", "purchase", "receipt", "restock", "arrival", "stock movement", "movement", "supply",
                "delivery", "intake", "inbound", "entrada", "compra", "recebimento", "reposicao", "movimento",
                "adjustment", "replenishment", "stock in", "goods received", "entry"]
LOGIN_FIELDS = ["login", "username", "user name", "user", "user id", "account", "account name", "usuario",
                "login name", "system user"]
PERSON_FIELDS = ["employee", "employee username", "employee id", "employee login", "requester", "requested by",
                 "owner", "owner id", "owner username", "person", "assigned to", "assignee", "assigned user", "user",
                 "username", "user id", "login", "worker", "staff", "staff member", "funcionario", "solicitante",
                 "responsavel", "pessoa", "colaborador", "dono", "member", "team member", "therapist",
                 "fisioterapeuta", "atendente", "mechanic", "created by"]
FIELD_NAMES = {
    "stock": ["in stock", "stock", "stock quantity", "quantity in stock", "quantity on hand", "on hand", "available",
              "units left", "units in stock", "current stock", "stock level", "available quantity", "quantity",
              "units", "remaining", "estoque", "quantidade estoque", "quantidade", "saldo", "em estoque",
              "estoque atual", "qtd estoque"],
    "reorder": ["reorder level", "reorder point", "minimum stock", "min stock", "minimum", "min quantity",
                "low stock threshold", "threshold", "reorder threshold", "alert level", "safety stock",
                "estoque minimo", "minimo", "quantidade minima", "limite", "alerta"],
    "price": ["unit price", "price", "sale price", "selling price", "preco", "preco venda", "preco unitario",
              "valor", "valor unitario"],
    "quantity": ["quantity", "qty", "quantidade", "qtd", "units", "count", "amount"],
    "total": ["total", "total amount", "total price", "grand total", "total value", "total cost", "amount",
              "valor total", "sale total", "job total"],
    "labour": ["labour", "labor", "labour cost", "labor cost", "labour price", "labor price", "labour charge",
               "labor charge", "labour amount", "labor amount", "labour fee", "labor fee", "mao de obra",
               "valor mao obra", "service fee"],
    "start": ["starts at", "start", "start time", "start at", "start date", "start date time", "scheduled at",
              "date time", "inicio", "data inicio", "hora inicio", "from", "from date", "first day"],
    "end": ["ends at", "end", "end time", "end at", "end date", "end date time", "fim", "data fim", "hora fim",
            "termino", "data termino", "data final", "to", "to date", "until", "last day"],
    "duration": ["duration minutes", "duration", "duration in minutes", "minutes", "duracao", "duracao minutos"],
    "status": ["status", "state", "situacao", "decision", "approval status"],
    "title": ["title", "name", "description", "subject", "task", "titulo", "descricao", "nome", "tarefa"],
    "done": ["done", "completed", "is done", "is completed", "finished", "feito", "concluido", "concluida"],
}
ENUM_NAMES = {
    "approved": ["approved", "aprovado", "aprovada", "accepted"],
    "rejected": ["rejected", "refused", "denied", "recusado", "recusada", "rejeitado", "negado"],
    "cancelled": ["cancelled", "canceled", "cancelado", "cancelada", "void", "voided"],
    "physical": ["product", "produto", "part", "peca", "good", "goods", "physical", "item", "mercadoria"],
    "intake": ["in", "entry", "purchase", "received", "receipt", "entrada", "compra", "restock", "add", "inbound",
               "increase", "arrival"],
}
ROLE_WORDS = {
    "manager": ["manager", "owner", "boss", "admin", "administrator", "gerente", "gerencia", "dono", "dona",
                "gestor", "supervisor", "proprietario"],
    "employee": ["employee", "staff", "worker", "funcionario", "colaborador", "clerk", "counter", "atendente",
                 "balcao", "balconista", "vendedor", "mechanic", "mecanico", "therapist", "fisioterapeuta",
                 "groomer", "team member", "member", "user", "equipe"],
}


def _plain(name: str) -> str:
    table = str.maketrans("áàâãäéèêëíìîïóòôõöúùûüçÁÀÂÃÉÊÍÓÔÕÚÇ", "aaaaaeeeeiiiiooooouuuucAAAAEEIOOOUC")
    return str(name or "").translate(table)


def _norm(name: str) -> str:
    return probes.norm(_plain(name))


def _words(name: str) -> list:
    return probes.words(_plain(name))


def match_score(real: str, wanted: list) -> int:
    """0 = no match; higher is better: an exact name beats a name that only contains the words, earlier beats later."""
    for i, want in enumerate(wanted):
        if _norm(real) == _norm(want):
            return 1000 - i
    have = _words(real)
    for i, want in enumerate(wanted):
        ww = _words(want)
        if ww and all(w in have for w in ww):
            return 500 - i - 5 * (len(have) - len(ww))
    return 0


def best(items: list, wanted: list, name=lambda x: x):
    scored = [(match_score(name(x), wanted), -i, x) for i, x in enumerate(items)]
    scored = [s for s in scored if s[0] > 0]
    return max(scored, key=lambda s: (s[0], s[1]))[2] if scored else None


_NUMERIC = ("integer", "int", "decimal", "number", "long", "double", "money", "currency")
_TEXT = ("string", "text", "email", "uuid")
_TIME = ("datetime", "date-time", "timestamp", "date")


def role_names(model: dict, override: dict | None = None) -> tuple:
    """(manager role, employee role) of the model; ADMIN / USER when the model has none."""
    names = [str(r.get("name")) for r in (model.get("roles") or []) if isinstance(r, dict) and r.get("name")]
    forced = (override or {}).get("roles") or {}
    manager = forced.get("manager") or best(names, ROLE_WORDS["manager"]) or "ADMIN"
    rest = [n for n in names if n != manager]
    employee = forced.get("employee") or best(rest, ROLE_WORDS["employee"]) or (rest[0] if rest else "USER")
    return manager, employee


class Binder:
    def __init__(self, app: App, override: dict | None = None):
        self.app, self.over = app, override or {}
        self.used: dict = {}

    def _record(self, key: str, value):
        self.used[key] = value
        return value

    def concept(self, logical: str, candidates: list | None = None, wanted: list | None = None) -> Concept | None:
        forced = self.over.get("concepts") or {}
        if logical in forced:
            found = self.app.concept(forced[logical])
        else:
            found = best(candidates if candidates is not None else self.app.concepts,
                         wanted or CONCEPT_NAMES[logical], lambda c: c.short)
        self._record(logical, found.name if found else None)
        return found

    def field(self, key: str, concept: Concept | None, wanted: list, types: tuple = (), skip=()) -> str | None:
        forced = self.over.get("fields") or {}
        if key in forced:
            return self._record(key, forced[key])
        if concept is None:
            return None
        pool = [f for f in concept.fields if f.name.lower() != "id" and f.name not in skip
                and not f.target and (not types or f.type in types)]
        found = best(pool, wanted, lambda f: f.name)
        return self._record(key, found.name if found else None)

    def directories(self) -> list:
        """Concepts that tie a person to a sign-in name: [(concept, login field)]."""
        out = []
        for c in self.app.concepts:
            pool = [f for f in c.fields if not f.target and f.type in _TEXT]
            login = best(pool, LOGIN_FIELDS, lambda f: f.name)
            # a field literally "user" or "account" on a business record is not a directory: ask for a name too
            if login is not None and (best(c.fields, ["name", "full name", "nome"], lambda f: f.name) or
                                      _norm(login.name) in ("login", "username")):
                out.append((c, login.name))
        forced = self.over.get("directories")
        if forced is not None:
            out = [(self.app.concept(k), v) for k, v in forced.items() if self.app.concept(k)]
        self._record("directories", {c.name: f for c, f in out})
        return out

    def person(self, key: str, concept: Concept | None) -> str | None:
        """The field of `concept` saying whose record it is: a text field, or a reference to a person."""
        forced = self.over.get("fields") or {}
        if key in forced:
            return self._record(key, forced[key])
        if concept is None:
            return None
        people = {c.name for c, _ in self.directories()}
        pool = [f for f in concept.fields if f.name.lower() != "id" and (f.target or f.type in _TEXT)]
        found = best(pool, PERSON_FIELDS, lambda f: f.name)
        if found is None:
            found = next((f for f in pool if f.target and self.app.concept(f.target)
                          and self.app.concept(f.target).name in people), None)
        return self._record(key, found.name if found else None)

    def enum(self, concept: Concept | None, field_name: str | None, logical: str) -> str | None:
        spec = concept.field(field_name) if concept else None
        values = spec.enum if spec else []
        forced = (self.over.get("enums") or {}).get(logical)
        if forced:
            return forced
        return next((v for v in values for w in ENUM_NAMES[logical] if _norm(v) == _norm(w)), None)


# ---------------------------------------------------------------------------------------------
# making valid records of concepts nobody described in advance
# ---------------------------------------------------------------------------------------------

def _stamp(days: int, hour: int = 10, minute: int = 0) -> str:
    day = datetime.date.today() + datetime.timedelta(days=days)
    return f"{day.isoformat()}T{hour:02d}:{minute:02d}:00"


def _day(days: int) -> str:
    return (datetime.date.today() + datetime.timedelta(days=days)).isoformat()


class Factory:
    def __init__(self, app: App, binder: Binder):
        self.app, self.binder = app, binder
        self.defaults: dict = {}
        self.people: dict = {}          # {concept name: {login: row id}}
        self._seq = 0

    def sample(self, concept: Concept, spec: Field, depth: int):
        self._seq += 1
        token = uuid.uuid4().hex[:6]
        low = spec.name.lower()
        if spec.target:
            return self.default_row(spec.target, depth + 1)
        if spec.enum:
            return spec.initial or spec.enum[0]
        if spec.type == "boolean":
            return False
        if spec.type in _NUMERIC:
            return 1
        if spec.type == "date":
            return _day(30 + self._seq)
        if spec.type in _TIME:
            return _stamp(30 + self._seq, 8 + self._seq % 9)
        if "mail" in low:
            return f"x{token}@example.com"
        if "phone" in low or "fone" in low or low == "tel":
            return "+55119" + f"{random.randint(10_000_000, 99_999_999)}"
        return f"x-{token}"

    def body(self, concept: Concept, values: dict, depth: int = 0) -> dict:
        values = dict((self.binder.over.get("values") or {}).get(concept.short) or {}, **values)
        body = {}
        for spec in concept.fields:
            if spec.name.lower() == "id" or spec.name in values or not spec.required:
                continue
            if spec.computed or spec.defaulted:
                continue
            made = self.sample(concept, spec, depth)
            if made is not None:
                body[spec.name] = made
        body.update({k: v for k, v in values.items() if v is not _OMIT and k})
        return body

    def make(self, concept: Concept, values: dict | None = None, who: str = MANAGER, depth: int = 0):
        """(status, row id or None, response). Falls back to the super user only when asked to (who='admin')."""
        status, response = self.app.create(who, concept, self.body(concept, values or {}, depth))
        return status, (probes.extract_id(response) if 200 <= status < 300 else None), response

    def default_row(self, target: str, depth: int = 0):
        """The id of one record of `target` that other records may point at."""
        concept = self.app.concept(target)
        if concept is None or depth > 4:
            return None
        if concept.name in self.people:
            return self.people[concept.name].get(EMPLOYEE_A)
        if concept.name not in self.defaults:
            _, rid, _ = self.make(concept, self.named(concept, "Default"), "admin", depth)
            self.defaults[concept.name] = rid
        return self.defaults[concept.name]

    def named(self, concept: Concept, label: str) -> dict:
        spec = best([f for f in concept.fields if not f.target and f.type in _TEXT],
                    ["name", "full name", "title", "nome", "titulo"], lambda f: f.name)
        return {spec.name: f"{label} {uuid.uuid4().hex[:5]}"} if spec else {}

    def sign_up_people(self):
        """A person record with the matching sign-in name for each of the three, as the manager would add them."""
        for concept, login in self.binder.directories():
            rows = {}
            for user in (EMPLOYEE_A, EMPLOYEE_B, MANAGER):
                values = self.named(concept, user.title())
                values[login] = user
                _, rid, _ = self.make(concept, values, MANAGER)
                if rid is None:
                    _, rid, _ = self.make(concept, values, "admin")
                if rid is not None:
                    rows[user] = rid
            if rows:
                self.people[concept.name] = rows

    def person_value(self, concept: Concept, field_name: str, user: str):
        """How `concept.field_name` says "this person": the sign-in name, or the person's record."""
        spec = concept.field(field_name)
        if spec is None:
            return None
        if spec.target:
            target = self.app.concept(spec.target)
            if target is None:
                return None
            rows = self.people.get(target.name)
            if rows:
                return rows.get(user)
            # a person concept without a sign-in name: a record per person still lets the manager assign
            key = f"{target.name}/{user}"
            if key not in self.defaults:
                _, rid, _ = self.make(target, self.named(target, user.title()), "admin")
                self.defaults[key] = rid
            return self.defaults[key]
        if spec.enum:
            return spec.enum[[EMPLOYEE_A, EMPLOYEE_B, MANAGER].index(user) % len(spec.enum)]
        return user


# ---------------------------------------------------------------------------------------------
# checks
# ---------------------------------------------------------------------------------------------

class Checks:
    def __init__(self, ids: list):
        self.ids, self.results = ids, {}

    def set(self, bid: str, state: str, detail: str = ""):
        if bid in self.ids:
            self.results[bid] = {"id": bid, "state": state, "detail": detail[:400]}

    def check(self, bid: str, ok: bool, detail: str = ""):
        self.set(bid, "pass" if ok else "fail", "" if ok else detail)

    def unbound(self, bid: str, what: str):
        self.set(bid, "unbound", f"not found in the app: {what}")

    def finish(self) -> list:
        return [self.results.get(i) or {"id": i, "state": "unbound", "detail": "the check did not run"}
                for i in self.ids]


def _ok(status: int) -> bool:
    return 200 <= status < 300


def _said(status, body) -> str:
    return f"HTTP {status} {json.dumps(body, ensure_ascii=False)[:220]}"


def _number(value):
    try:
        return float(value)
    except (TypeError, ValueError):
        return None


def _read(app: App, concept: Concept, rid: str) -> dict:
    return app.current(concept, rid)


def _refused_unchanged(app: App, who: str, concept: Concept, rid: str, changes: dict):
    """(refused, detail): the write is refused AND the record keeps its values."""
    before = _read(app, concept, rid)
    status, body = app.update(who, concept, rid, changes)
    after = _read(app, concept, rid)
    same = all(before.get(k) == after.get(k) for k in changes)
    return (status in REFUSED or status >= 500 and same) and same, _said(status, body)


# ---- stock: the grooming shop, the small shop and the repair shop ------------------------------

class Stock:
    """A product, a document with lines (sale or repair job) and a way for goods to arrive."""

    def __init__(self, app: App, binder: Binder, factory: Factory, header_kind: str):
        self.app, self.b, self.f = app, binder, factory
        self.line = self.header = self.product = None
        self.line_product = self.line_header = None
        self._shape(header_kind)
        product, line, header = self.product, self.line, self.header
        self.stock = self.b.field("product.stock", product, FIELD_NAMES["stock"], _NUMERIC,
                                  skip=self._reorder_like(product))
        self.reorder = self.b.field("product.reorder", product, FIELD_NAMES["reorder"], _NUMERIC,
                                    skip=(self.stock,))
        self.price = self.b.field("product.price", product, FIELD_NAMES["price"], _NUMERIC)
        self.qty = self.b.field("line.quantity", line, FIELD_NAMES["quantity"], _NUMERIC)
        self.line_price = self.b.field("line.price", line, FIELD_NAMES["price"], _NUMERIC, skip=(self.qty,))
        self.total = self.b.field("header.total", header, FIELD_NAMES["total"], _NUMERIC)
        self._intake_shape()
        self._holder_shape()

    def _holder_shape(self):
        """Stock or price kept on a second record of the product (a satellite, an inventory line), not on it."""
        self.holder = self.holder_ref = None
        app = self.app
        if self.product is None or (self.stock and self.price) or "product.stock" in (self.b.over.get("fields") or {}):
            return
        pool = []
        for c in app.concepts:
            if c is self.product or c is self.line or c is self.intake:
                continue
            ref = next((f for f in c.refs() if app.concept(f.target) is self.product), None)
            if ref is None:
                continue
            stock = best([f for f in c.fields if f.type in _NUMERIC and f.name not in self._reorder_like(c)],
                         FIELD_NAMES["stock"], lambda f: f.name)
            if stock is not None:
                pool.append((match_score(c.short, ["stock", "inventory", "estoque", "product stock"]), c, ref.name,
                             stock.name))
        if not pool:
            return
        _, holder, ref, stock = max(pool, key=lambda p: p[0])
        if self.stock is None:
            self.holder, self.holder_ref, self.stock = holder, ref, stock
            self.b.used["product.stock"] = f"{holder.name}.{stock}"
            if self.reorder is None:
                self.reorder = self.b.field("product.reorder", holder, FIELD_NAMES["reorder"], _NUMERIC,
                                            skip=(stock,))

    def stock_home(self):
        return self.holder or self.product

    def holder_rows(self, product_id: str) -> list:
        return [r for r in self.app.every_row(self.holder) if str(r.get(self.holder_ref)) == str(product_id)]

    def _reorder_like(self, product):
        if product is None:
            return ()
        return tuple(f.name for f in product.fields if re.search(r"(?i)reorder|min|threshold|limite|alert", f.name))

    def _shape(self, header_kind: str):
        app, forced = self.app, self.b.over.get("concepts") or {}
        products = [c for c in app.concepts if match_score(c.short, CONCEPT_NAMES["product"])]
        headers = [c for c in app.concepts if match_score(c.short, CONCEPT_NAMES[header_kind])]
        pairs = []
        for c in app.concepts:
            to_product = [f for f in c.refs() if app.concept(f.target) in products]
            to_header = [f for f in c.refs() if app.concept(f.target) in headers and app.concept(f.target) is not c]
            if to_product and to_header:
                score = (match_score(app.concept(to_header[0].target).short, CONCEPT_NAMES[header_kind])
                         + match_score(app.concept(to_product[0].target).short, CONCEPT_NAMES["product"]))
                pairs.append((score, c, to_header[0], to_product[0]))
        chosen = max(pairs, key=lambda p: p[0]) if pairs else None
        if "line" in forced:
            c = app.concept(forced["line"])
            to_product = next((f for f in c.refs() if "product" not in forced
                               and app.concept(f.target) in products
                               or app.concept(f.target) is app.concept(forced.get("product"))), None) if c else None
            to_header = next((f for f in c.refs() if app.concept(f.target) is app.concept(forced.get("sale"))
                              or app.concept(f.target) in headers), None) if c else None
            chosen = (0, c, to_header, to_product) if c and to_header and to_product else None
        if chosen:
            _, self.line, header_ref, product_ref = chosen
            self.header, self.product = app.concept(header_ref.target), app.concept(product_ref.target)
            self.line_header, self.line_product = header_ref.name, product_ref.name
        else:
            self.product = self.b.concept("product")
            self.header = self.b.concept("sale", wanted=CONCEPT_NAMES[header_kind])
        used = self.b.used
        used["product"] = self.product.name if self.product else None
        used["sale"] = self.header.name if self.header else None
        used["line"] = self.line.name if self.line else None

    def _intake_shape(self):
        app, forced = self.app, self.b.over.get("concepts") or {}
        self.intake = self.intake_product = self.intake_qty = self.intake_kind = None
        pool = []
        for c in app.concepts:
            if c is self.line or c is self.product or self.product is None:
                continue
            ref = next((f for f in c.refs() if app.concept(f.target) is self.product), None)
            qty = best([f for f in c.fields if f.type in _NUMERIC and not f.computed], FIELD_NAMES["quantity"],
                       lambda f: f.name)
            parents = " ".join(app.concept(f.target).short for f in c.refs()
                               if app.concept(f.target) and app.concept(f.target) is not self.product)
            score = max(match_score(c.short, INTAKE_WORDS), match_score(parents, INTAKE_WORDS))
            if ref and qty and score:
                pool.append((score, c, ref.name, qty.name))
        chosen = max(pool, key=lambda p: p[0]) if pool else None
        if "intake" in forced:
            c = app.concept(forced["intake"])
            ref = next((f.name for f in c.refs() if app.concept(f.target) is self.product), None) if c else None
            qty = self.b.field("intake.quantity", c, FIELD_NAMES["quantity"], _NUMERIC)
            chosen = (0, c, ref, qty) if c and ref and qty else None
        if chosen:
            _, self.intake, self.intake_product, self.intake_qty = chosen
            self.intake_kind = next(((f.name, v) for f in self.intake.fields for v in f.enum
                                     if any(_norm(v) == _norm(w) for w in ENUM_NAMES["intake"])), None)
        self.b.used["intake"] = self.intake.name if self.intake else None

    # -- operations
    def new_product(self, stock: int, price: float, reorder: int = 5, label: str = "Shampoo"):
        """A product holding `stock` units: goods arriving when the app records arrivals, else typed on it."""
        p = self.product
        values = self.f.named(p, label)
        if self.price:
            values[self.price] = price
        if self.reorder:
            values[self.reorder] = reorder
        kind = next((f for f in p.fields if f.enum and any(
            _norm(v) in ("service", "servico") for v in f.enum)), None)
        if kind:
            values[kind.name] = next((v for v in kind.enum if _norm(v) not in ("service", "servico")), kind.enum[0])
        if self.holder is not None:
            values.pop(self.reorder, None)
        spec = None if self.holder is not None else p.field(self.stock)
        typed = spec is not None and not spec.computed
        if typed and self.intake is None:
            values[self.stock] = stock
        elif typed and spec.required:
            values[self.stock] = 0
        status, rid, response = self.f.make(p, values, MANAGER)
        if rid is None:
            return None, _said(status, response)
        if self.holder is not None and not self.holder_rows(rid):
            held = {self.holder_ref: rid}
            stored = self.holder.field(self.stock)
            if stored is not None and not stored.computed and (self.intake is None or stored.required):
                held[self.stock] = 0 if self.intake is not None else stock
            if self.reorder and self.holder.field(self.reorder):
                held[self.reorder] = reorder
            hstatus, hid, hresponse = self.f.make(self.holder, held, MANAGER)
            if hid is None:
                return rid, "no stock record: " + _said(hstatus, hresponse)
        if self.intake is not None and stock:
            status, made, response = self.arrive(rid, stock)
            if made is None:
                return rid, "arrival refused: " + _said(status, response)
        return rid, ""

    def arrive(self, product_id: str, quantity: int, who: str = MANAGER):
        values = {self.intake_product: product_id, self.intake_qty: quantity}
        if self.intake_kind:
            values[self.intake_kind[0]] = self.intake_kind[1]
        return self.f.make(self.intake, values, who)

    def left(self, product_id: str):
        if not self.stock:
            return None
        if self.holder is None:
            return _number(_read(self.app, self.product, product_id).get(self.stock))
        values = [_number(r.get(self.stock)) for r in self.holder_rows(product_id)]
        return sum(v for v in values if v is not None) if values else None

    def new_header(self, who: str):
        """An empty sale or job: an amount it asks for (labour, discount) is 0, so the total is the lines only."""
        zeros = {x.name: 0 for x in self.header.fields
                 if x.type in _NUMERIC and x.required and not x.computed and not x.defaulted and not x.target}
        made = self.f.make(self.header, zeros, who)
        return made if made[1] is not None or not zeros else self.f.make(self.header, {}, who)

    def add_line(self, header_id: str, product_id: str, quantity: int, who: str, price=_OMIT):
        values = {self.line_header: header_id, self.line_product: product_id, self.qty: quantity}
        if self.line_price:
            values[self.line_price] = price
        body = self.f.body(self.line, values)
        if price is _OMIT and self.line_price:
            body.pop(self.line_price, None)
        status, response = self.app.create(who, self.line, body)
        return status, (probes.extract_id(response) if _ok(status) else None), response

    def lines_of(self, header_id: str) -> list:
        return [r for r in self.app.every_row(self.line) if str(r.get(self.line_header)) == str(header_id)]

    def total_of(self, header_id: str):
        return _number(_read(self.app, self.header, header_id).get(self.total)) if self.total else None


def check_stock(app: App, b: Binder, f: Factory, c: Checks, kind: str):
    """kind: 'grooming' | 'shop' | 'repair' (the ids differ where the request talks of parts and jobs)."""
    repair = kind == "repair"
    ids = {
        "lowers": "part-use-lowers-stock" if repair else "sale-lowers-stock",
        "gives_back": "removed-part-gives-stock-back" if repair else "removed-sale-gives-stock-back",
        "over": "overuse-refused" if repair else "oversell-refused",
        "total": "total-follows-parts" if repair else "sale-total",
        "nochange": "mechanic-cannot-change-price" if repair else "employee-cannot-change-price",
    }
    st = Stock(app, b, f, "job" if repair else "sale")
    stock_ids = [ids["lowers"], ids["gives_back"], ids["over"], "arrival-raises-stock", "low-list-right",
                 "low-list-in-menu"]
    money_ids = ["price-fills-itself", ids["total"], "total-includes-labour"]
    if st.product is None:
        for bid in stock_ids + money_ids + [ids["nochange"]]:
            c.unbound(bid, "a product concept")
        return
    # who records a sale or a job: the employee where the request says so
    seller = EMPLOYEE_A if kind in ("shop", "repair") else MANAGER

    low_id, why_low = st.new_product(10, 30, 5, "Shampoo")
    high_id, why_high = st.new_product(50, 10, 5, "Treat")

    if st.price:
        refused, said = _refused_unchanged(app, EMPLOYEE_A, st.product, low_id, {st.price: 1}) if low_id else (False, "")
        status, body = app.update(MANAGER, st.product, low_id, {st.price: 30}) if low_id else (0, None)
        c.check(ids["nochange"], refused and _ok(status), f"employee: {said}; manager: {_said(status, body)}")
    else:
        c.unbound(ids["nochange"], "a price on the product")

    # arrivals
    if st.intake is not None and st.stock and low_id:
        before = st.left(low_id)
        who = EMPLOYEE_A if kind == "shop" else MANAGER
        status, made, response = st.arrive(low_id, 3, who)
        after = st.left(low_id)
        c.check("arrival-raises-stock", made is not None and before is not None and after == before + 3,
                f"stock {before} -> {after} after recording 3 as {who}; {_said(status, response)}; {why_low}")
        if made is not None:
            st.arrive(low_id, -3)     # put it back where it was; refused is fine, the steps below read the stock
    else:
        c.check("arrival-raises-stock", False, "no record of goods arriving that raises a stock number")

    if st.line is None or st.stock is None or st.qty is None:
        what = "a sale/job with lines pointing at a product" if st.line is None else (
            "a stock number on the product" if st.stock is None else "a quantity on the line")
        for bid in [ids["lowers"], ids["gives_back"], ids["over"]] + money_ids:
            c.unbound(bid, what)
        low_list(app, b, f, c, st, low_id, high_id)
        return

    # price fills itself
    blocked = ""                    # the request has the employee record it: doing it as the manager is a failure
    status, header_id, response = st.new_header(seller)
    if header_id is None and seller != MANAGER:
        blocked = "the employee cannot record it: " + _said(status, response)
        seller = MANAGER
        status, header_id, response = st.new_header(seller)
    if header_id is None:
        for bid in [ids["lowers"], ids["gives_back"], ids["over"]] + money_ids:
            c.check(bid, False, "a sale/job could not be created: " + _said(status, response))
        low_list(app, b, f, c, st, low_id, high_id)
        return
    start = st.left(low_id)
    status, first_line, response = st.add_line(header_id, low_id, 6, seller)
    if first_line is None and seller != MANAGER:
        pstatus, priced, presponse = st.add_line(header_id, low_id, 6, seller, price=30)
        if priced is not None:
            app.delete(MANAGER, st.line, priced)
        else:
            blocked = "the employee cannot record it: " + _said(pstatus, presponse)
            seller = MANAGER
            status, first_line, response = st.add_line(header_id, low_id, 6, seller)
    filled = False
    if first_line is not None and st.line_price:
        filled = _number(_read(app, st.line, first_line).get(st.line_price)) == 30
    c.check("price-fills-itself", filled, "a line sent without a price: " + (
        _said(status, response) if first_line is None else f"stored {_read(app, st.line, first_line).get(st.line_price)!r}, product costs 30"))
    if first_line is None:
        status, first_line, response = st.add_line(header_id, low_id, 6, seller, price=30)
    if first_line is None:
        for bid in [ids["lowers"], ids["gives_back"], ids["over"], ids["total"], "total-includes-labour"]:
            c.check(bid, False, f"a line could not be added as {seller}: " + _said(status, response))
        low_list(app, b, f, c, st, low_id, high_id)
        return
    after = st.left(low_id)
    lowered = start is not None and after == start - 6
    c.check(ids["lowers"], lowered and not blocked, blocked or f"stock {start} -> {after} after selling 6; {why_low}")

    one_line = st.total_of(header_id)
    status, second, response = st.add_line(header_id, high_id, 2, seller, price=10)
    two_lines = st.total_of(header_id)
    total_ok = second is not None and two_lines == 200 and one_line == 180
    third_ok = False
    if second is not None:
        dstatus, _ = app.delete(MANAGER, st.line, second)
        third_ok = _ok(dstatus) and st.total_of(header_id) == 180
    if repair:
        c.check(ids["total"], total_ok and third_ok,
                f"total after 6x30: {one_line}, +2x10: {two_lines}, after removing that part: {st.total_of(header_id)}")
        labour(app, b, f, c, st, header_id)
    else:
        c.check(ids["total"], total_ok, f"total after 6x30: {one_line}, +2x10: {two_lines} (total field: {st.total})")

    # oversell
    before = st.left(low_id)
    status, big, response = st.add_line(header_id, low_id, 100, seller, price=30)
    after = st.left(low_id)
    c.check(ids["over"], lowered and big is None and status in REFUSED and after == before,
            (_said(status, response) + f"; stock {before} -> {after}") if lowered else "selling does not move the stock at all")
    if big is not None:
        app.delete(MANAGER, st.line, big)

    low_list(app, b, f, c, st, low_id, high_id)

    # removing a wrong sale gives the units back
    notes = []
    status, body = app.delete(MANAGER, st.header, header_id)
    notes.append(f"delete sale: {status}")
    if st.lines_of(header_id):
        for row in st.lines_of(header_id):
            s, _ = app.delete(MANAGER, st.line, str(row.get("id")))
            notes.append(f"delete line: {s}")
        if not st.lines_of(header_id):
            app.delete(MANAGER, st.header, header_id)
    now = st.left(low_id)
    if now != start:
        status_field = b.field("header.status", st.header, FIELD_NAMES["status"])
        cancelled = b.enum(st.header, status_field, "cancelled")
        if cancelled:
            s, _ = app.update(MANAGER, st.header, header_id, {status_field: cancelled})
            notes.append(f"cancel: {s}")
            now = st.left(low_id)
    c.check(ids["gives_back"], lowered and now == start,
            f"stock before the sale {start}, after removing it {now}; {', '.join(notes[:5])}" if lowered
            else "selling does not move the stock at all")


def labour(app: App, b: Binder, f: Factory, c: Checks, st: Stock, header_id: str):
    """The job total includes the labour: a price of labour on the job, or labour lines pointing at the job."""
    field_name = b.field("header.labour", st.header, FIELD_NAMES["labour"], _NUMERIC, skip=(st.total,))
    forced = (b.over.get("concepts") or {}).get("labourLine")
    lines = []
    for concept in app.concepts:
        ref = next((x for x in concept.refs() if app.concept(x.target) is st.header), None)
        if ref is None or concept is st.line:
            continue
        if forced and app.concept(forced) is not concept:
            continue
        amount = best([x for x in concept.fields if x.type in _NUMERIC and not x.computed],
                      ["amount", "price", "cost", "value", "valor", "total", "preco"], lambda x: x.name)
        if amount and (forced or match_score(concept.short, ["labour", "labor", "service", "work", "mao de obra"])):
            lines.append((concept, ref.name, amount.name))
    parts = st.total_of(header_id)
    notes = f"total with parts only: {parts}"
    had = _number(_read(app, st.header, header_id).get(field_name)) if field_name else None
    if parts is not None and had:
        parts -= had            # a labour price already on the job is replaced below, not added to
    if field_name:
        status, body = app.update(MANAGER, st.header, header_id, {field_name: 50})
        notes += f"; set {field_name}=50: {status}"
    elif lines:
        concept, ref, amount = lines[0]
        values = {ref: header_id, amount: 50}
        qty = best([x for x in concept.fields if x.name != amount and x.type in _NUMERIC and not x.computed],
                   ["hours", "quantity", "horas"], lambda x: x.name)
        if qty:
            values[qty.name] = 1
        status, made, body = f.make(concept, values, MANAGER)
        b.used["labourLine"] = concept.name
        notes += f"; add a {concept.short} of 50: {status}"
    else:
        c.check("total-includes-labour", False, "the job has no place for the price of labour")
        return
    now = st.total_of(header_id)
    c.check("total-includes-labour", parts is not None and now == parts + 50, f"{notes}; total now {now}")


def _mentions(node, query_name: str) -> bool:
    """Does this menu/screen description point at the query?"""
    if isinstance(node, dict):
        for key, value in node.items():
            if key in ("query", "queryName") and isinstance(value, str) and value.lower() == query_name.lower():
                return True
            if _mentions(value, query_name):
                return True
        return False
    if isinstance(node, list):
        return any(_mentions(x, query_name) for x in node)
    return isinstance(node, str) and node.lower().split("?")[0].endswith("/api/queries/" + query_name.lower())


def menu_offers(app: App, query_name: str) -> tuple:
    """(reachable, how): a person finds the list -- a screen of their experience, or the back office's menu."""
    for who in (MANAGER, EMPLOYEE_A):
        status, me = app.call(who, "GET", "/api/x/me")
        if status == 200 and _mentions(me, query_name):
            return True, f"{query_name}: a screen of {who}'s experience"
    ready = [c for c in app.manifest.get("concepts") or [] if isinstance(c, dict)
             and _mentions(c.get("readyLists") or [], query_name)]
    if ready:
        return True, f"{query_name}: a ready list the platform adds by itself (the model drew no screen)"
    if _mentions(app.manifest, query_name):
        return True, f"{query_name}: in the back-office menu"
    return False, f"{query_name}: no screen in any menu shows it"


def low_list(app: App, b: Binder, f: Factory, c: Checks, st: Stock, low_id, high_id):
    """A list holding the product that is running out and not the well stocked one, and a way to open it."""
    if low_id is None or high_id is None:
        c.unbound("low-list-right", "two products to compare")
        c.unbound("low-list-in-menu", "two products to compare")
        return
    # make sure the first is low (2 left, reorder level 5) whatever happened before
    home = st.stock_home()
    spec = home.field(st.stock) if st.stock else None
    low_new, _ = st.new_product(2, 12, 5, "Almost out")
    low_now = low_new or low_id
    names = [str(q.get("name")) for q in app.model.get("queries") or []
             if _short(q.get("concept")) in (st.product.short, home.short)]
    names += [q for q in app.queries if q not in names and match_score(q.split("::")[-1], ["low", "running low",
              "reorder", "acabando", "baixo", "estoque baixo", "low stock"])]
    tried, right = [], []
    for name in names:
        for who in (MANAGER, "admin"):
            status, rows = app.query(who, name)
            if _ok(status):
                break
        seen = {str(r.get("id")) for r in rows} | {str(r.get(st.holder_ref)) for r in rows if st.holder_ref}
        tried.append(f"{name}: HTTP {status}, low {'in' if low_now in seen else 'out'}, "
                     f"stocked {'in' if high_id in seen else 'out'}")
        if _ok(status) and low_now in seen and high_id not in seen:
            right.append(name)
    b.used["lowList"] = right[0] if right else None
    why = "; ".join(tried) or "the app has no list of products other than all of them"
    if spec is None:
        why += " (no stock number on the product)"
    c.check("low-list-right", bool(right), why)
    if not right:
        c.check("low-list-in-menu", False, "there is no right list to open")
        return
    offers = [menu_offers(app, n) for n in right]
    b.used["lowListShownBy"] = next((how for ok, how in offers if ok), None)
    c.check("low-list-in-menu", any(ok for ok, _ in offers), "; ".join(how for _, how in offers))


# ---- whose record is it: leave requests, to-do items, appointments -------------------------------

class Owned:
    """One concept whose records belong to a person."""

    def __init__(self, app: App, b: Binder, f: Factory, key: str):
        self.app, self.b, self.f, self.key = app, b, f, key
        self.concept = b.concept(key)
        self.person = b.person(f"{key}.person", self.concept)

    def values(self, user: str | None, extra: dict) -> dict:
        out = dict(extra)
        if user is not None and self.person:
            out[self.person] = self.f.person_value(self.concept, self.person, user)
        return out

    def own(self, user: str, extra: dict):
        """A record of `user`, made by the user; the manager assigns it when the user cannot."""
        status, rid, response = self.f.make(self.concept, self.values(user, extra), user)
        how = f"made by {user}"
        if rid is None:
            status, rid, response = self.f.make(self.concept, self.values(user, extra), MANAGER)
            how = f"assigned to {user} by the manager"
        return rid, how if rid else _said(status, response)

    def belongs_to(self, rid: str, user: str) -> bool:
        stored = _read(self.app, self.concept, rid).get(self.person)
        return stored is not None and str(stored) == str(self.f.person_value(self.concept, self.person, user))

    def empty_person(self, extra: dict, user: str = EMPLOYEE_A):
        """(ok, detail): created with the person left out, the record is the creator's."""
        status, rid, response = self.f.make(self.concept, self.values(None, extra), user)
        if rid is None:
            return False, "without the person: " + _said(status, response)
        ok = self.belongs_to(rid, user)
        return ok, f"stored {self.person} = {_read(self.app, self.concept, rid).get(self.person)!r} for {user}"

    def hidden(self, mine: str, theirs: str):
        """(list ok, open ok, detail) seen by the first employee."""
        seen = self.app.ids(EMPLOYEE_A, self.concept)
        status, body = self.app.get(EMPLOYEE_A, self.concept, theirs)
        own_status, _ = self.app.get(EMPLOYEE_A, self.concept, mine)
        list_ok = mine in seen and theirs not in seen
        open_ok = _ok(own_status) and not _ok(status)
        return list_ok, open_ok, (f"own in list: {mine in seen}, other in list: {theirs in seen}, "
                                  f"open own: {own_status}, open other: {status}")


def _period(b: Binder, concept: Concept, key: str):
    start = b.field(f"{key}.start", concept, FIELD_NAMES["start"], _TIME)
    end = b.field(f"{key}.end", concept, FIELD_NAMES["end"], _TIME, skip=(start,))
    duration = b.field(f"{key}.duration", concept, FIELD_NAMES["duration"], _NUMERIC)
    return start, end, duration


def _when(concept: Concept, name: str, days: int, hour: int = 10, minute: int = 0):
    spec = concept.field(name)
    return _day(days) if spec is not None and spec.type == "date" else _stamp(days, hour, minute)


def _leave_values(b: Binder, concept: Concept, offset: int, backwards: bool = False) -> dict:
    start, end, _ = _period(b, concept, "leave")
    out = {}
    if start:
        out[start] = _when(concept, start, 60 + offset)
    if end:
        out[end] = _when(concept, end, 60 + offset + (-7 if backwards else 4))
    days = best([x for x in concept.fields if x.type in _NUMERIC and not x.computed], ["days", "dias"], lambda x: x.name)
    if days:
        out[days.name] = 5
    return out


def _task_approve(app: App, record_values: dict, b: Binder, f: Factory, leave: Owned, user: str, approved: str):
    """The flow route: file through the request flow, then the manager answers the task. (rid or None, detail)."""
    flow = best(app.flows, ["request leave", "request vacation", "leave request", "submit leave", "solicitar ferias",
                            "pedir ferias"])
    if not flow:
        return None, "no request flow"
    body = f.body(leave.concept, record_values)
    status, response = app.call(user, "POST", f"/api/flows/{flow}/execute", body)
    execution = (response or {}).get("executionId") if isinstance(response, dict) else None
    if not execution:
        return None, f"flow {flow}: {_said(status, response)}"
    _, tasks = app.call(MANAGER, "GET", "/api/tasks")
    mine = next((t for t in _rows(tasks) if t.get("executionId") == execution), None)
    if mine is None:
        return None, "the manager has no task for the request"
    status, response = app.call(MANAGER, "POST", f"/api/tasks/{execution}/complete",
                                {"stepName": mine.get("stepName") or "await-decision", "outcome": approved.upper(),
                                 "values": {}})
    return execution, _said(status, response)


def check_leave(app: App, b: Binder, f: Factory, c: Checks):
    ids = {"own": "own-vacation-only" if "own-vacation-only" in c.ids else "own-requests-only"}
    leave = Owned(app, b, f, "leave")
    names = [ids["own"], "only-manager-approves", "empty-person-is-me", "others-requests-locked",
             "no-self-approval", "locked-after-decision", "end-before-start-refused"]
    if leave.concept is None or leave.person is None:
        for bid in names:
            c.unbound(bid, "a vacation request" if leave.concept is None else "whose request it is")
        return None
    concept = leave.concept
    status_field = b.field("leave.status", concept, FIELD_NAMES["status"])
    approved = b.enum(concept, status_field, "approved")
    flag = None
    if approved is None:
        flag = b.field("leave.approvedFlag", concept, ["approved", "aprovado", "is approved"], ("boolean",))
    approve = {status_field: approved} if approved else ({flag: True} if flag else None)

    empty_ok, empty_detail = leave.empty_person(_leave_values(b, concept, 0))
    mine, how_mine = leave.own(EMPLOYEE_A, _leave_values(b, concept, 10))
    theirs, how_theirs = leave.own(EMPLOYEE_B, _leave_values(b, concept, 20))
    if mine is None or theirs is None:
        for bid in names:
            c.check(bid, False, f"a request could not be created: {how_mine}; {how_theirs}")
        c.check("empty-person-is-me", empty_ok, empty_detail)
        return (empty_ok, empty_detail)
    list_ok, open_ok, detail = leave.hidden(mine, theirs)
    c.check(ids["own"], list_ok and open_ok and "made by" in how_mine, detail + f" ({how_mine})")

    end = b.used.get("leave.end")
    can_change_own = False
    if end:
        status, body = app.update(EMPLOYEE_A, concept, mine, {end: _when(concept, end, 75)})
        can_change_own = _ok(status)
        refused, said = _refused_unchanged(app, EMPLOYEE_A, concept, theirs, {end: _when(concept, end, 99)})
        c.check("others-requests-locked", refused and can_change_own,
                f"own change: {_said(status, body)}; other's: {said}")
        status, rid, response = f.make(concept, leave.values(EMPLOYEE_A, _leave_values(b, concept, 40, True)), EMPLOYEE_A)
        c.check("end-before-start-refused", rid is None and status in REFUSED, _said(status, response))
    else:
        c.unbound("others-requests-locked", "the end date")
        c.unbound("end-before-start-refused", "the end date")

    if approve is None:
        for bid in ("only-manager-approves", "no-self-approval", "locked-after-decision"):
            c.unbound(bid, "an approved state")
        c.check("empty-person-is-me", empty_ok, empty_detail)
        return (empty_ok, empty_detail)

    def is_approved(rid):
        row = _read(app, concept, rid)
        return row.get(next(iter(approve))) == next(iter(approve.values()))

    refused, said = _refused_unchanged(app, EMPLOYEE_A, concept, mine, approve)
    status, body = app.update(MANAGER, concept, mine, approve)
    decided = is_approved(mine)
    note = _said(status, body)
    if not decided:
        execution, note2 = _task_approve(app, leave.values(EMPLOYEE_A, _leave_values(b, concept, 50)), b, f, leave,
                                         EMPLOYEE_A, str(approved or "APPROVED"))
        if execution:
            fresh = [r for r in app.every_row(concept)
                     if status_field and r.get(status_field) == approved and str(r.get("id")) != mine]
            if fresh:
                mine, decided = str(fresh[-1]["id"]), True
        note += "; task route: " + note2
    c.check("only-manager-approves", refused and decided, f"employee: {said}; manager: {note}")

    if decided and end:
        refused, said = _refused_unchanged(app, EMPLOYEE_A, concept, mine, {end: _when(concept, end, 120)})
        c.check("locked-after-decision", refused and can_change_own, said + ("" if can_change_own else
                " (and the employee cannot change even a pending request)"))
    else:
        c.check("locked-after-decision", False, "no request could be approved")

    own, how = leave.own(MANAGER, _leave_values(b, concept, 80))
    if own is None:
        c.check("no-self-approval", decided, "the manager cannot file a request at all: " + how)
    else:
        status, body = app.update(MANAGER, concept, own, approve)
        c.check("no-self-approval", decided and not is_approved(own), _said(status, body))
    c.check("empty-person-is-me", empty_ok, empty_detail)
    return (empty_ok, empty_detail)


def check_todo(app: App, b: Binder, f: Factory, c: Checks):
    ids = {"own": "own-todo-only" if "own-todo-only" in c.ids else None}
    todo = Owned(app, b, f, "todo")
    names = ["own-todo-only", "empty-person-is-me", "list-hides-others", "open-hides-others",
             "change-others-refused", "delete-others-refused", "manager-sees-all", "manager-gives-task"]
    if todo.concept is None or todo.person is None:
        for bid in names:
            c.unbound(bid, "a to-do item" if todo.concept is None else "whose item it is")
        return None
    concept = todo.concept
    title = b.field("todo.title", concept, FIELD_NAMES["title"], _TEXT, skip=(todo.person,))
    done = b.field("todo.done", concept, FIELD_NAMES["done"], ("boolean",))
    status_field = b.field("todo.status", concept, FIELD_NAMES["status"])
    due = b.field("todo.due", concept, ["due date", "due", "deadline", "prazo", "vencimento", "date", "data"], _TIME)

    def item(label):
        out = {title: f"{label} {uuid.uuid4().hex[:5]}"} if title else {}
        if due:
            out[due] = _when(concept, due, 15)
        return out

    empty_ok, empty_detail = todo.empty_person(item("Sweep"))
    mine, how_mine = todo.own(EMPLOYEE_A, item("Mine"))
    theirs, how_theirs = todo.own(EMPLOYEE_B, item("Theirs"))
    if mine is None or theirs is None:
        for bid in names:
            c.check(bid, False, f"an item could not be created: {how_mine}; {how_theirs}")
        c.check("empty-person-is-me", empty_ok, empty_detail)
        return (empty_ok, empty_detail)
    list_ok, open_ok, detail = todo.hidden(mine, theirs)
    c.check("list-hides-others", list_ok and "made by" in how_mine, detail + f" ({how_mine})")
    c.check("open-hides-others", open_ok, detail)

    change = {done: True} if done else ({title: "Changed"} if title else None)
    if change is None:
        c.unbound("change-others-refused", "something to change")
        can_change = False
        refused, said = False, ""
    else:
        status, body = app.update(EMPLOYEE_A, concept, mine, change)
        can_change = _ok(status)
        refused, said = _refused_unchanged(app, EMPLOYEE_A, concept, theirs,
                                           {title: "Taken over"} if title else change)
        c.check("change-others-refused", refused and can_change, f"own: {_said(status, body)}; other's: {said}")
    seen = app.ids(MANAGER, concept)
    c.check("manager-sees-all", mine in seen and theirs in seen, f"manager sees own {mine in seen} / {theirs in seen}")
    status, given, response = f.make(concept, todo.values(EMPLOYEE_B, item("Given")), MANAGER)
    c.check("manager-gives-task", given is not None and given in app.ids(EMPLOYEE_B, concept)
            and given not in app.ids(EMPLOYEE_A, concept), _said(status, response))
    status, body = app.delete(EMPLOYEE_A, concept, theirs)
    still = bool(_read(app, concept, theirs))
    c.check("delete-others-refused", not _ok(status) and still, _said(status, body))
    c.check("own-todo-only", list_ok and open_ok and refused and can_change and "made by" in how_mine,
            f"{detail}; change own: {can_change}; change other's refused: {refused} ({how_mine})")
    c.check("empty-person-is-me", empty_ok, empty_detail)
    return (empty_ok, empty_detail)


def _appointments(app: App, b: Binder, f: Factory):
    """(Owned, make(who_user, hour, minute, length_minutes, as_user, day)) for the appointment concept, or None."""
    ap = Owned(app, b, f, "appointment")
    concept = ap.concept
    if concept is None:
        return None
    # the person an appointment is WITH is whom it is booked for: groomer / therapist, not the patient or the dog
    with_words = ["groomer", "therapist", "fisioterapeuta", "staff", "staff member", "worker", "employee",
                  "professional", "profissional", "tosador", "atendente", "provider", "practitioner", "assigned to"]
    forced = (b.over.get("fields") or {}).get("appointment.person")
    if not forced:
        found = best([x for x in concept.fields if x.target or x.type in _TEXT or x.enum], with_words, lambda x: x.name)
        if found is not None:
            ap.person = b._record("appointment.person", found.name)
    start, end, duration = _period(b, concept, "appointment")
    if ap.person is None or start is None or (end is None and duration is None):
        return (ap, None, (start, end, duration))

    def make(booked: str, hour: int, minute: int, length: int, as_user: str = MANAGER, day: int = 40):
        values = {ap.person: f.person_value(concept, ap.person, booked), start: _when(concept, start, day, hour, minute)}
        stop = datetime.datetime(2000, 1, 1, hour, minute) + datetime.timedelta(minutes=length)
        if end:
            values[end] = _when(concept, end, day, stop.hour, stop.minute)
        if duration and not (end and concept.field(duration).computed):
            values[duration] = length
        return f.make(concept, values, as_user)

    return (ap, make, (start, end, duration))


def check_double_booking(app: App, b: Binder, f: Factory, c: Checks):
    found = _appointments(app, b, f)
    if found is None or found[1] is None:
        what = "appointments" if found is None else "who is booked, or when"
        c.unbound("no-double-booking", what)
        c.unbound("end-before-start-refused", what)
        return found
    _, make, _ = found
    s1, first, r1 = make(EMPLOYEE_A, 10, 0, 60)
    s2, clash, r2 = make(EMPLOYEE_A, 10, 30, 60)
    s3, other, r3 = make(EMPLOYEE_B, 10, 30, 60)
    s4, touching, r4 = make(EMPLOYEE_A, 11, 0, 30)
    ok = first is not None and clash is None and s2 in REFUSED and other is not None and touching is not None
    c.check("no-double-booking", ok, f"10:00 {s1}; overlapping 10:30 {s2}; same time, other person {s3}; 11:00 right after {s4}"
            + ("" if first else " " + _said(s1, r1)))
    status, backwards, response = make(EMPLOYEE_A, 15, 0, -30, day=45)
    c.check("end-before-start-refused", first is not None and backwards is None and status in REFUSED,
            _said(status, response))
    return found


def check_agenda(app: App, b: Binder, f: Factory, c: Checks):
    found = check_double_booking(app, b, f, c)
    names = ["own-agenda-only", "others-appointments-locked", "manager-sees-all"]
    if found is None or found[1] is None:
        for bid in names:
            c.unbound(bid, "appointments with a therapist and a time")
        return
    ap, make, (start, end, _) = found
    concept = ap.concept
    status_a, mine, response_a = make(EMPLOYEE_A, 9, 0, 30, day=50)
    status_b, theirs, response_b = make(EMPLOYEE_B, 9, 0, 30, day=50)
    if mine is None or theirs is None:
        for bid in names:
            c.check(bid, False, "the manager could not book: " + _said(status_a, response_a))
        return
    list_ok, open_ok, detail = ap.hidden(mine, theirs)
    c.check("own-agenda-only", list_ok and open_ok, detail)
    changes = {start: _when(concept, start, 51, 16, 0)}
    if end:
        changes[end] = _when(concept, end, 51, 16, 30)
    refused, said = _refused_unchanged(app, EMPLOYEE_A, concept, theirs, changes)
    status, body = app.delete(EMPLOYEE_A, concept, theirs)
    still = bool(_read(app, concept, theirs))
    c.check("others-appointments-locked", refused and not _ok(status) and still and list_ok,
            f"change: {said}; delete: {status}; and they are {'hidden' if list_ok else 'NOT hidden'} in the list")
    seen = app.ids(MANAGER, concept)
    c.check("manager-sees-all", mine in seen and theirs in seen, f"manager sees {mine in seen} / {theirs in seen}")


# ---------------------------------------------------------------------------------------------
# one case
# ---------------------------------------------------------------------------------------------

def run_checks(case: dict, app: App, override: dict | None = None) -> dict:
    """{"behaviours": [...], "binding": {...}, "passed": n, "total": n, "unbound": n}"""
    binder = Binder(app, override)
    factory = Factory(app, binder)
    checks = Checks([x["id"] for x in case["behaviours"]])
    factory.sign_up_people()
    kind = case["checks"]
    steps = []
    if kind in ("shop", "repair"):
        steps = [lambda: check_stock(app, binder, factory, checks, kind)]
    elif kind == "agenda":
        steps = [lambda: check_agenda(app, binder, factory, checks)]
    elif kind == "leave":
        steps = [lambda: check_leave(app, binder, factory, checks)]
    elif kind == "todo":
        steps = [lambda: check_todo(app, binder, factory, checks)]
    elif kind == "grooming":
        def people_records():
            leave = check_leave(app, binder, factory, checks)
            todo = check_todo(app, binder, factory, checks)
            both = [x for x in (leave, todo) if x is not None]
            checks.check("empty-person-is-me", len(both) == 2 and all(ok for ok, _ in both),
                         " / ".join(d for _, d in both) or "no vacation request or to-do item found")
        steps = [lambda: check_stock(app, binder, factory, checks, kind),
                 lambda: check_double_booking(app, binder, factory, checks), people_records]
    else:
        raise ValueError(f"unknown checks: {kind}")
    errors = []
    for step in steps:
        try:
            step()
        except Exception as exc:  # noqa: BLE001 -- a surprising app must not lose the other behaviours
            import traceback
            errors.append(f"{type(exc).__name__}: {exc}\n{traceback.format_exc()[-1500:]}")
    behaviours = checks.finish()
    return {"behaviours": behaviours, "binding": binder.used, "checkerErrors": errors,
            "passed": sum(1 for x in behaviours if x["state"] == "pass"), "total": len(behaviours),
            "unbound": sum(1 for x in behaviours if x["state"] == "unbound")}
