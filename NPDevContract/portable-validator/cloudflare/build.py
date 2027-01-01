#!/usr/bin/env python3
"""Lay out the Cloudflare version of the validation service, ready for `npx wrangler deploy`.

    python NPDevContract/portable-validator/cloudflare/build.py

Needs the two generated files (scripts/quality/run-validator-parity.py builds both; or the Gradle tasks packageValidator of
NPDevContract/portable-validator and packageChange -Pcombined of NPDevContract/portable-change) and PyYAML.
Reads the public pack catalog from the internet; everything else comes from this repository, which is public too. Nothing is sent.
Output: <build root>/gradle/npdev-portable-validator/cloudflare/.
"""
from __future__ import annotations

import copy
import json
import os
import shutil
import subprocess
import sys
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]
sys.path[:0] = [str(REPO / "NPDevMcp"), str(REPO / "NPDevCli")]
import doc_library  # noqa: E402
import npdev_cli  # noqa: E402
import npdev_why  # noqa: E402
import server  # noqa: E402
import validation_service as service  # noqa: E402

PUBLIC_PACKS = "https://raw.githubusercontent.com/MarceloGiazzon/NPR/main/catalog/"
INSTRUCTIONS = (
    "NPDev turns a JSON model into a running business application. To explain NPDev or answer questions about it: npdev_docs. "
    "To write a model.json: read npdev_core_context once, look for a ready pack (npdev_pack_search) and a similar example "
    "(npdev_search_examples), and after every change call npdev_validate with the whole model. Before changing the model of an app that already has data: npdev_impact with the model as it was and as it will be. A model split into several files: pass model.json as `model` and the other files in `files`. A pack that the model names by `from` in a public GitHub repository is read from there: do not send it. For an error you do not "
    "understand: npdev_search_fix. Fix errors, ignore warnings unless asked. Stop when status is passed or warning. Generating "
    "and running the app happens on the person's computer (npdev_docs topic getting-started)."
)
# Everything in NPDevMcp/server.py that needs no computer. The others generate, build, run or write files.
# npdev_validate_structural is left out too: here npdev_validate already is the fast one.
FROM_SERVICE = ("npdev_core_context", "npdev_validate", "npdev_search_fix", "npdev_check_support")
FROM_SERVER = ("npdev_docs", "npdev_search_examples", "npdev_pack_search", "npdev_pack_card", "npdev_list_schemas", "npdev_get_schema",
               "npdev_get_constrained_schema", "npdev_inspect_app", "npdev_inspect_bonds", "npdev_app_context", "npdev_graph_explain",
               "npdev_graph_reuse", "npdev_author_tier")
MODEL = {"description": "The whole model.json, as a JSON object (or a string holding the JSON).",
         "oneOf": [{"type": "object"}, {"type": "string"}]}
FROM_GITHUB = " A pack that `from` names in a public GitHub repository is read from there: leave it out."
FILES = {**service.FILES_ARGUMENT, "description": service.FILES_ARGUMENT["description"] + FROM_GITHUB}
PATHS = {"model_path", "graph_path", "app_model_path"}  # on a computer; here the model itself comes in the call
DESCRIPTIONS = {
    "npdev_graph_explain": "Why does this element of the model exist? What references it and what it references.",
    "npdev_graph_reuse": "What in this model would I reuse for this intent? Ranks its elements by keyword overlap with free text, "
                         "with each candidate's connections. Keyword match only: an empty result means no name matched.",
    "npdev_author_tier": "Ranks reuse > specialization > new concept > untrusted extension for something you are about to add, "
                         "with reasons. Without `model` the first two are reported skipped.",
    "npdev_author_diff_gate": "AI Authoring Contract check: the changed model against the previous one and a manifest -- removals "
                              "declared or renamedFrom-marked, no rename bundled with a shape change, version increased, no "
                              "undeclared access/invariant/sensitive change. For manifest.previousModelSha256, call once without "
                              "the manifest and copy previousModelSha256 from the report.",
}
# The tools about a change: two models in the call, compared by the same Java (NPDevContract/portable-change).
CHANGE_TOOLS = {"npdev_migration_diff": ("baseline", "current"), "npdev_author_diff_gate": ("previous", "submitted"),
                "npdev_impact": ("baseline", "current")}
SCHEMA_BUDGET = 135_000  # claude.ai cuts a tool result near 150,000 characters


def folder() -> Path:
    configured = os.environ.get("NPDEV_BUILD_ROOT", "").strip()
    return (Path(configured) if configured else REPO.parent / "Build") / "gradle" / "npdev-portable-validator"


def text_of(answer: dict) -> str:
    if answer["isError"]:
        sys.exit(f"FAIL: {answer['content'][0]['text']}")
    return answer["content"][0]["text"]


def small(text: str) -> str:
    return json.dumps(json.loads(text), ensure_ascii=False, separators=(",", ":"))


