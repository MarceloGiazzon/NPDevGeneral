#!/usr/bin/env python3
"""Does pack.js check a pack.json like the validation service on a computer?

    python NPDevContract/portable-validator/cloudflare/check_pack.py          # compare
    python NPDevContract/portable-validator/cloudflare/check_pack.py --fix    # copy pack.schema.json and the secret rules into pack.js again

Needs the generated validator (scripts/quality/run-validator-parity.py builds it) and Node. Cases: the packs of this repository,
the public and the private pack folders beside it when they are there, and copies damaged here. Every case must give the same
diagnostics in the same order, or byte-equal probe files (line ends as on Linux); a good pack must also validate and a damaged
one must be refused for the reason it was damaged. Exit 0 when everything matches.

Where the Python service does not give a role('x') of the pack a binding, pack.js does, as `npdev pack push` does
(relay.stage_probe with a siblings folder): the service would call a good pack broken.
"""
from __future__ import annotations

import argparse
import copy
import functools
import json
import re
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from build import REPO, folder, service

import npdev_redact  # noqa: E402  (build.py puts NPDevCli on the path)
import npdev_relay_pack as relay  # noqa: E402

HERE = Path(__file__).resolve().parent
PACK_JS = HERE / "pack.js"
SCHEMA_FILE = REPO / "NPDevContract" / "schemas" / "pack.schema.json"
# The redactor is a pure function and a pack repeats its names: without this the Python side takes several times as long.
npdev_redact.redact_text = functools.lru_cache(maxsize=None)(npdev_redact.redact_text)

ASK = """
const [packFile, validatorFile] = process.argv.slice(1), pack = require(packFile), validator = require(validatorFile), fs = require('fs');
const given = JSON.parse(fs.readFileSync(0, 'utf8'));
const cases = given.cases.map(([body, files, validate]) => {
  try {
    const staged = pack.stage(body, files ?? undefined);
    if (!staged.files || !validate) return staged;
    const report = validator.validateFiles(staged.files, staged.main);
    return { ...staged, status: report.status, errors: report.diagnostics.filter((d) => d.severity === 'error').map((d) => d.message).slice(0, 5) };
  } catch (broken) { return { thrown: String(broken.stack).slice(0, 600) }; }
});
// Texts made to be searched again from every place: the public service answers one caller at a time.
const started = Date.now();
for (const unit of given.hostile) {
  const text = unit.repeat(Math.ceil(200000 / unit.length));
  pack.stage({ dslVersion: '3.0.0', pack: 'x', version: '1.0.0', concepts: [], description: text });
}
const hostile = Date.now() - started;
const nest = '['.repeat(100000) + ']'.repeat(100000);
const deep = pack.stage('{"dslVersion":"3.0.0","pack":"x","version":"1.0.0","metadata":{"a":' + nest + '}}').diagnostics;
// The same file as a plain browser script: no require, no module, only what every browser has.
const window = { TextEncoder };
require('vm').runInNewContext(fs.readFileSync(packFile, 'utf8'), window);
const page = given.page.map(([body, files]) => window.NPDevPack.stage(body, files ?? undefined));
console.log(JSON.stringify({ cases, hostile, deep, page: JSON.parse(JSON.stringify(page)), answers: given.answers.map((one) => pack.asPack(one)),
  schema: pack.SCHEMA, secrets: pack.SECRETS }));
"""


HOSTILE = ("a.", "a+", "eyJ-", '"', "-----BEGIN PRIVATE KEY-----", "bearer ", "token ")


def slim(node: object) -> object:
    """A schema without what only explains it. A name under "properties" may spell like such a word, so it is kept."""
    if not isinstance(node, dict):
        return node
    out = {}
    for key, value in node.items():
        if key in ("$schema", "$id", "$comment", "title", "description", "default", "examples", "deprecated", "readOnly", "writeOnly"):
            continue
        if key in ("properties", "patternProperties", "$defs"):
            out[key] = {name: slim(sub) for name, sub in value.items()}
        elif key in ("anyOf", "allOf", "oneOf", "prefixItems"):
            out[key] = [slim(sub) for sub in value]
        elif key in ("items", "additionalProperties", "propertyNames", "not", "if", "then", "else"):
            out[key] = slim(value)
        else:
            out[key] = value
    return out


