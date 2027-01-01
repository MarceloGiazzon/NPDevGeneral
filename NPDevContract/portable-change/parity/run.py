#!/usr/bin/env python3
"""The change tools answer the same in Java and in JavaScript -- or this fails.

NPDevContract/portable-change turns the CLI's own Java entry points (migration diff, authoring diff gate, pack diff, the
reference index) into one JavaScript file; `npdev impact`'s composition is in its host.js. This check builds the file and asks
both the same questions about many pairs of models: the sample models and the models of the validator's parity run, each
against changed copies (field added, removed, renamed with and without renamedFrom, type changed, made required, concept
removed, enum and access changes, version bumped or not), in one file and in several. A few known pairs must also give the
known answer, so that two equal errors never pass.

    python NPDevContract/portable-change/parity/run.py             # builds, then asks
    python NPDevContract/portable-change/parity/run.py --no-build  # asks only
    python NPDevContract/portable-change/parity/run.py --combined  # the one-file build with the validator

Needs Java 17 and Node 22.3+. Results, with every difference: <build root>/gradle/npdev-portable-change/parity/.
"""
from __future__ import annotations

import argparse
import copy
import hashlib
import json
import os
import shutil
import subprocess
import sys
from pathlib import Path
from types import SimpleNamespace

REPO = Path(__file__).resolve().parents[3]
MODULE = REPO / "NPDevContract" / "portable-change"
DSL = REPO / "NPDevContract" / "dsl"
GENERATOR = REPO / "NPDevGenerator"
# Far below what a normal run sees. Fewer means the sample search or the changes broke, and "all equal" proves nothing.
FEWEST_PAIRS = 800


def build_root() -> Path:
    configured = os.environ.get("NPDEV_BUILD_ROOT", "").strip()
    return Path(configured) if configured else REPO.parent / "Build"


def gradle(wrapper_folder: Path, project: Path, *arguments: str) -> None:
    wrapper = [str(wrapper_folder / "gradlew.bat")] if os.name == "nt" else ["bash", str(wrapper_folder / "gradlew")]
    command = [*wrapper, "-p", str(project), "--console=plain", *arguments]
    print("$ gradlew", " ".join(command[len(wrapper):]), flush=True)
    if subprocess.run(command, cwd=REPO).returncode:
        sys.exit(f"FAIL: gradle {' '.join(arguments)}")


# ---------------------------------------------------------------- the models to change

def read_folder(folder: Path) -> dict[str, str]:
    files = {}
    for path in sorted(folder.rglob("*")):
        if path.is_file() and (path.suffix == ".json" or path.name == "npdev.lock"):
            files[path.relative_to(folder).as_posix()] = path.read_text(encoding="utf-8")
    return files


def bases(recorded: Path, most_recorded: int) -> list[tuple[str, dict[str, str], str, bool]]:
    """(name, files, main file, is a sample)."""
    found = []
    for model in sorted((REPO / "NPDevSamples").glob("*/Input/model.json")):
        found.append((f"sample-{model.parent.parent.name}", read_folder(model.parent), "model.json", True))
    taken = 0
    for folder in sorted(recorded.glob("*")) if recorded.is_dir() else []:
        files = folder / "files"
        if taken >= most_recorded or not (files / "model.json").is_file():
            continue
        found.append((f"recorded-{folder.name}", read_folder(files), "model.json", False))
        taken += 1
    return found


def loaded(text: str):
    try:
        return json.loads(text.lstrip("\ufeff"))
    except ValueError:
        return None


def concepts_of(model) -> list[dict]:
    return [c for c in model.get("concepts", []) if isinstance(c, dict) and isinstance(c.get("fields"), list) and c.get("name")]


def fields_of(concept) -> list[dict]:
    return [f for f in concept["fields"] if isinstance(f, dict) and f.get("name")]


def bumped(version) -> str:
    parts = str(version or "1.0.0").split(".")
    try:
        parts[-1] = str(int(parts[-1]) + 1)
    except ValueError:
        parts.append("1")
    return ".".join(parts)


