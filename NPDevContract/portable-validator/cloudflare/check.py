#!/usr/bin/env python3
"""Does the Cloudflare version answer like the validation service and the MCP server on a computer?

    python NPDevContract/portable-validator/cloudflare/check.py                    # service.js and knowledge.js against the Python ones
    python NPDevContract/portable-validator/cloudflare/check.py --url <address>    # also asks a running copy, local or online

Run build.py first. Exit 0 when everything matches.
"""
from __future__ import annotations

import argparse
import contextlib
import io
import json
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from build import CHANGE_TOOLS, FROM_SERVER, FROM_SERVICE, REPO, folder, npdev_cli, online_schema, server, service
import pack_lint  # noqa: E402 -- build.py put NPDevMcp on the path

SAMPLES = sorted((REPO / "NPDevSamples").glob("*/Input/model.json"))
ASK = """
const [validator, service] = [require('./npdev-validator.js'), require('./service.js')], fs = require('fs');
const cases = JSON.parse(fs.readFileSync(0, 'utf8'));
console.log(JSON.stringify(cases.map(([text, options]) => {
  let report = null, relocked = false;
  try {
    const m = JSON.parse(text), several = typeof m.files === 'object' && service.bundle(m.model, m.files);
    if (several) ({ report, relocked } = service.check(validator, several.files, several.main));
    else report = service.check(validator, { 'model.json': m.model && Object.keys(m).length === 1 ? JSON.stringify(m.model) : text }, 'model.json').report;
  } catch {}
  return [report && { ...report, relocked }, service.validate(validator, text, options)];
})));
"""


def in_several_files() -> list:
    """(model, the other files) of every sample that is split."""
    out = []
    for path in SAMPLES:
        files = {str(one.relative_to(path.parent)).replace("\\", "/"): one.read_text(encoding="utf-8")
                 for one in sorted([*path.parent.rglob("*.json"), *path.parent.glob("npdev.lock")]) if one != path}
        model = path.read_text(encoding="utf-8")
        if service.missing_files({"model.json": model}, "model.json"):
            out.append((json.loads(model), {name: json.loads(text) for name, text in files.items()}))
    return out


def split_cases() -> list:
    out = []
    for model, files in in_several_files():
        named = service.missing_files({"model.json": json.dumps(model)}, "model.json")
        fewer = {name: content for name, content in files.items() if name != named[-1]}
        inside = {"Shop/" + name: content for name, content in {**files, "model.json": model}.items()}
        broken = {**files, named[0]: '{"concepts": [}'}
        typed = json.loads(json.dumps(files).replace('"string"', '"no-such-type"'))
        out += [{"model": model, "files": files}, {"model": json.dumps(model), "files": {".\\" + n: json.dumps(c) for n, c in files.items()}},
                {"files": inside}, {"model": model, "files": {n: c for n, c in files.items() if n != "npdev.lock"}}, {"model": model, "files": fewer}, {"model": model, "files": {}}, {"model": model, "files": broken},
                {"model": model, "files": typed}]
    whole = {"namespace": "x", "dslVersion": "3.0.0", "version": "1.0", "concepts": []}
    out += [{"files": files} for files in ({}, {"a.json": {}}, {"a/model.json": whole, "b/model.json": whole}, {"model.json": "{"}, {"model.json": "[]"})]
    out += [{"model": whole, "files": {name: {}}} for name in ("../a.json", "a/../../b.json", "C:/a.json", "a./b.json", "a\n.json", "", "x/../a.json")]
    return [(json.dumps(one), {}) for one in [*out, {"model": whole, "files": {"a.json": 5}}, {"files": 5}]]


def cases() -> list:
    out = []
    for path in SAMPLES:
        text = path.read_text(encoding="utf-8")
        broken = json.loads(text)
        broken.pop("version", None)
        for concept in broken.get("concepts", []):
            for field in concept.get("fields", []):
                field["type"] = "no-such-type"
        out += [(text, {}), (json.dumps(broken), {}), (json.dumps(broken), {"maxDiagnostics": 2, "severity": "error"}),
                (json.dumps({"model": json.loads(text)}), {"maxDiagnostics": 1})]
    return out + [(text, {}) for text in ('{"a": 1,\n  "b": }', "", "[1]", "7", '{"model": 3}', '{"namespace":')]


def answers(asked: list) -> list:
    run = subprocess.run(["node", "-e", ASK], input=json.dumps(asked), capture_output=True, text=True, encoding="utf-8",
                         cwd=folder() / "cloudflare", check=True)
    return json.loads(run.stdout)


