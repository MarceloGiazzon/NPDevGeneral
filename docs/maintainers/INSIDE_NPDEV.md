# Inside NPDev

For someone who works on NPDev itself: who owns what, how a `model.json` becomes a running app at
class altitude, the rules that exist because something once broke, and how the checks keep them true.
The same journey from the user's side is [../FROM_IDEA_TO_RUNNING_APP.md](../FROM_IDEA_TO_RUNNING_APP.md).
The binding per-subsystem rules are in [SUBSYSTEM_CONTRACTS.md](SUBSYSTEM_CONTRACTS.md); read the
section for the subsystem you touch before the first edit.

This page names classes and scripts, never line numbers or counts: both drift, and every name below is
one `grep` away.

## 1. Orientation

| Module | Language | What it owns |
|---|---|---|
| `NPDevContract/dsl` | Java | The DSL AST, the compiled model, `JsonModelParser`, `ModelCompiler`, `SemanticValidator` |
| `NPDevContract/schemas` | JSON Schema | The contracts: model, pack, config, runtime, kernel, generator |
| `NPDevGenerator/generator` | Java | The code generator: emitters, Mustache templates in `npdev-templates/`, assembly |
| `NPDevKernel/kernel` | Java | The runtime: `KernelRunner` (also the durable flow engine), the ports, the event store |
| `NPDevKernel/adapters/*` | Java | Pluggable adapters behind the kernel ports, `*-inproc` (development) and `*-postgres` (production) pairs among them |
| `NPDevRuntimeHost` | Java / Spring | The Spring Boot template copied into every generated app. Not a built product of its own |
| `NPDevCli`, `NPDevMcp` | Python | The `npdev` command line, and the MCP server that lets an AI author models |
| `NPDevSamples` | JSON / PowerShell | Reference apps and the browser-verification harness |

Package roots are `com.npdev.dsl.v1`, `com.npdev.generator`, `com.npdev.kernel` and `com.finalexec`
(RuntimeHost). The root Gradle build wires only the DSL module; the others build through their own
settings files, and RuntimeHost consumes staged jars rather than project dependencies.

**Three layers of truth.** The repository holds the platform: code, scripts, schemas. App definitions
live outside it (`Definitions/AppGen/apps`, a separate private git repository). Build output lives in the Build root, which is
disposable. You may edit the outer layers for speed, but any change to code or scripts must land back in
the repository. Evidence and scratch go beside the repository, never in it.

**Where status lives.** Open work is `ledger/items/*.yml`, closed items are one line each in `ledger/closed.yml`;
accepted limits are `ledger/boundaries/*.yml`
with the prose companion [../ACCEPTED_BOUNDARIES.md](../ACCEPTED_BOUNDARIES.md). A process document (a
plan, findings log, handoff, status register) is working state and is not allowed in the repository:
`scripts/quality/check-doc-inventory.py` enforces it. No script may read a `.md` file, so facts a script
needs live in JSON or YAML.

## 2. The front half: model to compiled model

`ModelSourceResolver` splices context fragments, `$ref` imports and packs into one resolved source, and
rejects an unknown top-level key. `JsonModelParser` reads it (after `JsonModelSchemaValidator` has
checked it strictly against `model.schema.json`) into the AST. `SemanticValidator` and its sibling
validators then ask whether the model means anything coherent, in a fixed order; an error stops the run.
`ModelResolver` expands `extends` and `specializes`, `ModelCompiler` produces the `CompiledModel`, and
`CompiledModelCanonicalJson` writes it as deterministic JSON that the generated app loads back through the
matching reader.

The authoring-time command (`npdev validate model`, through `ModelValidatorMain`) runs the parser and the
semantic validator only. It never runs `ModelResolver` or `ModelCompiler`, so a model can pass it and still
be refused by a later gate such as `StorageCapabilityGate`.

A new top-level model field has to be threaded through `ModelSourceResolver`, both pack schemas,
`ModelResolver` and the canonical JSON reader and writer pair; this half is where a forgotten twin bites.
See the "how to extend" table below and `scripts/quality/twin-pair-registry.json`.

## 3. The back half: generation and assembly

`GeneratorMain` drives the whole run: verify the config, resolve, parse, validate, compile, compose packs,
then call `GeneratorFacade.generate`. The generator makes its refusals before a file is written:
`StorageCapabilityGate` (the chosen database engine cannot honour the model), the destructive-change
acknowledgment driven by the migration plan (`MigrationPlanEmitter`), and, at the top of the facade,
`UnenforceableAccessRuleCheck` and `AgentAccessChannelCheck`.

