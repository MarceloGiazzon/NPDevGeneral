#!/usr/bin/env python3
"""`npdev pack workshop seed-audit` -- the machine audit of a seed (T1 of the complete-seed plan, gate G2).

    npdev pack workshop seed-audit <packId>@<version> [--locale pt_BR] [--json]
    npdev pack workshop seed-audit --all [--list red|amber|green] [--locale pt_BR]

It reads what the workshop's `populate` rung already saved for an object -- `requests.jsonl` (every row sent to the throwaway app),
`created.jsonl` (the ids the app gave them) and `api-docs.json` (the schema of every table) -- and nothing else: no network, no AI, no
app, no Mockuper. Per object it writes, under <root>/seed-quality/:

    audit/<stem>.json     the full metrics: per table and column, plus every signal
    digest/<stem>.json    a summary of at most 4 KB: what the Opus reviewer reads (never the raw requests)
    triage.json           one line per object (GREEN / AMBER / RED), the index the review and coverage tools read

`<stem>` is the object id made safe for a file name (`app:clinic-suite` -> `app--clinic-suite`).

Triage: RED = a defect the machine is sure of and a fix is known (test junk, mojibake, an invalid CPF/CNPJ, a start after its end...);
AMBER = something a reader must judge (a constant column, one state for every row, "Item 1, Item 2", an app with no story...);
GREEN = no signal. The thresholds are in `severity()`, one place, so a first map can be recalibrated without touching the checks.
Every signal carries the plan's defect code (D01..D12) so a verdict and an audit speak the same language.

Stdlib only; English/ASCII only (accents are written as \\u escapes); no drive letter anywhere.
"""

from __future__ import annotations

import argparse
import collections
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import npdev_pack_demo_draft as drafter   # DECISION_COLUMN: the ONE list of columns that record a decision (the draft writes `only_when` for them)

SEED_QUALITY = "seed-quality"
ACCEPTED_FILE = Path(__file__).with_name("seed-audit-accepted.json")   # constant columns that are design, each with its reason
AUDIT_DIR, DIGEST_DIR, TRIAGE_FILE = "audit", "digest", "triage.json"
DIGEST_LIMIT = 4096
SCHEMA_VERSION = "npdev-seed-audit.v1"
POPULATE_FILES = ("requests.jsonl", "created.jsonl", "api-docs.json")
APP_PREFIX, APPS_AREA = "app-", "apps"   # a sample app is the meta-pack `app-<name>` staged under packs/apps/ (npdev_seed_app uses the same two)


def brief_name(pack_id: str) -> str:
    """The brief file of a pack id: an app's is named without the prefix (`app-clinic-suite` -> `clinic-suite`), a solution's by its id."""
    return pack_id[len(APP_PREFIX):] if pack_id.startswith(APP_PREFIX) else pack_id

# signal -> (plan defect code, what it means); one table so the digest, the verdict and the actions use the same names
SIGNALS = {
    "junk": ("D01", "test junk in a value (probe, test, alice, foo, z1...)"),
    "lorem": ("D11", "lorem-ipsum style filler text"),
    "placeholder": ("D11", "a placeholder value (string, n/a, tbd, null...)"),
    "short_text": ("D11", "a one or two character name/title/description"),
    "mojibake": ("D02", "broken accents (UTF-8 read as Latin-1) or a replacement character"),
    "english": ("D02", "English sentences in a pt_BR seed"),
    "truncated": ("D02", "text cut at the column's maximum length"),
    "email": ("D08", "an e-mail outside example.* (could be a real person)"),
    "secret": ("D08", "something shaped like a key, token or private key"),
    "cpf": ("D03", "CPF with a wrong check digit"),
    "cnpj": ("D03", "CNPJ with a wrong check digit"),
    "cpf_cnpj": ("D03", "tax id that is neither a valid CPF nor a valid CNPJ"),
    "phone": ("D03", "Brazilian phone without a valid area code / length"),
    "cep": ("D03", "CEP without 8 digits"),
    "plate": ("D03", "vehicle plate outside the old and Mercosul patterns"),
    "pix": ("D03", "PIX key that is not a CPF/CNPJ, phone, e-mail or random key"),
    "date_order": ("D04", "a start after its end (issue/due, created/closed...)"),
    "range_order": ("D04", "a minimum above its maximum"),
    "state_fill": ("D04", "a decision column (decidedBy, decisionComment...) filled while the row is still in its first lifecycle state"),
    "negative": ("D06", "a negative number in a column that is normally not signed"),
    "sequence": ("D05", "'Item 1, Item 2, Item 3' style values"),
    "duplicates": ("D05", "rows identical in every column that matters"),
    "constant": ("D05", "a column with one single value in every row"),
    "all_null": ("D05", "optional columns that were never filled"),
    "state_mix": ("D05", "one lifecycle state in (almost) every row"),
    "empty_table": ("D07", "a table of the pack with no row"),
    "thin": ("D10", "many tables with fewer than 3 rows"),
    "no_story": ("D09", "fewer than 3 stories crossing 3 packs (apps and solutions): a descending chain, or rows linked within 2 references"),
}
SEVERITY_ORDER = {"red": 0, "amber": 1, "info": 2}
BUILTIN_PACKS = {"identity", "workspace", "tracing"}   # the administrator's tables: no seed of their own by design

JUNK_LOWER = {"alice", "bob"}   # the probes' user names: lower case only ("Bob" is a plausible pet, "Alice" a plausible person)
JUNK_EXACT = {"foo", "bar", "baz", "test", "teste", "probe", "xxx", "asdf", "qwerty", "testing", "tester", "test data",
              "dummy", "sample", "foo bar", "john doe"}
JUNK_WORD = re.compile(r"\b(probe|xxx+|z[1-9]|test(e)?[ _-]?\d+|alice creates|bob creates|foo bar)\b", re.I)   # lorem has its own signal
PLACEHOLDERS = {"string", "n/a", "na", "tbd", "todo", "none", "null", "undefined", "...", "--", "-", "placeholder", "example", "text",
                "value", "name", "description", "lorem", "ipsum", "abc", "abcd", "unknown", "to be defined", "a definir"}