def plain_field(concept, *types) -> dict | None:
    for field in reversed(fields_of(concept)):
        if field.get("name") != "id" and (not types or field.get("type") in types):
            return field
    return None


def changes():
    """(name, change(model, concept) -> manifest additions or None when it does not apply)."""
    def nothing(m, c):
        return {}

    def add_query(m, c):
        m.setdefault("queries", []).append({"name": "changeParityQuery", "concept": c["name"]})
        return {}

    def add_field(extra):
        def change(m, c):
            c["fields"].append({"name": "changeParityField", "type": "string", **extra})
            return {}
        return change

    def add_required_int(m, c):
        c["fields"].append({"name": "changeParityCount", "type": "integer", "required": True, "default": 0})
        return {}

    def remove_field(declare):
        def change(m, c):
            field = plain_field(c)
            if not field:
                return None
            c["fields"].remove(field)
            removal = {"kind": "field", "concept": c["name"], "name": field["name"], "rationale": "not used"}
            return {"deliberateRemovals": [removal]} if declare else {}
        return change

    def rename_field(mark, retype=False):
        def change(m, c):
            field = plain_field(c)
            if not field:
                return None
            old = field["name"]
            field["name"] = old + "Renamed"
            if mark:
                field["renamedFrom"] = old
            if retype:
                field["type"] = "integer" if field.get("type") != "integer" else "string"
            return {"renames": [{"kind": "field", "concept": c["name"], "from": old, "to": field["name"]}]}
        return change

    def false_rename(m, c):
        field = plain_field(c)
        if not field:
            return None
        field["renamedFrom"] = "neverExisted"
        return {}

    def unbacked_rename(m, c):
        field = plain_field(c)
        return None if not field else {"renames": [{"kind": "field", "concept": c["name"], "from": "x", "to": field["name"]}]}

    def retype(from_types, to):
        def change(m, c):
            field = plain_field(c, *from_types)
            if not field:
                return None
            field["type"] = to
            for key in ("enumValues", "reference", "default", "defaultExpression"):
                field.pop(key, None)
            return {}
        return change

    def length(value):
        def change(m, c):
            field = plain_field(c, "string")
            if not field:
                return None
            field["maxLength"] = value
            return {}
        return change

    def flip(key):
        def change(m, c):
            field = plain_field(c)
            if not field:
                return None
            field[key] = not field.get(key, False)
            return {"securityChanges": [{"kind": key, "concept": c["name"]}]} if key == "sensitive" else {}
        return change

    def add_concept(m, c):
        m["concepts"].append({"name": "ChangeParityThing", "fields": [
            {"name": "id", "type": "uuid", "required": True}, {"name": "title", "type": "string", "required": True}]})
        return {}

    def remove_concept(declare):
        def change(m, c):
            m["concepts"].remove(c)
            removal = {"kind": "concept", "name": c["name"], "rationale": "not used"}
            return {"deliberateRemovals": [removal]} if declare else {}
        return change

    def rename_concept(m, c):
        old = c["name"]
        c["name"] = old + "Renamed"
        c["renamedFrom"] = old
        return {"renames": [{"kind": "concept", "from": old, "to": c["name"]}]}

    def enum(add):
        def change(m, c):
            field = plain_field(c, "enum")
            if not field or not isinstance(field.get("enumValues"), list):
                return None
            if add:
                field["enumValues"].append("CHANGE_PARITY" if all(isinstance(v, str) for v in field["enumValues"])
                                           else {"value": "CHANGE_PARITY"})
            else:
                field["enumValues"].pop()
            return {}
        return change

    def access(declare):
        def change(m, c):
            c["access"] = {**c.get("access", {}), "read": "isAdmin()"}
            return {"securityChanges": [{"kind": "access.read", "concept": c["name"]}]} if declare else {}
        return change

    def invariant(m, c):
        field = plain_field(c)
        if not field:
            return None
        c.setdefault("invariants", []).append({"name": "changeParityRule", "type": "unique", "fields": [field["name"]]})
        return {"securityChanges": [{"kind": "invariant", "concept": c["name"]}]}

    def index(m, c):
        field = plain_field(c)
        if not field:
            return None
        c.setdefault("indexes", []).append({"name": "changeParityIndex", "fields": [field["name"]]})
        return {}

    def reorder(m, c):
        c["fields"].reverse()
        return {}

    return [
        ("same", nothing), ("query", add_query), ("optional", add_field({})), ("required", add_field({"required": True})),
        ("required-default", add_field({"required": True, "default": "new"})), ("required-int", add_required_int),
        ("unique", add_field({"unique": True})),
        ("remove-field", remove_field(False)), ("remove-field-declared", remove_field(True)),
        ("rename", rename_field(False)), ("rename-marked", rename_field(True)), ("rename-retype", rename_field(True, True)),
        ("false-rename", false_rename), ("unbacked-rename", unbacked_rename),
        ("widen", retype(("int", "integer"), "long")), ("narrow", retype(("long", "decimal", "datetime"), "integer")),
        ("retype", retype(("string",), "integer")), ("shorter", length(5)), ("longer", length(4000)),
        ("flip-required", flip("required")), ("flip-unique", flip("unique")), ("sensitive", flip("sensitive")),
        ("add-concept", add_concept), ("remove-concept", remove_concept(False)),
        ("remove-concept-declared", remove_concept(True)), ("rename-concept", rename_concept),
        ("enum-add", enum(True)), ("enum-remove", enum(False)), ("access", access(False)), ("access-declared", access(True)),
        ("invariant", invariant), ("index", index), ("reorder", reorder),
    ]


