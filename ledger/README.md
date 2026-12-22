# Ledger — structured open-items tracking

**Status: MIGRATION COMPLETE, 2026-07-29 (docs/REMEDIATION_PLAN.md R-P1).** This directory is the
single source of truth for NPDev's tracked bugs/gaps/boundaries. `docs/NPDEV_OPEN_ITEMS_REGISTER.md`
was archived-in-place, then moved out of the repo entirely by md-zero-2026-08-11 PLAN.md Phase 2
(git history keeps it; `__OutsideRepo/md-zero-2026-08-11/archived-programme-docs/` keeps a working
copy) once every item's `detail:` field below was confirmed self-sufficient on its own. All 64
tracked ids (REG-1 through REG-63, plus REG-16-resid) are migrated. To open a new item, add a
`ledger/items/<ID>.yml` file directly.

## What goes where (owner policy, 2026-12-22)

- **Open an item only for work left for later, an owner decision or an accepted limit.** Something fixed
  in the same session needs no item: the commit message is enough.
- **`ledger/items/<ID>.yml` holds OPEN and PARTIAL items, at most 2 KB each**: the problem, what "done"
  means and who acts next. Investigation notes are history, not the item.
- **Closing an item turns it into one line in `ledger/closed.yml`** and deletes its file:

  ```yaml
  REG-349: {closed: 2026-11-20, status: DONE, note: "Generated apps are fully translated", proof: "script:scripts/quality/check-ui-i18n.py"}
  ```

  `note` is at most 200 characters; `proof` is the item's `guard` as `<kind>:<ref>`. The full text of a
  closed item (and the old notes of an open one) is in `History/ledger/<ID>.yml`, a folder beside the
  repository; there is no link per line.
- **Before shortening or closing an item, move any lasting rule it holds into a test, an ADR or `CLAUDE.md`.**

`check-done-item-guards.py` enforces the size, the place and the proof. To close an item: set `status`,
`closed` (and `guard`) in its file and run that check; it prints the line to add.

## Why

The prose register represented status two ways at once — `~~strikethrough~~` on the ID, and a
freeform bolded verdict sentence in the detail cell — and nothing prevented them from disagreeing.
REG-59 did exactly that (struck, but its own detail text still argued the underlying gap was open),
caught only by a purpose-built regex rule (`check-register-consistency.py`'s since-retired Rule T2
sibling, "Rule T3"). A single structured `status` field makes that class of contradiction impossible
by construction: there is only one place status lives.

## Schema

One YAML file per open item, `ledger/items/<ID>.yml`:

```yaml
id: REG-61                      # required, matches the filename
title: One-line summary          # required
type: GAP | BUG | PROCESS | BOUNDARY | FEATURE   # required
severity: LOW | MEDIUM | HIGH | P0 | P1 | null   # null only for type: BOUNDARY
status: OPEN | PARTIAL | DONE | WONTFIX | OBSOLETE   # required -- the single source of truth
opened: 2026-07-28               # required, ISO date
closed: 2026-07-28               # required iff status: DONE | WONTFIX | OBSOLETE
decision: one-line reason        # required iff status: WONTFIX | OBSOLETE -- WONTFIX means a real,
                                  # confirmed gap deliberately not fixed (state why); OBSOLETE means
                                  # the item itself no longer applies (superseded, duplicate, the
                                  # surface it described was removed) -- never used to mean "fixed",
                                  # that's DONE. Optional for any other status to record a deliberate
                                  # deferral or scope decision (PROC-1/R11 first-class decision).
verification: NOT_VERIFIED | UNIT_TESTED | LOCAL_PROOF_DONE | VERIFIED_LIVE   # optional
source: where/how this was found         # required
surface: component tag, e.g. runtimehost/schema-lifecycle  # required
files: [path/one.java, path/two.java]    # optional
detail: |                        # required -- concise root-cause/fix/verification summary
  Multi-line prose.
guard:                           # optional -- present iff this item's DONE claim is falsifiable
  kind: test | script | manual | live | local | validate   # what kind of proof backs the claim --
                                  # live and validate resolve exactly like manual (best-effort
                                  # path-checking, tolerant of a ref with no repo-rooted anchor;
                                  # validate's ref is typically a template/resource file whose
                                  # CONTENT the item's own asserts describes -- resolution is still
                                  # existence-only); local resolves exactly like script (a real
                                  # repo-rooted .py/.ps1/.sh path, test class or Gradle task must be
                                  # findable in ref). All are kept as distinct kinds so the YAML
                                  # itself signals the proof's real shape rather than being folded
                                  # into an older name.
  ref: path/to/Test.java#method or scripts/proofs/whatever.ps1   # where the proof lives
  asserts: one-line statement of what the proof actually checks
  provenRed: true                # whether a RED reproduction was captured before the fix
facet: app-ui                    # optional -- dashboard facet id (ledger/dashboard/facets.yml); overrides the surface rules
actor: ai | owner | both         # optional -- who has to act next (the dashboard's work queue); inferred when absent
blocker:                         # optional -- what stops the next step
  type: owner-decision | owner-act | ai-credits | ai-paused | ai-quota | external-service | missing-asset | red-gate | red-ci | hardware | time-window | dependency | other
  ref: what to look at (a decision id, a ledger id, a workflow, a URL)
  since: 2026-12-11
  note: one line
```