LOREM_WORDS = set("""lorem ipsum dolor amet consectetur adipiscing eiusmod tempor incididunt labore dolore magna aliqua veniam nostrud
exercitation ullamco laboris nisi aliquip commodo consequat aute irure reprehenderit voluptate velit cillum fugiat pariatur excepteur
occaecat cupidatat proident culpa officia deserunt mollit laborum excepturi repudiandae aliquam aspernatur voluptas voluptatem nesciunt
corrupti quibusdam doloribus accusamus asperiores perferendis voluptatibus recusandae eveniet blanditiis dignissimos molestias
necessitatibus consequuntur dolorem tenetur sapiente iusto laudantium architecto praesentium nostrum numquam ratione exercitationem
distinctio expedita similique delectus perspiciatis tempore reiciendis assumenda""".split())
MOJIBAKE = re.compile("Ã[\u0080-¿]|â€|Â[\u0080-¿]|�")
EMAIL = re.compile(r"[A-Za-z0-9._%+-]+@([A-Za-z0-9.-]+\.[A-Za-z]{2,}|localhost)")
EMAIL_OK = re.compile(r"(^|\.)(example\.(com|org|net)|test|invalid|localhost)$", re.I)
SECRET = re.compile(r"AKIA[0-9A-Z]{16}|sk-[A-Za-z0-9]{20,}|-----BEGIN [A-Z ]*PRIVATE KEY-----|eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.|ghp_[A-Za-z0-9]{30,}")
EN_STOP = set("the and of for with to is are your this that from has have will be by on at an it not you our was were been can".split())
PT_STOP = set("de da do das dos para com em uma um que não os as no na nos nas por ao se ou mais como seu sua é".split())
WORD = re.compile(r"[A-Za-zÀ-ÿ']+")
SIGNED_COLUMN = re.compile(r"balance|delta|adjust|variance|diff|latitude|longitude|\blat\b|\blng\b|\blon\b|offset|temperature|net|profit|margin|change|saldo", re.I)
NATURALLY_CONSTANT = re.compile(r"currency|country|locale|timezone|language|moeda|pais", re.I)
CODE_TOKENS = {"code", "sku", "number", "num", "seq", "ref", "reference", "ticket", "protocol", "serial", "barcode", "id", "key", "uid", "slug"}
PHONE_TOKENS = {"phone", "telefone", "celular", "whatsapp", "fone", "mobile", "cellphone"}
CEP_TOKENS = {"cep", "zip", "postal"}
PLATE_TOKENS = {"plate", "placa"}
ID_LIKE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", re.I)
SEQUENCE = re.compile(r"^(?P<prefix>[^\d]*?[A-Za-zÀ-ÿ])[\s#_]+(?P<n>\d{1,4})$")
DDD = {int(d) for d in (
    list(range(11, 20)) + [21, 22, 24, 27, 28] + [31, 32, 33, 34, 35, 37, 38] + list(range(41, 50)) + [51, 53, 54, 55]
    + list(range(61, 70)) + [71, 73, 74, 75, 77, 79] + list(range(81, 90)) + list(range(91, 100)))}

# (early, late) token pairs, compared inside one table: `startDate/endDate`, `issuedAt/dueAt`, `minAmount/maxAmount`...
PAIRS = [("start", "end"), ("begin", "end"), ("from", "to"), ("open", "close"), ("issue", "due"), ("emission", "due"), ("in", "out"),
         ("created", "completed"), ("created", "close"), ("created", "resolved"), ("created", "finished"), ("created", "paid"),
         ("created", "delivered"), ("min", "max")]
LEMMAS = {"starts": "start", "begins": "begin", "ends": "end", "opens": "open", "opened": "open", "closes": "close", "closed": "close",
          "issued": "issue", "issues": "issue", "dues": "due", "emitted": "emission", "creation": "created"}
DROP_TOKENS = {"date", "at", "time", "on"}


class AuditError(Exception):
    """A refusal with a sentence the author can act on (no populate run, a file that is not JSON...)."""


# ---- small helpers ------------------------------------------------------------------------------------------------------

def file_stem(obj_id: str) -> str:
    """An object id made safe for a Windows file name: `app:clinic-suite` -> `app--clinic-suite`."""
    return re.sub(r"[^A-Za-z0-9._@-]+", "-", obj_id.replace(":", "--"))


def version_key(version: str) -> list:
    return [int(x) if x.isdigit() else x for x in re.split(r"[.\-]", version)]


def short(value, limit: int = 60) -> str:
    text = value if isinstance(value, str) else json.dumps(value, ensure_ascii=False)
    text = " ".join(text.split())
    return text if len(text) <= limit else text[: limit - 3] + "..."


def read_jsonl(path: Path, warnings: list[str]) -> list[dict]:
    out = []
    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip():
            continue
        try:
            out.append(json.loads(line))
        except ValueError:
            warnings.append(f"{path.name}:{number} is not JSON (skipped)")
    return out


def tokens_of(name: str) -> list[str]:
    spaced = re.sub(r"([a-z0-9])([A-Z])", r"\1 \2", name).replace("_", " ").replace("-", " ").lower().split()
    return [LEMMAS.get(t, t) for t in spaced if t not in DROP_TOKENS]


def parse_when(value):
    """A datetime from an ISO date or date-time string, else None. Time zones are dropped: only the order matters."""
    if not isinstance(value, str) or not re.match(r"^\d{4}-\d{2}-\d{2}", value):
        return None
    try:
        return datetime.fromisoformat(value.replace("Z", "+00:00")[:19])
    except ValueError:
        return None


def is_number(value) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool)


def digits_of(value: str) -> str:
    return re.sub(r"\D", "", value)


def valid_cpf(raw: str) -> bool:
    d = digits_of(raw)
    if len(d) != 11 or len(set(d)) == 1:
        return False
    for size in (9, 10):
        total = sum(int(d[i]) * (size + 1 - i) for i in range(size))
        if int(d[size]) != (total * 10 % 11) % 10:
            return False
    return True


def valid_cnpj(raw: str) -> bool:
    d = digits_of(raw)
    if len(d) != 14 or len(set(d)) == 1:
        return False
    for size, weights in ((12, [5, 4, 3, 2, 9, 8, 7, 6, 5, 4, 3, 2]), (13, [6, 5, 4, 3, 2, 9, 8, 7, 6, 5, 4, 3, 2])):
        rest = sum(int(d[i]) * weights[i] for i in range(size)) % 11
        if int(d[size]) != (0 if rest < 2 else 11 - rest):
            return False
    return True


def valid_phone(raw: str) -> bool:
    d = digits_of(raw)
    if len(d) in (12, 13) and d.startswith("55"):
        d = d[2:]
    if len(d) not in (10, 11) or int(d[:2]) not in DDD:
        return False
    return d[2] == "9" if len(d) == 11 else d[2] in "2345678"