def manifest_for(previous_text: str, previous, submitted, additions: dict) -> dict:
    return {"recordKind": "npdev-authoring-submission.v1",
            "previousModelSha256": "sha256:" + hashlib.sha256(previous_text.encode("utf-8")).hexdigest(),
            "previousModelVersion": previous.get("version"), "submittedModelVersion": submitted.get("version"),
            "request": "change parity", **additions}


def dumped(value) -> str:
    return json.dumps(value, ensure_ascii=False, indent=1)


def split(files: dict[str, str]) -> dict[str, str] | None:
    """The same model with its first two concepts in fragments."""
    model = loaded(files["model.json"])
    if not isinstance(model, dict):
        return None
    moved = [c for c in model.get("concepts", []) if isinstance(c, dict) and "$ref" not in c and c.get("name")][:2]
    if len(moved) < 2:
        return None
    out = dict(files)
    first, second = (model["concepts"].index(c) for c in moved)
    out["fragments/one.json"] = dumped(moved[0])
    out["fragments/two.json"] = dumped({"concepts": [moved[1]]})
    model["concepts"][first] = {"$ref": "fragments/one.json"}
    model["concepts"][second] = {"$ref": "fragments/two.json"}
    out["model.json"] = dumped(model)
    return out


# ---------------------------------------------------------------- the known pairs

def known_model(version="1.0.0") -> dict:
    return {"dslVersion": "3.0.0", "namespace": "shop", "version": version, "concepts": [
        {"name": "Customer", "fields": [
            {"name": "id", "type": "uuid", "required": True}, {"name": "name", "type": "string", "required": True},
            {"name": "age", "type": "integer"}]},
        {"name": "Note", "fields": [{"name": "id", "type": "uuid", "required": True}, {"name": "body", "type": "string"}]}]}