`guard` (MASTER-ROADMAP.md F6 / `R11`) exists so a `status: DONE` claim is falsifiable — it names the
test or script that proves it, not just a sentence asserting it. Filed OPEN items may leave it absent
(there is no proof yet); closing an item without one is a claim, not a proof. `R11`'s full card (ledger
restructuring, derived gate numbers) is separate, larger, and not implied by this field's presence.

**Enforced, not just documented, as of `check-done-item-guards.py` (R11's core mechanism, landed
2026-08-14).** The field existed from 31e39f22 onward but nothing checked it — a `guard` could be
absent from a DONE item, or present and pointing at nothing, and neither was ever caught. Four rules
now run on every gate pass (`scripts/quality/check-done-item-guards.py`, wired into
`run-ai-knowledge-gate.ps1`, step [37/39] at the time of writing):

1. **Coverage.** Every `status: DONE` item must carry a `guard:` block (`proof` on its closed line), unless its id is in
   `scripts/policy/done-item-guard-policy.json`'s `legacy.ids` — the DONE-without-guard items
   that predated the checker, frozen 2026-08-14 (177 then; 168 today, shrunk as designed). An id leaves the legacy list (with `frozenCount`
   lowered in the same commit) once its item genuinely gains a guard, changes status away from
   `DONE`, or is deleted — leaving a no-longer-needed entry in place is itself a checker failure.
2. **Resolution.** Every `guard:` block present on *any* item, regardless of status, must actually
   resolve, checked mechanically:
   - `kind: test` — the file at `ref` (before any `#method` or trailing `(...)` note) must exist. If
     a `#method` is given, it must exist as a real method DECLARATION (a word-boundary, not-a-
     substring-of-a-longer-name match) and, for a `.java` file, be annotated `@Test`/
     `@ParameterizedTest`/`@RepeatedTest`/`@TestFactory`/`@TestTemplate` — citing a private helper
     the test happens to call is not the same claim as citing the test itself.
   - `kind: script` — at least one concrete anchor must be found: a repo-rooted `.py`/`.ps1`/`.sh`
     path, a fully-qualified Java test class (package **and** simple name both verified against the
     real file, not simple-name-only), or a Gradle task path (`:Module:sub:task`, module directory
     verified to exist) — a bare mention of the word "gradlew" with no specific task or class is
     **not** an anchor (the wrapper trivially exists in any checkout and proves nothing).
   - `kind: manual` — best-effort only: any *repo-rooted* path mentioned (starting with `scripts/`,
     `NPDevContract/`, `docs/`, etc.) must exist. Most manual guards name no file at all (a live-app
     HTTP interaction, a `gh api` call) and that is fine — see the checker's own module docstring
     ("HONEST LIMIT") for exactly what is and isn't checked, and why a bare filename or an app-relative
     path like `` `_ops\Run-FinalApp.ps1` `` (emitted per-app at generation time, never tracked in this
     repo) is deliberately not chased.
3. **Honesty.** A `legacy.ids` entry whose item no longer needs the exemption (deleted, un-DONE, or
   now genuinely guarded) is a stale-entry finding.