def sources() -> dict:
    rules = json.loads(npdev_redact.RULES_PATH.read_text(encoding="utf-8"))["rules"]
    return {"SCHEMA": slim(json.loads(SCHEMA_FILE.read_text(encoding="utf-8"))),
            "SECRETS": [rule["pattern"] for rule in rules if rule.get("class", "secret") == "secret"]}


def fix() -> int:
    text = PACK_JS.read_bytes().decode("utf-8")
    for name, value in sources().items():
        line = f"  var {name} = {json.dumps(value, ensure_ascii=True, separators=(',', ':'))};"
        text, found = re.subn(rf"(?m)^  var {name} = [^\r\n]*;", lambda _: line, text)
        if found != 1:
            sys.exit(f"FAIL: pack.js has no single line `var {name} = ...;`")
    PACK_JS.write_bytes(text.encode("utf-8"))
    print(f"OK: {PACK_JS}")
    return 0


# ---- the packs


@functools.lru_cache(maxsize=None)
def read(path: Path) -> str:
    return path.read_text(encoding="utf-8-sig")


def corpus() -> "tuple[list, list, list]":
    """(the packs of this repository, the public catalog and the other definitions when those folders are beside it): the
    pack.json files, one of each content."""
    public = [*sorted((REPO / "NPDevContract" / "packs").glob("*/pack.json")), *sorted((REPO / "NPDevSamples").glob("**/pack.json"))]
    near = REPO.parent
    public_catalog = sorted((near / "NPR" / "packs").glob("**/pack.json"))
    definitions = [path for part in ("PackWorkshop/packs", "PackWorkshop/npr-staging/packs", "SolutionApps/packs", "SampleApps/packs",
                                     "AppGen/apps/packs") for path in sorted((near / "Definitions" / part).glob("**/pack.json"))]
    seen: set = set()

    def fresh(paths: list) -> list:
        out = []
        for path in paths:
            try:
                text = read(path)
                if service.is_pack(json.loads(text)) and text not in seen:
                    seen.add(text)
                    out.append(path)
            except (OSError, ValueError):
                continue
        return out

    return fresh(public), fresh(public_catalog), fresh(definitions)


def needed(path: Path, index: dict) -> "dict[str, str] | None":
    """The packs this one needs, as `files`: the one beside it first, else any of that id. None when it needs none."""
    files, waiting = {}, [(path, json.loads(read(path)))]
    if not waiting[0][1].get("packs"):
        return None
    while waiting:
        where, pack = waiting.pop()
        for one in pack.get("packs") or []:
            name = one.get("pack") if isinstance(one, dict) else None
            place = f"packs/{name}/pack.json"
            beside = where.parent.parent / str(name) / "pack.json"
            found = beside if beside.is_file() else index.get(name)
            if name and name != pack.get("pack") and place not in files and found:
                files[place] = read(found)
                waiting.append((found, json.loads(files[place])))
    return files


# ---- what Python says