def valid_plate(raw: str) -> bool:
    v = raw.strip().upper()
    return bool(re.fullmatch(r"[A-Z]{3}-?\d{4}", v) or re.fullmatch(r"[A-Z]{3}\d[A-Z]\d{2}", v))


def valid_pix(raw: str) -> bool:
    v = raw.strip()
    return bool(valid_cpf(v) or valid_cnpj(v) or (v.startswith("+55") and valid_phone(v)) or EMAIL.fullmatch(v)
                or ID_LIKE.match(v) or valid_phone(v))


def column_kind(name: str, prop: dict) -> str | None:
    """Which Brazilian format a string column should hold, from its domain type, else from its name."""
    domain = str(prop.get("x-npdev-domain", "")).lower()
    for key, kind in (("cpf-cnpj", "cpf_cnpj"), ("phone", "phone"), ("cep", "cep"), ("pix", "pix"), ("vehicle-plate", "plate"), ("plate", "plate")):
        if domain.startswith(key):
            return kind
    words = set(tokens_of(name))   # whole words: `bodyTemplate` is not a plate, `postalCode` is a CEP
    if ("cpf" in words and "cnpj" in words) or {"tax", "id"} <= words:   # `taxId` is the catalogue's CPF-or-CNPJ column
        return "cpf_cnpj"
    if "cnpj" in words:
        return "cnpj"
    if "cpf" in words:
        return "cpf"
    if words & PHONE_TOKENS:
        return "phone"
    if words & CEP_TOKENS:
        return "cep"
    if words & PLATE_TOKENS:
        return "plate"
    if "pix" in words and words & {"key", "chave"}:
        return "pix"
    return None


def format_ok(kind: str, value: str) -> bool:
    if kind == "cpf":
        return valid_cpf(value)
    if kind == "cnpj":
        return valid_cnpj(value)
    if kind == "cpf_cnpj":
        return valid_cpf(value) or valid_cnpj(value)
    if kind == "phone":
        return valid_phone(value)
    if kind == "cep":
        return len(digits_of(value)) == 8
    if kind == "plate":
        return valid_plate(value)
    return valid_pix(value)


# ---- loading ------------------------------------------------------------------------------------------------------------

class Run:
    """What one populate rung saved: requests, created ids, api-docs, the summary and the verdict of the run."""

    def __init__(self, obj_id: str, stamp: str, directory: Path):
        self.id, self.stamp, self.dir = obj_id, stamp, directory
        self.warnings: list[str] = []
        self.requests = read_jsonl(directory / "requests.jsonl", self.warnings)
        self.created = read_jsonl(directory / "created.jsonl", self.warnings)
        try:
            docs = json.loads((directory / "api-docs.json").read_text(encoding="utf-8"))
        except ValueError as exc:
            raise AuditError(f"{obj_id}: api-docs.json is not JSON ({exc})")
        self.schemas: dict = (docs.get("components") or {}).get("schemas") or {}
        self.summary = self._json(directory / "summary.json")
        self.verdict = self._json(directory.parent / "verdict.json")
        composes = (directory / "solution").is_dir()
        self.kind = ("app" if obj_id.startswith(APP_PREFIX) else "solution") if composes else "pack"
        members = self._json(directory / "solution" / "solution.json").get("members") or []
        self.members = [m.get("pack") for m in members if isinstance(m, dict) and m.get("pack")]

    @staticmethod
    def _json(path: Path) -> dict:
        try:
            return json.loads(path.read_text(encoding="utf-8")) if path.is_file() else {}
        except ValueError:
            return {}


def latest_populate_run(runs_root: Path, obj_id: str) -> tuple[str, Path] | None:
    """(stamp, populate folder) of the newest run of the object that saved the three populate files, else None."""
    base = runs_root / obj_id
    if not base.is_dir():
        return None
    for stamp in sorted((d.name for d in base.iterdir() if d.is_dir()), reverse=True):
        folder = base / stamp / "populate"
        if all((folder / name).is_file() for name in POPULATE_FILES):
            return stamp, folder
    return None


def list_audit_ids(runs_root: Path) -> list[str]:
    return sorted(d.name for d in runs_root.iterdir() if d.is_dir() and latest_populate_run(runs_root, d.name)) if runs_root.is_dir() else []


def own_tables(run: Run, kind: str, by_table: dict) -> list[str]:
    """The tables this object is answerable for: the pack's own concepts, or those of the members of a solution. A pack that composes
    others (a dependency's tables came along) is answerable for the packs it actually seeded, so a dependency left empty is not a defect."""
    schemas = {n: s for n, s in run.schemas.items() if isinstance(s, dict) and s.get("x-npdev-pack") and "properties" in s
               and s.get("x-npdev-pack") not in BUILTIN_PACKS}
    if kind in ("solution", "app") and run.members:
        wanted = set(run.members)
    else:
        wanted = {run.id.partition("@")[0]}
        if not any(s["x-npdev-pack"] in wanted for s in schemas.values()):
            wanted = {schemas[t]["x-npdev-pack"] for t in by_table if t in schemas}
    return sorted(n for n, s in schemas.items() if s["x-npdev-pack"] in wanted)


def load_rows(run: Run) -> tuple[dict[str, list[dict]], dict[str, dict]]:
    """({table: [row]}, {remote id: row}). A row is {table, id, body, as}: its POST body with the later PUT bodies laid over it.

    The n-th POST of a table is the n-th created id of that table (both files are written in send order); when the counts differ the
    rows of that table have no id and the table is reported in the warnings."""
    created_by_table: dict[str, list[dict]] = collections.defaultdict(list)
    for entry in run.created:
        created_by_table[entry.get("table", "")].append(entry)
    posts: dict[str, list[dict]] = collections.defaultdict(list)
    for req in run.requests:
        if str(req.get("method", "")).upper() == "POST" and isinstance(req.get("body"), dict):
            posts[req.get("table", "")].append(req)
    by_table: dict[str, list[dict]] = {}
    by_id: dict[str, dict] = {}
    for table, reqs in posts.items():
        ids = created_by_table.get(table, [])
        if len(ids) != len(reqs):
            run.warnings.append(f"{table}: {len(reqs)} POST(s) but {len(ids)} created id(s); its rows have no id")
            ids = []
        rows = []
        for i, req in enumerate(reqs):
            row = {"table": table, "id": ids[i].get("remote_id") if ids else None, "body": dict(req["body"]), "as": req.get("as")}
            rows.append(row)
            if row["id"]:
                by_id[row["id"]] = row
        by_table[table] = rows
    for req in run.requests:
        if str(req.get("method", "")).upper() in ("PUT", "PATCH") and isinstance(req.get("body"), dict):
            target = next((by_id[s] for s in reversed(str(req.get("path", "")).split("/")) if s in by_id), None)
            if target is not None:
                target["body"].update(req["body"])
    return by_table, by_id


