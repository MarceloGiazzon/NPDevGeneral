#!/usr/bin/env python3
"""Offline check of a sample-app seed BEFORE the replay: the server's 422s found in about 10 seconds instead of after ~7 minutes.

It dry-runs the whole app through Mockuper (`run` without --apply, `--cache-only`: no token, no network, no workshop lock; the AI cache of
`<root>/seed-work/<app>/cache-work` must be complete, i.e. the relay says NOTHING PENDING) and looks at every request body the replay WOULD send
(the POST and every lifecycle PUT):

  VIOLATED   a pack invariant of type `expression` (inherited ones through `specializes` included) is false for a body     -> HTTP 422 invariant_failed
  SCHEMA     a value breaks the app's own api-docs: date-time / date format, enum, maxLength, minimum                       -> HTTP 422 schema_validation
  BOND-SCOPE a POST made by a non-admin identity fills a reference to ANOTHER pack's concept                               -> HTTP 422 bond_target_not_found
             (the fix is `as {"<table>": {"admin": 1}}` in the override)

usage:  python -B scripts/ai/seed_invariant_check.py <app-id> [--root WORKSHOP] [--providers FILE] [--override FILE] [--keep]

Needs `$NPDEV_MOCKUPER_CMD` (else `mockuper` on PATH) and a providers file (default: the Mockuper project's providers.yaml, see $NPDEV_MOCKUPER_HOME). The override defaults to `<root>/seed-overrides/<app>.json`, applied exactly as `npdev pack
workshop seed` applies it. Exit 0 = nothing found, 1 = something found, 2 = the dry run itself failed (usually an incomplete cache: run the relay's
next dump round). Limits: fields the server computes are absent (read as null) and an expression that calls a method is skipped and counted.
"""
from __future__ import annotations

import argparse
import glob
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from collections import Counter
from pathlib import Path

sys.dont_write_bytecode = True
CLI_DIR = Path(__file__).resolve().parents[2] / "NPDevCli"
ENV_CMD = "NPDEV_MOCKUPER_CMD"
DATE_TIME = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}")   # [0-9] classes, not the digit shorthand: its text next to a colon reads as a drive letter to the portable-tooling scan
DATE = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")


def _version_key(path: str):
    return tuple(int(part) if part.isdigit() else 0 for part in re.split(r"[.\-]", Path(path).parent.name))


def load_packs(root: Path) -> dict[str, dict]:
    """{pack id: pack.json} -- the highest version of every pack in the workshop."""
    best: dict[str, tuple] = {}
    for found in glob.glob(str(root / "packs" / "*" / "*" / "*" / "pack.json")):
        pack = json.loads(Path(found).read_text(encoding="utf-8"))
        key = _version_key(found)
        if pack.get("pack") and (pack["pack"] not in best or key > best[pack["pack"]][0]):
            best[pack["pack"]] = (key, pack)
    return {name: pack for name, (_, pack) in best.items()}


def _inheritance(packs: dict[str, dict], own_of) -> dict:
    """{'pack__Concept': own_of(pack id, concept) merged with what the `specializes` parents declare (the child wins)}."""
    own, parent = {}, {}
    for pack_id, pack in packs.items():
        for concept in pack.get("concepts", []):
            key = f"{pack_id}__{concept['name']}"
            own[key] = own_of(pack_id, concept)
            if concept.get("specializes") and "::" in concept["specializes"]:
                parent_pack, parent_name = concept["specializes"].split("::", 1)
                parent[key] = f"{parent_pack}__{parent_name}"
    merged = {}
    for key in own:
        chain, current, seen = [], key, set()
        while current and current not in seen:
            seen.add(current)
            chain.append(own.get(current, [] if isinstance(own[key], list) else {}))
            current = parent.get(current)
        merged[key] = chain
    return merged


def load_invariants(packs: dict[str, dict]) -> dict[str, list[tuple]]:
    """{'pack__Concept': [(name, expression)]}, the inherited ones included."""
    chains = _inheritance(packs, lambda _p, c: [(i.get("name"), i["expr"]) for i in (c.get("invariants") or []) if i.get("expr")])
    return {key: [item for part in chain for item in part] for key, chain in chains.items()}