class Folder:
    """The disk that stage_pack and stage_probe write their probe to, held in memory: on Windows every new file is scanned, and
    the thousands of them took minutes. Only what those two functions use; bytes and line ends are as on Linux."""

    def __init__(self, files: dict, path: str) -> None:
        self.files, self.path = files, path

    def __truediv__(self, name: str) -> "Folder":
        return Folder(self.files, f"{self.path}/{name}")

    def __lt__(self, other: "Folder") -> bool:
        return self.path.split("/") < other.path.split("/")  # as pathlib sorts: folder by folder

    name = property(lambda self: self.path.rpartition("/")[2])
    parent = property(lambda self: Folder(self.files, self.path.rpartition("/")[0]))

    def mkdir(self, **_: object) -> None:
        pass

    def write_text(self, text: str, encoding: str) -> None:
        self.files[self.path] = text.encode(encoding)

    def read_bytes(self) -> bytes:
        return self.files[self.path]

    def read_text(self, encoding: str, errors: str = "strict") -> str:
        return self.files[self.path].decode(encoding, errors)

    def is_file(self) -> bool:
        return self.path in self.files

    exists = is_file

    def glob(self, pattern: str) -> list:
        shape = re.compile(re.escape(self.path + "/") + pattern.replace("*", "[^/]+"))
        return [Folder(self.files, path) for path in self.files if shape.fullmatch(path)]


def python_side(pack: dict, files: "dict | None") -> dict:
    """{"diagnostics"} or {"files"}, as stage_pack and, for needed packs and roles, stage_probe give them."""
    disk: dict = {}

    def probe(root: str) -> dict:
        return {path[len(root) + 1:]: data.decode("utf-8") for path, data in disk.items() if path.startswith(root + "/")}

    staged, stopped = service.stage_pack(pack, Folder(disk, "alone"))
    if staged is None:
        if "wrong JSON type" in stopped[0]["message"]:
            raise TypeError  # Python cannot say more; pack.js leaves it to the validator, which does
        return {"diagnostics": stopped}
    pack_id, text = pack["pack"], json.dumps(pack, indent=2, ensure_ascii=False)
    if files is None and "role('" not in text:
        return {"files": probe("alone")}
    for name, content in (files or {}).items():
        disk["siblings/" + name.partition("/")[2]] = content.encode("utf-8")
    relay.stage_probe(Folder(disk, "near"), pack_id, text, relay.probe_model(pack_id, pack), siblings=Folder(disk, "siblings"))
    return {"files": probe("near")}


# ---- damaged copies


