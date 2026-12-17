"""Freeze the slice of the Render, Neon and GitHub OpenAPI documents that `npdev host deploy --api` talks to.

The fake cloud servers of the tests (npdev_host_cloud) validate EVERY request against these frozen files, so the fakes stand on the
providers' own contract and not on anybody's memory. The full documents are too big for the repository (GitHub alone is 14 MB), so
this keeps only the operations listed in OPERATIONS plus every component they reach through `$ref`, and drops `example`/`examples`
(validation never reads them). SOURCES.json records where each file came from, when, and the sha256 of the full original.

Run by hand when a provider changes its API (needs the internet; the tests never do):

    python -I NPDevCli/tests/fixtures/host_cloud/freeze_specs.py [--from-dir DIR_WITH_render.json_neon.json_github.json]
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import sys
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent

SOURCES = {
    "render": "https://api-docs.render.com/v1.0/openapi/render-public-api-1.json",
    "neon": "https://neon.com/api_spec/release/v2.json",
    "github": "https://raw.githubusercontent.com/github/rest-api-description/main/descriptions/api.github.com/api.github.com.json",
}

# (path, method) pairs the orchestration needs. Anything not listed here is NOT in the fixtures, so a fake that serves it cannot validate it.
OPERATIONS = {
    "render": [
        ("/owners", "get"),                                    # list workspaces: discover ownerId
        ("/services", "get"), ("/services", "post"),           # find by name (idempotence), create
        ("/services/{serviceId}", "get"), ("/services/{serviceId}", "patch"), ("/services/{serviceId}", "delete"),
        ("/services/{serviceId}/suspend", "post"), ("/services/{serviceId}/resume", "post"),
        ("/services/{serviceId}/env-vars", "get"), ("/services/{serviceId}/env-vars", "put"),
        ("/services/{serviceId}/deploys", "get"), ("/services/{serviceId}/deploys", "post"),
        ("/services/{serviceId}/deploys/{deployId}", "get"),   # wait for `live`
    ],
    "neon": [
        ("/projects", "get"), ("/projects", "post"),
        ("/projects/{project_id}", "get"), ("/projects/{project_id}", "delete"),
        ("/projects/{project_id}/recover", "post"),
        ("/projects/{project_id}/connection_uri", "get"),
        ("/projects/{project_id}/operations/{operation_id}", "get"),
    ],
    "github": [
        ("/user", "get"),                                      # who owns the token
        ("/user/repos", "post"),                               # path B: create the repository
        ("/repos/{owner}/{repo}", "get"), ("/repos/{owner}/{repo}", "delete"),
    ],
}


def _resolve(doc: dict, ref: str):
    node = doc
    for part in ref.lstrip("#/").split("/"):
        part = part.replace("~1", "/").replace("~0", "~")
        node = node[int(part)] if isinstance(node, list) else node[part]
    return node


def _inline_foreign(node, doc: dict):
    """A $ref that points outside #/components/ (Render has a few, into #/paths/...) cannot be carried over as a component: inline it."""
    if isinstance(node, dict):
        ref = node.get("$ref")
        if isinstance(ref, str) and ref.startswith("#/") and not ref.startswith("#/components/"):
            return _inline_foreign(_resolve(doc, ref), doc)
        return {k: _inline_foreign(v, doc) for k, v in node.items()}
    if isinstance(node, list):
        return [_inline_foreign(v, doc) for v in node]
    return node


def _strip(node, in_properties: bool = False):
    """Drop example/examples, but never a property that is itself NAMED `example` (children of a `properties` map)."""
    if isinstance(node, dict):
        return {k: _strip(v, False if in_properties else k == "properties")
                for k, v in node.items() if in_properties or k not in ("example", "examples")}
    if isinstance(node, list):
        return [_strip(v) for v in node]
    return node


def _collect_refs(node, found: set[str]) -> None:
    if isinstance(node, dict):
        for k, v in node.items():
            if k == "$ref" and isinstance(v, str):
                found.add(v)
            else:
                _collect_refs(v, found)
    elif isinstance(node, list):
        for v in node:
            _collect_refs(v, found)


def freeze(doc: dict, operations: list[tuple[str, str]]) -> dict:
    paths: dict[str, dict] = {}
    for path, method in operations:
        item = doc["paths"].get(path)
        if not item or method not in item:
            raise SystemExit(f"{path} {method.upper()} is not in the document any more: the provider changed its API")
        entry = paths.setdefault(path, {k: v for k, v in item.items() if k in ("parameters", "summary", "description")})
        entry[method] = item[method]
    paths = _inline_foreign(paths, doc)
    components: dict[str, dict] = {}
    pending: set[str] = set()
    _collect_refs(paths, pending)
    done: set[str] = set()
    while pending:
        ref = pending.pop()
        if ref in done or not ref.startswith("#/"):
            continue
        done.add(ref)
        parts = ref.split("/")
        if parts[1] != "components" or len(parts) < 4:
            raise SystemExit(f"unsupported $ref {ref}: only #/components/<section>/<name>[/...] is frozen")
        section, name = parts[2], parts[3]      # a pointer deeper than the component (…/X/properties/y) keeps the WHOLE component X
        target = _inline_foreign(_resolve(doc, "/".join(parts[:4])), doc)
        components.setdefault(section, {})[name] = target
        _collect_refs(target, pending)
    if "securitySchemes" in doc.get("components", {}):
        components["securitySchemes"] = doc["components"]["securitySchemes"]
    out = {"openapi": doc["openapi"], "info": doc["info"], "servers": doc.get("servers", []), "paths": paths, "components": components}
    if "security" in doc:
        out["security"] = doc["security"]
    return _strip(out)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--from-dir", type=Path, help="read render.json, neon.json and github.json from here instead of downloading")
    args = ap.parse_args()
    sources: dict[str, dict] = {}
    for name, url in SOURCES.items():
        if args.from_dir:
            raw = (args.from_dir / f"{name}.json").read_bytes()
        else:
            with urllib.request.urlopen(url, timeout=120) as response:   # noqa: S310 - fixed https URLs above
                raw = response.read()
        doc = json.loads(raw)
        frozen = freeze(doc, OPERATIONS[name])
        text = json.dumps(frozen, indent=1, sort_keys=True, ensure_ascii=False) + "\n"
        (HERE / f"{name}.openapi.json").write_text(text, encoding="utf-8", newline="\n")
        sources[name] = {
            "url": url,
            "retrievedAt": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "fullDocumentSha256": hashlib.sha256(raw).hexdigest(),
            "fullDocumentBytes": len(raw),
            "specVersion": doc["info"].get("version"),
            "operations": [f"{m.upper()} {p}" for p, m in OPERATIONS[name]],
            "frozenBytes": len(text.encode("utf-8")),
        }
        print(f"{name}: {len(raw)} -> {len(text)} bytes, {len(OPERATIONS[name])} operations, {len(frozen['components'].get('schemas', {}))} schemas")
    (HERE / "SOURCES.json").write_text(json.dumps(sources, indent=2, ensure_ascii=False) + "\n", encoding="utf-8", newline="\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
