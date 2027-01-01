#!/usr/bin/env python3
"""NPDev MCP server -- lets an external AI *drive* NPDev instead of guessing at its JSON.

A zero-dependency Model Context Protocol server (JSON-RPC 2.0 over stdio, newline-delimited)
that exposes the NPDev authoring pipeline as typed tools. It wraps the portable CLI
(NPDevCli/npdev_cli.py) and the canonical schemas, so an authoring agent can:

  - npdev_validate       : full structural + semantic validation -> typed diagnostic report
                           (the self-correction loop -- catches cross-reference errors at author
                           time, not build time)
  - npdev_validate_structural : the fast half of the above -- JSON-Schema shape only, no Gradle
  - npdev_inspect_app    : what concepts/flows/events already exist (avoid duplicating)
  - npdev_inspect_bonds  : bond/anchor/onDelete analysis + migration risks
  - npdev_get_schema     : exact grammar by name -- 'model' is the canonical model.json dialect,
                           the only one to author ('ai-model' = deprecated ai-model.v1 dialect)
  - npdev_get_constrained_schema : a schemas/ai grammar as a structured-output constraint
  - npdev_list_schemas   : discover available schemas
  - npdev_core_context   : the stable, prompt-cacheable authoring prefix (contract + canonical
                           value reference + golden models)
  - npdev_app_context    : the volatile per-app half -- what THIS app already contains
  - npdev_search_examples: retrieve real, working example snippets (RAG; reads the Phase 3 index)
  - npdev_search_fix      : given a validator diagnostic, retrieve precedent fixes by failure signature
  - npdev_pack_search    : find reusable packs by need -> L0 catalog lines (one line per pack, trust included)
  - npdev_pack_card      : the L1 card of one pack (what it provides, how to consume it, its main limit)
  - npdev_check_support   : is a feature a known gap/constraint/lifted boundary? (queries the ledger projection)
  - npdev_migration_diff : classify a schema change as safe-additive vs destructive
  - npdev_impact         : ONE change-preview report -- migration classification + xref usage + the
                           authoring diff-gate (model.json pair), or pack diff (pack.json pair)
  - npdev_test_model     : run the model's own tests (*.scenario.json) in seconds, with no generated app
  - npdev_generate       : run the real generator (slow/mutating -- gate in your client)
  - npdev_new_app        : create a new app folder (`npdev init`)
  - npdev_run            : npdev_build_and_run for an app folder, paths derived from it
  - npdev_build_and_run  : GENERATE + BUILD + BOOT + health-check in one call (Move 10 D1)
  - npdev_close_loop     : intent (manifest 'request') -> validated model -> generated app ->
                           runtime proof, in ONE call: diffGate -> validate -> classify ->
                           run+acceptance, stopping at the earliest refusal (P7.2 acceptance slice)
  - npdev_graph_reuse    : "what would I reuse for this intent" -- ranked over a generated app's
                           npdev/semantic-graph.json (P2.4 acceptance slice)
  - npdev_graph_explain  : "why does this element exist" -- its edges in that same graph
  - npdev_author_tier    : ranks reuse > specialization > new concept > untrusted extension for an
                           authoring intent and explains each choice (P7.1 acceptance slice)

Zero third-party deps on purpose: it runs under any Python 3.9+ with no install step, and is
deterministically testable by piping JSON-RPC frames to stdin.
"""

from __future__ import annotations

import difflib
import json
import os
import re
import subprocess
import sys
from pathlib import Path
from typing import Any

import doc_library

SERVER_NAME = "npdev-mcp"
SERVER_VERSION = "0.3.0"
# MCP revisions this server answers `initialize` with. The server implements only what every one of them
# shares for a tools-only stdio server (initialize, ping, tools/list, tools/call, notifications) plus the
# 2025-06-18+ tool fields (`title`, `outputSchema`, `structuredContent`) and the 2025-03-26+ `annotations`,
# all additive. A client asking for a version outside this tuple (or none) is answered with the latest one
# (spec lifecycle: "the server MUST respond with another protocol version it supports"); it then decides
# whether to continue. validation_service.py carries its own copy of the same pair (a test keeps them equal).
MCP_LATEST_VERSION = "2025-11-25"
MCP_SUPPORTED_VERSIONS = ("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")
# Kept for importers; no code path uses it any more (an absent protocolVersion now negotiates to the latest).
DEFAULT_PROTOCOL_VERSION = "2024-11-05"

# Share ONE signature normalizer with the offline builder (scripts/ai/failure_signatures.py) so
# an authored card signature and a live diagnostic normalize identically -- otherwise lookups miss.
_SCRIPTS_AI = Path(__file__).resolve().parents[1] / "scripts" / "ai"
if str(_SCRIPTS_AI) not in sys.path:
    sys.path.insert(0, str(_SCRIPTS_AI))
try:
    from failure_signatures import normalize as normalize_signature
except Exception:  # pragma: no cover - only if scripts/ai is absent
    normalize_signature = None


def repo_root() -> Path:
    env_root = os.environ.get("NPDEV_ROOT")
    if env_root:
        return Path(env_root).expanduser().resolve()
    # NPDevMcp/ sits directly under the repo root.
    return Path(__file__).resolve().parents[1]


def cli_path() -> Path:
    return repo_root() / "NPDevCli" / "npdev_cli.py"


def run_cli(args: list[str], timeout: int = 600, env: dict[str, str] | None = None) -> dict[str, Any]:
    """Invoke the portable CLI and capture its result. Returns a structured envelope.

    `env` replaces the child's whole environment when given (None = inherit, the historical
    behaviour). The validation service passes it to switch the validation journal off.
    """
    cmd = [sys.executable, str(cli_path()), *args]
    extra: dict[str, Any] = {} if env is None else {"env": env}
    try:
        completed = subprocess.run(
            cmd,
            cwd=str(repo_root()),
            check=False,
            capture_output=True,
            text=True,
            errors="replace",
            timeout=timeout,
            **extra,
        )
    except subprocess.TimeoutExpired:
        return {"ok": False, "error": f"cli timed out after {timeout}s", "args": args}
    return {
        "ok": completed.returncode in (0, 2),  # 2 == validation reported errors (a valid result)
        "exitCode": completed.returncode,
        "stdout": completed.stdout,
        "stderr": completed.stderr,
    }


def run_ai_script(script: str, args: list[str], timeout: int = 300) -> dict[str, Any]:
    """Invoke one of the scripts/ai/ artifact builders as a SUBPROCESS, never by import.

    Those builders print their manifest to stdout, and this server's stdout IS the JSON-RPC
    channel -- an in-process call would interleave a manifest into the protocol stream and break
    the session. Same envelope shape as run_cli, minus its exit-code-2 special case (these scripts
    have no "reported errors" exit code: 0 or a real failure).
    """
    cmd = [sys.executable, str(repo_root() / "scripts" / "ai" / script), *args]
    try:
        completed = subprocess.run(
            cmd,
            cwd=str(repo_root()),
            check=False,
            capture_output=True,
            text=True,
            errors="replace",
            timeout=timeout,
        )
    except subprocess.TimeoutExpired:
        return {"ok": False, "error": f"{script} timed out after {timeout}s", "args": args}
    return {
        "ok": completed.returncode == 0,
        "exitCode": completed.returncode,
        "stdout": completed.stdout,
        "stderr": completed.stderr,
    }


def schema_dir() -> Path:
    return repo_root() / "schemas" / "ai"


def build_root() -> Path:
    """External build root (NPDEV_BUILD_ROOT, else <repo-parent>/Build) -- where generated AI
    artifacts (the RAG index, derived schemas, core-context bundle) are written."""
    env_root = os.environ.get("NPDEV_BUILD_ROOT")
    if env_root and env_root.strip():
        return Path(env_root).expanduser().resolve()
    root = repo_root()
    # npdev-build-root-resolution: identify the repo root by its CONTENTS, not its name -- see
    # scripts/npdev-common.ps1's Get-NPDevBuildRoot comment for the CI failure the name match caused.
    cursor = root
    while cursor is not None and not all(
            (cursor / name).is_dir() for name in ("NPDevContract", "NPDevGenerator", "NPDevKernel")):
        cursor = cursor.parent if cursor.parent != cursor else None
    if cursor is not None and cursor.parent is not None:
        return cursor.parent / "Build"
    return root.parent / "Build"


# ---------------------------------------------------------------------------
# Tool implementations
# ---------------------------------------------------------------------------

def tool_validate(arguments: dict[str, Any]) -> dict[str, Any]:
    model = arguments.get("model_path")
    if not model:
        return _text_error("model_path is required")
    result = run_cli(["validate", "model", model, "--semantic"])
    stdout = (result.get("stdout") or "").strip()
    if stdout:
        # stdout is the typed npdev-validation-report.v2 JSON -- pass it through verbatim (the text block is
        # byte-for-byte what it always was) and, when it parses and fits the declared outputSchema, hand the
        # same report over as structuredContent too.
        return _validation_report_result(stdout)
    return _text_error(result.get("stderr") or result.get("error") or "validation produced no report")


def tool_validate_structural(arguments: dict[str, Any]) -> dict[str, Any]:
    """The fast half of npdev_validate: JSON-Schema shape only, no Gradle invocation.

    For the tight edit->check loop while a model is still being assembled (a missing required
    property, a misspelled key, a wrong-typed value). It CANNOT see cross-reference errors, so a
    pass here is not a green light -- finish with npdev_validate before generating, which the
    CLI's own success line says out loud.
    """
    model = arguments.get("model_path")
    if not model:
        return _text_error("model_path is required")
    result = run_cli(["validate", "model", model, "--structural-only"])
    return _passthrough(result)


def tool_inspect_app(arguments: dict[str, Any]) -> dict[str, Any]:
    model = arguments.get("model_path")
    if not model:
        return _text_error("model_path is required")
    result = run_cli(["inspect", "app", "--model", model])
    return _passthrough(result)


def tool_inspect_bonds(arguments: dict[str, Any]) -> dict[str, Any]:
    model = arguments.get("model_path")
    if not model:
        return _text_error("model_path is required")
    result = run_cli(["inspect", "bonds", "--model", model])
    return _passthrough(result)


# Guessable aliases for schemas whose real name isn't obvious from context. Found via a blind
# MCP-only authoring run (2026-07-03): an agent given no filesystem access to NPDev needed
# "the config npdev_generate wants" and "the db.definition.json shape", and neither
# "config"/"generator-config" nor "db-definition" resolved -- it had to browse the full schema
# list and pattern-match ai-generator-config / user-db-definition by guessing at field shapes.
SCHEMA_ALIASES = {
    "config": "ai-generator-config",
    "generator-config": "ai-generator-config",
    "db-definition": "user-db-definition",
    "db.definition": "user-db-definition",
}

# The canonical model.json dialect is the ONLY one an AI should author. ai-model.v1
# (`app`/`entities`, flow `operation: create|read|update|delete|list`) is a second, older dialect;
# AIs taught both wrote invalid hybrids (`input.mode: "list"`/`"read"`). It stays reachable by an
# explicit name, but every surface that serves it says so, and no tool defaults to it.
CANONICAL_MODEL_NAMES = ("model", "model.schema", "full-model")
# The config.json the generator reads. The generator refuses the ai-generator-config.v1 shape this name used
# to serve (2026-12-25: 14 violations), so the plain name must give the schema it validates against.
CANONICAL_CONFIG_NAMES = ("config", "config.json", "config.schema", "generator-config")
CONFIG_ARG_HINT = "Path to config.json, as npdev_new_app writes it (npdev_get_schema 'config')."
CANONICAL_HINT = (
    "Author canonical model.json (namespace/concepts/flows; flows[].input.mode "
    "create|update|delete|query) -- grammar: npdev_get_schema 'model'."
)
DEPRECATED_SCHEMAS = {
    "ai-model": "DEPRECATED ai-model.v1 dialect (app/entities, operation:list|read) -- do not "
                "author it, and never mix it into model.json. " + CANONICAL_HINT,
}


def _mark_deprecated(stem: str, schema_text: str) -> str:
    """Prefix a deprecated schema's top-level $comment with the deprecation notice, so an AI that
    fetches it by name is told not to author it in the same payload it reads the grammar from."""
    notice = DEPRECATED_SCHEMAS.get(stem)
    if not notice:
        return schema_text
    try:
        schema = json.loads(schema_text)
    except ValueError:
        return schema_text
    if not isinstance(schema, dict):
        return schema_text
    previous = schema.get("$comment")
    schema = {"$comment": notice + (f" | {previous}" if previous else ""),
              **{k: v for k, v in schema.items() if k != "$comment"}}
    # $comment only, never the `deprecated` keyword: structured-output APIs reject it, and the
    # constrained copy must stay usable as a generation constraint.
    return json.dumps(schema, indent=2)


