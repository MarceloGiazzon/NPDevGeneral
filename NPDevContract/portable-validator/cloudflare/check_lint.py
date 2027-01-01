#!/usr/bin/env python3
"""Does lint.js find what NPDevMcp/pack_lint.py finds?

    python NPDevContract/portable-validator/cloudflare/check_lint.py

Compares the findings, their order, their texts and the merged report, over cases written for each LINT code and for each place
where Python and JavaScript differ, models in several files, every JSON of NPDevSamples, the sample models together with their
files, the built-in packs as models (which must have no finding), changed copies of both, and the models recorded for the
validator parity when the build folder holds them. Needs Node, no build. Exit 0 when everything matches.
"""
from __future__ import annotations

import copy
import json
import os
import re
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]
sys.path.insert(0, str(REPO / "NPDevMcp"))
import pack_lint  # noqa: E402

ASK = """
const lint = require(process.argv[1]), fs = require('fs');
console.log(JSON.stringify(JSON.parse(fs.readFileSync(0, 'utf8')).map(([text, report, files, main]) => {
  const model = JSON.parse(text), found = lint.lintModel(model, text, files, main);
  return [found, lint.mergeIntoReport(report, found), lint.lintModel(model, undefined, files, main)];
})));
"""
REPORTS = (
    {"status": "passed", "summary": {"errors": 0, "warnings": 0}, "diagnostics": []},
    {"status": "warning", "summary": {"errors": 0, "warnings": 1},
     "diagnostics": [{"severity": "warning", "code": "w", "message": "m"}, "not an object", 3, None, []]},
    {"status": "failed", "summary": {"errors": 2, "warnings": 0}, "diagnostics": None, "relocked": True},
    {},
)
OWNER, CHILD, DERIVED, PROMISE, CASCADE, ENGLISH = (f"LINT_{name}" for name in (
    "OWNER_WRITE_NO_BLANK", "CHILD_LESS_RESTRICTED", "DERIVED_OPTIONAL", "UNENFORCED_PROMISE", "CASCADE_BYPASSES_RULE",
    "NON_ENGLISH"))


def model(*concepts: object, **more: object) -> dict:
    return {"namespace": "x", "dslVersion": "3.0.0", "version": "1.0", "concepts": list(concepts), **more}


def concept(name: str, *fields: dict, **access: object) -> dict:
    return {"name": name, "fields": list(fields), **({"access": access} if access else {})}


def field(name: str, kind: str = "string", **more: object) -> dict:
    return {"name": name, "type": kind, **more}


