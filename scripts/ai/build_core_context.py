#!/usr/bin/env python3
"""Assemble the prompt-cacheable core-context bundle for AI authoring.

Concatenates, in a STABLE order (so it forms a cacheable prompt prefix):
  1. the authoring contract (docs/content/authoring-for-ai.json, rendered back to its original text --
     never read from docs/ai/AUTHORING_FOR_AI.md, which is GENERATED from docs/content/authoring-for-ai.yml
     by scripts/docs/generate_group_e_docs.py -- md-zero-2026-08-11 PLAN.md Phase 4),
  2. a value reference derived from the canonical model.schema.json (every enumeration, one line each),
  3. golden, verified example models (a few official samples).

The volatile per-app request is meant to go AFTER this bundle at prompt-assembly time, behind the
cache breakpoint. Output -> <Build>/npdev-ai/core-context/: bundle.md (human-facing), bundle.json
(the same text as a JSON string -- what PROGRAMS read, so no script has to read a .md file; see
main()), and manifest.json with a content hash so callers can tell when the cached prefix changed.

WHY JSON, NOT THE AUTHORED YAML: PyYAML is a repo-dev/CI-only dependency
(scripts/requirements.txt's own comment: "NOT a dependency of the shipped CLI itself"), and this
script can run on a real end-user machine same as scripts/ai/build_rag_index.py (found live running
the first-run harness against Phase 5's own work, when build_rag_index.py's `import yaml` broke
`npdev setup` on a fresh install -- same fix applied here pre-emptively). docs/content/authoring-for-ai.json
carries the identical data, stdlib-readable.

Usage: python scripts/ai/build_core_context.py [--compact | --detail lean|standard|full] [--out <dir>]
"""

from __future__ import annotations

import hashlib
import json
import sys
from pathlib import Path

from npdev_ai_common import ai_out_dir, repo_root

# No whole schema is inlined. The three schemas/ai/ schemas that used to sit here (ai-model,
# custom-panel, custom-procedure) describe the older ai-model.v1 dialect (`app`/`entities`/flow
# `operation: list|read`), not the canonical model.json the validator checks and the golden
# examples below use -- 62 % of the bundle taught a second, contradictory language, and AI
# authors mixed the two (BENCH full-gemini-1 / nemotron: `input.mode: list|read` was the most
# frequent validation error). Their place is taken by value_reference(): every enumeration of
# the canonical schema, derived at build time so it can never drift from the validator.
CANONICAL_SCHEMA = Path("NPDevContract") / "schemas" / "model.schema.json"

# Golden examples, in MINIMAL form (F3 2026-10-31): no CRUD flows, no persistence/eventBus
# capability or binding, no invariant restating required/unique, no default ui.label. The
# golden-* models are slim twins of simple-contact-intake / medium-expense-approval, which stay
# as they are because generator/kernel tests depend on their content. Authors copy what the
# examples show (BENCH haiku55-core cloned contact-intake's ceremony flow), so they show only
# what is needed.
GOLDEN_SAMPLES = [
    "golden-contact-intake",
    "golden-shop",
    "simple-workorder-workflow",
    # a flow that waits for an event; only the full bundle has room for it (core-context-compact.json)
    "golden-expense-approval",
]

# Optional 2-4 line lead-in printed above a golden example: what it teaches that the others do not.
# BENCH: workflow-roles prompts scored 0 % while no example showed roles or a lifecycle, and authors
# invented `permissions: ["x:create"]`, lifecycle-level `initial`/`final`, `from: [..]` arrays and
# flow steps that "set" a status.
GOLDEN_NOTES = {
    "simple-workorder-workflow": (
        "Teaches roles and a status lifecycle. `roles[].concepts` maps a concept to the operations "
        "the role may perform (read|create|update|delete); `grants` is only for platform permissions "
        "such as EXECUTE_FLOW. A create starts in the `initial` state. A status changes by updating "
        "the record's status field through the generated REST API (PUT /api/concepts/work_orders/{id}, "
        "so only roles with `update` can move it); the server refuses a move not declared in "
        "`transitions` (one `from`, one `to` each) or missing its `requiredPayload`, and publishes the "
        "transition's `event`. No flow, capability or binding is needed for this."
    ),
}


def read_text(path: Path) -> str:
    """No `if path.exists() else ""`: a missing file used to silently empty this section of the
    cacheable prompt prefix with the build still succeeding. That is a build failure now."""
    if not path.exists():
        raise FileNotFoundError(f"{path} does not exist -- the core-context bundle would silently "
                                 f"lose this section")
    return path.read_text(encoding="utf-8")


