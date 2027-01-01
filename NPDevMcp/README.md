# NPDev MCP Server

Lets an external AI **drive** NPDev instead of guessing at its strict JSON. A zero-dependency
Model Context Protocol server (JSON-RPC 2.0 over stdio) that wraps the portable CLI
([`NPDevCli/npdev_cli.py`](../NPDevCli/npdev_cli.py)) and the canonical schemas.

## Tools

| Tool | What it does |
| --- | --- |
| `npdev_validate` | Full structural + semantic validation of a `model.json` **without generating** → typed `npdev-validation-report.v2` report (per-diagnostic `path`/`concept`/`field`/`suggestedFix`). **The authoring self-correction loop.** |
| `npdev_validate_structural` | The fast half of the above: JSON-Schema shape only, **no Gradle** — for the tight edit loop. Cannot see cross-reference errors, so finish with `npdev_validate`. |
| `npdev_inspect_app` | Read-only summary of an existing model (concepts/fields/flows/events/panels/…). Use to avoid duplicating concepts. |
| `npdev_inspect_bonds` | Bond/anchor/onDelete analysis + migration risks. |
| `npdev_list_schemas` / `npdev_get_schema` | Discover and fetch an exact grammar by name. `model` is the canonical `model.json` schema — the only dialect to author. `ai-model` (the older ai-model.v1 `app`/`entities`/`operation` dialect) is deprecated: still served by explicit name, with a deprecation `$comment`. |
| `npdev_get_constrained_schema` | A `schemas/ai` grammar (e.g. `custom-panel`) reduced to the subset a structured-output API accepts (`scripts/ai/derive_constrained_schemas.py`, derived on demand into `<Build>/npdev-ai/constrained/`). `model` has no constrained form (recursive, ~160 KB). |
| `npdev_core_context` | The stable, prompt-cacheable authoring prefix — contract + canonical value reference + golden models (`scripts/ai/build_core_context.py`). `manifest_only` returns just the content hash. |
| `npdev_app_context` | The volatile per-app half: this model's contents, plus a constrained schema only when `schema_name` is passed (no default — it used to default to the deprecated `ai-model`). Goes **after** the core-context prefix. |
| `npdev_docs` | NPDev explained: the guides (`docs/content/*.json`) and every DSL keyword, one section at a time. No arguments lists the topics; `query` searches them (`doc_library.py`). |
| `npdev_search_examples` | Retrieve real, working example snippets (RAG; reads `npdev-ai/rag-index.json` under the build root — `NPDEV_BUILD_ROOT`, else `<repo-parent>/Build` — see `scripts/ai/build_rag_index.py`). |
| `npdev_graph_explain` | "Why does this element exist?" — purely from a generated app's `npdev/semantic-graph.json`: which elements reference it and what it references. |
| `npdev_graph_reuse` | "What would I reuse for this intent?" — keyword-ranks existing elements in that same graph against a free-text intent, with each candidate's own wiring. |
| `npdev_search_fix` | Given a validator diagnostic, retrieve precedent fixes keyed by a normalized failure signature (identifiers templated out). |
| `npdev_pack_search` | Find reusable packs for a need in plain words; returns one catalog line per pack (`id\|kind\|area\|trust\|need\|requires`). Reads `<BuildRoot>/npr-catalog/catalog/l0.txt` (build it with `scripts/pack-repo/build-ai-catalog.py`). |
| `npdev_pack_card` | The L1 card of one catalog pack (about 300 tokens): concepts, roles to bind, flows, events, screens, the exact `packs[]` line to consume it, and its main limit. |
| `npdev_check_support` | Cheap pre-check before committing to a model shape: is a feature a known gap, constraint or already-lifted boundary? Takes a ledger id (`REG-244`) or free text. |
| `npdev_author_tier` | Ranks reuse > specialization > new concept > untrusted extension for an authoring intent, and explains each choice. |
| `npdev_author_diff_gate` | AI Authoring Contract check (no archival): verifies a candidate `model.json` against its previous version and a submission manifest. |
| `npdev_author_submit` | The same check, and on a pass archives the previous model so the next iteration can diff against it. The manifest is required. |
| `npdev_impact` | One change-preview report for a baseline/current pair: migration classification, xref usage and the other composed checks. |
| `npdev_migration_diff` | Classify a schema change safe-additive vs destructive; dry-run migration plan. |
| `npdev_test_model` | Run the model's own tests (`*.scenario.json`) in seconds, with no generated app. `ok` is true only when every test ran and passed; a refusal test that never reached the rule (a wrong flow name, a missing stub) comes back as `INVALID`. See [`docs/reference/MODEL_TESTS.md`](../docs/reference/MODEL_TESTS.md). |
| `npdev_generate` | Run the real generator. **Slow + writes to disk — gate behind confirmation.** |
| `npdev_new_app` | Create a new app folder from one absolute path (wraps `npdev init`). Writes to disk; refuses a non-empty folder. |
| `npdev_run` | `npdev_build_and_run` for an app folder: model, config and output come from the path. Slow + writes to disk. |
| `npdev_build_and_run` | Generate -> build -> boot -> ready in one call, returning structured diagnostics (`npdev_generate` stops at generate). Slow. |
| `npdev_close_loop` | Natural-language intent -> validated semantic model -> generated app -> runtime proof in one call (wraps `npdev loop run`). |
| `npdev_build_review_pack` | ADR-0009: builds a redacted, chunked external-AI review pack for one mission, written locally; fails closed if the sanitizer finds a secret. |
| `npdev_ingest_review_verdict` | ADR-0009: validates an external-AI verdict file and, only if it passes, records a run entry under `docs/external-ai-review/runs/`. |

## The loop it enables

