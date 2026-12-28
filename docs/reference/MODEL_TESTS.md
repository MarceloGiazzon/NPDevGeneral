# Model tests

A **model test** is a small JSON file beside the model that says: with these rows, when this person runs this
flow, this must happen. It runs against the model alone, in seconds: no generated app, no database, no login.
Write one for each rule that matters, once for the allowed case and once for the refused case.

Each test is one file, `acceptance/<name>.scenario.json`, next to `model.json`.

```json
{
  "name": "A clerk cannot approve an expense",
  "given": [{ "concept": "Expense", "rows": [{ "id": "e1", "title": "Taxi", "amount": 40, "status": "OPEN" }] }],
  "when": { "flow": "ApproveExpense", "input": { "id": "e1" }, "roles": ["Clerk"] },
  "then": [
    { "path": "$.failureMessage", "equals": "PROCEDURE_STEP_FAILED: Concept Gateway denied row-level write access for concept Expense" },
    { "path": "$.concepts.Expense[0].status", "equals": "OPEN" }
  ]
}
```

Run them all:

```bash
npdev acceptance run --in-process --model model.json --scenarios acceptance
```

An AI tool connected through MCP runs the same files with `npdev_test_model`. A complete model with four tests is in
`NPDevMcp/tests/fixtures/model-tests`.

## The parts

| Key | Meaning |
|---|---|
| `given[]` | Rows to start from: `concept` and `rows`. They are put in place directly, so no rule is checked on them. Leave it out for an empty start. |
| `when.flow`, `when.input` | The flow to run and what it receives. |
| `when.roles` | The roles of the person who runs it. Always write it: the default is `["ADMIN"]`. |
| `when.tenant` | The tenant, when it matters. Default `default`. |
| `stubs` | The canned answer of a capability, by `"<capability>.<operation>"`. Without one, a call fails; a test never reaches a real service. |
| `then[]` | What must be true: a `path` and one of `equals`, `allEqual`, `count`, `lessThan`, `greaterThan`. |
| `approved` | `true` once the owner agrees that the test says what the application must do. Only approved tests decide the verdict of `npdev acceptance run`; the others run and are listed. |

Paths a test can read:

| Path | Holds |
|---|---|
| `$.ok` | `true` when the flow finished |
| `$.status` | `OK`, `INVARIANT_FAILED`, `CAPABILITY_FAILED`, `FAILED`, `EVENT_PERSIST_FAILED` or `WAITING_EVENT` |
| `$.failureMessage` | the text of the refusal; `equals` compares the whole text |
| `$.result` | what the flow returned |
| `$.concepts.<Concept>[0].<field>`, `$.concepts.<Concept>[*]` | the stored rows afterwards, as the test's own roles may read them |

## Two traps

- **A refusal test must say why.** `$.ok` equal to `false` alone also passes when the flow name is misspelled.
  Check `$.failureMessage`, or `$.status` when it is `INVARIANT_FAILED`.
- **A role that cannot read a concept sees no rows**, so `count: 0` proves nothing for it.

## What is checked here, and what needs a running app

A step that changes a row by `id` and `set` (`updateConcept`) runs completely: field limits, invariants and unique
values, lifecycle (transition, guard, `requiredPayload`), access rules, and the new row is there to check. A
procedure's save is judged the same way.

A step that saves a whole object (`createConcept`, or `updateConcept` with `input`) is checked for required fields
(on create), invariants, unique values, access rules and (on update) the lifecycle, as a REST create or update is, and
the row is then handed to
`persistence.save`, which this mode does not have. Add `"stubs": { "persistence.save": {} }` and check the result, not
the stored rows. A broken invariant ends the flow with `$.status` `INVARIANT_FAILED` and `$.failureMessage`
`Invariant check failed at step: <step name>`. The example model also names its invariant in an `invariantCheck` step
before the save, which gives the refusal a step name of its own.

An `emitEvent` step fails in this mode (`$.status` is `EVENT_PERSIST_FAILED`), because there is no event store. An
`awaitEvent` step ends the test with `WAITING_EVENT`. Test what comes after either of them on a running application.

A save with no flow (a form, or the REST API) needs the running application. Write the same kind of file with a
request instead of a flow, start the application, and run
`npdev acceptance run --base-url http://localhost:8080 --app-dir <generated application> --scenarios acceptance`.
`--app-dir` supplies the credential: the key in the application's `secrets/api-key.env`, or, when it has accounts
(`auth.mode` = `jwt`), a sign-in with its `secrets/FIRST_ADMIN.txt`. If that password was changed, set
`NPDEV_APP_USERNAME` and `NPDEV_APP_PASSWORD`. `--api-key <key>` still works for an API-key application.

```json
{
  "name": "The expense form refuses 250 without a receipt",
  "when": {
    "method": "POST",
    "path": "/api/concepts/expenses",
    "body": { "title": "Hotel", "amount": 250, "status": "OPEN" }
  },
  "then": [
    { "path": "$status", "equals": 422 },
    { "path": "$.invariant", "equals": "ReceiptAbove100" }
  ]
}
```

Here `$status` is the HTTP status, every other path reads the response body, `given[]` takes a REST `path` instead of
a `concept`, and the request is sent with the application's own key. Each run mode skips the files of the other.