def compare(asked: list, answered: list) -> int:
    wrong = 0
    for (text, options), (report, answer) in zip(asked, answered):
        if answer["status"] == "rejected":
            try:
                service.parse_body(text)
                expected = {"status": "accepted"}
            except service.Rejection as refusal:
                expected = service.rejected_payload(refusal.code, refusal.message, **refusal.extra)
            same = all(answer.get(k) == expected.get(k) for k in ("status", "code", "summary", "diagnostics", "truncated"))
            same = same and set(answer) - {"line", "column"} == set(expected) - {"line", "column"}
        else:
            model, files, main = service.parse_body(text)
            report = pack_lint.merge_into_report(report, pack_lint.lint_model(model, files, main))
            expected = service.build_service_response(report, max_diagnostics=options.get("maxDiagnostics", 50),
                                                      severity=options.get("severity", "all"))
            expected["nextStep"] += service.RELOCKED if report["relocked"] else ""
            expected["nextStep"] += service.missing_note(report, files or {"model.json": json.dumps(model)}, main)
            same = {**answer, "service": 0} == {**expected, "service": 0}
        if not same:
            wrong += 1
            print("DIFFERENT:", text[:80].replace("\n", " "), "\n  here  ", json.dumps(answer)[:300], "\n  python", json.dumps(expected)[:300])
    # Every split sample is valid when all its files arrive, however they are named; compare() alone would accept two equal errors.
    split = list(zip(asked, answered))[len(cases()):][:8 * len(in_several_files())]
    for at, (_, (_, answer)) in enumerate(split):
        if at % 8 < 4 and answer["status"] not in ("passed", "warning"):  # the first four of each eight send every file, the fourth without npdev.lock
            wrong += 1
            print("WRONG: a whole model in several files is refused:", split[at][0][0][:80], json.dumps(answer)[:500])
    print(f"{len(asked) - wrong} of {len(asked)} answers equal to validation_service.py")
    return wrong


CALL = """
const validator = require('./npdev-validator.js'), knowledge = require('./knowledge.js'), service = require('./service.js'), fs = require('fs');
const known = JSON.parse(fs.readFileSync('knowledge.txt', 'utf8'));
const withLock = (question, files) => {
  const texts = service.bundle(undefined, files).files, first = validator[question](texts, 'model.json');
  return first.problem ? validator[question](service.withLock(validator, texts, 'model.json', first.problem) ?? texts, 'model.json') : first;
};
const DO = { graph: ([m]) => validator.modelGraph(m), filesGraph: ([f]) => withLock('filesGraph', f), compose: ([f]) => withLock('composeFiles', f), validate: ([m]) => validator.validateModel(m), names: () => knowledge.names };
console.log(JSON.stringify(JSON.parse(fs.readFileSync(0, 'utf8')).map(([name, given]) =>
  DO[name] ? DO[name](given) : knowledge.call(name, given, validator, known))));
"""


def here(calls: list) -> list:
    """What knowledge.js answers, in Node."""
    run = subprocess.run(["node", "-e", CALL], input=json.dumps(calls), capture_output=True, text=True, encoding="utf-8",
                         cwd=folder() / "cloudflare", check=True)
    return json.loads(run.stdout)


def value(text: str) -> object:
    try:
        return json.loads(text)
    except ValueError:
        return text


def printed(command, path: Path) -> str:
    out = io.StringIO()
    with contextlib.redirect_stdout(out):
        command(argparse.Namespace(model=str(path), output=None, json=True, human=False, diagram=None))
    report = json.loads(out.getvalue())
    del report["model"]  # the path on this computer
    return json.dumps(report)


def questions(known: dict) -> list:
    """Every topic, schema and pack, and searches made of the titles and texts of what there is to find."""
    sections = [s for g in known["guides"] for s in g["sections"]]
    items, fixes = known["capabilities"]["items"], known["fixes"]
    messages = [m for _, answer in answers([(text, {}) for text, _ in cases()[1::8]]) for m in answer["diagnostics"][:6]]
    messages += [{"message": example["message"]} for fix in fixes for example in fix["examples"]]
    codes = [*known["explanations"]["codes"]][:4] + ["B5", "nothing_like_this", "validation.semantic.nothing"]
    asked = [("npdev_docs", {}), ("npdev_docs", {"topic": "nope"}), ("npdev_docs", {"query": "zzqx"}), ("npdev_list_schemas", {})]
    asked += [("npdev_docs", {"topic": t}) for t in [*(g["id"] for g in known["guides"]), *(s["id"] for s in sections), "Flow"]]
    asked += [("npdev_docs", {"query": s["title"], "limit": 1 + i % 5}) for i, s in enumerate(sections)]
    asked += [("npdev_core_context", {"variant": v}) for v in ("full", "compact")]
    asked += [(tool, {"schema_name": n}) for n in [*known["schemas"], "db.definition", "model.schema", "nope"]
              for tool in ("npdev_get_schema", "npdev_get_constrained_schema") if (tool, n) not in NOT_ON_A_COMPUTER]
    asked += [("npdev_search_examples", {"query": c["title"]}) for c in known["examples"][::6]]
    asked += [("npdev_check_support", {"feature": f}) for i in items[::25] for f in (i["id"], i["title"])] + [("npdev_check_support", {"feature": "zzqx"})]
    asked += [("npdev_search_fix", {k: m[k] for k in ("message", "path", "concept", "field") if m.get(k)}) for m in messages]
    asked += [("npdev_search_fix", {"message": code}) for code in codes]
    asked += [("npdev_pack_search", {"need": line.split("|")[4], "limit": 3}) for line in known["packs"]["lines"]]
    asked += [("npdev_pack_search", {"need": "customers and sales", "area": "sales"}), ("npdev_pack_search", {"need": "zzqx"})]
    return asked + [("npdev_pack_card", {"id": i}) for i in [*known["packs"]["cards"], "sale", "zzqx", "Not An Id"]]