def writable_props(schema: dict) -> dict[str, dict]:
    return {n: p for n, p in (schema.get("properties") or {}).items()
            if n != "id" and not p.get("readOnly") and p.get("x-npdev-stamp") is None}


# ---- column profiles ----------------------------------------------------------------------------------------------------

def profile_column(values: list, prop: dict) -> dict:
    total = len(values)
    present = [v for v in values if v is not None and v != ""]
    out: dict = {"n": total, "nulls": total - len(present)}
    keys = [json.dumps(v, sort_keys=True, ensure_ascii=False) for v in present]
    counts = collections.Counter(keys)
    out["distinct"] = len(counts)
    if prop.get("x-npdev-ref"):
        out["ref"] = prop["x-npdev-ref"]
        return out
    out["top"] = [[short(json.loads(k), 40), c] for k, c in sorted(counts.items(), key=lambda kc: (-kc[1], kc[0]))[:3]]
    nums = [v for v in present if is_number(v)]
    if nums and len(nums) == len(present):
        out["min"], out["max"] = min(nums), max(nums)
        return out
    whens = [parse_when(v) for v in present]
    if present and all(w is not None for w in whens):
        out["min"], out["max"] = min(whens).isoformat()[:19], max(whens).isoformat()[:19]
        return out
    texts = [v for v in present if isinstance(v, str)]
    if texts:
        lengths = [len(t) for t in texts]
        out["len"] = [min(lengths), max(lengths), round(sum(lengths) / len(lengths), 1)]
    return out


# ---- the checks ---------------------------------------------------------------------------------------------------------

def add(found: list[dict], signal: str, table: str, column: str | None, count: int, of: int, example, **extra) -> None:
    found.append({"signal": signal, "defect": SIGNALS[signal][0], "table": table, "column": column, "count": count, "of": of,
                  "example": short(example, 80), **extra})


def check_text_column(found, table, column, prop, values, locale) -> None:
    texts = [v for v in values if isinstance(v, str) and v.strip()]
    if not texts:
        return
    junk = [t for t in texts if t.strip().lower() in JUNK_EXACT or t.strip() in JUNK_LOWER or JUNK_WORD.search(t)]
    if junk:
        add(found, "junk", table, column, len(junk), len(texts), junk[0])
    placeholders = [t for t in texts if t.strip().lower() in PLACEHOLDERS]
    if placeholders:
        add(found, "placeholder", table, column, len(placeholders), len(texts), placeholders[0])
    short_texts = [t for t in texts if len(t.strip()) <= 2 and re.search(r"name|title|description|nome|titulo|descri", column, re.I)
                   and (prop.get("maxLength") or 0) >= 20]
    if short_texts:
        add(found, "short_text", table, column, len(short_texts), len(texts), short_texts[0])
    lorem = [t for t in texts if len({w for w in re.findall(r"[a-z]+", t.lower()) if w in LOREM_WORDS}) >= 2]
    if lorem:
        add(found, "lorem", table, column, len(lorem), len(texts), lorem[0])
    broken = [t for t in texts if MOJIBAKE.search(t)]
    if broken:
        add(found, "mojibake", table, column, len(broken), len(texts), broken[0])
    secrets = [t for t in texts if SECRET.search(t)]
    if secrets:
        add(found, "secret", table, column, len(secrets), len(texts), "<redacted>")
    bad_mail = []
    for t in texts:
        for m in EMAIL.finditer(t):
            if not EMAIL_OK.search(m.group(1)):
                bad_mail.append(m.group(0))
    if bad_mail:
        add(found, "email", table, column, len(bad_mail), len(texts), bad_mail[0])
    if locale.lower().startswith("pt"):
        eligible, english = 0, []
        for t in texts:
            words = [w.lower() for w in WORD.findall(t)]
            if len(words) < 4:
                continue
            eligible += 1
            en, pt = sum(w in EN_STOP for w in words), sum(w in PT_STOP for w in words)
            if len({w for w in words if w in EN_STOP}) >= 2 and en > 2 * pt:   # two different English function words: not code, not Latin filler
                english.append(t)
        if english and eligible >= 3:
            add(found, "english", table, column, len(english), eligible, english[0])
    limit = prop.get("maxLength")
    if limit and limit >= 20:
        cut = [t for t in texts if len(t) >= limit and " " in t.strip() and t.rstrip()[-1:].isalnum()]   # a hash or a code cannot be cut mid-word
        if cut and (len(cut) >= 2 or len(cut) / len(texts) >= 0.3):
            add(found, "truncated", table, column, len(cut), len(texts), cut[0])
    kind = column_kind(column, prop)
    if kind:
        bad = [t for t in texts if not format_ok(kind, t)]
        if bad:
            add(found, kind, table, column, len(bad), len(texts), bad[0])
    if len(texts) >= 5 and not set(tokens_of(column)) & CODE_TOKENS:
        groups: dict[str, set] = collections.defaultdict(set)
        hits: dict[str, list] = collections.defaultdict(list)
        for t in texts:
            m = SEQUENCE.match(t.strip())
            if m and len(m.group("prefix")) >= 3:
                groups[m.group("prefix").lower()].add(m.group("n"))
                hits[m.group("prefix").lower()].append(t)
        for prefix, numbers in groups.items():
            if len(numbers) >= 3 and len(hits[prefix]) / len(texts) >= 0.4:
                add(found, "sequence", table, column, len(hits[prefix]), len(texts), ", ".join(hits[prefix][:3]))
                break


