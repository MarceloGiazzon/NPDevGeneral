# Contributing to NPDev

Thanks for looking at this project. NPDev is pre-1.0 and deliberately unstable (see `README.md`'s
"Stability policy" and `BREAKING.md`) — expect the DSL, generated code layout, and internal APIs to
keep moving. That said, the conventions below are stable and enforced by CI, not suggestions.

## Before you start

- Read `CLAUDE.md` — it's the repo guide (module map, where build output goes, large files to avoid
  reading in full, environment notes). It applies to human contributors as much as to an AI agent.
- Check `ledger/items/*.yml` for known open items before filing a new one. (The rendered
  `OPEN_ITEMS.md` view of it is GENERATED and is no longer committed — run
  `python scripts/quality/generate_open_items.py` if you want it.) The ledger is the source of
  truth, so file and edit items there, never in a rendered document. (This bullet used to point at
  `NPDEV_OPEN_ITEMS_REGISTER.md`; that register was
  historical, then moved out of the repo entirely by md-zero-2026-08-11 PLAN.md Phase 2 once every
  ledger item's own `detail:` field was confirmed to carry its narrative without it — git history
  keeps the original.)

## Build output and evidence never go in the repo

- Generated/build artifacts go to `D:\WorkSpace\NPDev\Build` (or `$NPDEV_BUILD_ROOT` if you've set
  it) — never inside this repo. See `docs/BUILD_OUTPUT_LOCATION_POLICY.md`.
- Scratch files, screenshots, and verification evidence go outside the repo too.
- A pre-commit hook (`scripts/hooks/pre-commit.ps1` → `Test-WorkspaceSlimness.ps1`) enforces this;
  if it blocks your commit, run `pwsh -File scripts/hygiene/clean-workspace-state.ps1` first.

## Don't add a process document — it will be rejected by CI

A plan, checklist, findings log, handoff, retrospective, session digest, snapshot or status register
is **working state, not documentation**, and it may not enter this repo. `check-doc-inventory.py`
(run by the weekly paperwork gate, `run-weekly-paperwork-checks.ps1` / `-IncludePaperwork`, not by a bare `run-all-gates.ps1`) fails on any new one.

Measured on 2026-08-11: of 302 tracked `.md` files (59,754 lines), **265 files / 39,705 lines were
read by nothing** — no script, no gate, no reader. They accumulated one work-cycle at a time, and
several became undeletable once a gate started parsing them. Moving them doesn't help: a
reorganisation that relocated 50 files left the tracked total at 302.

Where it goes instead:

| What you have | Where it belongs |
|---|---|
| Machine-readable state (items, gaps, statuses) | `ledger/*.yml` — schema'd, and render a doc from it if humans need one |
| Durable human documentation | `docs/`, few and curated, linked from `docs/README.md` |
| Your notes, plan, evidence, session log | Outside the repo entirely (`NPDev_General__OutsideRepo`) |

If a document really is durable reference material whose *name* just happens to match a banned
pattern, add it to `exempt` in `scripts/policy/doc-inventory-policy.json` **with a written reason**.
The pre-ban files still tracked (28 today) are frozen in a `legacy` list that may only shrink.

## Never make a script read a `.md` file

Markdown is output for humans. Anything a script needs is a fact, and facts live in JSON/YAML.
`check-no-markdown-reads.py` (weekly paperwork gate) fails on any script that opens a `.md`.

This is not style. Parsing prose as data is what made 265 documents undeletable: a gate started
reading one, and from that moment the document could not change. Inverting all 37 couplings removed
14,000 lines of markdown and three whole checkers.

If you need a fact in a script, put it in `ledger/*.yml` or `scripts/policy/*.json` and render the
document from it — `docs/content/*.yml` → `scripts/docs/generate_*.py` is the worked example.

**The 6 exemptions are capped and may never grow.** They are markdown *linters* — scripts whose job
is validating hand-written prose (link integrity, doc classification, pinned download links,
hardcoded paths). `markdown-read-exemptions.json` pins `frozenCount: 6`; the gate fails if the list
grows, and fails if it shrinks without lowering `frozenCount` in the same commit, so the ceiling
only ever ratchets down. Adding a 7th is an owner decision, not a checker change.

## Git hygiene

- Stage files by path. Don't use `git add -A` / `git add .` — it's easy to pull in something that
  shouldn't be committed.
- Keep commits focused: a refactor and a bug fix in the same commit make both harder to review and
  to revert independently.

## Breaking changes ship their migration in the same commit

Every breaking change to the model DSL, generated code layout, or internal APIs gets a one-line
entry in `BREAKING.md`, **in the same commit**, alongside the `npdev migrate` codemod that rewrites
existing models automatically. Never land the break first and the codemod later — see `BREAKING.md`
itself for the standing rule and examples.

## When you add a DSL feature, fixture it in the same commit