```
author model.json → npdev_validate → typed errors? → fix → re-validate
                  → npdev_generate → npdev_build_and_run (or `npdev run app`) → done
```

`npdev_validate` returning `status: "failed"` is a **successful** tool call that returns a
report — the model failed, the tool did not. Loop on the `diagnostics` array.

## Run / register

Requires Python 3.9+ and a JDK 17 toolchain (the validator runs the generator's DSL module via
Gradle). No `pip install` needed.

```bash
python NPDevMcp/server.py       # speaks MCP on stdio
```

Register with an MCP client (e.g. Claude Code) — `claude mcp add`:

```bash
claude mcp add npdev -- python /abs/path/to/NPDev_General/NPDevMcp/server.py
```

Or as a raw client config entry:

```json
{
  "mcpServers": {
    "npdev": {
      "command": "python",
      "args": ["D:/WorkSpace/NPDev/NPDev_General/NPDevMcp/server.py"],
      "env": { "NPDEV_ROOT": "D:/WorkSpace/NPDev/NPDev_General" }
    }
  }
}
```

`NPDEV_ROOT` is optional (defaults to the repo root inferred from this file's location).

## HTTP mode (validation service)

`server.py` speaks MCP on stdio for a client that runs on this computer. For an **online** AI there is a
second, separate program, which runs on this computer: `validation_service.py` (`python NPDevMcp/validation_service.py [--mcp]
[--port N]`, or `npdev validator serve`). It takes the *content* of a model, runs the real
validator through the warm `npdev-ai-tools.jar` (it refuses to start without it; `npdev validator doctor`
says why) and answers `npdev-validation-service.v1` (`schemas/ai/npdev-validation-service-response.schema.json`).

- **Path A** (any AI that drives a browser, and you): `GET /` is a self-contained page,
  `POST /api/validate` the REST call, `GET /api/health`, `GET /api/schema/model`, `GET /api/schema/pack`. A body with a top-level string `pack` is a pack.json, not a model: it gets the checks the Manager gives a pack a browser AI writes (static rules, then a probe application that imports it) and the answer says `"kind": "pack"` (REG-352). A model split into several files is `{"model": ..., "files": {"fragments/orders.json": ...}}`, or its whole folder dropped on the page; files that did not arrive are named in `nextStep`. Binds `127.0.0.1`.
- **Path B** (`--mcp`): stateless Streamable HTTP with a six-tool **read-only allowlist**
  (`npdev_validate`, `npdev_core_context`, `npdev_search_examples`, `npdev_search_fix`,
  `npdev_check_support`, `npdev_get_schema`) -- never the stdio tool table. The secret is in
  `<Build>/validation-service/token.txt` (`npdev validator rotate-token`). **Connector form (recommended):** in
  claude.ai add the custom connector with URL `https://<domain>/mcp`, authentication "request header", header
  `Authorization`, value `Bearer <token from token.txt>`; the secret then stays out of the URL. A wrong or missing
  bearer answers 401 `{"error":"unauthorized"}` with `WWW-Authenticate: Bearer realm="npdev-validator"`.
  **Still accepted:** the path form `https://<domain>/mcp/<secret>` (no authentication; a wrong secret answers 404).
  A header and a path that differ are refused with 401. The header value is never logged. To reach it from the internet:
  `pwsh -NoProfile -File scripts/ai/Start-ValidatorTunnel.ps1 -NgrokDomain <your free ngrok domain>` (ngrok: one
  fixed address, remembered in `tunnel.json`, so the connector is added once; without a domain it falls back to a
  cloudflared quick tunnel whose address changes every run; the script never downloads a tunnel program and only
  stops processes it started).
- Safety: no body or token is ever logged (`<Build>/validation-service/logs/access.log`), the machine path
  never leaves the process, the validation journal is off unless `--capture`, 2 MB body cap, at most two
  validations at once, Origin check and a per-client rate limit on `/mcp/`.
- Tests: `python -m unittest NPDevMcp.tests.test_validation_service -v` (the validator is injected; one test
  uses the real jar). This module prints nothing on import -- `server.py` must never import it at top level.

## Online, with no computer

Every tool above that needs neither a Java installation nor files of a computer (20 of the 30: guides, schemas, searches, packs,
validation, questions about one model, and `npdev_migration_diff`, `npdev_author_diff_gate` and `npdev_impact` about a change to one)
also runs on Cloudflare's free plan, with no token and nothing to keep running. Connector for a chat AI:
`https://npdev-validator.npdev-app.workers.dev/mcp`; page for a person: `https://npdev-validator.npdev-app.workers.dev`.
There a model is passed as `model`, not as a path, and the other files of a split model as `files`; the two sides of a change go as
`baseline` and `current` (`previous` and `submitted` for the diff gate), with `baselineFiles` and so on. A pack that the model names by
`from` in a public GitHub repository is read from GitHub; private repositories, other hosts and `oci://` are not. `npdev_validate`
gives the `LINT_*` warnings there too, and checks a `pack.json` on its own. The name to give the connector is `Validador NPDev`. How to use it:
[`docs/AUTHORING_WITH_AI.md`](../docs/AUTHORING_WITH_AI.md#check-a-model-online-with-nothing-installed); how it is built and how to put
up your own copy: [`NPDevContract/portable-validator/README.md`](../NPDevContract/portable-validator/README.md).

## Notes / follow-ups

- First `npdev_validate` call compiles the DSL module (one-time). Subsequent calls reuse the
  Gradle build; latency is dominated by Gradle startup. A pre-built distribution / long-lived
  validator daemon is the planned fast-path optimization.
- Hardening follow-up: route mutating tools (`npdev_generate`) through the existing controlled
  command policy (`scripts/security/Invoke-ControlledCommand.ps1`).