def check_pairs(found, table, props, rows) -> None:
    names = list(props)
    toks = {n: tokens_of(n) for n in names}
    for a in names:
        for b in names:
            if a == b:
                continue
            for early, late in PAIRS:
                if early in toks[a] and late in toks[b]:
                    rest_a, rest_b = list(toks[a]), list(toks[b])
                    rest_a.remove(early)
                    rest_b.remove(late)
                    if rest_a != rest_b:
                        continue
                    bad, both = [], 0
                    for r in rows:
                        x, y = r["body"].get(a), r["body"].get(b)
                        if x is None or y is None:
                            continue
                        if not (is_number(x) and is_number(y)):
                            x2, y2 = parse_when(x), parse_when(y)
                            if x2 is None or y2 is None:
                                continue
                        else:
                            x2, y2 = x, y
                        both += 1
                        if x2 > y2:
                            bad.append((x, y))
                    if bad:
                        kind = "range_order" if (early, late) == ("min", "max") else "date_order"
                        add(found, kind, table, f"{a}/{b}", len(bad), both, f"{a}={bad[0][0]} {b}={bad[0][1]}")
                    break


def check_state_fill(found, table, schema, props, rows) -> None:
    """A decision column (drafter.DECISION_COLUMN) filled in a row whose lifecycle state is still the FIRST one: nobody has decided yet."""
    life = schema.get("x-npdev-lifecycle") or {}
    field, initial = life.get("field"), life.get("initial")
    waiting = [r for r in rows if field and initial and r["body"].get(field) == initial]
    if not waiting:
        return
    required = set(schema.get("required") or [])   # a required column can never be empty: no way to leave it out
    for name, prop in props.items():
        if name == field or name in required or prop.get("x-npdev-ref") or prop.get("type") != "string" or not drafter.DECISION_COLUMN.match(name):
            continue
        filled = [r for r in waiting if r["body"].get(name) not in (None, "")]
        if filled:
            add(found, "state_fill", table, name, len(filled), len(waiting), f"{field}={initial} {name}={short(filled[0]['body'][name])}")


def check_table(found, table, schema, rows, locale) -> dict:
    props = writable_props(schema)
    required = set(schema.get("required") or [])
    columns: dict[str, dict] = {}
    for name, prop in props.items():
        values = [r["body"].get(name) for r in rows]
        columns[name] = profile_column(values, prop)
        if prop.get("type") == "string" and not prop.get("x-npdev-ref") and not prop.get("enum")                 and prop.get("format") not in ("uuid", "date", "date-time"):
            check_text_column(found, table, name, prop, values, locale)
        present = [v for v in values if v is not None and v != ""]
        if prop.get("type") in ("number", "integer") and present and not SIGNED_COLUMN.search(name):
            negative = [v for v in present if is_number(v) and v < 0]
            if negative:
                add(found, "negative", table, name, len(negative), len(present), negative[0])
        if len(rows) >= 5 and len(present) >= 5 and columns[name]["distinct"] == 1 and not prop.get("x-npdev-ref") \
                and prop.get("type") != "boolean" and not NATURALLY_CONSTANT.search(name) \
                and name not in ("status", "state", (schema.get("x-npdev-lifecycle") or {}).get("field")):   # state_mix owns those
            add(found, "constant", table, name, len(present), len(rows), present[0])
    check_pairs(found, table, props, rows)
    check_state_fill(found, table, schema, props, rows)
    if len(rows) >= 5:
        optional = [n for n in props if n not in required and not props[n].get("x-npdev-ref") and props[n].get("type") != "boolean"]
        empty = [n for n in optional if columns[n]["nulls"] == len(rows)]
        if len(empty) >= 2 and len(empty) / max(1, len(optional)) >= 0.5:
            add(found, "all_null", table, None, len(empty), len(optional), ", ".join(empty[:4]))
        lifecycle = (schema.get("x-npdev-lifecycle") or {}).get("field")
        for name in ([lifecycle] if lifecycle else []) + [n for n in props if n in ("status", "state") and n != lifecycle]:
            col = columns.get(name)
            if col and len(rows) >= 8 and col["nulls"] < len(rows):
                top = col["top"][0]
                if top[1] / (len(rows) - col["nulls"]) >= 0.9:
                    add(found, "state_mix", table, name, top[1], len(rows) - col["nulls"], top[0])
    if len(rows) >= 3:
        skip = {n for n, p in props.items() if p.get("x-npdev-unique")}
        seen = collections.Counter(json.dumps({k: v for k, v in r["body"].items() if k not in skip}, sort_keys=True, ensure_ascii=False)
                                   for r in rows)
        dup = sum(c - 1 for c in seen.values() if c > 1)
        if dup:
            example = next(k for k, c in seen.items() if c > 1)
            add(found, "duplicates", table, None, dup, len(rows), example)
    return {"rows": len(rows), "columns": columns}


HUB_RADIUS = 2      # references, in EITHER direction, from an anchor that still belong to its story


def story(by_table, by_id, schemas) -> list[dict]:
    """The chains of an app: from rows no other row of the seed points at (anchors), down through the rows that point at them.

    A row also belongs to the story of an anchor when it is linked to it through at most HUB_RADIUS references in either direction:
    a vehicle seen with its trips AND its position pings, or a document with the signature request AND the accountant's request that
    both point at it, is a story no single descending chain shows. An anchor reaches when its descending chain or its neighbourhood
    spans >= 3 packs, so nothing that was a story by the chain alone stops being one.

    Returns up to 3 chains, one per anchor table: {anchor, path (tables), packs (distinct), anchors (rows that reach >= 3 packs)},
    plus "around" (the tables of the neighbourhood, nearest first) when the neighbourhood spans more packs than the path."""
    parents_of: dict[str, set] = collections.defaultdict(set)
    children: dict[str, set] = collections.defaultdict(set)
    linked: dict[str, set] = collections.defaultdict(set)
    for row in (r for rows in by_table.values() for r in rows):
        if not row["id"]:
            continue
        for value in row["body"].values():
            if isinstance(value, str) and value in by_id and by_id[value] is not row:
                children[value].add(row["id"])
                parents_of[row["id"]].add(value)
                linked[value].add(row["id"])
                linked[row["id"]].add(value)
    memo: dict[str, list[str]] = {}

    def path(row_id: str, seen: frozenset) -> list[str]:
        if row_id in memo:
            return memo[row_id]
        best: list[str] = []
        for child in sorted(children.get(row_id, ())):
            if child not in seen:
                candidate = path(child, seen | {row_id})
                if len(candidate) > len(best) or (len(candidate) == len(best) and len({t.split("__")[0] for t in candidate})
                                                  > len({t.split("__")[0] for t in best})):
                    best = candidate
        memo[row_id] = [by_id[row_id]["table"]] + best
        return memo[row_id]

    def packs_of(tables: list[str]) -> int:
        return len({t.split("__")[0] for t in tables})

    def around(anchor: str) -> list[str]:
        seen, frontier, tables = {anchor}, [anchor], [by_id[anchor]["table"]]
        for _ in range(HUB_RADIUS):
            following: list[str] = []
            for row_id in frontier:
                for other in sorted(linked[row_id]):
                    if other not in seen:
                        seen.add(other)
                        following.append(other)
                        tables.append(by_id[other]["table"])
            frontier = following
        return list(dict.fromkeys(tables))

    anchors = [i for i in by_id if i not in parents_of]
    result: dict[str, dict] = {}
    reaching = 0
    for anchor in anchors:
        p = path(anchor, frozenset())
        near = around(anchor)
        entry = {"anchor": by_id[anchor]["table"], "path": p, "packs": packs_of(p)}
        if packs_of(near) > packs_of(p):
            entry["packs"], entry["around"] = packs_of(near), near
        if entry["packs"] >= 3:
            reaching += 1
        table = entry["anchor"]
        if table not in result or (entry["packs"], len(p)) > (result[table]["packs"], len(result[table]["path"])):
            result[table] = entry
    ordered = sorted(result.values(), key=lambda c: (-c["packs"], -len(c["path"]), c["anchor"]))[:3]
    for chain in ordered:
        chain["anchors"] = reaching
    return ordered