def named() -> list:
    """(model or its text, the codes it must give)"""
    def owner(write: str) -> dict:
        return model(concept("Lead", write=write))

    def child(read: str, mine: str = "") -> dict:
        line = field("orderId", "reference", reference={"target": "Order"})
        return model(concept("Order", read=read), concept("Line", line, **({"read": mine} if mine else {})))

    def derived(expression: str, *fields: dict) -> dict:
        return model(concept("Line", *fields, field("total", "decimal", derivedExpression=expression)))

    def cascade(on_delete: str = "cascade", write: str = "", delete: str = "ADMIN", **target: object) -> dict:
        ref = field("parent", "reference", reference={**target, "onDelete": on_delete})
        return model(concept("Item", ref, **{k: v for k, v in (("write", write), ("delete", delete)) if v}))

    def promise(summary: object) -> dict:
        return model(metadata={"summary": summary})

    def text(value: object) -> dict:
        return model(metadata={"note": value})

    number = field("qty", "integer")
    cases = [
        (model(concept("Order", field("id", "uuid"))), []),
        (owner("role && ownerId == $user.id"), [OWNER]),
        (owner("role && ownerId == $user.id || role && ownerId == null"), []),
        (owner("a && owner == $user.id || owner == nullable"), []),
        (owner("b && zeta == $user.id || a && alpha == $user.id || c && zeta == $user.id"), [OWNER, OWNER]),
        (owner("a && \uff21b == $user.id || b && \U0001d400a == $user.id"), [OWNER, OWNER, ENGLISH]),  # code point order
        (owner("x &&\x1c\u00a0dono\u00e7Id\u2003== $user.id"), [OWNER, ENGLISH]),
        (owner("x &&\ufeffownerId == $user.id"), [ENGLISH]),  # no space for Python
        (owner("a && owner == $user.id || \u00e9owner == null"), [OWNER, ENGLISH]),  # no word boundary for Python
        (child("r && ownerId == $user.id"), [CHILD]),
        (child("r && archived == false"), [CHILD]),
        (child("r && open ==\u2028true"), [CHILD, ENGLISH]),
        (child("r && ownerId == $user.id", "r && flag == true"), []),
        (child("r && status == 'A'"), []),
        (derived("qty * constructor + __proto__ + toString + hasOwnProperty", number), [DERIVED]),
        (derived("constructor", field("constructor", "integer")), [DERIVED]),
        (derived("2qty + qty", number), [DERIVED]),
        (derived("pre\u00e7o * qty", field("pre\u00e7o", "decimal"), number), [DERIVED, DERIVED, ENGLISH]),
        (derived("qty", number, {**number, "required": True}), []),  # the last of two fields of one name counts
        (derived("qty", field("qty", ["integer"])), []),
        *((derived("qty", {**number, "required": value}), [DERIVED]) for value in (False, None, 0, 0.0, "", [], {})),
        *((derived("qty", {**number, "required": value}), []) for value in (True, 1, "false", [0], {"a": 0})),
        (derived("qty", {**number, "default": None}), []),
        (derived("qty", {**number, "defaultExpression": "1"}), []),
        (cascade(target="Order"), [CASCADE]),
        (cascade("nullify", target="Order"), [CASCADE]),
        (cascade("restrict", target="Order"), []),
        (cascade(delete="", target="Order"), []),
        (cascade(delete="", write="parentField('parent', 's') == 'A'", target="Order"), [CASCADE]),
        (cascade(), [CASCADE]),  # no target: Python writes None
        *((cascade(target=target), [CASCADE]) for target in (None, True, False, 0, 5, -2.5, 0.0001, 1e-05, -1.5e-07, "", [], {})),
        (cascade(target=["a", "it's", 'say "no"', "both ' \"", "\n\t\r\\\x01\x7f", [1, None]]), [CASCADE]),
        (cascade(target={"b": 1, "a": None, "c": {"d": [True]}}), [CASCADE]),
        (cascade(target=["\u200b\u00e9\U000e0001\U0001f600"]), [CASCADE, ENGLISH]),
        (promise("Tenants are SEPARATE. Data is isolated."), [PROMISE]),
        (promise("Nothing is promised. The log is Append-Only. More."), [PROMISE]),
        (promise("It cannot be Deleted"), [PROMISE]),
        (promise("\u017feparate data"), [PROMISE, ENGLISH]),
        (promise("\u0130solated rows"), [PROMISE, ENGLISH]),
        (promise("an \u0131mmutable log"), [PROMISE, ENGLISH]),
        (promise("cannot be ED\u0130TED"), [PROMISE, ENGLISH]),
        (promise("x" * 79 + "\U0001f600 append-only"), [PROMISE, ENGLISH]),
        (promise("append-only " + "\U0001f600" * 100), [PROMISE, ENGLISH]),
        (promise("A plain summary."), []),
        (promise(["separate"]), []),
        (text("\x7f"), []),
        (text("a\x80"), [ENGLISH]),
        (text("\U0001f600" * 70), [ENGLISH]),
        (text("x" * 59 + "\U0001f600\U0001f600"), [ENGLISH]),
        (text("\ud800 alone"), [ENGLISH]),
        (text([1, None, True, {"d\u00e9": "plain"}, ["", "\u00e7"]]), [ENGLISH]),
        (model(metadata={"chave \u00e9": "plain"}), []),  # keys are not looked at
        (model(metadata={"b": "\u00e9", "1": "\u00e1", "0": "x"}), [ENGLISH]),  # an integer-like key after another one
        (model(metadata={"z": {"10": "a", "2": "\u00e3"}, "7": ["\u00f5"]}), [ENGLISH]),
        ('{"2": {"b": "x", "2": "\\u00e9", "1": "\\u00e1"}, "1": "\\u00e3"}', [ENGLISH]),
        ('{"metadata": {"a": "\\u00e9", "b": "x", "a": "y"}}', []),
        ('{"metadata": {"a": "y", "1": "\\"}", "a": "\\u00e9", "1": "{[,:\\\\"}}\n', [ENGLISH]),
        (model({}, 1, None, "x", [], {"name": 5}, {"name": "A", "fields": "x", "access": "y"},
               concept("B", 1, {"name": None}, read=5, write=["x"], delete=1)), []),
        (model(concept("C", field("r", "reference", reference="Order"), delete="ADMIN", read="a && b == false")), []),
        ({"concepts": {"name": "A"}, "metadata": "separate"}, []),
        ({"concepts": None}, []),
        ({}, []),
        ([], []),
        ("\"separate \\u00e9\"", []),
        ("5", []),
        ("null", []),
        ("true", []),
    ]
    return [(one if isinstance(one, str) else json.dumps(one), codes) for one, codes in cases]


