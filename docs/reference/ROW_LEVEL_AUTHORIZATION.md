# Row-level (data-scoped) authorization (LNCH-13)

A concept can declare **which individual rows** a caller may read or write, on top of the
existing coarse-grained CRUD permission check (`concept.read`/`concept.write`/... via
`PermissionEvaluator`) and tenant isolation. Coarse permission answers "can this actor call READ
on ContactMessage at all"; row-level access answers "can this actor read *this* ContactMessage
row" — e.g. "only the row's own owner may see it."

The role check covers the CRUD routes and every other route that reaches rows: a record with its lines, panels, documents,
search and live updates. A flow or procedure started from a panel answers to its own rules instead.

## Declaring an access rule

```json
{
  "name": "ContactMessage",
  "fields": [ ... ],
  "access": {
    "read": "email == $user.id",
    "write": "email == $user.id"
  }
}
```

Both `read` and `write` are optional and independent — a concept can restrict one without the
other. Omitting `access` entirely (or the whole block) means unrestricted row access, same as
today.

Each rule is a boolean [`ComputedExpression`](../EXPRESSIONS.md) evaluated against a scope built from
the row's own field values plus a set of `$`-prefixed pseudo-variables describing the caller:

| Pseudo-variable | Value |
|---|---|
| `$user.id` / `$user.actorId` | the caller's actor id from `ExecutionContext` |
| `$user.tenantId` | the caller's tenant id |
| `$user.roles` | the caller's role list |
| `$user.isSystem` | `true` when the platform itself is acting: a scheduled (cron) flow (model seeding skips row rules entirely, so a rule needs no `|| $user.isSystem` for it). Write `... \|\| $user.isSystem` to let a scheduled flow write rows a rule otherwise limits to people. Never compare `$user.id` to `'system:scheduler'` instead: a real login can carry that id. A flow resumed after `awaitEvent` runs as its original actor and is not system. |

