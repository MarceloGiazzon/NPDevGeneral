# NPDev Concepts Deep Dive — the twelve nouns, explained in detail

> **Companion to** [`NPDEV_USER_MANUAL.md`](NPDEV_USER_MANUAL.md). That manual introduced the
> building blocks at a glance. This document goes one level deeper into each — what it's *for*,
> exactly what you're allowed to write, and a real example pulled from an app that has
> actually been generated and run in this workspace. Read the manual first if you haven't;
> this document assumes you already know the three-folder layout and the build/run commands.

## The twelve nouns

Everything in a `model.json` is one of twelve nouns. The sections below walk through the ones you
meet first; the full fate of every top-level key lives in `scripts/policy/concept-map.json`
(decision: [ADR-0013](adr/ADR-0013-twelve-nouns.md)).

| Layer | Noun | It is |
| --- | --- | --- |
| Data | **Concept** | A kind of record the app stores: fields, lifecycle, invariants. |
| Data | **Query** | A named, permission-aware read over one concept. |
| Behaviour | **Flow** | Something the app *does*: steps started by a trigger. |
| Behaviour | **Event** | A named fact that happened; flows emit it, flows react to it. |
| Behaviour | **Function** | A pure, typed computation callable from any expression. *(`functions[]`: the body reads only its parameters and is inlined at compile time, so it costs nothing at runtime; a pack's functions are called as `pack::name`.)* |
| Integration | **Capability** | A door to the outside world: outbound operations or inbound webhooks. |
| Identity | **Role** | A kind of user, and what it may do. |
| Presentation | **Experience** | What one or more roles see: home, navigation, device. *(`experiences[]`: a signed-in user lands in the first experience whose `for` contains one of their roles; an entry with an `admin` block configures the back-office menu.)* |
| Presentation | **Screen** | One page of an experience, of a closed archetype. *(Today `screens[]`; a hand-written page is a `kind: custom` screen with a `panel` block; a reusable picker is a `screens[]` entry of kind `picker`, a printable document one of kind `document`.)* |
| Composition | **Pack** | A versioned library of the nouns above, installed from elsewhere. |
| Composition | **Module** | A boundary inside one project. *(`modules[]`.)* |
| Configuration | **Property** | A runtime setting resolved through scopes, changeable without regenerating. |

**Which one do I use?** Ask in order and stop at the first yes: does the app *store* it
(Concept; only a read, Query)? *do* something or react (Flow; a fact others react to, Event; a pure
calculation, Function)? reach *outside* (Capability)? say *who may* (Role)? decide *what a user sees*
(Screen inside an Experience)? is it a *setting* (Property)? is it *someone else's library* (Pack) or a
*boundary of your own* (Module)? If nothing fits, it is a field, a step or an expression of one of
these — never a thirteenth block.

Not every key you can still write today has its own section below: a few keys are being merged into Flow, Screen and Concept (`autoPanels` is already a `screens[]` entry's `admin` block, and `panels` a `kind: custom` screen's `panel` block). The sections that follow
describe the DSL as it is now and say where a block is on its way out.

---

## 1. Concept — the shape of a "thing" your app stores

### What it is

A Concept is a category of record — the NPDev word for what a database calls a *table* and
what code calls a *class*. `User`, `Invoice`, `Product`, `Note` are all concepts. Every
concept is stored, gets a REST CRUD API automatically, and (unless you turn it off) gets a
web page automatically too.

### Anatomy

```jsonc
{
  "name": "Product",                  // REQUIRED. Its name — also the table name.
  "specializes": "BaseEntity",        // optional — inherit fields from another concept
  "fields": [ /* at least 1, REQUIRED */ ],
  "invariants": [ /* optional validation rules */ ],
  "events": [ /* optional, concept-scoped events */ ],
  "lifecycle": { /* optional state machine, see below */ },
  "ui": { "label": "Product" }        // optional — how it's labeled in the web UI
}
```

A **field** is the smallest unit — one column:

```jsonc
{
  "name": "unitPrice",                // REQUIRED
  "type": "long",                     // REQUIRED — see the type list below
  "id": false,                        // true marks this field as the primary key
  "required": true,                   // boolean, or an array of field names for conditional requirement
  "unique": true,                     // no two rows may share this value
  "minLength": 1, "maxLength": 200,   // string length bounds
  "default": "…",                     // a fixed default value
  "defaultExpression": "…",           // a computed default (an expression string)
  "derivedExpression": "…",           // always recomputed from other fields, never stored by the user
  "ui": { "label": "Unit price" }
}
```

**Field types you can use:**
`string`, `uuid`, `int`, `integer`, `long`, `boolean`, `date`, `datetime`, `enum`,
`reference` (→ see §7), `object` (→ needs `properties`), `array` (→ needs `items`), `decimal`, `file`.

- `type: "enum"` needs `enumValues: ["A", "B", ...]`.
- `type: "object"` needs a nested `properties` block — a mini-concept embedded in a field
  (e.g. an `emergencyContact` field with its own `name`/`phone` sub-fields).
- `type: "array"` needs `items: { "type": "object" | "enum", ... }` — a repeatable list on one record. The schema accepts only
  `object` and `enum` item types; `items: { "type": "string" }` fails validation.

**Invariants** are the rules a record must satisfy before it can be saved. Two shapes:

```jsonc
{ "name": "PositiveUnitPrice", "type": "expression", "expr": "unitPrice > 0" }
{ "name": "EmailUnique", "type": "unique", "fields": ["email"] }
```

An expression invariant is a small boolean formula over the concept's own fields. A
`unique`-type invariant enforces that no two records share the listed field's value.

**Lifecycle** (optional) turns a field into a state machine — e.g. an `Invoice.status` that
can only move `DRAFT → ISSUED → PAID`, never backwards:

```jsonc
"lifecycle": {
  "statusField": "status",
  "states": [
    { "value": "DRAFT", "label": "Draft", "initial": true },
    { "value": "ISSUED", "label": "Issued" },
    { "value": "PAID", "label": "Paid", "terminal": true }
  ],
  "transitions": [
    { "from": "DRAFT", "to": "ISSUED" },
    { "from": "ISSUED", "to": "PAID" }
  ]
}
```

### Real example (from `simple-user-registry-inmemory`)

```json
{
  "name": "User",
  "ui": { "label": "User" },
  "fields": [
    { "name": "id", "type": "uuid", "id": true, "required": true },
    { "name": "name", "type": "string", "required": true, "ui": { "label": "Name" } },
    { "name": "email", "type": "string", "required": true, "ui": { "label": "Email" } },
    { "name": "active", "type": "boolean", "required": true, "ui": { "label": "Active" } }
  ],
  "invariants": [
    { "name": "EmailRequired", "expr": "email != null && email != ''" },
    { "name": "NameRequired", "expr": "name != null && name != ''" },
    { "name": "EmailUnique", "type": "unique", "fields": ["email"] }
  ]
}
```

### Gotchas

- Every JSON object in NPDev is validated strictly (`additionalProperties: false`) — a typo'd
  field name fails generation, it doesn't get silently ignored.
- Exactly one field should be marked `"id": true` (or you get the default synthetic `id`
  behavior most samples use — a plain `uuid` field named `id`).

---

## 2. Flow — an action your app can perform, callable from outside

### What it is

A Flow is a named sequence of steps that runs when someone calls
`POST /api/flows/<FlowName>/execute` (with header `X-Api-Key: <your key>`). It's the "verb"
layer on top of your concepts — "create a user", "issue an invoice", "submit a ticket". Every
flow is public API automatically; there's no extra wiring to expose it.

### Anatomy

```jsonc
{
  "name": "IssueInvoice",                        // REQUIRED
  "concept": "Invoice",                          // optional — the concept this flow is "about"
  "input": { "concept": "Invoice", "mode": "update" }, // optional — shapes the expected request body
  "steps": [ /* REQUIRED, at least 1 (unless specializes+hooks) */ ]
}
```

**Step types** — each step does one thing, and steps run top to bottom:

| Step `type` | What it does |
| --- | --- |
| `invariantCheck` | Checks the invariants you name; stops the flow with an error if any fail. |
| `capabilityCall` (`capability`+`operation`) | Calls a capability operation — save something, send a notification, run custom logic. |
| `createConcept` / `updateConcept` | Persists a concept record, applying its access rules as the person running the flow. A flow cannot call the `persistence` capability itself. |
| `emitEvent` | Broadcasts an event with data taken `from` a variable. |
| `scheduleEvent` | Same as `emitEvent`, but delayed (`delaySeconds`). |
| `branch` | Conditional: `condition`, then `then: [...]`, optional `else: [...]`. |
| `awaitEvent` | Pauses the flow until a matching event arrives — see §5/§6. Add `task` and the wait becomes a **human task** in the assignee's inbox (`GET /api/tasks`), with a form and named outcomes. |
| `map` | Copies a value from one flow-state variable to another. |
| `forEach` | Bounded iteration over a collection (`collection`, `itemKey`, `steps`, `maxLoopIterations`); `parallelAwait: true` lets every iteration wait on its own event at once. |
| `generatedAction` | Invokes a specific generated action by name. |
| `set` | Writes a value (a literal or a `$ref`, in `value`) to a flow-state variable (`output`). |
| `readConcept` / `listConcepts` | Reads one record by `id`, or lists the concept's records, into `output`. |
| `runQuery` | Runs a declared query (`query`, bind parameters in `params`) and binds its rows to `output`. |
| `deleteConcept` | Deletes the record named by `id`. |
| `callFlow` | Synchronously starts another flow (`flow`, `input`, `output`). A flow with `expose: internal` can only be started this way. |
| `return` | Ends the flow, producing `value` as the result. |

A flow also takes `expose` (`api`, the default, `ui` or `internal`: only `api` flows get a public `POST /api/flows/<Name>/execute`; the others answer 404) and `runAs` (`caller` or `system`: every step runs as the tenant's system principal, the caller kept for audit).

Any step can also carry `onFailure: [...]`: compensation steps that run in reverse order if a
later step fails for good (a saga, not a distributed transaction — see `docs/FLOWS.md` §5).

Steps pass data to each other through simple named variables, conventionally prefixed with
`$`: `$input` is always the incoming request body; a step can write `output: "$saved"` and a
later step can read `"$saved"`.

### Real example (from `simple-user-registry-inmemory`)

```json
{
  "name": "CreateUser",
  "input": { "concept": "User", "mode": "create" },
  "steps": [
    { "name": "validate-user", "type": "invariantCheck", "scope": "User",
      "invariants": ["EmailRequired", "NameRequired", "EmailUnique"] },
    { "name": "save-user", "type": "createConcept", "scope": "User", "input": "$input", "output": "$saved" },
    { "name": "emit-user-created", "type": "emitEvent", "event": "UserCreated", "from": "$saved" },
    { "name": "return-user", "type": "return", "value": "$saved" }
  ]
}
```

Read top to bottom: *validate the incoming data → save it → announce that it happened → hand
the saved record back to whoever called the flow.*

### Gotchas

- The response body wraps your `return` value inside `.output` — expect
  `{ "output": { "id": "...", "name": "...", ... } }`, not the bare record.
- Every call needs the `X-Api-Key` header (an app with accounts takes `Authorization: Bearer <token>`
  from `POST /api/auth/login` instead). Its value is generated per app at first launch and
  printed once to the console (also saved to `secrets\api-key.env` inside the generated app) --
  `config.json`'s `trialDefaults.apiKey` is only a pre-generation placeholder, not a working
  credential once the app has actually been launched.

**Going deeper:** `awaitEvent` above is the entry point to a full durable workflow engine — a flow
paused on it survives a JVM restart and resumes exactly where it left off, with event correlation,
compensation on failure, and resumable loops. See `docs/FLOWS.md` for the complete mechanics.

---

## 3. Capability — a verb your app needs but doesn't implement itself

### What it is

A Capability is an abstract operation your flows can call without caring how it's actually
done — "save this", "send a notification", "score this ticket". NPDev ships several
capabilities for free (you just *bind* them to a ready-made implementation); when the
built-in ones aren't enough, you can plug in your **own** implementation written in plain
Java, called a **custom capability**.

### Anatomy

Declaring a capability's *interface* (what operations it offers):

```jsonc
{ "name": "persistence", "type": "PersistenceCapability", "operations": ["save", "findById", "unique"] }
```

Wiring it to a real implementation (an **adapter**):

```jsonc
{ "name": "persistence", "type": "PersistenceCapability", "adapter": "repository", "operations": ["save"] }
```

The three everyday adapters below are generated for you (persistence, the event bus, notifications), so
you only write `adapter` on a capability whose implementation is not one of them.

**Common built-in adapters** you'll see in real apps: `repository` (persistence to the
app's own database), `inproc` (an in-process event bus for `eventBus`), `notification-inproc`
(an in-process notification sink).

**Custom capability** — when you need logic no built-in adapter provides:

```jsonc
"capabilities": [
  { "name": "triageAssistant", "type": "TriageAssistantCapability",
    "adapter": "plugin:java-source", "operations": ["score"] }
]
```

The `plugin:java-source` adapter means: *"the implementation is a small Java class I'm
supplying myself."* You put it under
`definition\capabilities\<name>\src\main\java\...\<Name>.java`, plus a
`capability.plugin.json` descriptor telling the generator which class/method to call:

```json
{
  "capability": "triageAssistant",
  "capabilityType": "TriageAssistantCapability",
  "adapterId": "plugin:java-source",
  "implementation": {
    "kind": "javaSource",
    "sourceRoot": "capabilities/triageAssistant/src/main/java",
    "mainClass": "com.claude.capabilities.triage.TriageAssistantCapability",
    "factory": { "kind": "defaultConstructor" }
  },
  "operationBindings": [
    { "operation": "score", "method": "score",
      "input": { "mode": "firstArgument", "expectedType": "java.util.Map" },
      "output": { "mode": "returnValue", "expectedType": "java.util.Map" } }
  ]
}
```

And the Java itself (this is the *entire* file — no framework boilerplate, no annotations):

```java
package com.claude.capabilities.triage;

import java.util.LinkedHashMap;
import java.util.Map;

public final class TriageAssistantCapability {
    public Map<String, Object> score(Map<String, Object> ticket) {
        String subject = String.valueOf(ticket.get("subject"));
        int urgency = subject.toLowerCase().contains("down") ? 80 : 20;
        String recommendedPriority = urgency >= 70 ? "High" : "Normal";

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("triageScore", urgency);
        result.put("recommendedPriority", recommendedPriority);
        return result;
    }
}
```

Your flow then calls it exactly like any built-in capability:

```json
{ "name": "score-ticket", "type": "capabilityCall", "capability": "triageAssistant", "operation": "score",
  "args": ["$input"], "output": "$triage" }
```

### Gotchas

- The generator compiles your Java straight into the generated application — if it doesn't
  compile, the whole app build fails. Keep custom capabilities small; third-party libraries are possible through `config.json`'s `build.dependencies[]` / `build.repositories[]`, which a `plugin:java-source` capability picks up.
- A capability is an *interface*; the adapter is the *implementation*. You can swap adapters
  (e.g., move `persistence` from an in-memory adapter to a Postgres-backed one) without
  touching your flows, because flows only ever call the capability by name.

---

## 4. Panel — a hand-designed screen in the web UI

### What it is

A Panel is a screen you design yourself: which query feeds it, how it's laid out, which
fields show, and which buttons do what. **You usually don't need panels at all** — every
concept gets a working generic table+form page for free (see the manual, Level 2). Reach for
a Panel only when you want something that doesn't look like a generic grid: a dashboard, a
queue with specific columns, a console mixing several data sources.

A panel is still a *declared* screen: NPDev draws it. When no declaration fits (a drawing
board, a map, a storefront, a page with your own design), write a **hand-made page**
instead: a `web/*.html` file beside the model that runs inside the app's shell, or publicly
with no sign-in, and calls the same API. See `docs/reference/HAND_MADE_PAGES.md`.

### Anatomy

```jsonc
{
  "name": "InvoiceConsolePanel",             // REQUIRED
  "route": "/invoices/console",              // REQUIRED — the URL path for this screen
  "title": "Invoice console",
  "dataSources": [                           // named queries this panel pulls data from
    { "name": "pendingInvoices", "query": "PendingInvoices" }
  ],
  "layout": { "type": "table", "fields": ["invoiceNumber", "status", "totalAmount"] },
  "fieldBindings": [                         // maps a displayed column to a data-source field
    { "field": "invoiceNumber", "source": "pendingInvoices.invoiceNumber" }
  ],
  "actions": [                                // buttons on the panel
    { "name": "IssueInvoice", "binding": "flow", "flow": "IssueInvoice", "label": "Issue invoice" }
  ]
}
```

`layout.type` is `table` (the default rendering), `grid`, `console` or `dashboard`. The last
two render declared `widgets[]` instead of the data sources directly: `tile` (one aggregate
number), `chart` (bar, line or donut per `groupBy` value), `table`, `actions` and `history`
(see `NPDevSamples/f6-showcase`). Any layout can also carry `slots`, which mount your own
component `above`, `below` or instead of (`replace`) the generated body. With `grid`, each row of a
dataSource becomes a card (`layout.fields`, or the
declared `fieldBindings`, one line per field; an image file field as a thumbnail), in the
business UI and in a workbench's selection list (set `selection: { "layout": "grid" }` on the
aggregate's auto panel, since that list panel is generated). A dataSource with editable bindings or
row-scoped actions keeps the table, since that is where those controls live. With `table`,
`layout.fields` picks its columns. An action's
`binding` says what happens on click: `flow` (call a Flow), `procedure` (call a flow that has no
public endpoint of its own — see §8), `conceptQuery` (re-run a query), or `conceptMutation` (a direct create/update/delete).

### Real example (from `invoice-bonds-demo`) — two panels, two different action bindings

```json
{
  "name": "UserAdminPanel",
  "route": "/users/admin",
  "title": "User administration",
  "dataSources": [ { "name": "activeUsers", "query": "ActiveUsers" } ],
  "layout": { "type": "table", "fields": ["email", "displayName", "status"] },
  "fieldBindings": [
    { "field": "email", "source": "activeUsers.email" },
    { "field": "displayName", "source": "activeUsers.displayName" },
    { "field": "status", "source": "activeUsers.status" }
  ],
  "actions": [
    { "name": "RegisterUser", "binding": "procedure", "procedure": "RegisterUserProcedure", "label": "Register user" }
  ]
}
```

Note the button uses `binding: procedure`, which runs a flow declared `expose: ui` —
`RegisterUserProcedure` is transactional server-side logic that isn't meant to be its own
public REST endpoint (see §8). The sibling `InvoiceConsolePanel` above binds its button to a
public **flow** (`binding: flow`) instead, because `IssueInvoice` *is* meant to be
independently callable over REST too.

### Gotchas

- A panel's `route` must be unique across the app.
- Panels are additive: authoring one doesn't remove the automatic generic page for that
  concept — you end up with both, at different URLs.

---

## 5. Event — an announcement your app broadcasts

### What it is

An Event is a fact that something happened, broadcast for anyone interested to react to.
Nobody "calls" an event the way you call a flow — a flow **emits** it, and zero or more
**event-triggered flows** (§6) or paused **flows** (`awaitEvent`, §2) may be listening.

### Anatomy

```jsonc
{ "name": "InvoiceIssued", "payload": ["id", "invoiceNumber"] }
```

`payload` lists which fields travel with the event — either bare names (copied from whatever
record emitted it) or full field definitions (`{ "name": "id", "type": "uuid" }`) when you
want to be explicit about type.

A flow step broadcasts one with:

```jsonc
{ "name": "announce", "type": "emitEvent", "event": "InvoiceIssued", "from": "$issued" }
```

### Real examples

- `UserCreated` (`simple-user-registry-inmemory`) — fired right after a user is saved; nothing
  currently listens to it in that sample, but it's there for a future event-triggered flow or for
  auditing/trace purposes (every event is recorded).
- `InvoiceIssued` (`invoice-bonds-demo`) — fired by the `IssueInvoice` flow, and consumed by
  the `NotifyOnInvoiceIssued` event-triggered flow (§6).
- `TicketResolved` (`Claude` Support Desk) — fired independently, hours after a ticket was
  submitted, and it's what wakes up the `SubmitTicket` flow's `awaitEvent` step (§2; nested in
  the `escalation-gate` branch, so only High-priority tickets park there), matched by
  `match: { "correlation": true }` so the *right* paused flow instance resumes.

### Gotchas

- Declaring an event that nothing ever emits, or emitting one nothing ever listens to, is
  perfectly valid — it's just inert. NPDev doesn't require a matching listener to exist.
- Events are the *only* mechanism for one flow to trigger behavior in another part of the app
  without calling it directly — that indirection is the whole point (§6 explains why).

---

## 6. Event-triggered flow — automation with no explicit caller

### What it is

An event-triggered flow says: *"whenever event X happens, automatically do Y."* Nobody has to
remember to trigger it — it's not called, it *reacts*. This is how you model "and then also
notify someone" or "and then also create a follow-up record" without cluttering the original
flow with unrelated concerns.

It is an ordinary Flow (§2) whose `trigger` names an event instead of waiting for a caller. A
flow with the default `api` trigger is something a *client* decides to call; a flow with an
event trigger is something the *platform* decides to run, because a condition (an event) became
true. The event's payload arrives as the flow's `$input`.

### Anatomy

```jsonc
{
  "name": "NotifyOnInvoiceIssued",
  "expose": "internal",                         // nobody calls it over REST
  "runAs": "system",                            // runs as the platform, not as a user
  "trigger": {
    "event": "InvoiceIssued",                   // REQUIRED: the event that starts the flow
    "condition": "$event.invoiceNumber != \"\""   // optional: expression over $event; the flow runs only when true
  },
  "steps": [ ... ]                              // run in order, like any flow
}
```

The `steps` do what a reaction needs, with the same step types as any flow:
- `createConcept` — make a new record of some concept, populated from the event's payload
  (`$input`), usually shaped first by a `map` step.
- `capabilityCall` — call a capability operation in reaction to the event.
- `scheduleEvent` — chain into emitting a further (possibly delayed) event.

A `trigger` can also be a `schedule` (a cron) or a `webhook`; the default is `"api"`.

### Real example (from `invoice-bonds-demo`)

```json
{
  "name": "NotifyOnInvoiceIssued",
  "expose": "internal",
  "runAs": "system",
  "trigger": { "event": "InvoiceIssued" },
  "steps": [
    {
      "name": "build-notification",
      "type": "map",
      "select": { "invoiceId": "$input.id", "message": "$input.invoiceNumber" },
      "output": "row"
    },
    {
      "name": "create-notification",
      "type": "createConcept",
      "scope": "InvoiceNotification",
      "input": "$row",
      "output": "created"
    }
  ]
}
```

The `IssueInvoice` flow (§2) only knows how to mark an invoice issued and emit `InvoiceIssued`
— it has **no idea** a notification record gets created afterwards. That's deliberate: the
flow's job stays small and focused, and the "and also notify" behavior lives entirely in this
one flow. Delete that flow, and `IssueInvoice` keeps working exactly the same, just without the
side effect.

### Gotchas

- One event can have any number of event-triggered flows reacting to it — they all fire.
- Because reactions are implicit, it's worth keeping event-triggered flow names very
  descriptive (`NotifyOnInvoiceIssued`, not `Rule1`) — they're the only place this behavior is
  documented.

---

## 7. Reference / bond — a pointer from one concept to another

### What it is

A Reference (NPDev calls the underlying design a **bond**) is a link from a field on one
concept to another concept's record — the same idea as a foreign key in a traditional
database, but declared once in your `model.json` and enforced everywhere: in the database
schema (a real `FOREIGN KEY` constraint), in validation, and in what happens when the
referenced record is deleted.

### Anatomy

```jsonc
{
  "name": "userId",
  "type": "reference",
  "required": true,
  "reference": {
    "target": "User",          // REQUIRED — which concept this points at
    "via": "id",                // optional, default "id" — which field on the target it points at
    "onDelete": "restrict"       // restrict (default) | cascade | nullify
  }
}
```

**`onDelete` behavior, in plain terms:**

| `onDelete` | What happens when the target record is deleted |
| --- | --- |
| `restrict` (default) | The delete is **blocked** while any record still points at it — the safe default. |
| `cascade` | The pointing record is **deleted too**, automatically. |
| `nullify` | The pointing field is **cleared** (set to nothing), the pointing record survives. |

Most of the time you point at the target's own `id`. Sometimes you want to point at a
different unique field instead — a **natural key**. For that, the *target* concept marks that
field as an anchor:

```jsonc
{ "name": "sku", "type": "string", "unique": true, "connectable": "anchor" }
```

...and the pointing field says `via: "sku"` instead of the default `via: "id"`.

### Real example (from `invoice-bonds-demo`) — four references, three different shapes

```json
{
  "name": "Product",
  "fields": [
    { "name": "id", "type": "uuid", "id": true, "required": true },
    { "name": "sku", "type": "string", "required": true, "unique": true, "connectable": "anchor" }
  ]
},
{
  "name": "Invoice",
  "fields": [
    { "name": "userId", "type": "reference", "required": true,
      "reference": { "target": "User", "onDelete": "restrict" } },
    { "name": "approvedByUserId", "type": "reference", "required": false,
      "reference": { "target": "User", "onDelete": "nullify" } }
  ]
},
{
  "name": "InvoiceItem",
  "fields": [
    { "name": "invoiceId", "type": "reference", "required": true,
      "reference": { "target": "Invoice", "onDelete": "cascade" } },
    { "name": "productSku", "type": "reference", "required": true,
      "reference": { "target": "Product", "via": "sku", "onDelete": "restrict" } }
  ]
}
```

Reading each one:
- `Invoice.userId → User` (default `via: id`, `restrict`): you cannot delete a `User` while
  any `Invoice` still points at them.
- `Invoice.approvedByUserId → User` (`nullify`): if the approving user is deleted, the
  invoice survives — its "approved by" field is simply cleared.
- `InvoiceItem.invoiceId → Invoice` (`cascade`): deleting an invoice deletes its line items
  too — they can't meaningfully exist without their parent.
- `InvoiceItem.productSku → Product` **via the `sku` natural key**, not `Product.id` — because
  `Product.sku` was marked `connectable: anchor`.

### Gotchas

- The target concept's anchor field must be `unique: true` (plus `connectable: anchor` if
  it's not the plain `id`) — a reference can't point at a field that might repeat.
- A natural-key anchor is unique **per tenant**, like every other unique field: two tenants may
  each have a product with SKU `ABC`. The database enforces it with a `(tenant_id, sku)` unique
  constraint, and the referencing row's foreign key is `(tenant_id, productSku)`, so a row can
  never point at another tenant's product.
- A `multiple` (many-to-many) reference must go via the target's `id`, not a natural-key anchor:
  the junction table that holds the pairs has no tenant column to complete the key.
- `nullify` is rejected if the referencing field is itself `required` — you can't promise
  "always points at something" and "gets cleared on delete" at the same time.
- References are same-model only in the current version — you can't point at a concept
  defined in a different app.

---

## 8. Procedure — a flow that is not its own public endpoint

### What it is

There is no separate procedure block any more: the model has no `procedures[]` array, because a
procedure was always a script of steps, like a Flow. What used to be a procedure is now a **flow
whose `expose` is `ui` or `internal`** (2026-11-16, `BREAKING.md`):

- `expose: ui` — a screen runs it (a panel or workbench action, a data source, an `onRowLoad`, an
  aggregate hook). It gets **no** public `POST /api/flows/<Name>/execute`; that route answers 404.
- `expose: internal` — another flow starts it with a `callFlow` step (or its own event, schedule or
  webhook trigger does). It is not reachable from a screen or from outside.
- `expose: api` (the default) — the flow is also a public REST endpoint (§2).

Reach for a non-public flow instead of a public one when the logic is a supporting operation for a
screen — "read this list for the admin page", "save this record through the full governed path" —
rather than a standalone action you want other systems to call directly over REST. A screen still
names the flow in a key called `procedure` (an action's `binding: "procedure"` plus `procedure:
"<flow name>"`); the name is the flow of that name.

### Anatomy

A flow with `expose` set is an ordinary flow (§2): the same `steps` and the same step types, the same
durable execution (an instance and a checkpoint per step) and the same permission check (the caller
needs `flow.execute`). Only the front door differs.

```jsonc
{
  "name": "OneFlowUiOnly",
  "expose": "ui",            // "internal", or leave it out for a public flow
  "input": { "concept": "ShelfLayout", "mode": "query" },
  "steps": [ /* REQUIRED, at least 1 */ ]
}
```

The steps that move data are the flow's own: `readConcept`, `listConcepts`, `runQuery`,
`createConcept`/`updateConcept`, `set`, `deleteConcept`, `callFlow` and `return`, next to
`capabilityCall`, `emitEvent`, `branch`, `map` and `forEach`. A screen that calls a flow waits for its
answer, so a flow that parks on an `awaitEvent` is reported to the screen as `FLOW_WAITING`.

There is no per-flow audit knob: every concept create, update, delete and restore reached through the
governed path (`createConcept`/`updateConcept`/`deleteConcept` steps included) is logged
automatically, with a before/after field diff, no matter what the flow declares.

### Real example (from `dsl-conformance-max`) — a read flow, an internal helper and the call between them

A **read-oriented** flow, loading one record through the governed path:

```json
{
  "name": "OneFlowReadLayout",
  "input": { "concept": "ShelfLayout", "mode": "query" },
  "steps": [
    { "name": "read", "type": "readConcept", "id": "$input.layoutId", "output": "$layout" },
    { "name": "return-layout", "type": "return", "value": "$layout" }
  ]
}
```

Add `"expose": "ui"` and only a screen can run it. An **internal** helper, and the flow that calls it:

```json
{
  "name": "OneFlowInternalHelper",
  "expose": "internal",
  "input": { "concept": "ShelfLayout", "mode": "query" },
  "steps": [
    { "name": "answer", "type": "set", "value": "'helper-says-hi'", "output": "$answer" },
    { "name": "return-answer", "type": "return", "value": "$answer" }
  ]
},
{
  "name": "OneFlowCallsHelper",
  "input": { "concept": "ShelfLayout", "mode": "query" },
  "steps": [
    { "name": "call-helper", "type": "callFlow", "flow": "OneFlowInternalHelper",
      "input": "$input", "output": "$helped" },
    { "name": "return-helped", "type": "return", "value": "$helped" }
  ]
}
```

`callFlow` starts the helper as a separate execution (its own instance, trace and permission check),
binds the helper's output to `$helped`, and fails the calling step if the helper does not finish.

### Gotchas

- An `expose: ui` or `expose: internal` flow has no REST route of its own — if you need something
  callable directly by an external client, leave `expose` out.
- A `callFlow` output that is a concept record reaches flow state as the map
  `{conceptName, id, tenantId, data, rowVersion}`: its fields sit under `data` (`$helped.data.status`).
- `callFlow` nests at most 16 deep, so a flow that calls itself fails with a named error.

---

## 9. Pack, module, `$ref` — three ways to split a model, and which to reach for

These three all take content out of one `model.json` and put it somewhere else, and until now
nothing said how they differ. They are not interchangeable:

| | `packs[]` | `modules[]` | a `$ref` entry |
|---|---|---|---|
| What it is | a distributable **Library** | an in-project **Module** | a file split |
| Namespaced | yes (`pack::X`, or an `as` alias) | yes (`module::X`) | no — flat merge |
| Versioned | semver + `npdev.lock` | no | no |
| Can live elsewhere | yes (`git+https`, `oci`) | no | no |
| Boundary enforcement | `requires` / `provides` | `imports[]`, acyclic, **compile error** | none |
| Physical DB isolation | no | `physicallyIsolate` | no |

**If you are organising ONE project, you want `modules[]`.** It is the module mechanism, and
the reason is the `imports[]` column: a module may only reference another module it has
declared, the import graph must be acyclic, and a violation is a compile error rather than a
convention. That is what makes a boundary a boundary. `physicallyIsolate` additionally gives a
module's tables module-qualified, mangled names (`::` becomes `_`) in the same database; it does not create a separate physical database.

**If you are shipping something for OTHER projects to install, you want `packs[]`.** A pack is
versioned, resolvable from a remote coordinate, and declares what it `requires` and `provides`.

**A `{"$ref": "file.json"}` entry in any array is not a boundary at all** — it is a file split. Its
content is spliced flat into the model with no namespace and no rules about who may reference
what. Reach for it when one `model.json` has simply become inconvenient to scroll, not when you
want separation.

A pack or module contributes its members under a qualifier, and references *inside* the
contribution are rewritten to match: a pack-contributed panel naming `Label` gets
`labeling::Label`, because that is what the concept is called once composed.

## How the pieces fit together

```
Concept     — the data (a table + its fields + its rules)        Query — a named read over it
   │
   ├── Reference/bond  — links one Concept's field to another
   │
Flow         — an action: steps started by an api call, a screen, an event, a schedule or a webhook
   │
   ├── Capability (capabilityCall step) — a door to the outside the flow delegates to
   │
   └── Event (emitEvent step) — a fact the flow announces, with no idea who's listening
             │
             └── Flow (event trigger) — reacts to the event (`trigger.event`)

Role         — who may read/write which Concept and run which Flow
Experience   — what a Role sees: home + navigation (the back-office menu: the `admin` experience)
   └── Screen — one page (today: panel); its buttons call a Flow (public, or `expose: ui`)
Property     — a setting any of the above can read, changed without regenerating
Pack / Module — how you split and reuse all of the above (a Module is today's context)
Hand-made page — web/*.html beside the model, for any screen no declaration fits
```

Everything above is authored the same way: JSON inside `model.json`, validated strictly.
`npdev dev --model <model.json>` regenerates and runs it on every save (many changes go live
with no restart). AppGen apps use the `Build-AppGenApp.ps1` → `_ops\Build-FinalApp.ps1` →
`_ops\Start-App.ps1` sequence from the manual. Nothing here requires touching the NPDev
engine itself.