def known_pairs() -> list[tuple[str, dict, dict, dict, dict | None, dict]]:
    """(name, previous, submitted, expected of migration diff, manifest additions, expected of the gate)."""
    def changed(change, version="1.0.1"):
        model = known_model(version)
        change(model, model["concepts"][0])
        return model

    none = lambda m, c: None
    passed = {"status": "passed", "codes": []}
    return [
        ("metadata", known_model(), changed(lambda m, c: m.setdefault("queries", []).append({"name": "all", "concept": "Customer"})),
         {"classification": "METADATA_ONLY"}, {}, passed),
        ("additive", known_model(), changed(lambda m, c: c["fields"].append({"name": "city", "type": "string"})),
         {"classification": "SAFE_ADDITIVE"}, {}, passed),
        ("backfill", known_model(), changed(lambda m, c: c["fields"].append(
            {"name": "city", "type": "string", "required": True, "default": "x"})), {"classification": "BACKFILL_REQUIRED"}, {}, passed),
        ("removal", known_model(), changed(lambda m, c: c["fields"].pop()), {"classification": "MANUAL_REVIEW"}, {},
         {"status": "failed", "codes": ["AUTHORING_UNACCOUNTED_REMOVAL"]}),
        # No renamedFrom: the Java proposes the rename with a percentage, the path that once failed in JavaScript alone.
        ("unmarked-rename", known_model(), changed(lambda m, c: c["fields"][1].update(name="fullName")),
         {"classification": "MANUAL_REVIEW"}, {}, {"status": "failed", "codes": ["AUTHORING_UNACCOUNTED_REMOVAL"]}),
        ("renamed", known_model(), changed(lambda m, c: c["fields"][1].update(name="fullName", renamedFrom="name")),
         {"classification": "SAFE_ADDITIVE"},
         {"renames": [{"kind": "field", "concept": "Customer", "from": "name", "to": "fullName"}]}, passed),
        ("no-bump", known_model(), changed(none, "1.0.0"), {"classification": "METADATA_ONLY"}, {},
         {"status": "failed", "codes": ["AUTHORING_VERSION_NOT_INCREASED"]}),
        ("no-manifest", known_model(), changed(none), {"classification": "METADATA_ONLY"}, None,
         {"status": "failed", "codes": ["AUTHORING_MANIFEST_MISSING"]}),
    ]


# ---------------------------------------------------------------- the cases

class Cases:
    def __init__(self, work: Path):
        self.work, self.cases, self.pairs = work, [], 0

    def folder(self, name: str, sides: dict[str, dict[str, str]], manifest: dict | None) -> Path:
        folder = self.work / name
        for side, files in sides.items():
            for path, text in files.items():
                target = folder / side / path
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(text, encoding="utf-8", newline="")
        if manifest is not None:
            (folder / "manifest.json").write_text(dumped(manifest), encoding="utf-8", newline="")
        return folder

    def add(self, name: str, tool: str, folder: Path, sides: list[str], main: str = "model.json", **more) -> None:
        paths = [str(folder / side / main) for side in sides]
        manifest = str(folder / "manifest.json") if more.get("manifest") else None
        if tool == "migrationDiff":
            args = ["--current", paths[1], "--baseline", paths[0]]
        elif tool == "authorDiffGate":
            args = ["--previous", paths[0], "--submitted", paths[1], *(["--manifest", manifest] if manifest else [])]
        elif tool == "packDiff":
            args = paths
        else:
            args = []
        self.cases.append({"id": f"{name}:{tool}", "tool": tool, "folder": str(folder), "sides": sides, "main": main,
                           "args": args, **more})