def tool_list_schemas(_arguments: dict[str, Any]) -> dict[str, Any]:
    directory = schema_dir()
    names = sorted(
        p.name[: -len(".schema.json")]
        for p in directory.glob("*.schema.json")
    )
    return _text(json.dumps(
        {
            "schemas": names,
            "directory": str(directory),
            "specialCaseNames": {
                "model": "the canonical model.json schema -- the one to author (lives outside this directory)",
                "config": "the config.json the generator reads (npdev_new_app writes a valid one)",
            },
            "deprecated": DEPRECATED_SCHEMAS,
            "aliases": {k: v for k, v in SCHEMA_ALIASES.items() if k not in CANONICAL_CONFIG_NAMES},
        },
        indent=2,
    ))


def tool_get_schema(arguments: dict[str, Any]) -> dict[str, Any]:
    name = arguments.get("schema_name")
    if not name:
        return _text_error("schema_name is required (use npdev_list_schemas to discover names)")
    # Special-case the full canonical model schema, which lives outside schemas/ai.
    if name in CANONICAL_MODEL_NAMES:
        candidate = repo_root() / "NPDevContract" / "schemas" / "model.schema.json"
    elif name in CANONICAL_CONFIG_NAMES:
        candidate = repo_root() / "NPDevContract" / "schemas" / "config.schema.json"
    else:
        candidate = schema_dir() / f"{_ai_schema_stem(name)}.schema.json"
    if not candidate.exists():
        return _text_error(f"schema not found: {name} (looked at {candidate})")
    text = candidate.read_text(encoding="utf-8")
    if name in CANONICAL_MODEL_NAMES + CANONICAL_CONFIG_NAMES:
        return _text(text)
    return _text(_mark_deprecated(_ai_schema_stem(name), text))


def _ai_schema_stem(name: str) -> str:
    """Normalize a caller-supplied name to a schemas/ai/<stem>.schema.json stem -- one copy, so the
    plain and the constrained schema tools cannot drift on which aliases/suffixes they tolerate."""
    safe = name.replace("\\", "/").split("/")[-1]
    if safe.endswith(".schema.json"):
        safe = safe[: -len(".schema.json")]
    return SCHEMA_ALIASES.get(safe, safe)


def tool_get_constrained_schema(arguments: dict[str, Any]) -> dict[str, Any]:
    """Serve the structured-output-safe subset of an authoring schema, deriving it on demand.

    Thin plumbing over scripts/ai/derive_constrained_schemas.py, which strips the keywords
    structured-output APIs reject (pattern/minLength/if-then/not, oneOf -> anyOf, ...) into
    <Build>/npdev-ai/constrained/. Derived on first request and re-derived whenever the source
    schema is newer than the derived copy, so a caller never has to know the script exists.
    """
    name = arguments.get("schema_name")
    if not name:
        return _text_error("schema_name is required (use npdev_list_schemas to discover names)")
    if name in CANONICAL_MODEL_NAMES:
        # A derived form of model.schema.json is ~160 KB and recursive (not a valid whole-document
        # structured-output constraint). Pointing at ai-model instead taught the second dialect.
        return _text_error(
            "the canonical model schema has no constrained form (recursive, ~160 KB) -- fetch it "
            "with npdev_get_schema 'model'; npdev_core_context lists its enumerated values"
        )
    stem = _ai_schema_stem(name)
    source = schema_dir() / f"{stem}.schema.json"
    if not source.exists():
        return _text_error(f"schema not found: {name} (looked at {source})")
    derived = build_root() / "npdev-ai" / "constrained" / f"{stem}.constrained.schema.json"
    if arguments.get("refresh") or not derived.exists() \
            or source.stat().st_mtime > derived.stat().st_mtime:
        result = run_ai_script("derive_constrained_schemas.py", [stem])
        if not result.get("ok") or not derived.exists():
            detail = (result.get("stderr") or result.get("error") or result.get("stdout") or "").strip()
            return _text_error(f"could not derive constrained schema for {stem}: {detail}")
    return _text(_mark_deprecated(stem, derived.read_text(encoding="utf-8")))


def tool_core_context(arguments: dict[str, Any]) -> dict[str, Any]:
    """Serve the prompt-cacheable authoring prefix (contract + curated schemas + golden models).

    Thin plumbing over scripts/ai/build_core_context.py, whose output is a STABLE-order bundle --
    put it first in the prompt behind a cache_control breakpoint and the per-app request (see
    npdev_app_context) after it. Rebuilt when absent, or when any source the manifest names is
    newer than the bundle, so the cached prefix is never silently stale.
    """
    out_dir = build_root() / "npdev-ai" / "core-context"
    # bundle.json, never bundle.md. The builder writes the same text to both; the .md is the
    # human-facing artifact and the .json is the machine one, because this repo's standing rule is
    # that no script reads a .md file (CLAUDE.md / md-zero-2026-08-11 -- the exemption list is
    # frozen at 5 and widening it is an owner decision, not something a new feature does to itself).
    # Reading the JSON is also byte-exact: newlines inside a JSON string are escaped, so this does
    # not inherit the CRLF-vs-contentSha256 mismatch the .md had on Windows.
    bundle = out_dir / "bundle.json"
    manifest_path = out_dir / "manifest.json"
    if arguments.get("refresh") or _core_context_stale(bundle, manifest_path):
        result = run_ai_script("build_core_context.py", [])
        if not result.get("ok") or not bundle.exists():
            detail = (result.get("stderr") or result.get("error") or result.get("stdout") or "").strip()
            return _text_error(f"could not build the core-context bundle: {detail}")
    if arguments.get("variant") == "compact":
        compact = out_dir / "bundle-compact.json"
        if arguments.get("refresh") or not compact.exists() or compact.stat().st_mtime < bundle.stat().st_mtime:
            result = run_ai_script("build_core_context.py", ["--compact"])
            if not result.get("ok") or not compact.exists():
                detail = (result.get("stderr") or result.get("error") or result.get("stdout") or "").strip()
                return _text_error(f"could not build the compact core-context bundle: {detail}")
        if arguments.get("manifest_only"):
            manifest = json.loads(compact.read_text(encoding="utf-8"))
            manifest.pop("markdown", None)
            return _text(json.dumps(manifest, indent=2))
        return _text(json.loads(compact.read_text(encoding="utf-8"))["markdown"])
    if arguments.get("manifest_only"):
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        # The hash + section list alone, for a caller that only needs to decide whether the prefix
        # it already cached is still current -- the bundle itself is ~50 KB.
        manifest["bundle"] = str(bundle)
        return _text(json.dumps(manifest, indent=2))
    return _text(json.loads(bundle.read_text(encoding="utf-8"))["markdown"])


def _core_context_stale(bundle: Path, manifest_path: Path) -> bool:
    """True when the bundle is missing, unreadable, or older than a source it was built from."""
    if not bundle.exists() or not manifest_path.exists():
        return True
    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return True
    bundle_mtime = bundle.stat().st_mtime
    root = repo_root()
    for section in manifest.get("sections") or []:
        # Recorded relative to the repo root, with the separator of whatever OS built it.
        rel = str(section.get("source") or "").replace("\\", "/")
        if not rel:
            continue
        source = root / rel
        if source.exists() and source.stat().st_mtime > bundle_mtime:
            return True
    return False


def tool_app_context(arguments: dict[str, Any]) -> dict[str, Any]:
    """The VOLATILE per-app half of the authoring prompt, the companion npdev_core_context's
    builder reserves but does not produce: what this ONE model already contains (so the AI extends
    it instead of duplicating), plus -- only when schema_name is passed -- a constrained schema.

    A composition of two existing surfaces (`npdev inspect app` + the derived constrained schema),
    deliberately not a new backend -- it exists so a caller does not have to know that the stable
    and volatile halves come from two different places.
    """
    model = arguments.get("model_path")
    if not model:
        return _text_error("model_path is required")
    result = run_cli(["inspect", "app", "--model", model])
    stdout = (result.get("stdout") or "").strip()
    if not result.get("ok") or not stdout:
        return _text_error(
            (result.get("stderr") or result.get("error") or stdout or "inspect app failed").strip())
    try:
        app = json.loads(stdout)
    except ValueError:
        return _text_error(f"inspect app did not return JSON: {stdout[:500]}")

    payload: dict[str, Any] = {
        "app": app,
        "note": (
            "Place AFTER npdev_core_context. Extend these concepts/flows, don't duplicate them; "
            "npdev_validate before generating. " + CANONICAL_HINT
        ),
    }
    # No schema by default. The old default was the ai-model.v1 constrained schema -- a second
    # dialect that taught hybrids -- and the canonical one has no constrained form (see
    # tool_get_constrained_schema). An explicit schema_name (e.g. 'custom-panel') still embeds one.
    schema_name = arguments.get("schema_name")
    if schema_name and arguments.get("include_schema", True):
        schema_result = tool_get_constrained_schema({"schema_name": schema_name})
        schema_text = schema_result["content"][0]["text"]
        if schema_result.get("isError"):
            # Reported, never swallowed: an agent must be able to tell "no shape constraint was
            # applied" from "the shape constraint says anything goes".
            payload["constrainedSchema"] = None
            payload["constrainedSchemaError"] = schema_text
        else:
            payload["constrainedSchema"] = json.loads(schema_text)
            payload["constrainedSchemaName"] = schema_name
    return _text(json.dumps(payload, indent=2))


def tool_search_examples(arguments: dict[str, Any]) -> dict[str, Any]:
    query = (arguments.get("query") or "").strip()
    if not query:
        return _text_error("query is required")
    limit = int(arguments.get("limit") or 5)
    index_path = build_root() / "npdev-ai" / "rag-index.json"
    if not index_path.exists():
        return _text_error(
            "example index not built yet -- run: python scripts/ai/build_rag_index.py "
            f"(expected at {index_path})"
        )
    index = json.loads(index_path.read_text(encoding="utf-8"))
    matches = _rank_chunks(index.get("chunks", []), query, limit)
    return _text(json.dumps({"query": query, "matches": matches}, indent=2))


PACK_ID_PATTERN = re.compile(r"^[a-z][a-z0-9_-]*$")
TRUST_RANK = {"certified": 2, "verified": 1, "draft": 0}
CATALOG_HINT = "run: python scripts/pack-repo/build-ai-catalog.py (expected at {path})"


def _catalog_dir() -> Path:
    return build_root() / "npr-catalog" / "catalog"


def tool_pack_search(arguments: dict[str, Any]) -> dict[str, Any]:
    """FORM P7-T2: rank the L0 catalog lines (id|kind|area|trust|need|requires:..) against a need in plain words."""
    need = (arguments.get("need") or "").strip()
    if not need:
        return _text_error("need is required (the user need in plain words, e.g. 'track sales leads')")
    area = (arguments.get("area") or "").strip().lower()
    limit = max(1, min(int(arguments.get("limit") or 5), 20))
    l0_path = _catalog_dir() / "l0.txt"
    if not l0_path.exists():
        return _text_error("pack catalog not built yet -- " + CATALOG_HINT.format(path=l0_path))
    terms = _tokenize(need)
    scored = []
    for line in l0_path.read_text(encoding="utf-8").splitlines():
        parts = line.split("|")
        if len(parts) < 6:
            continue
        if area and parts[2].lower() != area:
            continue
        pack_id, text = parts[0].lower(), line.lower()
        score = sum(text.count(term) for term in terms) + sum(3 for term in terms if term in pack_id.replace("-", " ").split())
        if score > 0:
            scored.append((score, TRUST_RANK.get(parts[3], 0), line))
    scored.sort(key=lambda item: (item[0], item[1]), reverse=True)
    return _text(json.dumps({"need": need, "area": area or None, "matches": [item[2] for item in scored[:limit]],
                             "next": "call npdev_pack_card(id) for the card of the pack you want to use"}, indent=2))


def tool_pack_card(arguments: dict[str, Any]) -> dict[str, Any]:
    """FORM P7-T2: the L1 card of one pack."""
    pack_id = (arguments.get("id") or "").strip()
    if not PACK_ID_PATTERN.match(pack_id):
        return _text_error("id must be a pack id like 'leads' (lowercase letters, digits, - and _); see npdev_pack_search")
    cards = _catalog_dir() / "cards"
    path = cards / f"{pack_id}.json"
    if not (_catalog_dir() / "l0.txt").exists():
        return _text_error("pack catalog not built yet -- " + CATALOG_HINT.format(path=_catalog_dir()))
    if not path.exists():
        known = sorted(p.stem for p in cards.glob("*.json"))
        near = [k for k in known if pack_id in k or k in pack_id][:5]
        return _text_error(f"no pack '{pack_id}' in the catalog" + (f"; did you mean: {', '.join(near)}" if near else
                                                                   "; call npdev_pack_search with the need in plain words"))
    return _text(path.read_text(encoding="utf-8"))