COMPACT_POLICY = Path("scripts") / "policy" / "core-context-compact.json"


def render_authoring_contract(content_path: Path, drop_prefixes: tuple = ()) -> str:
    """Reconstructs docs/content/authoring-for-ai.json (the JSON mirror of docs/content/authoring-for-ai.yml)
    back into its original markdown text -- the exact inverse used by
    scripts/docs/generate_group_e_docs.py's own render(), duplicated here (5 lines) rather than
    cross-imported from scripts/docs/, since the two directories are siblings with no shared
    package. Keep both in sync if the split-doc shape ever changes."""
    doc = json.loads(content_path.read_text(encoding="utf-8"))
    parts = doc["preamble"].split("\n")
    for section in doc["sections"]:
        if any(section["title"].startswith(prefix) for prefix in drop_prefixes):
            continue
        parts.append("#" * section["level"] + " " + section["title"])
        parts.extend(section["body"].split("\n"))
    return "\n".join(parts)


PACK_SECTION_TITLE = "Writing a pack"


def pack_section() -> str:
    """The contract's "Writing a pack" section as markdown. The compact bundle drops it (core-context-compact.json), so an
    app conversation never pays for it; only a conversation that writes a PACK appends it (P6)."""
    doc = json.loads((repo_root() / "docs" / "content" / "authoring-for-ai.json").read_text(encoding="utf-8"))
    section = next(s for s in doc["sections"] if s["title"] == PACK_SECTION_TITLE)
    lines = ["#" * section["level"] + " " + section["title"], *section["body"].split(chr(10))]
    return chr(10).join(lines).rstrip() + chr(10)


def value_reference(schema: dict, path_prefixes: tuple = (), exclude: tuple = ()) -> str:
    """One line per enumerated JSON path of the canonical model schema: `$.flows[].input.mode:
    create|update|delete|query`. Walks properties/items and every $ref/allOf/anyOf/oneOf/if-then-else
    branch, first path wins, each $def visited once per branch (the schema is recursive)."""
    defs = schema.get("$defs") or {}
    found: dict[str, list] = {}

    def walk(node, path: str, depth: int, seen: frozenset) -> None:
        if depth > 9 or not isinstance(node, dict):
            return
        ref = node.get("$ref")
        if isinstance(ref, str) and ref.startswith("#/$defs/"):
            name = ref.split("/")[-1]
            if name not in seen:
                walk(defs.get(name, {}), path, depth + 1, seen | {name})
        if isinstance(node.get("enum"), list) and len(node["enum"]) > 1:
            found.setdefault(path, node["enum"])
        for key, child in (node.get("properties") or {}).items():
            walk(child, f"{path}.{key}", depth + 1, seen)
        if isinstance(node.get("items"), dict):
            walk(node["items"], path + "[]", depth + 1, seen)
        for key in ("allOf", "anyOf", "oneOf"):
            for child in node.get(key) or []:
                walk(child, path, depth + 1, seen)
        for key in ("then", "else", "additionalProperties"):
            if isinstance(node.get(key), dict):
                walk(node[key], path, depth + 1, seen)

    walk(schema, "$", 0, frozenset())
    lines = [f"{path}: {'|'.join(str(v) for v in values)}" for path, values in found.items()
             if (not path_prefixes or path.startswith(path_prefixes))
             and not any(part in path for part in exclude)]
    return ("Every enumerated value the validator accepts, by JSON path (`[]` = any array item). "
            "A value not listed for its path is rejected.\n\n" + "\n".join(lines))


DETAIL_LEVELS = ("lean", "standard", "full")