def make_cases(work: Path, recorded: Path, options) -> Cases:
    cases = Cases(work)
    for name, previous, submitted, classified, additions, gated in known_pairs():
        first, second = {"model.json": dumped(previous)}, {"model.json": dumped(submitted)}
        manifest = None if additions is None else manifest_for(first["model.json"], previous, submitted, additions)
        sides = ["baseline", "current"]
        folder = cases.folder(f"known-{name}", {"baseline": first, "current": second}, manifest)
        cases.add(f"known-{name}", "migrationDiff", folder, sides, expect=classified)
        cases.add(f"known-{name}", "authorDiffGate", folder, sides, manifest=manifest is not None, expect=gated)
        cases.add(f"known-{name}", "impact", folder, sides, manifest=manifest is not None, of="Customer",
                  expect=classified)
        cases.pairs += 1

    all_changes = changes()
    for number, (name, files, main, sample) in enumerate(bases(recorded, options.recorded)):
        model = loaded(files[main])
        if not isinstance(model, dict):
            continue
        variants = [(name, files)]
        if sample and (in_fragments := split(files)):
            variants.append((name + "-split", in_fragments))
        for variant, variant_files in variants:
            if sample and variant == name:
                chosen = all_changes
            else:  # a few changes each, a different few for each model
                start = int(hashlib.sha256(variant.encode()).hexdigest(), 16)
                chosen = [all_changes[(start + 7 * i) % len(all_changes)] for i in range(options.per_model)]
            for position, (change_name, change) in enumerate(chosen):
                if not add_pair(cases, variant, variant_files, main, change_name, change, position):
                    continue
                cases.pairs += 1
    for pack in sorted((REPO / "NPDevContract" / "packs").glob("*/pack.json")):
        text = pack.read_text(encoding="utf-8")
        for label, change in (("same", lambda p: None), ("fewer", lambda p: p.get("concepts", [None]).pop()),
                              ("more", lambda p: p.setdefault("concepts", []).append(
                                  {"name": "ChangeParityThing", "fields": [{"name": "id", "type": "uuid"}]}))):
            changed = json.loads(text)
            change(changed)
            changed["version"] = bumped(changed.get("version"))
            name = f"pack-{pack.parent.name}-{label}"
            folder = cases.folder(name, {"baseline": {"pack.json": text}, "current": {"pack.json": dumped(changed)}}, None)
            cases.add(name, "packDiff", folder, ["baseline", "current"], main="pack.json")
            cases.add(name, "impact", folder, ["baseline", "current"], main="pack.json", of=None)
            cases.pairs += 1
    return cases