`NPDevSamples/dsl-conformance-max` exists because a 2026-07-29 corpus-wide measurement found the
DSL corpus exercised roughly 60% of `model.schema.json` — seven schema sections and flow-step kinds
(including `generatedAction`, which turned out to be entirely unreachable — REG-65) had **zero**
models using them, so a schema/parser/compiler change that broke any of them would have passed the
corpus-parse gate clean. See its own `README.md` for what it covers and why.

**Rule:** a new `flowStep.type`, top-level schema section, or similar DSL surface gets a minimal,
real example added to `dsl-conformance-max` in the same commit that ships it — not a promise to
follow up later. That is what turns "the corpus covers most of the schema" from something someone
has to go measure into something the gate tells you (`scripts/quality/validate-corpus.py`, run on
every PR via `ai-knowledge-gate.yml`).

## A plan may not close with an unresolved deferral that has no tracking id

`docs/archive/INVOCATION_TOPOLOGY_PLAN.md` T4: the DSL2-and-decomposition plan (moved out of the
repo by md-zero-2026-08-11 Phase 2; git history keeps it) closed with its own
Definition of Done recording "`AppGen/apps` deferred as a non-git external directory — owner's
call", with no ledger item attached. The plan closed and the deferral closed with it — 17 corpus
models stayed broken for ~3 weeks (REG-63) because nothing tracked that the migration tool's proof
had a real, unstated gap.

Deferring scope is fine and often the right call. Deferring **without a tracking id** is what
failed. If a plan marked `EXECUTED`/`DONE`/`CLOSED` in its `STATUS:` banner says `deferred` / `out
of scope` / `not covered` / `left for later`, cite either a ledger id (`ledger/items/<ID>.yml`, a
real gap — file one if it does not exist) or a `B-nn` (`docs/ACCEPTED_BOUNDARIES.md`, a permanent
deliberate boundary — don't file a REG for something that isn't a gap or bug) in the same paragraph.
This rule is currently unenforced: `check-register-consistency.py`
was deleted along with the closed-programme plan documents it parsed, and its
`plan-deferral-citation-allowlist.json` went with it, so nothing checks this mechanically today —
the rule now rests on review.

## A `--calibrate` control that cannot run is a failure, not a skip

`docs/archive/FAIL_OPEN_PLAN.md` R1: a control that reads a pinned git revision (`git show <SHA>:<path>`) can
legitimately fail to read it — a shallow clone, a fork without full history, a rebase that orphaned
the pin. Guarding the *read* is right; several `--calibrate` implementations guard the *whole
control* instead (`if head_text is not None: report(...)`), so an unreadable revision means that
`report()` call simply never runs — no PASS, no FAIL, nothing. The loop still reports "OK" because
"control never ran" and "control ran and passed" look identical to the aggregate `ok` flag. This is
exactly how the pre-`fetch-depth: 0` state went unnoticed on CI for as long as it did (three separate
`--calibrate` scripts silently lost their real-instance controls, not just one).

If a `calibrate()` guards any `report()` call this way, assert the **count** of controls that actually
ran against the count the function intends to run (the reference implementation was
`check-register-consistency.py`'s `EXPECTED_CONTROLS`, which went with that checker when it was
deleted; no checker in the tree carries the pattern today, so lift it from git history) — a skipped
control must FAIL the calibration,
never silently pass one fewer control than advertised. Prove the assertion works before trusting it:
temporarily point one pinned SHA at something unreachable (e.g. `deadbeef`), confirm `--calibrate`
goes RED with a "N controls skipped" message, then restore it and confirm GREEN.

## A new allowlist entry needs a `why` and a REG-nn/B-nn citation

`docs/archive/FAIL_OPEN_PLAN.md` R3: an empty `"cleared": {}` allowlist is self-policing — any entry stands
out by existing at all. The moment one gains entries, that stops being true unless something asserts
each one is reviewed rather than pre-cleared speculatively. `corpus-parse-allowlist.json`,
`test-task-coverage-allowlist.json`, and `dsl-coverage-allowlist.json` already say this in their own
`_comment` header ("only for a genuine, reviewed exception with a REG id"); `scripts/quality/check-allowlist-citations.py`
(run by the weekly paperwork gate; R4 Part C moved it out of `run-ai-knowledge-gate.ps1`) is what actually checks it now — a new entry in any of those
three with no `REG-nn`/`B-nn` citation in its `why` fails the gate.

`security-pattern-sweep-allowlist.json` uses a different,
already-established citation shape (a `docs/archive/SECURITY_PATTERN_SWEEP_2026-07.md`
cross-reference) and is not held to this rule — `check-allowlist-citations.py` only reports its
size every run, so growth is visible without retrofitting its existing entries (`plan-deferral-citation-allowlist.json` no longer exists).

## A test that hand-builds `CompiledModel` proves the compiled contract, not the authoring path

A test that constructs `CompiledModel` / `CompiledFlow` objects directly (bypassing
`JsonModelParser`/`SemanticValidator` entirely) proves the emitter/runtime does the right thing
**given that compiled shape**. It does **not** prove a real `model.json` can produce that shape.