The facade then runs the emitters in a fixed order. Only a few of them write per-concept files (entity,
DTO, service, controller, business UI, schema realization); the rest write the runtime API (`npdev/*.json`,
including `compiled-model.json`), seeds, the model map, the authoring page, experiences, and the index
files. Two of those indexes are worth knowing: `ProvenanceIndexEmitter` records which spec node produced
which generated file (with a digest), and `SemanticGraphEmitter` records who reads, writes or references
what. After emission `GeneratedProjectionGuard` asserts that the generated code is a thin projection.

Two details that surprise people:

- A generated service is a thin call sequence into `GeneratedCrudRuntimeSupport` (permissions,
  idempotency, invariants, optimistic version, lifecycle events, audit) and `KernelRunner`. A normal app
  has no repository layer: `RepositoryEmitter` is used only when building sealed packs.
- Besides its own typed controller routes, every concept is reachable through generic RuntimeHost routes
  (page, CSV export, batch, files, comments and attachments, public read, metadata). A security review
  covers both families.

`TemplateEngine` renders Mustache templates (context keys sorted, for determinism). All writes go through
`GeneratedSourceWriter`, where `RegenerationPolicy` decides overwrite versus keep. `FinalAppAssembler`
then builds the app folder: it wipes the root while sparing exactly `data`, `logs` and `secrets`, copies
the RuntimeHost template, materializes `build.gradle`, stages the runtime libraries and links sealed
packs. Last, `OperationalRunbookEmitter` writes the `_ops` toolbox (`Build-FinalApp.ps1`, `Start-App.ps1`
and the rest). Because the Java layer runs last, a directory spared by a PowerShell list but not by
`FinalAppAssembler.PRESERVED_APP_DIRECTORIES` is deleted again with no error.

Schema evolution is its own machinery: `MigrationPlanEmitter` diffs against the previous compiled model,
and `SchemaLifecycleExecutor` applies the result at boot. See
[../SCHEMA_EVOLUTION.md](../SCHEMA_EVOLUTION.md), [../DATABASES_AND_MIGRATIONS.md](../DATABASES_AND_MIGRATIONS.md)
and [../architecture/APP_UPGRADE_CONTRACT.md](../architecture/APP_UPGRADE_CONTRACT.md).

## 4. The runtime: kernel, ports and adapters

A request enters a generated controller (or a generic RuntimeHost route), passes through
`GeneratedCrudRuntimeSupport` or the concept gateway, and reaches storage through a persistence
capability whose SQL goes through `SqlDialect`. Flows run in `KernelRunner`, which sits behind the
`FlowEngine` port.

