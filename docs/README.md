# NPDev documentation

**New here?** [GETTING_STARTED.md](GETTING_STARTED.md) → [YOUR_FIRST_APP.md](YOUR_FIRST_APP.md) →
`DSL_REFERENCE.md` (generated, not committed — `python scripts/docs/generate_dsl_reference.py`).
That is the whole path.

**Never programmed, want to use the NPDev Manager?** [guides/FIRST_APP_IN_10_MINUTES.md](guides/FIRST_APP_IN_10_MINUTES.md) ([português](guides/FIRST_APP_IN_10_MINUTES.pt.md)) and [guides/MANAGER_GUIDE.md](guides/MANAGER_GUIDE.md) ([português](guides/MANAGER_GUIDE.pt.md)), generated from the Manager's own navigation and glossary.

`docs/` root holds current product and engineering truth for someone *using* NPDev — one file, one
purpose. Feature-by-feature reference lives in [reference/](reference/); internal maintainer and
release-governance material (still live, just not what a newcomer needs) lives in
[maintainers/](maintainers/); closed programmes, checklists, and superseded plans live in
[archive/](archive/) and [beta/](beta/). None of those three are part of this index.

## Use it

[GETTING_STARTED.md](GETTING_STARTED.md) ·
[YOUR_FIRST_APP.md](YOUR_FIRST_APP.md) ·
[TUTORIAL_FIRST_APP.md](TUTORIAL_FIRST_APP.md) ·
[INSTALL_ON_A_NEW_MACHINE.md](INSTALL_ON_A_NEW_MACHINE.md)

## Look it up

`DSL_REFERENCE.md` (generated, see below) ·
[DSL_KEYWORD_REFERENCE.md](DSL_KEYWORD_REFERENCE.md) (every DSL keyword: meaning, where it may be used, values; generated) ·
[DSL_CAPABILITIES.html](DSL_CAPABILITIES.html) (the same keywords as an evidence table you can filter and sort: implemented, used by the official samples, tested, a real example, why it exists; generated) ·
[FEATURES.md](FEATURES.md) ·
[CONFIGURATION.md](CONFIGURATION.md) ·
[DEPLOYMENT.md](DEPLOYMENT.md) ·
[HOSTING.md](HOSTING.md) ·
[DATABASES_AND_MIGRATIONS.md](DATABASES_AND_MIGRATIONS.md) ·
[FLOWS.md](FLOWS.md) ·
[EXPRESSIONS.md](EXPRESSIONS.md) ·
[SCHEMA_EVOLUTION.md](SCHEMA_EVOLUTION.md) ·
[UI_CONTRACT.md](UI_CONTRACT.md) ·
[SCREEN_TAXONOMY.md](SCREEN_TAXONOMY.md) ·
[PACK_DESIGN.md](PACK_DESIGN.md) ·
[MONITOR.md](MONITOR.md) ·
[MANAGER.md](MANAGER.md) ·
[RELEASE_PROCESS.md](RELEASE_PROCESS.md) ·
[ADAPTER_REGISTRATION_CHECKLIST.md](ADAPTER_REGISTRATION_CHECKLIST.md)

## Feature reference ([reference/](reference/))

One file per built-in feature.

[AGENT_ACCESS.md](reference/AGENT_ACCESS.md) ·
[CSV_EXPORT.md](reference/CSV_EXPORT.md) ·
[DATA_IMPORTS.md](reference/DATA_IMPORTS.md) ·
[EMAIL_NOTIFICATIONS.md](reference/EMAIL_NOTIFICATIONS.md) ·
[HAND_MADE_PAGES.md](reference/HAND_MADE_PAGES.md) ·
[HTTP_CONNECTORS.md](reference/HTTP_CONNECTORS.md) ·
[INTEGRATION_KEYS.md](reference/INTEGRATION_KEYS.md) ·
[OPTIMISTIC_LOCKING.md](reference/OPTIMISTIC_LOCKING.md) ·
[OUTBOUND_WEBHOOKS.md](reference/OUTBOUND_WEBHOOKS.md) ·
[PASSWORD_RESET.md](reference/PASSWORD_RESET.md) ·
[REST_API.md](reference/REST_API.md) ·
[ROW_LEVEL_AUTHORIZATION.md](reference/ROW_LEVEL_AUTHORIZATION.md) ·
[ROLLUP_FIELDS.md](reference/ROLLUP_FIELDS.md) ·
[SCHEDULED_FLOWS.md](reference/SCHEDULED_FLOWS.md) ·
[BACKUP_RESTORE.md](reference/BACKUP_RESTORE.md) ·
[USING_MYSQL_AND_SQL_SERVER.md](reference/USING_MYSQL_AND_SQL_SERVER.md) ·
[ENGINE_MATRIX.md](reference/ENGINE_MATRIX.md) ·
[PLUGIN_SANDBOX.md](reference/PLUGIN_SANDBOX.md) ·
[LEAVING_NPDEV.md](reference/LEAVING_NPDEV.md) ·
[LEGACY_SCHEMA_MIGRATION.md](reference/LEGACY_SCHEMA_MIGRATION.md)

## Understand it

[FROM_IDEA_TO_RUNNING_APP.md](FROM_IDEA_TO_RUNNING_APP.md) (what NPDev is, the six stages from a model to a running app, and what to do when one fails) ·
[NPDEV_FEATURE_GUIDE.md](NPDEV_FEATURE_GUIDE.md) ·
[NPDEV_CONCEPTS_DEEP_DIVE.md](NPDEV_CONCEPTS_DEEP_DIVE.md) ·
[NPDEV_USER_MANUAL.md](NPDEV_USER_MANUAL.md) ·
[architecture/](architecture/) ·
[adr/](adr/)

## Contribute