This is not hypothetical: `UntrustedExtensionEmitterPackagedGeneratedAppRuntimeProofTest` built and
booted a real packaged app with a `generatedAction`-shaped compiled step and passed for the entire
time no model could actually express one (`FlowValidation` rejected the schema's own canonical enum
value as "unsupported" — REG-65, `docs/archive/programme-history/FINAL_OPEN_ITEMS_PLAN.md` F4). A green runtime proof coexisted
with a broken authoring path, indefinitely, because nothing joined the two ends.

**Any feature reachable from `model.json` needs a corpus fixture too** — see
`NPDevSamples/dsl-conformance-max` and `scripts/quality/check-dsl-coverage.py` (proves every DSL
feature parses) plus `scripts/quality/check-dsl-conformance-generates.py` (proves it also
generates — `docs/archive/programme-history/CLOSEOUT_PLAN.md` G2/G3). Do **not** rewrite a hand-built compiled-object test to
go through the full authoring path instead — that would make the suite far slower for little gain.
The fix is to make sure the authoring path is *also* exercised somewhere, not to convert every
compiled-contract test into an end-to-end one.

## When a new app lands

Re-run the screen classifier and refresh `docs/SCREEN_TAXONOMY.md`'s per-screen table (F1/F6,
`docs/archive/FRONTEND_STRATEGY_PLAN.md`):

```
python <scratchpad>/helpers/classify-screens.py --apps-root D:/WorkSpace/NPDev/Definitions/AppGen/apps --format md
```

**Trigger:** a hand-written screen *class* only earns a new NPDev primitive once it reaches
`SCREEN_TAXONOMY.md`'s own promotion rule — **≥ 2 apps with ≥ 2 screens each**. That threshold can
only be crossed by a new app or a new hand-written screen in an existing one, so this is the moment
that matters, not a periodic calendar check. F6 was gated "nothing recurs yet" as of 2026-07-28
(zero classes cleared the rule); skipping this re-check on the next app is how a recurring class
would go unnoticed indefinitely — see `docs/archive/programme-history/REMEDIATION_PLAN.md` R-G4.

## Gates that must pass

These aren't optional CI noise — they catch real drift:

`run-all-gates.ps1` runs four gates by default — generator, RuntimeHost, kernel quality and AI knowledge — in one pass and keeps
going past a failure, so you see every red in one run. Budget ~25 minutes (see `CLAUDE.md` for the per-gate times; the release and
paperwork gates are one flag away and not included). For a fast inner loop
during editing, run the single `scripts/quality/check-*.py` that covers what you touched.

```powershell
pwsh -NoProfile -File scripts/quality/run-all-gates.ps1
```

Module-specific gates (`run-generator-gate.ps1`, `run-runtimehost-gate.ps1`)
live in `scripts/quality/` — run the one for whatever you touched. The PR gate on GitHub runs the
core subset automatically; the full set is documented in `CLAUDE.md`.

## A new script under `scripts/` declares what it is and what invokes it

`docs/archive/INVOCATION_TOPOLOGY_PLAN.md` T2: every check exists to catch a bug, but a check nobody
invokes is a check that exists only on paper — four separate real findings in this repo were
exactly that shape. `scripts/quality/run-script-inventory-check.ps1` (a numbered step of
`run-ai-knowledge-gate.ps1`) fails if a script under `scripts/` has no entry in either policy file:

- **Classification** (`scripts/policy/script-inventory-policy.json`, pattern-based): `canonical` /
  `helper` / `deprecated` / `one-time-repair` / `outside-repo-only`. Usually inferred automatically
  from the script's directory — add a `classificationRules` pattern if a new top-level `scripts/`
  subdirectory needs one.
- **Invocation** (`scripts/policy/script-invocation-declarations.json`, one entry per script path):
  what actually invokes it, and the gate checks the declaration against reality (basename/stem
  presence — cheap and static, same limitation `check-test-task-coverage.py`'s own docstring
  accepts).
  - `ci-gate` — must be named in a `.github/workflows/*.yml`, or in a `scripts/quality/run-*.ps1`
    gate runner that is itself named in a workflow.
  - `manual-runbook` — must be referenced by at least one `*.md` doc somewhere in the repo. If you
    add a manual tool, document it (a runbook, `CLAUDE.md`, whatever's the natural home) in the same
    commit — an undocumented "manual" tool is indistinguishable from an abandoned one.
  - `orchestrated` — must be referenced by another script (a helper module, a dot-sourced/imported
    file).
  - `retired` — must declare a non-empty `reason` and `date`.

## Reporting bugs / requesting features

Open a GitHub issue. If it's a **security** issue, don't — see `SECURITY.md` instead.

For a bug in generated app behavior, the most useful report includes:
- The app's `model.json` (or the minimal slice that reproduces it)
- The command you ran and its full output
- Which gate or test failed, if any

## Security

See `SECURITY.md` for the vulnerability disclosure process. Please don't open public issues for
security problems.
