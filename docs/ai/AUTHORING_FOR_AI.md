# NPDev authoring contract (for an AI author)

Terse rules for a valid NPDev `model.json`. After drafting, run `npdev validate model <path>` (or
the `npdev_validate` MCP tool) and fix every `error`; each diagnostic has `path` and `suggestedFix`.
`npdev normalize desire-paths <path> --output <path>` rewrites commonly guessed non-canonical
shapes first and reports each fix -- read the report; it is a list of mistakes.

## Ask before you write

The user has an intent, not a schema. In their vocabulary, settle these eight first:
1. What things are tracked? → concepts  2. What is known about each? → fields
3. How do they connect (one or many)? → references  4. Who uses it, who sees what? → roles
5. What happens automatically (notify, approve, call out)? → flows, events
6. Stages (draft → done)? → lifecycle  7. What must never happen? → invariants
8. Hundreds or millions of records? → H2 vs Postgres

**Start smallest:** the smallest model that runs; add only on request. Every speculative
concept is one the user must understand to reject.

## The minimal model (CRUD is automatic)

A model of only `concepts` + `fields` is a complete app: every concept gets REST
(`/api/concepts/<table>`: list/get/create/update/delete), UI list/detail/forms, and server-side
checks of `required`, `unique`, `min`/`max`/`maxLength`, enum, reference, `lifecycle` and
`invariants`. **Do not write:**
- create/update/delete flows or `invariantCheck` steps that only save a record;
- a `persistence` capability, or a `persistence`/`eventBus` adapter (derived: a flow with
  `createConcept`/`updateConcept` gets `persistence` bound to `repository` on its own, an app
  with events or flows gets the in-process event bus, a `NotificationCapability` gets `notification-inproc`);
- an invariant restating a field flag (`x != null && x != ''` → `required`; one-field unique →
  `unique: true`; `x >= 0` → `"min": 0`). Invariants are for cross-field rules;
- `ui.label` equal to the humanized name (`dueDate` → "Due Date"). `missing_*_label` warnings
  are cosmetic.

The app also has these, never model them: Undo and a Trash with Restore for a concept with
`"softDelete": true`; a Users screen for the administrator (JWT sign-in with the identity pack); a
camera button on phones for a `file` field that takes only images (`file.contentTypes`, or none
declared and a name with photo/picture/foto).

Write a flow only for work beyond saving: notify, call out, branch, wait for an event. To notify,
use the built-in step `{"type":"notify","to":"$saved.email","message":"New request"}` -- no
capability needed (`to` and `message` are a literal or a `$ref`). Declare a capability only for
what a flow calls beyond that (e.g. `webhook` with `"adapter": "webhook-inproc"`). To publish an
event on save without a flow:
`concepts[].events: [{"name":"XCreated","mode":"create"}]`.

## Non-negotiables

1. **Every object is closed (`additionalProperties: false`)** except the free-form `metadata` maps on
   panels and flows. An invented key fails generation; it is not ignored.
2. **Every concept has exactly one `"id": true` field, and you do NOT write it:** the platform adds
   `{"name":"id","type":"uuid","id":true,"required":true}` as the first field. Declare an id field only to use
   something else as the key (e.g. a `code` string with `"id": true`); a concept that `specializes` another
   inherits the parent's.
3. **`reference.target` names a concept in the composed model** (own or from a pack/fragment).
4. **Root uses `concepts`, not `entities`** (rejected legacy shape).
5. Required root fields: `version`, `namespace`, non-empty `concepts` (your own, or the ones the imported `packs` bring: an app made only of `packs[]` is valid). `dslVersion` is optional (omit it, or write `"3.0.0"`; any other value is an error).

## Renaming: `renamedFrom` is mandatory

NPDev cannot infer a rename: a new name on an app that has already run is a dropped column plus a
new one, which NPDev refuses as destructive. **User says "rename X to Y" → always declare it:**
`{ "name": "mobile", "renamedFrom": "phone", "type": "string" }` (fields and concepts; not needed
for a never-run model). Removing a field or concept is also destructive; never remove one because
it "looks unused" -- ask.

## What a business app must do by itself

Check every line that fits the request: only storing what people type is not enough.

- **Selling lowers the stock.** Never a stock number typed by hand: `received` (sum of entries) and `sold` (sum of sale lines) are `rollups`, `inStock` is `"derivedExpression":"received - sold"`, and the invariant `inStock >= 0` refuses a sale above the stock. See the shop example.
- **Two fields compared** ("running low"): a query cannot; filter on a boolean `derivedExpression`.
- **The price comes by itself:** `"defaultExpression":"parentField('product','price')"` on the line.
- **"Mine":** a record about a person who signs in has a `login` field (their user name). A record they own: `"defaultExpression":"$user.id"` plus `access`. A list of theirs: `"where":"worker.login == $user.id"`.
- **Approval:** the person who asks may write only while it waits (`"write":"$user.roles.contains('Manager') || owner == $user.id && status == 'Pending'"`), and the transition has a `guard`.
- **From and to:** an invariant `endDate >= startDate`.
- **A list nobody can open is not delivered:** every query the person asked for is a screen in an experience.
- What you leave out goes in `couldNotExpress`, in plain words.