[AUTHORING_WITH_AI.md](AUTHORING_WITH_AI.md) ·
[AI_PROVIDERS.md](AI_PROVIDERS.md) ·
[AI_MODEL_TO_DSL_MAPPING.md](AI_MODEL_TO_DSL_MAPPING.md) ·
[AI_CUSTOM_PANEL_CONTRACT.md](AI_CUSTOM_PANEL_CONTRACT.md) ·
[AI_CUSTOM_PROCEDURE_CONTRACT.md](AI_CUSTOM_PROCEDURE_CONTRACT.md) ·
[AI_SCENARIO_DIRECTORY_CONTRACT.md](AI_SCENARIO_DIRECTORY_CONTRACT.md) ·
[maintainers/INSIDE_NPDEV.md](maintainers/INSIDE_NPDEV.md) (who owns what, the pipeline at class altitude, the rules and their checks; `python scripts/docs/generate_platform_graphs.py` renders its interactive maps into the Build root) ·
[ai/](ai/) ·
[ACCEPTED_BOUNDARIES.md](ACCEPTED_BOUNDARIES.md) ·
`OPEN_ITEMS.md` (generated, see below) ·
[BUILD_OUTPUT_LOCATION_POLICY.md](BUILD_OUTPUT_LOCATION_POLICY.md) ·
[WORKSPACE_CLEANUP_POLICY.md](WORKSPACE_CLEANUP_POLICY.md)

## Generated / live registers

Never hand-edit these — each has its own regenerate command (`generate_gaps_roadmap.py` is also run by `run-ai-knowledge-gate.ps1`; `OPEN_ITEMS.md` and `DSL_REFERENCE.md` render into the Build root and are not committed).
`OPEN_ITEMS.md`, `OPEN_GAPS_AND_ROADMAP.md` and `DSL_REFERENCE.md` are no longer committed to the
repo (md-zero-2026-08-11 PLAN.md Phase 6) — build output, per `BUILD_OUTPUT_LOCATION_POLICY.md`;
run the commands below to render a local copy into the external Build root.

[DSL_KEYWORD_REFERENCE.md](DSL_KEYWORD_REFERENCE.md) (`NPDevContract/schemas/model.schema.json` + `scripts/policy/dsl-keyword-meanings/` → `python scripts/docs/generate_dsl_keyword_reference.py`; unlike the registers below it IS committed, and `scripts/quality/check-dsl-keyword-reference.py` fails the AI knowledge gate when it is stale or a keyword has no meaning) ·
[DSL_CAPABILITIES.html](DSL_CAPABILITIES.html) (schemas + keyword meanings + admission records + the official samples + the platform sources → `python scripts/docs/generate_dsl_capabilities.py`; committed, and `scripts/quality/check-dsl-keyword-reference.py` fails when it lists a different keyword set than the schema) ·
`OPEN_ITEMS.md` (`ledger/items/*.yml` → `python scripts/quality/generate_open_items.py`) ·
`OPEN_GAPS_AND_ROADMAP.md` (`ledger/gaps.yml` → `python scripts/docs/generate_gaps_roadmap.py`) ·
[SECURITY_PATTERN_SWEEP_2026-07.md](archive/SECURITY_PATTERN_SWEEP_2026-07.md) (archived — dated point-in-time sweep)

## Front matter

[PITCH.md](PITCH.md) · [PROJECT_POSTURE.md](PROJECT_POSTURE.md) ·
[EXTERNAL_TESTER_COLDSTART.md](EXTERNAL_TESTER_COLDSTART.md)

## Maintainers ([maintainers/](maintainers/))

Live, not historical — a currently-runnable gate script reads these, or the document itself
declares `STATUS: ACTIVE`. Relocated out of `docs/` root (2026-08-11) because a prospective *user*
of the platform has no reason to see a maturity-roadmap boundary policy or a release runbook before
`GETTING_STARTED.md` — but they are not archived, and moving one back to `docs/` root is always
safe. Check a file's own `STATUS:` line before ever moving one of these to [archive/](archive/):
[maintainers/EXTERNAL_SECURITY_REVIEW_BRIEF.md](maintainers/EXTERNAL_SECURITY_REVIEW_BRIEF.md)'s own
text records having been mistakenly archived once already (2026-07-27), for exactly that mistake.

[MATURITY_CLOSURE_LEDGER.md](maintainers/MATURITY_CLOSURE_LEDGER.md) ·
[ROADMAP_BOUNDARY_POLICY.md](maintainers/ROADMAP_BOUNDARY_POLICY.md) ·
[POST_BETA0_HUMAN_ACTION_REGISTER.md](maintainers/POST_BETA0_HUMAN_ACTION_REGISTER.md) ·
[OFFICIAL_BETA_RELEASE_RUNBOOK.md](maintainers/OFFICIAL_BETA_RELEASE_RUNBOOK.md) ·
[SAMPLE_MATRIX_RELEASE_POLICY.md](maintainers/SAMPLE_MATRIX_RELEASE_POLICY.md) ·
[RELEASE_EVIDENCE_SOURCE_OF_TRUTH.md](maintainers/RELEASE_EVIDENCE_SOURCE_OF_TRUTH.md) ·
[EXTERNAL_SECURITY_REVIEW_BRIEF.md](maintainers/EXTERNAL_SECURITY_REVIEW_BRIEF.md)

## History

[archive/](archive/) is programme history — kept for provenance, not current instructions. Every
document there was checked for a live `STATUS:` marker before being moved; a `historical`
classification in `scripts/policy/doc-entrypoint-classification-policy.json` means a stale script
reference inside it will not fail the release gate.

[beta/](beta/) is Beta0-era runbook material, also classified `historical`.

[security/](security/) holds the Box/Object threat model (a threat-to-existing-test mapping, not an executable test suite).