def severity(signal: str, count: int, of: int, ctx: dict) -> str:
    """red / amber / info for one signal. THE place to recalibrate the triage after a first map."""
    rate = count / of if of else 1.0
    if signal in ("secret", "junk", "mojibake", "email", "placeholder"):
        return "red"
    if signal == "lorem":
        return "red" if rate >= 0.5 else "amber"   # a column that is mostly filler is a defect; a stray filler value is for the reader
    if signal in ("cpf", "cnpj", "cpf_cnpj", "phone", "cep", "plate", "pix"):
        return "red" if rate > 0.05 else "amber"
    if signal in ("date_order", "range_order"):
        return "red" if rate >= 0.1 else "amber"
    if signal == "state_fill":   # the rows that wait for a decision and already carry one
        return "red" if rate >= 0.2 else "amber"
    if signal == "english":
        return "red" if rate >= 0.5 else "amber"
    if signal == "negative":
        return "red" if rate >= 0.3 else "amber"
    if signal == "duplicates":
        return "red" if rate >= 0.5 else "amber"
    if signal == "empty_table":   # a pack: a root table (or half the tables) with no row; a solution: only when half the tables are empty
        if ctx.get("kind") == "pack":
            return "red" if ctx.get("root") else "amber"
        return "amber" if ctx.get("share", 0) >= 0.5 else "info"
    if signal == "thin":
        return "amber"
    if signal in ("truncated", "sequence", "constant", "all_null", "state_mix", "no_story", "short_text"):
        return "amber"
    return "info"


# ---- the audit ----------------------------------------------------------------------------------------------------------

_ACCEPTED: dict | None = None


def load_accepted(path: Path | None = None) -> dict[tuple[str, str], dict]:
    """The constant columns accepted by design (seed-audit-accepted.json): {(table, column): {reason, objects}}. Only `constant` may be
    listed (a state, an empty column, a duplicate or a missing story is never design) and every entry carries a written reason; an
    entry with `objects` (ids without the version) applies to those objects only, otherwise to every object that has the table."""
    try:
        doc = json.loads((path or ACCEPTED_FILE).read_text(encoding="utf-8"))
    except FileNotFoundError:
        return {}
    except ValueError as exc:
        raise AuditError(f"{(path or ACCEPTED_FILE).name} is not valid JSON: {exc}")
    other = sorted(k for k in doc if not k.startswith("_") and k != "constant")
    if other:
        raise AuditError(f"{ACCEPTED_FILE.name}: only `constant` signals can be accepted by design, found {other}")
    accepted: dict[tuple[str, str], dict] = {}
    for entry in doc.get("constant") or []:
        table, column, reason = (entry.get(k) for k in ("table", "column", "reason"))
        if not (table and column and str(reason or "").strip()):
            raise AuditError(f"{ACCEPTED_FILE.name}: every entry needs a table, a column and a reason: {entry}")
        accepted[(table, column)] = {"reason": str(reason).strip(), "objects": list(entry.get("objects") or [])}
    return accepted


def audit_run(run: Run, locale: str = "pt_BR", kind: str | None = None, accepted: dict | None = None) -> dict:
    global _ACCEPTED
    kind = kind or run.kind
    if accepted is None:
        if _ACCEPTED is None:
            _ACCEPTED = load_accepted()
        accepted = _ACCEPTED
    by_table, by_id = load_rows(run)
    found: list[dict] = []
    tables: dict[str, dict] = {}
    for table in sorted(by_table):
        schema = run.schemas.get(table)
        if not isinstance(schema, dict):
            run.warnings.append(f"{table}: no schema in api-docs.json (not audited)")
            tables[table] = {"rows": len(by_table[table]), "columns": {}}
            continue
        tables[table] = check_table(found, table, schema, by_table[table], locale)
    own = own_tables(run, kind, by_table)
    empty = [t for t in sorted(own) if t not in by_table]
    if empty:
        share = len(empty) / len(own)
        root_empty = kind == "pack" and any(not any(writable_props(run.schemas[t]).get(n, {}).get("x-npdev-ref")
                                                    for n in (run.schemas[t].get("required") or [])) for t in empty)
        add(found, "empty_table", "*", None, len(empty), len(own), ", ".join(empty)[:80], root=root_empty or share >= 0.5, share=share)
    seeded = [t for t in own if t in by_table]
    thin = [t for t in seeded if len(by_table[t]) < 3]
    if seeded and len(thin) / len(seeded) > 0.25:
        add(found, "thin", "*", None, len(thin), len(seeded), ", ".join(thin)[:80])
    chains: list[dict] = []
    if kind in ("solution", "app"):
        chains = story(by_table, by_id, run.schemas)
        reaching = chains[0]["anchors"] if chains else 0
        if reaching < 3:
            add(found, "no_story", "*", None, reaching, 3, " > ".join(chains[0]["path"]) if chains else "no cross-row chain")
    stem = run.id.split("@")[0]
    for sig in found:
        rule = accepted.get((sig["table"], sig["column"])) if sig["signal"] == "constant" else None
        if rule and (not rule["objects"] or stem in rule["objects"]):
            sig["accepted"] = rule["reason"]   # design, not a defect: the signal stays in the report as info, with its reason
        level = severity(sig["signal"], sig["count"], sig["of"], {"root": sig.pop("root", False), "kind": kind, "share": sig.pop("share", 0)})
        sig["severity"] = "info" if sig.get("accepted") else level
    found.sort(key=lambda s: (SEVERITY_ORDER[s["severity"]], -s["count"], s["table"], s["column"] or "", s["signal"]))
    triage = "RED" if any(s["severity"] == "red" for s in found) else ("AMBER" if any(s["severity"] == "amber" for s in found) else "GREEN")
    refusals = (run.summary or {}).get("refusals")
    return {"schemaVersion": SCHEMA_VERSION, "id": run.id, "kind": kind, "stamp": run.stamp, "locale": locale,
            "runStatus": (run.verdict or {}).get("status"), "rows": sum(t["rows"] for t in tables.values()), "tables": tables,
            "refusals": refusals, "signals": found, "chains": chains, "triage": triage, "warnings": run.warnings,
            "_rows": by_table}