# The pack schema and its constrained form are offered online only.
NOT_ON_A_COMPUTER = {("npdev_get_schema", "pack"), ("npdev_get_constrained_schema", "pack"), ("npdev_get_constrained_schema", "config")}


def on_this_computer(name: str, given: dict) -> dict:
    said = server.TOOL_HANDLERS[name](given)
    return {"text": said["content"][0]["text"], "isError": said["isError"]}


def only_descriptions_cut(full: object, online: object) -> bool:
    """The schema online is the repository's, except for "description" texts cut short."""
    if isinstance(full, dict):
        return isinstance(online, dict) and list(full) == list(online) and all(
            online[key] == value or (key == "description" and isinstance(value, str) and online[key].endswith(" ...")
                                     and value.startswith(online[key][:-4])) or only_descriptions_cut(value, online[key])
            for key, value in full.items())
    if isinstance(full, list):
        return isinstance(online, list) and len(full) == len(online) and all(map(only_descriptions_cut, full, online))
    return full == online


# Two small models for the change tools. Their reports are compared with the Java by NPDevContract/portable-change/parity/run.py;
# here only that the service asks them right: each side, in one file or in several, and an answer that is known.
def note(version: str, *more: dict) -> dict:
    return {"namespace": "x", "dslVersion": "3.0.0", "version": version, "concepts": [
        {"name": "Note", "fields": [{"name": "id", "type": "uuid", "id": True, "required": True}, *more]}]}


BEFORE, AFTER = note("1.0.0"), note("1.0.1", {"name": "body", "type": "string"})
SPLIT = {"current": {**AFTER, "concepts": [{"$ref": "note.json"}]}, "currentFiles": {"note.json": AFTER["concepts"][0]}}
CHANGES = [
    ("npdev_migration_diff", {"baseline": BEFORE, "current": AFTER}, '"classification":"SAFE_ADDITIVE"'),
    ("npdev_migration_diff", {"baseline": BEFORE, **SPLIT}, '"classification":"SAFE_ADDITIVE"'),
    ("npdev_author_diff_gate", {"previous": BEFORE, "submitted": AFTER}, '"AUTHORING_MANIFEST_MISSING"'),
    ("npdev_impact", {"baseline": BEFORE, "current": AFTER}, '"schemaVersion":"npdev-impact-report.v1"'),
]