## Which block do I use?

NPDev has twelve nouns. Ask the questions in order and stop at the first yes:

1. Does the app **store** it (a kind of record)? -> **Concept**. Only a read over it? -> **Query**.
2. Does the app **do** something, or react to something? -> **Flow** (steps, started by api / ui / event / schedule / webhook). A fact other flows react to -> **Event**. A pure calculation reused in expressions -> **Function** (`functions[]`).
3. Does it reach **outside** the app (HTTP API, payment, mail, your own code)? -> **Capability**.
4. Does it say **who may** do what? -> **Role**.
5. Does it decide **what a user sees**? -> **Screen** (one page: list, detail, form, board, ...) inside an **Experience** (one role's home and navigation). Today: `screens[]`; a hand-written page is a `kind: "custom"` screen with a `panel` block (route, dataSources, layout, actions); an `experiences[]` entry with an `admin` block configures the generated back office; a reusable picker (kind `picker`, named by `picker.selectorRef`) and a printable document (kind `document`: `aggregate`/`bands`/`logo`, or `report: true` with `printColumns`; PDF and CSV at `/api/documents/<name>/render.pdf|csv`) are already screens.
6. Is it a **setting** changed without regenerating? -> **Property**.
7. Is it **someone else's** library to reuse? -> **Pack**. A boundary inside your own project? -> **Module** (`modules[]`).

Never invent a thirteenth block: if none fits, you are describing a field, a step or an expression of one of these.

| Block | Root key | One-line |
| --- | --- | --- |
| Concept | `concepts[]` | A stored record type: `name`, `fields[]`, optional `invariants`, `lifecycle`, `events`, `ui`. |
| Field | `concepts[].fields[]` | One column: `name`, `type`, `required`, `unique`, `id`, `min`/`max`/`maxLength`, `enumValues`, `reference`. A field with no `type` takes it from its NAME: `name`/`*Name` is string(50), `*Dt` a date, `*Dtt` a datetime (`birthDt`, `clientName`); add your own `"fieldConventions":[{"match":"*Amt","defaults":{"type":"decimal","precision":12,"scale":2}}]`. A calculated column is the field's `derivedExpression` (string, e.g. `"quantity * unitPrice"`); `computed` is NOT a field key (it belongs to queries, as `{name, expression}` output columns). |
| Role | `roles[]` | `concepts: {"X": ["read","create","update","delete"]}`; `grants` only for platform permissions. |
| Flow | `flows[]` | A non-CRUD action (`POST /api/flows/<Name>/execute`) made of `steps[]`. |
| Capability | `capabilities[]` (+ its `adapter`) | A verb a flow calls (notification, webhook, http...), bound to an adapter. |
| Event | `events[]` (or nested in a concept) | A broadcast fact; emitted by a flow step or a lifecycle transition. |
| Event-triggered flow | `flows[]` with `trigger` | "when event X → do Y": a flow whose `trigger` is `{"event":"X"}` (optional `condition`) runs by itself whenever X is published, as the person whose action published X; add `"runAs":"system"` when it must read or write what that person may not. |
| Function | `functions[]` | A named pure computation: `{"name":"surgeFactor","params":[{"name":"zone","type":"decimal"}],"returns":"decimal","body":"round(min(zone * 3, 3), 2)"}`, then call `surgeFactor(x)` in any expression (a pack's: `pack::name`). The body reads only its parameters. |
| Query / Panel | `queries[]` / a `kind: "custom"` entry of `screens[]` with a `panel` block | A named filtered list; a hand-designed screen. A query with no required parameter already appears as a ready list on its concept's screen. Server logic for a panel button is a flow (`"expose":"ui"`). |

## Totals, reports and reactions

Exact shapes (verified); copy them, do not invent keys.

- **Calculated value on a row:** a field with `derivedExpression`, e.g.
  `{"name":"lineTotal","type":"decimal","derivedExpression":"quantity * unitPrice"}` (`+ - * /`,
  field names, `concat`, `coalesce`). Never an invariant: that only refuses writes, so the client would have to send the total.
- **Stored total over child rows** (on the parent concept, which also declares the numeric field):
  `"rollups":[{"field":"totalDonated","from":"Donation","via":"donor","fn":"sum","of":"amount"}]`.
  `via` = the child's reference field to this concept; `fn: count` takes no `of`.
- **List or report:** `"queries":[{"name":"LowStock","concept":"Product","where":"isLow == true","orderBy":["inStock"]}]`,
  grouped: `{"name":"BySeller","concept":"Sale","groupBy":["seller"],"aggregates":[{"name":"total","fn":"sum","field":"amount"}]}`.
  `where` and `orderBy[]` entries are plain strings. A `groupBy[]` entry is a field name string OR, for a
  date/datetime field, `{"field":"createdAt","bucket":"month"}` (`bucket` required: day|week|month|quarter|year).
- **Status change through a flow** (only if the flow does more than the REST update; `updateConcept` takes the
  same `scope`/`input`/`output` as `createConcept`; the caller sends `{"id":...,"status":"CLOSED"}`):
  `"flows":[{"name":"CloseTicket","concept":"Ticket","input":{"concept":"Ticket","mode":"update"},"steps":[{"type":"updateConcept","scope":"Ticket","input":"$input","output":"$saved"},{"type":"return","value":"$saved"}]}]`.
  A step needs only its `type`: leave `name` out (the platform numbers the steps itself); give a step a `name` only when a hook's `targetStep` must point at it.
  A simple step may be ONE STRING instead of an object (same meaning, far fewer tokens): `"return $saved"`, `"set riderId = $me.id"`, `"read Ride $input.id as ride"`, `"create Ride from $rideIn as created"`, `"call MeasureTrip with $created as m"`, `"emit RideDone from $saved"`, `"cap geo.closest($ask) as best"`. Anything with more keys (`policy`, `errorTarget`, `match`, `set` maps, `branch`, `awaitEvent`) stays an object; the two mix freely in one `steps[]`, also inside `then`/`else`/`steps` bodies.
  Flow `steps[].type` vocabulary: invariantCheck|capabilityCall|generatedAction|emitEvent|
  scheduleEvent|return|branch|awaitEvent|createConcept|updateConcept|map|forEach|set|readConcept|listConcepts|runQuery|deleteConcept|callFlow|notify (full enum in the value reference).
- **Lifecycle** (on the concept): `"lifecycle":{"statusField":"status","states":[{"value":"OPEN","initial":true},{"value":"CLOSED","terminal":true}],
  "transitions":[{"from":"OPEN","to":"CLOSED","event":"TicketClosed"}]}` (`from`/`to` are single states; `initial`/`terminal` live on the state, `event` on the transition).
- **Reaction to a status change:** the lifecycle transition names an `event`, `events[]` declares it with a
  `payload`, and a flow with an event trigger creates a record from it (the event payload arrives as `$input`):
  `"flows":[{"name":"LogReturn","expose":"internal","runAs":"system","trigger":{"event":"LoanReturned"},"steps":[{"type":"map","select":{"loan":"$input.id"},"output":"row"},{"type":"createConcept","scope":"ReturnLog","input":"$row","output":"created"}]}]`.

## Rules: who, when, at most one

`roles[]` only says which operations a role has on a concept. Anything finer (verified shapes):

- **Who may change a status, or when:** `guard` on the transition (there is no `roles` key):
  `{"from":"OPEN","to":"APPROVED","guard":"$user.roles.contains('Manager')"}`, or on the row: `"total <= 5000"`.
  It is checked on a CHANGE of status only. A create a user types (form, REST) starts in the initial state: it
  may name that state or none. `ADMIN`, seeds, imports, flows and procedures may create in any declared state.
- **Child rows frozen after submission:** on the child concept
  `"access":{"write":"parentField('request','status') == 'Draft'"}` (add, change and delete are refused).
- **Read the referenced record** with `parentField('<reference field>','<field of its target>')` (one hop):
  only a nurse may be assigned `"expr":"assigneeId == null || parentField('assigneeId','jobRole') == 'nurse'"`;
  a visit type needing a pharmacist
  `"expr":"parentField('visitTypeId','needsPharmacist') == false || pharmacistId != null"`; see only the items of
  your own orders `"access":{"read":"parentField('orderId','ownerUsername') == $user.id"}`. Also a
  `defaultExpression` (copies the value at create, only if the writer may read that record); never a `derivedExpression`, guard or field rule. A missing
  record refuses, so allow an optional reference with `ref == null ||`. Invariants run when this row is written,
  not when the referenced record changes.
- **At most one OPEN row** (a tool already out; a cancelled booking frees its slot): there is no conditional
  `unique`, so add a key that is equal on open rows only:
  `{"name":"openKey","type":"string","derivedExpression":"coalesce(closedAt, 'open')"}` with
  `{"type":"unique","fields":["tool","openKey"]}`; `closedAt` is set when the row closes.
- **An invariant sees only the row being saved:** no `$user` (say who with a `guard` or `access.write`), no
  `count()` (count or total child rows in `rollups[]` and write the rule on that field: a child that would
  break it is refused). The validator refuses an unknown function or field in a rule.
- **No double booking** (the one rule that also reads other rows):
  `"expr":"!conflicts(roomId, startsAt, minutes, id)"` refuses a row whose room is taken at that time. A list
  covers several columns holding the same kind of thing: `!conflicts([nurseId, pharmacistId], startsAt, minutes,
  id)` = one person is never in two overlapping rows, in either column. Field names, unquoted; the start is a
  datetime, the duration whole minutes, the last one the row's own id; an empty column is skipped. Different
  kinds (a person and a room): one invariant each.
- **To try a role** on a local app: `secrets/api-key.env` holds
  `NPDEV_AUTH_API_KEYS=k1=dev:ana:Manager;k2=dev:bob:Employee` (key=tenant:user:ROLE); restart, send `X-Api-Key`.
  An app with accounts (`auth.mode` `jwt`, the starters) has no key: invite a person with that role on its Users screen.

## Use a published pack

**Packs: reuse a published concept set instead of inventing it.** Add to `packs[]` (no other keys
than `from`, optional `as`); concepts of the pack are named `<as or id>::<Concept>`, e.g.
`"reference":{"target":"identity::User"}`. Import only a pack from the "Pack catalog" list in this
brief (when it has one), copying its `from` coordinate exactly: never invent a pack, a version or a
coordinate. NPDev downloads and locks the pack when it checks your answer (on the command line the
person runs `npdev pack update --model <path>`); you only write the entry. Role-based packs name
roles your app must bind to its own: if unsure, ask instead of guessing. With no catalog list, or
no pack that fits, model the concepts yourself (your own `User`, `Customer`...).
No pack exists for payments or ride-hailing: model those yourself. Distances and "nearest" are built in (see `geo`).

## Reuse and extend: back office, screens, file splits, your own code, outside APIs

**A flow that saves needs nothing declared.** A `createConcept`/`updateConcept` step gets the
`persistence` capability and its `repository` binding derived, with the operations the flows
use. Declare them yourself only to bind a different adapter; an explicit declaration wins.

**Back office (optional).** The back office is an `experiences[]` entry with an `admin` block (the entry is not a role experience, at most one): omit it unless you want a grouped menu, your own dashboards or your own wording (without it the generated back office lists the concepts, shows the built-in guide pages and speaks the platform's English). When present: `{"name":"admin","admin":{"defaultRoute":"<Concept>","navigation":[{"label":"..","target":"<Concept>","group":".."}],"pages":[<guide pages>],"locale":"pt-BR","strings":{"action.save":"Gravar"}}}`; it needs no role. `strings` overrides platform text by id (a closed list, see the schema); an id you leave out keeps the English default. A pack declares only `pages` in its own admin entry.

**Screens for each role (optional).** `experiences[]` says who lands where and `screens[]` says what they see, e.g.
`"experiences":[{"name":"driver","for":["Driver"],"home":"offers","navigation":[{"screen":"offers","label":"Offers"}]}],
"screens":[{"name":"offers","kind":"list","concept":"RideOffer","columns":["status"],"actions":[{"label":"Accept","flow":"AcceptOffer","input":{"id":"$row.id"}}]}]`.
`for` names roles from `roles[]`; a user lands in the first experience that names one of their roles, any other role keeps the back office.
`kind` is list, detail, form, status, inbox, board, map or dashboard; every button starts a flow with `"expose":"ui"` (or `api`), never anything else.
Experience extras: `title`, `device` (`mobile` = bottom tab bar, max 5 entries, installable; `web`; `both`), `theme` (`"dark"`), `backOffice:true` (also link the generated back office), navigation `icon` and `badge` (an expression such as `count('Ride', status == 'NEW')`).
Screen extras: `title`, `query` + `params` (a named query instead of `concept`; `"params":{"account":"$user.id"}` fills the query's `$params.account`), `where`/`orderBy`/`pick:"first"`/`empty:{"text":".."}`, `live:true` (refresh when rows change), `countdown` (inbox rows that expire), `visibleWhen` (expression; false hides the screen), `widgets:[{"kind":"tile|chart|table|map|list","title":"..","value":"count(..)","screen":"<screen>","groupBy":"status","chart":"bar|line|donut","span":2}]` on a dashboard, board `groupBy` (an enum field) with a button `style:"move"` + `moveTo`, button `confirm`/`visibleWhen`/`then`.
Your own page (`kind:"custom"`): `"component":"<name>"` mounts `web/regions/<name>.js`, which calls `window.npdev.regions.register("<name>",{mount(el,api)})`; the api is `{screen,user,get(url),refresh()}`.
Maps: `"map":{"lat":"pickupLat","lng":"pickupLng","label":"..","center":"me","tiles":"<property>","pickPoints":[{"name":"pickup","label":"..","lat":"pickupLat","lng":"pickupLng"}]}` (`pickPoints` on a form: the user taps the map to fill the two fields each point names).
**Aggregate (a concept's `composition`).** A concept that owns child records declares `"composition":{"collections":[{"name":"lines","concept":"OrderLine","childField":"orderId"}],"invariants":[],"balances":[],"onValidate":"<flow>","onCommit":"<flow>"}` on the ROOT concept: the root and its collections are read and saved WHOLE in one transaction (`/api/v1/runtime/aggregate/<Concept>`). Its back-office workbench is a screen `{"name":"..","kind":"workbench","concept":"<Concept>","admin":{..}}`; a document screen (with its `concept`) names it with `"aggregate":"<Concept>"` (the concept's own name). There is no top-level `aggregates` or `autoPanels` key.

Picker (`kind:"picker"`): `multiSelect`, `filters` (searchable fields), `returnMapping` (`{returnedName:field}`). Document (`kind:"document"`): `pageSize`, `marginMm`, `metadata`, `aggregate` + `bands`, `logo`, or `report:true` with `printColumns`, `groupBy`, `subtotals`, `grandTotal`.

**Platform state is not app data.** A concept marked `"system":true` (the identity pack's credentials and sessions) gets no REST route, menu, export or agent tool; a concept of yours that holds a password hash is refused.

**Split a big model.** An entry of ANY array may be a `$ref`: `"concepts":[{"$ref":"concepts/billing.json"}]`
(relative `.json` path, no `..`). If the file is a JSON object holding an array of that same name
(`{"concepts":[...]}`) the whole array is spliced in at that place; otherwise the file is one entry.
Deliver each as its own file. **In a chat reply that must be ONE `model.json`, do not split**: keep everything in the model.

**Query rows, then run your logic on them.** A flow can read and query concepts itself: `{"type":"runQuery","query":"AvailableDrivers","params":{"who":"$input.id"},"output":"$free"}`,
`{"type":"listConcepts","output":"$all"}`, `{"type":"readConcept","id":"$input.id","output":"$row"}`, `{"type":"deleteConcept","id":"$input.id"}`,
`{"type":"set","value":"$input.name","output":"$wanted"}` and `{"type":"callFlow","flow":"Helper","input":"$input","output":"$answer"}` (the concept is the flow's own, or the step's `scope`).
An `updateConcept` may write chosen fields instead of `$input`: `{"type":"updateConcept","scope":"Ticket","id":"$input.id","set":{"status":"CLOSED","note":"$input.note"},"createIfMissing":true,"output":"$row"}` (each value a literal or a `$ref`; `createIfMissing` makes a new row when the id has none).
A flow may also say who may start it and as whom it runs: `"expose":"api|ui|internal"` (default `api`; `ui` and `internal` flows have no public POST, it answers 404; an `internal` flow is only started by a `callFlow`)
and `"runAs":"caller|system"`. For multi-step logic put the steps in another flow and run it with a `callFlow` step. A step has no `concept` or `target` key: its concept is `scope`, its result is `output`. More step shapes: `{"type":"map","collection":"$free","itemKey":"d","select":{"id":"$d.id","lat":"$d.lat","lng":"$d.lng"},"output":"$rows"}`
(one object per item of `$free`; without `collection`, `map` builds ONE object: `{"type":"map","select":{"lat":"$input.pickupLat","lng":"$input.pickupLng","candidates":"$rows"},"output":"$ask"}`),
`{"type":"capabilityCall","capability":"geo","operation":"closest","args":["$ask"],"output":"$best"}` (`args` is a LIST of `$ref`s, never an object),
`{"type":"branch","condition":"$best.found","then":[...],"else":[...]}`,
`{"type":"updateConcept","scope":"Ride","id":"$input.id","set":{"driver":"$best.id","status":"ASSIGNED"},"output":"$ride"}`.
A query with parameters is run with `{"type":"runQuery","query":"ByCustomer","params":{"who":"$input.customer"},"output":"$rows"}`
(every required parameter must be given; a literal or a `$ref`). The `query` is declared in `queries[]`.
An outside call that may fail as a normal answer (a declined card, a route service down): add `"errorTarget":"chargeError"` to the
`capabilityCall`; on failure the step still succeeds, `output` stays unset and `$chargeError` holds `{code,message,kind,retryable,httpStatus}`;
follow it with a `branch` on `$chargeError != null`. Without `errorTarget` a failed call fails the whole flow.
Another flow is run with `{"type":"callFlow","flow":"MatchDriver","input":"$created","output":"$matched"}`.
A computed price is a field with `derivedExpression` (`+ - * /`), e.g. `"300 + 120 * tripDistanceKm"`. A value computed inside a flow is a
`set` step whose `value` is ONE expression (a text literal is quoted, `'text'`): `{"type":"set","value":"round(120 * $input.tripDistanceKm + 300, 2)","output":"$price"}`;
it has `+ - * /`, `min(a, b)`, `max(a, b)`, `round(x, places)`, `today()`, `addDays(date, n)`, `daysBetween(from, to)`.

**A flow that must act on rows the caller may not touch** (a rider's request marking a driver busy, writing the driver's login
onto the ride) declares `"runAs":"system"`: its steps, and the flows it calls, run as the tenant's system principal
(`$user.isSystem`), and the audit records who it acted for. Rules written `... || $user.isSystem` let only it through. It must be
`"expose":"internal"` (only another flow calls it, not an action) or started by an event/schedule/webhook `trigger`; check the state first with a `branch` step.

**A third party that calls you (a payment confirmation) needs an inbound door:** a capability entry
`{"name":"payment-processor","inbound":{"eventName":"PaymentConfirmed","fieldMapping":{"correlationId":"orderId"}}}`
serves `POST /api/hooks/payment-processor` with no NPDev login. The caller signs with the secret in env `NPDEV_WEBHOOK_PAYMENT_PROCESSOR_SECRET`:
`X-Npdev-Webhook-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256 of t.deliveryId.body>` plus `X-Npdev-Webhook-Delivery: <id>` (a provider with its own
format sets `inbound.signature.scheme`). A missing or wrong signature, a `t` over 300 s off, or an unset secret, is a 401; a delivery id already processed
is acknowledged without running again. A good delivery publishes `eventName`, which resumes a flow parked on `awaitEvent` with `match.correlation`.

**Distances and nearest (built in, no code): the `geo` capability.** Declare
`{"name":"geo","type":"GeoCapability","adapter":"geo-inproc","operations":["distanceKm","closest"]}` in `capabilities[]`. `args` is a list: ONE `$ref` to an object a `map` step built with these keys (plain numbers), or the values themselves in this key order:
`distanceKm` `{"fromLat":..,"fromLng":..,"toLat":..,"toLng":..}` returns `{distanceKm}`;
`closest` `{"lat":..,"lng":..,"candidates":[{"id":..,"lat":..,"lng":..}],"limit":3,"maxKm":10,"speedKmh":30}`
(`limit`, `maxKm`, `speedKmh`, `excludeIds` optional; `excludeIds` = ids already tried) returns `{found, id, distanceKm, etaMinutes, withinCount, ranked:[{id,distanceKm,etaMinutes}]}`,
nearest first; with no candidate `found` is false (never an error). Straight-line distance, not road distance.

**Sign and verify a document (built in, no code): the `signature` capability.** Declare
`{"name":"signature","type":"SignatureCapability","adapter":"signature-inproc","operations":["sign","verify"]}`.
The document is text, a JSON object/row, or a `documentRender` result. `sign` takes `args` `[document, signer]` (`signer` optional, defaults to the logged-in user)
and returns the signature map to store: `{"type":"capabilityCall","capability":"signature","operation":"sign","args":["$row","$input.signer"],"output":"$sig"}`.
`verify` takes the document and that map and returns `{valid, reason}`; a changed document is `valid:false` (`DIGEST_MISMATCH`, `BAD_SIGNATURE`, `UNKNOWN_KEY`, ...), never an error:
`{"type":"capabilityCall","capability":"signature","operation":"verify","args":["$row","$row.sig"],"output":"$verdict"}`, then `{"type":"branch","condition":"$verdict.valid","then":[...],"else":[...]}`.
It proves this app's own key signed exactly this content; it carries no certificate and no trusted time (`signedAt` is the app's clock), and says nothing about legal standing.
For a signature backed by a real X.509 certificate write `"adapter":"signature-x509"` instead (same calls; the operator puts the `.pfx` in `secrets/signature`,
never in the model): extra verdict reasons `CERT_UNTRUSTED`, `CERT_EXPIRED`, `CERT_NOT_YET_VALID`, `KEY_USAGE_INVALID`, `CERT_REVOKED`, `REVOCATION_UNKNOWN` (the verdict also says `revocation`: `good` or `unknown`). Sign the file (a rendered PDF), not a data row, when the signature must be checkable by other tools (the detached CAdES was checked with openssl and Bouncy Castle; no PDF viewer or ITI validator has opened a PAdES file made here yet). To check a signature someone ELSE made (a `.p7s` next to the PDF, signed with their own certificate) pass `{"algorithm":"CMS-DETACHED","signature":"<Base64 or PEM of the .p7s>"}` as the signature: the verdict then also says `certSubject` (who) and `level` (`ADVANCED`, or `ICP_BRASIL_CHAIN` / `EU_QUALIFIED_CHAIN` when the operator filed the root in `secrets/signature/trust/icp-brasil/` or `trust/eu/`). The level classifies the certificate and chain by the operator's trust folder plus the certificate's own policy statements; it is not a legal opinion, NPDev makes no claim about legal standing or ICP-Brasil / eIDAS certification, and the ICP-Brasil policy OID it looks for (`2.16.76.1.2`) is NOT confirmed against a real ICP-Brasil certificate. A `.pfx` in `secrets/signature` is ONE certificate per app: an organisation seal, not a per-person signature. For a signature that must outlive the certificate, the operator sets `npdev.signature.timestamp.url` (an RFC 3161 time stamp authority): `sign` then attaches its token (`CAdES-B-T`; `SIGNATURE_TIMESTAMP_UNAVAILABLE` when the authority cannot answer) and `verify` judges the certificate at the token's time, reporting it as `timestamp` (a token from an authority the operator did not trust is `timestamp: untrusted` and changes nothing; a token that is not for this signature is `TIMESTAMP_INVALID`). To sign a rendered PDF INTO the file (PAdES) pass the `documentRender` result as the document: `sign` then also returns `artifact` (`contentBase64`, `contentType`), the signed PDF; keep THAT file and check it with `verify(document: sig.artifact, signature: sig)` (algorithm `PAdES-B-B`, or `PAdES-B-T` with the time stamp above; the label names the format the code writes, no external validator has confirmed it). A PDF the person signed with their own certificate is checked with the signature `{"algorithm":"PAdES-EMBEDDED"}` and the PDF as the document (one signature per PDF; more than one, or an encrypted PDF, is `ALGORITHM_UNSUPPORTED`; anything added after the signature is `DIGEST_MISMATCH`). The operator can set `npdev.signature.pdf=detached` to keep a separate `.p7s` instead of writing the signature into the PDF.

**Your own code (a custom capability).** For logic no built-in has (surge pricing, scoring):
`"capabilities":[{"name":"surge","type":"SurgeCapability","adapter":"plugin:java-source","operations":["multiplier"]}]`, and two files:
`<app>/capabilities/surge/src/main/java/<pkg>/SurgeCapability.java` (a plain class with a public no-arg constructor;
one public method per operation with ONE parameter per entry of the step's `args`, in order (a `map` step builds a `Map`,
a collection arrives as a `List`), returning a `Map`; pure computation only: no files, network, threads, reflection) and
`<app>/capabilities/surge/capability.plugin.json`:
`{"packageFormatVersion":"1.0","packageId":"<app>-surge-pkg","pluginId":"<app>-surge-plugin","version":"1.0.0","capability":"surge","capabilityType":"SurgeCapability","adapterId":"plugin:java-source","implementation":{"kind":"javaSource","sourceRoot":"capabilities/surge/src/main/java","mainClass":"<pkg>.SurgeCapability","factory":{"kind":"defaultConstructor"}},"operationBindings":[{"operation":"multiplier","method":"multiplier","input":{"mode":"firstArgument","expectedType":"java.util.Map"},"output":{"mode":"returnValue","expectedType":"java.util.Map"}}],"trust":{"mode":"artifact-local-source","source":"external-artifact-bundle","level":"developer-supplied"},"generation":{"mount":"compileIntoGeneratedApp","emitManifestContribution":true,"emitPackageDescriptor":true,"emitBinding":true}}`.
The app's owner reviews these files before they apply. **In a chat reply that carries only `model.json`
and `npdev-submission.json` you cannot deliver them:** do not write Java; state the need in
`couldNotExpress` and model the rest, so the person can add the code later.

**An outside REST API, no code.** A capability of type `HttpConnector` bound to adapter `http-connector`:
`{"name":"maps","type":"HttpConnector","adapter":"http-connector","http":{"baseUrl":"https://maps.example.com/v1","auth":{"type":"apiKeyHeader","name":"X-Key","secretEnvVar":"MAPS_API_KEY"},"timeoutMs":5000,"maxRetries":1},"operations":[{"name":"route","http":{"method":"GET","path":"/route","params":["from"],"query":{"from":"{from}"}}}]}`
in `capabilities[]`, called with `"args":["$input.from"]` (`params` names the args in order; `{from}` in `path`, `query`, `headers` or `body` takes its value). Secrets are environment-variable names, never values.

## Field types

`string`, `uuid`, `int`/`integer`, `long`, `boolean`, `date`, `datetime`, `enum` (needs
`enumValues`), `reference` (needs `reference.target`), `object` (needs `properties`), `array`
(needs `items`), `decimal`, `file`.

## Gotchas

- **Invariant key:** `"expr"`. A multi-field unique invariant is
  `{"type":"unique","fields":[...]}`.
- **`reference.onDelete`:** `restrict` (default), `cascade`, `nullify`; `nullify` is REJECTED on a
  `required` field.
- **Natural-key reference:** the target field is `unique:true` + `connectable:"anchor"`; the
  pointing field sets `reference.via:"<field>"`.
- **A writer that must not read the target:** a strict-read bond refuses a reference to a row the writer cannot
  read (422 `bond_target_not_found`). When that is wanted (a device at its vehicle),
  `{"name":"vehicleId","type":"reference","reference":{"target":"Vehicle","linkWithoutRead":true}}` opens that ONE
  field: tenant and existence still hold, the writer sees only the target's label. Never on `multiple`, and never
  together with `reference.via` (validation rejects it: a business-key anchor is enumerable and returns no label).
- **A flow needs a concept** (`flow.concept` or `flow.input.concept`); its `return` value comes
  back under `.output`.

## Writing a pack

Only when asked for a PACK (a reusable, versioned set of definitions many apps import; not an app). The file is
`pack.json`; concepts, fields, `access`, queries, roles, flows and the rest follow the same contract as `model.json`.
- **In a pack:** concepts (with `access` and lifecycle), queries, domain types, events, flows that use only the
  pack's own concepts, and `capabilities` as CONTRACTS (name, inputs, outputs, meaning).
- **Never in a pack:** code; an `adapter` of one app; `signature`, `migrations`, `firstPublishedVersion`,
  `forkedFrom` (NPDev fills them); keys, passwords, tokens, personal data; references to another app's concepts.
- **Names:** `pack` is EXACTLY the id you were given (`Pack id:` line of the request) (lowercase letters, digits, `-`, `_`). Concept and field names are plain and
  NOT prefixed with the pack id. `version` is `MAJOR.MINOR.PATCH`: a new pack is `1.0.0`; for a new version of an existing
  pack, patch = fix, minor = something added, major = something removed, renamed or made stricter; never lower it.
- **Language:** every text inside `pack.json` (`ui.label`, enum display labels, `description`) is ENGLISH, whatever language the request is written in: a pack is published for everyone and the app that imports it chooses its own language. NPDev refuses a pack with accented letters in those texts.
- **Who may see what:** write it in each concept's `access` (`field == $user.id`, `$user.roles.contains('Manager')`, joined by `||` or `&&`, no parentheses). Do NOT write `roles[]` in a pack: a role grant names a concept, and a pack's concept only gets its final name inside the app that imports it, so NPDev refuses it. The app binds real roles later.
- **Who may delete:** `access.delete` is optional. Declared, it alone decides which stored rows a delete (hard or soft) may remove; absent, `access.write` governs deletes as before. Use it to keep a row from being deleted once it reached a final state (`$user.roles.contains('ADMIN') || status != 'POSTED'`) while the role that moves it there may still write. A parent's delete cascades to its children without consulting their own rules, so guard the parent too, or leave `onDelete` at `restrict`.
- **The write rule is checked twice:** `access.write` must hold on the row as stored AND as it will be written. So `status != 'DONE'` also refuses marking a row DONE, for administrators too. Name who may set the final state instead: `status != 'DONE' || $user.roles.contains('Manager')`.
- **Totals and averages:** a query with `groupBy` / `aggregates` is accepted only when the concept's `access.read` is made of just those pieces. `|| $user.isSystem` in `access.read` turns it off, so keep `isSystem` in `access.write` only.
- **Skeleton:** `{"dslVersion":"3.0.0","pack":"ratings","version":"1.0.0","namespace":"com.example.ratings","description":"Star ratings with a comment.","category":"other","concepts":[{"name":"Rating","fields":[{"name":"id","type":"uuid","id":true,"required":true},{"name":"authorAccount","type":"string","required":true},{"name":"stars","type":"integer","required":true,"min":1,"max":5}],"access":{"read":"authorAccount == $user.id || $user.roles.contains('Manager')","write":"authorAccount == $user.id || $user.isSystem"}}],"queries":[{"name":"RatingsOfAuthor","concept":"Rating","where":"authorAccount == $params.author","parameters":[{"name":"author","type":"string","required":true}]}]}`
  `category` is one of `security`, `web-ui`, `crypto`, `bots`, `ai-tools`, `finance`, `math`, `other`. A query `where` compares a field to a `$params.name` parameter, a quoted string or a number; a bare word that is not a field is an error.
- **It must compose:** an app imports it with `"packs":[{"$ref":"packs/<id>/pack.json","as":"x"}]` and still validates.

## Test the rules

A rule, a role or a flow that matters gets two tests, one allowed and one refused, in
`acceptance/<name>.scenario.json` beside `model.json`. They run on the model alone, in seconds, no app:
`npdev_test_model`, or `npdev acceptance run --in-process --model model.json --scenarios acceptance`.
`{"name":"A clerk cannot approve","given":[{"concept":"Expense","rows":[{"id":"e1","title":"Taxi","amount":40,"status":"OPEN"}]}],"when":{"flow":"ApproveExpense","input":{"id":"e1"},"roles":["Clerk"]},"then":[{"path":"$.failureMessage","equals":"PROCEDURE_STEP_FAILED: Concept Gateway denied row-level write access for concept Expense"},{"path":"$.concepts.Expense[0].status","equals":"OPEN"}]}`
- `then` operators: `equals`, `allEqual`, `count`, `lessThan`, `greaterThan`. Other paths: `$.ok`, `$.status`, `$.result`.
- A refusal test asserts `$.failureMessage` or `$.status`: `$.ok` false alone also passes when the flow name is wrong.
- A flow that saves with `createConcept` needs `"stubs":{"persistence.save":{}}` in its test, and stores no row there.
  The step still checks the concept's `invariants` and, on update, its lifecycle guards: a broken one ends the flow
  with `$.status` `INVARIANT_FAILED`.
- More, and tests of a plain save: `docs/reference/MODEL_TESTS.md`.

## The loop

Existing app? `npdev_inspect_app` first: extend, don't duplicate. Unsure of a key?
`npdev_get_schema`. Draft → `npdev_validate` → fix every `error` → re-validate → `npdev_generate`
only after validate passes. A diagnostic may carry `location` (file, line, column) and `why`
(`npdev_search_fix` with the bare code, or `npdev why <code>`: a wrong and a fixed model).
