# Flows — NPDev's durable workflow engine

> **Status:** first documentation pass for this surface (T1.10). Every claim below cites the code that makes it
> true — `FlowStepDefinition.java`, `KernelRunner.java`, `FlowInstance.java`,
> `FlowInstanceStatus.java` — not a description of intent. Where the engine's real behavior differs
> from what you might expect, that's called out explicitly rather than smoothed over.

## 1. What a flow is, and why "durable" matters

A **flow** is a named sequence of steps compiled from your model's `flows[]` declarations. It runs
inside the generated app's own JVM, driven by `KernelRunner` (the same class that backs every
capability call, event, and scheduled job). Nothing about that makes it different from an ordinary
function call — until a step needs to **wait for something that hasn't happened yet**: an approval,
a payment webhook, a reply to an email. An ordinary function call can't do that; it would have to
block a thread indefinitely, or the caller would have to hold the process open until the answer
arrives.

NPDev's flow engine instead **persists the wait**. When a flow reaches an `awaitEvent` step whose
event hasn't arrived, the engine writes the flow's entire state — where it is, what it's waiting for,
everything computed so far — to a database row, and the JVM is free to do anything else, including
restart. When the event eventually arrives (seconds or weeks later, in this process or the next one
after a deploy), a separate mechanism finds the waiting instance and resumes it exactly where it left
off. This is the same category of durability Temporal, Camunda, and Zeebe sell — the platform's own
`KernelRunner` implements it in one class, not a separate service.

The rest of this document is that engine's actual contract: what it guarantees, what it doesn't, and
where every claim is proven in code or by a test.

## 2. The flow-instance state machine

Every running flow is a `FlowInstance` row, and its `status` is one of exactly six values —
`FlowInstanceStatus.java:3-10` (`NPDevKernel/kernel/src/main/java/com/npdev/kernel/execution/`):

```
RUNNING, WAITING_EVENT, COMPLETED, FAILED, FAILED_PERMANENT, STUCK
```

`FlowInstance` is an immutable record (`FlowInstance.java`); every transition is a `mark*` factory
method that returns a **new** record — there is no in-place mutation to get wrong.

```
                         ┌────────────────────────────────────┐
                         │  step succeeds (checkpoint)          │
                 ┌───────▼────┐                                │
  flow starts ──►│   RUNNING  ├────────────────────────────────┘
                  └──┬───┬───┬┘
                     │   │   │
     hits AWAIT_EVENT│   │   │ all steps done, or resume
     (event not yet  │   │   │ finds nothing left to run
      present)       │   │   └───────────────────────────► COMPLETED  (terminal)
                     │   │
                     │   │ step fails -- terminal status chosen by
                     │   │ resolveFailureTerminalStatus(); if the flow
                     │   │ declares ANY onFailure steps, compensation
                     │   │ (§5) runs first, then the SAME status applies
                     │   ├───────────────────────────────► FAILED            (terminal)
                     │   ├───────────────────────────────► FAILED_PERMANENT  (terminal)
                     │   └───────────────────────────────► STUCK             (terminal in practice)
         ┌───────────▼──────────┐
         │     WAITING_EVENT     │
         └──┬────────────────┬──┘
   resumeExecution finds     │ resume attempted -- retried with
   the matching event,       │ exponential backoff, 5s .. 300s cap
   steps proceed             │
            │                │
            ▼                ▼
         RUNNING        WAITING_EVENT (retry)
                              │
                              │ ONLY a real resume failure
                              │ (exception:*) counts; its
                              │ resumeAttemptCount reaches
                              │ RESUME_MAX_ATTEMPTS = 20
                              ▼
                            STUCK
```

**A quiet wait never becomes STUCK (R2.1).** The retry arrow above covers two very different
situations, and only one of them can end in `STUCK`. A resume that finds *no event yet* — the
ordinary state of a flow parked on an approval nobody has given — records `missing_event` and is
measured against **no cap at all**, so it stays resumable indefinitely and keeps only the backoff
delay. A resume that genuinely **throws** records `exception:*` and still counts toward
`RESUME_MAX_ATTEMPTS = 20`. Before R2.1 both shared the cap, and since `resumeDelayMillis`'s ladder
(5s, doubling, capped at 300s) sums to 4,515s across 20 misses, roughly **75 minutes of pure quiet
permanently killed exactly the long human waits this document advertises** — with no later event
able to revive the instance. The two tallies share one `resumeAttemptCount` field, so the counter is
reset at the quiet→real changeover (`FlowInstance.withResumeStreakReset`); otherwise the first real
fault after a long wait would be an instant STUCK.

Every arrow above is a real call site, named here by method (the same edges, with the actor and trigger of each, are
curated in `scripts/policy/flow-lifecycle-edges.json`, which `scripts/quality/check-graph-sources.py` re-verifies against
the Java; `python scripts/docs/generate_platform_graphs.py` draws them):

| Transition | Where | Condition |
|---|---|---|
| *(start)* → RUNNING | `KernelRunner.execute` → `FlowInstance.start(...)` | the instance is created, then persisted |
| RUNNING → RUNNING | `KernelRunner.executeFlowInstance` (`FlowInstance.markRunning`) | every successful step checkpoint |
| RUNNING → WAITING_EVENT | `KernelRunner.executeFlowInstance` (`FlowInstance.markWaiting`) | an `AWAIT_EVENT` step's event isn't found yet |
| RUNNING → COMPLETED | `KernelRunner.executeFlowInstance` (`FlowInstance.markCompleted`) | all steps done, or resume past the end |
| RUNNING → FAILED / FAILED_PERMANENT / STUCK | `KernelRunner.executeFlowInstance`; `FlowRunOutcomes.resolveFailureTerminalStatus` | a step fails; `resolveFailureTerminalStatus` picks the terminal status — compensation (if declared) runs first, then the same status applies either way |
| WAITING_EVENT → RUNNING | `KernelRunner.resumeExecution` (its status guard) | `resumeExecution` finds the awaited event |
| WAITING_EVENT → WAITING_EVENT | `ResumeCoordinator.java` (`applyResumeBackoff`) | resume attempted, nothing found yet — backoff, **no attempt cap** (R2.1) |
| WAITING_EVENT → STUCK (shape guard) | `FlowRunOutcomes.refuseIfFlowShapeChanged` | REG-238: the flow's step shape changed since this instance was checkpointed — see "Resuming across a reshaped flow" below |
| WAITING_EVENT → STUCK (attempt cap) | `FlowInstance.markResumeFailure` | `resumeAttemptCount + 1 >= RESUME_MAX_ATTEMPTS` (constant `20`) — reached **only** on real `exception:*` resume failures; `missing_event` passes `RESUME_NO_ATTEMPT_CAP = 0`, which `markResumeFailure` treats as never-exhausted (`ResumeCoordinator.applyResumeBackoff`) |

> This table cites methods, not line numbers: line citations drifted badly twice (one was ~1,200 lines off, and
> others pointed into classes since extracted into `ResumeCoordinator` and `FlowRunOutcomes`). If a method named here
> has moved, `scripts/quality/check-graph-sources.py` fails on the curated copy of this table — fix both.

**Terminal-status selection** (`FlowRunOutcomes.resolveFailureTerminalStatus`):

```
INPUT_VALIDATION_FAILED, INVARIANT_FAILED, EVENT_PAYLOAD_INVALID   → FAILED_PERMANENT
CAPABILITY_FAILED, sub-kind CONTRACT / AUTH / PERMANENT / NOT_FOUND → FAILED_PERMANENT
CAPABILITY_FAILED, sub-kind TRANSIENT / RATE_LIMIT / TIMEOUT        → FAILED
EVENT_PERSIST_FAILED, FAILED                                        → FAILED
```

**`COMPLETED` and `FAILED_PERMANENT` are true dead ends**, and `FAILED` is only recoverable by the
operator action below (PROC-7) — nothing in the automatic paths of `KernelRunner.java` ever
transitions an instance back out of them. **`STUCK` does not self-heal**: `resumeExecution`'s
status guard (see the table above) accepts `RUNNING` and `WAITING_EVENT` but not `STUCK`, so no
sweep will ever pick a stuck instance back up on its own.

**But `STUCK` is no longer a dead end (R2.2).** `KernelRunner.unstickExecution(executionId)` returns
the instance to `WAITING_EVENT`, zeroes `resumeAttemptCount` and clears the eligibility timestamp so
the very next sweep considers it, via the `FlowInstance.withUnstuck(now)` factory. It deliberately
does **not** resume inline — the ordinary sweep path then carries it, with its usual idempotency and
correlation checks. Exposed as `POST /api/executions/{id}/unstick`, **SUPERUSER-gated** (not ADMIN;
see §9). Refuses with `NOT_STUCK` on any other status, and refuses a `STUCK` row carrying no
`waitingForEventName` — `STUCK` is reachable from `RUNNING`, and such a row cannot legally hold
`WAITING_EVENT`.