def compare_knowledge() -> int:
    known = json.loads((folder() / "cloudflare" / "knowledge.txt").read_text(encoding="utf-8"))
    pairs, wrong = [], 0
    for name, text in known["schemas"].items():
        if len(text) >= 150_000:
            wrong += 1
            print("WRONG: too large for a tool result on claude.ai (about 150,000 characters): schema", name, len(text))
    with tempfile.TemporaryDirectory(prefix="npdev-check-") as place:
        room = Path(place)
        (room / "cards").mkdir()
        (room / "l0.txt").write_text("\n".join(known["packs"]["lines"]), encoding="utf-8")
        for pack, card in known["packs"]["cards"].items():
            (room / "cards" / f"{pack}.json").write_text(card, encoding="utf-8")
        server._catalog_dir = lambda: room

        def tried(arguments: list, timeout: int = 600, env: "dict | None" = None) -> dict:
            """The command line without starting it: `why` in this process, and a validation by the converted validator."""
            out = io.StringIO()
            if arguments[0] == "why":
                with contextlib.redirect_stdout(out):
                    code = npdev_cli.run_why(argparse.Namespace(token=arguments[1], json=True))
                return {"exitCode": code, "stdout": out.getvalue()}
            return {"exitCode": 0, "stdout": json.dumps(here([("validate", [Path(arguments[2]).read_text(encoding="utf-8")])])[0])}

        server.run_cli = tried
        for name, given in questions(known):
            expected = on_this_computer(name, given)
            if name == "npdev_get_schema" and not expected["isError"]:
                expected["text"] = online_schema(expected["text"])
            pairs.append((name, given, expected))

        models = [path for path in SAMPLES if '"$ref"' not in path.read_text(encoding="utf-8")]
        graphs = here([("graph", [path.read_text(encoding="utf-8")]) for path in models])
        for at, (path, found) in enumerate(zip(models, graphs)):
            model, graph = json.loads(path.read_text(encoding="utf-8")), room / f"graph-{at}.json"
            for name, command in (("npdev_inspect_app", npdev_cli.inspect_app), ("npdev_inspect_bonds", npdev_cli.inspect_bonds)):
                pairs.append((name, {"model": model}, {"text": printed(command, path), "isError": False}))
            if "graph" not in found:
                continue
            graph.write_text(json.dumps(found["graph"]), encoding="utf-8")
            for node in found["graph"]["nodes"][:12]:
                pairs.append(("npdev_graph_explain", {"model": model, **node}, on_this_computer("npdev_graph_explain", {"graph_path": str(graph), **node})))
            for concept in model.get("concepts", [])[:2]:
                intent = {"intent": f"{concept['name']} concept with a list"}
                pairs.append(("npdev_graph_reuse", {"model": model, **intent}, on_this_computer("npdev_graph_reuse", {"graph_path": str(graph), **intent})))
                small = room / f"model-{at}.json"
                small.write_text(json.dumps(model), encoding="utf-8")
                for more in ({}, {"javaHook": {"class": "x.Y"}}, {"fields": [{"name": "id", "type": 5}]}):
                    given = {**intent, "proposal": {"name": "Special" + concept["name"], **more}}
                    if at < 6 or not more:
                        pairs.append(("npdev_author_tier", {"model": model, **given}, on_this_computer(
                            "npdev_author_tier", {"graph_path": str(graph), "app_model_path": str(small), **given})))
        for at, (model, files) in enumerate(in_several_files()):  # against the computer's answer about the same model made into one file
            texts = {"model.json": model, **files}
            composed, found = here([("compose", [texts]), ("filesGraph", [texts])])
            one, graph = room / f"composed-{at}.json", room / f"composed-graph-{at}.json"
            whole = {key: value for key, value in composed["model"].items() if key not in ("modules", "packs")}  # their content is in it
            one.write_text(json.dumps(whole), encoding="utf-8")
            graph.write_text(json.dumps(found["graph"]), encoding="utf-8")
            for name, command in (("npdev_inspect_app", npdev_cli.inspect_app), ("npdev_inspect_bonds", npdev_cli.inspect_bonds)):
                pairs.append((name, {"model": model, "files": files}, {"text": printed(command, one), "isError": False}))
            for node in found["graph"]["nodes"][::len(found["graph"]["nodes"]) // 4 + 1]:
                pairs.append(("npdev_graph_explain", {"model": model, "files": files, **node},
                              on_this_computer("npdev_graph_explain", {"graph_path": str(graph), **node})))
            intent = {"intent": "a customer order"}
            pairs.append(("npdev_graph_reuse", {"model": model, "files": files, **intent},
                          on_this_computer("npdev_graph_reuse", {"graph_path": str(graph), **intent})))
            pairs.append(("npdev_graph_reuse", {"model": model, **intent}, {"text": "a file is missing", "isError": True}))
        for proposal in ({"name": "A"}, {"name": "A", "implementation": {}}):
            given = {"intent": "a thing", "proposal": proposal}
            pairs.append(("npdev_author_tier", given, on_this_computer("npdev_author_tier", given)))

    counts: dict = {}
    for (name, given, expected), got in zip(pairs, here([(name, given) for name, given, _ in pairs])):
        text = expected["text"]
        if name == "npdev_author_tier":
            text = re.sub("no (graph_path|app_model_path) given", "no model given", text).replace("graph_path/app_model_path", "model")
        left, right = value(got["text"]), value(text)
        if name == "npdev_list_schemas":
            left["specialCaseNames"].pop("pack")
            right.pop("directory")
        # A refusal names files of a computer there; that both refuse is what counts.
        same = got["isError"] == expected["isError"] and (got["isError"] or left == right)
        counts.setdefault(name, [0, 0])[same] += 1
        if not same:
            wrong += 1
            if counts[name][0] <= 3:
                print("DIFFERENT:", name, json.dumps(given)[-160:], "\n  here  ", got["text"][:500], "\n  python", text[:500])
    print(f"{len(pairs) - wrong} of {len(pairs)} answers equal to NPDevMcp/server.py:",
          ", ".join(f"{name[6:]} {good}" for name, (_, good) in sorted(counts.items())))
    app = json.loads(here([("npdev_app_context", {"model": {"concepts": []}, "schema_name": "custom-panel"})])[0]["text"])
    missing = {*FROM_SERVER, *FROM_SERVICE, *CHANGE_TOOLS} - {"npdev_validate"} ^ set(here([("names", [])])[0])
    if missing or not isinstance(app.get("constrainedSchema"), dict):
        print("WRONG: the tools offered and the tools answered differ:", missing or "npdev_app_context")
        wrong += 1
    for (name, given, wanted), got in zip(CHANGES, here([(name, given) for name, given, _ in CHANGES])):
        if got["isError"] or wanted not in got["text"]:
            wrong += 1
            print("WRONG:", name, "did not answer", wanted, got["text"][:500])
    full = (REPO / "NPDevContract" / "schemas" / "model.schema.json").read_text(encoding="utf-8")
    if not only_descriptions_cut(json.loads(full), json.loads(known["schemas"]["model"])):
        wrong += 1
        print("WRONG: the model schema online differs from the repository's in more than shorter descriptions")
    print(f"ok    {len(CHANGES)} change questions; the model schema online has {len(known['schemas']['model'])} characters")
    return wrong


GITHUB = """
const validator = require('./npdev-validator.js'), service = require('./service.js'), github = require('./github.js'), knowledge = require('./knowledge.js');
const RAW = 'https://raw.githubusercontent.com/', asked = [];
const pack = (id, more) => JSON.stringify({ pack: id, dslVersion: '3.0.0', version: '1.0.0', concepts: [{ name: id === 'a' ? 'Alpha' : 'Beta', fields: [{ name: 'id', type: 'uuid', id: true, required: true }] }], ...more });
const from = (address) => 'git+https://github.com/' + address;
const web = {
  'me/one/refs/tags/a-1/packs/a/pack.json': pack('a', { concepts: [{ $ref: './parts/alpha.json' }], packs: [{ pack: 'b', version: '^1.0.0', from: from('me/two@main') }] }),
  'me/one/refs/tags/a-1/packs/a/parts/alpha.json': JSON.parse(pack('a')).concepts[0],
  'me/two/refs/heads/main/pack.json': pack('b'),
  'me/bare/refs/tags/v1/pack.json': pack('a', { packs: [{ pack: 'b', version: '^1.0.0' }] }),
  'me/gap/refs/tags/v1/pack.json': pack('a', { concepts: [{ $ref: 'gone.json' }] }),
  'me/loop/refs/tags/v1/pack.json': pack('a', Object.fromEntries([...Array(60)].map((_, i) => ['x' + i, { $ref: 'f' + i + '.json' }]))),
};
for (let i = 0; i < 60; i++) web['me/loop/refs/tags/v1/f' + i + '.json'] = {};
const get = async (url) => {
  asked.push(url);
  const found = url.startsWith(RAW) ? web[decodeURIComponent(url.slice(RAW.length))] : undefined;
  return new Response(typeof found === 'string' ? found : JSON.stringify(found ?? ''), { status: found === undefined ? 404 : 200 });
};
const model = (...addresses) => ({ namespace: 'x', dslVersion: '3.0.0', version: '1.0', packs: addresses.map((one, i) => (one.$ref ? one : { from: one })),
  concepts: [{ name: 'Own', fields: [{ name: 'id', type: 'uuid', id: true, required: true }] }] });
const one = from('me/one.git//packs/a@a-1'), said = [];
const expect = (what, ok, detail) => { if (!ok) said.push('WRONG: ' + what + ': ' + JSON.stringify(detail).slice(0, 900)); };
(async () => {
  const valid = (answer) => answer.status === 'passed' || answer.status === 'warning';
  const run = async (given) => service.validate(validator, await github.bodyWithPacks(service, typeof given === 'string' ? given : JSON.stringify(given), get), {});
  const both = await run(model(one));
  expect('a pack, its file, and the pack it names', valid(both) && both.nextStep.includes('2 packs were read from GitHub'), both);
  expect('wrapped as {model}', valid(await run({ model: model(one) })), 'refused');
  expect('beside a pack that came in files, with a lock of its own', valid(await run({ model: model({ $ref: 'packs/b/pack.json' }, from('me/bare@v1')), files: { 'packs/b/pack.json': pack('b'), 'npdev.lock': '{}' } })), 'refused');
  expect('in a folder', valid(await run({ files: { 'Shop/model.json': model(one) } })), 'refused');
  const bare = await run(model(from('me/bare@v1')));
  expect('a pack that needs another', bare.status === 'failed' && bare.nextStep.includes('packs/b/pack.json'), bare);
  for (const [address, reason] of [['me/none@v1', 'no public pack.json'], ['me/gap@v1', 'gone.json'], ['me/loop@v1', 'too many files']]) {
    const answer = await run(model(from(address)));
    expect(address, answer.status === 'failed' && answer.nextStep.includes('Not read from GitHub') && answer.nextStep.includes(reason), answer);
  }
  const seen = asked.length;
  for (const other of [from('me/one//packs/../a@a-1'), from('me/..//a@a-1'), 'git+https://gitlab.com/me/one@a-1', 'git+ssh://git@github.com/me/one@a-1', 'git+https://github.com.evil.org/me/one@a-1', 'git+https://github.com@evil.org/me/one@a-1', 'oci://ghcr.io/me/one:1']) {
    const answer = await run(model(other));
    expect(other, answer.status === 'failed' && asked.length === seen, [answer, asked.slice(seen)]);
  }
  expect('only GitHub is asked', asked.every((url) => url.startsWith(RAW)), asked);
  const whole = await github.withPacks(service, { model: model(one) }, get), app = knowledge.call('npdev_inspect_app', { model: undefined, ...whole }, validator, {});
  expect('the other tools', !app.isError && app.text.includes('Beta'), app);
  // A change with packs from GitHub on both sides, and the validator again after it: both live in one file.
  const sides = await knowledge.withSidePacks(github, 'npdev_migration_diff',
    { baseline: model(from('me/two@main')), current: { ...model(one), version: '1.1' } }, get);
  const change = knowledge.call('npdev_migration_diff', sides, validator, {});
  expect('a change with packs from GitHub', !change.isError && change.text.includes('"classification":"SAFE_ADDITIVE"'), change);
  expect('a validation after a change', valid(await run(model(one))), 'refused');
  console.log(JSON.stringify(said));
})();
"""


def check_github() -> int:
    """Packs named by a GitHub address, against a GitHub made up here."""
    run = subprocess.run(["node", "-e", GITHUB], capture_output=True, text=True, encoding="utf-8", cwd=folder() / "cloudflare")
    wrong = json.loads(run.stdout) if run.returncode == 0 else [run.stderr[-1500:]]
    print("\n".join(wrong) or "ok    packs named by a GitHub address")
    return len(wrong)


def check_packs() -> int:
    """pack.js against the Python checks of a pack.json."""
    return subprocess.run([sys.executable, "-B", str(Path(__file__).with_name("check_pack.py"))]).returncode


def check_lint() -> int:
    return subprocess.run([sys.executable, "-B", str(Path(__file__).with_name("check_lint.py"))]).returncode


# worker.js with Cloudflare's own parts left out: which status each address gets before anything is validated.
WORKER = """
const fs = require('fs');
const code = fs.readFileSync(process.argv[1], 'utf8').replace(/^import .*$/gm, '')
  .replace('export default', 'const front =').replace('export class', 'class');
const front = new Function('DurableObject', 'service', code + '; return front;')(class {}, { rejected: () => ({}) });
const env = { VALIDATOR: { idFromName: () => 0, get: () => ({ fetch: async () => ({ status: 200 }) }) } };
Promise.all(JSON.parse(fs.readFileSync(0, 'utf8')).map(async (path) =>
  (await front.fetch(new Request('http://x' + path, { method: 'POST', body: '{}' }), env)).status))
  .then((all) => console.log(JSON.stringify(all)));
"""


def check_worker() -> int:
    expected = {"/mcp": 200, "/mcp/": 200, "/api/validate": 200, "/mcp/x": 404, "/other": 404}
    run = subprocess.run(["node", "-e", WORKER, str(Path(__file__).with_name("worker.js"))], input=json.dumps(list(expected)),
                         capture_output=True, text=True, encoding="utf-8")
    got = dict(zip(expected, json.loads(run.stdout))) if run.returncode == 0 else run.stderr[-500:]
    print("ok    the addresses of the online service" if got == expected else f"WRONG: the addresses of the online service: {got}")
    return int(got != expected)


def ask(url: str, body: "str | None" = None, method: "str | None" = None,
        headers: "dict | None" = None) -> "tuple[int, str, int]":
    request = urllib.request.Request(url, data=None if body is None else body.encode("utf-8"), method=method,
                                     headers={"Content-Type": "application/json", "User-Agent": "npdev-check", **(headers or {})})
    started = time.monotonic()
    try:
        with urllib.request.urlopen(request, timeout=60) as answer:
            status, text = answer.status, answer.read().decode("utf-8")
    except urllib.error.HTTPError as refused:
        status, text = refused.code, refused.read().decode("utf-8", "replace")
    return status, text, int((time.monotonic() - started) * 1000)


def live(base: str) -> int:
    base, wrong = base.rstrip("/"), 0

    def expect(what: str, ok: bool, detail: object) -> None:
        nonlocal wrong
        wrong += not ok
        print("ok   " if ok else "WRONG", what, "" if ok else str(detail)[:400])

    def rpc(method: str, params: "dict | None" = None, number: "int | None" = 1) -> "tuple[int, dict, int]":
        message = {"jsonrpc": "2.0", "method": method, **({"params": params} if params else {}), **({"id": number} if number else {})}
        status, text, ms = ask(base + "/mcp", json.dumps(message))
        try:
            return status, json.loads(text or "{}"), ms
        except ValueError:
            return status, {"notJson": text[:300]}, ms

    status, text, _ = ask(base + "/")
    expect("the page", status == 200 and "npdev-validator.js" in text and "NPDev model validator" in text, (status, text[:200]))
    status, text, _ = ask(base + "/npdev-validator.js")
    expect("the validator file", status == 200 and len(text) > 1_000_000, (status, len(text)))
    status, text, _ = ask(base + "/api/validate")
    expect("GET is refused", status == 405, (status, text))
    status, text, _ = ask(base + "/nothing-here")
    expect("an unknown address", status == 404, (status, text))
    status, answer, _ = rpc("initialize", {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "check", "version": "1"}})
    expect("initialize", answer.get("result", {}).get("protocolVersion") == "2025-06-18", answer)
    status, answer, _ = rpc("notifications/initialized", number=None)
    expect("a notification gets 202", status == 202, (status, answer))
    for version, right in (("2025-06-18", 200), ("2026-07-28", 400)):
        status, text, _ = ask(base + "/mcp", '{"jsonrpc":"2.0","method":"tools/list","id":1}', headers={"MCP-Protocol-Version": version})
        expect(f"protocol header {version}: {right}", status == right and ('"tools"' in text if right == 200 else "-32000" in text),
               (status, text[:200]))
    status, text, _ = ask(base + "/mcp", '{"jsonrpc":"2.0","method":"initialize","id":1,"params":{"protocolVersion":"2026-07-28"}}',
                          headers={"MCP-Protocol-Version": "2026-07-28"})
    expect("initialize with a newer header still negotiates", status == 200 and '"protocolVersion"' in text, (status, text[:200]))
    status, answer, _ = rpc("tools/list")
    listed = {tool["name"] for tool in answer.get("result", {}).get("tools", [])}
    expect(f"{len(listed)} tools", listed == {*FROM_SERVER, *FROM_SERVICE, *CHANGE_TOOLS}, answer)
    # A model in one file, that the graph tools can read: with any other they only answer an error.
    model = next(model for model in (json.loads(path.read_text(encoding="utf-8")) for path in SAMPLES)
                 if model.get("concepts") and "graph" in here([("graph", [json.dumps(model)])])[0])
    name = model["concepts"][0]["name"]
    split_model, split_files = max(in_several_files(), key=lambda one: len(one[1]))
    calls = [("npdev_docs", {}), ("npdev_docs", {"topic": "concepts/2"}), ("npdev_docs", {"query": "who can see which rows"}),
             ("npdev_core_context", {}), ("npdev_core_context", {"variant": "full"}), ("npdev_list_schemas", {}),
             ("npdev_get_schema", {"schema_name": "model"}), ("npdev_get_constrained_schema", {"schema_name": "custom-panel"}),
             ("npdev_search_examples", {"query": "cascade delete"}), ("npdev_search_fix", {"message": "unknown capability persistance"}),
             ("npdev_check_support", {"feature": "file upload"}), ("npdev_pack_search", {"need": "sell products"}),
             ("npdev_pack_card", {"id": "sales"}), ("npdev_inspect_app", {"model": model}), ("npdev_inspect_bonds", {"model": json.dumps(model)}),
             ("npdev_app_context", {"model": model}), ("npdev_graph_explain", {"model": model, "name": name, "kind": "concept"}),
             ("npdev_graph_reuse", {"model": model, "intent": name}), ("npdev_pack_card", {"id": "zzqx"}),
             ("npdev_author_tier", {"model": model, "intent": "a loyalty card", "proposal": {"name": "LoyaltyCard"}})]
    split = {"model": split_model, "files": split_files}
    calls += [("npdev_inspect_app", split), ("npdev_app_context", split), ("npdev_graph_reuse", {**split, "intent": "a customer order"}),
              ("npdev_author_tier", {**split, "intent": "a loyalty card", "proposal": {"name": "LoyaltyCard"}})]
    calls += [(tool, given) for tool, given, _ in CHANGES[1:]]
    for (tool, given), expected in zip(calls, here(calls)):
        status, answer, ms = rpc("tools/call", {"name": tool, "arguments": given})
        got = answer.get("result", {})
        expect(f"{tool}: {len(expected['text'])} characters, {ms} ms", expected["isError"] == (given.get("id") == "zzqx") and
               got == {"content": [{"type": "text", "text": expected["text"]}], "isError": expected["isError"]}, (status, answer))
    status, answer, _ = rpc("tools/call", {"name": "npdev_generate", "arguments": {}})
    expect("a tool that needs a computer is unknown", answer.get("error", {}).get("code") == -32602, answer)
    # One file per call, and at most 30 heavy calls a minute (this function makes 29): the smallest and the largest of the
    # one-file samples.
    texts = [path.read_text(encoding="utf-8") for path in SAMPLES]
    whole = sorted((len(text), text, answer) for text, (_, answer) in zip(texts, answers([(text, {"maxDiagnostics": 20}) for text in texts]))
                   if answer["status"] in ("passed", "warning"))
    broken = '{"namespace": "x", "concepts": 5}'
    asked = [(text, answer) for _, text, answer in whole[:4] + whole[-4:]] + [(broken, answers([(broken, {"maxDiagnostics": 20})])[0][1])]
    times = []
    for number, (text, expected) in enumerate(asked, 1):
        status, answer, ms = rpc("tools/call", {"name": "npdev_validate", "arguments": {"model": text}})
        got = answer.get("result", {}).get("structuredContent", {})
        times.append(str(ms))
        expect(f"npdev_validate {number} of {len(asked)}: {expected['status']}, {len(text) // 1024} KB, {ms} ms",
               {**got, "service": 0} == {**expected, "service": 0}, (status, answer))
    for files, right in ((split_files, ("passed", "warning")), ({}, ("failed",))):
        status, answer, ms = rpc("tools/call", {"name": "npdev_validate", "arguments": {"model": split_model, "files": files}})
        got = answer.get("result", {}).get("structuredContent", {})
        expect(f"a model in {len(split_files) + 1} files, {len(files) + 1} sent: {got.get('status')}, {ms} ms",
               got.get("status") in right and bool(files) != ("did not arrive" in got["nextStep"]), (status, answer))
    public = {"namespace": "x", "dslVersion": "3.0.0", "version": "1.0", "concepts": [], "packs": [
        {"from": f"git+https://github.com/MarceloGiazzon/NPR.git//packs/{pack}@{pack}-{version}"}
        for pack, version in (("contacts", "2.0.0"), ("products", "2.0.0"))]}
    for what, message in (("npdev_validate", {"model": public}), ("npdev_inspect_app", {"model": public})):
        status, answer, ms = rpc("tools/call", {"name": what, "arguments": message})
        got = answer.get("result", {})
        expect(f"{what}: a model with 2 packs on GitHub, {ms} ms", got.get("isError") is False and
               (what != "npdev_validate" or got["structuredContent"]["status"] in ("passed", "warning")), (status, answer))
    # The same two public packs on both sides of a change.
    status, answer, ms = rpc("tools/call", {"name": "npdev_migration_diff",
                                            "arguments": {"baseline": public, "current": {**public, "version": "1.1"}}})
    got = answer.get("result", {})
    expect(f"npdev_migration_diff: models with 2 packs on GitHub, {ms} ms", got.get("isError") is False
           and '"classification":"METADATA_ONLY"' in got["content"][0]["text"], (status, answer))
    pack = (REPO / "NPDevContract" / "packs" / "contacts" / "pack.json").read_text(encoding="utf-8")
    status, answer, ms = rpc("tools/call", {"name": "npdev_validate", "arguments": {"model": pack}})
    got = answer.get("result", {}).get("structuredContent", {})
    expect(f"a pack.json alone: {got.get('status')}, {ms} ms", got.get("kind") == "pack" and got.get("status") in ("passed", "warning"), (status, answer))
    status, text, ms = ask(base + "/api/validate", '{"a": 1,\n  "b": }')
    expect("broken JSON says where", status == 422 and json.loads(text).get("line") == 2, (status, text))
    print(f"validation times in ms, network included: {' '.join(times)}")
    return wrong