def labels() -> list:
    """(model, the codes it must give, what the findings must say): a translated label is the one text in another language."""
    label = {"default": "Status", "pt-BR": "Situa\u00e7\u00e3o"}

    def at(key: str, value: object) -> dict:
        return model(concept("A", field("s", ui={key: value})))

    plain = [
        at("label", "Situa\u00e7\u00e3o"),
        at("label", {**label, "default": "Situa\u00e7\u00e3o"}),
        at("label", {**label, "en": "St\u00e1tus"}),
        at("label", {**label, "EN-us": "St\u00e1tus"}),
        at("label", {**label, "en-GB": "St\u00e1tus"}),
        at("label", {"pt-BR": "Situa\u00e7\u00e3o"}),  # no "default": not the DSL's form
        at("label", {**label, "descricao": "Situa\u00e7\u00e3o"}),  # no locale tag
        at("label", {**label, "pt_BR": "Situa\u00e7\u00e3o"}),
        at("label", {**label, "p": "\u00e9"}),
        at("label", {**label, "es": {"x": "\u00e9"}}),
        at("label", [label]),
        at("title", label),
        at("help", label),
    ]
    translated = [
        at("label", label),
        at("shortLabel", label),
        at("actionLabel", {**label, "es": "Situaci\u00f3n", "zh-Hant-TW": "\u72c0"}),
        model(concept("A", field("s", "enum", enumValues=[{"value": "X", "label": label}]))),
        model(concept("A", field("s", ui={"label": label}), lifecycle={"transitions": [{"actionLabel": label}]})),
    ]
    return [(one, [ENGLISH], []) for one in plain] + [(one, [], []) for one in translated] + [
        # the translation is passed over, the plain text after it is still found
        (model(concept("A", field("a", ui={"label": label}), field("b", ui={"help": "ol\u00e1"}))), [ENGLISH],
         ["/concepts/0/fields/1/ui/help"]),
    ]


def children_of_restricted_rows() -> list:
    """(model, codes, []): a child that only roles with every parent row may read shows nobody a hidden row."""
    staff, clerk = "$user.roles.contains('STAFF')", "$user.roles.contains(role('clerk'))"
    parent = f"$user.roles.contains('ADMIN') || {staff} || {clerk} || $user.roles.contains('R') && ownerId == $user.id"

    def child(mine: str, theirs: str = parent) -> dict:
        line = field("orderId", "reference", reference={"target": "Order"})
        return model(concept("Order", read=theirs), concept("Line", line, **({"read": mine} if mine else {})))

    covered = [
        staff, f"{staff} || {clerk}", f"$user.roles.contains(\"ADMIN\") || {staff}",
        f"{staff} && archived != true", f"\u00a0$user.roles.contains(\u2003'STAFF' )\x1c||{clerk}",
    ]
    open_to_more = [
        "", "true", "$user.roles.contains('R')", f"{staff} || $user.roles.contains('R')", "$user.roles.contains('OTHER')",
        f"{staff} || true", f"({staff} || true)", f"!{staff}", f"{staff} && x ? true : true", f"{staff} && x ?? true",
        "$user.roles.contains(role('STAFF'))", "$user.roles.contains('clerk')",
    ]
    return ([(child(mine), [ENGLISH] if not mine.isascii() else [], []) for mine in covered]
            + [(child(mine), [CHILD], []) for mine in open_to_more]
            + [(child(staff, f"{staff} && flag || $user.roles.contains('R') && ownerId == $user.id"), [CHILD], []),
               (child("$user.roles.contains('a||b')", "$user.roles.contains('a||b') || r && ownerId == $user.id"), [], []),
               (child("$user.roles.contains('a')", "$user.roles.contains('a||b') || r && ownerId == $user.id"), [CHILD], [])])