**Operator retry and cancel (PROC-7).** Two more SUPERUSER-gated transitions, both audited:

- `KernelRunner.retryFailedExecution(executionId, ctx)` — `FAILED` only, via
  `FlowInstance.withRetry(now)`: the instance goes back to `RUNNING` at the **same**
  `currentStepIndex` with the failure quartet and the resume streak cleared, and is re-entered
  through `resumeExecution` under the instance's own tenant/actor (the trusted resume role). Earlier
  steps are not re-run. Refused with `NOT_RETRYABLE` for any other status (`FAILED_PERMANENT` means a
  contract/validation error a retry cannot fix) and `NOT_RETRYABLE_COMPENSATED` when the flow
  declares `onFailure` compensation (compensation already undid the earlier steps, so re-entering
  forward would re-apply only the tail). `POST /api/executions/{id}/retry`.
- `KernelRunner.cancelExecution(executionId, actorId)` — `WAITING_EVENT` or `STUCK` only (never
  `RUNNING`, which could race a live thread), via `FlowInstance.markCancelled(actor, now)`. There is
  **no `CANCELLED` status**: a cancelled instance is `FAILED_PERMANENT` with
  `lastErrorCode = CANCELLED_BY_OPERATOR` and the cancelling actor in `lastErrorMessage`, so it is
  outside the resume sweep and an awaited event published later does not resume it. Refused with
  `NOT_CANCELLABLE` otherwise. `POST /api/executions/{id}/cancel`.

## 3. The 11 step kinds

The runtime enum is `FlowStepDefinition.Type` (`FlowStepDefinition.java`) — exactly these 11
values, each with its own factory method:

| Kind | Factory | What it does |
|---|---|---|
| `INVARIANT_CHECK` | `invariant(name, scope, checkpoint, invariants)` | Evaluates named invariants at a `PRE` or `POST` checkpoint (`checkpoint` is a field *of* this step, not its own step kind) |
| `CAPABILITY_CALL` | `capabilityCall(...)` | Dispatches to a capability adapter (a concept's generated CRUD, or a platform capability like `notification.send`) |
| `EMIT_EVENT` | `emitEvent(name, eventName, payloadRef, eventDataRefs)` | Publishes an event immediately |
| `SCHEDULE_EVENT` | `scheduleEvent(..., delaySeconds)` | **delay 0:** publishes immediately (identical to `EMIT_EVENT`'s path). **delay > 0 (R2.4):** writes a PENDING `npdev_scheduled_event` row and publishes NOTHING during this execution — the drain publishes it once `due_at` passes (§7) |
| `BRANCH` | `branch(name, condition, thenSteps, elseSteps)` | Evaluates a string expression, runs one nested step list |
| `AWAIT_EVENT` | `awaitEvent(name, eventName, awaitRef, ...)` | Suspends until a matching event arrives — §4 |
| `MAP` | `map(name, fromRef, toRef)` | Copies a value from one flow-state reference to another |
| `RETURN` | `returnValue(name, returnRef)` | Ends the flow, producing a value |
| `FOR_EACH` | `forEach(name, collectionRef, itemKey, loopSteps, maxLoopIterations, parallelAwait)` | Bounded iteration over a collection; `parallelAwait` (default `false`) opts a loop body (exactly one top-level `AWAIT_EVENT` step, plus any number of other non-`FOR_EACH` steps before/after it, since Wave 3) into N-way parallel waiting (B15(B)) instead of one-at-a-time (B15(A)) — §6 |
| `PROCEDURE_STEP` | `procedureStep(name, step, outputRef)` | Carries one concept step of the merged vocabulary (`set`, `readConcept`, `listConcepts`, `runQuery`, `deleteConcept`) as the procedure step that already implements it, so a flow and a procedure run the same code — see "The concept steps, `expose` and `runAs`" below |
| `CALL_FLOW` | `callFlow(name, flowName, inputRef, outputRef)` | Synchronously starts another flow by name as a separate execution and stores its output in flow state (a concept-record output is the map `{conceptName, id, tenantId, data, rowVersion}`, so its fields nest under `data`) |

Any step, regardless of kind, can additionally carry `onFailureSteps` (`withOnFailure`,
`FlowStepDefinition`) — used only for compensation, §5.

**A correction worth naming.** An earlier internal estimate of this list (repeated in a since-removed `EXECUTION_TREES.md`) included `PRE` as a
step kind. That's wrong: `PRE`/`POST` are the two values of the *checkpoint* field on an `INVARIANT_CHECK` step,
not a step kind of their own. `FOR_EACH` is the real kind it was mistaken for, and `PROCEDURE_STEP` and `CALL_FLOW` were added
later (FORM P3-T5b; the `CALL_PROCEDURE` kind that existed in between was removed on 2026-11-16, see `BREAKING.md`). This document is the corrected version.

### The author-facing step names, and how they map to the 11 kinds

Authors don't write `FOR_EACH` in JSON — the schema's `flowStep.type` enum (`$defs.flowStep` in
`NPDevContract/dsl/src/main/resources/schema/model.schema.json`) accepts exactly 19 canonical names:

```
invariantCheck · capabilityCall · generatedAction · notify
emitEvent · scheduleEvent · return · branch · awaitEvent
createConcept · updateConcept · map · forEach
set · readConcept · listConcepts · runQuery · deleteConcept · callFlow
```

The 23-synonym DSL-1 vocabulary (`validate`, `assign`, `callCapability`, `if`, `await`, `waitForEvent`, ...) is
retired (DSL 2.0, `BREAKING.md`; the `npdev migrate` codemod rewrites old models). Two passes turn the 13 names
into the 10 real kinds:

1. **Parse-time canonicalization** — `JsonModelParser.normalizeStepType`
   (`NPDevContract/dsl/src/main/java/com/npdev/dsl/v1/parser/JsonModelParser.java`) maps each canonical name to
   its AST-level name (it no longer collapses aliases; a `notify` step never reaches it: `lowerNotifyStep` turns it into a `map` plus a `notification.send` `capabilityCall` first).
2. **Compile-to-kernel mapping** —
   `CompiledModelFlowDefinitionProvider.toFlowSteps`
   (`NPDevKernel/adapters/flow-compiled/.../CompiledModelFlowDefinitionProvider.java`) maps those
   AST names down to the 11 `FlowStepDefinition.Type` values. Notably, `generatedAction`, `createConcept`, and
   `updateConcept` are **all author-facing sugar for `CAPABILITY_CALL`** — they compile to a call
   against the concept's own generated CRUD capability, not a distinct runtime behavior.

   **Resolved (2026-07-27, the DSL 2.0 planning gate in the retired DSL 2.0 plan §2.A.0):**
   confirmed directly in `ModelCompiler.java` — `isConceptPersistenceStep`/`isCapabilityLikeStep`
   (`:1539-1547`, `:1587-1592`) both name `createEntity`/`updateEntity`/`createConcept`/`updateConcept`
   as concept-persistence steps, and `resolveCapabilityNameForStep`/`resolveOperationNameForStep`
   (`:1549-1567`) resolve them unconditionally to capability `"persistence"`, operation `"save"`. So
   this is genuinely **(a) sugar, not (b) a distinct behavior**: the step-kind count above is
   correct as stated, not understated. A `createConcept` that creates a record gets the same defaults
   as the CRUD API (literal and `defaultExpression` defaults, `nextNumber` sequences, lifecycle
   initial state), and an `updateConcept` never re-applies defaults (ENG-6).
   Both are tenant-checked on existing ids (TEN-1): a flow in one tenant that is handed a record id owned
   by another tenant fails with `PERSISTENCE_RECORD_NOT_IN_TENANT` ("record not found for this tenant")
   and leaves that record untouched. Tables without a `tenant_id` column stay unscoped.

### The concept steps, `expose` and `runAs` (FORM P3-T5b)

Five author-facing step names have no kernel kind of their own: `set`, `readConcept`, `listConcepts`, `runQuery` and
`deleteConcept` compile to `PROCEDURE_STEP`, which carries the procedure step that already implements them and runs it
as a one-step procedure (`ProcedureFlowStep`) — so a flow and a procedure run the same code for a read, a query or a
delete, and refs resolve the same way. `callFlow` compiles to `CALL_FLOW` (`CallFlowStep`): it starts the named flow
synchronously as a separate execution (own instance, trace and permission check), binds its output, fails the calling
step if the callee does not finish, and refuses nesting deeper than 16. The host runs the one-step definitions as
supplied (`ProcedureRunner.execute(definition, ...)`); declared procedures still run by name.

Flow-level keys: `expose` is `api` (default), `ui` or `internal`; only `api` flows get a public
`POST /api/flows/{name}/execute` (also refused by the direct-execution gateway and left out of OpenAPI), and an
`internal` flow is started by `callFlow`. `runAs: system` runs every step as the tenant's system principal with the
caller kept for audit (`ProcedureElevation`); the caller still needs `flow.execute` to start it. `trigger` starts a flow without an HTTP call. An
event trigger runs as the system principal only when the flow declares `runAs: "system"`; otherwise it runs as the
event's actor with the base role `USER` (never the actor's other roles, so a flow listening to what an administrator
does cannot borrow the administrator's rights); `{schedule}` and `{webhook}` always run as the system. Whatever they
run as, flow and procedure steps never read or write a `system` concept (password hashes, reset tokens, two-step
secrets, sessions). `{event, condition}` runs it whenever the event is published
(`FlowEventTriggerService`, tenant of the event or the home tenant, `condition` over `$event`, once per event id, a re-emitting chain is cut at depth 8, failures never reach the publisher);
`{webhook}` names a capability that declares `inbound` and runs on every verified delivery with the mapped payload
(at most one flow per door; fan out with `inbound.eventName` and flows whose trigger is an event; a failing flow answers 500 so the sender retries); `{schedule}` is the flow's cron. Several flows may name the
same event: each is its own subscription and all of them fire.

### The merged vocabulary's keys (FORM P3-T5c)

These let the retired `procedures[]` and `orchestrationRules[]` (removed in DSL 3.0) be written as flows; each runs through the same procedure-step code (or
`CapabilityCallStep`) as before. **`set`** takes ONE expression in `value`, evaluated strictly: every `$ref` must
resolve (a typo fails the step with `REF_UNRESOLVABLE`), a bare name is refused and a text literal is quoted
(`'text'`). **`map`** with `select` (field to literal-or-`$ref`, an explicit `null` allowed) builds ONE object;
with `collection` + `itemKey` it builds a list, one object per item; with neither it is the plain copy. **`updateConcept`**
with `id` + `set` (instead of `input`) changes the listed fields of one row through `ConceptGateway`
(`CONCEPT_NOT_FOUND`, strict refs), and `createIfMissing: true` creates it with a NEW generated id on a miss.
**`capabilityCall.errorTarget`** turns a failed call into the value `{code, message, kind, retryable, httpStatus?,
details}` under that state key (the step succeeds, its output is removed; a later success clears the key), where
`onFailure` is compensation of EARLIER steps: they are different mechanisms. **`createConcept.ifExists: skip`** turns a
unique-constraint conflict, or an `id` that already exists (a soft-deleted record included), into a skipped step
(output `null`); it never changes the existing record. Any other failure still fails. A flow's `concept` is
optional (a concept step then names its own `scope`) and `description` says what it is for. A `runAs: system` flow must be
`expose: internal` unless an event, schedule or webhook trigger starts it; nobody can start it by name. A concept record read by one step is a plain
map `{conceptName, id, tenantId, data, rowVersion}` in the next; a ref such as `$ride.status` reads the record's
FIELDS first, as on a procedure's record, and `$ride.data.status` works too. Flow state may hold `null` values.

**A `$name` must have a source.** A `$name` in a step needs a key that some step of the same flow produces (its
`output`, `errorTarget`, `awaitRef` or a loop item), or a key the engine sets, such as `input`, `last`, `lastEvent`,
`executionId`, `tenantId` or `actorId`. The check covers the whole flow and ignores step order and branches. A name
that nothing produces is a validation error: `$name has no source`. Without the check, the engine would not fail at the
typo: a value would receive the text `$name` itself. The fix is to correct the name, or to read a field of the flow's
input with `$input.<field>`.

**Screens and hooks reach flows by the old name (stage 3).** A panel action or data source, an `onRowLoad`, an aggregate hook (`onValidate`/`onCommit`/`beforeAction`...), a workbench action and an agent `photoIntake` name a `procedure`; that name may now be a flow. `ProcedureRunner` runs a declared procedure first and, only when no procedure has the name, the flow of that name through the kernel runner, answering in the procedure result shape (`state.return` = the flow output; a failed step's `CODE:` becomes `failureCode`; a flow that parks on an event is reported as `FLOW_WAITING`). Validators, the reference index and the pack composer resolve those names against `procedures[]` and `flows[]`. Each such call is a flow execution (an instance and a checkpoint per step), and the caller needs `flow.execute` like any flow start.

### Worked examples, from real sample models

`NPDevSamples/medium-expense-approval/Input/model.json`'s one flow, `SubmitExpense` (`:260-340`),
exercises 6 of the 11 kinds in sequence:

```jsonc
{ "type": "invariantCheck", ... }                               // → INVARIANT_CHECK
{ "type": "createConcept", ... }                                // → CAPABILITY_CALL
{ "type": "emitEvent", "event": "ExpenseSubmitted", ... }        // → EMIT_EVENT
{ "type": "branch", "condition": "$saved.needsManagerApproval==true",
  "then": [
    { "type": "awaitEvent", "awaitEvent": "ExpenseApproved",
      "match": { "correlation": true } },                        // → AWAIT_EVENT
    { "type": "capabilityCall", "capability": "notification", ... }, // → CAPABILITY_CALL
    { "type": "capabilityCall", "capability": "webhook", ... },  // → CAPABILITY_CALL
    { "type": "return", "value": "$approval" }                   // → RETURN
  ], "else": [ ... ] }                                           // → BRANCH
```

`NPDevSamples/canonical-demo/Input/model.json`'s `CreateAppointment` flow covers `MAP`
(`"type": "map"`) and `SCHEDULE_EVENT` with a real delay (`"delaySeconds": 86400`).
`NPDevSamples/user-minimal/Input/model.json`'s `AwaitDemo` flow is a minimal, dedicated
`AWAIT_EVENT` example — two steps, nothing else.

> **DSL 2.0 (2026-07-27, the retired DSL 2.0 plan §2.A):** the spellings above are the
> canonical ones as of this writing — `model.schema.json`'s `flowStep.type` enum now accepts exactly
> these names (the kinds above, plus `createConcept`/`updateConcept`/`generatedAction` sugar; `callProcedure` came later and was replaced by `callFlow` on 2026-11-16);
> the 23-alias v1 vocabulary (`validate`, `assign`, `callCapability`, `if`, `await`, `waitForEvent`,
> `cap`/`op`/`out` field shorthands, etc.) is retired. Line numbers against these two files are
> intentionally omitted above since the migration renumbered their content slightly; the flow/step
> names quoted are stable.

**Resolved (2026-07-29):** the gap noted here — no real sample
model used `FOR_EACH` or `onFailure` (compensation) — is closed by `NPDevSamples/dsl-conformance-max`,
a DSL surface-coverage fixture (validated, not run as a demo) that exercises both, alongside six other
schema sections a corpus-wide measurement found at zero or near-zero coverage. Its own `README.md`
documents exactly what it covers and why. `KernelRunnerForEachDurabilityTest`/
`KernelRunnerCompensationTest` remain the real *runtime-behavior* proof for both kinds; this fixture's
job is parse/compile-time coverage, not runtime proof.

**generatedAction is now genuinely usable (2026-07-29, F4).** It was documented as sugar for
`CAPABILITY_CALL` above, correctly, but `FlowValidation`'s step-type switch had no case for it, so
every authored model using it was rejected as "unsupported step type" despite the compiler and
generator/runtime already having full, tested support downstream — see ledger item REG-65 for
the measured evidence. Fixed by adding the missing case; `dsl-conformance-max` now includes a real
`generatedAction` step as its own proof.

## 4. `AWAIT_EVENT` in depth — the differentiator

This is the reason the engine exists, so it gets the most space.

### Suspending

When `executeSteps` hits an `AWAIT_EVENT` step whose event hasn't arrived
(`AwaitEventStep`), it stamps a wait descriptor into flow state under the key
`_npdev.await` (`FlowStateCodec.buildAwaitState`) — the awaited event name, whether
correlation matching applies, any payload-match refs, and the step's own index — then returns a
`WAITING_EVENT` result. `executeFlowInstance` turns that into `FlowInstance.markWaiting(...)`, and the
whole thing is written to the `npdev_flow_instance` table
(`NpdevFlowInstanceTable.java:17-57` — indexed on correlation id, waiting-event name, tenant, and
`(tenant, next_eligible_resume_at)` for the poller in §8) via whichever `FlowInstanceStore` adapter is
wired: `JdbcFlowInstanceStore` (Postgres/H2, real deployments) or `InProcFlowInstanceStore`
(`ConcurrentHashMap`-backed, dev/tests).

### What "correlation" actually means

An arriving event has to find the *right* waiting instance, not just *an* instance waiting on the
same event name. The match, all inside `KernelRunner.java`, requires **every** one of:

- the instance is still `WAITING_EVENT`;
- same tenant (`sameTenant`, `KernelRunner.java` — a blank tenant on either side is a
  wildcard, otherwise exact match);
- the wait descriptor's event name equals the arriving event's name;
- if the descriptor recorded a step index, it matches the instance's current step index;
- **correlation id matches**, unless the step explicitly opted out (authored as `"match": {"correlation": false}`) —
  `matchesCorrelation`, `KernelRunner.java`. A blank/null correlation id never matches
  (F9, FIRST_IMPRESSION_SPEC.md I7 -- fails closed, not a wildcard); otherwise a plain
  string-equality check;
- **payload match**, if the step declared `payloadMatchRefs`
  (`matchesAwaitPayload`, `KernelRunner.java`) — this is how a step waits for, say, "the
  approval event whose `expenseId` equals mine," not just any event of that name;
- the event hasn't already been consumed by *this* execution (next section).

`ResumeCoordinator.resumeWaitingExecutionsFor` (which `KernelRunner` delegates to) is what runs this match, whether
triggered by a live event just published or by the resume poller finding a persisted one.

### Ownership — two separate mechanisms, solving two separate problems

**(i) Correlation-id ownership** stops two different tenants' flows from colliding on the same
correlation id. `CorrelationOwnershipStore` (`JdbcCorrelationOwnershipStore` /
`InProcCorrelationOwnershipStore`) is claimed via `enforceCorrelationOwnership`
(`KernelRunner.java`) on every flow start and every external event. The JDBC adapter's real
safety net isn't the initial read — it's the database's own unique-constraint violation on
`npdev_correlation_owner` (`isDuplicateKey`, SQLState `23505`); the initial lookup is an optimization,
not the race-safety mechanism.

**(ii) Exactly-once event consumption per execution** stops one event — or one duplicate delivery —
from resuming the same instance twice. `isResumeEventAlreadyProcessed`/`markResumeEventProcessed`
(`ResumeCoordinator`) is backed by the generic `IdempotencyStore` under a reserved
capability name (`__flow_resume`), keyed by `(tenant, executionId, eventId)`. The moment
`findAwaitedEvent` selects a candidate event for an instance, it's marked processed
(`ResumeCoordinator.findAwaitedEvent`) — and the match logic refuses to re-match an already-processed event
for that execution.

### Surviving a restart — `ResumeBootstrapRunner`

`ResumeBootstrapRunner` (`NPDevKernel/adapters/resume-bootstrap-spring/.../ResumeBootstrapRunner.java:13-26`)
is a Spring `@EventListener(ApplicationReadyEvent.class)` hook: once, on boot, it calls
`kernelRunner.resumeAllWaitingExecutions(1000)`. It is a one-shot rehydration pass, not a special
code path — it drives the same `resumeAllWaitingExecutions` the recurring poller uses (§8), which
pulls every `WAITING_EVENT` instance across tenants and tries to resume each one whose awaited event
can actually be found, applying exponential backoff (base 5s, cap 300s) to anything still unresolved.
**This is the whole answer to "what happens if the JVM restarts while a flow is waiting":** nothing
special. The instance was already durable before the crash; boot finds it and tries to resume it,
exactly like the poller would have on its next tick anyway.

### Where a parked await resumes (nested awaits)

A parked await records the index of the **top-level** step it sits in (or inside: a `branch` arm, a
`forEach` body, an `onTimeout` list) -- not a count of trace entries, which nested steps inflate. A resume
restarts the top-level list at that step, so:

- an await in a `forEach` body resumes inside the right round (the loop's own progress key), wherever the
  loop sits in the flow;
- an await in a `branch` arm re-enters the **whole branch step**: steps of that arm that come *before* the
  await run again. Put the await first in its arm, or make the steps before it idempotent (the ride-hailing
  sample's `MatchDriver` is a no-op unless the ride is still `REQUESTED` for exactly this reason);
- to await more than once, use one `forEach` with a single await in its body rather than several awaits in
  separate branches.

A timed await is looked at again by its own deadline: the quiet-wait back-off (5 s, 10 s, 20 s ...) never
schedules the next sweep past it, so a 20-second `timeout` fires at about 20 seconds, not at the next rung.
A `callFlow` output reaches flow state in its persisted JSON shape (`$out.data.status`, `$out.id`),
so a condition reads the same value before and after the flow has parked.

### Who the steps after the wait run as

The steps after an `awaitEvent` run as the person who **started** the flow, not as the person or system whose event
resumed it. Reads, writes, deletes and called flows keep that person's id and the roles they had at the start, which
the kernel recorded then (`FlowActor`); a role granted or removed during the wait does not change the running flow. So
if the approver may do something the requester may not, a step after the approval is still refused. Use
`runAs: "system"` when the rest of the flow is the application's own work; a flow started by an event `trigger` runs
as the system only with `runAs: "system"` (a schedule or webhook trigger always does).

### Human tasks — the optional `task` block (PROC-1)

An `awaitEvent` step may carry a `task` block that turns the wait into a *human* task: who answers
(`assignee.user` — a flow-state ref such as `$saved.recipientUsername` — and/or `assignee.roles`), the
inbox `title`/`description` (`${path}` placeholders over flow state), the form `fields`, and the
`outcomes` (buttons) whose chosen `value` lands in the event payload under `outcomeField` (default
`outcome`). It is pure model metadata riding the compiled model: the durable await above is reused
unchanged, so in-flight instances and the resume guard are unaffected, and the runtime reads the task by
`(flowName, stepName)`. The step's own `timeout` is the task's due date. Validation refuses a `task` on a
non-await step, empty/duplicate outcomes, field names clashing with `outcomeField`/`completedBy`, and a
`task` inside a `parallelAwait` forEach.

The runtime is a read-side projection with no table of its own (`HumanTaskService`, runtimehost-core): a
task exists exactly while a flow instance is `WAITING_EVENT` on a step that declares a `task`. The parked
step is found through the kernel's own `_npdev.await` descriptor, and the task metadata is looked up in the
compiled model by `(flowName, stepName)`. Three endpoints, all authenticated and tenant-scoped
(`HumanTaskController`, also under `/api/v1/tasks`):

| Endpoint | Result |
|---|---|
| `GET /api/tasks` | `{items, count}` -- only tasks the caller may answer (username equals the resolved `assignee.user`, or the caller holds one of `assignee.roles`), oldest first; each item has `executionId`, `stepName`, rendered `title`/`description`, `startedBy`, `waitingSinceEpochMs`, `dueAtEpochMs` (from the step `timeout`), `overdue`, `recordId` |
| `GET /api/tasks/{executionId}` | the item plus `fields`, `outcomes`, `outcomeField` |
| `POST /api/tasks/{executionId}/complete` | body `{stepName, outcome, values}`; checks the caller is an assignee, validates `values` against the declared fields (undeclared keys are dropped), then publishes the step's awaited event and returns `{outcome, eventId, executionStatus}` |

Errors are `{error, message}`: `TASK_NOT_FOUND` 404 (also for another tenant's task), `TASK_FORBIDDEN` 403,
`TASK_NOT_OPEN` 409 (already answered, moved on, or a different step), `TASK_OUTCOME_INVALID` /
`TASK_FIELD_INVALID` 400, `TASK_PUBLISH_REFUSED` 409. The event is published straight through the kernel,
not through `/api/events/publish`, so an assignee needs no `PUBLISH_EVENTS` permission; admins can still
bypass the assignee check by posting the raw event to `/api/events/publish`. Resolved refs
(`assignee.user`, `${path}` in the title) read the instance's persisted flow state, and an unresolved ref is
`null`, never its own text, so a task cannot be answered by a user literally named `$saved.recipientUsername`.
Concept records written by a `createConcept` step are flat (`$saved.code`), but a `callFlow` output that is a concept record
nests the record's fields under `data` (`$notified.data.recipientUsername`).

The flow resumes as its ORIGINAL starter, so the answerer is recorded explicitly. The event payload is the
form values, plus `<outcomeField>` (the chosen outcome), `completedBy` (the answering user) and every
`match.payload` entry resolved against the instance state (otherwise an await declaring `match.payload`
would never match). In the flow the answer is `$<awaitRef>.<outcomeField>`, `$<awaitRef>.completedBy` and
`$<awaitRef>.<fieldName>`. Escalation pattern: await #1 with `task.assignee.roles ["Manager"]` and
`timeout: 86400` whose `onTimeout` runs a `notify.send` step; then a `branch` on `$<awaitRef> == null`
(an unresolved ref is null in conditions) whose then-branch is await #2 on the SAME event with
`task.assignee.roles ["Director"]`. Limit: the per-execution completion lock is per JVM, so on two app
nodes a double click could publish twice.

**Review before an AI answer applies (AI7-1).** A task may carry `task.proposal: { value, current? }` —
flow-state refs to the proposed values (usually an `externalAi.generate` output) and to the record they
would change. The inbox then shows `proposal.diff` (per key: before, after, changed) and a SHA-256 of the
proposal; the event payload gains `proposal` (the parked values) and `recordId` (from `task.record`),
both read from the parked instance state, never from the client, so what a later `callFlow` applies
is exactly what the reviewer saw. A prompt declared `review: required` makes the validator demand that
every flow calling it be followed IMMEDIATELY by such an `awaitEvent` task whose `proposal.value` is the
call's output, and bars procedures from calling it (they cannot wait). `optional` is recorded but not
enforced; `none` (default) changes nothing. Audit: the `externalAi.generate` row of a reviewed prompt
carries `review`, `inputHash` and `answerHash` (never the values); EVERY task completion now writes a
`humanTask.complete` row (`decision`, `reviewer`, and for a proposal task `proposalHash` — equal to the
generate row's `answerHash` when the reviewer approved what the vendor produced). Limits: the gate is
structural (author-time), not a runtime interception of arbitrary flows; the diff compares only the
proposal's own keys. Worked example: `ReviewedCatalogSuggestionFlow` in `dsl-conformance-max`, probes in
`behavior-probes/70-review-before-apply.json`.

### Resuming across a reshaped flow — the REG-238 guard

A restart is only "nothing special" when the flow comes back the *same shape*. A restart is usually a
**redeploy**, and a redeploy can carry an edited model.

`resumeExecution` resolves a persisted instance's flow definition fresh, by name, and then applies the
checkpointed `currentStepIndex` **positionally** to whatever step list comes back. If a step was
inserted, deleted, reordered or renamed in between, that index no longer identifies the step the
instance parked on, and the instance would silently re-enter the wrong one. The same applies to a hot
model reload, which reaches the identical code without a restart at all.

So every instance now carries a **structural fingerprint** of its flow's step tree, stamped into its
state at `execute()` time (`FlowShapeFingerprint`, `KernelRunner.execute`) and compared at resume
(`KernelRunner.refuseIfFlowShapeChanged`). On a mismatch the instance is marked `STUCK` with failure
code `flow_shape_changed`, naming both fingerprints and the checkpointed index.

What trips it: inserting, deleting, reordering or renaming a step at any depth; changing a step's
type; moving a step into or out of a branch or loop body. What deliberately does **not**: editing a
step's parameters in place (`inputRef`, condition text, capability/operation, timeouts, schemas). A
parameter edit leaves every step at its original index and name, so the instance re-enters exactly
the step it parked on — making that trip the guard would turn every routine edit into a mass-`STUCK`
event across every in-flight instance of the flow, which is worse than the hazard being guarded.

**Recovery:** restore the flow's step shape, then `unstickExecution`. The awaited event is *not*
consumed by a refusal — the guard returns before any step runs — so the original event still resumes
the instance once the shape matches. Un-sticking without fixing the model first simply refuses again,
with the same message.

**Honest limits.** This is detection, not version-pinned execution: the old flow shape is never
resurrected and an in-flight instance cannot be run to completion against it. Instances checkpointed
*before* this guard shipped carry no fingerprint and are allowed through unguarded, once, with a log
line; they are deliberately **not** back-stamped with the current shape, because stamping at resume
time would bless whatever shape happens to be live as if it were the checkpointed one — laundering
the exact misapplication the guard exists to catch. Those instances drain out under the old
behaviour. The fingerprint also rides in the instance's own state map, so it is a safety net against
operator and deploy accidents, not a defence against a hostile model.

## 5. Compensation (LNCH-17)

Full spec: `docs/architecture/FLOW_TRANSACTION_CONTRACT.md`. This section is the guarantee, stated
plainly.

A flow with **no** `onFailure` declaration anywhere takes the exact pre-LNCH-17 failure path — a
failing step just picks a terminal status (§2) and stops. A flow with **any step** declaring `onFailure`, top-level or nested in a
`branch`/`forEach` body, changes what happens on failure (`CompensationRunner.hasAnyOnFailure`, recursive since
RUN-3): `CompensationRunner.beginCompensation`
stamps five reserved state keys (compensation-active flag, terminal status, error kind/code/message; a sixth,
next-index, is maintained as compensation advances), then `runCompensations` runs every already-completed step's
declared `onFailure` block, **in reverse order**, from the failed step back to step 0 — durably
checkpointing after *each* compensated step, not just at the end. The step that itself failed does
**not** run its own `onFailure` — only the steps before it are compensated. A compensation block that
itself throws is caught, logged, and skipped; the rest of the unwind still runs (best-effort, not
all-or-nothing). Once compensation finishes, the terminal status is applied via the **same**
`markFailed`/`markFailedPermanent`/`markStuck` the no-compensation path uses — a caller cannot observe
a different outcome shape just because compensation ran.

**The crash-mid-compensation guarantee.** The very first thing a resumed execution checks
(`KernelRunner.java`, via `CompensationRunner.COMPENSATION_ACTIVE_KEY`) is whether the compensation-active flag is set. If it is, the resumed
execution **skips the forward step loop entirely** and jumps straight into the reverse-compensation
loop at its recorded resume point. A crash mid-compensation leaves the instance in status `RUNNING`
(never finalized) with that flag still set; resuming it re-enters compensation, not the forward flow.
Proven by `KernelRunnerCompensationTest.crashMidCompensationThenResumeOnFreshRunnerFinishesRemainingCompensationsExactlyOnce`
(`NPDevKernel/kernel/src/test/java/com/npdev/kernel/KernelRunnerCompensationTest.java:62`) — a real
crash-injection test (freezes a thread mid-checkpoint), resumed on a brand-new `KernelRunner` with no
shared in-memory state.

**Nested bodies (RUN-3).** A step inside a `branch` then/else body or a sequential `forEach` body can
declare its own `onFailure`. When a later step of **that same body** fails, the body's already-completed
steps that declared `onFailure` run their blocks in reverse order (for a `forEach`, only the **failing
iteration's** steps — earlier iterations finished successfully and stay done), and then the failure
propagates to the parent level, which compensates its own completed steps as above. As at the top level,
the step that failed does not compensate itself, and top-level compensation starts below the top-level step
that contained the failure. The nested blocks are planned into the instance state
(`__npdev_nestedCompPlan__`, with a durable pointer `__npdev_nestedCompNext__`) and run by
`runCompensations` before the top-level loop, checkpointing after each one, so the crash guarantee above
covers them too: each runs exactly once (`KernelRunnerNestedCompensationTest`, including the crash-and-resume
case). Limits: a nested step's `onFailure` runs when **its enclosing body** fails — a body that completed
normally is not revisited when a *later* top-level step fails; and a `parallelAwait` `forEach` body does
not support it yet (the validator warns).

## 6. `forEach` resumability (LIFT-LOOP-P2)

A `forEach` loop occupies exactly **one flat position** in the step trace — like `MAP` or
`CAPABILITY_CALL` — it does not expand the trace the way `BRANCH`'s nested steps do. Durability is at
**iteration granularity**: after each iteration's nested steps all succeed, a step-scoped progress key
(`"__forEachProgress." + stepName"`, `ForEachStep`) records "next iteration to run" into
flow state, checkpointed at the **same** outer step index — not `+1` — because the loop itself hasn't
finished; a crash-and-resume here must re-enter this step, not skip past it
(`ForEachStep`). On (re-)entry, the loop simply starts at the recorded index
(`ForEachStep`), so **completed iterations are skipped on resume** — no replay, no
special-casing beyond "start where the counter says." `maxLoopIterations` (default 10,000,
`ProcedureExecutionLimits.java:10`) is checked against the collection's resolved size before iterating
— note the collection is fully materialized into memory first, so the cap bounds iteration count, not
memory (a known INFO-severity finding, `R4-F2`, §11).

Proven by `KernelRunnerForEachDurabilityTest.crashMidLoopThenResumeOnFreshRunnerProcessesEachItemExactlyOnce`
(`NPDevKernel/kernel/src/test/java/com/npdev/kernel/KernelRunnerForEachDurabilityTest.java`) — same
crash-injection technique as the compensation test, resumed on a fresh runner with no shared state,
asserts every item ran exactly once in order.

**B15(A), lifted (Move 16 Phase B, 2026-08-03): a SEQUENTIAL `AWAIT_EVENT` nested in a `forEach` loop
body — at most one outstanding await at a time — is now durably supported.** `FlowValidation`
(`NPDevContract/dsl/src/main/java/com/npdev/dsl/v1/validation/FlowValidation.java`) now accepts a
loop body with exactly one reachable `await` step (`countAwaitSteps`) and rejects only
two-or-more — that broader shape was never exercised by this Move's own restart-proof
tests, so it stays rejected rather than accepted-but-unproven.

Move 9 A5 (2026-07-31) had investigated this boundary and correctly found a structural wall — but for
the GENERAL (parallel, N-iterations-waiting-at-once) case: `FlowInstance` hard-codes exactly one
`correlationId`, one `currentStepIndex`, one `waitingForEventName` per row, and `AwaitEventStep`'s wait
descriptor lives at one fixed state key (`_npdev.await`) in one shared mutable state map. That analysis
never asked the narrower question Move 16 answered: what does the SEQUENTIAL-only case need? Nothing
new in the schema — `state` is already a flexible JSON blob. Three mechanisms, entirely inside the
existing single-slot shape:

1. **Per-iteration correlation** (`FlowStateCodec.deriveForEachIterationCorrelationId`,
   defined in `FlowStateCodec`, used by `ForEachStep`): a deterministic, non-blank id —
   `executionId + "::forEach:" + awaitStepName + ":" + iterationIndex` — OVERWRITES the same
   `state.correlationId` slot before each iteration's body runs (restored on exit). Deliberately
   derived from `executionId` (globally unique per instance), not the flow's own business
   `correlationId` (which two different instances may deliberately share for cross-flow linking, and
   which would collide across instances running the same flow). `FlowInstance.correlationId()` itself
   is fixed for the instance's whole lifetime and never reflects this — `ResumeCoordinator`'s two
   correlation-matching call sites now prefer the live, round-tripped `state.correlationId` over that
   fixed row field, falling back to it for the ordinary, non-forEach case where nothing overrides it.
2. **A satisfaction marker** (`FlowStateCodec.FOR_EACH_AWAIT_SATISFIED_KEY_PREFIX`, checked/set in
   `AwaitEventStep`) **plus a mid-iteration checkpoint** pinned to the forEach step's own outer trace
   index (`ForEachStep`'s `loopBodyProgressRecorder`, installed only when the loop body actually
   contains an await) close the one real crash window: between "event consumed" and "outer iteration
   progress advanced." Without both, a crash there loses the marker, and re-entry would call
   `awaitEvent()` again only to find the satisfying event already marked processed by the (separate)
   idempotency store — parking the flow WAITING forever on an event that will never arrive again.
3. Two bugs surfaced and fixed by the restart-proof tests themselves, both unreachable before this
   Move (the validator rejected any nested await outright, so nothing ever exercised these paths):
   `ForEachStep`'s nested-failure handling used to unconditionally re-wrap ANY nested failure —
   including a legitimate `WAITING_EVENT` — as a generic terminal `FAILED`, discarding its own
   `awaitedEventName`/`awaitedCorrelationId`; and its `finally` block used to unconditionally wipe
   `progressKey`/`correlationId`/the marker even when returning early for a genuine wait, which would
   have restarted the whole collection from item 0 on every resume instead of the correct iteration.

Required, non-optional proof (per this Move's own hard-stop rule — "a loop that resumes the wrong
iteration is far worse than a validation error" still applies, just now satisfied rather than avoided):
`KernelRunnerAwaitInLoopRestartProofTest`
(`NPDevKernel/kernel/src/test/java/com/npdev/kernel/KernelRunnerAwaitInLoopRestartProofTest.java`),
modeled on `KernelRunnerForEachDurabilityTest`'s real-thread-freeze technique. Two scenarios: a forEach
over 3 items with brand-new `KernelRunner` instances (no in-memory state carried over) resuming across
each parked iteration, with the LAST item's own reply event delivered and already sitting in the store
BEFORE the currently-waiting (earlier) iteration's own reply arrives — proves the per-iteration
correlation id discriminates correctly, each iteration resuming exactly once, using its own event, in
order; and a thread frozen at the exact instant the mid-iteration checkpoint persists the satisfaction
marker (the event already durably consumed, the idempotency store already marking it processed, outer
progress not yet advanced) — a fresh runner resuming from that frozen point completes the iteration via
the marker rather than re-querying and getting stuck.

**B15(B), lifted (S6 Phase B, 2026-08-03): N loop iterations genuinely waiting AT THE SAME TIME —
not one at a time — is now durably supported, opt-in and narrowly scoped.** Move 9 A5's structural
analysis was right that B15(A)'s single `_npdev.await` slot (overwritten, not appended) does nothing
for N-in-flight on its own. What closed it: every N-slot descriptor and resolved payload lives in
`state` itself, namespaced per iteration (`_npdev.parallelAwait.<step>.<i>`,
`__parallelAwaitResolved.<step>.<i>`, `<awaitRef>.<i>`) — `state` already round-trips through
persistence in full on every checkpoint, so this needed **no new schema, no new adapter, and no
migration** (a `FlowInstance` row stays a single row; only its `state` blob grew new namespaced
keys). The genuinely new piece is `ParallelAwaitForEachStep`
(`NPDevKernel/kernel/.../ParallelAwaitForEachStep.java`), dispatched from `ForEachStep` when a
`forEach` step declares `"parallelAwait": true`: it attempts every not-yet-resolved iteration in one
pass, checkpointing immediately after each one resolves (closing the same "event already marked
processed" race B15(A)'s satisfaction marker closes, just once per resolved slot instead of once per
step), and the step itself only completes once every slot has resolved. `ResumeCoordinator` gained a
parallel-aware matching path (both the event-driven resume and the scheduled sweep) that checks an
incoming event against ALL outstanding per-iteration correlations, not just one.

**Originally scoped to a single-step loop body — exactly one `AWAIT_EVENT` step, nothing before or
after it** (S6): a step mutating a non-namespaced `state` key would silently clobber across
iterations attempted independently in one pass — a hazard sequential mode never hits, since only one
iteration is ever in flight there.

**Wave 3 (S8_DEFERRED_FIVE_PLAN.md, 2026-08-04, deferred item #3) lifted that scope-down**: the loop
body may now contain any number of other (non-`FOR_EACH`) steps before/after the one required await.
**I0 (the design decision, recorded in full in `FlowStateCodec`'s own javadoc on
`PARALLEL_LOOP_SCOPE_KEY_PREFIX`):** every iteration's writes are relocated into a namespaced shadow
(`__iterScope.<step>.<i>.<key>`) living in the SAME `state` blob the resume path already reads —
chosen over a new `flow_instance_wait`-style table (bought nothing new, per B1's original reasoning)
and over per-iteration copy-on-write maps (a durable-resume story exactly as hard as the problem being
solved). `ParallelLoopIterationScope` (`NPDevKernel/kernel/.../ParallelLoopIterationScope.java`)
implements it: `enter(i)` overlays iteration i's own previously-relocated progress onto the bare keys
its steps read/write; `exit(i)` diffs bare state against a ONE-TIME pre-loop baseline snapshot,
relocating anything that changed and resetting bare state back to baseline — closing the clobber
entirely, without requiring any change to the six previously-unscoped step classes (`ReturnStep`,
`ScheduleEventStep`, `EmitEventStep`, `CapabilityCallStep`, `CallProcedureStep`, `MapStep`), since the
relocation happens externally to all of them. **I2 (what survives the loop):** everything a
multi-step body writes is scoped-and-discarded once the step completes, EXCEPT the await's own
resolved payload, which keeps the existing single-step-body convention of folding into one ordered
list under the shared `awaitRef` — a multi-step body has no other key that unambiguously means "the
iteration's result" the way a one-await body's `awaitRef` does. **A `forEach` nested inside a
parallel `forEach` is still refused**, now with a named error (`FlowValidation`: "does not support a
nested forEach step") rather than falling out of the old single-step cap incidentally — composing two
independent per-iteration scoping schemes was never attempted. The one required await must be at the
loop body's TOP LEVEL, not nested inside a `branch` — `ParallelAwaitForEachStep`'s runtime scan only
looks at top-level steps, so `FlowValidation` deliberately does NOT reuse its recursive
`countAwaitSteps` for this specific check, to avoid accepting a shape the runtime would then reject.

Required, non-optional proof, same hard-stop rule as B15(A)/B15(B)'s own original lift:
`KernelRunnerParallelAwaitInLoopRestartProofTest`
(`NPDevKernel/kernel/src/test/java/com/npdev/kernel/KernelRunnerParallelAwaitInLoopRestartProofTest.java`,
extended, not duplicated). The S6-era two tests (N=3 iterations genuinely outstanding at once, events
delivered out of order across two full restarts; plus a thread frozen right after one slot resolves)
remain, now exercised through the SAME generic multi-step-capable code path as the single-await-body
case (no separate implementation to drift). Wave 3 added two more, proving the strictly harder
resume problem a multi-step body creates — iterations parked at DIFFERENT steps, not all at the same
one:
- `multiStepBodyRestartWithIterationsAtDifferentStepsDoesNotReprocessTheResolvedIteration` (vector
  6): kills a real process with iteration 0 fully done (past its pre-await capability call, its
  await, AND its post-await step), iteration 1 parked AT its own await, iteration 2 untouched during
  that pass. A brand-new `KernelRunner` resumes from the durable checkpoint: iteration 0's
  capability-call count (via a counting dispatcher) proves it does NOT re-run across the restart,
  iteration 1 resumes correctly at its own await, and iteration 2 gets one clean attempt.
- `multiStepBodyOutOfOrderDeliveryResumesEachIterationExactlyOnce` (vector 7): re-proves out-of-order
  delivery for the multi-step body specifically, rather than assuming it carries from the
  single-step case.

Evidence captured to `NPDev_General__OutsideRepo/wave3/w3-restart-proof.txt`.

Tracked as accepted boundaries B15(A) (closed, Move 16) / B15(B) (closed, S6, then widened Wave 3) in
`docs/ACCEPTED_BOUNDARIES.md`.

## 7. Scheduling — two mechanisms, same name, don't confuse them

**`SCHEDULE_EVENT` (a flow step, §3)** branches on the delay, as of R2.4:

- **`delaySeconds: 0`** — publishes immediately, calling the exact same `resumeWaitingExecutionsFor`
  an `EMIT_EVENT` step does, with zero special-casing in the `AWAIT_EVENT`/correlation machinery.
  This path is unchanged.
- **`delaySeconds > 0`** — hands the envelope to a `DeferredEventScheduler`, which writes a PENDING
  `npdev_scheduled_event` row, and returns. It publishes nothing, appends nothing to the event
  store, resumes no waiters, and adds nothing to `emittedEvents`. R2.3's `ScheduledEventDrainRunner`
  publishes it once `due_at` passes.

  **Not appending to the store is load-bearing, not an oversight:**
  `ResumeCoordinator.findAwaitedEvent` reads the STORE, so a stored-but-unpublished envelope would
  wake a waiter on the very next sweep and defeat the delay entirely.

  Before R2.4 this step published immediately and merely stamped `delaySeconds`/
  `scheduledForEpochMs` onto the envelope as metadata "for a consumer to honor" — i.e. the
  canonical demo's 24-hour reminder fired instantly. See `BREAKING.md` (2026-08-18).

  **Fixed 2026-08-20 (RUN-10):** the drain now publishes with the SAME correlation id AND tenant the
  event was scheduled under (`npdev_scheduled_event` gained a `tenant_id` column), so a deferred
  event correctly satisfies an `AWAIT_EVENT` declaring `"match": {"correlation": true}`. A delayed self-wake
  against a correlated await is safe to model.

**Flow-level cron scheduling (LNCH-12)** is a completely different, model-top-level feature: a
`flowSchedule` declaration with a `cron` expression and a `tenantScope`. Full doc:
`docs/reference/SCHEDULED_FLOWS.md`. Implementation: `NpdevCronSchedulerService`
(`NPDevRuntimeHost/runtimehost-core/src/main/java/com/finalexec/scheduler/`) registers one Spring `CronTrigger` per
`(flow, tenant)` pair; an empty `tenantScope` defaults to `["default"]`. A scheduled run goes through
`kernelRunner.execute(flowName, Map.of(), context)` — **the exact same entrypoint an HTTP-triggered
flow uses** — running as a real system principal (`ExecutionContext.system(tenantId)`, actor
`system:scheduler`, role `ADMIN`), through the same `PermissionEvaluator` a human request would hit;
this is not an authorization bypass. Missed windows are skipped, not caught up (Spring's `CronTrigger`
semantics, for free). Because the run goes through the same `execute → executeSteps` path, any
`AWAIT_EVENT`/`EMIT_EVENT`/`SCHEDULE_EVENT` steps inside a cron-triggered flow behave identically to
one triggered any other way.

## 8. Hooks and event-triggered flows — inject behavior without editing the flow

Two mechanisms for adding behavior without editing the flow it reacts to:

**Before/after step hooks** apply only to a flow that `specializes` a base flow
(`Flow.hooks`, schema `flowHook` `$defs`). A plain flow is forbidden from declaring `hooks` at all; a
specializing flow is forbidden from redefining `steps` — it must use `hooks` instead
(`ModelResolver`). `applyHooks` (`ModelResolver`) splices each hook's steps
immediately before or after its named `targetStep`, in the **base** flow's own step list, before
compilation ever sees the result. In practice: you never touch the base flow's file; a new
specializing flow adds only the incremental behavior. Worked examples: `NPDevSamples/dsl-conformance-max/Input/model.json` (a real flow `hooks` entry) and
`NPDevContract/dsl/src/test/resources/specialization/valid-specialization.json`
(`SubmitMedicalInvoice specializes SubmitInvoice`, a `before`/`return-base` hook emitting
`MedicalInvoiceCreated`).

**Event-triggered flows** replace the retired `orchestrationRules[]` (removed in DSL 3.0). A flow with
`trigger: {event: X, condition: ...}` runs whenever event `X` is published, with the
condition evaluated over `$event`; its steps do what a rule's actions used to (`createConcept`,
`capabilityCall`, `scheduleEvent`). The runtime is `FlowEventTriggerService` (see the trigger paragraph
above): it subscribes to the event bus once per trigger flow and runs the flow through the same
`KernelRunner` step engine as any other flow, with a per-event exactly-once claim. Worked example:
`NPDevSamples/canonical-demo/Input/model.json`'s flow `CompleteAppointmentFlow` — triggered on
`AppointmentCompleted`, conditioned on `$event.status`, creating an `InsuranceClaim` and calling
`notification.send`.

**Lifecycle rule profiles** are a third, distinct "config the model, not the code" mechanism —
`ConceptRuleProfile` (`ALWAYS`, `INTERACTIVE`, `HEADLESS`, `QUERY`, `BEFORE_COMMIT`, `AFTER_COMMIT`) —
but they gate *when a concept's own write-semantics rules apply* (interactive UI action vs. headless
procedure vs. commit phase vs. read), independent of any flow. Worked example:
`NPDevSamples/medium-expense-approval/Input/model.json:150-173`.

The generated DSL reference (`scripts/docs/generate_dsl_reference.py`, written to the Build root and no longer
committed under `docs/`) is the schema-level companion to this section.

## 9. Operations

**Where instances live:** `npdev_flow_instance` is the sole system of record for every in-flight or
terminal execution; `npdev_correlation_owner` is the adjacent ownership table (§4).

**Inspecting and recovering a `STUCK` instance (R2.2).** `ExecutionSummaryStore.listStuckSummaries`
(implemented by both `JdbcFlowInstanceStore` and `InProcFlowInstanceStore`) is now wired to
`GET /api/executions/stuck`, and `POST /api/executions/{id}/unstick` recovers one (§2). Both live on
`ExecutionMonitorController.java`, which also flags `STUCK` as `NEEDS_ATTENTION` on
`GET /api/executions/active` / `.../history`. The `npdev-cli`'s `printTrace`/`resumeExecution`
subcommands remain for direct single-instance inspection or a forced retry.

**Retry, cancel and the per-tenant attention list (PROC-7).** `POST /api/executions/{id}/retry` and
`POST /api/executions/{id}/cancel` (§2) are SUPERUSER-gated like `unstick`, answer `200` with
`outcome` `RETRIED` / `CANCELLED`, `404` `NOT_FOUND`, and `409` for `NOT_RETRYABLE`,
`NOT_RETRYABLE_COMPENSATED` or `NOT_CANCELLABLE`; each writes an `ADMIN_RETRY_EXECUTION` /
`ADMIN_CANCEL_EXECUTION` audit record. Because the Super User key is issued under tenant
`__system__`, the tenant-scoped `/active`, `/history` and `/stuck` show it nothing — so
`GET /api/executions/attention?tenant=<id>` (SUPERUSER, explicit tenant) lists that tenant's `FAILED`
plus `STUCK` executions. The generated **Executions** page
(`/npdev-business-ui/ops/executions.html`, listed under Administration for the SUPERUSER role) drives all of it:
tenant box, a table, and Retry / Cancel / Unstick buttons per row.

**Flow analytics (FLOW-1): where the time goes.** `GET /api/executions/analytics?flow=&from=&to=&tenant=`
(any caller allowed to read traces; `from`/`to` bound the execution START, epoch millis or ISO-8601)
returns counts by outcome (`OK` / `FAILED` / `WAITING`), median and p95 duration per flow and per
step, the time spent waiting (`humanWait`), and `bottlenecks[]` ranked by median step time **including
waits**. It is computed in Java over the viewer's own tenant-scoped, redacted traces: no new table, no
new SQL. A viewer sees their own tenant; naming another tenant with `tenant=` is **SUPERUSER only** and
is `403` for everyone else (it never silently falls back to the caller's own tenant). Definitions: a
step's *service time* is `endedAt - startedAt`; its *wait* is `info.waitedMs`; *elapsed* is the sum;
median is the middle sample (mean of the two middles when even), p95 is nearest-rank
`sorted[ceil(0.95 n) - 1]`. A step the flow is still parked on is a live `waiting` count, never a duration
sample. The **Analytics** tab of the Executions page draws the per-flow step diagram (counts per step,
the slowest step outlined) and the ranking.

*Why the trace now carries waits:* the kernel builds a fresh step list for every segment of an
execution (first run, resume after a wait, operator retry), and the trace stores used to overwrite by
execution id, so a resumed flow kept only its last segment and its start time was the resume time.
Both stores (`JdbcTraceStore`, and the in-memory `InProcExecutionTracer`, the default) now **merge on
save** (`FlowTraceMerge`): steps before the resume point are kept, the parked step is replaced (not
duplicated) by the step that completed it with `waitStartedAtEpochMs` / `waitedMs` recorded, an
operator retry replaces the failed step and counts `stepAttempts`, and the trace starts at the
FIRST segment. A trace's `meta.tags` carry `startStepIndex`, `resumed` and `segments`. To see it with
real numbers, boot a sample and run `python scripts/quality/flow_analytics_proof.py seed ...`, then
`verify` (compares every endpoint number to a recomputation from raw `/api/v1/traces`) and `tenancy`
(cross-tenant probe).

**Two things to know before you reach for these:**

- **They need DIFFERENT credentials today, which is a wart, not a design.** `unstick` is
  SUPERUSER-gated on purpose — in an `auth.mode=none` app the generated `RuntimeContextService`
  grants ADMIN to every anonymous caller, so ADMIN would be no gate at all. But the `stuck` LISTING
  goes through `canReadFailures`, which a SUPERUSER-only principal fails. So an operator currently
  lists with an ADMIN key and un-sticks with the Super User key. Verified live: `POST .../unstick`
  with an ADMIN key returns **403**. (`GET /api/executions/attention?tenant=` is the SUPERUSER-only
  listing that closes this for the Executions page.)
- **Since R2.1, reaching `STUCK` at all means a resume kept THROWING.** A merely-quiet wait no
  longer counts toward the cap (§2), so a stuck instance is always a real, repeating failure — fix
  the cause before un-sticking, or it will simply exhaust the cap again.

**What actually triggers a resume attempt**, in order of how often each fires:

1. **Any event publish**, from anywhere — an external event, an `EMIT_EVENT` step, or a
   **zero-delay** `SCHEDULE_EVENT` step — synchronously tries to wake matching waiters in the same
   call. A `SCHEDULE_EVENT` with `delaySeconds > 0` does NOT (R2.4, §7): it publishes nothing now,
   so it triggers no resume until the drain publishes it at `due_at`.
2. **The recurring poller** — `ResumeSchedulerRunner`, `@Scheduled` every 2s by default
   (`npdev.scheduler.tick-millis` / `npdev.resume.pollMs`), calling `resumeAllWaitingExecutions`.
   **`ScheduledEventDrainRunner`** (R2.3) runs on the same cadence and is what publishes a due
   deferred event, making it an indirect fifth trigger.
3. **Boot** — `ResumeBootstrapRunner`, once, on `ApplicationReadyEvent` (§4).
4. **A generated action endpoint** — an authenticated caller submitting the awaited event's payload
   through a generated REST action is itself a resume trigger (`UntrustedExtensionEmitter`-generated code
   publishes the event, then calls `resumeExecution` if the target instance is `WAITING_EVENT`).

**Two instances polling the same database never double-resume the same waiting instance (R8c/RUN-2).**
`resumeAllWaitingExecutions` claims before it resumes: `FlowInstanceStore.claimWaitingEligibleToResume`
atomically marks each batch it returns (`claimed_by`/`claimed_until` on `npdev_flow_instance`, a 30s
lease by default) via `SELECT ... FOR UPDATE SKIP LOCKED` (`SqlDialect.selectForUpdateSkipLocked`,
`StorageCapability.SKIP_LOCKED_READS`), so a second poller racing the same eligible set gets a disjoint
batch instead of re-selecting rows the first poller already committed to. A claimant that crashes
mid-resume does not strand its batch — the lease expires and the row becomes claimable again. The
plain (non-claiming) read path, `findWaitingEligibleToResume`, still exists and is what
`claimWaitingEligibleToResume`'s default `FlowInstanceStore` implementation falls back to for any
adapter that has not opted in; only `JdbcFlowInstanceStore` claims for real today.

**A documented authorization gap, already dispositioned:** resume authorization is tenant-scoped, and
— after `REG-45`'s disposition — also actor-scoped (the owner chose "require the originating actor").
Identity survives suspension (REG-56): event-driven and scheduler-triggered resumes run as
`ExecutionContext.resuming(tenantId, actorId)` — the flow's own tenant and actor, role ADMIN, tagged
`trigger=resume` — while the HTTP resume path runs as the resuming caller's own context.
See §11 for the review that found this.

## 10. Honest limits

- No per-nested-step compensation — only whole `branch`/`forEach` units (§5).
- `AWAIT_EVENT` nested inside a `forEach` loop body works either sequentially, one outstanding await
  at a time (B15(A), default), or in parallel, N iterations genuinely outstanding at once
  (B15(B), opt-in via `parallelAwait: true`) — the parallel mode's loop body may contain any number
  of other steps before/after the one required await (Wave 3), but that await must be at the TOP
  LEVEL (not nested inside a `branch`), a nested `forEach` is still refused, and two or more reachable
  awaits in the same loop body remain rejected in either mode — not silently broken (§6, accepted
  boundaries B15(A)/B15(B), both closed).
- `forEach` materializes its whole collection into memory before iterating; `maxLoopIterations` bounds
  iteration count, not memory (§6, `R4-F2`, INFO).
- `NPDevSamples/dsl-conformance-max/Input/model.json` exercises `forEach`, `onFailure` compensation and flow
  `hooks` (parse/compile-time coverage, not a runnable demo — §3, §5, §8); the runtime proof is in the kernel tests.
- ~~`STUCK` has no coded "un-stick" operation; `listStuckSummaries` exists at the store layer with
  no wired REST endpoint~~ — **closed by R2.2**: both are now wired (§2, §9). What remains is a
  smaller wart: listing and un-sticking need different credentials (ADMIN and SUPERUSER
  respectively), because the listing goes through `canReadFailures` while the un-stick is
  deliberately SUPERUSER-gated (§9).
- Resume authorization did not originally consider the originating actor (only the tenant) — found and
  dispositioned as `REG-45` (§11).
- A flow bound to a Java class (`untrustedExtensionEntrypoint`) has ONE route: `POST /generated/procedures/{flow}`, behind the required role of its manifest entry. `POST /api/flows/{flow}/execute` (and `/api/v1/flows/{flow}/execute`) answers 404 for it, because that route would run the flow's placeholder steps (the schema needs one) behind the `flow.execute` permission and report them as the flow's answer (REG-387). What the other ways to start a flow (a `callFlow` step, an event or schedule trigger, a UI action) do with a class-bound flow has not been measured. `NPDevSamples/flow-class-write-proof` pins both routes with a booted probe.
- A flow's trusted-source Java class (`untrustedExtensionEntrypoint`) runs only in a sandboxed worker process, in every profile (there is no in-process mode; the retired `npdev.runtime.flow-code.isolation=off` refuses to boot). The class changes data only through the host's `saveMany` callback (capped in calls and records per run), judged against the roles the kernel recorded for the caller, and a failure after a save is reported PERMANENT and not retried. The flow declares the concepts the class may write in its metadata, `"affectedConcepts": "Label,Note"` (comma separated); a save of any other concept is refused by the host (`FLOW_CTX_CONCEPT_NOT_ALLOWED`) before the concept gateway is asked (`npdev.runtime.flow-code.concept-allowlist`, default `enforce`). See `docs/reference/PLUGIN_SANDBOX.md`.

## 11. Evidence

`REG16_FLOW_ORCHESTRATION_ADVERSARIAL_REVIEW.md` (Round 4, 2026-07-25) is the adversarial review of
exactly the surface this document describes: `KernelRunner`'s suspend/resume path, the generated
`KernelFacade`'s execution/resume endpoints, `DefaultExecutionAuthorizationPolicy`, and loop-step
bounding. Its headline question — *can a resumed flow run under a different actor's or tenant's
context than the one that suspended it?* — resolved in the safe direction: identity doesn't survive
suspension at all, so no confused-deputy attack is constructible. Verdict: **no CRITICAL, no HIGH**;
one MEDIUM (`R4-F1`, filed as `REG-45` — resume authorization was tenant-scoped but not
actor-scoped; disposed by requiring the originating actor, §9) and three INFO (`R4-F2` `forEach`
memory materialization, §6; `R4-F3` a benign lookup-miss skip; `R4-F4` an unreachable `KernelFacade`
null-policy fallback).

This review is filed alongside five sibling `REG16_*` adversarial reviews (kernel execution, tenant
auth, row-level authz, export/PDF, codegen output), dated reviews that are kept outside the repository
(git history has `REG16_FLOW_ORCHESTRATION_ADVERSARIAL_REVIEW.md`).

---

*See also: `docs/architecture/FLOW_TRANSACTION_CONTRACT.md` (compensation, full spec) ·
`docs/reference/SCHEDULED_FLOWS.md` (cron scheduling, full spec) · `docs/ACCEPTED_BOUNDARIES.md` (B15(A)/B15(B), sequential-vs-parallel await-in-loop) · `FlowEngine.java`'s own javadoc
(T1.16) for the port/implementation split.*