def tool_search_fix(arguments: dict[str, Any]) -> dict[str, Any]:
    """Retrieve precedent fixes for a validator diagnostic, keyed by normalized failure signature."""
    message = (arguments.get("message") or "").strip()
    if not message:
        return _text_error("message is required (paste the validator diagnostic text)")
    # A bare code (the diagnostic's own `code`, or its helpKey): `npdev why` explains it; an unexplained one
    # falls through to the precedent search below.
    if re.fullmatch(r"(?:validation\.[a-z-]+\.)?[A-Za-z][A-Za-z0-9]*(?:[_:][A-Za-z0-9_]+)*", message):
        explained = run_cli(["why", message, "--json"], timeout=60)
        if explained.get("exitCode") == 0:
            try:
                return _text(json.dumps(json.loads(explained.get("stdout") or "")))
            except ValueError:
                pass
    if normalize_signature is None:
        return _text_error("failure_signatures normalizer unavailable (scripts/ai not found)")
    limit = int(arguments.get("limit") or 5)
    index_path = build_root() / "npdev-ai" / "failure-index.json"
    if not index_path.exists():
        return _text_error(
            "failure index not built yet -- run: python scripts/ai/build_knowledge.py "
            f"(expected at {index_path})"
        )
    index = json.loads(index_path.read_text(encoding="utf-8"))
    signatures = index.get("signatures", [])
    query_sig = normalize_signature(message, arguments.get("path"),
                                    arguments.get("concept"), arguments.get("field"))

    exact = [s for s in signatures if s.get("signature") == query_sig]
    if exact:
        matches = [{"match": "signature", "signature": s["signature"], "examples": s["examples"]}
                   for s in exact]
        return _text(json.dumps({"query": message, "normalized": query_sig, "matches": matches[:limit]},
                                indent=2))

    # Keyword fallback: rank signatures by term overlap across signature + example message/fix text.
    terms = [t for t in _tokenize(message) if t]
    scored = []
    for sig in signatures:
        haystack = (sig.get("signature", "") + " " + " ".join(
            f"{ex.get('message','')} {ex.get('fix','')}" for ex in sig.get("examples", [])
        )).lower()
        score = sum(haystack.count(term) for term in terms)
        if score > 0:
            scored.append((score, sig))
    scored.sort(key=lambda pair: pair[0], reverse=True)
    matches = [{"match": "keyword", "score": score, "signature": sig["signature"],
                "examples": sig["examples"]} for score, sig in scored[:limit]]
    return _text(json.dumps({"query": message, "normalized": query_sig, "matches": matches}, indent=2))


def tool_check_support(arguments: dict[str, Any]) -> dict[str, Any]:
    """Cheap pre-check: is a feature a KNOWN gap/constraint/lifted item? Never fabricates a positive."""
    feature = (arguments.get("feature") or "").strip()
    if not feature:
        return _text_error("feature is required (a ledger id like 'REG-244' or free text like 'panel orderBy')")
    caps_path = build_root() / "npdev-ai" / "capabilities.json"
    if not caps_path.exists():
        return _text_error(
            "capabilities projection not built yet -- run: python scripts/ai/build_knowledge.py "
            f"(expected at {caps_path})"
        )
    caps = json.loads(caps_path.read_text(encoding="utf-8"))
    items = caps.get("items", [])
    cards = caps.get("cards", [])

    # 1. Exact ledger-id hit.
    for item in items:
        if str(item.get("id", "")).lower() == feature.lower():
            return _text(json.dumps({"resolvedBy": "ledger-id", "result": item,
                                     "disclaimer": _CAPS_DISCLAIMER}, indent=2))

    # 2. Keyword match over ledger items + constraint/gap cards.
    terms = [t for t in _tokenize(feature) if t]
    item_hits = _score_records(items, terms, ("id", "title", "notes", "category"))
    card_hits = _score_records(cards, terms, ("id", "title", "body", "keywords", "appliesTo"))
    if item_hits or card_hits:
        return _text(json.dumps({
            "resolvedBy": "keyword",
            "ledgerItems": item_hits[:5],
            "knowledgeCards": card_hits[:5],
            "disclaimer": _CAPS_DISCLAIMER,
        }, indent=2))

    # 3. Nothing tracked -- explicitly UNKNOWN, never "supported".
    return _text(json.dumps({
        "resolvedBy": "none",
        "result": "unknown",
        "message": (
            f"No tracked gap, constraint, or lifted boundary matches '{feature}'. This is NOT a "
            "guarantee of support -- absence of a known gap only means nothing is recorded. To check "
            "whether the shape is AUTHORABLE, fetch the object-type grammar via npdev_get_schema."
        ),
        "disclaimer": _CAPS_DISCLAIMER,
    }, indent=2))


def tool_docs(arguments: dict[str, Any]) -> dict[str, Any]:
    """NPDev explained: the guides and the keyword reference, one section at a time (doc_library.py)."""
    text, is_error = doc_library.answer(doc_library.library(), arguments)
    return _text_error(text) if is_error else _text(text)


_CAPS_DISCLAIMER = (
    "Status reflects the gaps ledger as of the last knowledge build. DONE/LIFTED = fixed or now "
    "supported; OPEN/PARTIAL = still gapped; BOUNDARY = accepted constraint."
)


def _score_records(records: list[dict[str, Any]], terms: list[str],
                   keys: tuple[str, ...]) -> list[dict[str, Any]]:
    # Coverage-first: a record matching MORE distinct query terms ranks above one that merely repeats
    # a single term many times (so 'panel orderBy' surfaces the orderBy item, not a panel-heavy one),
    # with total frequency as the tie-breaker.
    scored = []
    for rec in records:
        haystack = " ".join(
            " ".join(map(str, v)) if isinstance(v := rec.get(k, ""), list) else str(v)
            for k in keys
        ).lower()
        counts = [haystack.count(term) for term in terms]
        coverage = sum(1 for c in counts if c > 0)
        if coverage > 0:
            scored.append(((coverage, sum(counts)), rec))
    scored.sort(key=lambda pair: pair[0], reverse=True)
    return [rec for _, rec in scored]


def _load_semantic_graph(graph_path: str) -> tuple[dict[str, Any] | None, str | None]:
    """Load a generated app's npdev/semantic-graph.json. Returns (graph, None) or (None, error)."""
    path = Path(graph_path)
    if not path.is_absolute():
        path = repo_root() / path
    if not path.exists():
        return None, (
            f"no semantic graph at {path}. Generate the app first (npdev_generate) -- the "
            "generator emits npdev/semantic-graph.json alongside the app's other resources."
        )
    try:
        graph = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        return None, f"could not read/parse {path}: {exc}"
    if not isinstance(graph, dict) or "nodes" not in graph or "edges" not in graph:
        return None, f"{path} does not look like a semantic-graph.json (missing nodes/edges)"
    return graph, None


def _node_matches(endpoint: dict[str, Any], node: dict[str, Any]) -> bool:
    return endpoint.get("kind") == node.get("kind") and endpoint.get("name") == node.get("name")


def tool_graph_explain(arguments: dict[str, Any]) -> dict[str, Any]:
    """P2.4 acceptance slice: 'why does this element exist', purely from the semantic graph.

    Answers via the element's edges -- what points AT it (why it exists: who relies on it) and
    what it points AT (what it does). Never fabricates a reason when the graph records none.
    """
    graph_path = arguments.get("graph_path")
    if not graph_path:
        return _text_error(
            "graph_path is required (path to a generated app's npdev/semantic-graph.json, e.g. "
            "<appOutput>/npdev-generated/src/main/resources/npdev/semantic-graph.json)"
        )
    name = (arguments.get("name") or "").strip()
    if not name:
        return _text_error("name is required (the element's name, e.g. 'CanaryTask')")
    kind = (arguments.get("kind") or "").strip()

    graph, err = _load_semantic_graph(graph_path)
    if err:
        return _text_error(err)
    nodes = graph.get("nodes", [])
    edges = graph.get("edges", [])

    matches = [n for n in nodes if n.get("name") == name and (not kind or n.get("kind") == kind)]
    if not matches:
        all_names = sorted({n.get("name", "") for n in nodes})
        near = difflib.get_close_matches(name, all_names, n=10, cutoff=0.5)
        detail = f" Similar names in this graph: {near}." if near else ""
        return _text_error(
            f"no node named '{name}'" + (f" of kind '{kind}'" if kind else "") +
            f" in {graph_path}.{detail}"
        )
    if len(matches) > 1:
        return _text_error(
            f"'{name}' is ambiguous across kinds {[m.get('kind') for m in matches]} in this "
            "graph -- pass kind to disambiguate."
        )
    node = matches[0]
    incoming = [e for e in edges if _node_matches(e.get("to", {}), node)]
    outgoing = [e for e in edges if _node_matches(e.get("from", {}), node)]

    exists_because = [
        f"{e['from']['kind']} '{e['from']['name']}' {e['verb']} it (site {e.get('site')})"
        for e in incoming
    ]
    used_for = [
        f"it {e['verb']} {e['to']['kind']} '{e['to']['name']}' (site {e.get('site')})"
        for e in outgoing
    ]
    if incoming:
        summary = f"{node['kind']} '{node['name']}' exists because {len(incoming)} element(s) reference it."
    elif outgoing:
        summary = (
            f"{node['kind']} '{node['name']}' has no incoming references in this graph -- nothing "
            f"recorded depends on it yet -- but it references {len(outgoing)} other element(s)."
        )
    else:
        summary = (
            f"{node['kind']} '{node['name']}' has no recorded edges at all -- this graph gives no "
            "reason for its existence. It may be unused, or the edge kind connecting it isn't "
            "modeled yet in the xref vocabulary."
        )
    return _text(json.dumps({
        "element": node,
        "existsBecause": exists_because,
        "usedFor": used_for,
        "incomingEdges": incoming,
        "outgoingEdges": outgoing,
        "summary": summary,
    }, indent=2))


def tool_graph_reuse(arguments: dict[str, Any]) -> dict[str, Any]:
    """P2.4 acceptance slice: 'what would I reuse for this intent', purely from the semantic graph.

    Keyword-ranks existing nodes against a free-text intent, then attaches each candidate's own
    edges so the caller sees how it is already wired before deciding to reuse or extend it.
    Structural keyword match only -- never claims semantic understanding of the intent.
    """
    graph_path = arguments.get("graph_path")
    if not graph_path:
        return _text_error(
            "graph_path is required (path to a generated app's npdev/semantic-graph.json, e.g. "
            "<appOutput>/npdev-generated/src/main/resources/npdev/semantic-graph.json)"
        )
    intent = (arguments.get("intent") or "").strip()
    if not intent:
        return _text_error(
            "intent is required (free text describing what you're about to build, e.g. "
            "'notify a customer when their invoice is overdue')"
        )
    limit = int(arguments.get("limit") or 5)

    graph, err = _load_semantic_graph(graph_path)
    if err:
        return _text_error(err)
    nodes = graph.get("nodes", [])
    edges = graph.get("edges", [])

    terms = [t for t in _tokenize(intent) if t]
    if not terms:
        return _text_error("intent had no usable terms after tokenizing")

    scored = []
    for node in nodes:
        haystack = f"{node.get('kind', '')} {node.get('name', '')}".lower()
        score = sum(haystack.count(term) for term in terms)
        if score > 0:
            scored.append((score, node))
    scored.sort(key=lambda pair: pair[0], reverse=True)

    candidates = []
    for score, node in scored[:limit]:
        related = [e for e in edges if _node_matches(e.get("from", {}), node) or _node_matches(e.get("to", {}), node)]
        candidates.append({
            "node": node,
            "score": score,
            "alreadyWiredTo": [
                {
                    "verb": e["verb"],
                    "direction": "outgoing" if _node_matches(e.get("from", {}), node) else "incoming",
                    "other": e["to"] if _node_matches(e.get("from", {}), node) else e["from"],
                    "site": e.get("site"),
                }
                for e in related
            ],
        })
    return _text(json.dumps({
        "intent": intent,
        "candidates": candidates,
        "disclaimer": (
            "Ranked by keyword overlap over node names/kinds in this graph only -- structural "
            "reuse-discovery, not semantic understanding. An empty list means no existing "
            "element's name matched the intent's terms, not that nothing relevant exists."
        ),
    }, indent=2))