def split() -> list:
    """(model, its files, the main file's name, codes, what the findings must say): a model in several files."""
    bad = concept("Lead", write="r && ownerId == $user.id")
    order = concept("Order", read="r && ownerId == $user.id")
    line = concept("Line", field("orderId", "reference", reference={"target": "Order"}))

    def ref(name: object) -> dict:
        return {"$ref": name}

    def one(main_model: dict, files: dict, codes: list, says: list = (), main: str = "model.json") -> tuple:
        texts = {name: value if isinstance(value, str) else json.dumps(value) for name, value in files.items()}
        texts[main] = json.dumps(main_model)
        return main_model, texts, main, codes, list(says)

    lead = {"concepts": [bad]}
    return [
        one(model(ref("concepts.json")), {"concepts.json": lead}, [OWNER], ["(in concepts.json)"]),
        one(model(ref("c/order.json"), ref("c/line.json")), {"c/order.json": order, "c/line.json": line}, [CHILD],
            ["(in c/line.json)"]),
        one(model(line, ref("order.json")), {"order.json": order}, [CHILD]),  # the child is in the model itself
        one(model(ref("a/all.json")), {"a/all.json": {"concepts": [ref("lead.json")]}, "a/lead.json": bad}, [OWNER],
            ["(in a/lead.json)"]),
        one(model(ref("a/all.json")), {"a/all.json": {"concepts": [ref("./b/../../up.json")]}, "up.json": bad}, [OWNER],
            ["(in up.json)"]),
        one(model(ref("a\\win.json")), {"a/win.json": bad}, [OWNER]),
        one(model(ref("concepts.json")), {"app/concepts.json": lead}, [OWNER], ["(in app/concepts.json)"], "app/model.json"),
        one(model(ref("concepts.json")), {"concepts.json": lead}, [], main="app/model.json"),  # not in the model's folder
        one(model(ref("a.json")), {"a.json": {"concepts": [ref("b.json")]}, "b.json": {"concepts": [ref("a.json"), bad]}},
            [OWNER], ["(in b.json)"]),
        one(model(ref("twice.json"), ref("twice.json")), {"twice.json": bad}, [OWNER]),
        one(model(ref("model.json")), {}, []),
        one(model(ref("absent.json")), {"other.json": lead}, []),
        one(model(ref("../out.json")), {"out.json": lead}, []),
        one(model(ref("a/../../out.json")), {"out.json": lead}, []),
        one(model(ref("c.txt"), ref("C" + ":/c.json"), ref("/c.json"), ref("http://x/c.json"), ref("\\c.json"), ref(5), ref(None),
                  ref(["c.json"]), {"$ref": "c.json", "as": "x"}),
            {"c.txt": lead, "c.json": lead, "C" + ":/c.json": lead, "http:/x/c.json": lead}, []),
        one(model(ref("l.json"), ref("s.json"), ref("broken.json"), ref("nan.json"), ref("empty.json")),
            {"l.json": [bad], "s.json": '"text"', "broken.json": '{"concepts": [', "nan.json": '{"name": "N", "x": NaN}',
             "empty.json": ""}, []),
        one(model(ref("pack.json")), {"pack.json": {"pack": "p", **lead}}, []),
        one(model(packs=[ref("packs/p/pack.json")]), {"packs/p/pack.json": {"pack": "p", **lead}}, []),
        one(model(packs=[ref("c.json")], modules=[{"name": "m", "$ref": "c.json"}, ref("c.json")]),
            {"c.json": {"concepts": [bad], "note": "\u00e9"}}, []),
        one(model(concept("A"), flows=[ref("flows.json")]), {"flows.json": {"flows": [{"note": "n\u00e3o"}]}}, [ENGLISH],
            ["(in flows.json)", "/flows/0/note"]),
        one(model(backOffice={"pages": [ref("pages/p.json")]}), {"pages/p.json": {"title": "P\u00e1gina"}}, [ENGLISH],
            ["(in pages/p.json)"]),
        one(model(concept("A"), ref("c.json")), {"c.json": concept("B", field("s", ui={"label": {"default": "B", "pt-BR": "\u00e9"}}))},
            []),
        # integer-like keys of a file stay where they were written
        one(model(ref("k.json")), {"k.json": '{"name": "K", "m": {"b": "\\u00e9", "1": "\\u00e1"}}'}, [ENGLISH], ["U+00E9"]),
        one(model(ref("k.json")), {"k.json": '{"name": "K", "a": "\\u00e9", "a": "plain"}'}, []),
        one(model(ref("\ufeffx.json")), {"x.json": lead}, [ENGLISH]),  # not that file, and not an English name
        one(model(ref("d/e.JSON")), {"d/e.JSON": lead}, [OWNER]),
        one(model(ref("constructor.json")), {}, []),
        one(model(ref("c.json"), constructor=[ref("c.json")]), {"c.json": lead}, [OWNER]),
    ]