4. **History-anchored ratchet.** Rule 1's "shrink-only" claim about `legacy.ids` is only true if it is
   pinned to a point in git history — comparing the *current* `legacy.ids`/`frozenCount` against each
   other, both declared in the same file in the same commit, cannot detect a new id added in that same
   commit. Proven by direct reproduction (independent review, 2026-08-14): hand-add a brand-new
   `status: DONE`, no-`guard:` item, add its id to `legacy.ids`, bump `frozenCount` to match — with
   only rules 1–3, the checker reports zero findings. The checker now also compares `legacy.ids`
   against its value at `git merge-base HEAD origin/main` (the same mechanism
   `check-pack-diff-gate.py` already established for the analogous "did this branch's own diff do
   something it shouldn't" question): any id added since that merge-base must have already been a
   guard-less `DONE` item **at** the merge-base (genuine pre-existing debt), or the finding fires.
   `frozenCount` must also equal `len(legacy.ids)` exactly. If no merge-base can be resolved (no
   network/remote/history), this rule is skipped for that run rather than failed — this repo's own CI
   fetches full history (`fetch-depth: 0`), so that case does not arise there.

Three real guards were backfilled onto pre-existing DONE items in the same commit that added the
checker, to prove the ratchet resolves something real rather than only asserting it: `REG-142` (a
`script` guard pointing at `check-template-resource-shadowing.py`, itself already wired into the gate
as the regression control for that exact bug), `REG-108` (a `test` guard naming
`ModelSourceResolverTest#packContributedRolesPropertyScopesAndPropertiesAreMergedNotDropped`), and
`STOR-2` (a `script` guard pointing at `check-rollback-claims.py`, described in
`run-ai-knowledge-gate.ps1`'s own step comment as "the mechanical half of STOR-2").

`legacyDetailRef` (optional) no longer appears on any current item: it used to point into
`docs/NPDEV_OPEN_ITEMS_REGISTER.md`'s `#reg-N` anchors for the original, often multi-thousand-word
investigation narrative, and md-zero-2026-08-11 PLAN.md Phase 2 removed it from all 64 items in the
same commit that moved that doc out of the repo -- each item's `detail:` field was confirmed
self-sufficient first. `generate_open_items.py` still renders the field if a future item sets it
(e.g. pointing at something else entirely), but nothing currently does.

## Generating OPEN_ITEMS.md

```
python scripts/quality/generate_open_items.py           # writes <Build>/docs/OPEN_ITEMS.md
```

Renders OPEN_ITEMS.md from every `ledger/items/*.yml` and `ledger/closed.yml`, validating them first
(required fields, enum values, `status: DONE` requires `closed`). Never hand-edit the generated
file. `manual-runbook` (not wired into any gate -- confirmed by grep before this note was written;
the previous version of this line claimed otherwise). md-zero-2026-08-11 PLAN.md Phase 6: the
rendered doc is no longer committed to the repo at all (build output, per
`docs/BUILD_OUTPUT_LOCATION_POLICY.md`) -- there is nothing left to `--check` against, so that flag
is gone.

**Dependency note:** this script needs PyYAML (`import yaml`), same as the other ledger/gaps.yml
readers (`scripts/docs/generate_gaps_roadmap.py`, `scripts/ai/extract_platform_status.py`, `scripts/ai/build_open_state.py`, the docs generators
`generate_group_d_docs.py` / `generate_group_e_docs.py`, `check-semantic-inventory.py`) and
`scripts/quality/check-workflow-yaml-syntax.py`; most other scripts are stdlib-only (`build_knowledge.py` treats PyYAML as optional).
Declared in `scripts/requirements.txt`; `.github/workflows/ai-knowledge-gate.yml` installs it
(`pip install -r scripts/requirements.txt`) before running any of them.

## What consumes the ledger now

- `scripts/quality/generate_open_items.py` — renders OPEN_ITEMS.md, and is reused by
  `check-done-item-guards.py` for schema-validated item loading (`from generate_open_items import
  load_items`) rather than re-implementing the same validation twice.
- `scripts/quality/ledger_closed.py` — the one reader and writer of `ledger/closed.yml`, used by everything
  below, by the AI knowledge index and by the dashboard.
- `scripts/ai/build_open_state.py` — reads `ledger/items`, `ledger/closed.yml` and `ledger/boundaries` and writes
  `ledger/session-state/open-state.md`.
- `scripts/quality/check-done-item-guards.py` — enforces the `guard:` coverage ratchet and resolution
  rules described above, against `scripts/policy/done-item-guard-policy.json`.
- `scripts/external-review/build-review-pack.py`'s `FORBIDDEN_PATH_PATTERNS` names `OPEN_ITEMS\.md$`
  (excluding it from any external-AI review pack, since it carries the platform's own conclusions
  about itself) and `NPDEV_OPEN_ITEMS_REGISTER\.md$` (the archived register that pattern was
  originally written for, moved out of the repo in Phase 2 of the same plan -- that half is now
  moot, harmless, not cleaned up here). Both patterns scan the working tree a review pack is built
  from; OPEN_ITEMS.md not being tracked in git any more (Phase 6) makes its own pattern moot too
  the moment nobody generates a local copy before building a pack.

## History

Prototyped 2026-07-28 against a 9-item subset (REG-54–REG-62, that session's own work) to prove the
schema, the generator, and gate-compatibility before committing to a full cutover. Full migration —
the remaining ~54 ids, the register-archival banner, Rule T1's YAML repoint, and Rule T3's
retirement — landed 2026-07-29 (docs/REMEDIATION_PLAN.md R-P1). `check-register-consistency.py`
(the checker that ran Rule T1 against `docs/EXECUTION_TREES.md`, and the original summary-vs-detail
rule against `OPEN_GAPS_AND_ROADMAP.md`'s 19 items and `LAUNCH_READINESS_GAPS.md`'s 24) was itself
deleted by md-zero-2026-08-11 PLAN.md Phase 2, along with `EXECUTION_TREES.md`,
`NPDEV_OPEN_ITEMS_REGISTER.md` and `LAUNCH_READINESS_GAPS.md` -- all 177 items across every ledger
family it guarded were DONE. `OPEN_GAPS_AND_ROADMAP.md` itself is unaffected: it had already become
a generated projection of `ledger/gaps.yml` in this same branch's Phase 1, before Phase 2 removed
the checker that used to cross-check it by parsing its prose.