def _proposal_declares_untrusted_extension(proposal: dict[str, Any]) -> bool:
    """True if `proposal` itself declares an untrusted-extension escape hatch: a javaHook, a
    metadata.untrustedExtensionEntrypoint, or a panel/procedure-style `implementation` block."""
    if proposal.get("javaHook") is not None:
        return True
    if proposal.get("implementation") is not None:
        return True
    metadata = proposal.get("metadata")
    if isinstance(metadata, dict) and metadata.get("untrustedExtensionEntrypoint"):
        return True
    return False


_SPECIALIZATION_DIAGNOSTIC_CODES = ("BASE_NOT_FOUND", "ILLEGAL_OVERRIDE", "CONFLICT_DUPLICATE_MEMBER")


def _probe_specialization(app_model_path: str, proposal: dict[str, Any], base_name: str) -> dict[str, Any]:
    """P7.1 tier 2: there is no standalone 'can X specialize Y' predicate anywhere in the DSL --
    the only way to answer it is to actually run the real resolver on a synthetic probe model and
    read its diagnostics (confirmed against NPDevSamples/specialization-medical-invoice: a clean
    specialization reports `status: passed, diagnostics: []`; an invalid one reports `status: failed`
    with a diagnostic whose `message` is prefixed `BASE_NOT_FOUND:` / `ILLEGAL_OVERRIDE:` /
    `CONFLICT_DUPLICATE_MEMBER:` -- the resolver has no separate typed `code` for these, unlike the
    npdev-validation-report.v2 `code` field, which is always the generic `semantic_validation_error`).

    The probe file is written as a SIBLING of app_model_path (not an unrelated temp dir) because a
    pack-composed model's `$ref`s are relative -- moving the file elsewhere breaks pack resolution
    before the resolver ever reaches the specialization question.
    """
    app_path = Path(app_model_path)
    if not app_path.is_absolute():
        app_path = repo_root() / app_path
    try:
        app_model = json.loads(app_path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        return {"resolvesCleanly": False, "reason": f"could not read/parse {app_model_path}: {exc}"}

    concept_name = proposal.get("name")
    if not concept_name:
        return {"resolvesCleanly": False, "reason": "proposal.name is required to probe specialization"}

    probe_concept = {k: v for k, v in proposal.items() if k not in ("javaHook", "implementation", "metadata")}
    probe_concept["specializes"] = base_name
    probe_concept.setdefault("fields", [])

    probe_model = dict(app_model)
    probe_model["concepts"] = list(app_model.get("concepts", [])) + [probe_concept]

    probe_path = app_path.with_name(f"_npdev_author_tier_probe_{os.getpid()}.json")
    try:
        probe_path.write_text(json.dumps(probe_model, indent=2), encoding="utf-8")
        result = run_cli(["validate", "model", str(probe_path), "--semantic"])
    finally:
        try:
            probe_path.unlink(missing_ok=True)
        except OSError:
            pass

    stdout = (result.get("stdout") or "").strip()
    if not stdout:
        return {"resolvesCleanly": False, "reason": "specialization probe produced no validation report"}
    try:
        report = json.loads(stdout)
    except ValueError:
        return {"resolvesCleanly": False, "reason": "specialization probe's validation report was not valid JSON"}

    inheritance_failures = [
        d.get("message", "")
        for d in report.get("diagnostics", [])
        if any(str(d.get("message", "")).startswith(code + ":") for code in _SPECIALIZATION_DIAGNOSTIC_CODES)
        and concept_name in str(d.get("message", ""))
    ]
    if inheritance_failures:
        return {"resolvesCleanly": False, "reason": "; ".join(inheritance_failures)}
    if report.get("summary", {}).get("errors", 0) == 0:
        # status may be "warning" (e.g. a missing UI label) -- irrelevant to whether the
        # specialization mechanism itself resolved, so only a real error disqualifies this tier.
        return {"resolvesCleanly": True, "reason": f"specializing '{concept_name}' from '{base_name}' resolves cleanly."}
    # A failure unrelated to specialization (e.g. the proposal's own shape is malformed) is
    # inconclusive for this tier, not a verdict against specializing -- never overclaim.
    other_failures = [d.get("message", "") for d in report.get("diagnostics", [])]
    return {
        "resolvesCleanly": False,
        "reason": (
            "specialization probe was inconclusive -- the probe model failed validation for "
            "reasons unrelated to BASE_NOT_FOUND/ILLEGAL_OVERRIDE/CONFLICT_DUPLICATE_MEMBER: "
            + "; ".join(other_failures)
        ),
    }


def tool_author_tier(arguments: dict[str, Any]) -> dict[str, Any]:
    """P7.1 acceptance slice: rank reuse > specialization > new concept > untrusted extension for
    an authoring intent, explaining each choice. Each tier is only ever reported `applies: true`
    if it was ACTUALLY checked against real input (a generated app's semantic graph for reuse, the
    real DSL resolver for specialization) -- a tier that could not be checked (missing graph_path /
    app_model_path) is recorded as skipped, never silently treated as ruled out.
    """
    intent = (arguments.get("intent") or "").strip()
    if not intent:
        return _text_error("intent is required (free text describing what you're about to author)")
    proposal = arguments.get("proposal")
    if not isinstance(proposal, dict):
        return _text_error(
            "proposal is required (an object describing the candidate concept/element -- at least "
            "'name', plus any of javaHook/implementation/metadata.untrustedExtensionEntrypoint if "
            "it declares an untrusted-extension escape hatch)"
        )
    graph_path = arguments.get("graph_path")
    app_model_path = arguments.get("app_model_path")
    limit = int(arguments.get("limit") or 5)
    declares_untrusted_extension = _proposal_declares_untrusted_extension(proposal)

    trail: list[dict[str, Any]] = []
    tiers_skipped: list[str] = []
    reuse_candidates: list[dict[str, Any]] = []

    # Tier 1: reuse.
    if graph_path:
        graph, err = _load_semantic_graph(graph_path)
        if err:
            trail.append({"tier": "reuse", "applies": False, "reason": err})
        else:
            nodes = graph.get("nodes", [])
            edges = graph.get("edges", [])
            terms = [t for t in _tokenize(intent) if t]
            scored = []
            for node in nodes:
                haystack = f"{node.get('kind', '')} {node.get('name', '')}".lower()
                score = sum(haystack.count(term) for term in terms)
                if score > 0:
                    scored.append((score, node))
            scored.sort(key=lambda pair: pair[0], reverse=True)
            for score, node in scored[:limit]:
                related = [e for e in edges if _node_matches(e.get("from", {}), node) or _node_matches(e.get("to", {}), node)]
                reuse_candidates.append({
                    "node": node,
                    "score": score,
                    "alreadyWiredTo": [
                        {
                            "verb": e["verb"],
                            "direction": "outgoing" if _node_matches(e.get("from", {}), node) else "incoming",
                            "other": e["to"] if _node_matches(e.get("from", {}), node) else e["from"],
                            "site": e.get("site"),
                        }
                        for e in related
                    ],
                })
            # A candidate must score at least one point per intent term to win outright -- a weak
            # partial match is surfaced (in reuse_candidates) but does not block lower tiers.
            required_score = max(len(terms), 1)
            if reuse_candidates and reuse_candidates[0]["score"] >= required_score:
                top = reuse_candidates[0]
                trail.append({
                    "tier": "reuse", "applies": True,
                    "reason": (
                        f"'{top['node'].get('name')}' ({top['node'].get('kind')}) scored "
                        f"{top['score']} against {required_score} intent term(s) -- reuse it (see "
                        "alreadyWiredTo) before authoring anything new."
                    ),
                })
            else:
                trail.append({
                    "tier": "reuse", "applies": False,
                    "reason": (
                        "no existing element matched the intent strongly enough to reuse outright."
                        if reuse_candidates else
                        "no existing element's name/kind matched the intent's terms at all."
                    ),
                })
    else:
        tiers_skipped.append("reuse")
        trail.append({"tier": "reuse", "applies": False, "reason": "not checked: no graph_path given."})

    reuse_wins = trail[0]["applies"]

    # Tier 2: specialization -- only reachable with a reuse candidate to specialize from.
    if reuse_wins:
        trail.append({"tier": "specialization", "applies": False, "reason": "not checked: tier 1 (reuse) already applied."})
    elif not app_model_path:
        tiers_skipped.append("specialization")
        trail.append({"tier": "specialization", "applies": False, "reason": "not checked: no app_model_path given."})
    elif not reuse_candidates:
        trail.append({"tier": "specialization", "applies": False, "reason": "not checked: no reuse candidate existed to specialize from."})
    else:
        best = reuse_candidates[0]["node"]
        probe = _probe_specialization(app_model_path, proposal, best.get("name"))
        trail.append({"tier": "specialization", "applies": bool(probe.get("resolvesCleanly")), "reason": probe.get("reason"), "probedAgainst": best.get("name")})

    specialization_wins = trail[1]["applies"]

    # Tier 3: new concept.
    if reuse_wins or specialization_wins:
        trail.append({"tier": "new-concept", "applies": False, "reason": "not checked: a higher tier already applied."})
    elif declares_untrusted_extension:
        trail.append({"tier": "new-concept", "applies": False, "reason": "the proposal itself declares an untrusted-extension marker, so plain new-concept authoring does not apply."})
    else:
        trail.append({"tier": "new-concept", "applies": True, "reason": "no reuse or specialization candidate applied, and the proposal declares no untrusted-extension marker -- author it as a plain new concept."})

    new_concept_wins = trail[2]["applies"]

    # Tier 4: untrusted extension -- last resort, and flagged when never actually proven necessary.
    if reuse_wins or specialization_wins or new_concept_wins:
        trail.append({"tier": "untrusted-extension", "applies": False, "reason": "not checked: a higher tier already applied."})
    elif not declares_untrusted_extension:
        trail.append({"tier": "untrusted-extension", "applies": False, "reason": "the proposal declares no untrusted-extension marker either -- re-examine the proposal; no tier applies."})
    else:
        unchecked = [t for t in tiers_skipped]
        reason = "the proposal declares an untrusted-extension marker and no higher tier applied."
        if unchecked:
            reason += (
                " ENFORCEMENT RISK: tier(s) " + ", ".join(unchecked) +
                " were never actually checked (missing input), so this choice is not proven necessary -- "
                "supply graph_path/app_model_path before trusting it."
            )
        trail.append({"tier": "untrusted-extension", "applies": True, "reason": reason})

    chosen = next((t["tier"] for t in trail if t["applies"]), None)
    return _text(json.dumps({
        "intent": intent,
        "chosenTier": chosen,
        "tierTrail": trail,
        "reuseCandidates": reuse_candidates,
        "tiersSkippedForLackOfInput": tiers_skipped,
    }, indent=2))


def tool_migration_diff(arguments: dict[str, Any]) -> dict[str, Any]:
    baseline = arguments.get("baseline")
    current = arguments.get("current")
    if not baseline or not current:
        return _text_error("baseline and current are required")
    args = ["migration", "diff", "--baseline", baseline, "--current", current]
    result = run_cli(args)
    return _passthrough(result)


def tool_author_submit(arguments: dict[str, Any]) -> dict[str, Any]:
    """AI_AUTHORING_CONTRACT-2026-07-31.md Part 9, E4: wraps `npdev author submit` (the E2 diff
    gate + E5 archival) so an Author literally cannot submit a model change against an existing
    app without a manifest -- `manifest` is a REQUIRED argument here, not merely encouraged.
    """
    previous = arguments.get("previous")
    submitted = arguments.get("submitted")
    manifest = arguments.get("manifest")
    if not (previous and submitted and manifest):
        return _text_error("previous, submitted and manifest are all required (C1: an Author "
                            "cannot submit without a manifest).")
    args = ["author", "submit", "--previous", previous, "--submitted", submitted, "--manifest", manifest]
    if arguments.get("archive_dir"):
        args += ["--archive-dir", arguments["archive_dir"]]
    result = run_cli(args)
    return _passthrough(result)


def tool_author_diff_gate(arguments: dict[str, Any]) -> dict[str, Any]:
    """A pure check with no archival -- for an Author to test a candidate submission before
    committing to `npdev_author_submit`. `manifest` is optional here (omitting it still runs the
    gate, which itself reports the C1 refusal) so an Author can also see what a bare, undiffed
    submission looks like without that being a tool-level error.
    """
    previous = arguments.get("previous")
    submitted = arguments.get("submitted")
    if not (previous and submitted):
        return _text_error("previous and submitted are required.")
    args = ["author", "diff-gate", "--previous", previous, "--submitted", submitted]
    if arguments.get("manifest"):
        args += ["--manifest", arguments["manifest"]]
    result = run_cli(args)
    return _passthrough(result)


def tool_impact(arguments: dict[str, Any]) -> dict[str, Any]:
    """R1.6: thin wrapper over `npdev impact` -- the CLI is the real implementation (testable
    without an MCP client, see NPDevCli/tests/test_impact_cli.py); this tool just runs it and passes
    its structured JSON straight through, same pattern as tool_migration_diff/tool_author_diff_gate.
    """
    baseline = arguments.get("baseline")
    current = arguments.get("current")
    if not (baseline and current):
        return _text_error("baseline and current are required")
    args = ["impact", "--baseline", baseline, "--current", current]
    if arguments.get("of"):
        args += ["--of", arguments["of"]]
    if arguments.get("manifest"):
        args += ["--manifest", arguments["manifest"]]
    result = run_cli(args)
    return _passthrough(result)


def tool_generate(arguments: dict[str, Any]) -> dict[str, Any]:
    model = arguments.get("model")
    config = arguments.get("config")
    output = arguments.get("output")
    if not (model and config and output):
        return _text_error("model, config and output are required")
    result = run_cli(["generate", "app", "--model", model, "--config", config, "--output", output])
    return _passthrough(result)


def tool_build_and_run(arguments: dict[str, Any]) -> dict[str, Any]:
    """Move 10 D1 (LC-D1): wraps `npdev run app` -- the CLI is the real implementation (testable
    without an MCP client); this tool just runs it and passes its structured JSON straight through.
    """
    model = arguments.get("model")
    config = arguments.get("config")
    output = arguments.get("output")
    if not (model and config and output):
        return _text_error("model, config and output are required")
    args = ["run", "app", "--model", model, "--config", config, "--output", output]
    port = arguments.get("port")
    if port:
        args += ["--port", str(port)]
    timeout = int(arguments.get("timeout") or 420)
    args += ["--timeout", str(timeout)]
    if arguments.get("baseline_model"):
        args += ["--baseline-model", arguments["baseline_model"]]
    if arguments.get("keep_running"):
        args += ["--keep-running"]
    # A few seconds of slack over the CLI's own --timeout so run_cli's OWN timeout (which would
    # produce an unstructured {"ok": false, "error": "cli timed out..."} envelope, not this tool's
    # richer phase/diagnostics shape) never fires first -- the CLI's own bounded teardown should
    # always be what ends an over-budget run.
    result = run_cli(args, timeout=timeout + 60)
    return _passthrough(result)


def _app_folder(arguments: dict[str, Any]) -> Path | None:
    """The 'folder' argument as a path. Absolute only: the CLI runs with the NPDev clone as its cwd, so a
    relative folder would silently point inside the clone."""
    folder = arguments.get("folder")
    if not isinstance(folder, str) or not folder or not Path(folder).is_absolute():
        return None
    return Path(folder)


def tool_new_app(arguments: dict[str, Any]) -> dict[str, Any]:
    """Wraps `npdev init`, which refuses a non-empty folder or one inside the clone."""
    folder = _app_folder(arguments)
    if folder is None:
        return _text_error("folder is required and must be an absolute path")
    args = ["init", str(folder), "--json"]
    if arguments.get("from_sample"):
        args.append(f"--from={arguments['from_sample']}")
    if arguments.get("engine"):
        args.append(f"--engine={arguments['engine']}")
    return _passthrough(run_cli(args))


def tool_run(arguments: dict[str, Any]) -> dict[str, Any]:
    """`npdev_build_and_run` for an app folder: model.json and config.json inside it, output beside it as
    '<folder>-app' (the CLI's own convention)."""
    folder = _app_folder(arguments)
    if folder is None:
        return _text_error("folder is required and must be an absolute path")
    model = folder / "model.json"
    if not model.is_file():
        return _text_error(f"no model.json in {folder} -- npdev_new_app creates one")
    passed = {key: arguments[key] for key in ("port", "timeout") if arguments.get(key)}
    return tool_build_and_run({
        **passed,
        "model": str(model),
        "config": str(folder / "config.json"),
        "output": str(folder.parent / (folder.name + "-app")),
    })


# The one assertion grammar (NPDevCli/npdev_cli.py `_ACCEPTANCE_OPERATORS`; a test keeps them equal).
TEST_OPERATORS = ("equals", "allEqual", "lessThan", "greaterThan", "count")
# A run that never reached the rule under test: the flow name is wrong, or a capability has no canned answer.
# Such a run is refused too, so a test that only expects a refusal would pass for the wrong reason.
_TEST_SETUP_FAULTS = ("Flow not found:", "in-process acceptance: no stubs[")


def _test_file_problems(scenario: Any) -> list[str]:
    """Shape faults of one *.scenario.json that the runner would pass over in silence."""
    if not isinstance(scenario, dict) or not isinstance(scenario.get("when"), dict):
        return ["needs an object with 'when'"]
    problems = []
    if not any(key in scenario["when"] for key in ("flow", "procedure", "path")):
        problems.append("'when' needs 'flow' (in-process) or 'path' (running app)")
    then = scenario.get("then")
    if not isinstance(then, list) or not then:
        problems.append("'then' is empty: this test would pass whatever happens")
        return problems
    for index, assertion in enumerate(then):
        if not isinstance(assertion, dict) or not str(assertion.get("path", "")).startswith("$"):
            problems.append(f"then[{index}] needs a 'path' starting with $")
        elif not any(op in assertion for op in TEST_OPERATORS):
            problems.append(f"then[{index}] needs one of {', '.join(TEST_OPERATORS)}")
    return problems


def tool_test_model(arguments: dict[str, Any]) -> dict[str, Any]:
    """`npdev acceptance run --in-process`: the model's own tests, with no generated app and no boot.

    The CLI's verdict is decided by owner-approved tests only. An author checking its own work needs the other
    question answered -- did every test I wrote run and pass? -- so `ok` here says that.
    """
    model = arguments.get("model_path")
    scenarios = arguments.get("scenarios")
    if not model or not scenarios:
        return _text_error("model_path and scenarios are required")
    directory = Path(scenarios)
    files = sorted(directory.glob("*.scenario.json")) if directory.is_dir() else []
    if not files:
        return _text_error(f"no *.scenario.json in {directory} -- see npdev_search_examples 'model tests'")
    faults: dict[str, list[str]] = {}
    for file in files:
        try:
            problems = _test_file_problems(json.loads(file.read_text(encoding="utf-8")))
        except ValueError as exc:
            problems = [f"not valid JSON: {exc}"]
        if problems:
            faults[file.name] = problems
    if faults:
        return _text_error(json.dumps({"ok": False, "invalidTests": faults}, indent=1, ensure_ascii=False))

    result = run_cli(["acceptance", "run", "--in-process", "--model", model, "--scenarios", str(directory)],
                     timeout=int(arguments.get("timeout") or 300))
    try:
        report = json.loads(result.get("stdout") or "")
        rows = report["scenarios"]
    except (ValueError, KeyError, TypeError):
        return _passthrough({**result, "ok": False})
    if not (report.get("boot") or {}).get("ok"):
        return _text_error("the tests did not start. npdev_validate the model; if it is valid, the "
                           "test runner itself did not build and the model is not at fault. "
                           + str((report.get("boot") or {}).get("error") or ""))

    observed = _observed_by_file(report["boot"].get("observedFile"))
    tests, passed, skipped = [], 0, 0
    for row in rows:
        seen = observed.get(row.get("file"), {})
        message = str(seen.get("failureMessage") or "")
        entry: dict[str, Any] = {"file": row.get("file"), "outcome": row.get("outcome")}
        asserted = json.dumps(row.get("assertions") or [])
        if row.get("outcome") == "PASS" and any(fault in message for fault in _TEST_SETUP_FAULTS) \
                and "$.failureMessage" not in asserted:
            entry["outcome"] = "INVALID"
            entry["why"] = "passed only because the run never reached the rule"
        if entry["outcome"] == "PASS":
            passed += 1
        elif entry["outcome"] == "SKIPPED":
            skipped += 1
            entry["why"] = "needs a running app (when.path): `npdev acceptance run --base-url <url> --app-dir <app folder>`"
        else:
            entry["failed"] = [{k: a.get(k) for k in ("path", "operator", "expected", "actual")}
                               for a in row.get("assertions") or [] if not a.get("passed")]
            for key, value in (("error", row.get("error")), ("failureMessage", message)):
                if value:
                    entry[key] = value
        tests.append(entry)
    return _text(json.dumps({
        "ok": passed > 0 and passed + skipped == len(tests),
        "passed": passed, "notPassed": len(tests) - passed - skipped, "skipped": skipped,
        "tests": tests,
    }, indent=1, ensure_ascii=False))


def _observed_by_file(path: Any) -> dict[str, dict[str, Any]]:
    """What the runner saw, per test file: it holds the flow's own refusal text, which the report leaves out."""
    try:
        data = json.loads(Path(str(path)).read_text(encoding="utf-8"))
        return {row["file"]: row.get("observed") or {} for row in data["scenarios"]}
    except (OSError, ValueError, KeyError, TypeError):
        return {}


def tool_close_loop(arguments: dict[str, Any]) -> dict[str, Any]:
    """P7.2: wraps `npdev loop run` -- the AI loop's other missing half. `npdev_build_and_run`
    proves GENERATE->BUILD->BOOT; this proves the whole authoring chain in ONE call: the manifest's
    'request' field (the natural-language intent) -> diffGate (AI Authoring Contract) -> validate
    (semantic model) -> classify -> run+acceptance (generated app + real runtime proof), stopping at
    the earliest gate that refuses. Same CLI-argv-building pattern as tool_build_and_run: the CLI
    (run_closed_loop) is the real, already-unit-tested implementation; this tool just runs it and
    passes its structured npdev-closed-loop-report.v1 JSON straight through.
    """
    previous = arguments.get("previous")
    submitted = arguments.get("submitted")
    config = arguments.get("config")
    output = arguments.get("output")
    scenarios = arguments.get("scenarios")
    if not (previous and submitted and config and output and scenarios):
        return _text_error("previous, submitted, config, output and scenarios are required")
    args = [
        "loop", "run",
        "--previous", previous, "--submitted", submitted,
        "--config", config, "--output", output, "--scenarios", scenarios,
    ]
    if arguments.get("manifest"):
        args += ["--manifest", arguments["manifest"]]
    if arguments.get("diff_gate_output"):
        args += ["--diff-gate-output", arguments["diff_gate_output"]]
    port = arguments.get("port")
    if port:
        args += ["--port", str(port)]
    timeout = int(arguments.get("timeout") or 420)
    args += ["--timeout", str(timeout)]
    if arguments.get("profile"):
        args += ["--profile", arguments["profile"]]
    if arguments.get("api_key"):
        args += ["--api-key", arguments["api_key"]]
    if arguments.get("require_db_definition"):
        args += ["--require-db-definition"]
    if arguments.get("keep_running"):
        args += ["--keep-running"]
    # Same slack-over-timeout reasoning as tool_build_and_run: the CLI's own bounded teardown
    # (across diffGate+validate+classify+run+acceptance) should always end the run before run_cli's
    # own timeout would, so a genuine over-budget run reports the CLI's richer per-stage report
    # rather than run_cli's generic {"ok": false, "error": "cli timed out..."} envelope.
    result = run_cli(args, timeout=timeout + 60)
    return _passthrough(result)


def tool_build_review_pack(arguments: dict[str, Any]) -> dict[str, Any]:
    mission_id = arguments.get("mission_id")
    if not mission_id:
        return _text_error("mission_id is required")
    args = ["review", "pack", "--mission-id", mission_id]
    if arguments.get("commit"):
        args += ["--commit", arguments["commit"]]
    if arguments.get("repo_root"):
        args += ["--repo-root", arguments["repo_root"]]
    paths = arguments.get("paths")
    if paths:
        args += ["--paths", *paths]
    result = run_cli(args)
    return _passthrough(result)


def tool_ingest_review_verdict(arguments: dict[str, Any]) -> dict[str, Any]:
    mission_id = arguments.get("mission_id")
    vendor_id = arguments.get("vendor_id")
    verdict_file = arguments.get("verdict_file")
    if not (mission_id and vendor_id and verdict_file):
        return _text_error("mission_id, vendor_id and verdict_file are required")
    args = [
        "review", "ingest",
        "--mission-id", mission_id,
        "--vendor-id", vendor_id,
        "--verdict-file", verdict_file,
    ]
    if arguments.get("pack_manifest_sha256"):
        args += ["--pack-manifest-sha256", arguments["pack_manifest_sha256"]]
    result = run_cli(args)
    return _passthrough(result)


# A directly-relevant maintainer finding should outrank an incidental doc keyword hit, so
# knowledge-card chunks (idea 1) get a fixed relevance boost over doc/sample chunks.
KNOWLEDGE_CARD_BOOST = 1.5


def _rank_chunks(chunks: list[dict[str, Any]], query: str, limit: int) -> list[dict[str, Any]]:
    terms = [t for t in _tokenize(query) if t]
    scored = []
    for chunk in chunks:
        haystack = " ".join(
            str(chunk.get(k, "")) for k in ("title", "text", "keywords", "objectType", "source")
        ).lower()
        score = sum(haystack.count(term) for term in terms)
        if score > 0:
            if chunk.get("objectType") == "knowledge-card":
                score *= KNOWLEDGE_CARD_BOOST
            scored.append((score, chunk))
    scored.sort(key=lambda pair: pair[0], reverse=True)
    return [
        {
            "score": score,
            "title": chunk.get("title"),
            "objectType": chunk.get("objectType"),
            "source": chunk.get("source"),
            "text": chunk.get("text"),
        }
        for score, chunk in scored[:limit]
    ]


def _tokenize(text: str) -> list[str]:
    return [
        token
        for token in "".join(c.lower() if c.isalnum() else " " for c in text).split()
        if len(token) > 1
    ]


# ---------------------------------------------------------------------------
# Tool registry + MCP result helpers
# ---------------------------------------------------------------------------

TOOLS: list[dict[str, Any]] = [
    {
        "name": "npdev_validate",
        "description": (
            "Full structural + semantic validation of a model.json (the generator's own checks), "
            "no generation. Returns npdev-validation-report.v2 with per-diagnostic "
            "path/location(file, line, caret)/concept/field/suggestedFix. Loop: write -> validate -> fix -> re-validate."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "model_path": {"type": "string", "description": "Absolute or repo-relative path to model.json."}
            },
            "required": ["model_path"],
        },
    },
    {
        "name": "npdev_validate_structural",
        "description": (
            "FAST JSON-Schema shape check of a model.json (seconds, no Gradle): misspelled keys, "
            "missing/wrong-typed properties. Blind to cross-references, so finish with "
            "npdev_validate before generating."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "model_path": {"type": "string", "description": "Absolute or repo-relative path to model.json."}
            },
            "required": ["model_path"],
        },
    },
    {
        "name": "npdev_inspect_app",
        "description": (
            "Read-only summary of an existing app model: concepts (with fields), flows, events, "
            "panels, procedures, capabilities, queries, and counts. Use before adding to a model so "
            "you extend existing concepts instead of duplicating them."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {"model_path": {"type": "string"}},
            "required": ["model_path"],
        },
    },
    {
        "name": "npdev_inspect_bonds",
        "description": (
            "Analyze all references/bonds in a model: source/target, via anchor, cardinality, "
            "onDelete, truth-edge direction, and migration risks (missing anchor, dangling-FK precheck)."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {"model_path": {"type": "string"}},
            "required": ["model_path"],
        },
    },
    {
        "name": "npdev_list_schemas",
        "description": "List NPDev schema names. Author model.json against 'model'.",
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "npdev_get_schema",
        "description": (
            "Exact JSON Schema by name: 'model' (canonical model.json -- the one to author), "
            "'custom-panel', 'custom-procedure', 'config'. 'ai-model' is a deprecated dialect."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {"schema_name": {"type": "string"}},
            "required": ["schema_name"],
        },
    },
    {
        "name": "npdev_get_constrained_schema",
        "description": (
            "A schemas/ai grammar reduced to what structured-output APIs accept, for use as a "
            "generation constraint (shape only; semantics need npdev_validate). 'model' has no "
            "constrained form. 'ai-model' is deprecated."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "schema_name": {
                    "type": "string",
                    "description": "e.g. 'custom-panel', 'custom-procedure'.",
                },
                "refresh": {"type": "boolean", "description": "Force re-derivation even if the cached copy looks current."},
            },
            "required": ["schema_name"],
        },
    },
    {
        "name": "npdev_core_context",
        "description": (
            "The stable, prompt-cacheable authoring prefix: contract, canonical value reference, "
            "golden models. Put it FIRST (behind a cache breakpoint), npdev_app_context after. "
            "manifest_only returns just its hash + sections."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "manifest_only": {
                    "type": "boolean",
                    "description": "Return the manifest (contentSha256, bytes, sections) instead of the bundle text.",
                },
                "refresh": {"type": "boolean", "description": "Force a rebuild even if the bundle looks current."},
                "variant": {
                    "type": "string",
                    "enum": ["full", "compact"],
                    "description": "compact = ~25 % smaller (no interview/tool-loop sections, value reference limited to "
                                   "concepts/roles/flows/events/queries/capabilities); same pass rate on "
                                   "the bench. Default full.",
                },
            },
        },
    },
    {
        "name": "npdev_app_context",
        "description": (
            "The per-app half, placed after npdev_core_context: what THIS model already contains "
            "(concepts, flows, events, panels, counts) so you extend it instead of duplicating."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "model_path": {"type": "string", "description": "Path to the app's model.json."},
                "schema_name": {
                    "type": "string",
                    "description": "Optional: also embed this constrained schema (e.g. 'custom-panel'). Default none.",
                },
            },
            "required": ["model_path"],
        },
    },
    {
        "name": "npdev_docs",
        "description": (
            "NPDev explained: what it is, how it works, its concepts, features, commands and every DSL keyword. No "
            "arguments: an introduction and the list of topics. `topic` returns one section ('concepts/1', "
            "'keywords/flow'); `query` finds sections. Use it to answer questions about NPDev; to write a model, "
            "npdev_core_context."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "topic": {"type": "string", "description": "A guide or section id from the list, or a keyword's object kind."},
                "query": {"type": "string", "description": "English words to look for, e.g. 'row level access'."},
                "limit": {"type": "integer", "minimum": 1, "maximum": 10},
            },
        },
    },
    {
        "name": "npdev_search_examples",
        "description": (
            "Retrieve real, working NPDev example snippets (from docs + verified sample apps) "
            "relevant to a query, e.g. 'cascade delete bond' or 'flow that waits for an event'. "
            "Grounds authoring in idiomatic precedent."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "query": {"type": "string"},
                "limit": {"type": "integer", "minimum": 1, "maximum": 20},
            },
            "required": ["query"],
        },
    },
    {
        "name": "npdev_pack_search",
        "description": (
            "Find reusable packs for a need in plain words (e.g. 'track sales leads', 'valid Brazilian tax ids'). "
            "Returns one catalog line per pack: id|kind|area|trust|need|requires. Prefer a catalog pack to writing "
            "the same concepts yourself; trust is draft < verified < certified. Then call npdev_pack_card."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "need": {"type": "string", "description": "the user need in plain words"},
                "area": {"type": "string", "description": "optional: only this area (sales, finance, people, ...)"},
                "limit": {"type": "integer", "minimum": 1, "maximum": 20},
            },
            "required": ["need"],
        },
    },
    {
        "name": "npdev_pack_card",
        "description": (
            "The card of one catalog pack (about 300 tokens): concepts with key fields and states, roles to bind, "
            "flows, events, screens, the piece of the model root (packs and provides) that consumes it, and its main limit."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {"id": {"type": "string", "description": "pack id from npdev_pack_search"}},
            "required": ["id"],
        },
    },
    {
        "name": "npdev_search_fix",
        "description": (
            "Precedent fixes for a validator diagnostic, matched by normalized failure signature "
            "(identifiers templated out), else by keywords. Call it on an npdev_validate error "
            "before guessing a correction. A bare code returns its meaning plus wrong and fixed models."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "message": {"type": "string", "description": "The diagnostic message text to resolve."},
                "path": {"type": "string", "description": "Optional JSON pointer from the diagnostic."},
                "concept": {"type": "string", "description": "Optional concept name to template out."},
                "field": {"type": "string", "description": "Optional field name to template out."},
                "limit": {"type": "integer", "minimum": 1, "maximum": 20},
            },
            "required": ["message"],
        },
    },
    {
        "name": "npdev_check_support",
        "description": (
            "Is a feature a known gap, constraint or lifted boundary? Takes a ledger id ('REG-244') "
            "or free text ('file upload'); returns its tracked status with notes, or 'unknown' "
            "(never a fabricated 'supported'). Whether a shape is authorable: npdev_get_schema."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "feature": {"type": "string", "description": "A ledger id or a free-text feature phrase."},
            },
            "required": ["feature"],
        },
    },
    {
        "name": "npdev_graph_explain",
        "description": (
            "Why does this element exist? From a generated app's npdev/semantic-graph.json: what "
            "references it and what it references, or an explicit no-recorded-edges result. "
            "Needs one prior npdev_generate."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "graph_path": {
                    "type": "string",
                    "description": (
                        "Path to the app's npdev/semantic-graph.json, e.g. "
                        "<appOutput>/npdev-generated/src/main/resources/npdev/semantic-graph.json."
                    ),
                },
                "name": {"type": "string", "description": "The element's name, e.g. 'CanaryTask'."},
                "kind": {
                    "type": "string",
                    "description": "Optional node kind (concept, flow, event, panel, ...) to disambiguate a name reused across kinds.",
                },
            },
            "required": ["graph_path", "name"],
        },
    },
    {
        "name": "npdev_graph_reuse",
        "description": (
            "What would I reuse for this intent? Ranks a generated app's semantic-graph elements "
            "by keyword overlap with free text, with each candidate's edges. Keyword match only: "
            "an empty result means no name matched, not that nothing relevant exists."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "graph_path": {
                    "type": "string",
                    "description": (
                        "Path to the app's npdev/semantic-graph.json, e.g. "
                        "<appOutput>/npdev-generated/src/main/resources/npdev/semantic-graph.json."
                    ),
                },
                "intent": {"type": "string", "description": "Free text describing what you're about to build."},
                "limit": {"type": "integer", "minimum": 1, "maximum": 20},
            },
            "required": ["graph_path", "intent"],
        },
    },
    {
        "name": "npdev_author_tier",
        "description": (
            "Ranks reuse > specialization > new concept > untrusted extension for an authoring "
            "intent, with reasons. Reuse needs graph_path; specialization needs app_model_path "
            "(probed with the real DSL resolver). A tier without its input is reported skipped, "
            "and an untrusted-extension verdict with skipped tiers is flagged as a risk."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "intent": {"type": "string", "description": "Free text describing what you're about to author."},
                "proposal": {
                    "type": "object",
                    "description": (
                        "The candidate concept/element -- at least 'name', plus any of "
                        "javaHook/implementation/metadata.untrustedExtensionEntrypoint if it "
                        "declares an untrusted-extension escape hatch."
                    ),
                },
                "graph_path": {
                    "type": "string",
                    "description": "Path to an existing app's npdev/semantic-graph.json, for reuse-ranking.",
                },
                "app_model_path": {
                    "type": "string",
                    "description": "Path to an existing app's model.json, for the specialization probe.",
                },
                "limit": {"type": "integer", "minimum": 1, "maximum": 20},
            },
            "required": ["intent", "proposal"],
        },
    },
    {
        "name": "npdev_migration_diff",
        "description": (
            "Classify a model change (baseline model.json -> current model.json) as METADATA_ONLY / "
            "SAFE_ADDITIVE / BACKFILL_REQUIRED / MANUAL_REVIEW, with a per-item reason list -- no live "
            "database involved, no app build. Use before changing an existing app's concepts/fields."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "baseline": {"type": "string", "description": "Path to the previous model.json the app was last generated from."},
                "current": {"type": "string", "description": "Path to the current (candidate) model.json."},
            },
            "required": ["baseline", "current"],
        },
    },
    {
        "name": "npdev_author_diff_gate",
        "description": (
            "AI Authoring Contract check (pure): candidate model.json vs its previous version + "
            "manifest -- removals declared or renamedFrom-marked, no rename bundled with a shape "
            "change, version increased, no undeclared access/invariant/sensitive change. "
            "Self-correct with it before npdev_author_submit; manifest optional here."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "previous": {"type": "string", "description": "Path to the previous model.json (I1)."},
                "submitted": {"type": "string", "description": "Path to the candidate model.json."},
                "manifest": {"type": "string", "description": "Path to a npdev-authoring-submission.v1 manifest JSON file."},
            },
            "required": ["previous", "submitted"],
        },
    },
    {
        "name": "npdev_author_submit",
        "description": (
            "npdev_author_diff_gate's check, then on PASS archives the previous model. manifest "
            "REQUIRED. Does not install the model or touch a live app; BACKFILL_REQUIRED/"
            "MANUAL_REVIEW still need Owner acknowledgment via the app's schema-ack flow."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "previous": {"type": "string", "description": "Path to the previous model.json (I1)."},
                "submitted": {"type": "string", "description": "Path to the candidate model.json."},
                "manifest": {"type": "string", "description": "Path to a npdev-authoring-submission.v1 manifest JSON file."},
                "archive_dir": {"type": "string", "description": "Where the previous model is archived on acceptance. Default: <app root>/model-history/."},
            },
            "required": ["previous", "submitted", "manifest"],
        },
    },
    {
        "name": "npdev_impact",
        "description": (
            "ONE change preview for a baseline/current pair (same kind). model.json: migration "
            "classification + xref usage (narrow with 'of') + authoring diff-gate. pack.json: "
            "ADDITIVE/BREAKING/PATCH pack diff. No build. Report carries 'limitations' and "
            "'problemsFound'."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "baseline": {"type": "string", "description": "Previous model.json or pack.json."},
                "current": {"type": "string", "description": "Current (candidate) model.json or pack.json."},
                "of": {"type": "string", "description": "model.json pairs only: narrow xref usage to Concept.field / Concept / kind:Name."},
                "manifest": {"type": "string", "description": "model.json pairs only: a npdev-authoring-submission.v1 manifest, for a real authoring-gate compliance check."},
            },
            "required": ["baseline", "current"],
        },
    },
    {
        "name": "npdev_generate",
        "description": (
            "Run the REAL NPDev generator to produce a runnable app from a validated model + config. "
            "Slow and writes to disk -- gate this behind confirmation in your client. Validate first."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "model": {"type": "string", "description": "Path to a validated model.json."},
                "config": {
                    "type": "string",
                    "description": CONFIG_ARG_HINT,
                },
                "output": {
                    "type": "string",
                    "description": "Where the finished, runnable app is assembled (any path).",
                },
            },
            "required": ["model", "config", "output"],
        },
    },
    {
        "name": "npdev_build_review_pack",
        "description": (
            "ADR-0009: builds a redacted, chunked external-AI review pack for one mission "
            "(scripts/external-review/missions.json) -- no egress happens here, the pack is only "
            "written locally for review. Fails closed if the sanitizer finds a secret-shaped pattern "
            "or a requested path is a findings/conclusions doc. Never sends anything to a vendor."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "mission_id": {"type": "string", "description": "e.g. 'M2-SEC-ROWAUTHZ' -- see missions.json."},
                "commit": {"type": "string", "description": "Optional: override the mission's pinned git commit."},
                "repo_root": {"type": "string", "description": "Optional: repo root the mission's paths are relative to."},
                "paths": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": "Optional additional/override repo-relative paths (required for M1/M6, which declare none in missions.json).",
                },
            },
            "required": ["mission_id"],
        },
    },
    {
        "name": "npdev_new_app",
        "description": (
            "Create a new app folder (model.json, config.json, database, first git commit). The folder "
            "must be empty or absent and outside the NPDev clone. Then edit model.json, npdev_validate, "
            "npdev_run."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "folder": {"type": "string", "description": "Absolute path of the folder to create."},
                "from_sample": {"type": "string", "description": "Optional sample to start from (`npdev init --list`)."},
                "engine": {"type": "string", "description": "Optional database engine (`npdev engines`). Default h2local."},
            },
            "required": ["folder"],
        },
    },
    {
        "name": "npdev_run",
        "description": (
            "Build and start the app in a folder, into '<folder>-app'. Same result and codes as "
            "npdev_build_and_run. Slow, writes to disk -- confirm first."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "folder": {"type": "string", "description": "Absolute path of the folder holding model.json."},
                "port": {"type": "integer", "description": "Server port. Default 8080."},
                "timeout": {"type": "integer", "description": "Seconds for generate, build and boot. Default 420."},
            },
            "required": ["folder"],
        },
    },
    {
        "name": "npdev_build_and_run",
        "description": (
            "GENERATE -> BUILD -> BOOT -> READY in one call. Returns {phase, ok, diagnostics"
            "[{phase,code,message,suggestedFix,helpKey}], baseUrl, logExcerpt}. Codes: PORT_IN_USE, "
            "SCHEMA_IMPACT_UNACKNOWLEDGED, JAR_NOT_FOUND, STALE_CACHE, MIGRATION_CLAIM_HELD, "
            "JAVA_NOT_FOUND, else GENERATE_FAILED/BUILD_FAILED/BOOT_TIMEOUT/BOOT_FAILED. 'timeout' "
            "bounds the whole run; failure tears down, READY leaves the JVM running at baseUrl. "
            "Slow, writes to disk -- confirm first."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "model": {"type": "string", "description": "Path to a validated model.json."},
                "config": {
                    "type": "string",
                    "description": CONFIG_ARG_HINT,
                },
                "output": {
                    "type": "string",
                    "description": "Directory to assemble the final generated app into (same meaning as npdev_generate's own 'output').",
                },
                "port": {"type": "integer", "description": "Server port to boot on. Default 8080."},
                "timeout": {
                    "type": "integer",
                    "description": "Overall wall-clock budget in seconds across GENERATE+BUILD+BOOT. Default 420.",
                },
                "baseline_model": {
                    "type": "string",
                    "description": (
                        "Optional: a previously-generated model.json to diff 'model' against. If the "
                        "change classifies as METADATA_ONLY (Move 10 C1), takes the C2 fast path "
                        "(swap compiled-model.json + re-sign, skip the full build) automatically."
                    ),
                },
                "keep_running": {
                    "type": "boolean",
                    "description": "Skip the PORT_IN_USE pre-flight refusal (default: refused outright if something is already listening on 'port').",
                },
            },
            "required": ["model", "config", "output"],
        },
    },
    {
        "name": "npdev_test_model",
        "description": (
            "Run the model's own tests (*.scenario.json) in seconds, with no app to build: seed rows, run a flow "
            "as a role, check the result, the refusal and the stored rows. How to write them: "
            "npdev_search_examples 'model tests'."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "model_path": {"type": "string", "description": "Absolute path of a validated model.json."},
                "scenarios": {"type": "string", "description": "Absolute path of the folder holding *.scenario.json."},
                "timeout": {"type": "integer", "description": "Seconds. Default 300."},
            },
            "required": ["model_path", "scenarios"],
        },
    },
    {
        "name": "npdev_close_loop",
        "description": (
            "Intent -> validated model -> running app -> runtime proof in ONE call: diffGate -> "
            "validate -> classify -> build_and_run -> every *.scenario.json in 'scenarios' against "
            "the booted app, stopping at the first refusal. Returns npdev-closed-loop-report.v1 "
            "{ok, stoppedAt, diffGate, validate, classification, run, acceptance}. Slow, writes to "
            "disk -- confirm first."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "previous": {"type": "string", "description": "Path to the app's currently-live/previously-accepted model.json (I1)."},
                "submitted": {"type": "string", "description": "Path to the Author's newly-submitted model.json."},
                "manifest": {
                    "type": "string",
                    "description": (
                        "npdev-authoring-submission.v1 manifest; its 'request' is the intent. "
                        "Omitted -> refused at diffGate (AUTHORING_MANIFEST_MISSING)."
                    ),
                },
                "diff_gate_output": {"type": "string", "description": "Directory the diffGate's own report is written under."},
                "config": {"type": "string", "description": CONFIG_ARG_HINT},
                "output": {"type": "string", "description": "Directory to assemble the final generated app into."},
                "scenarios": {"type": "string", "description": "Directory containing *.scenario.json acceptance fixtures -- the runtime-proof layer."},
                "port": {"type": "integer", "description": "Server port to boot on. Default 8080."},
                "timeout": {"type": "integer", "description": "Overall wall-clock budget in seconds across the WHOLE chain (diffGate..acceptance). Default 420."},
                "profile": {"type": "string", "description": "Spring profile to activate at boot. Default 'dev'."},
                "api_key": {"type": "string", "description": "X-Api-Key for the scenarios' calls. Leave out: an API-key app's own key is used, and an app with accounts (auth.mode jwt) is signed in to with its secrets/FIRST_ADMIN.txt."},
                "require_db_definition": {"type": "boolean", "description": "Fail if db.definition.json is missing instead of defaulting to an InMemory database."},
                "keep_running": {"type": "boolean", "description": "Skip the PORT_IN_USE pre-flight refusal (default: refused outright)."},
            },
            "required": ["previous", "submitted", "config", "output", "scenarios"],
        },
    },
    {
        "name": "npdev_ingest_review_verdict",
        "description": (
            "ADR-0009: validates a verdict JSON file (must carry recordKind:'external-ai-verdict', "
            "noRepoAccess:true, autoApplied:false) and, only if it passes, records a RUN entry at "
            "docs/external-ai-review/runs/<mission>.json for the external-AI-review gate. Never "
            "auto-applies anything a verdict recommends -- it only files the record."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "mission_id": {"type": "string"},
                "vendor_id": {"type": "string", "description": "e.g. 'openai', 'gemini', 'xai'."},
                "verdict_file": {"type": "string", "description": "Path to the verdict JSON file."},
                "pack_manifest_sha256": {
                    "type": "string",
                    "description": "Required unless the verdict file itself carries packManifestSha256.",
                },
            },
            "required": ["mission_id", "vendor_id", "verdict_file"],
        },
    },
]