def damaged(base: str, needing: "tuple[str, dict] | None") -> list:
    """(name, the pack.json text, files, a text that the refusal must hold, or None when it must be accepted)."""
    good = json.loads(base)
    bare = {"dslVersion": "3.0.0", "pack": "contacts", "version": "1.0.0"}  # no member, so pack.schema.json is applied
    out: list = []

    def case(name: str, said: "str | None", change: object = None, start: "dict | None" = None, files: "dict | None" = None,
             text: "str | None" = None) -> None:
        pack = copy.deepcopy(good if start is None else start)
        if callable(change):
            change(pack)
        elif change:
            pack.update(change)
        out.append((name, text if text is not None else json.dumps(pack, indent=1, ensure_ascii=False), files, said))

    def field(more: dict) -> object:
        return lambda pack: pack["concepts"][0]["fields"].append({"type": "string", "name": "extra", **more})

    for bad in ("Bad Id", "1abc", "a" * 65, "a.b", "../up", "", "çedilha"):
        case(f"id {bad!r}", "is not valid", {"pack": bad})
    # The secrets are put together here, so that this file holds none.
    key = "a1B2c3D4" * 5
    for name, secret in {
        "github token": "gh" + "p_" + key, "api key": "s" + "k-" + key, "aws key": "AK" + "IA" + "ABCD1234" * 2,
        "private key": "-----BEGIN " + "PRIVATE KEY-----\nabc\n-----END " + "PRIVATE KEY-----",
        "password in an address": "postgres://me:" + "hunter2hunter2" + "@db/x", "header": "Authorization" + ": " + key,
        "bearer": "Bea" + "rer " + key, "jwt": "ey" + "J" + key[:10] + "." + key[:10] + "." + key[:10],
        "assignment": "pass" + "word=hunter2", "accented key name": "é" + "token: " + key,
    }.items():
        case(f"secret: {name}", "looks like a key", {"description": "Use " + secret + " here"})
    case("secret: a default under a secret name", "looks like a key", field({"name": "apiToken", "default": "abc123"}))
    case("secret: a name after its value", "looks like a key", field({"default": "abc123", "name": "password"}))
    case("secret: deep in a definition", "looks like a key", {"metadata": {"clientSecret": {"properties": {"x": {"const": "abc"}}}}})
    case("secret: in an expression", "looks like a key", field({"name": "secretKey", "defaultExpression": "concat('abc', x)"}))
    case("secret: a list under a secret name", "looks like a key", {"metadata": {"password": ["abc"]}})
    case("no secret: a property named token", None, {"metadata": {"token": {"type": "string", "required": ["last4"], "maxLength": 9}}})
    case("no secret: names that only look alike", None, {"metadata": {"maxTokens": 44, "tokenizer": "words", "passengers": 4}})

    case("bindings", "must not bind", {"bindings": [{"concept": "Contact"}]})
    case("bindings, empty", "additional properties", {"bindings": []})  # the static check lets it pass, the validator does not
    for owned in relay.NPDEV_OWNED:
        case(f"owned: {owned}", f"NPDev fills this", {owned: "1.0.0"})
    case("roles naming a concept", "cannot grant its own concept",
         {"roles": [{"name": "Manager", "concepts": {good["concepts"][0]["name"]: ["read"]}}]})
    case("roles naming a concept, second", "cannot grant its own concept",
         {"roles": [None, {"name": "A", "concepts": ["x"]}, {"name": "B", "concepts": {"zz": [], good["concepts"][1]["name"]: []}}]})
    for bad in ("1.0", "v1.0.0", "1.0.0-rc", 1, 1.5, ["1.0.0"], None, ""):
        case(f"version {bad!r}", 'looks like "1.0.0"', {"version": bad})
    case("no version, no dslVersion", "this field is required", lambda pack: (pack.pop("version"), pack.pop("dslVersion")))

    case("non-English label", "is not English", lambda pack: pack["concepts"][0].update(ui={"label": "Organização"}))
    case("non-English, many", "more texts are not English",
         lambda pack: pack["concepts"][0].update(fields=[{"name": f"f{i}", "type": "string", "ui": {"label": f"Endereço {i} " + "ã" * 70}}
                                                         for i in range(7)]))
    # " - " inside the quoted text must not cut the message (the refusal holds the whole text).
    case("non-English with a dash", '"Loja - são - fim', {"description": "Loja - são - fim 𝔘𝔫𝔦"})
    case("signs are not letters", None, {"description": "Price × 2 € — done…"})

    case("every static problem at once, in this order", "cannot grant its own concept",
         {"version": "1", "bindings": {"a": 1}, "signature": {}, "description": "pa" + "ssword=hunter2 não",
          "roles": [{"name": "A", "concepts": {good["concepts"][0]["name"]: []}}]})

    for name, more, said in (
        ("concepts a text", {"concepts": "abc"}, "must be array"), ("concepts an object", {"concepts": {}}, "must be array"),
        ("concepts empty", {"concepts": []}, "at least 1 item"), ("roles a text", {"roles": "x"}, "must be array"),
        ("packs a text", {"packs": "x"}, "must be array"), ("description a number", {"description": 5}, "must be string"),
        ("metadata a number", {"metadata": 5}, "must be object"), ("requires a list", {"requires": []}, "must be object"),
        ("an unknown key", {"extra": 1, "it's": 2, 'both \' and "': 3, "tab\there": 4, "nb\u00a0sp": 5}, "unexpected property"),
        ("$schema a number", {"$schema": 5}, "must be string"), ("dslVersion old", {"dslVersion": "2.0.0"}, "must equal '3.0.0'"),
        ("namespace empty", {"namespace": "", "author": ""}, "at least 1 characters"), ("category", {"category": "nope"}, "allowed values"),
        ("an empty dependency", {"packs": [{}, 5]}, "allowed shapes"),
        ("a bad dependency", {"packs": [{"pack": "A", "version": "x", "zz": 1}]}, "must match"),
        ("dependency addresses", {"packs": [{"from": "http://x"}, {"$ref": "/abs.json"}, {"$ref": "http:a.json"}]}, "must match"),
        ("requires", {"requires": {"roles": [""], "capabilities": "x", "zz": 1}}, "must be array"),
        ("augments", {"augments": {"pack": ""}}, "required property 'concept'"), ("deprecated", {"deprecated": {"since": "x"}}, "'reason'"),
        ("private twice", {"private": ["a", "a"], "extensionPoints": [1], "imports": [""]}, "items must be unique"),
        ("forkedFrom", {"forkedFrom": {"pack": "", "who": 1}}, "NPDev fills"),
        ("signature", {"signature": {"algorithm": "x", "digest": "sha256:1"}}, "allowed values"),
        ("migrations", {"migrations": {"bad key": 5, "1.0.0 -> 1.1.0": [{"op": "zz"}, {"op": "renameField"}, 3]}}, "allowed shapes"),
        ("a last line break", {"version": "1.0.0\n", "firstPublishedVersion": "١.٠.٠\n"}, "NPDev fills"),
    ):
        case(f"schema: {name}", said, more, start=bare)

    # What only the validator sees.
    case("an unknown field type", "value in the enumeration", field({"type": "no-such-type"}))
    case("a reference to nothing", "Nothing", field({"type": "reference", "reference": {"target": "Nothing"}}))
    case("requires a text", "", {"requires": "x"})  # Python only says that a type is wrong here; pack.js must still refuse
    case("concepts a number", "", {"concepts": 5})
    case("properties a number", "", {"properties": 5})
    case("a dependency that did not come", "nothing-like-this", {"packs": [{"pack": "nothing-like-this", "version": "^1.0"}]})

    case("a role is bound", None, lambda pack: pack["concepts"][0].update(access={"read": "$user.roles.contains(role('manager'))", "write": "true"}))
    if needing:
        text, files = needing
        case("with the packs it needs", None, start=json.loads(text), files=files)
        case("with the packs it needs, lines ending as on Windows", None, start=json.loads(text),
             files={name: "\ufeff" + content.replace("\n", "\r\n") for name, content in files.items()})
        case("without the packs it needs", "not found", start=json.loads(text), files={})
        first = next(iter(files))
        case("a broken needed pack", "", start=json.loads(text), files={**files, first: "{"})

    spelled = ', "metadata": {"a": [0.0, -0.0, 1.0, 1.50, 1E-7, 1e16, 1E+5, 0.0001, 12345678901234567890123, -0, 2.5e300],' \
              ' "k": "\\u00e9 \\" \\\\ \\/ 1.0 {", "empty": [{}, []]}}'
    case("numbers keep their spelling", None, text=base.rstrip()[:-1] + spelled)
    return out