def check_pack_findings() -> int:
    """A pack.json checked alone gets the lint findings that a model gets, as validation_service.py gives them."""
    good = json.loads((REPO / "NPDevContract" / "packs" / "contacts" / "pack.json").read_text(encoding="utf-8"))
    flawed = json.loads(json.dumps(good))
    flawed["concepts"][0]["access"] = {"read": "true", "write": "$user.roles.contains('Writer') && ownerId == $user.id"}
    packs = [good, flawed]
    wrong = 0
    for pack, (_, answer) in zip(packs, answers([(json.dumps(pack), {}) for pack in packs])):
        expected = [(d["code"], d["path"], d["message"]) for d in pack_lint.lint_model(pack)]
        got = [(d["code"], d["path"], d["message"]) for d in answer["diagnostics"] if d.get("layer") == "lint"]
        fine = answer.get("kind") == "pack" and answer["status"] in (("failed",) if expected else ("passed", "warning"))
        if got != expected or not fine:
            wrong += 1
            print("WRONG: a pack checked alone:", answer.get("status"), json.dumps(got)[:300], "\n  python", json.dumps(expected)[:300])
    if not pack_lint.lint_model(flawed):
        wrong += 1
        print("WRONG: the flawed pack has no lint finding in Python, so this check proves nothing")
    print("ok    lint findings about a pack.json checked alone" if not wrong else f"{wrong} wrong about a pack.json checked alone")
    return wrong


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--url", help="address of a running copy, for example https://npdev-validator.<account>.workers.dev")
    options = parser.parse_args()
    asked = cases() + split_cases()
    with ThreadPoolExecutor(5) as pool:  # each part is a process of its own
        others = [pool.submit(one) for one in (check_packs, check_lint)]
        parts = [pool.submit(answers, asked[at::3]) for at in range(3)]
        wrong = compare_knowledge()
        answered = [None] * len(asked)
        for at, part in enumerate(parts):
            answered[at::3] = part.result()
    wrong += (compare(asked, answered) + check_github() + check_worker() + check_pack_findings() + sum(one.result() for one in others)
              + (live(options.url) if options.url else 0))
    print("PASS" if not wrong else f"FAIL: {wrong} wrong")
    return 1 if wrong else 0


if __name__ == "__main__":
    sys.exit(main())