# ---- the digest (what the reviewer reads: at most 4 KB) -----------------------------------------------------------------

def compact_row(row: dict, schema: dict, ordinal: dict | None = None, index: int | None = None) -> dict:
    """The row as the reviewer reads it: empty values and bare ids are left out (the prompt says so), but a reference to another row of
    the seed is kept as a short link `->Table#n` (row n of that table), so parent and child can be checked against each other.
    `index` is the row's own n: it leads the row as `#`, so a link can be followed to the row it names."""
    props = schema.get("properties") or {}
    out = {"#": index} if index is not None else {}
    shown = 0
    for key, value in row["body"].items():
        prop = props.get(key, {})
        if value is None or key == "ownerId":
            continue
        if prop.get("x-npdev-ref"):
            link = (ordinal or {}).get(value) if isinstance(value, str) else None
            if link:
                out[key] = link
                shown += 1
            continue
        if isinstance(value, str) and ID_LIKE.match(value):
            continue
        out[key] = short(value, 36) if isinstance(value, str) else value
        shown += 1
        if shown >= 9:
            break
    return out


EMPTY_SHARE = 0.8


def empty_columns(rows: list[dict], schema: dict) -> list[str]:
    """The columns a table leaves empty in at least 80% of its rows (never sent counts as empty): what an omitted value in a sample
    means, so the reviewer can tell `null` from `not shown`."""
    if len(rows) < 3:
        return []
    props = schema.get("properties") or {}
    names = [n for n, prop in props.items() if not prop.get("readOnly") and n not in ("id", "ownerId")]
    names += [k for row in rows for k in row["body"] if k not in props and k != "ownerId"]
    out = []
    for name in dict.fromkeys(names):
        empty = sum(1 for row in rows if row["body"].get(name) is None)
        if empty / len(rows) >= EMPTY_SHARE:
            out.append(name)
    return out


def row_links(rows_by_table: dict[str, list[dict]]) -> dict[str, str]:
    """{row id: `->Table#n`} for every row of the seed that has an id."""
    return {row["id"]: f"->{table.rpartition('__')[2]}#{i}" for table, rows in rows_by_table.items() for i, row in enumerate(rows) if row.get("id")}