**Ports and adapters.** The kernel declares its ports as interfaces under
`NPDevKernel/kernel/src/main/java/com/npdev/kernel/ports`. Adapters implement them under
`NPDevKernel/adapters/*`, many as an in-process / PostgreSQL pair. Some ports are implemented by an
anonymous class or a factory instead of a named class, and the read ports (`EventReadStore`,
`ExecutionReadStore`) are implemented only through their write sub-ports. `SignatureCapability` (REG-383) is a typed port (`sign`, `verify`) with one adapter, `signature-inproc` (capability `signature`): an Ed25519 key kept in `<app>/secrets/signature`, created on the first sign. A model declares `{"name":"signature","type":"SignatureCapability","adapter":"signature-inproc","operations":["sign","verify"]}` and calls it from a flow step. It carries no certificate and no trusted time (the key is local to the app and the timestamp is the app clock) and makes no statement about legal standing; a provider adapter implements the same port. `signature-x509` (REG-384) is the certificate-backed one: it signs with the private key of an X.509 certificate in a PKCS#12 file (`<app>/secrets/signature/certificate.pfx` + `certificate.pass` or `NPDEV_SIGNATURE_PASSWORD`) as a detached CAdES-B-B CMS (over the real bytes for `kind=bytes`, so a third-party verifier can check the PDF) and verifies the chain against the certificates in `secrets/signature/trust/` (empty = only the app's own certificate); revocation is asked at verify time for every certificate of the path except the anchor (OCSP from the certificate's AIA, then the CRL from its CRL Distribution Points; only http(s), signed answers only, kept in `data/signature/revocation-cache/`): `npdev.signature.revocation` = `off` | `soft` (default: an answer that cannot be had is a warning, `revocation:"unknown"` on a still valid verdict) | `hard` (`REVOCATION_UNKNOWN`, invalid); a revoked certificate is `CERT_REVOKED` in `soft` and `hard`. Without a trusted signing time a revocation AFTER the signature was made still refuses it; slice 3 adds one (RFC 3161): `npdev.signature.timestamp.url` (blank = none; http/https only; `npdev.signature.timestamp.timeout-ms`) makes `sign` ask that authority for a token over the SHA-256 of the signature value and attach it as the unsigned `signatureTimeStampToken` attribute (`algorithm` = `CAdES-B-T/...`; the record's `signedAt` stays the app clock's because the signature, which the token is issued over, covers it); an authority that does not answer, refuses, answers another request or is not trusted makes `sign` fail with `SIGNATURE_TIMESTAMP_UNAVAILABLE` (TRANSIENT). `verify` reads the token of any signature: it must hash THIS signature (SHA-256+), come from a certificate with a CRITICAL timeStamping-only extended key usage valid at `genTime`, with a strong key, chaining at `genTime` to an anchor of `secrets/signature/trust/tsa/` (vouches for tokens ONLY) or of any other trust folder; then the certificate and chain are judged at `genTime` instead of now (an expired A1 stays valid) and a certificate revoked later than `genTime` (not a key compromise) is `revocation:"revoked-after-signing"`; the verdict's `timestamp` is that time. A token that is not what it claims is `TIMESTAMP_INVALID`; one from an unknown authority is ignored (`timestamp:"untrusted"`, the app clock decides). Removing the token can only make a verdict stricter. Not done: the authority's certificate is not checked for revocation, no credential for an accredited ICP-Brasil authority, no embedded revocation values (LT). Slice 4 verifies a signature made OUTSIDE: `verify` also takes `{"algorithm":"CMS-DETACHED","signature":"<Base64 or PEM of the .p7s>"}` (any other member is an optional claim the signature does not cover; `SignedDocument.fromMap` relaxes ONLY for that algorithm) and checks it against the real bytes with the same chain, validity and revocation rules (a detached CMS, exactly one signer, signed attributes and a signed signing-certificate reference). A VALID verdict of either kind also carries `certSubject` and `level`: `ICP_BRASIL_CHAIN` / `EU_QUALIFIED_CHAIN` only when the root sits in the operator's `secrets/signature/trust/icp-brasil/` or `trust/eu/` folder AND the certificate says so (an ICP-Brasil policy OID under 2.16.76.1.2, taken from the author's knowledge and NOT confirmed against a real ICP-Brasil certificate; QcCompliance + QcSSCD + esign type for the EU, tried only with a throw-away test PKI), else `ADVANCED`; a level is not a legal opinion; the folder is the operator's word and the adapter has no list of roots of its own (a certificate in two folders is `SIGNATURE_KEY_UNAVAILABLE`). Bouncy Castle (`-jdk18on`) and, for slice 5, PDFBox 2.0.37 (forced over the 2.0.24 that openhtmltopdf asks for) are the new dependencies and must be declared in both `NPDevRuntimeHost/build.gradle` and `build.gradle.template`. Slice 5 (PAdES) signs a PDF INTO itself: `sign` of a map with `contentBase64` and `contentType: application/pdf` (the `documentRender` result) adds one signature field to the PDF as an incremental update (PDFBox 2.0.x external signing, `ETSI.CAdES.detached`; the same detached CMS, laid over the PDF's two signed byte ranges, with the NPDev envelope as a signed attribute and WITHOUT the CMS signing-time, which PAdES keeps in `/M`) and returns the signed PDF in the record's optional `artifact` (`contentBase64`, `contentType`); `algorithm` = `PAdES-B-B/...` or `PAdES-B-T/...` (the token goes in the CMS as in slice 3), `digest` = SHA-256 of the bytes the signature covers, `signature` = Base64 of the CMS that sits in the file. `verify(document = the signed PDF, record)` reads the signature out of the file and refuses anything but exactly it (`Pades.extract`): one signature only, the signed ranges must reach the END of the file (an update appended later is `DIGEST_MISMATCH`), the bytes they leave out must be exactly the hex string PDFBox parses as `/Contents` followed only by zero padding, no encryption, sub-filter `ETSI.CAdES.detached` or `adbe.pkcs7.detached`. A PDF someone else signed is verified with `{"algorithm":"PAdES-EMBEDDED"}` (`SignedDocument.EXTERNAL_PADES`, every other member an optional claim). `npdev.signature.pdf` = `pades` (default) | `detached` (`PdfFormat`) decides what a PDF becomes; a document that says it is a PDF and is not a readable, unencrypted, unsigned one is `SIGNATURE_ARGS_INVALID`. Not done: counter-signatures and several signatures per PDF, document time stamps, visible signature appearances, LT/LTA, PDF/A. The e-signature pack is a different layer (requests to a third-party provider) and does not call it. Dialect-bound SQL lives in
exactly one package (`NPDevKernel/kernel/.../storage/sql/`). The page rendered by
`scripts/docs/generate_platform_graphs.py` lists every port with its implementers; adding an adapter is
[../ADAPTER_REGISTRATION_CHECKLIST.md](../ADAPTER_REGISTRATION_CHECKLIST.md).