def load_refs(packs: dict[str, dict]) -> dict[str, dict[str, str]]:
    """{'pack__Concept': {field: the pack that owns the target}} for every `reference` field, parents included."""
    def own_refs(pack_id, concept):
        found = {}
        for field in concept.get("fields", []):
            target = (field.get("reference") or {}).get("target")
            if field.get("type") == "reference" and target:
                found[field["name"]] = target.split("::")[0] if "::" in target else pack_id
        return found

    chains = _inheritance(packs, own_refs)
    merged = {}
    for key, chain in chains.items():
        refs: dict[str, str] = {}
        for part in chain:
            for name, target in part.items():
                refs.setdefault(name, target)
        merged[key] = refs
    return merged


def translate(expression: str) -> str:
    """The pack expression language -> a Python expression (`&&`, `||`, `!`, `null`, `true`, `false`, single-quoted strings)."""
    text = re.sub(r"'([^']*)'", lambda m: repr(m.group(1)), expression)
    text = text.replace("&&", " and ").replace("||", " or ")
    text = re.sub(r"!(?!=)", " not ", text)
    for word, python in (("null", "None"), ("true", "True"), ("false", "False")):
        text = re.sub(rf"\b{word}\b", python, text)
    return text


class Row(dict):
    def __missing__(self, key):
        return None


def schema_problem(value, prop: dict) -> str | None:
    """What the server's schema_validation would say about this value, or None."""
    if value is None:
        return None
    if prop.get("format") == "date-time" and not (isinstance(value, str) and DATE_TIME.match(value)):
        return "must be an ISO datetime (YYYY-MM-DDTHH:MM:SS)"
    if prop.get("format") == "date" and not (isinstance(value, str) and DATE.match(value)):
        return "must be an ISO date (YYYY-MM-DD)"
    if prop.get("enum") and value not in prop["enum"]:
        return f"not in the enum {prop['enum']}"
    if isinstance(value, str) and prop.get("maxLength") and len(value) > prop["maxLength"]:
        return f"longer than maxLength {prop['maxLength']}"
    if isinstance(value, (int, float)) and not isinstance(value, bool) and prop.get("minimum") is not None and value < prop["minimum"]:
        return f"below minimum {prop['minimum']}"
    return None


def analyse(requests, invariants: dict, refs: dict, schemas: dict) -> dict:
    """Pure part: the request lines (dicts with table, method, body, as) -> what is wrong. Nothing here touches a file or a process."""
    bad, seen, skipped, bond, shape = Counter(), Counter(), Counter(), Counter(), Counter()
    example: dict = {}
    shape_example: dict = {}
    for request in requests:
        table, body = request["table"], request.get("body")
        if not isinstance(body, dict):
            continue
        if request.get("method") == "POST" and request.get("as") not in (None, "admin"):
            for field, target_pack in refs.get(table, {}).items():
                if body.get(field) and target_pack != table.split("__")[0]:
                    bond[(table, field, target_pack, request.get("as"))] += 1
        for field, prop in (schemas.get(table, {}).get("properties") or {}).items():
            why = schema_problem(body.get(field), prop)
            if why:
                shape[(table, field, why)] += 1
                shape_example.setdefault((table, field, why), body.get(field))
        for name, expression in invariants.get(table, []):
            seen[(table, name)] += 1
            try:
                holds = eval(translate(expression), {"__builtins__": {}}, Row(body))   # noqa: S307 (the pack's own expression, no builtins)
            except Exception:
                skipped[(table, name)] += 1
                continue
            if not holds:
                bad[(table, name)] += 1
                example.setdefault((table, name), {k: v for k, v in body.items() if k in expression or k == "status"})
    return {"bad": bad, "seen": seen, "skipped": skipped, "bond": bond, "shape": shape, "example": example, "shape_example": shape_example}


def report(found: dict, invariants: dict) -> list[str]:
    lines = []
    for (table, name), count in sorted(found["bad"].items()):
        expression = dict(invariants[table])[name]
        shown = json.dumps(found["example"][(table, name)], ensure_ascii=False)[:240]
        lines.append(f"VIOLATED {table}.{name}: {count} of {found['seen'][(table, name)]} requests | expr: {expression} | example: {shown}")
    for (table, field, why), count in sorted(found["shape"].items()):
        shown = json.dumps(found["shape_example"][(table, field, why)], ensure_ascii=False)[:120]
        lines.append(f"SCHEMA {table}.{field}: {count} value(s) {why} | example: {shown}")
    for (table, field, target_pack, who), count in sorted(found["bond"].items()):
        lines.append(f"BOND-SCOPE SUSPECT {table}.{field} -> pack {target_pack}: {count} POST(s) created by '{who}' fill a cross-pack FK; that identity may "
                     f"not read the target (HTTP 422 bond_target_not_found): give the table `as {{\"{table}\": {{\"admin\": 1}}}}`")
    if found["skipped"]:
        lines.append("skipped (could not evaluate): " + ", ".join(f"{t}.{n}={c}" for (t, n), c in sorted(found["skipped"].items()))[:600])
    lines.append(f"checked {sum(found['seen'].values())} invariant evaluations over {len(found['seen'])} (table, invariant) pairs; "
                 f"{len(found['bad'])} violated, {len(found['bond'])} bond-scope suspect(s), {len(found['shape'])} schema problem(s)")
    return lines