# ---------------------------------------------------------------------------
# Tool metadata: a human `title` and MCP `annotations` for every tool above
# ---------------------------------------------------------------------------
#
# Each row was decided by reading what the tool (and the CLI command or script behind it) actually does,
# not from its name. The hints are advisory -- the spec says clients MUST treat annotations from an
# untrusted server as untrusted -- but they drive parallel calls, plan mode, and connector grouping.
#
# "Read-only" here means: never changes the user's models, generated apps, ledger or any tracked repo
# file. It MAY refresh a regenerable cache or report under a build directory (the core-context bundle,
# a derived constrained schema, the validation journal under <Build>/npdev-ai/capture, the
# build/npdev-authoring|npdev-migration-diff report the Gradle gate writes), and author_tier writes a
# probe file beside the app model and deletes it in a `finally`. Those are the reasons readOnlyHint is
# true for those tools anyway, so a reviewer can disagree with the rule instead of the row.
#
# openWorldHint is false on every tool: each one works on local files, local processes and NPDev's own
# knowledge indexes; none contacts a third party on purpose (a first generate/build also downloads Gradle
# dependencies -- build infrastructure, not something the caller steers). npdev_build_review_pack and
# npdev_ingest_review_verdict never send anything to a vendor either: they only write local files.
#
# destructiveHint/idempotentHint are stated only for the tools that write (readOnlyHint false):
#   destructive  = replaces or deletes something that existed before the call
#   idempotent   = the same arguments a second time leave the environment as the first call did