def digest_of(audit: dict, schemas: dict, limit: int = DIGEST_LIMIT, watch: list[str] | None = None) -> dict:
    """`watch`: the tables the brief's chains name (an app or solution): always listed with their row count, 0 when the seed has none."""
    rows_by_table = audit["_rows"]
    ordinal = row_links(rows_by_table)
    biggest = sorted(rows_by_table, key=lambda t: (-len(rows_by_table[t]), t))[:6]
    counts = {t: v["rows"] for t, v in sorted(audit["tables"].items(), key=lambda kv: (-kv[1]["rows"], kv[0]))}
    watched = {t: counts.get(t, 0) for t in (watch or [])}
    base = {"id": audit["id"], "kind": audit["kind"], "run": audit["stamp"], "triage": audit["triage"], "rows": audit["rows"],
            "tables": {**watched, **{t: n for t, n in counts.items() if t not in watched}},
            "refusals": audit["refusals"]}

    def build(n_signals: int, n_tables: int, n_rows: int, n_tables_listed: int) -> dict:
        d = dict(base)
        d["tables"] = dict(list(base["tables"].items())[:max(n_tables_listed, len(watched) if n_tables_listed else 0)])
        d["tablesTotal"] = len(base["tables"])
        d["signals"] = [{k: s[k] for k in ("signal", "defect", "severity", "table", "column", "count", "of", "example") if s.get(k) is not None}
                        for s in audit["signals"][:n_signals]]
        d["signalsTotal"] = len(audit["signals"])
        if audit["chains"]:
            d["chains"] = [{"path": c["path"], "packs": c["packs"], **({"around": c["around"][:6]} if c.get("around") else {})}
                           for c in audit["chains"][:2]]
        samples = {}
        for t in biggest[:n_tables]:
            rows = rows_by_table[t]
            picks = sorted({0, len(rows) // 3, (2 * len(rows)) // 3, len(rows) - 1})[: max(n_rows, 0)] if n_rows else []
            if picks:
                samples[t] = [compact_row(rows[i], schemas.get(t, {}), ordinal, i) for i in picks]
        if samples:
            d["samples"] = samples
            empty = {t: cols[:6] for t in samples if (cols := empty_columns(rows_by_table[t], schemas.get(t, {})))}
            if empty:
                d["emptyCols"] = empty
        return d

    for args in ((8, 6, 4, 12), (8, 6, 3, 10), (8, 5, 2, 8), (6, 4, 2, 6), (6, 3, 1, 5), (5, 2, 1, 4), (4, 0, 0, 3), (3, 0, 0, 0)):
        d = build(*args)
        if len(json.dumps(d, ensure_ascii=False, separators=(",", ":")).encode("utf-8")) <= limit:
            return d
    d = build(2, 0, 0, 0)
    for s in d["signals"]:
        s["example"] = short(s.get("example", ""), 30)
    return d


def public(audit: dict) -> dict:
    return {k: v for k, v in audit.items() if not k.startswith("_")}


def triage_line(audit: dict, latest: bool) -> dict:
    sig = audit["signals"]
    return {"id": audit["id"], "kind": audit["kind"], "stamp": audit["stamp"], "triage": audit["triage"], "rows": audit["rows"],
            "tables": len(audit["tables"]), "red": sum(s["severity"] == "red" for s in sig), "amber": sum(s["severity"] == "amber" for s in sig),
            "accepted": sum(1 for s in sig if s.get("accepted")),
            "codes": sorted({s["defect"] for s in sig if s["severity"] in ("red", "amber")}),
            "signals": sorted({s["signal"] for s in sig if s["severity"] in ("red", "amber")}), "latestVersion": latest}


def brief_tables(root: Path, obj_id: str, kind: str) -> list[str]:
    """The tables an app's or solution's brief chains name, in chain order (empty for a pack or a missing brief)."""
    if kind not in ("app", "solution"):
        return []
    path = root / SEED_QUALITY / "briefs" / f"{brief_name(obj_id.partition('@')[0])}.json"
    try:
        chains = json.loads(path.read_text(encoding="utf-8")).get("chains") or []
    except (OSError, ValueError):
        return []
    return list(dict.fromkeys(t for chain in chains if isinstance(chain, list) for t in chain if isinstance(t, str)))


def write_object(root: Path, audit: dict, schemas: dict) -> dict:
    out = root / SEED_QUALITY
    stem = file_stem(audit["id"])
    for sub in (AUDIT_DIR, DIGEST_DIR):
        (out / sub).mkdir(parents=True, exist_ok=True)
    (out / AUDIT_DIR / f"{stem}.json").write_text(json.dumps(public(audit), indent=1, ensure_ascii=False), encoding="utf-8")
    digest = digest_of(audit, schemas, watch=brief_tables(root, audit["id"], audit["kind"]))
    (out / DIGEST_DIR / f"{stem}.json").write_text(json.dumps(digest, indent=1, ensure_ascii=False), encoding="utf-8")
    return digest


def audit_object(root: Path, obj_id: str, locale: str = "pt_BR", write: bool = True) -> dict:
    found = latest_populate_run(root / "runs", obj_id)
    if not found:
        raise AuditError(f"{obj_id}: no populate run with requests.jsonl, created.jsonl and api-docs.json under runs/ "
                         "(run `npdev pack workshop seed <id> --climb-only` first)")
    stamp, folder = found
    run = Run(obj_id, stamp, folder)
    audit = audit_run(run, locale)
    if write:
        write_object(root, audit, run.schemas)
    return audit


def latest_flags(ids: list[str]) -> dict[str, bool]:
    newest: dict[str, str] = {}
    for i in ids:
        pack, _, version = i.partition("@")
        if pack not in newest or version_key(version) > version_key(newest[pack]):
            newest[pack] = version
    return {i: i.partition("@")[2] == newest[i.partition("@")[0]] for i in ids}


# ---- the command --------------------------------------------------------------------------------------------------------

def add_arguments(sub) -> None:
    sa = sub.add_parser("seed-audit", help="Machine audit of a seed from the files the populate rung saved (no app, no AI, no network): "
                                           "signals, a digest of at most 4 KB and a GREEN/AMBER/RED triage, under <root>/seed-quality/.")
    sa.add_argument("ids", nargs="*", help="<packId>@<version> (one or several)")
    sa.add_argument("--all", action="store_true", help="every object that has a populate run; also rewrites seed-quality/triage.json")
    sa.add_argument("--list", choices=("red", "amber", "green"), default=None, help="with --all: list the objects of that triage")
    sa.add_argument("--locale", default="pt_BR", help="language of the seed text (default pt_BR); English text is flagged in a pt locale")
    sa.add_argument("--json", action="store_true", help="print the triage lines as JSON")
    sa.add_argument("--root", default=None, help="workshop root")


def render_map(lines: list[dict], listing: str | None) -> list[str]:
    out = []
    by = collections.Counter(l["triage"] for l in lines)
    out.append(f"audited {len(lines)} object(s): GREEN {by['GREEN']}  AMBER {by['AMBER']}  RED {by['RED']}")
    hist = collections.Counter(s for l in lines for s in l["signals"])
    out.append("signals (objects): " + ", ".join(f"{s} {n}" for s, n in hist.most_common()))
    kinds = collections.Counter((l["kind"], l["triage"]) for l in lines)
    accepted = [l for l in lines if l.get("accepted")]
    if accepted:
        out.append(f"accepted by design: {sum(l['accepted'] for l in accepted)} constant signal(s) in {len(accepted)} object(s) "
                   f"(NPDevCli/{ACCEPTED_FILE.name}, each with its reason)")
    out.append("by kind: " + ", ".join(f"{k}/{t} {n}" for (k, t), n in sorted(kinds.items())))
    if listing:
        for l in sorted((x for x in lines if x["triage"] == listing.upper()), key=lambda x: (-x["red"], -x["amber"], x["id"])):
            out.append(f"  {l['triage']:5} {l['id']:34} {l['kind']:8} rows {l['rows']:4}  red {l['red']} amber {l['amber']}  {','.join(l['signals'])}")
    return out


def main(cli, args, command: str) -> int:
    import npdev_pack_workshop as ws
    root = ws.workshop_root(cli, args.root)
    try:
        ids = list(args.ids)
        if args.all:
            ids = list_audit_ids(root / "runs")
        if not ids:
            raise AuditError("nothing to audit: name an object (<packId>@<version>) or use --all")
        flags = latest_flags(ids)
        lines, failed = [], []
        for obj_id in ids:
            try:
                lines.append(triage_line(audit_object(root, obj_id, args.locale), flags[obj_id]))
            except AuditError as exc:
                if not args.all:
                    raise
                failed.append(str(exc))
        if args.all:
            (root / SEED_QUALITY).mkdir(parents=True, exist_ok=True)
            (root / SEED_QUALITY / TRIAGE_FILE).write_text(json.dumps(
                {"schemaVersion": SCHEMA_VERSION, "generatedAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
                 "locale": args.locale, "objects": lines}, indent=1), encoding="utf-8")
        if args.json:
            print(json.dumps(lines, indent=1))
        else:
            print("\n".join(render_map(lines, args.list)))
            if not args.all:
                for l in lines:
                    print(f"  {l['triage']} {l['id']}: red {l['red']} amber {l['amber']} codes {','.join(l['codes']) or '-'}")
        for note in failed:
            print(f"skipped: {note}", file=sys.stderr)
        return 0
    except AuditError as exc:
        print(f"refused: {exc}")
        return 2