def cut(text: str, limit: int) -> str:
    """The first sentences of a long description, ending in " ..." when something was left out."""
    if len(text) <= limit:
        return text
    head = text[:limit]
    end = max(head.rfind(". "), head.rfind("; "))
    return (head[:end + 1] if end > limit // 3 else head.rsplit(" ", 1)[0]) + " ..."


def shorter(node: object, limit: int) -> object:
    """A schema with its long "description" texts cut. Nothing else changes; values that a model is compared with are kept."""
    if isinstance(node, list):
        return [shorter(one, limit) for one in node]
    if not isinstance(node, dict):
        return node
    return {key: value if key in ("const", "enum", "default", "examples")
            else cut(value, limit) if key == "description" and isinstance(value, str) else shorter(value, limit)
            for key, value in node.items()}


def online_schema(text: str) -> str:
    """A schema as the service gives it: compact and, when it would not fit in one answer, with its long descriptions cut.
    Descriptions are notes for people: cutting them changes nothing about which models are valid."""
    out = small(text)
    for limit in (600, 500, 400, 300, 200, 100):
        if len(out) <= SCHEMA_BUDGET:
            break
        out = json.dumps(shorter(json.loads(text), limit), ensure_ascii=False, separators=(",", ":"))
    return out


def tools() -> list[dict]:
    listed = {tool["name"]: tool for tool in service.remote_tools_list() if tool["name"] in FROM_SERVICE}
    listed["npdev_validate"] = copy.deepcopy(listed["npdev_validate"])
    listed["npdev_validate"]["inputSchema"]["properties"]["files"] = FILES
    listed["npdev_validate"]["description"] += " The packs that a pack needs go in `files`, each as packs/<id>/pack.json."
    for tool in server.TOOLS:
        name = tool["name"]
        if name not in FROM_SERVER:
            continue
        given = tool["inputSchema"]["properties"]
        properties = {key: value for key, value in given.items() if key not in PATHS | {"refresh"}}
        required = [key for key in tool["inputSchema"].get("required", []) if key not in PATHS]
        if PATHS & set(given):
            properties = {"model": MODEL, "files": FILES, **properties}
            required = required if name == "npdev_author_tier" else ["model", *required]
        listed[name] = {**tool, "description": DESCRIPTIONS.get(name, tool["description"]),
                        "inputSchema": {"type": "object", "properties": properties, **({"required": required} if required else {})}}
    listed["npdev_get_schema"]["description"] += " The longest descriptions of the model schema are cut: npdev_docs has each keyword."
    for name, sides in CHANGE_TOOLS.items():
        tool = next(tool for tool in server.TOOLS if tool["name"] == name)
        given, properties = tool["inputSchema"]["properties"], {}
        what = "model.json or pack.json" if name == "npdev_impact" else "model.json"
        for side in sides:
            properties[side] = {**MODEL, "description": f"The {side} {what}, whole, as a JSON object (or a string holding the JSON)."}
            properties[f"{side}Files"] = {**FILES, "description": f"Only when the {side} model is split: its other files, "
                                          "as `files` of npdev_validate."}
        if "manifest" in given:
            properties["manifest"] = {"type": "object", "description": "A npdev-authoring-submission.v1 manifest."}
        if "of" in given:
            properties["of"] = given["of"]
        listed[name] = {**tool, "description": DESCRIPTIONS.get(name, tool["description"]),
                        "inputSchema": {"type": "object", "properties": properties, "required": list(sides)}}
    order = dict.fromkeys(("npdev_docs", *FROM_SERVICE, *FROM_SERVER, *CHANGE_TOOLS))
    return [listed[name] for name in order]


def download(name: str) -> str:
    for attempt in range(4):
        try:
            request = urllib.request.Request(PUBLIC_PACKS + name, headers={"User-Agent": "npdev-build"})
            with urllib.request.urlopen(request, timeout=30) as answer:
                return answer.read().decode("utf-8")
        except OSError as problem:
            if attempt == 3:
                sys.exit(f"FAIL: the public pack catalog did not answer ({PUBLIC_PACKS}{name}): {problem}")
            time.sleep(2 * attempt + 1)
    raise AssertionError("unreachable")


def public_packs() -> dict:
    """The catalog of the public pack repository as it is now: never a pack that people cannot fetch."""
    lines = [line for line in download("l0.txt").splitlines() if line.count("|") >= 5]
    ids = [line.split("|")[0] for line in lines]
    with ThreadPoolExecutor(8) as pool:
        cards = dict(zip(ids, pool.map(lambda pack: small(download(f"cards/{pack}.json")), ids)))
    return {"lines": lines, "cards": cards}


def run_script(script: str, *arguments: str) -> None:
    done = subprocess.run([sys.executable, "-B", str(REPO / script), *arguments], cwd=REPO, capture_output=True, text=True,
                          encoding="utf-8")
    if done.returncode:
        sys.exit(f"FAIL: {script}\n{done.stdout[-1500:]}{done.stderr[-1500:]}")


def schemas() -> dict:
    contract, ai = REPO / "NPDevContract" / "schemas", server.schema_dir()
    names = sorted(path.name[:-len(".schema.json")] for path in ai.glob("*.schema.json"))
    plain = {name: (contract / f"{name}.schema.json").read_text(encoding="utf-8") for name in ("model", "pack", "config")}
    for name in names:
        plain.setdefault(name, text_of(server.tool_get_schema({"schema_name": name})))
    run_script("scripts/ai/derive_constrained_schemas.py", *names)
    listed = json.loads(text_of(server.tool_list_schemas({})))
    del listed["directory"]
    listed["specialCaseNames"]["pack"] = "the pack.json schema, for a reusable pack"
    return {
        "schemas": {name: online_schema(text) for name, text in plain.items()},
        "constrainedSchemas": {name: small(text_of(server.tool_get_constrained_schema({"schema_name": name}))) for name in names},
        "schemaList": listed,
        "schemaAliases": {**server.SCHEMA_ALIASES, **dict.fromkeys(server.CANONICAL_MODEL_NAMES, "model"),
                          **dict.fromkeys(server.CANONICAL_CONFIG_NAMES, "config")},
    }


def index(name: str) -> dict:
    return json.loads((server.build_root() / "npdev-ai" / name).read_text(encoding="utf-8"))


def knowledge() -> dict:
    with ThreadPoolExecutor(4) as pool:  # each script writes files of its own
        built = [pool.submit(run_script, f"scripts/ai/{name}.py") for name in ("build_rag_index", "build_knowledge")]
        packs = pool.submit(public_packs)
        for one in (*built, packs):
            one.result()
    capabilities = index("capabilities.json")
    if len(capabilities["items"]) < 50:
        sys.exit("FAIL: the list of known limits is empty; install PyYAML (pip install pyyaml) and run this again")
    return {
        "guides": doc_library.library(),
        "onlineDocs": doc_library.ONLINE_DOCS,
        "context": {variant: text_of(server.tool_core_context({"variant": variant, "refresh": True})) for variant in ("full", "compact")},
        **schemas(),
        "examples": index("rag-index.json")["chunks"],
        "fixes": index("failure-index.json")["signatures"],
        "capabilities": {"items": capabilities["items"], "cards": capabilities["cards"]},
        "boundaries": npdev_cli._load_accepted_boundaries(),
        "explanations": json.loads(npdev_why.DATA_FILE.read_text(encoding="utf-8")),
        "packs": packs.result(),
        "appContextNote": "Place AFTER npdev_core_context. Extend these concepts/flows, don't duplicate them; "
                          "npdev_validate before generating. " + server.CANONICAL_HINT,
    }


def main() -> int:
    validator = folder() / "root" / "packages" / "npm" / "npdev-validator.js"
    # For chat AIs the validator and the change tools are one file (NPDevContract/portable-change -Pcombined).
    both = folder().parent / "npdev-portable-change" / "combined" / "dist" / "npdev-combined.js"
    for needed in (validator, both):
        if not needed.is_file():
            sys.exit(f"FAIL: {needed} does not exist; build it with scripts/quality/run-validator-parity.py")
    out = folder() / "cloudflare"
    public = out / "public"
    public.mkdir(parents=True, exist_ok=True)
    for name in ("worker.js", "service.js", "lint.js", "pack.js", "github.js", "knowledge.js", "wrangler.jsonc"):
        shutil.copy2(HERE / name, out / name)
    shutil.copy2(both, out / validator.name)  # the public page, below, keeps the smaller validator alone
    facts = {"protocolVersions": list(service.MCP_SUPPORTED_VERSIONS), "instructions": INSTRUCTIONS, "tools": tools()}
    (out / "facts.json").write_text(json.dumps(facts, ensure_ascii=False), encoding="utf-8")
    (out / "knowledge.txt").write_text(json.dumps(knowledge(), ensure_ascii=False, separators=(",", ":")), encoding="utf-8")

    page = (REPO / "NPDevMcp" / "static" / "validate.html").read_text(encoding="utf-8")
    scripts = '<script src="npdev-validator.js"></script>\n<script src="lint.js"></script>\n<script src="pack.js"></script>\n<script src="service.js"></script>\n<script src="github.js"></script>\n<script>\n(function () {'
    if page.count("<script>\n(function () {") != 1:
        sys.exit("FAIL: validate.html changed; the place for the validator's scripts was not found")
    (public / "index.html").write_text(page.replace("<script>\n(function () {", scripts), encoding="utf-8")
    shutil.copy2(validator, public / validator.name)
    for name in ("lint.js", "pack.js", "service.js", "github.js"):
        shutil.copy2(HERE / name, public / name)
    (public / "_headers").write_text(
        "/*\n  Content-Security-Policy: default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'unsafe-inline'; "
        "connect-src *; base-uri 'none'; form-action 'none'\n  X-Content-Type-Options: nosniff\n  Referrer-Policy: no-referrer\n",
        encoding="utf-8")
    print(f"OK: {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