# ---- the comparison

# Wrong types that make the Python functions themselves stop with an error; there is nothing to compare, pack.js must refuse.
PYTHON_STOPS = ("requires a text", "concepts a number", "properties a number")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--fix", action="store_true", help="copy pack.schema.json and the secret rules into pack.js")
    if parser.parse_args().fix:
        return fix()
    started = time.monotonic()
    built = [folder() / "root" / "packages" / "npm" / "npdev-validator.js", folder() / "cloudflare" / "npdev-validator.js"]
    validator = next((path for path in built if path.is_file()), None)
    if validator is None:
        sys.exit(f"FAIL: {built[0]} does not exist; build it with scripts/quality/run-validator-parity.py")

    public, catalog, others = corpus()
    index: dict = {}
    for path in others + catalog + public:  # a pack of this repository wins over one of the same id elsewhere
        index[json.loads(read(path))["pack"]] = path
    # cases: (name, what pack.js gets, files, group). A "published" pack must be accepted; an "other" one (old private
    # definitions, not all of them valid) is only compared; ("refused", text) must be refused, with that text in the refusal.
    cases: list = []
    for group, paths in (("published", public + catalog), ("other", others)):
        for path in paths:
            text, files = read(path), needed(path, index)
            name, pack, kind = str(path.relative_to(REPO.parent)).replace("\\", "/"), json.loads(text), group
            if pack.get("dslVersion") != "3.0.0":
                kind = "other"  # an old copy in a catalog folder
            elif kind == "published" and '"$ref":' in text:
                kind = ("refused", "")  # a pack in several files: the probe holds pack.json only, here and in Python
            cases.append((name, text, files, kind))
            if kind != "other" and set(pack) & set(relay.NPDEV_OWNED):
                stripped = {key: value for key, value in pack.items() if key not in relay.NPDEV_OWNED}
                cases.append((name + " without what NPDev fills", json.dumps(stripped, indent=2), files, kind))
    base = read(REPO / "NPDevContract" / "packs" / "contacts" / "pack.json")
    needing = next(((text, files) for _, text, files, group in cases if group == "published" and files), None)
    cases += [(name, text, files, ("refused", said) if said is not None else "published")
              for name, text, files, said in damaged(base, needing)]
    # An object instead of a text, and a pack that needs others sent alone (what the service on a computer is given).
    cases += [(name + " (as an object)", json.loads(text), files, group) for name, text, files, group in cases[:len(public)]
              if not re.search(r"\d\.0\b", text)]  # an object no longer says that a number was written 0.0
    cases += [(name + " (alone)", text, None, "alone") for name, text, files, group in cases[:len(public)] if files][:8]

    reports = [{"status": status, "summary": {"errors": errors, "warnings": 1}, "diagnostics": []}
               for status, errors in (("passed", 0), ("warning", 0), ("failed", 2))]
    answers = [service.build_service_response(report) for report in reports]
    page = [[text, files] for _, text, files, group in cases if files][:2] + [[base, None]]
    asked = {"cases": [[body, files, group != "other"] for _, body, files, group in cases], "page": page,
             "answers": copy.deepcopy(answers), "hostile": HOSTILE}

    def node(payload: dict) -> dict:
        try:
            run = subprocess.run(["node", "-e", ASK, str(PACK_JS), str(validator)], input=json.dumps(payload), capture_output=True,
                                 text=True, encoding="utf-8", timeout=300)
        except subprocess.TimeoutExpired:
            sys.exit("FAIL: node gave no answer in 300 s; a run of a secret rule may have no limit (hostile texts)")
        if run.returncode:
            sys.exit(f"FAIL: node exit {run.returncode}\n{run.stderr[-2000:]}\n{run.stdout[-500:]}")
        return json.loads(run.stdout)

    wrong: list = []
    with ThreadPoolExecutor(3) as pool:
        parts = [pool.submit(node, {**asked, "cases": asked["cases"][at::3], "page": asked["page"] if at == 0 else [],
                                    "answers": asked["answers"] if at == 0 else [], "hostile": HOSTILE if at == 0 else []}) for at in range(3)]
        expected = []
        for _, body, files, _ in cases:
            pack = json.loads(body) if isinstance(body, str) else body
            # A file's text reaches the probe as Python reads a file: no byte order mark, one kind of line end.
            tidy = files and {name: content.lstrip("\ufeff").replace("\r\n", "\n") for name, content in files.items()}
            try:
                expected.append(python_side(pack, tidy))
            except Exception as problem:  # noqa: BLE001 -- wrong types stop the Python functions; pack.js must still answer
                expected.append({"crash": type(problem).__name__})
        results = [part.result() for part in parts]
    got: list = [None] * len(cases)
    for at, result in enumerate(results):
        got[at::3] = result["cases"]

    counts = {"good": 0, "refused": 0, "crash": []}
    for (name, body, files, group), python, here in zip(cases, expected, got):
        def bad(what: str, detail: object = "") -> None:
            wrong.append(name)
            if len(wrong) <= 12:
                print("WRONG:", name, "--", what, json.dumps(detail, ensure_ascii=False)[:700])

        if "thrown" in here:
            bad("pack.js stops with an error", here["thrown"])
            continue
        if "crash" in python:
            counts["crash"].append(name)
            if name not in PYTHON_STOPS:
                bad("the Python functions stop with an error", python["crash"])
        elif "diagnostics" in python:
            if json.dumps(python["diagnostics"]) != json.dumps(here.get("diagnostics")):
                bad("other diagnostics", {"python": python["diagnostics"], "here": here.get("diagnostics", "probe files")})
        elif python["files"] != here.get("files"):
            differs = [key for key in {*python["files"], *here.get("files", {})} if python["files"].get(key) != here.get("files", {}).get(key)]
            key = differs[0] if differs else ""
            bad(f"other probe files: {differs}", {"python": python["files"].get(key), "here": here.get("files", here).get(key)})
        if group == "other":
            continue
        refused = bool(here.get("diagnostics")) or here.get("status") not in ("passed", "warning")
        counts["refused" if refused else "good"] += 1
        said = " | ".join([d["message"] for d in here.get("diagnostics", [])] + here.get("errors", []))
        if group == "published" and refused:
            # A published pack carries what NPDev fills; its copy without that is in the list and must be good.
            if not (here.get("diagnostics") and all("NPDev fills" in d["message"] for d in here["diagnostics"])):
                bad("a good pack is refused", said)
        elif isinstance(group, tuple):
            if not refused or (group[1].lower() not in said.lower()):
                bad(f"not refused for {group[1]!r}", said if refused else here.get("status"))

    if results[0]["hostile"] > 20000:
        wrong.append("slow")
        print(f"WRONG: hostile texts of 200 kB take {results[0]['hostile']} ms: a run of a secret rule has no limit")
    if "nested too deeply" not in json.dumps(results[0]["deep"]):
        wrong.append("deep")
        print("WRONG: a pack nested 100000 deep:", json.dumps(results[0]["deep"])[:300])
    for payload, here in zip(answers, results[0]["answers"]):
        if service._as_pack_payload(dict(payload)) != here:
            wrong.append("asPack")
            print("WRONG: asPack", json.dumps(here)[:500])
    staged = {json.dumps(case[:2]): result for case, result in zip(asked["cases"], got)}  # by (pack, files)
    for case, here in zip(page, results[0]["page"]):
        if any(staged[json.dumps(case)].get(key) != here.get(key) for key in ("files", "diagnostics")):
            wrong.append("page")
            print("WRONG: as a browser script pack.js answers differently", str(case[0])[:100])
    for name, value in sources().items():
        if results[0]["schema" if name == "SCHEMA" else "secrets"] != value:
            wrong.append(name)
            print(f"WRONG: pack.js holds an old copy ({name}); run check_pack.py --fix")
    validated = sum(1 for (_, _, _, group), here in zip(cases, got) if group == "published" and here.get("status") in ("passed", "warning"))
    if validated < 20:
        wrong.append("too few good packs")
        print("WRONG: only", validated, "published packs validate; the check proves too little")
    print(f"{len(cases)} cases from {len(public)} packs of this repository, {len(catalog)} of the public catalog, {len(others)} others "
          f"and damaged copies: {counts['good']} accepted, {counts['refused']} refused (others: only compared); "
          f"{validated} published ones validate; Python stops with an error on {len(counts['crash'])}: {', '.join(counts['crash'])}")
    print(f"{time.monotonic() - started:.0f} s; {len(HOSTILE)} hostile texts of 200 kB in {results[0]['hostile']} ms")
    print("PASS" if not wrong else f"FAIL: {len(wrong)} wrong")
    return 1 if wrong else 0


if __name__ == "__main__":
    sys.exit(main())