def sample_models() -> list:
    """(model, its files, "model.json") for every sample application: the files are all the JSON beside its model.json."""
    out = []
    for main_file in sorted((REPO / "NPDevSamples").rglob("model.json")):
        folder = main_file.parent
        paths = sorted(folder.rglob("*.json"))
        texts = {}
        for path in paths:
            found = read([path])
            if found:
                texts[path.relative_to(folder).as_posix()] = found[0]
        if "model.json" in texts:
            out.append((strict(texts["model.json"]), texts, "model.json"))
    return out


def strict(text: str) -> object:
    def refuse(name: str) -> object:
        raise ValueError(name)
    return json.loads(text, parse_constant=refuse)


def read(paths: list) -> list:
    """The texts of these files that are JSON."""
    def one(path: Path) -> "str | None":
        try:
            text = path.read_text(encoding="utf-8-sig")
            strict(text)
            return text
        except (OSError, ValueError, RecursionError):
            return None
    with ThreadPoolExecutor(8) as pool:
        return [text for text in pool.map(one, paths) if text is not None]


def changed(text: str) -> "str | None":
    """A real model with one of each mistake put into it."""
    out = strict(text)
    found = [c for c in (out.get("concepts") if isinstance(out, dict) and isinstance(out.get("concepts"), list) else [])
             if isinstance(c, dict) and isinstance(c.get("name"), str) and isinstance(c.get("fields"), list)]
    if not found:
        return None
    for one in found:
        one.setdefault("access", {"delete": "ADMIN"})
    found[0]["access"] = {"read": "x && ownerId == $user.id", "delete": "ADMIN",
                          "write": "x && ownerId == $user.id || x && reviewerId == $user.id"}
    found[-1]["fields"] += [field("mutParent", "reference", reference={"target": found[0]["name"], "onDelete": "cascade"}),
                            field("mutQty", "integer"), field("mutTotal", "decimal", derivedExpression="mutQty * 2")]
    out["metadata"] = {"summary": "Rows are isolated. Nothing else."}
    out["mutNote"] = "n\u00e3o"
    return json.dumps(out, ensure_ascii=False)


def build_root() -> Path:
    configured = os.environ.get("NPDEV_BUILD_ROOT", "").strip()
    return Path(configured) if configured else REPO.parent / "Build"