def _workshop_root(override: str | None) -> Path:
    if override:
        return Path(override).expanduser().resolve()
    sys.path.insert(0, str(CLI_DIR))
    import npdev_cli  # noqa: E402  (NPDevCli is not a package)
    import npdev_pack_workshop as workshop  # noqa: E402

    return workshop.workshop_root(npdev_cli)


def dry_run(app: str, root: Path, providers: str | None, override: str | None) -> tuple[Path | None, Path, subprocess.CompletedProcess]:
    """Apply the override to the work folder's draft in a scratch folder and run Mockuper over it, cache only. -> (requests.jsonl, scratch, process)"""
    sys.path.insert(0, str(CLI_DIR))
    import npdev_pack_seed as seed  # noqa: E402

    work = root / "seed-work" / app
    override_path = Path(override) if override else root / "seed-overrides" / f"{app}.json"
    overrides = json.loads(override_path.read_text(encoding="utf-8")) if override_path.is_file() else {}
    text = seed.apply_overrides((work / "mockuper.yaml").read_text(encoding="utf-8"), overrides)
    scratch = Path(tempfile.mkdtemp(prefix="seed-invcheck-"))
    (scratch / "mockuper.yaml").write_text(text, encoding="utf-8", newline="\n")
    command = (os.environ.get(ENV_CMD) or "mockuper").split()
    cmd = [*command, "run", "-c", str(scratch / "mockuper.yaml"), "--openapi", str(work / "api-docs.json"),
           "--cache-dir", str(work / "cache-work"), "--cache-only"]
    if not providers:   # an AI plan needs the providers even from the cache: the Mockuper project's own file, if it can be found
        try:
            home_file = seed.mockuper_home(command) / "providers.yaml"
            providers = str(home_file) if home_file.is_file() else None
        except seed.SeedRefused:
            providers = None
    if providers:
        cmd += ["--providers", providers]
    process = subprocess.run(cmd, cwd=scratch, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=900,
                             env={**os.environ, "PYTHONIOENCODING": "utf-8"})
    found = sorted(glob.glob(str(scratch / ".mockuper" / "runs" / "*" / "requests.jsonl")))
    return (Path(found[-1]) if found else None), scratch, process


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("app", help="the sample app's id, e.g. app-small-factory")
    parser.add_argument("--root", help="workshop root (default: $NPDEV_PACK_WORKSHOP, else Definitions/PackWorkshop next to the Build root)")
    parser.add_argument("--providers", help="a Mockuper providers file for the dry run (default: providers.yaml of the Mockuper project; the relay's providers.relay.yaml works too)")
    parser.add_argument("--override", help="an override file to test instead of <root>/seed-overrides/<app>.json")
    parser.add_argument("--keep", action="store_true", help="keep the scratch folder (its .mockuper/runs/*/requests.jsonl is the plan)")
    args = parser.parse_args(argv)
    root = _workshop_root(args.root)
    requests_file, scratch, process = dry_run(args.app, root, args.providers, args.override)
    if requests_file is None:
        print("DRY RUN FAILED exit", process.returncode)
        print((process.stderr or process.stdout)[-1500:])
        shutil.rmtree(scratch, ignore_errors=True)
        return 2
    packs = load_packs(root)
    schemas = json.loads((root / "seed-work" / args.app / "api-docs.json").read_text(encoding="utf-8"))["components"]["schemas"]
    invariants = load_invariants(packs)
    with requests_file.open(encoding="utf-8") as handle:
        found = analyse((json.loads(line) for line in handle if line.strip()), invariants, load_refs(packs), schemas)
    print("\n".join(report(found, invariants)))
    if args.keep:
        print(f"kept: {scratch}")
    else:
        shutil.rmtree(scratch, ignore_errors=True)
    return 1 if (found["bad"] or found["bond"] or found["shape"]) else 0


if __name__ == "__main__":
    sys.exit(main())