`$` is a valid leading character for an expression identifier specifically to support this sigil
(see `ComputedExpression`'s tokenizer) — it's not a general-purpose prefix operator.

- **`read`** is evaluated against the record being read.
- **`write`** is evaluated against the incoming payload on create (there is no previous state yet),
  against the row as it exists before the mutation on delete, and against **both** the stored row
  and the row as it will be written (the stored row overlaid with the payload) on update. So a
  caller cannot touch a row outside their scope, create one claiming a scope that is not theirs, or
  hand a row they own to someone else. A rule over a field the write itself changes, such as
  `status == 'DRAFT'`, therefore has to hold for the new value too, so it cannot be used to guard
  "closing" a row; use a lifecycle guard for that.
- A rule reads the row itself. To judge it by the record it points at (a child under its parent),
  use `parentField` (below); without it, a child created under another coordinator's parent passes
  if the child's own fields pass.

## Semantics: fail closed, worded like "not found"

- A malformed or unparsable `access` expression makes `isRowReadable`/`isRowWritable` return
  `false` for every row (fail closed), not throw — a broken rule denies access rather than
  granting it or crashing the request.
- A denied read behaves like a **404**, not a 403: `read`/`list`/`query` simply omit the row, the
  same way they would for a nonexistent id. This avoids confirming a resource's existence to a
  caller who isn't allowed to see it.
- A denied write throws `ConceptGatewayAccessDeniedException("ROW_SCOPE_DENIED", ...)` from
  `DefaultConceptGateway.save`/`delete`.

## Where it's enforced

`ConceptGatewaySemanticPolicy.isRowReadable(record, context)` / `isRowWritable(context)` are the
extension points (default: always `true`, i.e. unrestricted). `ConfiguredConceptGatewaySemanticPolicy`
is the generic, data-driven implementation every generated app wires up automatically via
`RuntimeConceptGatewaySemanticPolicies` — **no generator emitter or per-concept generated code is
needed**; the row-scope rule lives in the compiled model and is interpreted at request time.

`DefaultConceptGateway` is the single choke point that applies it:

- `read` — filters the result through `isRowReadable` before field-visibility filtering.
- `list` / `query` — filters every candidate row the same way (see the note below on `query`'s
  paging behavior).
- `save` / `delete` — call `enforceRowWritable` before the mutation, throwing on denial.

**Every generated REST surface for a concept goes through this gateway for reads as well as
writes** — the per-concept `{Concept}ServiceBase` (`getById`/`list`/`page`, backing the default
`/api/{concept_plural}` controller) and the generic `/api/concepts/{route}` controller both
route through `ConceptGateway.read`/`list`/`query`, not `ConceptStore` directly. This was not true
initially: a first implementation left `{Concept}ServiceBase`'s `findByIdFromConceptStore`/
`findAllFromConceptStore` reading straight from `ConceptStore`, which is a plain per-tenant KV/SQL
lookup with no notion of row scoping — writes went through the gateway (and were correctly denied)
while reads on the exact same default REST endpoints silently returned every row regardless of
`access.read`. This was only caught by live end-to-end verification (two real actor identities
over real HTTP against a booted generated app), not by the hermetic gateway-level attack-suite
tests, since those construct `DefaultConceptGateway` directly and never exercise the generated
`ServiceBase` code path. Fixed in `service-base.mustache`.

## `query()` pagination metadata is row-scoped too (REG-42, fixed 2026-07-25)

`ConceptGateway.query` (LNCH-5's filter/sort/page endpoint) still filters the returned `items` *after*
the store computes its initial page, but `total`/`hasMore` are no longer trusted from that unfiltered
count. REG-16-resid Round 2 reclassified the old "pagination approximation" framing here as a genuine
information-disclosure defect (LNCH13-F3): a caller whose `access.read` excludes most of a tenant's
rows could learn how many rows exist outside their own scope via `total`, even though `items` correctly
hid them. `ConceptGatewaySemanticPolicy.hasRowReadScope(conceptName)` now tells `DefaultConceptGateway`
when a concept declares `access.read` at all; only then does `query()` pay the cost of an unpaged
re-query (bounded by `ConceptQuery.MAX_LIMIT`, the same ceiling every single query already has) to
recompute `total`/`hasMore` against the row-scoped result set. Every other concept's `query()` is
unaffected. See REG-42 in the ledger (finding LNCH13-F3).

## Grouped queries and aggregates under `access.read`

A named query with `groupBy` / `aggregates` over a concept that declares `access.read` is **not** refused as a
whole. When the rule is inside the SQL-translatable subset (`||` / `&&` of field comparisons, `field == $user.id`,
or `$user.roles.contains('Role')`, no parentheses) it is pushed into the aggregate's own `WHERE` for each caller, so
every total, count and group covers only the rows that caller may read, and two callers can see different totals
from the same query. Only a rule **outside** that subset is refused, at model validation, with a message naming the
query and the concept: a pushed-down `GROUP BY` there would compute totals over rows the scope exists to hide.
The same holds for every concept a `groupBy` join path crosses.

## Check-then-act against a concurrent ownership change (LNCH13-F4, boundary B18, now LIFTED)

`DefaultConceptGateway.save()`/`delete()` snapshot the previous row through `findByIdForUpdate`
(read-for-update under a real transaction; the write-write race is closed on both paths — see
REG-210 and `ledger/boundaries/B18.yml`) before evaluating `isRowWritable`, then persist later.
What remains after REG-210 is the *decision* half: the gateway computes `isRowWritable` from a
snapshot, and if a concurrent actor who *already has* legitimate write access reassigns ownership
inside that window, the *decision* is stale even though the *write* cannot persist based on it (it
serializes behind the reassignment under a lock, or is refused loudly by the version CAS in a
degraded deployment). This is **not** a way for an unauthorized actor to gain access — it requires a
second actor who already passed the same `access.write` check, and the stale writer is refused, never
silently applied — and the original disposition was recorded 2026-07-27 (decision F8).

**If you need the stronger guarantee today:** pass `ConceptWriteRequest.expectedRowVersion`. This is
an existing, opt-in optimistic-CAS mechanism (`NPDevKernel/kernel/.../concepts/`,
`ConceptGatewayOptimisticLockException` thrown on a stale version) already used for concurrent-*edit*
conflicts. Since REG-210, a deployment with no transaction manager gets this same CAS for free:
`TransactionRunner.none()` reports `isTransactional() == false`, and save/delete compare-and-swap
against the row version their read-for-update just returned, so even an *unversioned* request loses a
race loudly instead of overwriting silently — a caller who supplies an explicit version gets the
stronger stale-authorization guarantee whenever the row changed underneath them.

## Public (anonymous) read: `access.public`

A concept can also be readable by visitors who are **not signed in**, on a separate, read-only API.
Nothing is public by default: the model names the rows and the fields.

```json
"access": {
  "read": "ownerUsername == $user.id || status != 'DRAFT'",
  "public": {
    "where": "status != 'DRAFT'",
    "fields": ["code", "title", "rows", "cols", "status", "builtPhoto"]
  }
}
```

- `where`: which rows are public. Same grammar as `queries[].where`, on the concept's own fields. No
  `$user`/`$prop`, because there is no caller. Leave it out to make every row public.
- `fields`: the allow-list. `id` is always served. A field with its own `access.read` cannot be
  listed, because an anonymous caller can never satisfy that rule.
- `scope`: `concept` (the default) gives the concept its own public routes. `aggregate` serves it
  only as a child collection inside a public aggregate root, for example a published mosaic's cells.

Served by `PublicReadController`. It handles `GET` only, so no public write route exists:

| Route | Returns |
|---|---|
| `GET /api/public/concepts` | the public concepts and their fields |
| `GET /api/public/concepts/{concept}?limit&offset&sort&direction&<field>=<value>` | `{items, total, hasMore, offset, limit}`; at most 100 rows; filters and sorts only on public fields |
| `GET /api/public/concepts/{concept}/{id}` | one row |
| `GET /api/public/concepts/{concept}/{id}/image/{field}` | image bytes; only public `file` fields, only images |
| `GET /api/public/aggregate/{aggregate}/{rootId}` | the tree; children only from concepts with `access.public` |

Guarantees:

- **Not found looks the same every time.** A missing concept, a private concept, a filtered-out row
  and a non-public field all return the same 404. The API never confirms that private data exists.
- **Counts are correct.** `where` is pushed into the store query, so `total` only counts public rows.
- **No file handles are exposed.** A `file` field is served as `{ "url": "/api/public/.../image/<field>" }`.
- **Public read only narrows.** Reads go through the concept gateway as the principal
  `public:anonymous`, so the concept's own `access.read` still applies.
- **One tenant.** Public data is read from `npdev.public-read.tenant-id`. It defaults to `npdev.tenant.default-id` (itself `dev`), the same tenant a login, OAuth sign-in,
  seeder or menu seeder without a tenant uses, and the only tenant of an app without sign-in, so setting that one property moves them all. If that
  tenant is disabled, nothing is served.
- **Rate-limited.** `npdev.public-read.rate-limit-per-minute` (default 240) per client address.
  Over the limit returns 429 with `Retry-After`. The address is the one every other throttle uses: the socket
  peer, unless `NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS` says how many proxies are in front (or the peer is on this same
  machine). Then it is the `X-Forwarded-For` entry the proxy appended, never the first, which a caller can write.
- **Exempt from auth for GET/HEAD only.** Both auth filters skip `/api/public/**` for those two
  methods, even if a stale session token is sent. Any other method still needs a credential.

A hand-made page (`web/*.html`) that should work for logged-out visitors declares
`<meta name="npdev-public-page" content="true">`. The shell then skips the login redirect.
`NPDevShell.api.fileUrl()` accepts the public `{url}` shape. Example: Pigmentampas `web/gallery.html`.

## A write rule judges the row as it will be written (SEC-16)

`access.write` is evaluated against the row **as the write would leave it**, not only the row as it
was. A create is judged on the payload; an update must hold for the stored row **and** for the stored row
overlaid with the payload; a delete is judged on the stored row. So an owner cannot hand a row to someone
else (`text == $user.id`, then a PUT setting `text` to another user is refused `403 ROW_SCOPE_DENIED` and the
row is unchanged), and cannot create a row claiming ownership outside their scope.

### Parent scope: `parentField('<referenceField>', '<targetField>')`

A child row is often owned through its parent. In an **`access.write`** rule,
`parentField('shelfLayoutId', 'keeperEmail')` is the value of `keeperEmail` on the row that the reference
field `shelfLayoutId` points at:

```json
{ "name": "ShelfLayoutNote",
  "fields": [ { "name": "shelfLayoutId", "type": "reference", "reference": { "target": "ShelfLayout" } }, ... ],
  "access": { "write": "parentField('shelfLayoutId', 'keeperEmail') == $user.id" } }
```

A note can then be written only by the keeper of its shelf; anyone else gets `403 ROW_SCOPE_DENIED` and nothing
is stored.

- **Fails closed.** A parent that cannot be found -- the reference is unset, or names a row that does not exist
  in this tenant -- denies the write. The reference check runs under the caller's own read scope, so a
  caller who cannot *read* the parent gets `422 bond_target_not_found` before the write rule is reached; give
  the parent a read scope the writers satisfy.
- **Any reference, not only parents (REG-336).** A generated-CRUD create or update that sets a reference to a NEW value
  whose target concept declares `access.read` requires the writer to be able to read that target row (on the
  reference's own anchor, `via` included); otherwise `422 bond_target_not_found`, worded like a missing row. A value
  the update merely re-sends is not re-checked; targets without `access.read`, built-in targets and seeding keep
  the tenant + existence check.
- **Validated at model time.** Both arguments must be quoted names; the first must be a reference field of
  this concept and the second a field of the concept it targets. A malformed call, an unknown field or a
  non-reference first argument is a validation error, not a runtime lockout.
- **Also in `access.read`** (see below), in `access.delete`, in invariants and in defaults. One level only; it does
  not chain through grandparents.
- Corpus example and live probe: `NPDevSamples/dsl-conformance-max` (`ShelfLayoutNote`,
  `cf-concept-access-write-parent-scope-denies-child-under-another-owners-parent`).

### A read rule through the parent

```json
{ "name": "Item",
  "fields": [ { "name": "orderId", "type": "reference", "reference": { "target": "Order" } }, ... ],
  "access": { "read": "parentField('orderId', 'ownerUsername') == $user.id" } }
```

A person sees only the items of their own orders: in the list, a single record, search, export, totals, documents,
attachments, comments, live updates and MCP. An item whose order is unset, deleted or in another tenant is seen by
nobody.

- **Judged row by row, not in SQL.** The referenced record is read per row, so a large list costs one lookup per
  distinct record. A search or a total refuses past the platform's scan limit rather than answer from part of the rows.
- **Totals:** a `groupBy` on a plain field works; a `groupBy` that joins through a reference is refused when the model is
  validated (keep the value on the row if you need it).
- **Not covered:** a stored roll-up on the parent counts every child, and the label shown for a referenced record
  is read without its `access.read` -- both exactly as with any other row rule.

## A delete may have its own rule: `access.delete` (REG-364)

By default `access.write` also governs a delete (judged on the stored row), which means the role that must be
able to move a row **into** a final state (its write rule has to admit the written row) can also delete that
row afterwards. `access.delete` closes that gap. It is optional:

```json
"access": {
  "write":  "ownerEmail == $user.id",
  "delete": "$user.roles.contains('ADMIN') || ownerEmail == $user.id && status != 'POSTED'"
}
```

| `access.delete` | `access.write` | A delete is judged by |
|---|---|---|
| declared | any | `access.delete`, on the **stored row only** (the incoming data is irrelevant on a delete) |
| absent | declared | `access.write` on the stored row -- exactly the behaviour before this key existed |
| absent | absent | no row-level restriction |

- **Same language and checks as `access.write`:** `$user.*`, the row's own fields, `parentField('<ref>', '<field>')`
  (read through the same parent lookup), the same type, `parentField` and role-token validation. `"true"` and
  `"false"` are allowed (`"false"` = nobody except seeding deletes).
- **No ADMIN bypass is added.** ADMIN passes only if the expression says so; start the rule with
  `$user.roles.contains('ADMIN') ||` when that is wanted. Seeding (`ExecutionContext.isSeeding`) still bypasses every row rule.
- **Refusal** is the write refusal: `403 ROW_SCOPE_DENIED`, audit action `CONCEPT_DELETE`, reason `row_scope_denied`.
  It runs at the same position as before (right after the coarse `concept.delete` permission and before any
  invariant), so it adds no new answer before authorisation. A caller who cannot *read* a row gets `404` for it on
  delete, the same as for a missing id (measured by probe `cf-delete-rule-answer-for-a-caller-who-cannot-read-the-row`).
- **Soft delete, flows, batch, aggregates, panels:** all reach the same `gateway.delete`, so they obey the rule
  with no extra code. A flow marked `runAs: "system"` must be admitted through `$user.isSystem`.
  `restore` of a soft-deleted row is judged by the same rule (`access.delete`, else `access.write`) on the stored,
  deleted row (REG-365): refused with `403 ROW_SCOPE_DENIED` (audit action `CONCEPT_RESTORE`), while a row that is
  live or missing still answers `404`. "Who may remove a row" and "who may bring it back" cannot differ silently
  (probe `cf-delete-rule-gates-the-restore-of-a-soft-deleted-row`).
- **A database cascade bypasses it.** With `onDelete: cascade` a parent's delete removes its children without
  consulting *their* `access.delete` or `parentField` write rule (`nullify` rewrites them the same way). The
  validator and the pack workshop lint WARN about this; guard the parent with `access.delete` or keep `onDelete: restrict`.
- Corpus example and live probe: `NPDevSamples/dsl-conformance-max` (`WidgetPostingSlot`, probe `104-delete-rule.json`).

## What's deliberately out of scope

- **Uniqueness pre-checks** (`existsUniqueInConceptStore` and friends) intentionally scan the
  whole tenant, ignoring `access.read` — a `unique:true` field must stay globally unique within
  the tenant regardless of who can see which rows, or two callers could each create a row with the
  same "unique" value because neither could see the other's.
- Row-level rules do not affect tenant isolation, which remains a separate, always-on mechanism.

## Verification

- `ConceptAccessValidationTest` — compile-time validation (unknown fields, non-boolean rule,
  syntax errors) via `SemanticValidator`.
- `CompiledModelCanonicalJsonReaderTest` — `access` survives the canonical JSON round trip that
  every generated app's `NPDevModelProvider` actually reads at boot (a gap that existed here too,
  fixed alongside the `ServiceBase` gap above).
- `RowLevelAuthorizationAttackTest` — `@ParameterizedTest` over both the InMemory and JDBC/H2
  `ConceptStore` adapters, proving read/list/query/update/create/delete all deny cross-user access
  through the real `RuntimeConceptGatewaySemanticPolicies` production bridge.
- Live end-to-end: two real actor identities (`X-Api-Key` → distinct `$user.id`) against a booted
  generated app's default REST controller, confirming read/list/update denial over real HTTP.