_READ_ONLY = {"readOnlyHint": True, "openWorldHint": False}


def _writes(*, destructive: bool, idempotent: bool) -> dict[str, bool]:
    return {"readOnlyHint": False, "destructiveHint": destructive, "idempotentHint": idempotent,
            "openWorldHint": False}


TOOL_META: dict[str, tuple[str, dict[str, bool]]] = {
    # -- validation and inspection: read a model, report on it --------------------------------------------
    "npdev_validate": ("Validate model", _READ_ONLY),
    "npdev_validate_structural": ("Validate model shape (fast)", _READ_ONLY),
    "npdev_inspect_app": ("Inspect app model", _READ_ONLY),
    "npdev_inspect_bonds": ("Inspect model bonds", _READ_ONLY),
    # -- schemas and authoring context: serve files / prebuilt bundles ----------------------------------
    "npdev_list_schemas": ("List schemas", _READ_ONLY),
    "npdev_get_schema": ("Get schema", _READ_ONLY),
    "npdev_get_constrained_schema": ("Get constrained schema", _READ_ONLY),
    "npdev_core_context": ("Get authoring context", _READ_ONLY),
    "npdev_app_context": ("Get app context", _READ_ONLY),
    # -- retrieval over the prebuilt indexes ---------------------------------------------------------------
    "npdev_docs": ("Read the NPDev guides", _READ_ONLY),
    "npdev_search_examples": ("Search examples", _READ_ONLY),
    "npdev_pack_search": ("Search packs", _READ_ONLY),
    "npdev_pack_card": ("Get pack card", _READ_ONLY),
    "npdev_search_fix": ("Search fixes for a diagnostic", _READ_ONLY),
    "npdev_check_support": ("Check feature support", _READ_ONLY),
    # -- analysis of a generated app's graph and of a model change (reports only, nothing applied) ------
    "npdev_graph_explain": ("Explain a graph element", _READ_ONLY),
    "npdev_graph_reuse": ("Find reusable elements", _READ_ONLY),
    "npdev_author_tier": ("Rank authoring tier", _READ_ONLY),
    "npdev_migration_diff": ("Classify model change", _READ_ONLY),
    "npdev_author_diff_gate": ("Check authoring diff gate", _READ_ONLY),
    "npdev_impact": ("Preview change impact", _READ_ONLY),
    # Runs flows against an in-memory store; writes only its report under <Build>/npdev-acceptance.
    "npdev_test_model": ("Run model tests", _READ_ONLY),
    # -- writers --------------------------------------------------------------------------------------------
    # Copies the previous model to <archive_dir>/<version>-<sha256>.json on PASS: a new, content-named file,
    # never an overwrite of different content, and the same call twice writes the same file.
    "npdev_author_submit": ("Submit model change", _writes(destructive=False, idempotent=True)),
    # `generate app` runs with --clean --cleanFinalApp: the output directory (and its ArtifactNP sibling) is
    # emptied and rebuilt. Deterministic, so a second identical call ends in the same tree.
    "npdev_generate": ("Generate app", _writes(destructive=True, idempotent=True)),
    # Same clean rebuild, then builds it and leaves a JVM listening on `port` (a second call is refused with
    # PORT_IN_USE unless keep_running): not idempotent.
    "npdev_build_and_run": ("Build and run app", _writes(destructive=True, idempotent=False)),
    # `npdev init` refuses a non-empty folder, so it never replaces anything and a second call is refused.
    "npdev_new_app": ("Create a new app", _writes(destructive=False, idempotent=False)),
    # build_and_run with the paths derived from the app folder: the same clean rebuild and listening JVM.
    "npdev_run": ("Run an app folder", _writes(destructive=True, idempotent=False)),
    # build_and_run plus a diff-gate report and the acceptance scenarios driven against the booted app.
    "npdev_close_loop": ("Run closed authoring loop", _writes(destructive=True, idempotent=False)),
    # One <manifestSha256>.json under the review-pack output directory, named by its own content hash.
    "npdev_build_review_pack": ("Build review pack", _writes(destructive=False, idempotent=True)),
    # Rewrites docs/external-ai-review/runs/<mission>.json in the repo (vendors accumulate, but
    # packManifestSha256 and runAt are replaced), so a repeat call changes the file again.
    "npdev_ingest_review_verdict": ("Ingest review verdict", _writes(destructive=True, idempotent=False)),
}