def add_pair(cases: Cases, name: str, files: dict[str, str], main: str, change_name: str, change, position: int) -> bool:
    """One base against one changed copy. A concept that lives in a fragment is changed where it lives."""
    model = loaded(files[main])
    target_file, target = main, model
    concept_list = concepts_of(model)
    if not concept_list or (name.endswith("-split") and position % 2 == 0):
        fragment = loaded(files.get("fragments/one.json", "null"))
        if isinstance(fragment, dict) and isinstance(fragment.get("fields"), list):
            target_file, target = "fragments/one.json", {"concepts": [fragment], "queries": []}
            concept_list = [fragment]
    if not concept_list:
        return False
    after = copy.deepcopy(target)
    in_after = concepts_of(after)[position % len(concept_list)]
    if target_file != main and change_name in ("query", "add-concept", "remove-concept", "remove-concept-declared"):
        return False
    additions = change(after, in_after)
    if additions is None:
        return False
    current = dict(files)
    after_model = copy.deepcopy(model) if target_file != main else after
    if change_name != "same" and position % 9 != 8:  # most changes bump the version, some do not
        after_model["version"] = bumped(after_model.get("version"))
    current[main] = dumped(after_model)
    if target_file != main:
        current[target_file] = dumped(after["concepts"][0])
    before = {**files, main: dumped(model)}
    if change_name == "same":
        current = dict(before)
    kind = position % 6
    manifest = None if kind == 4 else manifest_for(before[main], model, after_model, additions)
    if kind == 5 and manifest is not None:
        manifest["previousModelSha256"] = "sha256:" + "0" * 64
    case = f"{name}-{change_name}"
    folder = cases.folder(case, {"baseline": before, "current": current}, manifest)
    sides = ["baseline", "current"]
    cases.add(case, "migrationDiff", folder, sides)
    cases.add(case, "authorDiffGate", folder, sides, manifest=manifest is not None)
    if position % 3 == 0:
        of = [None, in_after["name"], f"{in_after['name']}.{fields_of(in_after)[0]['name']}" if fields_of(in_after) else None,
              "NoSuchConcept"][(position // 3) % 4]
        cases.add(case, "impact", folder, sides, manifest=manifest is not None and position % 2 == 0, of=of)
    return True


# ---------------------------------------------------------------- what the Python says about impact

def extra_java(cases: list[dict]) -> list[dict]:
    """The Java runs `impact` needs, one per case that asks for it."""
    out = []
    for case in cases:
        if case["tool"] != "impact":
            continue
        folder, main = Path(case["folder"]), case["main"]
        before, after = str(folder / "baseline" / main), str(folder / "current" / main)
        manifest = str(folder / "manifest.json") if case.get("manifest") else None
        if main == "pack.json":
            out.append({"id": case["id"] + "#pack", "tool": "packDiff", "args": [before, after]})
            continue
        out.append({"id": case["id"] + "#migration", "tool": "migrationDiff", "args": ["--current", after, "--baseline", before]})
        out.append({"id": case["id"] + "#xref", "tool": "xref", "args": [after]})
        out.append({"id": case["id"] + "#gate", "tool": "authorDiffGate",
                    "args": ["--previous", before, "--submitted", after, *(["--manifest", manifest] if manifest else [])]})
    return out


def python_impacts(cases: list[dict], java: dict[str, dict]) -> dict[str, dict]:
    sys.path.insert(0, str(REPO / "NPDevCli"))
    sys.dont_write_bytecode = True  # importing the CLI must leave no __pycache__ in the repository
    import npdev_cli  # noqa: E402

    class Failed(Exception):
        pass

    class ComposerRefused(Exception):
        pass

    # Before any Java runs, `npdev impact` puts a split model together in Python, with its own words for a broken one.
    # The converted tools have no second composer: for those they say what the Java says, and only the refusal is compared.
    compose = npdev_cli.resolve_split_model

    def composed(path):
        try:
            return compose(path)
        except npdev_cli.CliError as problem:
            raise ComposerRefused(str(problem)) from problem

    current_case: list[dict] = []
    printed: list[dict] = []

    def answer(leg: str) -> dict:
        one = java[current_case[0]["id"] + "#" + leg]
        if "problem" in one:
            raise Failed(one["problem"])
        return copy.deepcopy(one["report"])

    npdev_cli.resolve_split_model = composed
    npdev_cli._classify_model_change_report = lambda *args: answer("migration")
    npdev_cli.load_model_xref = lambda *args: answer("xref")
    npdev_cli._run_authoring_gate = lambda *args, **more: answer("gate")
    npdev_cli._pack_diff_report = lambda *args: answer("pack")
    npdev_cli.write_or_print_json = lambda value, output: printed.append(value)

    out = {}
    for case in cases:
        if case["tool"] != "impact":
            continue
        folder, main = Path(case["folder"]), case["main"]
        current_case[:] = [case]
        printed.clear()
        arguments = SimpleNamespace(baseline=str(folder / "baseline" / main), current=str(folder / "current" / main),
                                    of=case.get("of"), manifest=str(folder / "manifest.json") if case.get("manifest") else None,
                                    timeout=300, app=None, output=None)
        try:
            npdev_cli.run_impact(arguments)
        except ComposerRefused as problem:
            out[case["id"]] = {"problem": str(problem), "anyWording": True}
            continue
        except (Failed, npdev_cli.CliError) as problem:
            out[case["id"]] = {"problem": str(problem)}
            continue
        out[case["id"]] = {"report": shown(printed[0], folder)}
    return out


def shown(value, folder: Path):
    """The paths of this computer, the way the converted tools show them (baseline/model.json)."""
    if isinstance(value, str):
        real = str(folder.resolve())
        for start in (str(folder), real):
            for separator in (os.sep, "/"):
                if start + separator in value:
                    value = value.replace(start + separator, "").replace("\\", "/")
        return value
    if isinstance(value, list):
        return [shown(one, folder) for one in value]
    if isinstance(value, dict):
        return {key: shown(one, folder) for key, one in value.items()}
    return value


# ---------------------------------------------------------------- run

def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--no-build", action="store_true", help="use what the last build left")
    parser.add_argument("--combined", action="store_true", help="the one-file build with the validator")
    parser.add_argument("--recorded", type=int, default=500, help="how many of the validator parity's test models to change")
    parser.add_argument("--per-model", type=int, default=2, help="changes for each test model and each split copy")
    options = parser.parse_args()
    sys.stdout.reconfigure(encoding="utf-8")

    out = build_root() / "gradle" / "npdev-portable-change"
    parity, work = out / "parity", out / "parity" / "work"
    jar = build_root() / "gradle" / "npdev-generator" / "generator" / "ai-tools" / "npdev-ai-tools.jar"
    if not options.no_build:
        gradle(DSL, MODULE, "packageChange", *(["-Pcombined"] if options.combined else []))
        gradle(GENERATOR, GENERATOR, ":generator:aiToolsJar")
    bundle = out / ("combined/dist/npdev-combined.js" if options.combined else "root/dist/npdev-change.js")
    for needed in (bundle, jar):
        if not needed.is_file():
            sys.exit(f"FAIL: {needed} does not exist; run without --no-build")

    shutil.rmtree(work, ignore_errors=True)
    work.mkdir(parents=True)
    recorded = build_root() / "gradle" / "npdev-portable-validator" / "root" / "parity" / "test-models"
    cases = make_cases(work, recorded, options)
    everything = [{"id": c["id"], "tool": c["tool"], "args": c["args"]} for c in cases.cases if c["tool"] != "impact"]
    everything += extra_java(cases.cases)
    (parity / "java-cases.json").write_text(json.dumps(everything), encoding="utf-8")
    (parity / "cases.json").write_text(json.dumps(cases.cases), encoding="utf-8")
    print(f"{cases.pairs} pairs of models, {len(cases.cases)} questions; asking Java", flush=True)

    expected = parity / "expected.ndjson"
    empty = work / "no-pack-cache"
    command = ["java", "-Djava.security.manager=allow", f"-Dnpdev.pack.cache.root={empty}", "-Dnpdev.pack.mirrors=",
               "-Duser.language=en", "-Duser.country=US", "-Dfile.encoding=UTF-8", "-cp", str(jar),
               str(MODULE / "parity" / "ExpectedChange.java"), str(parity / "java-cases.json"), str(expected)]
    if subprocess.run(command, cwd=parity).returncode:
        sys.exit("FAIL: the Java reference did not finish")
    java = {one["id"]: one for one in map(json.loads, expected.read_text(encoding="utf-8").split("\n")[:-1])}
    impacts = parity / "impact-expected.json"
    impacts.write_text(json.dumps(python_impacts(cases.cases, java)), encoding="utf-8")

    print("asking JavaScript", flush=True)
    done = subprocess.run(["node", str(MODULE / "parity" / "compare.js"), str(bundle), str(parity / "cases.json"),
                           str(expected), str(impacts), str(parity / "differences.ndjson")], capture_output=True, text=True,
                          encoding="utf-8")
    if done.returncode:
        sys.exit(f"FAIL: compare.js\n{done.stderr[-3000:]}")
    result = json.loads(done.stdout.strip().splitlines()[-1])
    failed = False
    for tool, total in result["totals"].items():
        print(json.dumps({"tool": tool, **total}))
        failed |= total["different"] > 0 or total["reports"] < total["cases"] // 2
    for line in result["unexpected"][:20]:
        print("UNEXPECTED:", json.dumps(line, ensure_ascii=False)[:600])
    failed |= bool(result["unexpected"])
    if cases.pairs < FEWEST_PAIRS:
        print(f"FAIL: only {cases.pairs} pairs; expected at least {FEWEST_PAIRS} (run the validator parity first: it records "
              "the test models)")
        failed = True
    size = bundle.stat().st_size
    print(f"{bundle.name}: {size} bytes")
    print(("FAIL" if failed else "PASS") + f": change parity, {cases.pairs} pairs; differences in {parity / 'differences.ndjson'}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