def build_bundle(compact: bool = False, detail: str | None = None) -> tuple[str, dict]:
    """compact=True is the F4a variant: the contract without the sections a one-shot external AI
    cannot use, and a value reference filtered to the paths the three bench tiers author. The
    filter lives in scripts/policy/core-context-compact.json; the full bundle never changes."""
    root = repo_root()
    if detail is None:
        detail = "standard" if compact else "full"
    if detail not in DETAIL_LEVELS:
        raise ValueError(f"unknown detail level '{detail}' (use {', '.join(DETAIL_LEVELS)})")
    policy = {} if detail == "full" else json.loads(read_text(root / COMPACT_POLICY))
    if detail == "lean":
        policy = policy["lean"]
    golden = tuple(policy.get("goldenSamples", GOLDEN_SAMPLES))
    sections: list[str] = []
    manifest_sources: list[dict] = []

    def add(title: str, source: Path, body: str, fence: str = "", note: str = "") -> None:
        rel = str(source.relative_to(root)) if source.is_relative_to(root) else str(source)
        lead = f"{note}\n\n" if note else ""
        if fence:
            sections.append(f"## {title}\n\nSource: `{rel}`\n\n{lead}```{fence}\n{body.rstrip()}\n```\n")
        else:
            sections.append(f"## {title}\n\nSource: `{rel}`\n\n{body.rstrip()}\n")
        manifest_sources.append({"title": title, "source": rel, "bytes": len(body.encode("utf-8"))})

    sections.append(
        "# NPDev core authoring context\n\n"
        "Stable, cacheable prefix for AI authoring of NPDev `model.json`. Keep this first in the "
        "prompt (behind a cache breakpoint); put the specific app request AFTER it.\n"
    )

    authoring_content = root / "docs" / "content" / "authoring-for-ai.json"
    add("Authoring contract", authoring_content, render_authoring_contract(
        authoring_content, tuple(policy.get("dropContractSectionPrefixes", ()))))

    schema_path = root / CANONICAL_SCHEMA
    add("Value reference (canonical model.schema.json)", schema_path,
        value_reference(json.loads(read_text(schema_path)),
                        tuple(policy.get("valueReferencePathPrefixes", ())),
                        tuple(policy.get("valueReferenceExcludeSubstrings", ()))), fence="text")

    for sample in golden:
        model_path = root / "NPDevSamples" / sample / "Input" / "model.json"
        if model_path.exists():
            add(f"Golden example: {sample}", model_path, read_text(model_path), fence="json",
                note=GOLDEN_NOTES.get(sample, ""))

    bundle = "\n".join(sections)
    digest = hashlib.sha256(bundle.encode("utf-8")).hexdigest()
    manifest = {
        "generatedFrom": "scripts/ai/build_core_context.py",
        "contentSha256": digest,
        "bytes": len(bundle.encode("utf-8")),
        "sections": manifest_sources,
        "note": "Prompt-cacheable prefix. Place before the per-app request, behind a cache_control breakpoint.",
    }
    return bundle, manifest


def main(argv: list[str]) -> int:
    detail = argv[argv.index("--detail") + 1] if "--detail" in argv else ("standard" if "--compact" in argv else "full")
    compact = detail != "full"
    bundle, manifest = build_bundle(detail=detail)
    if "--out" in argv:
        # Scratch builds (benchmarks read the default dir; never overwrite it while one runs).
        out_dir = Path(argv[argv.index("--out") + 1])
        out_dir.mkdir(parents=True, exist_ok=True)
    else:
        out_dir = ai_out_dir("core-context")
    if compact:
        # Written BESIDE the full bundle, never over it: bundle.json stays what the MCP tool and
        # the bench serve by default. Feed this one to run_bench.py --knowledge-file.
        stem = "bundle-compact" if detail == "standard" else f"bundle-{detail}"
        (out_dir / f"{stem}.md").write_bytes(bundle.encode("utf-8"))
        (out_dir / f"{stem}.json").write_text(
            json.dumps({**manifest, "markdown": bundle}, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({"output": str(out_dir / f"{stem}.json"), "bytes": manifest["bytes"],
                          "sections": [{"title": x["title"], "bytes": x["bytes"]} for x in manifest["sections"]]},
                         indent=2))
        return 0
    # write_bytes, not write_text: on Windows write_text translates "\n" to "\r\n", which silently
    # made the file on disk larger than -- and a different sha256 from -- the `bytes`/
    # `contentSha256` the manifest right below advertises for the very same content. Anyone
    # verifying the bundle's integrity got a false mismatch on Windows and a match on Linux.
    (out_dir / "bundle.md").write_bytes(bundle.encode("utf-8"))
    # bundle.json carries the SAME text as a JSON string, and is what machines read. bundle.md is
    # the human-facing artifact. This split is the repo's standing "no script may read a .md file"
    # rule (CLAUDE.md, md-zero-2026-08-11) applied at the point of production rather than argued
    # about at the point of consumption: the MCP core-context tool serves this file, so the fact a
    # program needs lives in JSON and the markdown stays output-for-humans. Newlines inside a JSON
    # string are escaped, so this payload is byte-exact regardless of platform line-ending handling.
    (out_dir / "bundle.json").write_text(
        json.dumps({**manifest, "markdown": bundle}, indent=2) + "\n", encoding="utf-8"
    )
    (out_dir / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(
        {"output": str(out_dir / "bundle.md"), "bytes": manifest["bytes"],
         "contentSha256": manifest["contentSha256"],
         "sections": [s["title"] for s in manifest["sections"]]},
        indent=2,
    ))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