# What `npdev_validate` returns in `structuredContent`: the npdev-validation-report.v2 the CLI prints. It is
# deliberately LOOSER than schemas/ai/model-validation-report.schema.json, which describes the Java
# validator's own output (additionalProperties:false): the CLI adds `hint` to a diagnostic, and
# `autoFixable` / `boundaryId` beside them, so that schema would reject the real result (verified against a
# live `npdev validate model` run). This one keeps the fields a client can rely on and allows the rest.
# `_validation_report_result` attaches structuredContent only after checking the report against THIS schema
# (a hand-rolled check, because this server has no third-party dependencies), so the spec's rule "a declared
# outputSchema means every structured result conforms" holds by construction, not by hope.
# NPDevMcp/tests/test_mcp_tool_metadata.py pins its enums to that file and cross-checks it with jsonschema.
VALIDATION_REPORT_OUTPUT_SCHEMA: dict[str, Any] = {
    "type": "object",
    "required": ["contractVersion", "status", "summary", "diagnostics"],
    "properties": {
        "contractVersion": {"const": "npdev-validation-report.v2"},
        "status": {
            "enum": ["passed", "warning", "failed"],
            "description": "passed = no errors and no warnings; warning = warnings only; failed = at least one error.",
        },
        "model": {"type": "string"},
        "summary": {
            "type": "object",
            "required": ["errors", "warnings"],
            "properties": {
                "errors": {"type": "integer", "minimum": 0},
                "warnings": {"type": "integer", "minimum": 0},
            },
        },
        "diagnostics": {
            "type": "array",
            "items": {
                "type": "object",
                "required": ["severity", "message"],
                "properties": {
                    "layer": {"type": "string"},
                    "severity": {"type": "string", "description": "error | warning | info"},
                    "code": {"type": "string"},
                    "message": {"type": "string"},
                    "path": {"type": "string"},
                    "concept": {"type": "string"},
                    "field": {"type": "string"},
                    "section": {"type": "string"},
                    "ruleName": {"type": "string"},
                    "suggestedFix": {"type": "string"},
                    "helpKey": {"type": "string"},
                    "hint": {"type": "string"},
                    "boundaryId": {"type": "string"},
                },
            },
        },
        "autoFixable": {"type": "object"},
    },
}