**Durable flow lifecycle.** A flow instance is in one of six statuses (the `FlowInstanceStatus` enum):
`RUNNING`, `WAITING_EVENT`, `COMPLETED`, `FAILED`, `FAILED_PERMANENT` and `STUCK`. `COMPLETED` and
`FAILED_PERMANENT` are the dead ends. There is no `CANCELLED` status: an operator cancel is
`FAILED_PERMANENT` with the error code `CANCELLED_BY_OPERATOR`. Three operator actions (all SUPERUSER,
all audited) move an instance: unstick (`STUCK` to `WAITING_EVENT`), retry (`FAILED` to `RUNNING`,
refused when the flow declares `onFailure` compensation) and cancel (`WAITING_EVENT` or `STUCK` to
`FAILED_PERMANENT`). The step kinds are the `FlowStepDefinition.Type` enum, and the single place that
bridges a compiled step type to a runtime kind is
`NPDevKernel/adapters/flow-compiled/.../CompiledModelFlowDefinitionProvider.java`. The transition edges,
with the Java method that performs each, are curated in `scripts/policy/flow-lifecycle-edges.json`, and
[../FLOWS.md](../FLOWS.md) is the long-form explanation.

## 5. The verification system

NPDev has many rules, and most of them exist because something once broke silently: a rule applied in
one place and not in its twin, a generated file that differed between two runs, a directory spared by one
script and deleted by another. Prose cannot defend a rule like that, so each important one is a check
with a name and an owner.

**How checks are organised.** Every registered check carries a tier, a level, a statement of what it
protects, the paths that trigger it and a cost estimate, all in `scripts/quality/verification-cadence.json`.
The tier is a staleness deadline: T0 is the inner loop (syntax and schema, about a second), T1 is the fast
gate (a few minutes, with a real generate, build, boot and smoke of a frozen canary app), T2 is the full
gate suite and T3 is release evidence. A check past its deadline shows as a blocking OVERDUE line in
`npdev verify`, never as a silent skip. The level (core, standard, extended, release, paperwork) is
separate from the tier: it says what a check costs, not how fresh it must be.
`scripts/quality/check-cadence-coverage.py` fails when a gate is missing from the registry.

**What to run after a change.**

- `python scripts/quality/select_checks.py` prints only the checks the changed paths need. A docs-only
  change selects none; `--level` widens the selection.
- `python scripts/quality/run_selected.py [--level L] [--dry-run]` runs that selection (`npdev verify
  --level L` is another spelling). Entries sharing a command run once, results are recorded so staleness
  stays honest, and entries with no runnable command are listed as NOT RUN, never counted green.
- `scripts/quality/run-fast-gate.ps1` is the T1 gate for the end of a step. If its canary says
  "connection refused", read the boot log first: "Process exited before health check passed" is the real
  crash.
- `pwsh -NoProfile -File scripts/quality/run-all-gates.ps1` is the only command that means "all gates
  green" (generator, runtimehost, kernel and aiKnowledge, in that order, continuing past a failure). Never
  report "gates green" from a single gate.
- Real-app suites boot generated apps and are T1 or T2, never the static gate: `run-shell-scenarios.ps1`,
  `run-journeys.ps1`, `run-behavior-probes.ps1`, `run-f6-showcase.ps1`, `run-ride-hailing.ps1`.

Three things the bare gate does not do: it does not run the paperwork checks (doc inventory, no markdown
reads, record surfaces, cadence coverage), so run those by hand when you touch docs, policy JSON or
`CLAUDE.md`; a new `scripts/quality/check-*.py` must be invoked by some `run-*.ps1`; and it does not
replace the touched module's own tests. The full recipes are in
[SUBSYSTEM_CONTRACTS.md](SUBSYSTEM_CONTRACTS.md), under "Verification and tooling recipes".

**The map.** `python scripts/docs/generate_platform_graphs.py` renders two pages into the Build root
(`docs-graphs/`), generated from the registries and the sources, never committed:

- `platform_graphs.html`: every check script with its tier, level, hosting runner and what it protects,
  an "I touched..." box that lists the checks and the twin-pair rules that care about a path
  (`select_checks.py` stays the authority), the modules with their ports and adapters, and the durable
  flow state machine.
- `pipeline_graph.html`: the six stages from idea to running app, with entry classes, methods, scripts,
  the places where a stage is silently stale (the seams), and what to do when each stage fails.

The curated data behind them (`scripts/policy/flow-lifecycle-edges.json`,
`scripts/policy/pipeline-stages.json`) cites symbols, not line numbers, and
`scripts/quality/check-graph-sources.py` fails when a cited file, class or method is gone or the state and
step-kind sets disagree with their Java enums. `python scripts/docs/generate_platform_graphs.py --check`
runs the same verification by itself.

## 6. Rules that exist because something broke

| Rule | Enforced by |
|---|---|
| `model.schema.json` has one source under `NPDevContract/schemas/`; its mirrors are generated with `--fix` | `check-schema-mirror-consistency.py` |
| Regeneration spares exactly `data`, `logs`, `secrets`, `backups`, `.env` and `.env.app`, in three seams that must agree | twin-pair rule `app-secrets-dir-spared-three-seams` |
| A new top-level model array field is threaded through the AST, compiled model and pack composition places | twin-pair rules such as `ast-compiled-four-place` and `pack-composition-four-place` |
| Dialect-bound SQL lives in one package | `check-dialect-sites.py` |
| The repository root is found by its contents, never by its directory name | twin-pair rule `build-root-resolution-eleven-place` |
| Text a generated app shows a person is an English and Portuguese catalogue id | `check-ui-i18n.py` |
| Generation is deterministic | `scripts/hygiene/check-deterministic-generation.ps1` |
| No process documents in the repository, and no script reads markdown | `check-doc-inventory.py`, `check-no-markdown-reads.py` |
| Every DSL feature has a corpus example | `check-dsl-coverage.py` |
| A keyword is actually enforced, not just accepted | `check-dsl-behavior-witness.py`, `run-behavior-probes.ps1` |
| A corpus model declares its role | `scripts/quality/corpus-roles.json` |
| Custom code survives regeneration | `check-golden-regeneration-survival.py` |
| Large-file sizes stay as declared | `check-record-surfaces.py` |
| A curated graph source cites code that still exists | `check-graph-sources.py` |

The reasoning behind the hard-won rules is in [ADR-0015](../adr/ADR-0015-why-the-standing-rules.md).
When "one place updated, its twin forgotten" bites again, add a rule to
`scripts/quality/twin-pair-registry.json`.

## 7. How to extend

| You want to | It touches |
|---|---|
| Add a DSL feature | The schema (`NPDevContract/schemas/model.schema.json`, then `check-schema-mirror-consistency.py --fix`), the parser and AST, the validator, the compiler, a real example in `NPDevSamples/dsl-conformance-max`, and a meaning in `scripts/policy/dsl-keyword-meanings/` |
| Add a top-level model array field | `ModelSourceResolver.MODEL_ARRAY_KEYS`, both `pack.schema.json` copies, `ModelResolver.resolve()`, the `CompiledModelCanonicalJson` writer and reader, and a live path through the parser and compiler |
| Add an emitter | `GeneratorFacade` (order), a template under `npdev-templates/` if it renders one, and the determinism check |
| Add an adapter | A port implementation under `NPDevKernel/adapters/*` and [../ADAPTER_REGISTRATION_CHECKLIST.md](../ADAPTER_REGISTRATION_CHECKLIST.md) |
| Add a check | A `scripts/quality/check-*.py`, a `run-*.ps1` that invokes it, a cadence entry, and the script inventory and invocation declarations |
| Add text a generated app shows | A catalogue id with English and Portuguese texts under `NPDevGenerator/generator/src/main/resources/npdev-i18n/` |
| Add a corpus model | A `corpusRole` entry in `scripts/quality/corpus-roles.json` |
| Add a documentation page | `docs/README.md` index line, and `check-doc-inventory.py`. Several docs are rendered from `docs/content/*.yml`: edit the YAML, never the rendered file |

After any of these, `python scripts/quality/select_checks.py` names the checks to run.

## 8. Working on the repository

The repository has one branch, `main`; work and commit there. Build output goes to the Build root and
evidence to the evidence directory, never into the repository. Before a commit, run the checks that
`select_checks.py` selects and the touched module's own tests, and the paperwork checkers by hand when
you touched docs or policy JSON.
