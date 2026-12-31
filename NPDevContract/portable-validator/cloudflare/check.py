#!/usr/bin/env python3
"""Does the Cloudflare version answer like the validation service on a computer?

    python NPDevContract/portable-validator/cloudflare/check.py                    # service.js against validation_service.py
    python NPDevContract/portable-validator/cloudflare/check.py --url <address>    # also asks a running copy, local or online

Run build.py first. Exit 0 when everything matches.
"""
from __future__ import annotations

import argparse
import json
import subprocess
import sys
import time
import urllib.error
import urllib.request

from build import REPO, folder, service

SAMPLES = sorted((REPO / "NPDevSamples").glob("*/Input/model.json"))
ASK = """
const [validator, service] = [require('./npdev-validator.js'), require('./service.js')], fs = require('fs');
const cases = JSON.parse(fs.readFileSync(0, 'utf8'));
console.log(JSON.stringify(cases.map(([text, options]) => {
  let report = null; try { const m = JSON.parse(text); report = validator.validateModel(m.model && Object.keys(m).length === 1 ? JSON.stringify(m.model) : text); } catch {}
  return [report, service.validate(validator, text, options)];
})));
"""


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


def compare() -> int:
    asked, wrong = cases(), 0
    for (text, options), (report, answer) in zip(asked, answers(asked)):
        if answer["status"] == "rejected":
            try:
                service.parse_model_text(text)
                expected = {"status": "accepted"}
            except service.Rejection as refusal:
                expected = service.rejected_payload(refusal.code, refusal.message, **refusal.extra)
            same = all(answer.get(k) == expected.get(k) for k in ("status", "code", "summary", "diagnostics", "truncated"))
            same = same and set(answer) - {"line", "column"} == set(expected) - {"line", "column"}
        else:
            expected = service.build_service_response(report, max_diagnostics=options.get("maxDiagnostics", 50),
                                                      severity=options.get("severity", "all"))
            same = {**answer, "service": 0} == {**expected, "service": 0}
        if not same:
            wrong += 1
            print("DIFFERENT:", text[:80].replace("\n", " "), "\n  here  ", json.dumps(answer)[:300], "\n  python", json.dumps(expected)[:300])
    print(f"{len(asked) - wrong} of {len(asked)} answers equal to validation_service.py")
    return wrong


def ask(url: str, body: "str | None" = None, method: "str | None" = None) -> "tuple[int, str, int]":
    request = urllib.request.Request(url, data=None if body is None else body.encode("utf-8"), method=method,
                                     headers={"Content-Type": "application/json", "User-Agent": "npdev-check"})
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
    status, answer, _ = rpc("tools/list")
    expect("three tools", len(answer.get("result", {}).get("tools", [])) == 3, answer)
    status, answer, _ = rpc("tools/call", {"name": "npdev_core_context", "arguments": {}})
    expect("the authoring context", len(answer.get("result", {}).get("content", [{}])[0].get("text", "")) > 5000, answer)
    # One file per call, and at most 30 calls a minute: the smallest, the largest and some in between of the one-file samples.
    texts = [path.read_text(encoding="utf-8") for path in SAMPLES]
    whole = sorted((len(text), text, answer) for text, (_, answer) in zip(texts, answers([(text, {"maxDiagnostics": 20}) for text in texts]))
                   if answer["status"] in ("passed", "warning"))
    broken = '{"namespace": "x", "concepts": 5}'
    asked = [(text, answer) for _, text, answer in whole[:6] + whole[-6:]] + [(broken, answers([(broken, {"maxDiagnostics": 20})])[0][1])]
    times = []
    for number, (text, expected) in enumerate(asked, 1):
        status, answer, ms = rpc("tools/call", {"name": "npdev_validate", "arguments": {"model": text}})
        got = answer.get("result", {}).get("structuredContent", {})
        times.append(str(ms))
        expect(f"npdev_validate {number} of {len(asked)}: {expected['status']}, {len(text) // 1024} KB, {ms} ms",
               {**got, "service": 0} == {**expected, "service": 0}, (status, answer))
    status, text, ms = ask(base + "/api/validate", '{"a": 1,\n  "b": }')
    expect("broken JSON says where", status == 422 and json.loads(text).get("line") == 2, (status, text))
    print(f"validation times in ms, network included: {' '.join(times)}")
    return wrong


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--url", help="address of a running copy, for example https://npdev-validator.<account>.workers.dev")
    options = parser.parse_args()
    wrong = compare() + (live(options.url) if options.url else 0)
    print("PASS" if not wrong else f"FAIL: {wrong} wrong")
    return 1 if wrong else 0


if __name__ == "__main__":
    sys.exit(main())