TOOL_OUTPUT_SCHEMAS: dict[str, dict[str, Any]] = {"npdev_validate": VALIDATION_REPORT_OUTPUT_SCHEMA}


def _with_metadata(tool: dict[str, Any]) -> dict[str, Any]:
    """The tool dict as `tools/list` serves it: name, title, description, inputSchema, [outputSchema], annotations.

    `title` is both top-level (2025-06-18 tool field) and `annotations.title` (the older place some clients and
    the connector checklist read). A tool without a TOOL_META row stops the server at import, so a new tool
    cannot ship un-annotated.
    """
    name = tool["name"]
    if name not in TOOL_META:
        raise RuntimeError(f"tool {name!r} has no TOOL_META row (title + annotations)")
    title, hints = TOOL_META[name]
    served: dict[str, Any] = {"name": name, "title": title, "description": tool["description"],
                              "inputSchema": tool["inputSchema"]}
    if name in TOOL_OUTPUT_SCHEMAS:
        served["outputSchema"] = TOOL_OUTPUT_SCHEMAS[name]
    served["annotations"] = {"title": title, **hints}
    return served


TOOLS = [_with_metadata(tool) for tool in TOOLS]

TOOL_HANDLERS = {
    "npdev_validate": tool_validate,
    "npdev_validate_structural": tool_validate_structural,
    "npdev_inspect_app": tool_inspect_app,
    "npdev_inspect_bonds": tool_inspect_bonds,
    "npdev_list_schemas": tool_list_schemas,
    "npdev_get_schema": tool_get_schema,
    "npdev_get_constrained_schema": tool_get_constrained_schema,
    "npdev_core_context": tool_core_context,
    "npdev_app_context": tool_app_context,
    "npdev_docs": tool_docs,
    "npdev_search_examples": tool_search_examples,
    "npdev_search_fix": tool_search_fix,
    "npdev_pack_search": tool_pack_search,
    "npdev_pack_card": tool_pack_card,
    "npdev_check_support": tool_check_support,
    "npdev_graph_explain": tool_graph_explain,
    "npdev_graph_reuse": tool_graph_reuse,
    "npdev_author_tier": tool_author_tier,
    "npdev_migration_diff": tool_migration_diff,
    "npdev_author_diff_gate": tool_author_diff_gate,
    "npdev_author_submit": tool_author_submit,
    "npdev_impact": tool_impact,
    "npdev_test_model": tool_test_model,
    "npdev_generate": tool_generate,
    "npdev_new_app": tool_new_app,
    "npdev_run": tool_run,
    "npdev_build_and_run": tool_build_and_run,
    "npdev_close_loop": tool_close_loop,
    "npdev_build_review_pack": tool_build_review_pack,
    "npdev_ingest_review_verdict": tool_ingest_review_verdict,
}


def _text(text: str) -> dict[str, Any]:
    return {"content": [{"type": "text", "text": text}], "isError": False}


def _text_error(text: str) -> dict[str, Any]:
    return {"content": [{"type": "text", "text": text}], "isError": True}


def _passthrough(result: dict[str, Any]) -> dict[str, Any]:
    stdout = (result.get("stdout") or "").strip()
    if result.get("ok") and stdout:
        return _text(stdout)
    detail = (result.get("stderr") or result.get("error") or stdout or "command failed").strip()
    return _text_error(detail)


def _conforms(value: Any, schema: dict[str, Any]) -> bool:
    """True when `value` satisfies `schema`, for the JSON-Schema subset VALIDATION_REPORT_OUTPUT_SCHEMA uses:
    type (object/array/string/integer), enum, const, required, properties, items, minimum. Any other keyword
    (description, ...) is ignored. This server has no third-party dependencies, so it cannot import jsonschema;
    the tests cross-check this function against jsonschema where that is installed."""
    if "const" in schema and value != schema["const"]:
        return False
    if "enum" in schema and value not in schema["enum"]:
        return False
    expected = schema.get("type")
    if expected == "object":
        if not isinstance(value, dict):
            return False
    elif expected == "array":
        if not isinstance(value, list):
            return False
    elif expected == "string":
        if not isinstance(value, str):
            return False
    elif expected == "integer":
        if isinstance(value, bool) or not isinstance(value, int):
            return False
    if "minimum" in schema and (isinstance(value, bool) or not isinstance(value, (int, float))
                                or value < schema["minimum"]):
        return False
    if isinstance(value, dict):
        if any(key not in value for key in schema.get("required", ())):
            return False
        for key, sub in (schema.get("properties") or {}).items():
            if key in value and not _conforms(value[key], sub):
                return False
    if isinstance(value, list) and isinstance(schema.get("items"), dict):
        return all(_conforms(item, schema["items"]) for item in value)
    return True


def _validation_report_result(stdout: str) -> dict[str, Any]:
    """`npdev_validate`'s result for the CLI's stdout. Always the same text block; `structuredContent` is the
    parsed report, and only when it fits VALIDATION_REPORT_OUTPUT_SCHEMA, so a declared outputSchema is never
    contradicted by what is sent. A model that FAILS validation is still a normal result (isError false, the
    verdict is the `status` field). Stdout that is not a conforming report is not a validation result at all:
    it goes out as an error, text unchanged, with no structuredContent."""
    try:
        report = json.loads(stdout)
    except ValueError:
        report = None
    if not _conforms(report, VALIDATION_REPORT_OUTPUT_SCHEMA):
        return _text_error(stdout)
    return {"content": [{"type": "text", "text": stdout}], "structuredContent": report, "isError": False}


# ---------------------------------------------------------------------------
# JSON-RPC 2.0 stdio loop (MCP)
# ---------------------------------------------------------------------------

def handle_request(message: dict[str, Any]) -> dict[str, Any] | None:
    method = message.get("method")
    msg_id = message.get("id")

    if method == "initialize":
        params = message.get("params")
        requested = params.get("protocolVersion") if isinstance(params, dict) else None
        # A version this server supports is echoed; anything else (absent, wrong type, "1999-01-01") is
        # answered with the latest one it supports, never echoed back as if it were understood.
        protocol_version = requested if requested in MCP_SUPPORTED_VERSIONS else MCP_LATEST_VERSION
        return _result(msg_id, {
            "protocolVersion": protocol_version,
            "capabilities": {"tools": {}},
            "serverInfo": {"name": SERVER_NAME, "version": SERVER_VERSION},
            # Sent once per session, so the one dialect rule costs one line, not one per tool.
            "instructions": CANONICAL_HINT + " Start with npdev_core_context; npdev_validate before generating.",
        })

    if method in ("notifications/initialized", "initialized"):
        return None  # notification -- no response

    if method == "ping":
        return _result(msg_id, {})

    if method == "tools/list":
        return _result(msg_id, {"tools": TOOLS})

    if method == "tools/call":
        params = message.get("params") or {}
        name = params.get("name")
        arguments = params.get("arguments") or {}
        handler = TOOL_HANDLERS.get(name)
        if handler is None:
            return _error(msg_id, -32602, f"unknown tool: {name}")
        try:
            return _result(msg_id, handler(arguments))
        except Exception as exc:  # tool crash -> reported as tool error, not a protocol error
            return _result(msg_id, _text_error(f"{type(exc).__name__}: {exc}"))

    if msg_id is None:
        return None  # unknown notification
    return _error(msg_id, -32601, f"method not found: {method}")


def _result(msg_id: Any, result: dict[str, Any]) -> dict[str, Any]:
    return {"jsonrpc": "2.0", "id": msg_id, "result": result}


def _error(msg_id: Any, code: int, message: str) -> dict[str, Any]:
    return {"jsonrpc": "2.0", "id": msg_id, "error": {"code": code, "message": message}}


def main() -> int:
    for raw_line in sys.stdin:
        line = raw_line.strip()
        if not line:
            continue
        try:
            message = json.loads(line)
        except json.JSONDecodeError:
            sys.stdout.write(json.dumps(_error(None, -32700, "parse error")) + "\n")
            sys.stdout.flush()
            continue
        response = handle_request(message)
        if response is not None:
            sys.stdout.write(json.dumps(response) + "\n")
            sys.stdout.flush()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