def main() -> int:
    expected_codes = named()
    samples = read(sorted((REPO / "NPDevSamples").rglob("*.json")))
    packs = []
    for text in read(sorted((REPO / "NPDevContract" / "packs").glob("*/pack.json"))):
        pack = strict(text)
        del pack["pack"]
        packs.append(json.dumps({"namespace": "wrapped", **pack}, ensure_ascii=False))
    copies = [copied for copied in map(changed, samples + packs) if copied]
    parity = build_root() / "gradle" / "npdev-portable-validator" / "root" / "parity"
    recorded = read(sorted([*parity.glob("test-models/*/files/**/*.json"), *parity.glob("work/**/*.json")]))

    written = [(one, None, None, codes, []) for one, codes in expected_codes]
    written += [(json.dumps(one), None, None, codes, says) for one, codes, says in labels() + children_of_restricted_rows()]
    written += [(json.dumps(one), files, main_name, codes, says) for one, files, main_name, codes, says in split()]
    applications = sample_models()
    groups = {"written cases": [(text, files, main_name) for text, files, main_name, _, _ in written],
              "samples": [(text, None, None) for text in samples],
              "sample models with their files": [(files[main_name], files, main_name) for _, files, main_name in applications],
              "packs": [(text, None, None) for text in packs], "changed copies": [(text, None, None) for text in copies],
              "recorded parity models": [(text, None, None) for text in dict.fromkeys(recorded)]}
    models = [entry for group in groups.values() for entry in group]
    asked = [(text, REPORTS[at % len(REPORTS)], files, main_name) for at, (text, files, main_name) in enumerate(models)]
    run = subprocess.run(["node", "-e", ASK, str(HERE / "lint.js")], input=json.dumps(asked), capture_output=True, text=True,
                         encoding="utf-8")
    if run.returncode:
        print(f"FAIL: lint.js raised\n{run.stderr[-2000:]}")
        return 1

    wrong, exercised = 0, set()
    for at, ((text, report, files, main_name), (found, merged, without_text)) in enumerate(zip(asked, json.loads(run.stdout))):
        parsed = strict(text)
        expected = pack_lint.lint_model(parsed, files, main_name or "model.json")
        exercised |= {d["code"] for d in found}
        problem = None
        if found != expected:
            problem = f"findings\n  here   {json.dumps(found)[:600]}\n  python {json.dumps(expected)[:600]}"
        elif merged != pack_lint.merge_into_report(copy.deepcopy(report), expected):
            problem = f"merged report\n  here   {json.dumps(merged)[:600]}"
        elif at < len(written) and [d["code"] for d in expected] != written[at][3]:
            problem = f"a written case gives {[d['code'] for d in expected]}, not {written[at][3]}"
        elif at < len(written) and any(said not in json.dumps(expected, ensure_ascii=False) for said in written[at][4]):
            problem = f"a written case does not say {written[at][4]}: {json.dumps(expected)[:600]}"
        # Without the text only the integer-like keys can change which text is named.
        elif without_text != found and not re.search(r'"\d+"\s*:', text + "".join((files or {}).values())):
            problem = f"lintModel without the text differs: {json.dumps(without_text)[:600]}"
        if problem:
            wrong += 1
            if wrong <= 8:
                print("DIFFERENT:", text[:200].replace("\n", " "), "\n ", problem)

    # The built-in packs are what authors copy: none of them may show one of these mistakes.
    for text in packs:
        for found in pack_lint.lint_model(strict(text)):
            wrong += 1
            print(f"WRONG built-in pack: {found['code']} {found['path']}")
    codes = set(re.findall(r'"(LINT_[A-Z_]+)"', Path(pack_lint.__file__).read_text(encoding="utf-8")))
    mine = set(re.findall(r"'(LINT_[A-Z_]+)'", (HERE / "lint.js").read_text(encoding="utf-8")))
    if len(codes) < 6 or codes != mine or codes - exercised:
        wrong += 1
        print(f"WRONG codes: pack_lint.py {sorted(codes)}; lint.js {sorted(mine)}; not triggered {sorted(codes - exercised)}")
    if len(samples) < 100 or len(packs) < 5 or len(applications) < 30:
        wrong += 1
        print(f"WRONG: only {len(samples)} sample files, {len(applications)} sample models and {len(packs)} packs were found")
    print(f"{len(models)} models ({', '.join(f'{len(group)} {name}' for name, group in groups.items())}), "
          f"{len(codes & exercised)} of {len(codes)} LINT codes triggered")
    print("PASS: lint.js equals pack_lint.py" if not wrong else f"FAIL: {wrong} wrong")
    return 1 if wrong else 0


if __name__ == "__main__":
    sys.exit(main())
