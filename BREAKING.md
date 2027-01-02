# Breaking changes

NPDev is pre-1.0 and deliberately unstable — see the "Stability policy" section in `README.md` for
why. Every breaking change to the model DSL, generated code layout, or internal APIs gets a
one-line entry here, in the same commit that makes the change. While NPDev has no outside users
(owner, 2026-11-12) a change ships without an `npdev migrate` codemod; this repo's own models are
migrated directly in the same commit. Earlier entries name the codemods written before that.

## 2027-01-02 - extension Java may use only what is on a list

Extension Java using anything outside the list in `docs/reference/PLUGIN_SANDBOX.md` is refused at generation and at boot (lambdas now at generation too); it has one top-level class per file, the package is the folder, and platform and library package names are reserved.

## 2027-01-02 - a lifecycle guard that names a person's field is also judged on the record as it was

A guard that compares `$user` with a field (`assigneeId == $user.id`, `requesterId != $user.id`) now has to hold on the stored value of that field too, not only on the value the save brings. Taking a record and moving its status in one save (`assigneeId` = me together with the new status) is refused: save the assignment first, then change the status. Fields the guard only reads about the record (`reason != null`) are still judged as the save leaves them. The guard protects one save only: a field that decides who may (compared with `$user`, or choosing between two such rules) also needs `access.write`, or a person who may edit the record changes it in a first save and the status in a second. A status that is set can no longer be emptied (`CONCEPT_LIFECYCLE_STATE_INVALID`): the next save would have had no transition to check.

## 2027-01-02 - built-in pack inventory is 4.0.0: only the inventory manager reverses a posted movement

Every status change of the `sales`, `purchasing` and `inventory` packs now declares who may make it. In `inventory` a stockkeeper no longer reverses a posted movement (an inventoryManager or ADMIN does); posting and cancelling a draft are unchanged, and in `sales` and `purchasing` the new guards name the roles that could already write the record. An app that imports `inventory@^3` moves to `^4`; no data changes.

## 2027-01-01 - assistant tokens work only on `/api/mcp`; social sign-in creates no accounts by default

An OAuth or `/api/agent/mcp-token` token is refused outside `/api/mcp` and dies on disconnect. Social sign-in needs `NPDEV_AUTH_OAUTH_SIGNUP_ENABLED=true` to create accounts. `X-Forwarded-For` is trusted only from this machine unless `NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS` is set. `AccessTokenMinter.mint` takes the client and the grant.

## 2027-01-01 - `oci://` packs need HTTPS and matching digests; `upgrade --package` refuses another app

`oci://` is fetched over HTTPS (plain HTTP only from this machine) and the manifest and blob must match their sha256. `npdev upgrade --package` refuses a package whose appId differs from the installed one. A compiled flow that calls the record store directly, run for a person, is judged (save) or refused (delete, reads); the validator already refused such a model.

## 2027-01-01 - an event-triggered flow runs as the system only with `runAs: "system"`

Before, every flow with an event `trigger` ran as the system principal, so whoever could make that event be published got the system's rights through it. Now such a flow runs as the event's actor with the base role `USER` unless it declares `runAs: "system"`; `schedule` and `webhook` triggers still run as the system. Flow and procedure steps can no longer read or write a `system` concept (password hashes, reset tokens, two-step secrets, sessions), whatever they run as. A trigger flow that must write what the person may not adds `"runAs": "system"`. Build the app again.

## 2027-01-01 - access and data holes closed

A record in a `terminal` state is changed or deleted only by ADMIN or the platform (the update or flow run that moves it into that state still finishes its own work on it); an owned composition child with no `access` rule follows its parent's; a total or group over a field the caller is not shown is refused, and a filter or sort on it finds or orders nothing; a flow cannot create a record in a state the caller chose, and a create with a taken id answers 409; a plain `persistence.save` moves `version`; a file field takes only a file descriptor, and another record's key only from someone who reads that record; persistence errors name the concept, not the table or SQL. Build the app again.

## 2027-01-01 - built-in packs approvals, purchasing, sales, inventory 4.0.0 and helpdesk 5.0.0: decided records are closed

A role granted update could approve its own request, approve or confirm its own order and change it afterwards, or delete a paid, invoiced or posted record. Status transitions now have guards and the row rules close decided records. A requester no longer approves or rejects a request; a helpdesk requester changes only a NEW unassigned ticket; a buyer changes an order only while it is DRAFT or CANCELLED and no longer marks it received (a purchasingManager does); a sales rep changes an order only while it is DRAFT or CANCELLED; only ADMIN deletes a paid, invoiced or posted record. An app that imports approvals, purchasing or sales with `^3` moves to `^4`, and helpdesk to `^5`; no data changes. helpdesk skips 4.0.0 because beta1.25 already ships a built-in helpdesk with that number and without these guards.

## 2027-01-01 - a gateway write moves the record version

A screen save, bulk action, procedure or import over an existing row now moves `version`; a client holding the old one gets 409 `version_conflict`. `ConceptStore.save` in memory keeps the fields a save does not mention.

## 2027-01-01 - only an administrator advances the promotion stage

`POST /api/admin/promotion/advance` refuses anyone without ADMIN (SUPERUSER is enough below S7) at every stage; before, any signed-in person could move S1 to S6. Refused attempts are still recorded.

## 2027-01-01 - browser-AI relay: new apps with personal records sign in with a password

A new app whose records belong to a person (`$user.id`) signs in with username and password and imports the identity pack; NPDev adds the packs an imported pack needs and binds roles of the same name; the pack briefing shows at most 4 chosen packs, one card each.

## 2027-01-01 - the AI pack catalog and a pack card's `use`

`npdev ai context --with-catalog` lists the public pack catalog (`from` included), not the local l0.txt; a pack card's `use` is a model-root fragment `{"packs":[..],"provides":{..}}`.

## 2027-01-01 - leave pack 4.0.0: a person can no longer decide or change their own decided request

`leave` 3.0.0 let a requester who was also granted update approve their own request and stretch an approved one. Approve and reject are now guarded (leaveApprover, hrAdmin, ADMIN), the row rule lets an employee write only a PENDING or CANCELLED request of their own, and `ApplyLeaveDecision` runs as system. An employee can no longer cancel an APPROVED request (HR does). An app that imports `leave@^3.0` moves to `^4.0`; no data changes.

## 2027-01-01 - `access.write` judges the row as it will be stored

A row rule is now asked with derived values computed again, domain-type normalization applied and, on an update, the sent rollup values ignored (a flow's update also fills the fixed defaults first): a write that passed only on the old or unnormalized value now refuses. Build the app again.

## 2027-01-01 - pages opened from disk can no longer call a dev-profile app

The `dev` profile no longer allows `Origin: null`, which a `file://` page sends (and a sandboxed frame on any website). Serve the page from `http://localhost` or `http://127.0.0.1`. Build the app again.

## 2026-12-31 - an app's health page answers only the status

`management.endpoint.health.show-details` is `when-authorized` on every profile (before: `always` outside `prod`), so `/actuator/health` no longer serves component details to anyone. Build the app again.

## 2026-12-31 - `access.write` judges the value a write will store

A blank owner with `defaultExpression "$user.id"` is now accepted on every write path. A create is judged with the concept's defaults in place, and a REST create reads `""` on a field with a default as not sent and stores the default.

An update that sends a field with a fixed `default` empty over a stored value stores the default and is judged with it, so a rule that passed only because the field was blank (`kind != 'normal'` with `default: "normal"`) now refuses. This is so for panel actions, procedures, flows, imports and aggregate commits. The REST update of the generated screens stores the field empty and is judged on the empty value.

An update that leaves such a field out now keeps the stored value (before, the default replaced it). An empty text that is already stored stays empty: no default goes over it, so it refuses nothing. A stored `null` that a panel action, procedure or flow sends back also stays (a `parentField` default may still fill it); the generated REST update still fills a stored `null` with the default and is judged with it. Build the app again.

## 2026-12-31 - helpdesk pack 4.0.0: a requester's create may arrive without the login

`Ticket.access.write` gained `|| $user.roles.contains(role('requester')) && requesterId == null`, so a flow, a screen's save or an import that leaves `requesterId` blank is no longer refused. A requester who is also granted update or delete on `Ticket` could change a row that has no `requesterId` if they know its id. A model that requires `helpdesk` at `^3` needs `^4`. (2027-01-01: the `requesterId == null` arm is gone again -- a create now fills `$user.id` before the rule is asked, so the arm only let a requester take over ownerless rows.)

## 2026-12-31 - a `$ref` path is judged the same way on every operating system

One that starts with `/`, `\` or a drive letter, or holds `< > : " | ? *`, is refused on Linux and macOS too, as it already was on Windows. Write it relative to the file, with `/`.

## 2026-12-29 - MySQL runs at READ COMMITTED; SQL Server stores the instant it was sent

An app on MySQL or MariaDB now runs its transactions at `READ COMMITTED` (before, the server's `REPEATABLE READ`, where two simultaneous bookings could both pass `conflicts()`). A server that logs with `binlog_format=STATEMENT` refuses writes at that level: use `ROW`, the default, or set `spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ` and lose that protection. An app on SQL Server that ran outside UTC stored date-times shifted by the server's offset; new writes are correct, rows already stored stay as they were.

## 2026-12-29 - references and restore follow access.read on every write path

A flow, procedure or panel write that newly points at a record the person cannot read is refused (`linkWithoutRead` opts a field out), as the REST create already was. Restoring a deleted record needs read access to it.

## 2026-12-28 - the app's public address is never taken from the Host header

Without `NPDEV_PUBLIC_BASE_URL` or the hosting provider's own variable, only a loopback request gets an address: otherwise OAuth and discovery answer 503, social sign-in refuses, and a browser MCP client is accepted only from loopback or the public address. Set `NPDEV_PUBLIC_BASE_URL` for a custom domain, a tunnel, an IP address or your own proxy.

## 2026-12-28 - rules read the referenced record; `conflicts()` takes several fields

`parentField` is valid in `access.read`, invariants and `defaultExpression`. A default may not copy a sensitive or read-restricted field, and copies only what the caller may read; a required `parentField` default that finds nothing refuses the create. A new reference to a record the writer cannot read is refused like a missing one. Writes to a concept with a `conflicts()` rule are done one at a time per tenant.

## 2026-12-28 - live-added concepts follow the roles; a misnamed role list is refused

A concept added by `/model-reload` is answered by the live model's roles on every route, as the CRUD routes already did (other routes refused it). `/api/auth/invite` answers 400 `unknown_field` to `roles` and `roleName`, and `/api/app-users` invitations and role changes to `roleNames` and `roleName`; all were ignored before.

## 2026-12-26 - apps without sign-in use the home tenant

With `auth.mode` `none`, records, flows and schedules that name no tenant use `npdev.tenant.default-id` (default `dev`), not `default`. Rows an older build stored under `default` are no longer listed; there is no migration.

## 2026-12-26 - every route to concept rows checks role permissions

Panels, documents, `/api/queries`, `/api/search`, `/api/live`, `/api/x/eval`, record comments, live-added concepts and aggregates (lookup queries too) refuse or omit what the CRUD routes refuse. A panel action's `permissionRequirements` are enforced; one may name a role. A `runAs: "system"` flow cannot be started by name, even with a trigger, nor an `expose: internal` flow through an aggregate. Restage jars before regenerating.

## 2026-12-26 - aggregate routes check role permissions

`/api/v1/runtime/aggregate/*` answers 403 where the CRUD routes would: `read` and `list` to load, `create`, `update` or `delete` for each changed row to save.

## 2026-12-26 - the starter apps have accounts

An app made from a `starter-*` sample refuses `X-Api-Key`: sign in with `secrets/FIRST_ADMIN.txt` and send the bearer token. To keep a key, set `defaults.auth.mode` to `apiKey` in `config.json`.
In any `jwt` app the `_ops` launchers no longer make `secrets/api-key.env`; outside the `prod` profile, an app with no `npdev.auth.jwt.*` settings starts with local defaults instead of refusing.

## 2026-12-25 - gateway wrappers forward the row hints

A `ConceptGateway` that wraps another should forward `canUpdate` and `rowRights`. Restage jars before regenerating: the host calls `rowRights`.

## 2026-12-25 - a rule is enforced or refused

Validation refuses what the app cannot read or enforce: broken syntax, an unknown function, `$user` in an invariant, an unknown or misspelled field anywhere in an invariant, guard, access rule or aggregate invariant. A child write that would break a parent's rule through a rollup is refused (422).

## 2026-12-25 - a create starts in the initial state

A create typed by a person (form, REST, panel, aggregate) may name the initial lifecycle state or none (`CONCEPT_LIFECYCLE_CREATE_STATE_INVALID`). ADMIN/SUPERUSER, seeds, imports, flows, procedures and trusted actions may name any declared state.

## 2026-12-25 - a plain user no longer reads runs, traces or events

Built-in `USER` keeps only `EXECUTE_FLOW` and `READ_FLOW_DEFINITIONS`: a person with no role (or a role without `READ_EXECUTIONS` / `READ_TRACES` / `READ_EVENTS`) gets 403. Whoever started a run can still read that run. Grant the permission to a model role to give more.

## 2026-12-25 - `create-user` needs a role

`POST /api/auth/create-user` without `roleNames` / `roleName` answers 400 `missing_required_field` (it created an ADMIN).

## 2026-12-25 - packs are changed by the app's owner

Install intents, pack export and pack field edits need SUPERUSER or an administrator of the app's default tenant (`npdev.tenant.default-id`).

## 2026-12-25 - flow definitions need `READ_FLOW_DEFINITIONS`

`GET /api/v1/flows` and `/api/flows/definitions` answer 403 without it; `/api/v1/flows/names` stays open. `ExecutionAuthorizationPolicy` gained `canReadFlowDefinitions`.

## 2026-12-25 - a soft delete honours `onDelete`

A soft delete now does what the relation says: `restrict` refuses, `cascade` soft deletes the child with its parent (restore brings both back), `nullify` empties the field and restore does not link it again. `cascade` from a `softDelete` concept into a child without `softDelete` is refused.

## 2026-12-25 - the Super User key file lives in `secrets/`

`SUPER_USER_KEY.txt` is written to the app's `secrets` folder (it was in the app folder, then `_ops`). A rebuild moves an old one there.

## 2026-12-25 - every write path holds invariants, transition guards and requiredPayload

`ConceptGateway.save` (flow `set`, panels, aggregate commit, batch update, import, seeds, procedures) and flow `input` updates refuse what REST refuses (409 unique, 422 otherwise, `CONCEPT_LIFECYCLE_*`). Seeding skips only guards naming `$user`. `previewFlowWrite` takes a sixth argument.

## 2026-12-25 - a screen surface takes no `metadata`

`screens[].admin` and auto panel surfaces (`selection`, `detail`, `transaction`, `prompt`) no longer take `metadata`, not even `{}`: delete the key (`admin.metadata` stays). Nothing acted on it.

## 2026-12-25 - a panel save or delete without inputs gets no header button

A panel-level `conceptMutation` that saves or deletes and declares no `inputFields` no longer gets a header button in the generated UI (it could only answer 422). The row's own button stays.

## 2026-12-25 - a flow write holds the concept's invariants and unique values

A flow `createConcept` / `updateConcept` (with `input`) refuses what REST refuses: the flow ends `INVARIANT_FAILED` (422) or with a unique refusal (409) and stores nothing. A caller's value for a rollup field is dropped, an update stores its recomputed derived values, and the step's failure message is `Invariant check failed at step: <step>`.

## 2026-12-25 - `/api/files` follows roles and access rules

`DELETE` needs ADMIN or SUPERUSER. Upload needs a role that could write the field (403). Where reading is restricted, a download needs read access to a record holding the file, or being its uploader (404).

## 2026-12-25 - `acceptance run` fails when nothing was checked; remote pack digests are over committed bytes

`acceptance run` exits 2 (before: 0) when no scenario ran or a scenario has an empty `then`. On Windows a remote pack's digest is now taken over the committed bytes: if `npdev.lock` was written from a CRLF checkout, run `npdev pack update`. A git pack with a symlink in or on the way to its folder is refused.

## 2026-12-25 - a flow step cannot write the names that say who the flow runs for

`output`, `errorTarget` and `awaitRef` refuse `tenantId`, `actorId`, `actorRoles`, `actorSystem`, `executionId` and `_npdevEntityName`. The steps in `onFailure` are validated like any other step.

## 2026-12-25 - after `awaitEvent` a flow still runs as the person who started it

Read, list, query, delete and `callFlow` steps after the wait used an administrator's rights. A flow that needs them declares `runAs: "system"`. A `createConcept` that names the id of an existing row must pass that row's `access.write` rule.

## 2026-12-25 - a soft-deleted record cannot be written over

Saving or creating a record with the id of a soft-deleted record is refused (409; in a flow `PERSISTENCE_RECORD_DELETED`). Restore it instead. `deletedAt` in a saved body is ignored, and refused in a flow's save. A write that names one field twice under two spellings with two new values is refused with `FIELD_NAMED_TWICE`.

## 2026-12-25 - a flow cannot call the record store directly

A `capabilityCall` step on a `PersistenceCapability`, under any name, is refused by the validator: it skipped the access rules of the records. Use `createConcept`, `updateConcept`, `deleteConcept`, `readConcept` or `listConcepts`; `npdev migrate dsl-2 --input model.json --write` rewrites a `persistence.save` with one argument.

## 2026-12-25 - an app starts on its own database by default

With no `runtime.springProfile`, `_ops/Start-App.ps1` and `start-app.sh` use `dev,trial`; only an app on the `InMemory` engine still gets `step0`. `npdev init` no longer writes `step0`. An app on a server engine needs that database running.

## 2026-12-24 - the generated Docker files publish only the proxy on the network

The app's port is bound to `127.0.0.1`; set `APP_BIND=0.0.0.0` in `.env` for the old behaviour. The mail catcher, Prometheus, Alertmanager and Grafana also answer on this machine only, and Grafana needs `GRAFANA_ADMIN_PASSWORD`.

## 2026-12-24 - an app without sign-in needs an explicit yes in Docker

Compose refuses to start an app with `auth.mode` `none` until `.env` says `NPDEV_OPEN_APP=yes`. `npdev host share` and `deploy` need `"app-has-no-sign-in"` in the `acknowledged` list of `host.definition.json`.

## 2026-12-24 - the runtime schedule and model-check routes need a role

`/api/runtime/schedules`, `/api/admin/schedules` and `/api/runtime/metadata/validate` (with their aliases) answer an ADMIN or SUPERUSER only.

## 2026-12-24 - generated Docker files carry no API key and follow the app's sign-in mode

`.env.example` ships `NPDEV_AUTH_APIKEYS=` empty; make a key with `npdev host keys --new`. An app refuses to start with a `change-me` key, and under `prod` with a key shorter than 24 characters. Compose starts an app with sign-in in `jwt` mode, needs no API key for it and keeps its signing keys in the data volume; set `NPDEV_AUTH_JWT_PRIVATEKEYPATH=` empty for an app that only verifies tokens. `npdev host plan --auth-mode` and `authMode` in `host.definition.json` are removed: the mode is `auth.mode` in the app's `config.json`; a value left in an older file is ignored.

## 2026-12-24 - `POST /api/auth/bootstrap-admin` is removed

The first administrator of a sign-in app is created with the Super User key: open `/control-panel.html`, paste the key from `SUPER_USER_KEY.txt` and use "Add a login", or send `POST /api/admin/tenant-admins` with `X-Super-User-Key` (a blank `tenantId` means the app's home tenant).

## 2026-12-24 - a flow's `persistence` calls reach only declared concepts

A `persistence` call that names something the model does not declare is refused with `UNDECLARED_CONCEPT`. A declared concept can still be named by its table.

## 2026-12-24 - list search and filters run in the store, over every row

`GET /api/concepts/{concept}/page` and `/export.csv` honour `filter` and reject `where` (400); they ignored both before, and a filter on a related record's field is rejected. A filter or search on a field the caller can never read matches nothing. `ConceptQuery` and `ConceptPage` gained a record component (old constructors kept), and `SqlDialect` LIKE patterns escape with `!`, not backslash.

## 2026-12-24 - `npdev host check` exits 2 when it finds something

It exited 1 (so did the remote check after `npdev host deploy --ssh`); 1 now means it could not check.

## 2026-12-24 - a seed decimal range with no value at the field's scale is refused

`$gen:decimal-range` used to round out of the declared bounds instead.

## 2026-12-24 - support endpoints show only the caller's tenant

`GET /api/support/issues`, `/traces`, `/blocked-states`, the `/diagnostics` counts and the `business-persistence-evidence` row counts cover only the caller's tenant unless `SUPERUSER`. `jdbcUrl` is returned only to `SUPERUSER`, without parameters or user.

## 2026-12-24 - `npdev db import` is all or nothing

It writes nothing unless every table with rows can be written, and a business-scope export now holds no `npdev_*` or Flyway table except `npdev_sequence_counter`, which it newly includes. A CSV row with fewer values than the table has columns, or a file with another number of rows than the export counted (`--force` accepts it), is refused; a sql-insert script written from MySQL is not run on another engine, or the reverse.

## 2026-12-24 - NPDev webhook signatures carry a timestamp and the delivery id

The `npdev` scheme now sends `X-Npdev-Webhook-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256 of "<t>.<deliveryId>.<body>">` with `X-Npdev-Webhook-Delivery: <id>` (no dot); the body-only `sha256=` header is no longer sent or accepted, and a `t` more than 300 s from the receiver's clock answers 401 `WEBHOOK_SIGNATURE_EXPIRED`. `stripe-v1` and GitHub/Shopify schemes are unchanged.

## 2026-12-24 - an `npdev` webhook door runs a delivery id once

A door with the `npdev` scheme and no `idempotencyKey` now de-duplicates on `X-Npdev-Webhook-Delivery`: a retry or redelivery of a processed delivery answers 200 `{duplicate:true}` and runs nothing.

## 2026-12-24 - generated docker-compose needs Docker Compose 2.24 or newer

The app service reads an optional `env_file` (`.env.app`), and `NPDEV_MAIL_SMTP_STARTTLS` now defaults to `true`.

## 2026-12-24 - a flow `$name` with no source in the flow is refused

A flow value or expression that reads `$name` where no step of that flow writes `name` and the engine does not set it is a validation error; it used to reach runtime as the literal text `$name`. Write `$input.name` for a field of the flow's input.

## 2026-12-24 - identity records are not writable through the record API in sign-in apps

With `npdev.auth.mode=jwt`, the record API, flows and imports write identity rows only for `SUPERUSER` and the platform itself (403 `IDENTITY_ROWS_ARE_MANAGED`); manage accounts and roles on the Users screen or `/api/auth/users`. `crud.kernelControlled=false` no longer applies to identity concepts.

## 2026-12-24 - system records are closed to the record API

`Credential`, `PasswordResetToken`, `UserMfa` and `UserSession` are refused on the record surface (list, export, batch) for everyone but `SUPERUSER` and the platform itself (403 `SYSTEM_CONCEPT`), in every auth mode.

## 2026-12-24 - flows cannot reach system records or `npdev_` tables through `persistence`

A flow's `persistence` capability call naming a system concept or a platform table fails with `SYSTEM_CONCEPT`, for every caller.

## 2026-12-24 - a session or identity check that cannot run answers 503

A database error while checking a session answers 503 `session_unavailable` (it used to count as not revoked; a missing table or column is still tolerated), and a failure after the token's claims were read answers 503 `identity_unavailable` (it used to run as tenant `default`, role `USER`).

## 2026-12-24 - the direct-execution gateway shows an `ADMIN` only its own tenant

`GET /api/admin/direct-execution-gateway` and `.../history` return other tenants' records and flow inputs only to `SUPERUSER`.

## 2026-12-24 - generated endpoints answer 401 without an established identity

When sign-in is on and a request reaches a generated controller with no established claims, it is answered 401 instead of being treated as an anonymous `USER`. The routes that only serve the web screens are not affected.

## 2026-12-24 - "Resend invitation" works only for a pending invitation

`POST /api/auth/users/{username}/invite` answers 409 `no_pending_invitation` or `already_signed_in` for any other account (use "forgot password"), and refuses when it cannot check. `POST /api/app-users/{userId}/invitation` refuses the same accounts.

## 2026-12-24 - tenant ids are lower case

Sign-in, password reset, the ControlPanel admin user and `npdev.tenant.default-id` store and read a tenant id in lower case. `POST /api/auth/users/{username}/invite` answers 409 `already_signed_in` for an account in use.

## 2026-12-24 - listing, creating, disabling, enabling and reconfiguring a tenant need `SUPERUSER`

`GET` and `POST /api/admin/tenants`, `.../{tenantId}/disable`, `.../enable` and `PUT .../persistence-mode` answer 403 to an `ADMIN` key; send the Super User key (`X-Super-User-Key`).

## 2026-12-24 - generated docker-compose no longer mounts a volume over `/app`

Compose mounts only what the app writes: `app-data-dir`, `npdev-files`, `app-logs`, `app-runtime-data`, `app-ai-packs` and `./secrets`. Existing `app-data` volumes are not migrated, and hot-reload writes under `npdev-generated` are lost when the container is recreated.

## 2026-12-24 - pre-drop schema snapshots moved under `data/`

Snapshots taken before a column drop moved from `runtime-data/schema-snapshot-before-drop` to `data/schema-snapshot-before-drop` inside the app folder, which a rebuild keeps.

## 2026-12-24 - a flow's persistence operations are limited to the flow's tenant

`findById`, `query`, `exists`, `unique` and `save` see and write only the flow's tenant. A scheduled or webhook flow that names no tenant sees only the `default` tenant's rows. This holds whatever the model calls the storage capability.

## 2026-12-24 - ending a person's sessions disconnects their OAuth apps

Sign out everywhere, deactivation, a password change or reset and revoke-sessions stop older refresh tokens; connect the app again. API keys are not sessions and stay, except that in `apikey` mode a key whose user is deactivated gets 401 `account_disabled`.

## 2026-12-23 - `SUPERUSER` is never read from the identity tables, and a deactivated user is refused at once

A role named `SUPERUSER` (any letter case) on an identity user grants nothing: it belongs to a platform API key only. `POST /api/auth/create-user` answers 400 `role_not_allowed` for it, and the role and invitation endpoints no longer accept it even when the model declares such a role. A request authenticated as a deactivated identity user is answered 401 `account_disabled`, whatever token it carries.

## 2026-12-23 - soft delete keeps the record's files, and restore can be refused

A soft delete no longer deletes the record's files; they stay until the row is gone. `POST /api/concepts/{route}/{id}/restore` answers 409 when a unique value is taken again and 422 when a referenced record is gone or an invariant fails. Business UI accessible names changed: row checkbox "Select {record}", row buttons "View/Edit/Delete {record}", sortable headers contain a button.

## 2026-12-23 - a role-less or deactivated identity user keeps only `USER`

An identity user with no role, or a deactivated one, no longer keeps the roles written in its token or API key. A role lookup that fails on a transient database error answers 503 `roles_unavailable` instead of using the token's roles.

## 2026-12-23 - the role API refuses to remove the last administrator

`DELETE /api/auth/users/{u}/roles/{role}` answers 409 `last_admin` for the last active administrator and 409 `cannot_remove_own_admin` for one's own ADMIN role.

## 2026-12-23 - a flow delete of a soft-delete concept marks the row

A flow `delete` of a `softDelete` concept now marks the row instead of removing it. `ConceptStore` decorators must override `writeThrough` if they act on writes.

## 2026-12-23 - `npdev host deploy --ssh` exits 1 when the app is not healthy

The deploy waits for the app's health check and exits 1 when the new version does not turn healthy; it used to exit 0.

## 2026-12-22 - seed, import, procedure and flow writes enforce the declared field rules

A write through the ConceptGateway (seeds, imports, procedures, panels, aggregates) or a flow's `createConcept`/`updateConcept` step now applies the REST API's value rules (domain-type normalization, `maxLength`, `minLength`, `regex`, `checksum`, `min`, `max`, `precision`/`scale`, enum, date/datetime and nested object/array formats, numeric and boolean types) and refuses what breaks them (`CONCEPT_FIELD_CONSTRAINT`; 422 over HTTP, a failed step in a flow, a failed run for a seed); a `datetime` field no longer takes a date-only string on these paths, and a `date` field no longer takes a datetime string. A blank in an optional field means no value and is not judged.

## 2026-12-22 - the sample apps and the solution apps moved under `Definitions`

`<workspace>/SampleApps` and `<workspace>/SolutionApps` are now `<workspace>/Definitions/SampleApps` and `<workspace>/Definitions/SolutionApps`; their `meta/` and `packs/` are in the definitions repository, their run outputs and run pointers are not. Move the two folders; the old places still resolve while the new ones do not exist.

## 2026-12-22 - app definitions and the pack workshop moved under `Definitions`

`<workspace>/AppGen` and `<workspace>/PackWorkshop` are now `<workspace>/Definitions/AppGen` and `<workspace>/Definitions/PackWorkshop`, a private git repository of their own. Move the two folders; `NPDEV_APPGEN_APPS` and `NPDEV_PACK_WORKSHOP` still override, and the old places still resolve while the new ones do not exist.

## 2026-12-22 - a schema can check CPF and CNPJ check digits, and a normalizer keeps letters

The new schema key `checksum` (`cpf`, `cnpj` or `cpfCnpj`) refuses a value whose check digits are wrong, after normalization and `regex`; `cnpj` accepts the alphanumeric format too. An empty value is not checked, and seed files are not checked yet. The new normalizer `alphanumericOnly` strips punctuation and keeps letters, where `digitsOnly` would delete them. Nothing changes for a model that uses neither.

## 2026-12-22 - an app declares its time zone, and schedule crons run in UTC when it does not

The new key `experiences[name=admin].admin.timeZone` takes an IANA region id (`America/Sao_Paulo`) or `UTC`; offsets such as `-03:00` are refused. It sets the calendar day that `today()` and `isToday()` read, on the server and in the browser, and the zone that every `schedule.cron` is evaluated in. The default is `UTC`. A model that declares no zone now runs its crons in UTC, not in the server's own default zone: declare the zone to keep a schedule at local time. `addDays`, `daysBetween` and the date buckets of aggregates do not use it yet.

## 2026-12-22 - `npdev dev` refuses an undeclared rename or a removal before it builds, and says when the app is DOWN

Against a running app, an edit the live classifier rates `MANUAL_REVIEW` (a removal, or a rename without `renamedFrom`) now ends the cycle with phase `REFUSED` before generate, build or any database work: the app keeps serving the previous model and the output names the `renamedFrom` line to add and the `npdev migrate rename` command. A refused boot prints its refusal block, keeps the first failed log as `.npdev-dev/app.failed-boot.log`, and prints `the app is DOWN` whenever nothing is serving (the old "restoring the previous build" re-ran the same overwritten jar). JSON output gains the `refused` and `down` events.

## 2026-12-22 - seed files gain Brazilian identifier generators

`SeedDataService` resolves `$gen:cpf`, `$gen:cnpj`, `$gen:cnpj-alnum`, `$gen:cpf-cnpj` and `$gen:cep` to unformatted values with valid check digits, drawn from the seed's own deterministic random source. `$gen:auto` picks one of them from the field's domainType (`Cpf`, `Cnpj`, `CpfCnpj`, `Cep`) or, failing that, its regex, and fails with the field named when neither tells. Nothing changes for a seed that does not use the new tokens.

## 2026-12-22 - the browser CSV export opens in Excel in comma-decimal locales, and the import reads `;` files

Export CSV, Download selected and Download template now start the file with a UTF-8 BOM. When the UI locale's decimal separator is a comma (pt-BR, es-AR, de, fr, it, …, decided by `Intl.NumberFormat`, not a country list), the delimiter is `;` and number columns use a decimal comma without grouping (`1234.5` → `1234,5`); other locales keep `,`. Import CSV detects `,` or `;` from the header line and, in a `;` file only, reads a decimal comma back to a dot in the concept's number fields. Export Excel and the server-side `export.csv` are unchanged. `npdev mcp install --client claude-code` also prints an optional `permissions.allow` block for the MCP server's read-only tools; it never writes it.

## 2026-12-22 - schema verification matches a tenant-scoped unique as `(tenant_id, cols…)`

`DesiredSchemaFactory` now prepends `tenant_id` to a `tenantScoped` unique, as `UniqueConstraintPass` and the generated DDL create it. Before, ExternallyManaged verification, the lock-timeout degrade check (`MigrationBootPass`) and the cross-engine promotion verify (`PromotionVerifier`) reported every tenant-scoped unique as "missing unique constraint" on a database NPDev built itself. A live unique or primary key over a non-empty subset of the wanted columns also satisfies the requirement, so an external database's stricter database-wide `UNIQUE (email)` is still accepted. A global unique keeps its bare columns. Old schema snapshots still load.

## 2026-12-22 - generated schemas index every bond's foreign key, and the manifest declares indexes as the DDL creates them

On PostgreSQL and SQL Server every scalar bond now gets an `ixfk_<table>_<column>` index over its foreign-key columns (guarded, in V1 and the repeatable migration; H2 and MySQL already index FKs themselves). `businessTableIndexes` in `schema-realization-manifest.json` now lists unique and author `indexes[]` entries with their leading `tenant_id` (`[tenant_id, cols…]`, the DDL's own column order) instead of bare `[cols…]`. Before, the schema diff and the surplus classifier reported a false missing index against a database built from NPDev's own DDL. `businessTableUniqueConstraints` is unchanged (bare columns + `tenantScoped`). Regenerate and re-run the schema migration; no model change. On a large existing table the new index is a plain `CREATE INDEX`, which holds a write lock while it builds.

## 2026-12-22 - the MCP servers negotiate the protocol version and annotate every tool

`npdev-mcp` (stdio) and the validation service answer `initialize` with `2025-11-25` when the client asks for a version they do not support. The stdio server used to echo any value back. Every tool of the three MCP servers (stdio, validator, generated app) lists a `title` and `annotations` (`readOnlyHint` / `destructiveHint` / `idempotentHint` / `openWorldHint`). `npdev_validate` declares an `outputSchema` and returns `structuredContent` next to the unchanged text; a result that does not conform is `isError: true`. The stdio server reports version 0.3.0.

## 2026-12-22 - public reads use the shared client address, pre-deploy dumps move, CSV quotes more

`npdev.public-read.trust-forwarded-for` is removed: public reads are rate-limited by the same client address as the login throttle (right-most `X-Forwarded-For` entry, else the socket peer; `NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS=0` when there is no proxy). `npdev host deploy --ssh` keeps its pre-redeploy dumps in `backups/pre-deploy/` (newest 10, ssh user only). CSV export quotes every text value holding `,` or `;`.

## 2026-12-22 - generated apps send security headers, compress responses and cache static files; the login throttle keys on the right-most `X-Forwarded-For` entry

Every response gains `X-Content-Type-Options: nosniff`, `Referrer-Policy: strict-origin-when-cross-origin`, a framing-only `Content-Security-Policy` (`frame-ancestors 'self'; object-src 'none'; base-uri 'self'`, no script/style rules), `X-Frame-Options: SAMEORIGIN`, and HSTS (`max-age=31536000`, no `includeSubDomains`) on HTTPS requests only. A route that sets one of these headers keeps its own value. The two new properties are `npdev.security-headers.enabled` and `npdev.security-headers.frame-ancestors`; the `dev` profile leaves framing open so the Manager's Studio preview keeps working, and a prod app shown in Studio needs `NPDEV_SECURITY_HEADERS_FRAME_ANCESTORS`. Tomcat compresses json/js/html/css/text/svg over 1 KB (never `text/event-stream`). Static UI files get `max-age=300` (`npdev.static-ui.cache-seconds`; `0` on dev), while HTML, JSON and the service worker get `no-cache`; all of them answer 304 to a conditional request. The deploy Caddyfile gains `encode zstd gzip`. Login, signup, password reset, session rows, OAuth throttles and the trusted mode of public reads now read the client address only through `ClientAddress`: the right-most entry of the last `X-Forwarded-For` line, else the socket peer. The old first-hop reading let any caller pick their own throttle bucket, and `forward-headers-strategy=framework` on prod made `getRemoteAddr()` just as spoofable. The deploy composes and `.env.example` now pass `NPDEV_AUTH_MFA_SECRET_KEY`. Behind more than one proxy the right-most entry is a proxy's address, so all clients would share one login throttle bucket: set `NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS` to the number of proxies (`0` when there is none). The generated Compose files pass that variable, `NPDEV_SECURITY_HEADERS_FRAME_ANCESTORS` and `NPDEV_API_DOCS_PUBLIC`. An app that ships no `web/theme.css` now answers `/theme.css` with an empty stylesheet instead of a 404, because a browser refuses the JSON 404 under `nosniff` and reports an error on every page.

## 2026-12-22 - `npdev dev` restores the previous build from a real copy, prints the sign-in URL and real routes once, and `npdev doctor` says whether `setup` ran

Before each rebuild of a serving app, `npdev dev` copies its jar to `.npdev-dev/previous/`. A failed boot restarts that copy ("restored: the previous build is serving again on the PREVIOUS model") unless the log shows a refusal residue. The DOWN message stays whenever nothing serves. On the first successful boot it prints `Open http://localhost:<port>/#npdev-key=<key>` (the key never reaches a JSON event or a log) and up to three real `GET /api/concepts/<plural>` routes read from `generated-ui-manifest.json`. Validation inside the loop runs quiet, and each new warning prints once per session (at most 5). JSON output gains the `firstRun` and `warnings` events. `npdev doctor` prints an `NPDev libraries: built / not built yet` row (a warning only; the exit code is unchanged) and a `Next:` line, and moves the engine table behind `doctor --engines`. `doctor --json` is unchanged.

## 2026-12-22 - `npdev validate model --structural-only` exits 2 on schema errors, and `npdev init --from` takes any sample

A model that fails the structural (JSON Schema) check now exits 2, the same as a full `validate model`; 1 stays for a refusal or a usage error (a missing model file now says `model not found` instead of a traceback). `npdev init --from <sample>` accepts a sample's `Input/model.json`, a nested sample (`12works/gift-idea-tracker`) and a sample without `config.json`, copies `packs/` and `npdev.lock`, and `npdev init --list` names the samples. A missing `--model` on `npdev dev` / `run app` reports `MODEL_NOT_FOUND`, not `CONFIG_NOT_FOUND`.

## 2026-12-22 - `npdev host deploy --ssh` dumps the database before a redeploy, and the SSH and Render deploys set the MFA encryption key

A redeploy runs the app's `deploy/backup.sh` before the new bundle is unpacked and stops with nothing replaced if the dump fails; the running image is tagged `npdev-rollback-<appId>:previous` and the two rollback commands are printed. SQL Server joins Postgres and MySQL as an engine with a pre-deploy backup. The server `.env` gains `NPDEV_AUTH_MFA_SECRET_KEY` (made on the server, never printed, never regenerated), and `host deploy --api` (Render) keeps one in `secrets/host-cloud-keys.env` and sends it when the service is created.

## 2026-12-22 - the manual hosting plans and guides ask for the MFA encryption key

`NPDEV_AUTH_MFA_SECRET_KEY` joins `requiredEnv` with `source: you` in every plan that somebody other than you can reach, so it now shows in `_ops/host-plan.json`, `npdev host explain`, `render.yaml`, `koyeb.yaml`, `.env.<target>.example` and the hosting guides. It is recommended, not required: without it the app still boots and stores authenticator-app secrets unencrypted, with a warning in the log. Make it once and never change it. An app that is already hosted can set it later, and secrets stored before stay readable.

## 2026-12-22 - values substituted into an e-mail's `htmlBody` are HTML-escaped

`MailMessage.withRenderedTemplate()` now renders `htmlBody` with `MailTemplateRenderer.renderHtml`, which escapes `& < > " '` in every `${var}` value, so a record value can no longer inject markup or script into a sent e-mail. The template's own markup is unchanged, and `subject`/`body` stay plain text. A flow that passed ready-made HTML inside a variable must put that markup in the `htmlBody` template itself.

## 2026-12-21 - a model that sets `auth.mode: jwt` now really runs JWT on the `dev` and `prod` profiles (gap V-8)

`application-dev.yml` and `application-prod.properties` pinned `npdev.auth.mode=apikey`, and Spring Boot ranks the generated `application-npdev-auth.properties` (imported by `application.yml`) below every profile file, so `"defaults": {"auth.mode": "jwt"}` was silently ignored on those profiles (found in the live Claude-surfaces proof; the `ride-hailing` and `journeys` harnesses worked around it with `NPDEV_AUTH_MODE=jwt`). Both pins are removed; a missing mode already means apikey in every consumer, so a model that chose nothing behaves as before. A model that did choose jwt and ran on dev or prod now needs the identity pack and the JWT key paths, as the other profiles always did. Guarded by `AuthModeProfilePrecedenceTest`.

## 2026-12-21 - the `inception` provider is gone; `fast` gains a fifth door (`fast-requesty`); Mistral leaves the free key slots

Inception's API ends on 2026-12-28, so its provider and its three Mercury models are removed from the shipped catalogue, from `docs/AI_PROVIDERS.md`, from the seeder template `pack-seed-providers.template.yaml`, from `ai-keys-import.sample.json` and from `npdev_ai_keys.MOCKUPER_ENV_VARS` (an old key file's EMPTY `inception` slot is skipped; a filled one is refused as "retired"). `mistral` moves in that map to the "paid at the provider" group and out of the seeder's free slots in the sample file (the vault slot stays: Mistral is still in the catalogue, as paid). The `fast` chain is again five providers deep: the new preset `fast-requesty` (Requesty, `google/gemma-4-31b-it`, free for now, 200 requests a day) is its last fallback. Mockuper's own `providers.yaml` still lists both; that is for the owner to change. No codemod: pre-users.

## 2026-12-20 - the shipped AI catalogue marks Mistral as PAID; the `fast-mistral` preset is gone

Mistral's Free mode includes only Vibe usage and a chat-completions call answers HTTP 402 (code 2314) until pay-as-you-go credit or a paid plan exists, so `mistral` is now `kind: paid` (refused without a paid opt-in), its model price is unknown (`null`, so a monthly cap refuses it), `trainsOnPrompts` is `"unknown"`, the `fast-mistral` preset is removed and `fast` no longer falls back to it (`fast-or` is now the fourth free provider), and the seeder's `pack-seed-providers.template.yaml` no longer lists it. Mistral stays an `appVendor` like Anthropic. No codemod: pre-users. See `docs/AI_PROVIDERS.md`.

## 2026-12-20 - an AI call is paid by exactly ONE account: a profile with several users no longer pays for its role "in turn"

`npdev_users.resolve_accounts` used to return every user of the profile that owns a role, and the AI client tried each preset with each of them, so a user past its quota handed the call to the next user. That is the key rotation the providers forbid (owner rule of 2026-12-08, widened 2026-12-20): it now raises `UserError` for a profile with more than one user, naming them and the way out (`NPDEV_AI_USER=<user>`, `npdev ai users use <user>` or `--account <user>`). Every real profile had one user, so nothing changes for them; the "every user of that profile pays for it in turn" sentence of the 2026-12 `npdev ai profiles` entry below no longer holds. See `docs/AI_PROVIDERS.md`, "One task, one account". No codemod: pre-users.

## 2026-12-16 - `model-graph.json` (`npdev-model-graph.v1`) gains `concepts[].table`, `fields[].column` and `fields[].refTable`; the model map gets a "Tables" view

The graph now carries the physical names the runtime and the migrations use, taken from `SqlIdentifierSupport` (rule R11 of `ModelMapGraph`, no second copy of the naming rule), and a new viewer script `table-view.js` draws them: tables, columns, logical types, rules and the references between tables. The three keys are optional in the schema, so a graph written earlier still validates and the view says to generate the app again; regenerate apps to get the keys. The SQL type per engine is not in v1 (it lives in the runtime's dialect package, STOR-1).

## 2026-12-16 - the generated tree is always LF; `Dockerfile.build` listens on `$PORT`; `host.definition.json` of a generated `App` is read from the folder the build report names

Hosting proof on Render + Neon (2026-12-14 to 16). (1) `GeneratedLineEndingNormalizer` rewrites CRLF as LF in the text files under `npdev-generated/` just before the folder signature, so the same model gives the same bytes and signature on every machine (a Windows checkout used to put CRLF into 80 files, and a Git round trip with `autocrlf` then failed `StrictExecutionValidator`); regenerate apps to get the new bytes. (2) `Dockerfile.build`'s entrypoint is now `sh -c "exec java -jar app.jar --server.port=${PORT:-${SERVER_PORT}}"`, because an `ENV SERVER_PORT` outranks `application.properties` and the app ignored the port Render injects; the plain `Dockerfile` is unchanged. (3) `npdev host plan/deploy/export/guide --app <build>\App` follow `build-app-report.json` to the AppGen definition folder instead of writing `host.definition.json` inside `App`. (4) `hosting-targets.json`: `render-neon` carries `providerWakeMeasurement` (81 to 124 s on Render) next to the 247 s local `wakeMeasurement`; both show everywhere the label shows.

## 2026-12-13 - every target in `hosting-targets.json` carries `needsCard` and a `verification` block (date, sources, verified and unverified fields); Koyeb's sleep is 60 minutes, not 15

Hosting analysis step 4. Only the facts read on the provider's own pages were corrected: Koyeb's free instance sleeps after 1 hour and takes no custom scaling, a card is required at sign-up (US$ 29 hold, then the pro-rated plan), and Oracle Cloud Always Free is 2 OCPU and 12 GB with an idle-reclaim rule (the caveats say so). Everything else (Neon's free storage, TiDB's 5 GB, Render's size, sleep, card and plan) stays as it was and is listed under `unverified`. `npdev host plan --list-targets` adds `factsCheckedAt`, `factsAgeDays`, `factsStale`, `unverifiedFacts`, `factsNote` per target, and `host plan --target` prints a note when facts were never checked, are over 60 days old or include unconfirmed ones. The Manager does not show them yet.

## 2026-12-13 - new `npdev host export --app <dir> --out <folder>`; the self-building `Dockerfile.build` runs `sh ./gradlew`; `host deploy --help` stops naming `fly.toml`

A repository made straight from a generated app folder could not build on Render or Koyeb: the folder's `.gitignore` leaves out `libs/` and `npdev-generated/`, and `Dockerfile.build` needs both (hosting analysis H-2). `host export` copies an allowlist of the build inputs (Gradle files and wrapper, `src/`, `libs/npdev-runtime/`, `npdev-generated/`, `Dockerfile.build`, the target's manifest) into a clean folder with its own `.gitignore`, never `secrets/`, `data/`, `logs/`, `_ops/` or a `.env`/`SUPER_USER_KEY.txt` file; run again over the same folder it refreshes the tree and leaves `.git` alone. `Dockerfile.build` now says `RUN sh ./gradlew ...` because `git add` on Windows stores `gradlew` without its executable bit; an app generated earlier keeps `./gradlew` until it is regenerated. The `fly.toml` the help named (H-4) was never written by anything; there is no `fly` target.

## 2026-12-13 - a generated `render.yaml` asks for Render's `free` plan, not `starter`; the plan is `renderPlan` in `hosting-targets.json`

`render.yaml` wrote `plan: starter`, Render's PAID plan and its default, for targets described as free (hosting analysis H-1). The `render-neon` and `render-h2` targets now carry `renderPlan: "free"`; `npdev host deploy` and the generator both read it (a target that names none gets `free`). Twin-pair rule `render-plan-from-targets-json` pins the two JSON copies and both writers. An app generated before this keeps its old `render.yaml` until `npdev host deploy` (or a regeneration) rewrites it.

## 2026-12-13 - a generated app's `.gitignore` keeps `secrets/`, `data/`, `logs/`, the `.env` files and `SUPER_USER_KEY.txt` out of Git, and `npdev host check` gains `secrets-not-in-git`

The Render and Koyeb manuals make the person turn the generated folder into a Git repository, and the `.gitignore` copied from `NPDevRuntimeHost/.gitignore` did not exclude those paths: `git add -A` took `secrets/api-key.env` (hosting analysis H-3). The new check reads the folder's `.gitignore` and, inside a Git work tree, what Git already tracks or would add. A tracked secret, or a missing line on a repository-based target (`render-*`, `koyeb-*`), is a `fix` and blocks `npdev host share` and `npdev host deploy`; elsewhere a missing line is a `warn`. `npdev host check --fix` appends the missing lines to an app generated earlier; a secret Git already tracks is for the person to `git rm --cached` and rotate. Twin-pair rule `app-gitignore-keeps-secrets-out` pins the two copies of the lines.

## 2026-12-12 - `npdev pack workshop seed` loses `--day-budget-tokens`: no limit is per account, a limit is one user on one model

The 300k-tokens-a-day cap per account is gone. Before a pack spends, the seed asks `mockuper users quota --json` of the user who pays (every account, the master `seeder` included, runs as its own Mockuper user through `MOCKUPER_USER`; the `seed-accounts/<user>/` folders are no longer used) and waits for the next UTC day only when that user's usable models cannot take the pack. `--budget-tokens` (one pack) stays.

## 2026-12-11 - a flow's Java class may write only the concepts its flow declares in `metadata.affectedConcepts`; `npdev.runtime.flow-code.concept-allowlist` now defaults to `enforce` (REG-385 G8)

A save of a concept outside the flow's list is refused by the host with `FLOW_CTX_CONCEPT_NOT_ALLOWED`, before the concept gateway is asked; it used to be served and logged. The list is the flow's `metadata.affectedConcepts` (comma separated; `sideEffectConcept` counts too); a flow that declares neither gets one name derived from its id, which is rarely the concept the class writes. `NPDevSamples/flow-class-write-proof` and the WmsOffice sample now declare it, and the sample gained a negative control (`SaveLabelOutsideList`). `warn` stays available.

## 2026-12-10 - a flow's trusted Java class is admitted by the plugin source policy; the seven-import list and `TrustedJavaSourcePolicy` are gone (REG-385 S6b)

A flow class (`untrustedExtensionEntrypoint`) is now checked at generation by `PluginJavaSourcePolicy` in its flow-class mode: escapes by name (files, network, processes, threads, `System.exit`/`getenv`, `ClassLoader`, `MethodHandles` ...), the reflective roots (`getClass()` and every method that obtains a Class or ClassLoader, class literals, the `Class` type, handles, proxies) and a `package` line. A wildcard or third-party import, a static initializer and a `native`/`synchronized` method are no longer refused at generation (owner decision 2026-12-10); a class outside the worker's reduced classpath fails when the app compiles. The browser-AI relay keeps its own seven-import list as a paste-time check. The refusal message now starts `Forbidden plugin Java source use`.

## 2026-12-10 - `POST /api/flows/{flow}/execute` answers 404 for a flow bound to a Java class (REG-387)

A flow with `metadata.untrustedExtensionEntrypoint` has one route, `POST /generated/procedures/{flow}`. The flow API (`/api/flows/{flow}/execute`, `/api/v1/flows/{flow}/execute`) used to run the flow's placeholder step behind the `flow.execute` permission and answer it as if it were the flow's behaviour; it now answers 404 with a message naming the procedures route. A flow without a class is unchanged.

## 2026-12-10 - the success event of a trusted action is published by the system principal, and its payload names the caller (REG-386)

`GeneratedActionKernelRunner` published `eventNameOnSuccess` as the caller, so a caller whose roles lack the permission to publish events (a plain `USER`, `USER|CURATOR`) got `eventStatus: failed: ... 403 FORBIDDEN` for an action that had succeeded and stored its rows. It is now published as `ExecutionContext.system(<caller's tenant>)`, as a `runAs system` procedure does. The event envelope's actor is therefore the system principal for every caller, and the payload gained `actorId` (the person who ran the action). A flow that waits for this event sees the same event name, correlation id and payload keys plus `actorId`.

## 2026-12-10 - the verdict `level` names `QUALIFIED_ICP` / `QUALIFIED_EU` become `ICP_BRASIL_CHAIN` / `EU_QUALIFIED_CHAIN` (REG-384)

`SignatureVerdict.level` (and the constants `LEVEL_QUALIFIED_ICP` / `LEVEL_QUALIFIED_EU`, now `LEVEL_ICP_BRASIL_CHAIN` / `LEVEL_EU_QUALIFIED_CHAIN`) no longer sounds like a legal statement: the value says only that the chain ends at a root the operator filed in `trust/icp-brasil/` or `trust/eu/` and that the certificate carries the matching statement. `ADVANCED` and `SIMPLE` are unchanged. No codemod: the adapter has no users yet.

## 2026-12-10 - kernel: `SignedDocument` gains an optional `artifact`, and `signature-x509` signs a PDF as PAdES (REG-384 slice 5)

`com.npdev.kernel.ports.SignedDocument` has a tenth record component, `Map<String,Object> artifact` (the signed PDF: `contentBase64`, `contentType`), null for every signature but a PDF's and then absent from `toMap()`; the nine-argument constructor stays and `fromMap` ignores the member. `signature-x509` now writes a PAdES signature INTO a PDF (`algorithm` `PAdES-B-B/...` or `PAdES-B-T/...`, the signed file in `artifact`, `digest` the SHA-256 of the bytes the signature covers) when the document is a map with `contentType: application/pdf`, where slices 1-4 wrote a detached CMS over its bytes; `npdev.signature.pdf=detached` restores that form. `X509Settings` has a seventh component `pdf` (the shorter constructors stay) and `SignedDocument.EXTERNAL_PADES` (`PAdES-EMBEDDED`) is a new record for a PDF somebody else signed. No codemod: the adapter has no users yet.

## 2026-12-10 - `relay.codeFromBrowserAi` gains a fourth value, `java`, and its default is decided per machine (rung 4 S5)

With nothing set, the relay no longer answers a fixed `never`: it runs a real bubblewrap probe (the same checks as `PluginBwrapSandbox`) and the default is `all` on a Linux machine where it passes, `never` everywhere else (Windows, macOS, no bubblewrap, user namespaces restricted, probe timeout or error). The owner chose `all` (2026-12-10), which supersedes D-R4-10: the probe proves the Java worker is contained, not a page script (it runs in the visitor's browser), and a page script is still described in words and still needs its two confirmations. The new explicit value `java` accepts a Java class for a flow (`extensions/<Name>.java`) and not a page script; the f4 prompt for `java` carries the Java half of the `all` sentence only (`never`, `pages` and `all` prompts are byte-identical to before). A set-but-wrong value, and a settings file that exists but cannot be read, stay `never`. `npdev ai relay code-mode` now prints the machine default and the probe result (`--json`: `default`, `sandboxProbe`), accepts `--set java`, and the ingest result's `code.mode` enum gains `java`. The Java-class confirmation text no longer says the class "runs on the app's server": it says it runs in a separate process and, on a machine whose probe did not pass, warns to use it only in test apps. See `docs/reference/PLUGIN_SANDBOX.md`.

## 2026-12-10 - a flow's trusted class runs ONLY in the sandboxed worker; `flow-code.isolation=off` and the in-process path are gone (rung 4 S6)

A flow's trusted-source class (`untrustedExtensionEntrypoint`) no longer has an in-process mode: `GeneratedActionDescriptor` carries no handler (the registry names the capability as data, `flow-code-refs.json` names the class), the generated `GeneratedActionCapabilityAdapter` has one constructor `(ConceptGateway, FlowCodeHost)` and, with no worker host, fails closed (`GENERATED_ACTION_FLOW_CODE_HOST_MISSING`); `FlowCodeIsolationMode` is deleted and `FlowCodeBootGate.check(String)` replaces `parseMode`/`check(mode, ...)`. `npdev.runtime.flow-code.isolation` is retired: unset or `child` boot, a stale `off` refuses the boot (`B30:flow_code_in_process_removed`, replacing `B30:flow_code_in_process_in_prod`), any other value too (`B30:flow_code_isolation_mode_invalid`); an app that declares flow code but has no worker pool refuses (`B30:flow_code_pool_missing`). `application-prod.properties` no longer sets the property. `run-behavior-probes.ps1` loses `-FlowCodeIsolation` (the `flow-class-write-proof` probe always runs in the worker). A dev app with flow code now boots the worker pool (`npdev.runtime.plugin-ipc-pool.size`, default 2) instead of calling the class in its own JVM; the author's source does not change. The class's package is unchanged (`com.npdev.generated.trusted`); the plan's move to `com.npdev.generated.plugin.flowcode` was not done. See `docs/reference/PLUGIN_SANDBOX.md`.

## 2026-12-10 — a flow class's writes carry the caller's recorded roles; one run's records are capped (rung 4 S4)

A flow's trusted class that saves through the generated `GeneratedActionCapabilityAdapter` is now judged against the roles the kernel recorded for the caller (`actorRoles` in the flow state, REG-338) instead of a fixed `USER`, in `off` and `child` alike: a write rule such as `$user.roles.contains('CURATOR')` that used to refuse every flow-class write now serves a caller who has the role (a flow whose state has no `actorRoles` is unchanged). New property `npdev.runtime.flow-code.max-records-per-invocation` (default 10000): the records one `child` run may save, summed over its callbacks; a larger call is refused whole (`FLOW_CTX_RECORD_LIMIT`). See `docs/reference/PLUGIN_SANDBOX.md`.

## 2026-12-10 — a flow's trusted class runs in the sandboxed pool in `prod`; `flow-code.isolation` is `off|child` (rung 4 S3.5)

`npdev.runtime.flow-code.isolation` accepts `off` or `child`; any other value refuses the boot (`B30:flow_code_isolation_mode_invalid`). Unset is `off` (the class runs in the app JVM, as before) and `child` in the `prod` profile, where `off` with flow code present is refused (`B30:flow_code_in_process_in_prod`) and a host without bubblewrap, a ceiling mechanism and configured ceilings refuses to boot the app (`B30:plugin_sandbox_required_unavailable`). In `child` the class changes data only through the host's `saveMany` callback; a failure after a save is reported PERMANENT and not retried. See `docs/reference/PLUGIN_SANDBOX.md`.

## 2026-12-10 — the plugin pool enforces a hard deadline, an acquire timeout and a 16 MiB frame cap (rung 4 S3.0)

An invocation that runs past `npdev.runtime.plugin-ipc-pool.invoke-timeout-ms` (default 30000) now has its worker process killed and fails with `PLUGIN_EXECUTION_TIMEOUT` (before, it ran until the host gave up waiting and kept the worker); a call that finds no idle worker within `npdev.runtime.plugin-ipc-pool.acquire-timeout-ms` (default 5000) fails with `PLUGIN_POOL_EXHAUSTED` instead of waiting without bound; an IPC frame over 16 MiB is refused (`PLUGIN_IPC_FRAME_TOO_LARGE`). Java migration hooks run on the same pool, one batch of 500 rows per call, so a batch must finish within the invoke timeout. See `docs/reference/PLUGIN_SANDBOX.md`.

## 2026-12-10 — `plugin-ipc-pool.sandbox` is `off|auto|required`; `on` is gone (rung 4 S2)

`npdev.runtime.plugin-ipc-pool.sandbox` accepts only `off`, `auto` or `required`; the old `on` (and any other value) now refuses the boot (`B30:plugin_sandbox_mode_invalid`) instead of silently meaning on. Unset is `auto` (degrade with a WARNING) and `required` in the `prod` profile, where `off`/`auto` are refused and a host without bubblewrap, a ceiling mechanism and configured ceilings refuses to boot an app that mounts plugin code (`B30:plugin_sandbox_required_unavailable`) -- so a `prod` Docker app with plugin code does not boot until a container sandbox exists. See `docs/reference/PLUGIN_SANDBOX.md`.

## 2026-12-10 — Linux plugin sandbox is bubblewrap (rung 4 S1)

The plugin child's OS network/filesystem sandbox on Linux now needs the `bubblewrap` package and unprivileged user namespaces (`apt install bubblewrap`); the old `systemd-run --scope --property=PrivateNetwork` form never launched, so no host had a working sandbox before. Without bubblewrap the app still starts and logs a WARNING. Memory/CPU ceilings are unchanged. See `docs/reference/PLUGIN_SANDBOX.md`.

## 2026-12-10 — sandbox review D14 (F1, F1b, F3, F6): trusted flow classes, plugin child environment, browser-AI web files

A flow's trusted Java class (`untrustedExtensionEntrypoint`) is now refused at generation when it calls any of `getClass`, `getClassLoader`, `loadClass`, `forName`, `getMethod(s)`, `getDeclaredMethod(s)`, `getField(s)`, `getDeclaredField(s)`, `getConstructor(s)`, `setAccessible`, `invoke*`, `getRuntime`, `getCallerClass`, names a class literal (`X.class`), `StackWalker`, `Module`, `MethodHandle`, `Proxy` and similar (a bare `getClass()` used to slip through), and the generator writes `npdev/plugin-bytecode/trusted-owned-classes.txt` so `PluginBytecodeBootGate` refuses to boot an app whose trusted class bytecode references a forbidden owner (`B30:plugin_bytecode_violation:`). A plugin child process no longer inherits the host environment (allowlist: `PATH`, `SystemRoot`, temp dirs, locale, ...). A web file the browser-AI relay wrote (`browser-ai-code.json`: js/mjs/html/svg) is served with a Content-Security-Policy (`BrowserAiWebCspFilter`, listing `npdev/browser-ai-web-files.txt`): no inline script, same-origin connections only; hand-written pages are untouched. Needs `scripts/runtimehost/sync-runtimehost-libs.ps1 -BuildLocalJars` before regenerating an app.

## 2026-12-10 — generated apps: `npdev/concept-trace.json` and the model map's "What it becomes" view

Every generated app gains `src/main/resources/npdev/concept-trace.json` (`npdev-concept-trace.v1`, `ConceptTraceEmitter`, written after the provenance index and before the folder signature): per concept, its routes, the files generated for it with the generator step that wrote each, and its users from the semantic graph. `GET /api/admin/model-map/concept-trace` serves it (ADMIN/SUPERUSER only), and `/model-map` gains a "What it becomes" view (`static/npdev-model-map/concept-trace.js`) plus that button on each concept's panel. `window.NPDevModelMap` gains `addPanelAction(spec)` and `api`. A determinism snapshot or file list of a generated app now has one more file.

## 2026-12-10 — business UI list (F3): a single reference column has its own filter, the reference combobox

A single (N:1/1:1) reference column now shows a filter under "Filters" even though its manifest `filterable` flag stays false (that flag also feeds the server's free-text and global search, where an id has no place): the control is the form's reference combobox without Browse, its operators are `=` / `≠`, and picking a record sends `where=<field>:eq:<id>`; the active-filter summary shows the record's label. A routine that counted filter controls per row now finds one more per reference column.

## 2026-12-10 — business UI (F8, F10): recents belong to the signed-in account, and Home lists the records you opened

With an account signed in, the shell's recent screens move from the browser-wide `localStorage` key `npdev.shell.recentItems` (now removed on first use) to `npdev.offline.v1:recent:<tenant>|<actor>`, and the records opened in the detail view are kept under `npdev.offline.v1:recentRecords:<tenant>|<actor>` (concept, id and the label the detail showed, at most 10). Both are wiped at sign-out and when a different account signs in, like the offline cache. Home shows the records under "Records you opened"; clicking one reads it again from the server. An app with no account keeps the old browser-wide key and has no record list.

## 2026-12-10 — business UI form (F11, REG-372): a `linkWithoutRead` reference can take a pasted id

A single reference declaring `reference.linkWithoutRead` now carries `linkWithoutRead: true` in the generated UI manifest (only that field: other manifests are byte-identical). The form keeps the picker and adds "Paste an id instead" (`panels.form.linkByIdToggle`), which swaps it for a text box under the same field name; when `/api/me/permissions` says the account may not list the target at all, the field is that box from the start.

## 2026-12-10 — business UI (F2): reference select / multiselect / image-select list every option up to 1,000

These widgets asked for `size=200` and the CRUD controller serves at most 100, so every list past 100 options was cut in silence. They now page through `fetchReferenceOptionRows` (pages of 100, up to 1,000 rows) and say "Showing the first N of T" when the list is longer.

## 2026-12-10 — experiences (F4): a reference field on a `form` screen is a choice of the target's records

`screens[].fieldMeta.<field>.reference = {endpoint, valueField, displayField}` (plus `linkWithoutRead` when declared) is emitted for a single reference; the experience form renders a `<select>` of the target's records (up to 500, sorted by the display field) and falls back to an id box with a note when the list is refused. The experience client budget in `check-experience-client.py` rises from 120 to 122 KB.

## 2026-12-10 — generated apps (F5e): an error Tomcat answers by itself shows the app's own error page

`com.finalexec.config.BrandedErrorPageConfig` installs `BrandedErrorReportValve` as the embedded Tomcat host's error report valve: a request refused before Spring sees it (e.g. `/%00`) now gets `static/error/4xx.html` (or `404.html` / `5xx.html`) instead of Tomcat's "HTTP Status 400 – Bad Request" page, with no server name and no exception report.

## 2026-12-10 — Store catalogue (F12): built from the packs the generator found, also in isolated runtimes

`PackCatalogEmitter.emit` takes the platform packs directory `GeneratorMain` already resolved (CWD, then `--runtimeHostTemplate`), so an app generated from AppGen's isolated generator-runtime lists the built-in packs in its Store instead of `discoverable: false` and an empty list.

## 2026-12-09 — named queries: a value that does not fit a declared `integer`/`decimal`/`boolean` parameter is a 400

`NamedQueryBinding.bind` (the `/api/queries/{name}` endpoint and list-report documents) now refuses `?top=abc` for an `integer` parameter (also `decimal`/`number` for non-numbers and `boolean` for anything but true/false) with `400 "Query parameter 'top' must be a whole number."`; before, coercion was by shape only, the text stayed a string and the request failed later in the store as a 500. `string`, `date`, `uuid` and other declared types keep the shape rule.

## 2026-12-09 — workbench page: a refused read (other 4xx) says "This could not be loaded", like the shell

The workbench page's own `renderReadFailure` answered every non-403/401 failure with `shell.state.readFailed` ("Try again in a moment"); a 4xx other than 401/403 now shows `shell.state.readRejected`, as the shell's state helper does. The two copies are pinned by twin-pair rule `workbench-read-failure-twin`.

## 2026-12-09 — business UI list (T3): column filters sit behind a "Filters" button

The per-column filter row of a record list is `hidden` until the toolbar's `.column-filters-toggle` button (catalogue id `app.filter.columnFilters`, "Filters"/"Filtros") is pressed. A browser routine or test that types into a column filter must click that button first.

## 2026-12-09 — business UI (T4): dates in the list and the detail follow the person's language

Date and date-time values in a record list and in the detail view are formatted with `Intl.DateTimeFormat` in the language in force (`NPDevI18n.language()`), no longer as the stored ISO text. A routine that matched the raw `2026-12-09` text in a cell must match the formatted value or read the cell's data attribute instead.

## 2026-12-09 — business UI (C2): enum status badges use one class set chosen by `badgeHint`

An enum option with a `badgeHint` renders as `span.enum-badge.enum-badge--<tone>` (`positive`, `negative`, `warning`, `info`, `neutral`, chosen by `badgeTone`) plus `badge-<hint-slug>`; the earlier ad-hoc colour classes are gone. Custom CSS that styled a badge by its old class must target `.enum-badge--<tone>`.

## 2026-12-09 — auth pages (C5): sign-in, change-password, reset-password, invite-user and security share one themed style

Those five pages no longer carry their own colours: they use the shared `body.npa` block of `/np-page.css` and the theme tokens, so they follow the app theme and "Auto" follows the operating system's dark mode. Per-page `<style>` colour overrides written against the old markup no longer apply.

## 2026-12-09 — peripheral pages (LOTE 3): the app-tree page follows the app theme, and the verification and widget-catalogue pages are translated

The app-tree page lost its own dark default and the `npdev-tree-theme` `localStorage` key: it uses the app's theme and Display choice like every other page. The verification and widget-catalogue pages now read their texts from the i18n catalogue (`verification.*`, `widgetcatalog.*`) and show in Portuguese when that is the language in force; a routine that matched their English labels on a Portuguese app must match the translated text. The tools in `englishOnlyDeveloperTools` (`scripts/policy/ui-i18n-policy.json`, e.g. model authoring and the app tree) stay English.

## 2026-12-09 — kernel: `SignatureCapability` is implemented and its Java signature is typed

`com.npdev.kernel.ports.SignatureCapability` (`Object sign(Object)` / `Object verify(Object)`, a reserved placeholder with no implementer) is now `SignedDocument sign(SignatureRequest)` / `SignatureVerdict verify(Object, SignedDocument, String)`, and the catalogue contract's argument/result names are `sign(document, signer) -> signature`, `verify(document, signature) -> verdict` (were `document -> signedDocument`, `signedDocument -> verificationResult`). Nothing implemented or called the old shape. The new adapter `signature-inproc` (capability `signature`) is registered in both plugin manifests and both binding files (REG-383).

## 2026-12-09 — business UI: a datetime field is shown in the person's local time and saved as a UTC instant

The create/edit form's `datetime-local` box now receives the stored instant converted to the browser's local time (`datetimeLocalValue` in `views/form-inputs.js`; before, the raw `...Z` value was rejected by the browser and the box showed EMPTY, so saving the form could lose or change the date). On submit a changed value is sent as a UTC instant (`toISOString()`, `...Z`); an untouched box resends the stored text exactly. A NEW value typed in the browser is therefore stored as the person's instant; before, the zone-less text was read in the SERVER's zone by `JdbcBusinessConceptStore.parseDateTime`. A script or test that posted or compared zone-less datetime text from the business UI must expect a `Z` instant. Guard: `BusinessUiEmitterPlaceholderDatetimeTest.aStoredDatetimeRoundTrips`.

## 2026-12-09 — kernel: the unimplemented `FiscalCapability` port is deleted

The kernel port `com.npdev.kernel.ports.FiscalCapability` (`generateXml`, `sign`, `transmit`, `queryStatus`) and its registration in `CapabilityContractCatalog.withBuiltIns()` are gone: nothing implemented or called it, and its presence implied the platform ships fiscal-document emission, which it does not. Fiscal emission belongs in a pack or a capability plugin. Code that looked up `"FiscalCapability"` in the catalogue now gets "Capability contract not found". `SignatureCapability` stays, marked RESERVED (no implementation yet, REG-383).

## 2026-12-09 — business UI grid (N4): a list can be shown as cards above 768 px (a Cards toggle), the card layout is one class-driven rule set instead of a phone-only media query, and the CSV-import preview box is keyboard-reachable

The card layout of a record list (`td::before` labels, the first field as the bold title, the Id muted, the select checkbox in the corner) is no longer written inside `@media (max-width: 768px)`: its rules hang off `:where(.concept-panel.as-cards) .records ...` (the same specificity as before), and the page script (`applyGridLayout`) sets `as-cards` on the concept panel when the viewport is at most 768 px (`NARROW_GRID_QUERY`; the page re-renders when the breakpoint is crossed) or when the person chose cards. A new toolbar button `.layout-toggle` (ids `app.views.cards`, `app.views.cardsHint`; `aria-pressed`; not offered on a phone) sits beside Filters, and the choice is kept per concept in `localStorage` `npdev.businessUi.layout.<Concept>` (`cards` or `table`). Above 768 px the cards form a grid (`repeat(auto-fill, minmax(260px, 1fr))`, 16 px of side padding, equal-height cards per row with the row actions at the foot). In cards the select-all row is a full-width bar on the panel surface (it was a grey chip with a stub of underline) and a pressed Cards toggle has a tinted fill. A theme or script that overrode the card rules inside a phone media query, or relied on them being absent from a wide screen, must target `.concept-panel.as-cards`; in cards the column headers, the per-column filter row and the Filters button are hidden, as they already were on a phone. In the same sweep the scrolling preview box of the CSV import dialog and of the bulk-action result (`.import-preview-wrap`) became a focusable `role=region` with an `aria-label` (ids `panels.csv.previewRegion`, `panels.bulk.resultsRegion`; axe `scrollable-region-focusable`). Guards: `ResponsiveShellGridFormWorkbenchTest.cardLayoutIsOneClassDrivenRuleSetWithAWideScreenChoice`, `BusinessUiEmitterSelectionToolsTest.everyScrollingPreviewBoxIsKeyboardReachableAndNamed`.

## 2026-12-09 — peripheral pages (LOTE 3 sweep, N1 slice 3): the widget-catalogue demo controls, the model-authoring selects and the verification page's status columns are accessible, and the `lookup` catalogue text describes the Browse picker

Every native demo control on `/widget-catalog.html` is created by one helper (`demoInput`) that sets its `aria-label` from the new catalogue id `widgetcatalog.demo.inputLabel` (axe `label`: 16 unnamed controls before), so a control added later cannot forget its name. In `/model-authoring.html` the field-row type select and the two selects the `reference` kind adds (`.np-field-type`, `.np-ref-target`, `.np-ref-display`) are named through `nameControl()` (ids `modelauthoring.common.fieldType`, `.referenceTarget`, `.referenceDisplay`; axe `select-name`). In `/verification.html` the status columns are `<h2>` under the page's `<h1>` instead of `<h3>` (axe `heading-order`); their CSS selector is now `.npp .vf-col h2`, so a script or theme that matched `.vf-col h3` must follow. The `lookup` entry of the widget catalogue (`FieldWidgetDefaults`, the data behind `widget-catalog.json` and `/widget-catalog.html`) now reads "Search-as-you-type picker with a Browse dialog for a single reference field." instead of "Search-dialog picker for a single reference field." (N1 slice 3). Guards: `WidgetCatalogueEmitterTest.everyDemoControlIsCreatedByTheHelperThatNamesIt`, `ModelAuthoringEmitterTest.everySelectTheScriptCreatesIsNamedForScreenReaders`, `test_verification_panel_headings_never_skip_a_level`.

## 2026-12-09 — shell gadgets (REG-381, REG-382): a donut legend entry is a plain `<li>` with the drill-down button INSIDE it; the donut ring is named; a gadget query is fetched once per landing

In the shell's donut gadget (`shell.js`, the right rail and the Home dashboard) the legend `<li class="npdev-shell-gadget-legend-item">` no longer carries `role="button"`, `tabindex="0"`, `aria-label="View {concept}"`, `title` or the click/keydown handlers (axe `list` and `aria-allowed-role`): they moved to a new `<span class="npdev-shell-gadget-legend-link">` that holds the swatch and the text inside the `<li>`, so a browser routine that selected or clicked `li[role=button]` or `.npdev-shell-gadget-legend-item[aria-label=...]` must target `.npdev-shell-gadget-legend-link` (the `li` keeps `data-label`/`data-value`); the donut `<svg role="img" data-chart="donut">` gains `aria-label` from the new catalogue id `shell.gadgets.donutName` ("Donut chart: {title}" / "Gráfico de rosca: {title}"). A gadget's query result is now shared per request URL (in flight and for 10 s after it settled), a burst of rail repaints is one paint (deferred to a microtask, so `NPDevShell.applyGuidePage`/`setContext` no longer redraw the rail synchronously), and `NPDevShell.invalidateGadgets()` (new) drops the shared results; `NPDevShell.api` writes, the business UI's request seam after a successful write, and each Home visit call it, so a page that changes data by its own `fetch` and then repaints within 10 s should call `NPDevShell.invalidateGadgets()` first.

## 2026-12-09 — UI focus, viewport and disabled buttons (C3, A11-3): a disabled button is drawn with tokens instead of 55% opacity; every page uses the one outline focus ring; full-height layouts pair 100vh with 100dvh

`button:disabled` (plain, `.primary`, `.danger`, hover included) is now opaque, muted text on a sunken token surface with a dashed border (light 5.35:1, dark 5.89:1), so a theme that relied on the faded accent of a disabled primary button sees a neutral one. The widget catalogue's toggle and the operator console `/npdev-ui/` draw focus with the shell's `outline: 2px solid var(--np-focus)` ring (the toggle no longer uses the `--np-focus-ring` box-shadow). `np-page.css` (`.npp`), the operator console, the Display panel on a phone and the agent-link page add `100dvh` after `100vh`. The auth pages' error/ok banner text is pulled 30% toward `--np-text` (4.5:1 in dark) and the saved-view `<select>` is named by its "View:" text. No codemod (pre-users).

## 2026-12-09 — business UI detail dialog (T9): the one-record detail leads with the record's name and Edit/Delete, opens on Close, puts the Id row last and lays rows in two columns from 900 px

The one-record detail (`openDetails`: the grid's View button, a row click, Home "Recent", board and calendar) now starts with `.details-header` (`h4.details-name` + `.details-actions` with Edit when the role may `update` and Delete when it may `delete` and the row's delete hint allows it), its content carries `.details-record`, and the Id row (`.detail-row-id`) moves from first to last, small and muted, label and value on one line. Initial focus is the dialog's Close button (before: the first focusable control of the content). From 900 px the dialog is up to 920 px wide with two columns of rows. "Open selected" (`.details-many`) is unchanged. A routine that expected the Id row first, or pressed Enter on opening the detail, must adapt. No DSL keyword, endpoint or schema change. No codemod (pre-users).

## 2026-12-09 — business UI reference fields (N1): a single reference field is a combobox (type to search, pick from a list, Browse... beside it) instead of a grey read-only box with a Browse button

The visible box of a `reference` field (and of `widget: autocomplete` on a reference, which is now the same control without the Browse button) is an editable `role=combobox` (`.lookup-display`, white and text-cursor, no longer read-only or grey) with a list under it (`.ref-popup` > `.ref-listbox` > `.ref-option`; in the flow inside a dialog and on a phone). Typing searches the target with `where=<displayField>:contains:<text>` (first 20 rows, footer "Showing 20 of N") instead of loading the target, the last five picks of the signed-in person are offered as "Recent" (`localStorage` `npdev.offline.v1:recent:*`, wiped at sign-out and on a change of person, not offered for a field with a picker filter), Escape closes only the list while it is open. The hidden id input, `.lookup-control`/`.lookup-display`/`.lookup-clear`/`.lookup-browse` and the Browse dialog (`.picker-dialog`) are unchanged, so a routine that clicks `.lookup-browse` still works; one that typed into the old read-only box, or looked for `.autocomplete-suggestion` on a reference field, must use the combobox (the ENUM autocomplete keeps the old markup and `.autocomplete-*` CSS). 13 new `panels.form.ref*`/`browseAria`/`comboAria` catalogue ids (en and pt). Slice 2: the Browse dialog searches exactly as the combobox does (`where=<displayField>:contains:<text>` first, the free-text `filter` only as the fallback, so a target over 1,000 rows is searched whole), its search box starts with the text typed in the combobox, a truncated list ends with `.picker-footer` "Showing {shown} of {total}…", and a pick returns the focus to the combobox instead of the Browse button. No DSL keyword, endpoint or schema change. No codemod (pre-users).

## 2026-12-09 — back-office landing (N2): a Home screen is the first screen when the app pins no `admin.defaultRoute`

The business UI gains a Home screen (`views/home.js`, route `#concept-__home__`, the first link of the menu): one tile per screen the account can open with its record count, a "Needs your attention" block (open human tasks, screens that failed to load) and "Recent". For an account that can open at least two screens, and when neither a URL hash nor `admin.defaultRoute` decides it, Home is now the landing (before: the first concept), so a model that relied on its first concept opening must pin `admin.defaultRoute` or open the screen by hash; the shell-scenario routines are pinned by `dsl-conformance-max`'s own `defaultRoute`. No DSL keyword, no endpoint. No codemod (pre-users).

## 2026-12-09 — default theme refresh (C4): radius 6 -> 8 px with a derived radius scale, two elevation levels, a tinted page-header band, derived table-head colours; dark theme values apply on `:root` only (REG-380)

`npdev-default.json` `shape.radius` is 8 (theme version 1.1.0, `fontUi` = the shell's `--np-font`); in `shell.css` `--np-radius-sm`/`-lg` are now derived from `--np-radius` (x 0.5 / x 1.25), `--np-elev-sm`/`--np-elev-lg` have new values (visible in dark; `flat`/`bevel` themes switch them off), `--np-grid-head-bg`/`-text` are `color-mix` formulas and `--np-page-head-bg` is new; the dark token values are declared on `:root[data-np-theme="dark"]` only, so an app `/theme.css` that targeted `body[data-np-theme="dark"]` must target `:root[data-np-theme="dark"]`. A concept page's title row gets a tint (`--np-page-head-bg`, the accent at 6% over the surface) and is 20 px / 600, table heads are 12.5 px, numbers are tabular; the active sidebar link's label is pulled toward the body text (AA); the toggle's off track and an unrated star use `--np-border-strong`; the graph/image-select blue `#2f6fed` is the accent; the floating panels drawn by `shell.js` and the collaboration bell use `--np-elev-lg` and the radius scale, and the experience pages' `.card`/`.panel`/`.widget` use `--np-radius-lg`/`--np-elev-sm`. No codemod (pre-users).

## 2026-12-09 — business UI top bar: the clock and the loose Change password / Security / Invite user / Sign out links are replaced by ONE account menu (avatar), and grids get a rows-per-page choice and a jump-to-page box

The signed-in top bar shows an avatar button (`.npdev-usermenu-trigger`, `shell.userMenu.label`) instead of the live clock and the identity links; its panel holds Signed in as, Change password / Security / Invite user (jwt only, as before), Language, Appearance (the Display panel, embedded) and Sign out (`.npdev-shell-logout`, now inside the panel, so a browser routine must open the menu first). `.npdev-shell-clock` and `updateClock` are gone; `NPDevShell.placeLocaleSwitch` places the language select. Table-view grids add a `Rows per page` select (10/20/50/100, remembered per concept in `localStorage`) and a `Page N of M` box (`app.pager.*`). The `i18n-pt-verify` and `theme-switch-verify` browser routines open the account menu first.

## 2026-12-08 — shell menu: the platform's own entries now sit in a shut "Administration" group, and the app's own menu groups collapse

The always-open `NPDev` sidebar header is replaced by one collapsible group, `Administration` (`shell.nav.administration`), holding the admin concepts, Store, Box Inspector, Promotion, Executions and Model map; it starts SHUT (opening it is remembered in `localStorage["npdev.shell.openedGroups"]`) and opens by itself when it holds the current page, and the Data, Panels and `appShell.navigation` groups can now be collapsed too (they start open; `npdev.shell.collapsedGroups`). Labels and `href`s are unchanged, but a shut group's links are not displayed, so a browser routine that clicks one of these entries by its label (or looks for the `NPDev` header) must open the group first or navigate by `href`/hash. No codemod: pre-users.

## 2026-12-08 — business UI lists: the default order is now natural (newest date first) instead of by Id, and a UUID Id column starts hidden

`list.defaultSort` in `generated-ui-manifest.json` was always the Id ascending; it is now the concept's own `ui.defaultSort` when declared, else its date/datetime field newest first (created-like, then updated-like, then the first declared), else its display-label field A-Z, else the Id; and `list.defaultColumns` now also leaves out a generated UUID `id` (the Columns toggle, always offered and remembered per concept in the browser, brings it back; a string or number key stays). A browser routine, probe or test that reads the first row of a list or its Id cell must sort or filter explicitly. No codemod: pre-users.

## 2026-12-08 — generated apps: `app-tree.json`, `app-tree-v2.json` and `app-files.json` need the Super user key and carry no machine path (REG-375)

The three static files behind `app-tree.html`, `app-tree-v2.html` and `agent-prompter.html` hold the content of every file of the app's definition and used to be served without any login; the app now answers 403 `app_source_requires_super_user_key` unless the request carries a live `X-Super-User-Key` (ADMIN is not enough). The tree pages read the key the Control Panel keeps in `localStorage["npdev.controlpanel.key"]` and show a "Super user key needed" card when it is missing; the Agent Prompter sends the key typed in memory, and the Check button upgrades its context from names only (`info.json`) to the full model. The files no longer carry an absolute machine path: `$schema` becomes `schemas/...` and `root`/`outputRoot` values become `<local-path>/<last segment>`, in the "Export all" ZIP too. `verification.json` no longer names the builder's `_ops` folder either (`subject.root` is null, item descriptions say `_ops\<script>`).

## 2026-12-08 — business UI: a sign-in card replaces the permanent API Key field, the status line shows only errors, and the Display menu is on by default

A business UI without a valid key now shows one centred sign-in card (`#apiKey` lives there; Sign out is how a key is changed) instead of an `API Key` field on every screen and a red "session expired" line; jwt apps get a link to their login page. The status strip is a dismissible error banner only ("X loaded." and other non-errors reach screen readers through a live region; feedback of an action is a toast). `ui.a11y.menu` now defaults to `true` (reverses D7 of 2026-11-03) and the Display menu gains Appearance (Auto / Light / Dark), which wins over the app's and a GuidePage's mode; set it `false` to hide the menu. Read failures everywhere (lists, declared panels, admin panels, gadgets, workbench, detail sections, pickers) share one state: 403 = no retry, 401 = sign in, other = Try again. No codemod: pre-users.

## 2026-12-07 — AI catalogue: providers say whether they train on prompts, `kilo` is called only as the alias `kilo-auto/free` and only with synthetic data, and a generated app's `/v3/api-docs` needs ADMIN

Every catalogue provider has `trainsOnPrompts` (`true` | `false` | `"unknown"`, unknown counts as true; `ai providers` and the Manager KEYS tab show it, and a chain that reaches a provider that may train warns). `kilo` lists ONE model, the alias `kilo-auto/free` (its concrete `:free` ids rotate without notice), declared in `freeModels` so it is not billed as paid, with `dataUse: "synthetic-only"`: only the `bench` feature, or a direct call that passes `--synthetic-data`, may reach it, and `ai complete` records the model that answered as `resolvedModel`. A keyless hosted provider MUST say `dataUse: "synthetic-only"` and no other feature may be bound to it (`semantic_errors`). The generated `OpenApiController` answers `/v3/api-docs` 401 without a credential and 403 to a non-ADMIN role unless `npdev.api.docs.public=true` (env `NPDEV_API_DOCS_PUBLIC`); `npdev.api.docs.enabled` still switches it off. No codemod: pre-users.

## 2026-12-07 — "profile" now means a TYPE of user: the old profile (provider + model + effort) is a **preset**; users belong to a profile or to none

`npdev ai profiles` (provider + model + effort) is now `npdev ai presets`, and `--profile` of `ai complete|test|generate-routine` is `--preset`; the catalogue/overlay section `profiles` is `presets` (`ai-providers.json`, `ai.json`, `schemas/ai/ai-config.schema.json`), `AiConfig.profile()` is `preset()`, the usage log and call results say `preset`. `npdev ai profiles` now lists the TYPES of user (pack, app, check, seed, ...: purpose + AI roles) and `npdev ai users` the users attached to one (a generic user has none): `users assign|unassign|email|mode` became `profiles assign|unassign` and `users set --email|--profile|--generic|--mode`; the file is `users.json` (`npdev-users.v2`, env `NPDEV_USERS_FILE`; was `user-profiles.json`, `NPDEV_USER_PROFILES`) and the module `npdev_users`. A role belongs to a profile and every user of that profile pays for it in turn. The model fields named `profile` (`externalAi.prompts[]`, `agentAccess.assistant`) still name a preset: renaming a DSL keyword is a separate change. No codemod: pre-users.

## 2026-12-06 — user profiles hold roles: `prompter`, `scrap-assistant`, `review`, `tester`, `bench` now use per-profile keys

Four profiles (`pack-builder`, `app-builder`, `checker`, `seeder`) exist, and each of the first three holds roles (`npdev ai users report`). A call for a role runs with that profile's keys; until a key is stored for it (`npdev ai users key <profile> <provider>`) the call stops, so run `npdev ai users unassign <role>` to go back to the main key. `npdev ai usage --by user`, `npdev ai users report [--key-hint]` and `npdev ai users email` (a per-profile e-mail label, refused when two profiles share one) are new; the fallback chains of the `fast` and `deep` profiles now continue to Z.ai, Mistral and OpenRouter, and a chain target the user has no key for is skipped.

## 2026-12-06 — AI catalogue: `cerebras` is now `kind: paid` (its free tier ended), and `zai`, `cohere`, `kilo` are new

`npdev ai` refuses a Cerebras call without a paid opt-in, and its default model is `gpt-oss-120b` (`llama-3.3-70b` is no longer in its model list); a generated app that names `cerebras` still validates and is billed. New shipped providers: `zai` (free Flash models, key needed, app vendor), `cohere` (trial key, developer tools only), `kilo` (no key, `:free` models, developer tools only), plus the profiles `fast-zai` and `keyless`, which no binding uses.

## 2026-12-06 — a `rollups[]` target field that is `required` without a `default` is now a validation error

Such a model was valid before and every create of the concept answered 422 `required(<field>)` (the platform keeps a rollup target, so the client's value never reaches the rules). Add `"default": 0` to the field or drop `required`; the shipped packs and samples already carry the default (0 models in the corpus were affected).

## 2026-12-05 — `reference.linkWithoutRead` together with `reference.via` is now a validation error (REG-372)

A model that declared both on one reference field was valid before and is rejected now (a business-key anchor is enumerable and returns no label, so the flag only turned the field into a key-existence oracle, and the in-memory and JDBC engines disagreed on it); remove the flag or reference the target by id; this repo's corpus, the packs of the workshop and the apps of AppGen have none.

## 2026-12-04 — new optional `reference.linkWithoutRead` (REG-372, additive, reopens the label oracle on opt-in fields)

A single reference field may declare `"linkWithoutRead": true`: its writer may then point it at a row of the target that the writer cannot read, which the strict-read rule of 2026-11-30 (REG-336) otherwise refuses with `422 bond_target_not_found`. Tenant and existence are still checked and the writer still sees only the target's label through `/_labels`. Off by default; the schema rejects nothing already valid, and a `multiple` reference carrying it fails validation. Each use reopens the write-then-label oracle for that one field, so the author opts in per field. Needed by the live-tracking, consent-lgpd and lgpd-retention workshop packs.

## 2026-12-02 — standalone model-map pages keep their scripts compressed (REG-370)

`npdev model-map bake` and the page's own **Share as page** now write one deflate-raw + base64 payload for every script but `npdev-i18n.js` and `strings.js` (about 0.7 MB instead of 1.7 MB), unpacked in the browser by the new `static/npdev-model-map/packed-loader.js` with `DecompressionStream` (Chrome and Edge 103, Firefox 113, Safari 16.4); an older browser shows a message instead of the map. `npdev model-map bake --plain` keeps the readable page. An app generated before the loader existed is baked plain. No model change.

## 2026-12-01 — restoring a soft-deleted row is now judged by the delete rule, and the grid hides a Delete the server would refuse (REG-365, REG-366, security tightening)

`POST /api/<concept>/{id}/restore` of a kernel-controlled soft-delete concept now goes through the concept gateway: the `concept.delete` permission, then `access.delete` (else `access.write`) on the STORED, deleted row; a caller the rule refuses gets `403 ROW_SCOPE_DENIED` where the coarse permission alone used to bring the row back (a live or missing row still answers 404). New ports: `ConceptStore.findDeletedById` (default empty, forwarded by every decorator), `ConceptGateway.restore` (fail-closed default) and `ConceptGateway.canDelete` (a hint, default true); new route `GET /api/concepts/_can?concept=<Concept>&ids=...`; the generated UI manifest gains `deleteRuled: true` on a concept that declares `access.delete` (absent otherwise, so other manifests are unchanged) and the grid does not render Delete on a row the route answers false. No model change and no codemod.

## 2026-12-01 — new optional `access.delete` on a concept (REG-364, additive)

A concept may now declare `access.delete`, a row rule judged on the STORED row when a delete (hard or soft) is attempted, so the role that may move a row into a final state no longer has to be able to delete it. Absent, `access.write` governs deletes exactly as before, and the canonical JSON of a model without it is byte-identical. The validator warns when a child that guards itself with `access.delete` (or a `parentField` write rule) sits under `onDelete: cascade`/`nullify`, because the database bypasses the child's rules. No codemod (pre-users).

## 2026-12-01 — a create or update by a caller who may not write is refused 403 BEFORE any unique, invariant or bond-target answer (REG-363, security fix)

Generated CRUD now evaluates the concept's `access.write` row and field rules first (`authorizeWriteScope`, a validate-only `ConceptGateway.authorizeFlowWrite`), ahead of the bond-target, invariant and unique checks. A caller who may not write used to be answered 409 `unique_integrity_failed` (or 422) when the value already existed, which told them it existed; they now get 403. A caller who may write sees exactly what they saw before. No model change is needed.

## 2026-11-30 — setting a reference to a target the writer cannot read is now refused (REG-336, security fix)

A generated-CRUD create or update that sets a reference field to a NEW value, where the target concept declares `access.read`, now requires the writer to be able to read that target (`ConceptGateway.read`: tenant, `access.read`, field visibility, on the reference's own anchor incl. `via`); otherwise `422 bond_target_not_found`, the same answer a nonexistent id gets. It closed the write-then-label oracle of `/api/concepts/_labels` (a Lot writer pointing `warehouse` at any known Warehouse id to read its label). Re-sending the stored value, a target without `access.read`, a built-in target, seeding and in-process callers with no actor keep the old tenant + existence check. `GeneratedCrudRuntimeSupport.enforceBondTargetTenant` gained a four-argument form taking the stored record; the generated service's update passes it.

## 2026-11-30 — `/api/concepts/{concept}/page`, `/export.csv` and `/batch` now check the caller's role (security fix)

These routes talked to the concept gateway directly and the gateway's own evaluator is allow-all, so any signed-in role could list, export, change or delete a concept that declares no role-bearing `access.read`/`access.write` -- found live: a plain app role listed `identity::Credential` (`passwordHash`), `identity::User` and `identity::UserSession` through `/page`. They now call `checkCrudPermission` first (`LIST` for page and export, `UPDATE` / `DELETE` for the batch routes, once before the per-row loop): 403 and an audit row for a denied role, 401 without a context, 503 if the gate bean is absent. `ConceptQueryController` lost its two-argument constructor so no caller can leave the gate out. In-process readers (`GatewayConceptReads`, `GlobalSearchService`, panels) still use the allow-all evaluator and are a separate follow-up.

## 2026-11-30 — anyone who may read a record now sees the display label of what its references point at, even without read access to the target (REG-336)

A new route `GET /api/concepts/_labels?from=<Source>.<field>&ids=...` answers the target's display label only, gated by read access to the SOURCE concept (built-in concepts excluded); the generated UI's reference manifest gains `reference.sourceConcept` / `sourceField` (ordinary concept fields only, not aggregate parts), and `loadReferenceLabel` asks the route when the target's own GET answers 403 or 404 instead of showing `<missing: id>` or the raw id. The label cache key now includes the field's display rules. No model keyword changed; see `docs/UI_CONTRACT.md`.

## 2026-11-25 — a generated form no longer offers the fields the platform keeps, an H2 datetime always reads back in UTC, and the shell logo is the app name (REG-360)

A `derivedExpression` field and the target of a concept `rollups[]` entry are now `readOnly` in the generated manifest (the id already was), so the create and edit forms, the CSV import and the bulk edit no longer offer them as inputs; lists and detail views still show them. `H2Dialect.readValue` and `SqlServerDialect.readValue` respell every `OffsetDateTime` read from H2 or a `DATETIMEOFFSET` in UTC: they had kept the offset the row was written with, so one list mixed `...Z` and `...-03:00` and the single-record read disagreed with both; a client that compared the strings must compare the instants. The top-bar logo of a generated app is `manifest.appName` (it was whichever page was open when the shell mounted). The ride-hailing sample's `fareFor` rounds to a whole cent and its reference fields declare `previewFields`.

## 2026-11-24 — 5 more keywords left the model language, and a pack scope may now sit in front of the app's root scope (REG-359)

`autoPanel.name`, `autoPanel.concept` and `autoPanel.aggregate` (a screen's `admin` block never carried them: the screen supplies the name and the concept) and `transactionHooks.onCommit` / `transactionHooks.onValidate` (a screen-side spelling of the pre-commit and post-commit hooks that the concept-level `composition.onValidate` / `composition.onCommit` always overrode) are gone from the schema (all four mirrors), `JsonModelParser`, the compiled model and its writers; a model that still writes one is refused with `property '<x>' is not defined in the schema`. No model in this repo or in AppGen used them; write the hooks on the root concept's `composition`. `frozenCount` 718 -> 713. Also: a pack's `propertyScopes` entry that has a `from` is now inserted in front of the app's own root scope (the one with no `from`) instead of after it, which the root-last ordering rule used to refuse; and `pack:signature` became verifiable: the signed digest is `PackSigningDigest` (the pack tree with `pack.json` canonical and its `signature` member removed), `pack add|update` now verifies a LOCAL pack's signature too (it used to skip them), and `gradlew :NPDevContract:dsl:packSign` signs a pack directory in place.

## 2026-11-22 — 40 keywords left the model language: synonyms, words nothing acted on, and an unreachable definition

The schema (all four `model.schema.json` mirrors), `JsonModelParser`, the compiled model and its writers no longer know them; a model that still writes one is refused with `property '<x>' is not defined in the schema`. **Synonyms, write the right-hand word:** `field.ref` -> `reference`; `field.values`, `schemaObject.values` and `schemaObject.enum` -> `enumValues`; `schemaObject.pattern` -> `regex`; invariant `expression` -> `expr` and invariant `rule` (the one-line text form) -> `type`+`fields` or `expr`; `lifecycleTransition.requires` -> `requiredPayload`; `referenceDefinition.defaultFilterBehavior` -> `defaultFilter`; step `phase` -> `checkpoint`; step `payload` -> `from`; step `delayMinutes`/`delayMs` -> `delaySeconds`; flow `schedule` -> `trigger.schedule`; `capabilityPolicy.idempotencyKey` -> `idempotencyKeyField`; enum option `displayLabel` -> `label`, `help` -> `description`, `iconHint` -> `icon`, `badgeHint` -> `badge` (the served metadata keeps the names `iconHint`/`badgeHint`); an `awaitEvent` step no longer accepts `event` in place of `awaitEvent`. **Accepted by the schema, acted on by nothing (removed):** `actionMetadata.successMessage`/`failureHint`/`inputFormHint`, `capabilityOperation.sideEffects`, `capabilityAuth.scopes`, `event.payloadSchemaRef` (the parser silently dropped it), `presentationMetadata.pickerType`/`filterPreset`/`allowInlineCreate`/`advanced`/`helpText`/`examples`, `referenceDefinition.lookupFields`. **Unreachable, removed:** the `generatedActionDescriptor` definition (8 words no author could write). Proposed as synonyms but kept after reading the code: `flow.startEndpoint` (selects the flows registered in the generated trusted-flow registry) and `workbenchAction.applyTo` (appends a row; `afterAction` cannot, the expression language has no list append). The repo's own corpus, the AppGen apps and the tests were migrated in the same change (no codemod, owner rule 2026-11-12); `dsl-keyword-budget.json` frozenCount 758 -> 718.

## 2026-11-21 — the built-in packs moved to the screens format and were republished to the public NPR under new MAJOR versions (D-1 follow-up)

Removing `autoPanels` (D-1) is BREAKING for the pack publish gate, so the public NPR now serves approvals 3.0.0, contacts 2.0.0, helpdesk 3.0.0, inventory 3.0.0, leave 3.0.0, products 2.0.0, purchasing 3.0.0, sales 3.0.0 and tracing 2.0.0 (project-tracker-demo 1.0.1 for its `dslVersion`); the old tags still resolve but fail the current schema. A pack that imports contacts or products now declares `^2.0`. The sample copies under `NPDevSamples/*/Input/packs/` and the three `npdev.lock` files (dom-sales, dom-inventory, dom-purchasing) moved with them.

## 2026-11-21 — the root `backOffice` key (and a pack's `backOffice`) is gone: declare an `experiences[]` entry with an `admin` block (D-1, phase 4)

The back office is `{"name": "admin", "admin": {locale, strings, defaultRoute, navigation, pages}}` in `experiences[]` (not a role experience: no `for`/`home`/`navigation`/`device`/`theme`; at most one per model). A pack or fragment declares only `pages` in its own admin entry (lifted and qualified `pack::Page`, as before). `JsonModelParser` and `ModelSourceResolver` refuse the removed key naming the replacement (`LEGACY_BACKOFFICE_ROOT_KEY`); `python NPDevCli/dsl_v2_migration.py` moves it (it also folds the older `appShell`/`guidePages`/`settings`, so the one-off appShell/guidePages codemod was deleted). `experiences[].backOffice` (the boolean link) is unchanged and the compiled model is identical.

## 2026-11-21 — the root `panels[]` key is gone: declare a `kind: "custom"` screen with a `panel` block (D-1, phase 3)

A `panels[]` entry is now a `screens[]` entry: `{"name": <panel name>, "kind": "custom", "panel": {route, title, dataSources, layout, fieldBindings, visibility, enabledWhen, actions, explainability, metadata, guidePage, uid}}`. `name` lives on the screen and `panel` must not repeat it; a screen with `panel` is served at its own route and is not an experience navigation target. A model or pack that still has a root `panels` key is refused (LEGACY_PANELS_ROOT_KEY) with the replacement spelled out. Compiled panels are unchanged (the compiled model and generated manifests still carry a root `panels` array). The DSL-coverage detectors read panels through `screens[].panel`. `backOffice` is not touched yet (phase 4).

## 2026-11-21 — the root `autoPanels[]` key is gone: a `screens[]` entry's `admin` block replaces it (D-1, phases 1 and 2)

An `autoPanels[]` entry is now a `screens[]` entry: `{"name", "kind": "list" (a concept's generated pages) or "workbench" (an aggregate's workbench), "concept" (the concept, or the aggregate root), "admin": {route, surfaces, selection, detail, transaction, prompt, metadata}}`. `name` (default: the concept or aggregate name) and `concept` live on the screen, and `admin` must not repeat them or `aggregate`; a screen WITHOUT `admin` is an ordinary experience screen, so an entry with nothing else still needs `"admin": {}`. The old root key is refused (before schema validation) with the replacement spelled out, in models and in packs. Compiled panels are identical for every sample, built-in pack and AppGen app (compared model by model); the only compiled difference is that an unnamed autoPanel now carries its defaulted name. A pack's admin screen is pack-qualified like the autoPanel it replaced, an admin screen may use any non-empty name (the tracing pack's "Trace Viewer"), the `/x/` experience client never serves an admin screen, and an experience's `home`/`navigation` may not name one. The tracing pack is 1.0.4 (its content changed), republished to the local pack repo; `NPDevSamples/pigmentampas` and its lock follow. The other built-in packs changed content under the same version: republish before relying on the published NPR tags. `panels[]` and `backOffice` are not touched yet (phases 3 and 4). Also: a `specializes` chain longer than two links now warns and suggests facets (`augments`) (D-3); the relay briefing narrows the pack catalog to the packs that fit the request and carries the reuse directive (D-8).

## 2026-11-21 — experience screens show people-words, not field names (labels, enum values, icons)

`ExperienceEmitter` no longer sends the raw field name as `fieldMeta.<field>.label` when the model declares no `ui.label`; the client humanizes the name instead (`riderAccount` -> "Rider account"; an authored `label` still wins). A stored enum value in a badge, board column, dashboard chart bar or form select is shown the way a person reads it (`NO_DRIVER` -> "No driver", only for SHOUTING_SNAKE values; the stored value is unchanged). Navigation icons are one SVG set (`iconNode`: car, clock, list, bell, user, chart, map, home, plus, star, search, settings, board) instead of mixed emoji and text glyphs; an unknown icon name still falls back to the label's first letter. `check-experience-client.py` allows the SVG namespace URI as the one exact `http://` literal. `NPDevSamples/ride-hailing` `rides-all` columns gained business labels.

## 2026-11-21 — `extends` is gone: a concept says `specializes`, a pack says `augments` (D-2)

`extends` meant two things (an alias of `specializes` on a concept; "adds fields to another pack's concept" on a pack) and now means nothing. `concepts[].extends` is removed from the four `model.schema.json` mirrors and refused by `JsonModelParser` with `LEGACY_CONCEPT_EXTENDS` (rename it to `specializes`); `pack.extends` is renamed `augments` in both `pack.schema.json` copies (`{pack, concept}`, unchanged shape), `ModelSourceResolver.loadPackJson` refuses the old key naming the new one, and `PackExtensionComposer` reads only `augments` (the `metadata.extends` convention is dropped too). One slot fewer (keyword budget 760 → 759). Own corpus migrated: `dsl-conformance-max` (`PromotedWidgetCatalogEntry`), the `p10-extension-pack` probe, the dsl/generator test fixtures; `ConceptAst`/`EntityAst` still carry a now-always-null `extendsName` constructor parameter (internal, a later cleanup).

## 2026-11-21 — a concept field may omit `type`: its name decides (`fieldConventions[]`)

A field with no `type` takes it from the first `fieldConventions[]` rule matching its NAME (`{"match":"*Dt","defaults":{"type":"date"}}`); `match` is an exact name or a camelCase ending (`*Name` matches `clientName`, not `hasToRename`). Rules come from the model, then its packs, then the built-in `conventions-basic` (`name`/`*Name` = string(50), `*Dt` = date, `*Dtt` = datetime, always active, lowest priority). A field that declares a `type` is untouched; a typeless field no rule matches is a composition error. `type` is no longer `required` in `$defs/field` (all four `model.schema.json` mirrors; both `pack.schema.json` copies gain `fieldConventions`) and the array is consumed by `FieldConventionExpansion` at the end of `ModelSourceResolver.resolveRoot`, so the compiled model, the canonical JSON and the generator are unchanged. Own corpus: `ShelfLayout.name`, `regionCode`, `legacyCode` (dsl-conformance-max) and `driverName`, `zoneName` (ride-hailing) now omit `type`; the two string-typed names take the built-in `maxLength: 50`.

## 2026-11-20 — a Portuguese app is Portuguese everywhere, and every platform text has an id (REG-349)

`backOffice.locale: pt*` (or the visitor's choice in the language switch) now translates the whole generated UI, not 11 shell strings: ~940 platform texts are catalogue ids in `NPDevGenerator/generator/src/main/resources/npdev-i18n/` (English default, Portuguese with accents); pages call `NPDevI18n.t(id, english, vars)` from the new `static/npdev-i18n.js`. `PlatformStrings` Portuguese texts were corrected ("Conectado como", "Não autenticado", "Segurança", "Painéis"); the change-password page that was in accent-less Portuguese is English by default; `experience/board.js` `NO_VALUE` is now `noValue()`. English text is unchanged except plurals ("1 row") and the workbench default action label ("Recalculate"). No migration needed.

## 2026-11-20 — a generated app's `/` opens the Business UI, not the Operator UI (REG-344)

With `UI_GENERATE_BUSINESS_UI` on (the default), `/` redirects to `/npdev-business-ui/`; the Operator UI stays at `/npdev-ui/`. The Business UI also accepts its API key from a `#npdev-key=<key>` fragment (stored like the API Key field, then wiped from the address bar), which is how the Manager now opens an app already signed in. Regenerate an app to get it.

## 2026-11-19 — the top-level `procedures[]` array and its schema family are gone; every procedure is a flow (REG-342)

`procedures[]` and the `$defs` `procedure`, `procedureVariable` and `procedureStep` are removed from the four `model.schema.json` mirrors, both `pack.schema.json` copies and `model-fragment.schema.json` (`procedureParameter`, still used by `queries[].parameters`, is renamed `queryParameter`). `ModelAst`/`CompiledModel` lose the positional constructor parameter and `getProcedures()`; `ProcedureAst`, `ProcedureStepAst`, `ProcedureVariableAst`, `CompiledProcedure*`, `GeneratedActionDescriptorAst`/`CompiledGeneratedActionDescriptorSpec` and `ComputeValueOperandValidation` are deleted. `JsonModelParser` refuses a model that still carries the root key with `LEGACY_PROCEDURES_ROOT_KEY` ("rewrite each procedure as a flow"). A panel/hook/aggregate `procedure` reference now names a flow only. A hash-pinned Java class binds to a flow (`flows[].metadata.untrustedExtensionEntrypoint`, manifest entry kind `flow`); the manifest kind `procedure` is refused. The runtime metadata `procedures` catalog (`/api/admin/runtime/metadata/procedures`, `procedures.manifest.json`, `catalogs.procedures`) is removed, so the metadata index lists 12 catalogs. `npdev add procedure`, `npdev migrate procedure-args-order` and `npdev-cli list-procedures` are removed. `Normalize-AiContract.ps1` maps an `ai-model.v1` procedure to a flow of the same name. The kernel's concept-step executor (`com.npdev.kernel.procedures`) stays: flows run their concept steps through it. The keyword budget fell 802 -> 757. No codemod (pre-users).

## 2026-11-18 — a hash-pinned Java class binds to a flow, not a procedure (REG-342, option A)

`flows[]` gained `metadata` (today only `untrustedExtensionEntrypoint`, the same shape a panel or procedure already had). A flow that names an extension is implemented by that hash-pinned Java class; its declared steps stay as the schema-required placeholder. The sibling `untrusted-extension-manifest.json` entry for it has `kind: "flow"` and `runtimeBinding: "flow:<name>"`; its `requiredRole` comes from the manifest entry (a flow has no `permissionRequirements`). The manifest kind `procedure` and `procedures[]` itself still work until the rest of the procedure family is retired (REG-342). WmsOffice and WmsOfficePackTest (AppGen) were migrated: their two trusted procedures are now flows, their `customCapabilities` are in `capabilities[]`, and the stale `trusted-source-manifest.json` (a file the generator never read) was folded into the live `untrusted-extension-manifest.json`.

## 2026-11-18 — a capability operation with a typed object `input` takes exactly one argument (FORM P4-T5, typed contract)

The validator now checks every `capabilityCall` against the operation's declared contract: when the operation's `input` is an object schema, the step must pass exactly one argument (`args: ["$input"]`, or the single-payload `input` shorthand). Zero or several arguments are refused with "declares a typed object input". All 13 call sites in the corpus already complied.

## 2026-11-18 — `customCapabilities` is merged into `capabilities` (FORM P4-T5, REG-342 prerequisite)

`customCapabilities` was only ever an alias of `capabilities[]` (the parser fed both into one list). It is gone from every schema (model, model-fragment, pack) and from the parser; a model that still carries it is refused with `LEGACY_CUSTOM_CAPABILITIES_ROOT_KEY` and the sentence "move every entry into `capabilities`". No new keyword: `adapter: "plugin:*"` already marks a code capability. The keyword budget went down by one slot (802 -> 801). This repo's own models (pigmentampas, lib-probe, p7-plugin-controller, the notification pack and its proof copy) were migrated in the same commit.

## 2026-11-18 — one step engine: the procedure executor keeps only the concept steps; `npdev run-procedure` / `debug-procedure` are gone (FORM P3-T7)

`procedures[]` are declarative stubs for trusted Java code (every executable procedure became a flow in P3-T5c), so nothing at runtime ran their steps, yet `DefaultProcedureExecutor` still carried a second copy of if / forEach / return / saveConcept / callCapability / publishEvent / mapValue / computeValue. Those are deleted: the executor is now the single implementation of `set`, `readConcept`, `listConcepts`, `runQuery`, `deleteConcept`, `map` (select forms) and `updateConcept`'s patch, which the flow engine calls per step. `ProcedureStepType` shrinks to those eight values and `ProcedureStep` to the 12 fields they read; `DefaultProcedureExecutor` and `ProcedureRunner` lose the capability-dispatcher / event-bus / procedure-registry constructor arguments. The CLI commands `run-procedure` and `debug-procedure` are removed (`list-procedures` stays; run a flow with `execute`). Kernel behaviour for flows is unchanged (behaviour probes and ride-hailing acceptance re-run); tests that only covered the deleted step types were removed.

## 2026-11-18 — root `aggregates[]` is gone; an aggregate is its root concept's `composition` (FORM P5-T9e)

The top-level `aggregates` key is removed (all four `model.schema.json` mirrors, both `pack.schema.json` copies, `model-fragment.schema.json`; `$defs/aggregate` becomes `$defs/composition`) and replaced by `concepts[].composition {collections, invariants, balances, onValidate, onCommit, metadata}` on the ROOT concept. The aggregate's name IS the concept's name: every `"aggregate": "OrderAggregate"` reference (autoPanels, document screens, agentAccess exposures, gadgets) becomes `"aggregate": "Order"`, and the runtime address `/api/v1/runtime/aggregate/{name}` takes the concept name. A concept has at most one composition (two aggregates on one root, or a name that differs from the root, no longer exist). A pack contributes a composition inside its own concept, qualified with it (`pack::Concept`, collections' `concept` rewritten). The compiled aggregate IR and the runtime are unchanged; the parser refuses a root `aggregates` naming the replacement; `python NPDevCli/aggregates_to_composition_codemod.py --root <dir> [--apply]` migrates a tree (also a root concept declared in a `$ref` concept file). Corpus migrated: `dsl-conformance-max`, `pigmentampas`, `f6-showcase`, AppGen `WmsOffice`, `WmsOfficePackTest`, `docwire-r57-proof`, `payment-webhook-rehearsal`, `simple-product-h2local`; behavior probes and `studio.html` re-pointed to the concept names.

## 2026-11-18 — root `settings` is gone; `locale` and `strings` live in the optional root `backOffice` (FORM P5-T9g)

The top-level `settings` key is removed (all four `model.schema.json` mirrors) and its `locale` and `strings` become `backOffice.locale` and `backOffice.strings` (same closed string-id catalogue; independent of experiences and roles, so an app with no roles can still translate its shell). `settings.ui.pageRows` and `settings.ui.dateFormat` were parsed and serialised but read by nothing, and are deleted with no replacement (the canonical `settings.ui` object is gone from the compiled IR; use a `properties[]` entry for a page size or date format). The parser refuses a root `settings` naming the replacement; the one-off appShell/guidePages codemod (deleted in D-1 phase 4; `NPDevCli/dsl_v2_migration.py` does the move now) also moved it (into an existing `backOffice` when there is one). Corpus migrated: `dsl-conformance-max`, `pigmentampas`, AppGen `WmsOffice`, `WmsOfficePackTest`.

## 2026-11-18 — root `appShell` and `guidePages[]` are gone; one optional root `backOffice` replaces them (FORM P5-T9c)

The top-level `appShell` and `guidePages` keys are removed (all four `model.schema.json` mirrors, `model-fragment.schema.json`, both `pack.schema.json` copies) and replaced by one OPTIONAL root `backOffice: {defaultRoute?, navigation?[], pages?[]}` (same entries as before, independent of experiences and roles; omit it and the shell derives its menu and shows the built-in guide pages exactly as today); `experiences[].backOffice` stays a boolean link. A pack/fragment/context declares its pages as a pack-level `backOffice: {pages}` (still qualified `pack::Page`; own pages first, then each pack's, in the composed root `backOffice.pages`). The compiled `appShell`/`guidePages` IR is unchanged; the parser refuses the old keys naming the replacement; the one-off appShell/guidePages codemod (deleted in D-1 phase 4; `NPDevCli/dsl_v2_migration.py` does the move now) migrated a tree (the new member takes the old `appShell` position). Corpus migrated: `dsl-conformance-max`, `pigmentampas`, the three `labeling` packs, and AppGen `WmsOffice`, `WmsOfficePackTest`, `simple-user-registry-h2local`.

## 2026-11-17 — root `documents[]` is gone; a document is a `screens[]` entry of kind `document` (FORM P5-T9b)

The top-level `documents` array is removed (all four `model.schema.json` mirrors and `$defs.document`, `model-fragment.schema.json`, both `pack.schema.json` copies, `ModelSourceResolver.MODEL_ARRAY_KEYS`, `NPDevCli`'s Python twin, the parser/AST/resolver threading); the parser refuses it naming the replacement. A document is now `{"name", "kind": "document", "concept", "title", "pageSize", "marginMm", "metadata", "aggregate", "bands", "logo"}` in `screens[]`; a multi-record report adds `"report": true` (the old `kind: "list"`), `"printColumns"` (the old `columns`, which a screen caps at 7 and a printed report is not), `"query"`, `"groupBy"`, `"subtotals"`, `"grandTotal"`. The document keeps its name, so `/api/documents/{name}/render.pdf|csv` and the back office's "Download PDF/CSV" toolbar are unchanged: `ModelCompiler` compiles each document screen into exactly the same compiled `documents` entry as before (proved byte-identical on all four corpus models). `dsl-conformance-max`, `pigmentampas`, `superuser-admin-console` and `AppGen/apps/docwire-r57-proof` were migrated with `NPDevCli/documents_to_screens_codemod.py` (dry run by default). The experience client renders a document screen as a card with PDF/CSV download buttons.

## 2026-11-17 — root `selectors[]` is gone; a selector is a `screens[]` entry of kind `picker` (FORM P5-T9a)

The top-level `selectors` array is removed (all four `model.schema.json` mirrors, `model-fragment.schema.json`, both `pack.schema.json` copies, `ModelSourceResolver.MODEL_ARRAY_KEYS`, `NPDevCli`'s Python twin, the parser/AST/resolver threading); the parser refuses it naming the replacement. A selector is now `{"name", "kind": "picker", "concept", "multiSelect", "filters", "columns", "returnMapping", "orderBy", "where"}` in `screens[]` (`filter` became `where`; `metadata` has no counterpart), `picker.selectorRef` keeps naming it, `ModelCompiler` expands it into the same picker panel as before, and screen names may now start with an uppercase letter. `dsl-conformance-max` was migrated with `NPDevCli/selectors_to_picker_codemod.py` (dry run by default).

## 2026-11-17 — `dslVersion` is `3.0.0` (FORM P3, unified vocabulary)

`dslVersion` (model and pack roots) is now `3.0.0`; `1.0.0` is rejected by the parser, `ExpressionValidation`, `model.schema.json` (4 mirrors) and `pack.schema.json` (2 copies). `ModelAst.DEFAULT_DSL_VERSION` is the single source for the Java side, `DSL_MODEL_FORMAT_VERSION` for the CLI. `schemaVersion` stays `1.0.0` (a different number). No codemod (pre-users): every `dslVersion` in this repo and in `AppGen/apps` was rewritten in place; an old model fails with `Unsupported dslVersion '1.0.0'`.

## 2026-11-17 — root `bindings[]` is gone; an adapter is `capabilities[].adapter` (FORM P3-T9, D15)

The top-level `bindings` array is removed (all four `model.schema.json` mirrors, `model-fragment.schema.json`, both `pack.schema.json` copies, `CapabilityBindingAst`, `ModelAst`, `ModelResolver`, `ResolvedModelCanonicalJson`, the pack composer's `MODEL_ARRAY_KEYS`, `ConceptValidation.validateBindings`; `JsonModelParser` refuses the key with `LEGACY_BINDINGS_ROOT_KEY`). The three deployment defaults are generated by `ModelCompiler`: `persistence` -> `repository` (a persisting flow), `eventBus` -> `inproc` (an app with events or flows), each `NotificationCapability` -> `notification-inproc`. Any other adapter (`plugin:*`, `http-connector`, `externalAi`, `fileStore`, `notify`, `mail-smtp`, `geo-inproc`, `webhook-*`...) is a field on the capability itself, `capabilities[].adapter`; a binding to a capability the model never declared becomes `{name, adapter}`. `config.json` gained an optional `adapters` object (`{capability: adapter}`, in all three `config.schema.json` copies) read by `GeneratorMain` and passed to `ModelCompiler.compile(ast, overrides)`: it overrides a derived binding for one deployment. A model may NOT pin a default (the concept-map note about a validator warning is dropped). `CompiledModel.bindings` and the compiled-model JSON `bindings` stay as a derived product, so the runtime and emitters are unchanged. Corpus migrated (91 files: every tracked model and fragment, both `Models` trees, `AppGen/apps`) plus the inline models in ~35 Java tests, the scale-model synthesiser, the untrusted-extension proof and the AI-contract normaliser.

## 2026-11-16 — root `webhooks[]` is gone; an inbound door is `capabilities[].inbound` (FORM P3-T10)

The top-level `webhooks` array is removed (all four `model.schema.json` mirrors, both `pack.schema.json` copies, `WebhookAst`, the parser, the pack composer's `MODEL_ARRAY_KEYS` and its `eventName` rewrite, `ModelAst`, `ModelResolver`; `JsonModelParser` refuses the key with `LEGACY_WEBHOOKS_ROOT_KEY`). A door is now the `inbound` block of the capability it serves: `{path?, hmacSecretEnvVar?, eventName?, fieldMapping?, idempotencyKey?, signature?}`. `source` became `path` (default: the capability name; REQUIRED when the capability is pack-qualified, because the URL a provider posts to never depends on pack composition); `hmacSecretEnvVar` defaults to `NPDEV_WEBHOOK_<PATH upper-cased, - as _>_SECRET`; `stripe-v1` defaults its header to `Stripe-Signature`. `startFlow` is gone: the flow a door starts is declared on the flow as `trigger: {webhook: <capability name>}`, at most one flow per door (fan out with `inbound.eventName` plus flows whose trigger is an event). The compiled model and the runtime are unchanged (`CompiledModel.webhooks`, `WebhookInboundController`); `ModelCompiler` derives that list from the capabilities and rewrites a flow's `trigger.webhook` to the door's path. Corpus migrated: `dsl-conformance-max`, `ride-hailing`, `payment-webhook-rehearsal`.

## 2026-11-16 — root `ruleProfiles[]` is gone (FORM P3-T11 scope, owner decision 2026-11-15)

The top-level `ruleProfiles` array is removed (schemas, both `pack.schema.json` copies, `model-fragment.schema.json`, `compiled-model.schema.json`, `RuleProfileAst`/`CompiledRuleProfile`, the parser/compiler/resolver/canonical writer+reader, `PackValidation.validateRuleProfiles`, the pack composer pass-throughs, the CLI lists). It was parsed and name-checked but never read by the kernel or RuntimeHost, and its six names (`always`, `interactive`, `headless`, `query`, `beforeCommit`, `afterCommit`) are a fixed Java enum (`ConceptRuleProfile`, kept as trace labels) that never selected which invariants run, so no runtime behaviour is lost. A model that still carries the key is refused with `LEGACY_RULE_PROFILES_ROOT_KEY` ("delete root `ruleProfiles`"). The 11 corpus models that declared it were cleaned. `ModelAst`/`CompiledModel` lose the positional constructor parameter. No codemod (pre-users).

## 2026-11-16 — root `fragments[]` is gone; any array entry may be `{"$ref": "file.json"}` (FORM P3-T11)

The top-level `fragments` array (and its metadata merge) is removed from the resolver, the four `model.schema.json` mirrors and the CLI composer; a model that still carries it is refused with `LEGACY_FRAGMENTS_ROOT_KEY`. Split a model by putting a `$ref` entry in the array itself (`"concepts": [{"$ref": "concepts/billing.json"}]`): when the file is an object holding an array of that same name the whole array is spliced in at that place, otherwise the file is one entry, and nested `$ref` entries inside the included file resolve relative to it (a cycle through several files is refused). A fragment file's own `metadata` is no longer merged into the model (move anything wanted to the root `metadata`). Pack fragments (`pack.json`) are unchanged. `dsl-conformance-max` and AppGen `npdev_split_model_sample_app` migrated. No codemod (pre-users).

## 2026-11-16 — root `model` is gone (use `namespace`) and root `contexts` is renamed `modules` (FORM P3-T11)

The top-level `model` key (a legacy alias of `namespace`) is removed from the parser, the four `model.schema.json` mirrors and the CLI; a model that still carries it is refused with `LEGACY_MODEL_ROOT_KEY` ("rename root `model` to `namespace`"). The top-level `contexts` array is renamed `modules` (same entries: `{name, $ref, physicallyIsolate}`; schemas, parser, resolver, `model-fragment.schema.json`, CLI, coverage scripts, `dsl-conformance-max`, AppGen `pack-sample`); a model that still carries `contexts` is refused with `LEGACY_CONTEXTS_ROOT_KEY`. The compiled canonical JSON still names the registry `contexts` internally (not authoring vocabulary). No codemod (pre-users).

## 2026-11-16 — orchestration rules are gone; an event-triggered flow replaces them (FORM P3-T5c stage 6b)

The top-level `orchestrations[]` / `orchestrationRules[]` arrays (and the `orchestrationRule`/`orchestrationTrigger`/`orchestrationAction` schema defs, in all four `model.schema.json` mirrors, both `pack.schema.json` copies and `model-fragment.schema.json`) are removed, with the whole runtime behind them (`CrudOrchestrationSupport`, `crud/orchestration/*`, `OrchestrationExecutionRegistry`, `OrchestrationValidation`, `OrchestrationAst`/`CompiledOrchestration*`, the `orchestrationAction` metadata entries, the `GeneratedCrudRuntimeSupport` constructors' `OrchestrationExecutionRegistry` parameter, `withOrchestrationFallbackTenant`/`withOrchestrationCapabilityDispatcher`/`reloadOrchestrationSubscribers`). A model that still declares either key is refused. Write the rule as a flow instead: `{"name": "X", "trigger": {"event": "E", "condition": "$event.status == 'Done'"}, "steps": [...]}` — `createConcept`, `capabilityCall` and `scheduleEvent` steps replace the actions; `FlowEventTriggerService` runs it once per event id. `ScheduledEventRecord` and the shared subject helpers moved to `crud/scheduling` (`EventSubjectSupport`); the `npdev_scheduled_event.orchestration_name` column keeps its name (it carries the flow name). The `dsl_v2_migration` orchestration codemods and the `orchestration*` desire-path fixes are removed with the feature.

## 2026-11-16 — `callProcedure` is gone; a name that was a procedure runs as the flow of that name (FORM P3-T5c stage 6a)

The `callProcedure` flow step and the `procedureCall`/`callProcedure` procedure steps are removed (kernel `CALL_PROCEDURE`, `CallProcedureStep`, the `flowStep.procedure` and `procedureStep.procedure` keys, the schema enum entries); use `callFlow`. `ProcedureRunner` runs a name as the flow of that name only (it no longer builds procedure definitions from `procedures[]`), a `generatedAction` naming a declared flow becomes a `callFlow`, and `KernelRunner.withProcedureExecutor` no longer takes a procedure registry. `procedures[]` stays only for the packaged untrusted-extension procedures.

## 2026-11-15 — flow vocabulary keys for the procedure/orchestration merge (FORM P3-T5c stage 2)

`flowStep` gains `select` (a `map` step's object: field to literal-or-`$ref`; with `collection` + `itemKey` it builds one per item, a list), `set` + `id` + `createIfMissing` (an `updateConcept` step that names the row and the fields instead of taking an `input`, run as the procedure `patchConcept`), `errorTarget` (a `capabilityCall` failure becomes a value) and `ifExists: skip` (a `createConcept` unique conflict is skipped); `flow` gains `description` and its `concept` becomes optional (a concept-less flow names a `scope` on each concept step). **Breaking:** a `set` step's `value` is now ONE expression, evaluated strictly (a text literal is quoted: `'text'`; a typo in a `$ref` fails the step), and a `runAs: system` flow must be `expose: internal` (or event/schedule/webhook triggered). dsl-conformance-max follows: its two literal `set` values are quoted and `OneFlowDeleteOrderAsSystem` is internal behind the public `OneFlowDeleteOrderViaSystemFlow`. Flow state may now hold null values.

## 2026-11-15 — flows gain `trigger`, `expose`, `runAs` and the concept steps (FORM P3-T5a/b)

`flows[]` accepts `trigger` (`"api"` or one of `{event, condition}`, `{schedule:{cron,tenantScope}}`, `{webhook}`; a `trigger.schedule` is folded into the flow's `schedule`, and declaring both is refused), `expose` (`api|ui|internal`) and `runAs` (`caller|system`); `flowStep.type` gains `set`, `readConcept`, `deleteConcept`, `listConcepts`, `runQuery`, `callFlow` with keys `id`, `query`, `params`, `flow` (`set` writes to `output`, expression in `value`). They are parsed, validated and written to the canonical JSON only when non-default; the flow engine runs the six steps by delegating to the procedure-step implementations, `callFlow` starts another flow synchronously, `runAs: system` elevates every step, and an `expose: ui` or `internal` flow has no public POST (`/api/flows/{name}/execute` answers 404, the OpenAPI document omits it). Event triggers run the flow on the event (`FlowEventTriggerService`) and webhook triggers on each verified delivery (`WebhookInboundController`), both as the system principal (P3-T5c); `trigger.webhook` must now name a declared `webhooks[].source`. Nothing was removed.

## 2026-11-15 — a query `where` is an expression of the one expression language; bind parameters are `$params.name` (FORM P3-T4)

`queries[].where` (and the filters built from `access.read`) is parsed by the shared expression grammar and lowered to the filter tree: a bind parameter is written `$params.name` (was `:name`), a list is `status in ['A','B']` (was `in ('A','B')`), `contains(name, 'x')` and `startsWith(name, 'x')` are functions (were infix), a null check is `x == null` / `x != null` (was `is null`), and parentheses, `!` and `not in` now work (distributed into at most 64 OR-groups). The `context::path` qualifier no longer exists in a where. Any other function or arithmetic is refused by name. The legacy CEL regex matcher and the legacy schema-expression evaluator are deleted.

## 2026-11-15 — procedure `if` conditions, orchestration conditions and lifecycle guards are the one expression language (FORM P3-T3)

A procedure `if` condition is a strict boolean expression: a bare `$ref` must be a boolean (write `$x != null` or `length($x) > 0` instead of relying on truthiness), and a name without `$` is refused. A lifecycle guard sees row fields and `$user` only (`$payload`, `$current`, `$next`, `$previous`, `previousStatus`, `nextStatus` are gone) and fails closed when it does not decide to a boolean. `ProcedureConditionEvaluator` and `ConditionValueSupport` are deleted.

## 2026-11-14 — `sensitive: true` is a runtime guarantee (REG-339)

**What changes.** A field marked `sensitive` with no `access.read` rule of its own is omitted from every generated read, list and query response for every caller, administrators included (it was only redacted in audit trails, agent tools and search). Declaring `access.read` on the field is the explicit grant that returns it to whoever passes the rule. **Migrated:** dsl-conformance-max `WidgetOrder.customerEmail` (the owner key) now declares `access.read`; the sensitive-field probe asserts the value is never returned.

## 2026-11-14 — default deny: a model with roles must say who may touch every concept (REG-339)

**What changes.** When a model declares `roles[]`, every concept (except system concepts and the built-in identity/workspace/tracing packs) needs a role grant in `roles[].concepts`, an `access` read/write rule, or an explicit `"access": {"read": "true", "write": "true"}` (open on purpose); otherwise validation fails with "Concept X has no read/write rule and roles exist". A model with no roles keeps today's authenticated access and gets one warning naming the concepts. The generated permission manifest agrees: such a concept is super-user only. The literals `true`/`false` are now valid `access.read` rules for aggregate queries. **Migrated:** dsl-conformance-max (own concepts opened on purpose, pack concepts granted to WarehouseManager), dom-sales/dom-purchasing (contacts::Contact/Address follow Organization's grants), pigmentampas (Brewery/Cap: Member read, Curator full), AppGen WmsOffice (26 concepts opened on purpose; owner to narrow).

## 2026-11-14 — the identity pack owns the password store: new concept flag `system`, identity 1.5.0 (REG-339)

**What changes.** A concept may declare `"system": true`: it gets no REST route, menu entry, export, agent tool, search hit or OpenAPI entry, and only platform code reads it. The identity pack now provides `Credential` (userId, passwordHash) and marks `Credential`, `PasswordResetToken`, `UserMfa` and `UserSession` as system. With `auth.mode=jwt` the generator finds the login credential table through the identity pack (no more discovery by a field named passwordHash/senhaHash/password/senha) and fails with "jwt auth needs the identity pack" when it is not composed. A model that composes the identity pack and still declares a concept with a password-hash field fails validation. **Migrated:** `Credential` removed from journeys, ride-hailing, pigmentampas; `Artist.passwordHash` (Pigmentampa) and `Usuario.senhaHash` (WmsOffice) removed; identity pack copies refreshed. Found because any signed-in user could read every password hash.

## 2026-11-12 — a flow's createConcept / updateConcept runs the concept's row-level AND field-level write rules; leave 1.2.1

**What changes.** A flow's `createConcept` / `updateConcept` step is now refused (`CAPABILITY_WRITE_SCOPE_DENIED`, kind AUTH, `details.gatewayCode` ROW_SCOPE_DENIED or FIELD_SCOPE_DENIED, before the persistence capability is called) when the concept's `access.write` rule refuses the row for the flow's actor, as a REST write is (REG-338). The row rule runs against the payload for a create and against the stored row plus the row as it will be written for an update; the field rules (`fields[].access.write`) look only at fields the step changes, as on REST (REG-330). The `concept.write` permission and the semantic rules (defaults, lifecycle, rule profiles) are not applied (the flow's own `flow.execute` role is the permission gate). The actor is the person who started the flow, recorded in the flow state (`actorRoles`), so a step after an `awaitEvent` is checked as that person and not as the trusted resume role; the cron scheduler and model seeding are not checked, and neither is a durable flow instance started before this change. `leave` 1.2.1 drops its `FileLeaveRequest` procedure and goes back to a `createConcept` step. **Who is affected.** A model whose flow writes a concept with an `access.write` rule its caller does not satisfy: widen the rule (e.g. `|| $user.isSystem`) or move the write into a `runAs: "system"` procedure; apps that call `FileLeaveRequest` by name.

## 2026-11-12 — a flow's createConcept fills a `$user` default; approvals 1.2.1

**What changes.** A record created by a flow's `createConcept` step now gets the acting user in a `defaultExpression` that names `$user` (`$user.id`, `$user.actorId`, `$user.tenantId`), as a REST create does: the kernel stamps the flow's authenticated actor into the save under `PersistenceCapabilityContract.ACTOR_KEY` and the persistence adapters resolve the default from it (REG-337). `approvals` 1.2.1 drops its `FileApprovalRequest` workaround procedure and goes back to a `createConcept` step. `leave` keeps `FileLeaveRequest`, which also runs the row-level write rule that a `createConcept` step skips (REG-338). **Who is affected.** Apps that call `FileApprovalRequest` by name; a custom persistence adapter must strip `ACTOR_KEY` from the entity (the two built-in adapters do).

## 2026-11-12 — approvals 1.2.0: a request filed through the flow records who filed it

**What changes.** The `RequestApproval` flow now saves the request through a new procedure `FileApprovalRequest` (one `saveConcept` as the caller) instead of a `createConcept` step, so `ApprovalRequest.requestedBy` is the filing login from the moment the row exists. In 1.1.0 it stayed empty while the request was pending, because a flow's own `createConcept` step does not fill a `$user.id` default (REG-337; measured on the new `NPDevSamples/dom-approvals` sample). **Who is affected.** Only apps that read `requestedBy` of a pending request; no model change is needed.

## 2026-11-12 — helpdesk and leave 1.2.0: a requester or employee sees only their own records

**What changes.** `helpdesk::Ticket` reads, and the requester role's writes, are scoped to `requesterId == $user.id`; `leave::LeaveRequest` reads, and the employee role's writes, are scoped to `employeeId == $user.id`. ADMIN, `helpdeskManager`, `helpdeskAgent`, `leaveApprover` and `hrAdmin` see every row as before, and grouped queries over both concepts are scoped to the caller's rows. The rules are written without parentheses on purpose: the engine only pushes a flat `||`/`&&` read rule into SQL. The `RequestLeave` flow now files the request through a new procedure `FileLeaveRequest`, because a flow's own `createConcept` step does not fill a `$user.id` default (REG-337).

**Who is affected.** Every model importing `helpdesk` or `leave`. The `requester` role needs `read` on `helpdesk::Ticket` to see its own tickets at all (it still cannot read comments, so it does not see what agents wrote). A requester or employee can no longer create a record carrying someone else's login. Rows with a blank `requesterId`/`employeeId` (made before 1.1.0) are visible to staff only. No codemod: no model shape changed and stored rows are untouched.

## 2026-11-12 — sales, purchasing and inventory 2.0.0: customer, supplier and product have one owner

**What changes.** The built-in business packs stop keeping their own copy of who the other party is and what the product is. A new built-in pack, `products` 1.0.0, owns `Product` (SKU, name, kind, unit). `sales` 2.0.0 and `purchasing` 2.0.0 depend on `contacts` and `products`; `inventory` 2.0.0 depends on `products`. `sales::Customer` and `purchasing::Supplier` become satellites of `contacts::Organization` and keep only the role's own data (`code`, `creditLimit` / `paymentTermsDays`, `active`): `name`, `taxId` and `email` are gone (they live on the organization). `sales::SalesItem` and `purchasing::PurchaseItem` become satellites of `products::Product` with only `unitPrice` / `standardCost` and `active`: `sku` and `description` are gone. `SalesOrderLine.itemId` and `PurchaseOrderLine.itemId` are now `productId` and point at `products::Product`. `inventory::Product` is now `inventory::StockItem` (a satellite holding `minimumStock`), `StockMovement.productId` points at `products::Product`, the `inventory::ActiveProducts` query is gone (use `products::ActiveProducts`) and the `/products` panel of inventory moved to `/stock-items`. Orders, invoices and bills show the customer or supplier by its code. Additive in the same change: `contacts` 1.1.0 and `products` declare `truthLevel` T2; `helpdesk` 1.1.0, `leave` 1.1.0 and `approvals` 1.1.0 record the login of the person involved (`Ticket.requesterId`, `TicketComment.authorId`, `HelpdeskAgent.userId`, `LeaveRequest.employeeId`, `ApprovalRequest.requestedBy`, filled from `$user.id`).

**Who is affected.** Every model importing `sales`, `purchasing` or `inventory`: its role grants need rights on `contacts::Organization` / `products::Product`, its local pack copies need the new versions plus the `contacts`/`products` copies, and it needs an `npdev.lock` (a pack graph with transitive dependencies refuses to resolve without one). Existing database rows are not converted: a regenerated app has no column for the removed fields. In this repo: `dom-sales`, `dom-purchasing`, `dom-inventory`, their probes and `scripts/load/seed.py`.

**Codemod.** `npdev migrate business-packs-2 --input <model.json or dir> [--write]`, then `npdev pack update --model <model.json>`. It renames `inventory::Product`, mirrors each role's rights onto the organization/product, refreshes the local pack copies and adds the missing dependency copies; it reports (does not rewrite) a model's own uses of `itemId`. Re-seed data, or create the organizations and products first and point the satellites at them.

## 2026-11-03 — generated apps can use themes and a Display menu; `--np-danger` is darker (THM-6..9, ACC-5..7)

**What changes.** New and additive: settings `ui.theme.name`, `ui.theme.choices` and `ui.a11y.menu` (all default to today's look: no picker, no menu), emitted theme files under `static/themes/`, `npdev-theme.js`, `npdev-a11y.css`, `npdev-display.js`, and a "Skip to content" link in every shell page. **One visible change:** the shell token `--np-danger` was `#d64545` (4.38:1 on white, below the AA floor for text) and now follows `--np-negative` (`#b42323` light, `#e06c6c` dark), so danger text and the red row-delete button are slightly darker in every regenerated app. `static/themes/` and the three new file names are now reserved: an app's `web/` folder may not contain them.

**Who is affected.** Every regenerated app sees the darker danger red and the skip link. An app whose `web/` folder already had a `themes/` directory or one of `npdev-theme.js`, `npdev-a11y.css`, `npdev-display.js` now fails generation naming the file (rename it).

**Codemod.** None: no model field changes shape. `dsl-conformance-max` sets `ui.theme.choices`/`ui.a11y.menu` and ships `themes/summer.json` as the example.

## 2026-10-31 — declaring `events[]` no longer switches off the default `<Concept>.created/updated/deleted` events

**What changes.** The generated CRUD service always publishes its three built-in topics. Before, any non-empty root `events[]` became an allow-list: only a default whose name a declared event mapped onto (`UserCreated` → `User.created`) survived, so declaring one lifecycle event (e.g. `WorkOrderStarted`) silently removed every CRUD event of every concept. Declared events now only add; one named like a default is that same event, and a concept-nested `mode` event literally named `<Concept>.created` (etc.) is no longer published a second time.

**Who is affected.** Every regenerated app whose model declares `events[]`: it now publishes (and stores) the CRUD events it previously dropped — e.g. `simple-workorder-workflow`, `dsl-conformance-max`, the `dom-*` packs, `WmsOffice`. No corpus model relied on the old suppression. Models with no `events[]` are unchanged.

**Codemod.** None: no model has to change shape, and there is no opt-out to preserve.

## 2026-10-31 — `ui.selectionTools` adds open / copy / download of the ticked rows to every concept's list grid

**What changes.** New and **on by default**: the grid's selection bar of every generated app gets three buttons (Open selected, Copy selected, Download selected) once a row is ticked. A concept opts out with `"ui": { "selectionTools": false }`; declaring the key on a field is a validation error. No model has to change and the generated manifests are byte-identical (the key appears only on an opt-out), but the generated `bulk-actions.js` is not: every regenerated app shows the new buttons. The bar's existing **Clear selection** button is now labelled **Deselect all**, and a **Select all** button joins it; both appear for every concept, and any browser routine or test that clicks the old label must use the new one.

**Who is affected.** Every app regenerated from this commit on. `dsl-conformance-max` opts `StockLocation` out as the example and leaves `ShelfLayout` on the default. A script that clicks "Clear selection" by its text is affected.

**Codemod.** None: nothing existing changes shape.

## 2026-10-30 — `parentField('refField', 'targetField')` in `access.write` lets a child be written only by its parent's owner (SEC-16)

**What changes.** New, additive: a write rule can read one field of the row a reference field points at, so a child cannot be attached under another owner's parent. A parent that cannot be found denies the write (fail closed); `parentField` in `access.read` or a field-level rule, or with a first argument that is not a reference field of the concept, is a validation error. The only behaviour that tightens is for a model that already used the name `parentField` in a rule, which was not a function before and could not have validated.

**Who is affected.** No corpus model. `dsl-conformance-max` gains `ShelfLayoutNote` as the example.

**Codemod.** None: nothing existing changes shape.

## 2026-10-30 — an `npdev.auth.api-keys` value with no parseable mapping fails startup instead of booting a locked-out app (REG-319)

**What changes.** In `apikey` mode `StartupValidator` only required the value to contain an `=`. An entry needs `apiKey=tenant:actor[:ROLE[|ROLE...]]`; the generated filter drops one that lacks a tenant and an actor, and answers its caller `401 invalid_api_key`. `NPDEV_AUTH_APIKEYS=k=ADMIN` therefore booted clean and then refused every request, with nothing in the log. Startup now fails with a message naming the expected shape (and never the key) when not one entry parses, and the filter logs at WARN, at startup, how many entries it dropped when only some do. Validator and filter now call one parser, `com.npdev.kernel.ports.ApiKeyMappings`.

**Who is affected.** Only a deployment whose every entry was already being dropped, which could not authenticate anyone through `X-Api-Key`. A value with at least one good entry boots as before.

**Codemod.** None: it is deployment configuration, not model shape. Write the entry as `apiKey=tenant:actor[:ROLE]` (see `docs/CONFIGURATION.md`, "apikey mode").

## 2026-10-29 — `access.write` must also hold for the row as written, so a row cannot be handed out of scope (SEC-16)

**What changes.** A concept's `access.write` rule was evaluated, on an update, against the stored row only. An owner (`coordinator == $user.id`) could therefore PUT a different owner and hand the row away, and then lose sight of it. The rule is now also evaluated against the row the update produces (the stored row overlaid with the payload); either failing is `403 ROW_SCOPE_DENIED` and nothing is stored. Create (payload) and delete (stored row) are unchanged.

**Who is affected.** Models whose `access.write` names a field that an update itself changes: an ownership rule that someone relied on to reassign rows, or a state rule such as `status == 'DRAFT'` whose own write moves the row out of that state (it now needs `|| status == 'SUBMITTED'`-style widening, or a lifecycle guard instead). No corpus model is affected: `dsl-conformance-max` (WidgetOrder) had one probe that handed an order over and it now asserts the refusal.

**Codemod.** None: the model's shape is unchanged; only a rule's meaning on update tightened.

## 2026-10-29 — a `computeValue` step with a provably non-numeric operand is refused (REG-313)

**What changes.** `computeValue` (`add`/`subtract`) only does numbers: at runtime a step whose `left`/`right` is not numeric fails with `COMPUTE_VALUE_INVALID_OPERAND`. Validation accepted such a step (the reproduction was `add($p.enrolmentDate, $vt.dayOffset)`, a date plus a day count), so the model built and the procedure failed on first use. `npdev validate model` now reports it as an error (`compute_value_invalid_operand`, naming the step, the side and the field) when the operand is a literal that is not a number (a boolean, a map/list, a string that does not parse, including the `"$$x"` escape), or `$step.field` where `step` is a `readConcept` target and `field` is declared `date`, `datetime`, `boolean`, `uuid`, `object`, `array` or `file`. Operands it cannot type (`$input.*`, string fields, undeclared fields, a target bound to two concepts) are still left to the runtime.

**Who is affected.** Only models that could never have run that step. No corpus model is affected (`dsl-conformance-max`, `WmsOffice` and `WmsOfficePackTest` validate unchanged).

**Codemod.** None: the right spelling depends on the operand types and on the operator (`add(date, n)` is `addDays(date, n)`, but `subtract(date, n)` is `addDays(date, -n)` and `subtract(date, date)` is `daysBetween(from, to)`), which a rewrite cannot always decide without the model's field types and cannot do at all when `n` is a reference that would have to be negated. `addDays`, `daysBetween` and `today` now exist as `computeValue` operations (REG-313 b, see `docs/EXPRESSIONS.md`): change the operation by hand.

## 2026-10-24 — a `connectable: "anchor"` field is unique per tenant; its bonds use a composite key (ENF-1)

**What changes.** A natural-key anchor (`unique: true` + `connectable: "anchor"`, not the id) was globally unique: one database-wide `uq_<table>_<col>` constraint, so a second tenant could not reuse a value and learned from the refusal that another tenant had it. It is now unique per tenant, like every other unique field: `uqt_<table>_<col>` on `(tenant_id, col)`. A scalar reference `via` such an anchor gets the foreign key `fkt_<table>_<col>` on `(tenant_id, col) -> (tenant_id, anchor)`, still `ON UPDATE CASCADE`, so a row can no longer point at another tenant's anchor. A bond to an `id` is unchanged. A `multiple` (N:M) reference `via` a natural-key anchor is now refused by validation (and by the generator): its junction table has no tenant column to complete the key, so it must go via the target's `id`.

**Who is affected.** Models with a natural-key anchor (only `invoice-bonds-demo` in the corpus). A database generated before this change still holds the old global `uq_` constraint and single-column `fk_`; the new constraints are added beside them under the new names, and the old ones stay (and keep enforcing) until dropped by hand or the database is recreated.

**Codemod.** None needed for a scalar bond: the model is unchanged, only the generated DDL differs. An N:M reference via a natural-key anchor (none exist in the corpus) has to be pointed at the target's `id` by hand -- the anchor value it stored cannot be turned into an id mechanically.

## 2026-10-24 — `picker` on a field that is not a reference is refused (REG-302)

**What changes.** `field.picker` (filter, selectorRef, multiSelect) is only read from a reference field: it shapes the browse/pick dialog of the field's reference. On a plain `uuid`/`string`/other field it was accepted and silently ignored; `npdev validate model` now reports it as an error (`picker_not_supported`, naming the field). A field counts as a reference when it has `type: "reference"`, a `ref`/`reference` target, or a `referenceSemantics.target`.

**Who is affected.** Only the dsl-conformance-max fixture declared one (three fields, already fixed: two became real references, one lost its picker). No AppGen app declared one.

**Codemod.** `python NPDevCli/npdev_cli.py migrate dsl-2 --write --input <model.json or directory>` drops `picker` from every non-reference field and leaves reference fields alone. If you meant the picker, make the field a reference instead.

## 2026-10-24 — `flows[].uid`, `queries[].uid` and `aggregates[].uid` removed from the schema (ENF-1)

**What changes.** `uid` on a flow, query or aggregate is no longer accepted; a model that still declares it fails schema validation. Each was parsed, compiled and round-tripped through the canonical JSON, but nothing read it. A flow's state (parked instances, cron claims, shape fingerprint) is keyed by the flow's name, so the uid never carried anything across a rename; queries and aggregates keep no state of their own to carry. The field is also gone from `FlowAst`, `CompiledFlow`, `QueryAst`, `CompiledQuery`, `AggregateAst` and `CompiledAggregate` and their constructors, and `npdev migrate assign-uids` no longer stamps it. Concept and field `uid` are live (a rename keeps the table/column and its data) and unchanged.

**Who is affected.** No model in the repo or in the AppGen app definitions declared one. Java code that passed a uid to one of those six types is affected.

**Codemod.** `python NPDevCli/npdev_cli.py migrate dsl-2 --write --input <model.json or directory>` strips the key from every `flows[]`, `queries[]` and `aggregates[]` entry and leaves concept and field uids alone. Java callers drop the uid argument (the overload that took it is gone).

## 2026-10-24 — `aggregates[].collections[].metadata` removed from the schema (ENF-1)

**What changes.** `metadata` on an aggregate collection, at any nesting depth, is no longer accepted (`additionalProperties: false`). It was parsed, compiled and round-tripped through the canonical JSON, but no runtime surface read or served it. It is also gone from `AggregateCollectionAst` and `CompiledAggregateCollection` and their positional constructors. An aggregate's OWN `metadata` is unchanged and is now served on its read/commit/invoke entries of the invocations catalog.

**Who is affected.** No model in the repo, the built-in packs or the AppGen app definitions declared it. Java code that constructs one of those two records is affected.

**Codemod.** `python NPDevCli/npdev_cli.py migrate dsl-2 --write --input <model.json or directory>` strips the key from every aggregate collection, nested ones included, and leaves the aggregate's own `metadata` alone. Java callers drop the argument after `collections`.

## 2026-10-23 — `aggregates[].collections[].via` removed from the schema (REG-301)

**What changes.** `via` on an aggregate collection, at any nesting depth, is no longer accepted. The shape has `additionalProperties: false`, so a model that still declares it fails schema validation. It was parsed, compiled and round-tripped through the canonical JSON, but no runtime class ever read it; `childField` is what links a child row to its parent. The field is also gone from `AggregateCollectionAst` and `CompiledAggregateCollection` and their positional constructors. A rollup's `via` and a reference's `via` are different, live keywords and are unchanged.

**Who is affected.** No model in the repo or in the AppGen app definitions declared it. Java code that constructs one of those two records is affected.

**Codemod.** `python NPDevCli/npdev_cli.py migrate dsl-2 --write --input <model.json or directory>` strips the key from every aggregate collection, nested ones included, and leaves rollups and references alone. Java callers drop the argument after `concept`.

## 2026-10-23 — `queries[].tracePolicy` / `procedures[].tracePolicy` removed from the schema (REG-301)

**What changes.** `tracePolicy` (`none`/`summary`/`detailed`) on a `query` or `procedure` is no longer accepted. Both shapes have `additionalProperties: false`, so a model that still declares it fails schema validation. It was parsed, compiled and round-tripped through the canonical JSON, but nothing traced a query or procedure by it. It was retired rather than enforced, the same way `auditPolicy` was in R5.1. The field is also gone from `QueryAst`, `CompiledQuery`, `ProcedureAst` and `CompiledProcedure` and their positional constructors. `actionDescriptor.tracePolicy` (`record`/`disabled`) is a different, live keyword and is unchanged.

**Who is affected.** Every model that declared it, including the canary, medium-expense-approval and most AppGen apps, and Java code that constructs one of those four records.

**Codemod.** `python NPDevCli/npdev_cli.py migrate dsl-2 --write --input <model.json or directory>` strips the key from every `queries[]`/`procedures[]` entry and leaves `actionDescriptor` alone. Already run on the 5 in-repo models and the 13 AppGen app definitions that declared it. Java callers drop the argument after `permissionRequirements`.

## 2026-10-23 — a query's `permissionRequirements[]` are enforced on `GET /api/queries/{name}` and on a list document that names it (REG-301)

**What changes.** `queries[].permissionRequirements` validated and compiled but was never checked, so any caller with read access to the concept got the rows. Every listed permission must now be held, or the call returns 403. The same check applies to a panel `dataSource` that names the query and to an aggregate `lookupFields[]` entry that runs it. A requirement may name a declared permission, which the generated manifest grants to the super-user only, or a manifest one such as `update:order`, held by every role that may update orders. `GeneratedQueryController` and `DocumentRenderController` each take a `PermissionEvaluator` as a new last constructor argument, and so do the `@Autowired` constructors of `PanelRuntime` and `AggregateRuntime` (as an `ObjectProvider`).

**Who is affected.** A model whose queries declare `permissionRequirements` and that is called by non-super-users, and hand-written code that constructs either controller.

**Codemod.** None possible: the model is already correct, and this is enforcement, not a model change. Remove a requirement that should not gate the query, or name a permission the intended roles hold. Code that constructs either controller adds `PermissionEvaluator` (`PermissionEvaluator.allowAll()` in a test).

## 2026-10-23 — publication, rollback and semantic write-back POSTs and their `/history` reads require SUPERUSER; `/api/admin/storage/summary` requires ADMIN

**What changes.** `real-publication-executor`, `publication-executor`, `publication-rollback`, `rollback-execution`, `source-mutation-approval`, `semantic-publication-mapping`, `structural-publication-mapping` and `model/semantic-behavior-writeback` (under `/api/admin` and `/api/v1/admin`) answered any ADMIN on every POST and history read. They drive the shared model and source pipeline and keep one untenanted history, so a tenant ADMIN — and every anonymous caller of an `auth.mode=none` app — could rewrite the model all tenants run on. Those calls now return 403 without SUPERUSER, the `metadata-hotswap /apply` posture; each summary GET stays ADMIN. `/api/admin/storage/summary` had no role check at all; it now needs ADMIN (an auth-disabled app still answers, as its every caller is ADMIN).

**Who is affected.** A script or console calling those endpoints with a tenant ADMIN key.

**Codemod.** None possible — it is a permission, not a model change. Call with a SUPERUSER credential (`X-Super-User-Key`, or an api-key mapping that carries `SUPERUSER`).

## 2026-10-23 — the RuntimeHost jar directory defaults to `<BuildRoot>/runtimehost-libs` in both Gradle files, and never falls back into the repo (REG-292)

**What changes.** With no `npdevRuntimeHostLibsDir` / `NPDEV_RUNTIMEHOST_LIBS_DIR` set, `NPDevRuntimeHost/build.gradle` used `<repo>__OutsideRepo/runtimehost-libs`, and both it and the generated app's `build.gradle` ended on a path inside the source tree. Both now honour `npdevBuildRoot` / `NPDEV_BUILD_ROOT`, else use `<parent of the NPDev checkout>/Build/runtimehost-libs` (the checkout found by its NPDevContract + NPDevGenerator + NPDevKernel contents), the same directory `sync-runtimehost-libs.ps1` writes; with neither, the build stops with a `GradleException` naming the property to set.

**Who is affected.** A bare-checkout RuntimeHost build that relied on jars staged in `NPDev_General__OutsideRepo/runtimehost-libs`, and a generated app whose `gradle.properties` lost its baked `npdevRuntimeHostLibsDir` line and sits outside any checkout (it used to pick a directory beside the app that held no jars). An explicit directory, and every app generated since REG-128, are unaffected.

**Codemod.** None needed: pass `-PnpdevRuntimeHostLibsDir=<dir>` (or set `NPDEV_RUNTIMEHOST_LIBS_DIR`), or regenerate the app.

## 2026-10-23 — `npdev import db` proposes readable field names: table prefix stripped, key `id`, the one foreign key to a table `{target}Id` (IMP-GAPS-1)

**What changes.** A drafted field used to be the legacy column in camelCase (`armNome`, `armCod`, `entCod`). The importer now applies a rename policy (`npdev/importer/rename-policy.json` in the jar): the first word shared by most of a table's columns is stripped (`nome`), a single-column primary key is `id`, and the only foreign key from a table to another table is `{target}Id` (`entidadeId`); a name that would collide, start with a digit, be empty or be a reserved word keeps its legacy form. Every rename is listed in `import-report.json` `renames[]`, and each field's description still names its column. The DSL, generated code and existing models are untouched — this is draft output only.

**Who is affected.** Someone who re-imports a database and diffs the new draft against an older one, or tooling that predicted field names from column names instead of reading the report's `columns` map.

**Codemod.** None needed: `npdev import db --no-rename` reproduces the previous draft byte for byte; `--rename-policy <file>` takes a policy of your own.

## 2026-10-23 — a `defaultExpression`/`derivedExpression` may only call a function the runtime provides; an unevaluable one is an error at save time (REG-284)

**What changes.** Validation now refuses a call to anything but `concat`, `coalesce`, `trim`, `uppercase`, `lowercase` in a default/derived expression; `now()`, `uuid()` and `nextNumber('name')` are accepted only as a whole `defaultExpression`. At runtime a function-call default is now evaluated (it used to be saved as its own source text — `concat(first, ' ', last)` stored that literal string), and an expression that cannot be evaluated throws instead of saving its text (defaults) or null, which erased a derived field.

**Who is affected.** A model calling a misspelled or unregistered function, nesting `now()`/`uuid()` inside another call, or using `now()`/`uuid()` as a `derivedExpression`. None of these ever produced the intended value.

**Codemod.** None possible — the intended function is not knowable. Use a listed function; move `now()`/`uuid()` to a `defaultExpression`.

## 2026-10-23 — an access rule or `$user` guard naming a `$`-value the acting user does not have is a validation error (REG-285)

**What changes.** `access.read` / `access.write` (concept and field) and lifecycle guards that name `$user` may only use `$user.id`, `$user.actorId`, `$user.tenantId`, `$user.roles` and `$user.isSystem` — the values the runtime binds. Any other `$`-name (`$user.region`, `$user.role`, `$row.ownerId`, a typo such as `$user.idd`) used to validate and then evaluate as null, so the rule still answered: `ownerId == $user.idd` showed every row with no owner to everyone. Validation now refuses it, naming the allowed set, and the runtime denies such a rule instead of evaluating it.

**Who is affected.** A model whose access rule or guard names an unbound `$`-value. That rule was never doing what it said.

**Codemod.** None possible — the intended value is not knowable from the model. Rewrite the rule against a bound value or a field of the concept (`$row.ownerId` → `ownerId`; a per-user attribute becomes a field or a role check, `$user.roles.contains('...')`).

## 2026-10-22 — one AI configuration: `NPDevCli/ai-providers.json` is `npdev-ai-config.v1`, and the Manager's Prompter keys move into `npdev providers` (AIP-1, AIP-2)

**What changes.** The provider catalogue gained `protocols`, `models` (prices per model, USD per million tokens, replacing each provider's `pricePer1kTokens`), `profiles` and `bindings`; a user overlay `~/.config/NPDev/ai.json` layers on top (`npdev ai ...`). The NPDev Manager's legacy `http` Prompter profiles move, the first time they are used or the Prompter tab opens, to `ai` profiles: the key goes from the Manager's `prompter/<id>` keyring entry into `npdev providers` (a second account of the matching provider when it already has a key), the endpoint becomes a catalogue provider (or a custom one in `ai.json`), and a paid provider gets `npdev ai spend allow-paid prompter` so what worked keeps working. On Linux the Manager's own credentials (db/deploy secrets) now live in the Secret Service instead of the session keyring, so they survive a reboot; a credential stored in the session keyring before this change must be stored again after the next reboot. `scripts/ai/bench/run_bench.py run` with no `--provider` and no `NPDEV_BENCH_BASE_URL` now uses the `bench` binding instead of refusing. `build-review-pack.py` calls the catalogue's default model for a vendor (`NPDEV_EXTERNALAI_<ID>_MODEL` still overrides) and no longer reads keys from the Windows registry. `npdev tester` spends a stored Anthropic key only with `--allow-paid`. A generated app's `externalAi.vendors` must be app vendors of the catalogue (an unknown id is a validation error; every corpus model already complied), a prompt on a local LLM server (`ollama`) validates with a warning, a call is priced for the model the prompt names, and with no `NPDEV_AGENT_VENDOR` the chat assistant uses the model's first `externalAi.vendors` entry instead of always `gemini` (an `agent-proxy.env` copied from the old example still sets `gemini` explicitly).

**Who is affected.** Tooling that read `pricePer1kTokens` or `defaultModel` straight from `ai-providers.json` (read `npdev ai providers --json` / `npdev ai models --json` instead). Prompter users: nothing to retype. A review run relying on a registry-only key: `npdev providers add <id>` once.

**Codemod.** The Prompter migration is automatic (`migrate_http_profile` in the Manager); a profile that cannot move keeps working the old way and is retried.

## 2026-10-22 — a technology word inside a name is a warning, not an error (REG-281)

**What changes.** A concept, field, capability, event, flow or step name (and a capability type) that contains `spring`, `jpa`, `hibernate`, `kafka`, `smtp`, `rest` or `soap` anywhere, even inside an ordinary word such as "Restricao" or "Interest", used to fail validation. It now produces a warning. `npdev import db` no longer rewrites such words, and its report no longer has a `namingAdjustments` key.

**Who is affected.** Nobody loses anything: a model that validated still validates. Tooling that read `namingAdjustments` from an import report must stop.

**Codemod.** None needed.

## 2026-10-22 — a lifecycle `terminal` state is final; a transition out of it is a validation error (REG-278)

**What changes.** `terminal: true` on a lifecycle state used to be only a presentation marker (read-only row, marked board column) and the runtime still accepted a declared transition out of it. The validator now refuses any transition whose `from` is a terminal state.

**Who is affected.** A model that marks a state `terminal` and also declares a transition out of it (for example `Rejected -> Draft`).

**Codemod.** `npdev migrate dsl-2 --input <path...> [--write]` drops `terminal` from a state that has an outgoing transition, which keeps the runtime behaviour as it was. If the state really is final, delete the transition instead.

## 2026-10-21 — flow createConcept/updateConcept behave like the REST create/PUT (REG-262/263/264)

**What changes.** A `createConcept` step now refuses a payload missing a required field that nothing else will
fill (no default, `defaultExpression`, `derivedExpression`, not the lifecycle status), failing the flow with
`INVARIANT_FAILED` / `required(<field>)` before anything is written. An `updateConcept` step now merges into the
stored row (untouched fields survive, `version` moves to the next value) and fails with
`PERSISTENCE_RECORD_NOT_FOUND` when the id has no row, where it used to create it. A `generatedAction` step whose
`actionName` is a procedure declared in the model (and not a packaged trusted-source one) now runs that procedure.

**Who is affected.** Flows that created rows with required fields missing, or updated an id that did not exist and
relied on the upsert. Any persistence adapter outside this repo sees a new reserved entity key
`__npdevWriteMode` on an update and should strip it (`PersistenceCapabilityContract.WRITE_MODE_KEY`).

**Codemod.** None - the failure names the field or id.

## 2026-10-21 — dates compare as dates in expressions; ordering a date against a non-date is a validation error

**What changes.** `<`, `<=`, `>`, `>=` in an invariant or other expression used to read a date as the number 0,
so `endDate >= startDate` was always true (REG-269). Two dates (ISO strings or java.time values) now compare
chronologically; a date against null, a number or free text is false. `model validate` refuses an invariant
that orders a `date`/`datetime` field against a number, a text literal or a non-date field.

**Who is affected.** Models whose invariant relied on a date comparison being silently true (it now fires), or
orders a date against a non-date (now an error). The leave pack gains `EndNotBeforeStart`.

**Codemod.** None - the message names the comparison to fix.

## 2026-10-21 — REST collection names use English plurals (`/ticket_categorys` is now `/ticket_categories`)

**What changes.** A concept's REST collection name (the path after `/api/` and `/api/concepts/`) was its
snake-case name plus `s`, so `TicketCategory` was served at `/api/ticket_categorys`. It now takes the
English plural of the last word (REG-270): consonant+`y` becomes `ies` (`ticket_categories`,
`widget_catalog_entries`), a trailing `x`/`ch`/`sh` takes `es` (`boxes`, `batches`), everything else keeps
`s`; a name already ending in `s` is unchanged. The same rule now builds the plural display label. The
physical table name is NOT changed (`ticket_categorys` stays the table), so no database is touched.

**Who is affected.** Clients (scripts, probes, bookmarks, browser routines) calling a collection whose
concept name ends in `y`, `x`, `ch` or `sh`. Paths of every other concept are unchanged. The corpus
fixtures that named such a path (`dsl-conformance-max` behaviour probes, the helpdesk probe) are updated.

**Codemod.** None - the path is not part of any model, so `npdev migrate` has nothing to rewrite; update
the client path. No alias for the old path is kept (no external users, pre-1.0).

## 2026-10-18 — UX references that can never take effect are validation errors, not warnings

**What changes.** Four `ui` presentation diagnostics used to be warnings although each describes a
rule that silently does nothing: `unknown_interaction_field_ref` (a `visibleWhen`/`enabledWhen`/
`readonlyWhen`/`requiredWhen` naming a field that does not exist), `invalid_interaction_condition` (a
condition that does not parse), `unknown_layout_field_ref` (`defaultSort`/`defaultGroup`/layout naming a
missing field) and `unknown_interaction_search_field` (a reference picker's `searchFields` naming a
field the target lacks). They are now errors. Style warnings (missing labels, duplicate order, ...)
are unchanged.

**Who is affected.** Models carrying one of those four mistakes. None of the 77 corpus models did.

**Codemod.** None - there is no mechanical fix; the message names the field to correct.

## 2026-10-18 — the six untyped `transaction.metadata.*` keys are now validation errors

**What changes.** `autoPanels[].transaction.metadata.{recompute, derived, computed, actions,
visibleWhen, bandPickers}` were deprecated by Moves 6-8: the compiler still read them as a fallback
and validation only warned. The compiler no longer reads them, and validation now FAILS with an error
naming the typed replacement (`transaction.hooks.onFieldChange`, `transaction.derivedFields`,
`transaction.computed`, `transaction.actions`, `transaction.visibleWhen`, `transaction.bandPickers`),
so a leftover key can no longer silently do nothing. As part of this, lifecycle validation now also
sees the procedures named by typed `transaction.actions[]` (it only ever read the untyped list).

**Who is affected.** Any model still declaring one of the six keys. Only the `dsl-conformance-max`
sample did; it is migrated in the same commit.

**Codemod.** `npdev migrate dsl-2 --input <path> --write` rewrites all six. It re-serialises the whole
file, so hand-formatted models get a large whitespace-only diff; review with `git diff -w`.

## 2026-10-16 — `schemaLifecycle.strategy: RecreateOnAppStart` is removed (was deprecated 2026-08-18, STOR-16)

**What changes.** Generation now refuses the old spelling with an error that names the fixing
command, instead of accepting it as an alias of `Ephemeral`. The 2026-08-18 entry's promise that it
is "warned about" was never wired to anything. The runtime never treats the old spelling as a wipe
any more: a manifest baked by an older generator that still carries it boots as
`KeepExistingIfCompatible` (what it always did) with a console warning, and no table is dropped.

**Who is affected.** Any `db.definition.json` still saying `RecreateOnAppStart`.

**Codemod.** `npdev migrate db-lifecycle --input <dir> --write` rewrites it: InMemory definitions
(or ones already carrying the `Ephemeral` confirmation) become `Ephemeral`, physical engines become
`KeepExistingIfCompatible`, with a note explaining how to opt in to `Ephemeral` deliberately.

## 2026-10-12 — `panelLayout.type` accepts only `table` and `grid`

**What changes.** A panel's `layout.type` used to accept `form`, `table`, `detail`, `dashboard`,
`stack` and `grid`, but only `grid` changed the rendering; the other five all drew the default
table. The schema now rejects `form`, `detail`, `dashboard` and `stack`. `table` stays as the
explicit name for the default rendering.

**Who is affected.** Models that declare one of the four dropped values. No shipped model did.

**Codemod.** `npdev migrate dsl-2 --input <model-dir> --write` rewrites each to `table`, which is
how it already rendered.

## 2026-10-10 — aggregate `invoke` of a procedure ending in `return` answers with only the returned value

**What changes.** `POST /api/runtime/aggregate/{name}/invoke/{procedure}` used to answer with the
procedure's whole state: the echoed draft, every scratch step target and `return`. When the
procedure runs a `return` step it now answers with that value alone (a non-map value as
`{"return": value}`), the rule a nested `callProcedure` already applied. Procedures without a
`return` step answer as before. A workbench action's `applyTo` `$result.x` paths now resolve
against the returned value, which is what `$resultado.x` always meant.

**Who is affected.** A direct API caller that read a scratch target or the echoed draft off the
response of a procedure ending in `return`. No shipped model or generated page did.

**Codemod.** None: no model text changes. To get a field back, include it in the returned value.

## 2026-10-09 — procedure step `args` bind in declared key order, not alphabetical

**What changes.** A procedure step's `args` object is passed positionally to the capability method.
It used to be sorted alphabetically (case-insensitive) on compile, so `{to, subject, body}` arrived
as `[body, subject, to]`; it now arrives in the order the keys are declared. Flow steps (whose
`args` is already an array) are unaffected.

**Who is affected.** Models with a multi-key procedure `args` object not already declared in
alphabetical order, bound to a capability that reads its arguments by position.

**Codemod.** `npdev migrate procedure-args-order --input <model-dir> --write` (run once: it rewrites
each `args` into the old alphabetical order, so the model binds exactly as before).

## 2026-09-30 — supported-core RuntimeHost classes leave `api.internal` / `npdev.service.internal`

**What changes.** The 14 controllers and 24 services that `runtime-supported-controllers.json`
lists as supported-core moved from `com.finalexec.api.internal` to `com.finalexec.api` and from
`com.finalexec.npdev.service.internal` to `com.finalexec.npdev.service`, so a class's package names
its support bucket again. The runtime-surface convergence checks that were advisory since
2026-07-21 (GATE-OBS-1a) now block.

**Who is affected.** Only hand-written code that imports one of those classes by its old name.

**Codemod.** `npdev migrate runtimehost-packages --input <src-dir> --write`.

## 2026-09-30 — `npdev.lock` records a remote pack's `sourcePath` relative to the pack cache

**What changes.** For a pack consumed by `from:` coordinate, `npdev.lock`'s `sourcePath` is now
`sha256/<digest>/pack.json` (relative to `~/.npdev/packs`) instead of that machine's absolute cache
path, so one committed lock is valid on every machine (REG-250). A cache miss can also be filled
offline from `NPDEV_PACK_MIRRORS` (`<mirror>/<packId>/pack.json`), accepted only when its digest
equals the locked one.

**Who is affected.** Apps with a committed `npdev.lock` containing a remote pack: generate reports the
lock as stale until it is rewritten.

**Codemod.** `npdev migrate pack-lock-paths --input <dir> --write` (or `npdev pack update`).

## 2026-09-29 — generated `docker-compose.yml`'s bundled object-store service switches from MinIO to LocalStack

**What changes.** MinIO deleted `minio/minio` from Docker Hub on 2026-09-11 and its quay.io mirror
stopped allowing anonymous pulls shortly after (confirmed live in this repo's own CI), so the
`objectstore` compose profile `DockerDeploymentEmitter` emits into every newly-generated app now
bundles LocalStack instead: service name `minio` → `objectstore`, image
`minio/minio:RELEASE.2024-08-29T01-40-52Z` → `localstack/localstack:3.8.1`, volume `minio-data` →
`objectstore-data`, default endpoint `http://minio:9000` → `http://objectstore:4566`, and
`.env.example`'s `MINIO_ROOT_USER`/`MINIO_ROOT_PASSWORD` → `OBJECTSTORE_ACCESS_KEY`/
`OBJECTSTORE_SECRET_KEY` (both now optional — LocalStack's community edition accepts any
access key/secret, so nothing here needs a real value). `docs/DEPLOYMENT.md`'s bucket-creation step
changes from `docker compose exec minio mc mb ...` to `docker compose exec objectstore awslocal s3
mb ...` accordingly.

**Who is affected.** Only apps that (a) already generated a `docker-compose.yml` with the
`objectstore` profile in use, AND (b) regenerate. Apps on `file-store-inproc` (the default) are
unaffected.

**Codemod.** None — this changes generated deployment artifacts, not `model.json` or any DSL
vocabulary, so a plain regeneration (`Build-NpdevApp.ps1` etc.) picks up the new compose/env content
automatically, the same way any other emitter fix would. The one manual step this does NOT
automate: an app with a live MinIO container holding real uploaded-file data must migrate that data
into the new `objectstore-data` volume itself (e.g. `mc mirror` the old bucket into the new one)
before regenerating and switching over — regeneration does not touch the OLD `minio-data` volume,
so nothing is deleted, but nothing copies it forward either.

**What changes.** The author-facing name for the hash-pinned, admission-gated escape hatch (a
panel/procedure implemented as your own HTML/JS/Java rather than the DSL step vocabulary) inverts
from "trusted source" — the word that means safe — to "untrusted extension", naming the safety
posture the platform actually treats it with rather than making a claim about the author. Renamed,
consistently, no alias window:

- `panels[]`/`procedures[].metadata.trustedSourceEntrypoint` → `.metadata.untrustedExtensionEntrypoint`
  (a new, formally documented `properties` entry on `model.schema.json`'s panel/procedure `metadata`
  object, mirrored across all four schema copies — previously an undocumented freeform-object
  convention with no schema presence at all).
- The sibling file an author places next to `model.json`: `trusted-source-manifest.json` →
  `untrusted-extension-manifest.json`, including its own `schemaVersion` constant
  (`npdev-trusted-source-manifest.v1` → `npdev-untrusted-extension-manifest.v1`).
- The AI-authoring schema vocabulary (`schemas/ai/ai-model.schema.json`,
  `schemas/ai/custom-procedure.schema.json`): `implementation.mode: "trustedSource"` →
  `"untrustedExtension"`, and `custom-procedure`'s `trust: "trusted"` → `"untrustedExtension"`.
  `schemas/ai/trusted-source-manifest.schema.json` renamed to
  `schemas/ai/untrusted-extension-manifest.schema.json`.
- Generation-time diagnostics (`TrustedSourceEmitter`/`TrustedSourceManifest`) and the
  `extension-inventory.json` report's category name (`trustedSourceAsset` →
  `untrustedExtensionAsset`, Path A P0.3) say "untrusted extension", not "trusted source".
- `npdev_static_pages.py`'s rendered static-docs sections and `docs/NPDEV_FEATURE_GUIDE.md`.

**Deliberately left unchanged (internal, not author-facing):** the generator's own Java class/
package names (`TrustedSourceEmitter`, `com.npdev.generated.trusted`, …), the generated app's
`src/main/resources/trusted-source/` resource directory and its
`trusted-source-generation-manifest.json` report, and the CI-internal beta0-release-proof scripts
(`run-trusted-source-beta0-proof*.ps1`) and their report schemas — none of these are vocabulary an
app author ever types or reads. Also left unchanged: a separate, still-live `trustLevel` field on
plugin-package descriptors (`RuntimePluginPackageDescriptor`/`RuntimePluginPackageAdmissionEvaluator`
in NPDevRuntimeHost) — a related but distinct admission-control mechanism discovered while auditing
this change, out of scope for this pass and tracked as a follow-up rather than folded in here.

**Who is affected.** Any app whose `model.json` declares a panel/procedure via the old metadata key,
or whose Input directory carries `trusted-source-manifest.json`. Every other app — no such
declaration — is unaffected. An unmigrated app fails generation with a clear
`IllegalStateException` naming the new expected filename, rather than silently misbehaving.

**Codemod.** `npdev migrate dsl-2 --input <appDir> --write` now also: (1) renames
`metadata.trustedSourceEntrypoint` to `metadata.untrustedExtensionEntrypoint` on every panel/
procedure in `model.json`, and (2) rewrites `trusted-source-manifest.json`'s `schemaVersion` and
renames the file itself to `untrusted-extension-manifest.json`. Both run in the same pass over an
app directory; dry-run (no `--write`) reports what would change first.

## 2026-09-07 — mixed-DDL conversion hooks are split and journalled by default (STOR-35, boundary B11)

**What changes.** `npdev.schema.conversionHooks.mixedDdlVerify` now defaults to `split` instead of
`warn`. A conversion hook that mixes DDL with a `verifySql`, running on an engine without
transactional DDL (H2, MySQL), is decomposed into single-statement phases through
`ConversionHookPhaseSplitter`, each rewritten to its dialect-guarded idempotent form and journalled
in `npdev_migration_phase_journal` before the next one starts — so a boot that crashes mid-hook
resumes at the first incomplete phase instead of leaving DDL applied with DML rolled back. `warn`,
`refuse` and `split` set explicitly all behave exactly as before.

**Who is affected.** Only an app that actually has a conversion hook mixing DDL with a `verifySql`,
on H2 or MySQL. Every other app — no such hook, or an engine with transactional DDL (Postgres, SQL
Server) — takes an identical code path to before. Of the affected apps: a hook the splitter
recognizes is now applied resumably rather than raw, which is strictly safer. A hook the splitter
CANNOT render idempotent (a `RENAME COLUMN`, an in-place type change) does NOT begin refusing —
because the mode was not chosen explicitly, it falls back to the previous `warn` behaviour and logs
`B11:split_blocked_fell_back_to_warn:`. An operator who sets `=split` explicitly still gets the hard
refusal, unchanged. **No app that boots today stops booting.**

**Codemod.** None, and none is possible: no model file changes shape and no generated code changes.
The migration is a single property. `-Dnpdev.schema.conversionHooks.mixedDdlVerify=warn` restores the
previous behaviour byte-for-byte.

**Why a no-op codemod would be wrong here.** The stability policy requires a breaking change to ship
its `npdev migrate` codemod in the same commit. That rule exists for changes that make an existing
*model file* invalid. This change touches no model file — there is nothing to rewrite, and a codemod
that rewrites nothing is a false claim of migration coverage. Say that in the entry (the text above
does) rather than shipping a stub.

## 2026-09-06 — `concept`/`field` gain an optional `uid` for rename-by-identity (REG-209, boundary B1)

**What changes.** `model.schema.json` (all four mirrors) adds an optional `uid` property
(`^[a-z0-9]{8,32}$`) to both `concept` and `field`. Purely additive — a model with no `uid`s
anywhere validates, compiles, and generates identically to before. When present,
`SchemaLifecycleExecutor#attemptInPlaceRenames` resolves a rename by identity (a live column whose
persisted `uid` matches a model field's declared `uid`, but whose name differs) BEFORE consulting
the model's own declared `renamedFrom` — so a hand-edited `model.json` that changes only a field's
`name` and keeps its `uid` is now renamed in place, with no `renamedFrom` marker needed at all.
Deleting a field's `uid` in the same edit that renames it still refuses, exactly as an undeclared
rename always has.

**Who is affected.** No existing model is affected until an author opts in. A model with `uid`s
gets one new runtime behavior: `SchemaLifecycleExecutor#afterMigrate` now persists a
`npdev_column_identity` table on every successful boot pass (self-created, like
`npdev_schema_history`) — informational bookkeeping, never a refusal surface.

**Codemod.** `npdev migrate assign-uids --model <path> --write` stamps a random uid (never a
name-derived hash) on every concept/field lacking one. Idempotent — running it again on an
already-stamped model changes nothing. Not required for any existing model to keep working; only
needed to opt into rename-by-identity going forward.

## 2026-08-25 — generated `listBy*` reference finders return `ConceptListSlice<T>`, not `List<T>` (RUN-28)

**What changes.** Every bonded field's generated `ServiceBase.listBy<Field>(Object value)` method
(the one backing `GET /api/{route}/by/{name}/{value}`) now returns
`com.npdev.kernel.concepts.ConceptListSlice<T>` instead of a raw `List<T>`. The finder also no
longer fetches the whole tenant table and filters in Java — it pushes an `EQ_CI` (case-insensitive,
trimmed, string-cast equality, the exact rule the old Java-side comparison applied) filter down
through `ConceptGateway#query`, the same pushdown path the plain paginated `page()` endpoint and
`PanelRuntime` already use. This was the platform's last unbounded read path (RUN-1/R8a deliberately
left it unbounded because the old fetch-then-filter shape could not signal truncation; it now can).

**Who is affected.** The generated REST endpoint's JSON response is UNCHANGED — the generated
controller still returns the plain array via `slice.records()`, with truncation surfaced
out-of-band via the same `X-List-Truncated`/`X-List-Limit` headers the plain `list()` endpoint
already sets, so an existing HTTP client sees no shape change. Only a caller of the generated
`...ServiceBase.listBy<Field>(...)` Java method directly — a hand-written custom controller or
procedure that bypasses the generated controller — sees the return type change from `List<T>` to
`ConceptListSlice<T>`; call `.records()` on the result to get the list back.

**Codemod.** None, and none is needed: no model file changes shape, and the REST wire contract is
unchanged. A hand-written caller of the generated service method directly needs a one-line edit
(`.records()`), the same migration `ConceptListSlice`'s own introduction (RUN-1/R8a, `listCapped()`)
already established as the pattern for this exact situation.

## 2026-08-20 — a generated app no longer serves `/npdev-ui-react/` (EDIT-12 / R10.3)

**What changes.** The frozen React editor bundle (`npdev-templates/static-react/` — `app.css`,
`app.js`, `AuthoringApp.js`, `ReactWorkbenchApp.js`, `index.html`, plus
`static-react-manifest.json`) was deleted, along with `RuntimeApiEmitter.emitOptionalReactUiAssets()`
and the `/npdev-ui-react` redirect in the UI redirect controller. **A generated app now returns 404
for that route.** The bundle had no in-repo producer after `NPDevEditor` was parked on 2026-08-17,
so it was decaying: `ReactWorkbenchApp.js`'s editor tabs already 404'd against endpoints R10.1
deleted, and its remaining surface duplicated the vanilla Operator UI at `/npdev-ui/`.

**Who is affected.** Anyone who opened `/npdev-ui-react/` in a generated app, or who linked to it.
The Operator UI at `/npdev-ui/` is unchanged and is emitted unconditionally.

**What replaces it.** `static/model-authoring.html`, emitted by `ModelAuthoringEmitter` — a
self-contained page covering both starter templates, all seven scaffolding actions
(concept/field/flow/panel/invariant/state/transition), and an editing surface (rename/delete a
concept, rename/retype/remove a field, remove a state) with `renamedFrom` recorded so a rename is
not a data-destroying drop-and-create. It reads and writes a local folder through
`window.showDirectoryPicker` and contains no `/api/` call of any kind, so R10.1's deleted
write-back door stays shut by construction.

**Residue, deliberately not built:** reference-typed and enum fields in the add-field forms,
multi-step flow authoring, and editing a flow's or panel's internals once created.

**Codemod.** None, and none is needed: no model file changes shape and no generated source
references the route once regenerated. Regenerate any app built before 2026-08-20 to drop the dead
route and the operator-UI button that pointed at it.

## 2026-08-19 — every label site accepts a per-locale object, not just a plain string (R5.6)

**What changes.** All 13 label-shaped fields in the model schema (`property.label`,
`workbenchAction.label`, `workbenchBandPicker.label`, `transactionDerivedField.label`,
`transactionUiState.label`, `lifecycleState.label`, `lifecycleTransition.actionLabel`,
`enumOption.label`/`displayLabel`, `presentationMetadata.label`/`shortLabel` — which covers both
`field.ui` and `concept.ui` via the shared `uiField`/`presentationMetadata` def, plus
`domainType.ui.label` at the AST layer even though it shares the same schema def — `actionMetadata.label`,
and `panelAction.label`) now accept `$defs/localizableLabel`: a plain string (**unchanged — every
existing model keeps validating and behaving exactly as before, a widening not a replacement**) OR
an object `{"default": "...", "<locale>": "...", ...}`. `default` is required whenever the object
form is used — the deterministic terminal fallback. Resolution order, implemented in
`com.npdev.kernel.i18n.LabelResolver` (new): exact locale-tag match (case-insensitive) → same-
language match ignoring region (`pt-BR` request against a declared `pt` entry, or vice versa) →
`default`. Never blank, never a random map entry.

Threaded through the full four-place chain (`JsonModelParser` → `ModelCompiler` →
`ModelResolver`'s specialize/extend merge, which now does a whole-value override — a specialization
declaring ANY label content, text or locale map, replaces the base's entirely, matching this
codebase's existing "override wins, no partial merge" convention elsewhere in the resolver → the
`CompiledModelCanonicalJson`/`Reader` canonical pair, which writes the object form only when a
label actually carries locale overrides so a plain-string label's canonical JSON is byte-identical
to before). Every existing `label`/`labelLocales`-shaped getter (`CompiledProperty.label()`, etc.)
keeps its old signature; `labelLocales()`/`getLabelLocales()` is a new, additive accessor. Records
constructed positionally outside `NPDevContract/dsl` (`CompiledProperty`, `CompiledPanelAction`,
`CompiledStateMachineState`, `CompiledStateTransition` — confirmed by grep across
generator/kernel/runtimehost test fixtures) keep their pre-existing constructor overload
unchanged; the widened shape is a new trailing-arg overload only.

**Server-side locale is not wired end to end yet.** Nothing upstream of `ExecutionContext` carries
a user locale today (no JWT claim, no header, no session field — confirmed by inspection of
`JwtAuthenticatedContextResolver` and the `RuntimeContextService` mustache template). This change
adds `ExecutionContext.locale()` (additive method, reads the existing generic `tags` map's
`"locale"` key — the same pattern `correlationId()`/`idempotencyKey()` already use — deliberately
NOT a new record component, since `ExecutionContext`'s canonical constructor is called positionally
by callers this change does not own) and `LabelResolver`, both in `NPDevKernel/kernel`. Wiring an
actual `Accept-Language`/`X-Tag-locale` header into `ExecutionContext.withTag("locale", ...)`, and
calling `LabelResolver` from the UI-metadata bundle builder, is a `NPDevRuntimeHost` change (that
module's `RuntimeUiMetadataController`/`RuntimeMetadataService`/`PanelRuntime` currently read
labels as raw strings off the generically-parsed compiled-metadata JSON tree) — out of scope here
and not yet done.

**Fixed the same day (EDIT-13, 2026-08-19).** The RuntimeHost half above landed same-day: the
generated `RuntimeContextService` now populates `ExecutionContext`'s `locale` tag from an explicit
`X-Tag-locale` header or `Accept-Language`, and `RuntimeUiMetadataController`/`RuntimeMetadataService`/
`PanelRuntime` resolve through `LabelResolver` before serving — proven live against a booted app
(three calls to the UI-metadata bundle endpoint: no header → default text, `X-Tag-locale: pt-BR` and
`Accept-Language: pt-BR,...` → the pt-BR text). See ledger item EDIT-13. This paragraph is
left in place, not deleted, because it is the accurate record of what R5.6 itself shipped; the fix
landed as a separate same-day item.

**Codemod.** `NPDevCli/dsl_v2_migration.py`'s new `migrate_label_locales(doc, locale)` — wired to
`npdev migrate label-locales --input <files-or-dirs> --locale <tag> [--write]` on 2026-08-25
(ledger item CLI-1; a stale copy of this paragraph, unfixed for six days, was what a
2026-08-23 audit read to (correctly, at the time) flag the gap) — widens every plain-string label site it
finds into `{"default": <original text>, "<locale>": <original text>}`, structurally (walks the
same shapes the parser recognizes, never a blind string replace), losslessly (the original text
survives byte-for-byte as both `default` and the locale entry), and idempotently (an
already-widened site is left alone). It is a no-op when `locale` is blank — this codemod does not
guess what locale an app's existing plain strings are in. Round-tripped against
`AppGen/apps/payment-webhook-rehearsal/definition/model.json` (18 real label sites): all 18
widened, collapsing the widened form back to a plain string reproduces the original document
byte-for-byte, a second run makes zero further changes, and `:dsl:validateModel` against both the
original and the widened file report the identical single pre-existing warning (unrelated to
labels) and zero errors.

## 2026-08-19 — remote packs must be signed, or accepted with an explicit flag (R8.7)

**What changes.** `npdev pack add` and `npdev pack update` now refuse a remote pack (any entry with
a non-empty `from` git coordinate) whose detached Ed25519 signature is missing, signed by an
untrusted key, or invalid — three distinct named refusals (`UNSIGNED`, `UNKNOWN_SIGNER`,
`BAD_SIGNATURE`). Every pack published before this change is unsigned, so **the next `pack add` or
`pack update` on any existing app with a remote pack coordinate will fail** until it is either
re-published signed or accepted once with `--allow-unsigned`, which records the decision permanently
in `npdev.lock` so a teammate can see the pack was taken on trust. Local (`$ref`) packs are entirely
unaffected — the gate only ever inspects entries with a `from`.

The default trust mode is `warn`, not `enforce`, precisely so this is a one-flag migration rather
than a hard wall; `enforce` (set in `npdev-trust.json` beside `npdev.lock`) additionally makes
`--allow-unsigned` inert. `UNKNOWN_SIGNER` and `BAD_SIGNATURE` are never bypassable in either mode.

**Blast radius, measured not estimated.** Running the full CLI suite after the gate landed broke
exactly four pre-existing tests, all of which call `pack add`/`pack update` against unsigned fixture
packs: `test_pack_catalog.PackAddFromCatalogRoundTripTest`, two in `test_pack_lock_tamper_guard.py`,
and `test_pack_publish_push.PackPublishPushRoundTripTest`. Each needed one line
(`allow_unsigned=True`) — which is exactly the migration a real consumer performs.

**Codemod.** None, and deliberately so: this is not a model rewrite. The migration is a human
decision about whether to trust an unsigned publisher, which is the whole point of the feature — a
codemod that silently added `--allow-unsigned` everywhere would remove the decision it exists to
force. Publishers close the loop with `npdev pack sign-keygen` then
`npdev pack publish --push --sign-with <keyfile>`.

## 2026-08-19 — `queries[].auditPolicy` / `procedures[].auditPolicy` removed from the schema (R5.1)

**What changes.** The `auditPolicy` field (`none`/`read`/`write`) on a `query` or `procedure`
declaration is no longer accepted — both object shapes have `additionalProperties: false`, so a
model that still declares it fails schema validation. It was schema-declared, parsed, compiled,
and round-tripped through the canonical JSON, but no validator, compiler pass, or kernel/runtime
code path ever read it to decide anything. Retired rather than enforced: the platform's real audit
trail is unconditional, not opt-in per query/procedure — every concept create/update/delete/restore
reached through the governed gateway is logged automatically (actor, timestamp, outcome, and — new
in this same change — a field-level before/after diff), regardless of what any query or procedure
declares. `tracePolicy` is unaffected and still works exactly as before.

**Codemod.** `python NPDevCli/npdev_cli.py migrate dsl-2 --write --input <model.json or directory>`
strips the dead key from every `queries[]`/`procedures[]` entry that declares it (structural, not a
blind string replace — every other field on the entry is left untouched). Already run against the
5 in-repo corpus models that declared it (medium-expense-approval's 3 copies, npdev-canary,
engine-probe); re-validated against the updated schema.

## 2026-08-19 — a generated app's background launcher moved into the emitter, and its log file moved with it (R9.4)

**What changes.** The duplicate-PID guard, port-conflict guard and log archiving used to exist only
in `Build-NpdevApp.ps1`'s inlined `$StartApp` text, so only AppGen-built apps had guarded launchers.
They now live in `OperationalRunbookEmitter`, which means **every** generated app gets
`Start-App.ps1`/`Stop-App.ps1` — plus new POSIX twins `start-app.sh`/`stop-app.sh`, where the
toolbox previously had exactly one `.sh` script.

**Your existing invocations still work.** `_ops\Start-App.ps1` and `_ops\Stop-App.ps1` exist at both
known paths — the outer `<OutRoot>\_ops` and `<OutRoot>\App\_ops` — under the same names and the same
calling convention. The outer pair are now two-line shims delegating to `App\_ops`, the same pattern
already used for `Run-FinalApp.ps1`/`Build-FinalApp.ps1`, so the guard logic exists in exactly one
place without breaking `Rebuild-And-Restage.ps1`, `New-AppConsole.ps1` or `Update-AppMetadata.ps1`,
all of which invoke those scripts by name at the outer path.

**What actually changes for you: the log file moved.** `Start-App.ps1` now writes stdout to
`App\logs\app-<UTC timestamp>.log` instead of a fixed `_ops\app.out.log`, and **no longer writes
`app.out.history.log` at all**. Anything tailing or parsing either of those two fixed filenames needs
to look in `App\logs\` and pick the newest `app-*.log` — which is what `New-AppConsole.ps1`'s own
status tail was changed to do in this same commit. The new location is deliberate: it is the `logs`
directory every regeneration already spares, and it shares R9.2's newest-20 retention pruning, so
background and foreground launches draw on one bounded budget rather than two unbounded ones.

**Codemod.** None — no model file changes shape, and no script invocation changes. The only migration
is the log path above, which is a read-side concern for tooling you own.

## 2026-08-18 — a `scheduleEvent` flow step with a non-zero delay no longer fires immediately (R2.4)

**What changes.** A flow step `"type": "scheduleEvent"` with `delaySeconds`/`delayMinutes`/`delayMs`
greater than zero used to publish its event **during the flow execution**, stamping the delay onto
the envelope as metadata "for a consumer to honor" — with no consumer that honored it. The canonical
demo's `AppointmentReminderDue`, modelled at `delayMinutes: 1440`, arrived instantly. It now writes a
PENDING `npdev_scheduled_event` row and is published by the R2.3 drain once `due_at` passes, so the
reminder actually arrives 24 hours later.

**`delaySeconds: 0` is unchanged in every respect** — same publish, same ordering, same synchronous
resume of waiting instances, byte-for-byte the old path. Zero-delay was deliberately *not* routed
through the table, which would have added a scheduler tick of latency to every model already using
it.

**Who is affected.** Any model with a `scheduleEvent` step whose delay is greater than zero. Because
the event is no longer published at execution time, within that execution it is now absent from
`ExecutionResult.getEmittedEvents()` and from the event store; a downstream step can no longer read
`$lastEvent` from a delayed schedule; and the step's trace info reports `scheduledEventName`/
`scheduledEventId` instead of `emittedEventName`/`emittedEventId`. There is also a new failure mode:
a delayed step returns `EVENT_PERSIST_FAILED` naming `DeferredEventScheduler` when no durable
scheduler is bound or the row cannot be written. That is deliberate — there is **no publish-now
fallback**, because silently firing a 24-hour reminder immediately is the exact defect this change
removes.

**Codemod.** None, and none is needed: no model file changes shape. Every affected model is already
spelled correctly — it simply now behaves the way it always read as behaving. A model that silently
depended on the instant fire should reduce its delay to `0`, which is a one-value edit and is the
honest expression of that intent.

## 2026-08-18 — the model/rule/orchestration editor draft endpoints are deleted (R10.1)

**What changes.** Every generated app's `AdminController` used to expose
`GET`/`POST`/`DELETE /api/admin/model/editor/draft`, `.../model/rules/draft`, and
`.../model/orchestration/draft` — server-side draft state, held in a plain static field, that a
save never wrote back into `model.json`. That was the only one-way door in the authoring loop: a
draft could silently diverge from the source model forever, and a full round-trip through it
dropped 14 of the DSL's root sections. All nine mappings (three draft kinds × GET/POST/DELETE) are
now deleted outright, along with their backing helpers (`DraftKind`, `saveDraft`,
`readDraftOrModel`, `buildEmptyDraft`) and the now-unused `NPDevModelProvider` dependency they were
the only consumer of. `GET /api/admin/model/export` and `GET /api/admin/model/ui` (`/ui-model`) are
unaffected — they are a separate, read-only projection of the compiled model, not the draft
mechanism. `POST /api/admin/model/sync-status` also stays; it only reports drift and never held
draft state.

**Who is affected.** The shipped React editor bundle (`static-react/`, no in-repo producer since
2026-08-17) called these endpoints to save drafts from its Model/Rule/Orchestration editor panels;
those saves now 404. This is an accepted, deliberate consequence of the owner decision recorded in
Ledger item EDIT-3 (Roadmap Collection 2026-08-18, R10.0): demote the shipped editor to a
read-only viewer and make CLI/MCP authoring (`npdev validate`/`npdev add`/hand-editing `model.json`)
the only write path, until R10.2 replaces the viewer with a surface emitted from the compiled model
itself. No model DSL shape changed and no existing `model.json` needs rewriting, so there is no
`npdev migrate` codemod for this entry.

## 2026-08-18 — `schemaLifecycle.strategy: RecreateOnAppStart` is deprecated in favour of `Ephemeral` (STOR-16)

**What changes.** There is now a fourth `schemaLifecycle.strategy`, `Ephemeral`, meaning *this
app's data is disposable*: on every start NPDev drops the tables the manifest declares it owns and
recreates them from the model — no diff, no impact report, no acknowledgment token. It exists
because there was no posture that said that. `DropAndRecreateOnStructureChange` +
`allowDestructiveRecreate` authorizes itemized column drops and type narrowings **only**; dropping a
concept, or any diff that cannot be itemized, still refuses and demands a token, which is right for
a database whose contents matter and useless for a throwaway one.

`RecreateOnAppStart` is now a **deprecated alias** of it, accepted and warned about rather than
removed. Measured 2026-08-17: the runtime read `strategy` at exactly one line, comparing it to
`DropAndRecreateOnStructureChange` — so despite the name, `RecreateOnAppStart` had no code path and
recreated nothing. `Ephemeral` is the behaviour that name always claimed.

**Who is affected.** Any app whose `db.definition.json` says `RecreateOnAppStart`. All 7 in the
corpus are `InMemory`, where "drop and recreate on boot" and "memory is empty on boot" are the same
statement — which is what made re-pointing the name safe by measurement rather than by assumption.
An app moving to `Ephemeral` on a **physical** engine is a real change in what happens to real rows,
and must declare it: `allowDestructiveRecreate: true`,
`destructiveRecreateConfirmation: "I_UNDERSTAND_ALL_DATA_IS_DELETED_ON_EVERY_START"`, and
`scope: "NpdevOwnedTablesOnly"`. The existing `I_UNDERSTAND_TABLE_DATA_WILL_BE_DELETED` token does
**not** authorize it: that one says "this particular change deletes data", and an author who typed it
once for a column drop has not agreed that every future boot starts from empty.

The wipe is scoped to manifest-declared NPDev-owned tables, never to the live schema, so an app
sharing a database cannot take a neighbour's tables with it. `ownership: ExternallyManaged` +
`Ephemeral` is refused at generation time.

**Codemod.** `npdev migrate db-lifecycle --input <dir> --write` rewrites the strategy string in every
`db.definition.json` it finds. It changes only that string: rewriting someone's
`destructiveRecreateConfirmation` on their behalf would be signing a sentence they never read, so a
physical-engine definition is migrated and then *told* what it still has to declare.

## 2026-08-17 — `NPDevEditor` is no longer part of this repository

**What changes.** The authoring editor's source tree (`NPDevEditor/`, its standalone Gradle build
and the `ui-react` npm project) has been parked outside this repo while other work takes priority.
Nothing about a generated app changes: the editor still ships in every FinalApp at
`/npdev-ui-react/`, served from the **built bundle committed under**
`NPDevGenerator/generator/src/main/resources/npdev-templates/static-react/`, which the generator
copies in exactly as before. That bundle is now a frozen input with no in-repo producer.

**Who is affected.** Anyone who built the editor from source in this repo. `npm run dev` inside
`NPDevEditor/ui-react` is no longer available here. Removed alongside it: the `frontend` gate
(`run-all-gates.ps1` now runs three T2 gates, not four), `run-editor-gate.ps1`,
`run-editor-complexity-check.ps1`, `run-frontend-gate*.ps1`, `Setup-EditorNodeModules.ps1`,
`statezip-npdev-editor.ps1`, and `check-generated-bundle-freshness.py` (its only declared
source→artefact pair was the editor's; with no source tree the question it asked has no subject,
and leaving it running against an empty pair list would have passed vacuously).

The npm-audit CI job and its dependabot entry were **retargeted, not deleted** — they now cover
`scripts/quality/json-schema-validator`, the remaining npm project with a committed lockfile, so
that security posture is preserved rather than silently lost.

**No codemod.** This changes no model DSL, no generated code layout and no runtime API, so there is
nothing for `npdev migrate` to rewrite.

## 2026-08-14 — the generated CRUD `list()` REST endpoint no longer returns an unbounded table (RUN-1/R8a)

**What changes.** `GET /api/{route}` (the typed per-entity list endpoint) and `GET
/api/concepts/{conceptName}` (the generic concepts controller's free-text-search fallback) now cap
at `ConceptQuery.MAX_LIMIT` (1000 rows — the same ceiling the platform's existing paginated `page()`
path already enforces per page) instead of materializing an entire tenant table into the JVM and
serializing all of it. Both responses now carry `X-List-Truncated` (`"true"`/`"false"`) and
`X-List-Limit` response headers so a caller can tell a genuinely-complete list from a silently
partial one — previously there was no signal at all. A concept with more than 1000 rows for a given
tenant is the only case affected; every existing concept under the cap is byte-identical.

**Who is affected.** Any generated app's hand-written or generated frontend code that calls the
plain list endpoint and assumes it always returns literally everything (rather than switching to
the already-existing paginated `GET /api/concepts/{conceptName}?page=&size=` route, or the new
`X-List-Truncated` header, once a concept grows past 1000 rows). `ConceptStore` gains a new default
method (`findAllCapped`) and `ConceptGateway` gains a new default method (`listCapped`) — additive,
source-compatible for every existing implementation; `com.finalexec.db.AuditingConceptStoreDecorator`
/ `TenantControlledConceptStoreDecorator` (both in `runtimehost-core`) each gain a forwarding
override of `findAllCapped`, following the same pattern their `query`/`aggregate` overrides already
established. The generated `{{entityName}}ServiceBase.list()` keeps its existing
`List<{{entityName}}>` signature; a new sibling `listCapped()` (returning
`ConceptListSlice<{{entityName}}>`) is what the REST layer now calls for the truncation flag.

**No `npdev migrate` codemod applies** — this is a runtime-behavior change, not a model/DSL
construct; nothing in an authored `model.json` needs rewriting. **Regenerating the app is the
migration**, same as any other generated-code-layout change.

**The two full-tenant-scan uniqueness pre-checks** (`existsUniqueInConceptStore`/
`existsUniqueCompoundInConceptStore` in `service-base.mustache`) are **explicitly NOT touched by
this change** — see ledger item RUN-1 for why (their `uniqueValuesEqual` case-insensitive/
whitespace-trimmed comparison semantics do not translate cleanly to a portable indexed SQL lookup
across all four engines without a real risk of silently changing which values collide; deferred as
its own follow-up rather than forced under this pass).

**Reference finders (`listBy*`, the auto-generated `GET /api/{route}/by/{name}/{value}` foreign-key
lookup every bonded field gets) are also explicitly NOT capped.** They filter AFTER fetching, so
capping their fetch would silently drop a legitimate match instead of just returning fewer rows —
worse than the bug this change fixes, and with no way to signal it (`listBy*` returns a raw
`List<{{entityName}}>`, not a `ConceptListSlice`). They keep calling the platform's original
unbounded `conceptGateway.list(...)` fetch, byte-identical to before this change.

## 2026-08-13 — a pack-derived concept's physical table name depends on the pack's own id + major version, never the importing app's alias (PK-2)

**What changes.** `packRef.as` overrides the LOGICAL namespace prefix only (`packId::Name` ->
`alias::Name`, unchanged, still alias-able) — it no longer flows into the PHYSICAL SQL table name.
A pack-derived concept's table now derives from `{realPackId}_v{majorVersion}_{plural}` instead of
`{aliasOrPackId}_{plural}`. Two apps importing the same pack under different aliases previously got
two incompatible physical schemas for identical data (`identity_users` vs `auth_users` for the same
`identity` pack); they now both produce `identity_v1_users`. REST routes are unaffected — they were
already, and remain, derived from the alias-preserving convention (`ControllerEmitter`/the generated
business UI), permanently decoupled from a pack's physical table name so a version bump never
silently breaks a client's bookmarked URL.

**Who is affected.** Every existing generated app that imports any pack (today: `identity`,
`workspace`, or a third-party pack). `SqlIdentifierSupport` gains two new methods
(`physicalTableNameSource`, `aliasPreservingTableName`); `ModelAst`'s canonical constructor grows one
new parameter (`physicalQualifierByConceptName`, a `Map<String,String>`, side-channel only — never
round-tripped through the compiled model's canonical JSON, since it's consumed once at compile time).

**No manual `npdev migrate` step exists, and none is needed.** `SchemaRealizationEmitter` now
detects a pack-driven physical-name change automatically (comparing the concept's real table name
against what the pre-PK-2, alias-preserving derivation would have produced) and emits it into the
same `businessTableRenames` manifest key `renamedFrom`-driven renames already use — the existing
schema-lifecycle engine performs an in-place `ALTER TABLE ... RENAME`, not a drop-and-add, proven
safe and idempotent by `SchemaLifecycleExecutorTableRenameTest`. **Regenerating the app is the
migration.** Expect `UserDatabaseDefinitionLoader.fingerprintInputs`'s hash to show a mismatch on the
first post-upgrade boot — that is expected, not a red flag, and resolves via the same rename path.

## 2026-08-13 — a generated app's own source tree no longer contains most of RuntimeHost (BT-1)

**What changes.** `NPDevRuntimeHost/src/main/java` (311 files) is split: 244 app-independent files
(no `com.npdev.generated.` reference — `scripts/proofs/classify_runtimehost_sources.py`) move into
a new, independently-built module, `NPDevRuntimeHost/runtimehost-core`, shipped as a precompiled
`runtimehost-core-<version>.jar` (+ a `-sources.jar`) staged alongside every other kernel/adapter
jar (`scripts/runtimehost/sync-runtimehost-libs.ps1 -BuildLocalJars`, `npdev setup`) and consumed
via the SAME `implementation fileTree(dir: npdevRuntimeHostLibsDir, ...)` dependency a generated
app's `build.gradle.template` already declares. The other 67 files (app-coupled, plus
`FinalExecApplication.java` — Spring Boot's Gradle plugin only auto-detects a `@SpringBootApplication`
class from the app's own compiled sourceSet, not a dependency jar — and 17 files deliberately
excluded from compilation today by the manifest-driven allowlist, which would otherwise have shipped
unconditionally once physically split out) still live in `NPDevRuntimeHost/src/main/java` and are
still copied into, and recompiled by, every generated app exactly as before.

**Who is affected.** A developer debugging a generated app who is used to finding RuntimeHost's own
source directly under `<app>/src/main/java/com/finalexec/...` — auth filters, control-panel
controllers, monitoring, scheduling, publication/source-mutation services, and 241 other files —
will no longer find it there; that source now lives only in `NPDevRuntimeHost/runtimehost-core`
(if working from a full platform checkout) or in the staged `runtimehost-core-<version>-sources.jar`
next to the app's other dependency jars (attach it in an IDE the same way any other sources jar is
attached). Nothing about a model's own authored files, a generated app's REST surface, or its
runtime behavior changes — every relocated class keeps its original package
(`com.finalexec.api`/`com.finalexec.npdev.service`/etc.), so `com.finalexec`-qualified references
in application code, tests, or documentation are unaffected. The 3 controllers named in
`runtime-supported-controllers.json`'s `allowedControllers` that are app-independent
(`RuntimeMetadataValidationController`, `RuntimeSchedulesController`, `StorageSummaryController`)
moved too; their routes are unchanged and were verified live (booted a real assembled app, hit
`GET /api/runtime/schedules`, `POST /api/runtime/metadata/validate`, `GET /api/admin/storage/summary`,
all 200).

**Why.** Every generated app recompiled all 311 files on every build, even though 244 of them never
vary per model. `scripts/proofs/run-scale-proof.ps1`'s 100-concept rung measured a ~25% faster
`gradlew build` and ~48% faster boot after this change (see the commit that records the measurement
for the full before/after table and its caveats) — the number `BT-2` (sealed-pack precompilation, a
much larger future card) depends on to decide whether it's worth doing at all.

**No codemod.** Nothing in a model, an authored `config.json`/`db.definition.json`, or the shape of
a generated app's REST API changes — regenerate with `npdev generate app` (after
`sync-runtimehost-libs.ps1 -BuildLocalJars` or `npdev setup` once, to stage the new jar) and an
existing model's generated app looks and behaves identically, just with a smaller own source tree.

## 2026-08-13 — `field.type`/`domainType.baseType`/`schemaObject.type` gain `decimal`; `SchemaAst`/`CompiledSchema` each grow two constructor params (R5)

**What changes.** A new DSL field type, `decimal`, joins the closed enum on `field.type`,
`domainType.baseType`, `eventPayloadField.type` and `$defs.schemaObject.type` in all four mirrored
copies of `model.schema.json`. A `decimal` field compiles to `java.math.BigDecimal`, persists as
`NUMERIC(p,s)` (precision/scale default to 19,4 when not declared; declare them via new `precision`/
`scale` sibling properties on `field`/`schemaObject`, the same shape as the existing `maxLength`).
`SchemaAst`'s and `CompiledSchema`'s canonical constructors each grow two new `Integer` parameters
(`precision`, `scale`), inserted right after `maxLength`.

**Who is affected.** Any code outside this repo constructing `SchemaAst`/`CompiledSchema` via their
19-parameter canonical constructor directly (rather than one of the shorter delegating overloads,
which are unchanged) would no longer compile. In this repo, the three call sites that use the
canonical constructor (`JsonModelParser.parseSchema`, `ModelCompiler.toCompiledSchema`/
`mergeSchemas`) were updated in the same commit; every other constructor caller found in this repo
uses a shorter overload and needed no change. No existing model is affected — `decimal` is a new
enum value and `precision`/`scale` are new optional properties, so every model that validated before
this change still validates identically.

**Why.** M1 ("it can model a business") needs an exact numeric type — every existing sample worked
around its absence by encoding money as `priceCents`-style integers, which cannot express a tax rate
or an exchange rate without inventing a second workaround per use.

**No codemod.** Purely additive: a new enum value and two new optional schema properties. No
existing model references `decimal`, so there is nothing to rewrite.

## 2026-08-10 — `SqlDialect.requiresOrderByForPagination()` is removed (STOR-13)

**What changes.** The method is gone from the `SqlDialect` interface and from all four
implementations. Nothing replaces it: `requireOrderedForPagination(String)` already demands an
`ORDER BY` of every engine, so the per-engine answer could never change an outcome.

**Who is affected.** Any implementation of `SqlDialect` outside this repo, which would no longer
compile against the interface — delete the override. In this repo, the four dialects and one
anonymous test stub, all updated in the same commit. No caller is affected, because there was none:
that is the defect this removes.

**Why.** Shipping an unconditional rule alongside a flag that reads like it gates the rule invites
the next reader to write a conditional that cannot exist. Conformance vector P3 pins the refusal to
every engine on purpose — injecting an order on the one engine that needs it hides the difference
from the model and still returns overlapping pages.

**No codemod.** A codemod rewrites models and call sites; this method had neither.

## 2026-08-10 — `_ops/resolved-db-plan.json` records app paths RELATIVE to the app (PORT-2)

**What changes.** `finalAppPath` and `opsRoot` were absolute paths on the generating machine; they
are now `"."` and `"_ops"`, resolved against the app directory at read time — the same treatment
`resolvedDataRoot` received in PORT-1. `Run-FinalApp.ps1`, `Build-FinalApp.ps1` and
`README_RUNBOOK.md` no longer name an absolute app location either. `runtimeHostLibsDir` stays
absolute (it is a machine-level cache, not part of the app) but is now overridable via
`NPDEV_RUNTIMEHOST_LIBS` and is dropped when the recorded cache is not present locally.

**Who is affected.** Anything reading `resolved-db-plan.json` and expecting `finalAppPath`/`opsRoot`
to be absolute. In this repo that is `NPDevCli/npdev_cli.py`, updated in the same commit.
`NPDevManager` mentions the file only in a doc comment and parses none of these fields.

**Why.** A copied or shared app's toolbox operated the ORIGINAL app: `_ops/Run-FinalApp.ps1` ran the
jar at the path the app was generated in. Not a failure — a silent success against the wrong
artefact. Someone who copied an app, edited it, and pressed run was running the copy they had not
edited.

**No codemod.** Nothing in a model references these paths, and a regenerated app is correct by
construction. An app generated before this change keeps working where it was generated; copy it and
it will not.

## 2026-08-10 — a generated app keeps its database BESIDE ITSELF, at `<FinalApp>/data` (PORT-1)

**What changes.** The data root, and therefore `spring.datasource.url`, is app-relative instead of an
absolute path on the machine that generated the app:

| | before | after |
|---|---|---|
| `spring.datasource.url` (H2Local) | `jdbc:h2:file:D:/…/Build/databases/<app>/<db>;…` | `jdbc:h2:file:./data/<db>;…` |
| `spring.datasource.url` (H2Server) | `jdbc:h2:tcp://host:port/D:/…/<db>;…` | `jdbc:h2:tcp://host:port/./data/<db>;…` |
| `npdev.database.data-root` / `_ops` plan `resolvedDataRoot` | absolute | `data`, or `data/<generated name>` |
| H2Server `-baseDir` | the data root | the FinalApp directory |

**Who is affected.** Everyone with an existing app on H2Local or H2Server: **your database does not
move itself.** The app will create a new, empty one at `<FinalApp>/data` on the next boot. To keep
your data, copy `<Build>/databases/<appId>/*` into `<FinalApp>/data/` before running it, or start the
app with `--spring.datasource.url=` pointing at the old file. Server engines (Postgres, MySQL, SQL
Server) are unaffected — their URLs are built from host/port and never contained a path.

Also: a `db.definition.json` that declares `database.h2FilePath`, or an H2Server
`database.jdbcUrl` containing an absolute path, is now REFUSED at generation time — NPDev derives an
app-relative path and cannot honour or verify an absolute one. Remove `h2FilePath` (nothing reads it),
or rewrite the URL's path as `./data/<databaseName>`. The refusal message says both.

**Why.** The absolute path was resolved at BOOT, so a generated app handed to anyone else tried to
open its database on a drive they may not have. It is the most serious of PORT-1's six leaks and the
only one that stops an app working. Proved fixed by copying an entire built FinalApp to a path
sharing no ancestry with the workspace and booting it there.

**Regeneration keeps your data.** `<FinalApp>/data` is now spared by both wipes (`Build-NpdevApp.ps1`
and the generator's `deleteBeforeMount`), so the schema-evolution paths that only run against an
existing database still have one.

**No codemod.** Nothing in a model references these paths — the value is derived, and the two
`db.definition.json` fields above are refused with a message naming the fix rather than rewritten,
because choosing where someone's existing database should end up is not a decision a codemod can make
for them. Same reasoning as the `wmsoffice` entry below.

## 2026-08-10 — the `wmsoffice` profile's JWT key paths are now relative and overridable (PORT-1)

**What changes.** `application-wmsoffice.yml`, which ships in every generated app via the shared
RuntimeHost template, had `public-key-path` and `private-key-path` set to absolute paths under the
AUTHOR's build directory. They are now
`${NPDEV_WMSOFFICE_KEYS_DIR:./wmsoffice-keys}/jwt-{public,private-pkcs8}.pem`.

**Who is affected.** Only an app that activates the `wmsoffice` Spring profile — for everyone else
the file was, and remains, inert. If you activate it, either put the keys in `./wmsoffice-keys`
beside the running app or set `NPDEV_WMSOFFICE_KEYS_DIR`.

**Why.** The file's own comment argued it was "inert for any app that doesn't activate the profile,
so it's safe to ship". Inert is not the same as harmless: every generated app, for every user,
carried one machine's filesystem layout and named its key material. Found by the first out-of-tree
generation this repo has run (`scripts/hygiene/check-out-of-tree-generation.ps1`), which reproduced
it independently as F7 from the third-person trial.

**No codemod.** Nothing in a model or in generated code references these paths; the change is a
default in a template resource.

## 2026-08-09 — an app's `_ops` toolbox and its database identity are now per-APP, not per-FOLDER (QUAL-3)

**What changes.** Two things move, and they are one defect:

1. `_ops` is emitted INSIDE the FinalApp (`<FinalApp>/_ops`), not beside it (`<FinalApp>/../_ops`).
2. `npdev init` now writes a `manifest.json` declaring the app's id. The generator already prefers
   that manifest over inferring an id from the directory layout, so `npdev init D:\Apps\my-app` now
   yields `my-app` where it previously yielded `Apps`, the parent folder. `containerName`, the
   database name and the data root all derive from it.

**Why.** Both encoded "the toolbox/identity belongs to the parent directory". Measured with two real
apps generated into one folder: both resolved to `appId=qual3`, `containerName=npdev-qual3` and data
root `Build/databases/qual3`, and both shared one `_ops/resolved-db-plan.json`. `npdev db status
--app <app-a>` answered about `app-b`. They were not two apps sharing a toolbox — they were one
database with two front doors, and `npdev db reset` for either destroyed the other's data while
reporting success. The acknowledgement token does not protect against this: the user types it
correctly, for the app they intend, and different data is deleted.

**Identity is DECLARED, not inferred better.** The obvious fix — "if the definition's directory is
not called `definition/`, that directory is the app" — was implemented, measured, and reverted: 25
corpus definitions live in a directory called `Input` with no manifest, and that rule collapsed all
25 onto `appId=Input`, a wider collision than the one being fixed and inside the corpus rather than
a user's folder. It also broke `UserDatabaseDefinitionDeclaredConnectionTest`. Path shape cannot
tell an app directory from a wrapper directory, so it is no longer asked to.

**Codemod: none, and none is possible.** No model content changes. Instead the READER carries the
compatibility: `_find_ops_root` prefers the app-local toolbox and only falls back to the legacy
shared location when no app-local one exists, printing `using the legacy SHARED toolbox at <path> --
it may describe a different app than the one you named`. Regenerating an app moves it to the new
layout. An existing app can also be fixed by hand by adding a `manifest.json` with an `id`.

**What breaks, and for whom.** An app generated before this change keeps working via that fallback,
with the warning. Once it gains a manifest its database identity changes (`npdev-Apps` →
`npdev-my-app`), so it connects to a NEW, empty database; the old one still exists under its old
name and can be dumped and restored if it held anything. Every corpus layout
(`<App>/definition/...`, `<App>/Input/...`) is unaffected — those already carry a manifest or
resolve correctly through the unchanged fallback, pinned by `AppIdentityIsolationTest`.

## 2026-08-09 — SQL identifiers are now QUOTED when the target engine reserves them (STOR-6)

**What changes.** A model field named `order`, or a concept whose table realizes to `rows`, now
emits `` `order` ``/`[order]`/`"order"` in the engine's own quoting syntax, and the runtime queries
it the same way. Nothing else moves: quoting is CONDITIONAL, so an identifier no engine reserves is
emitted exactly as before.

**Codemod: none, and none is possible.** A model that hits this could not generate a runnable schema
before, so there is no existing behaviour to migrate. Measured over the corpus, 4 models x 3
engines: 10 of 12 emit byte-identical DDL, and the 2 that move (`rank` on MySQL, `plan` on SQL
Server) move from broken to working.

**What breaks, and for whom.** `SqlDialect` gained abstract `isReservedIdentifier(String)`. Any
implementation outside this repo must add it. There is no default: a dialect that silently answered
"nothing is reserved" would restore this defect for its engine while every test stayed green, which
is the X0 rule this interface exists to enforce.

**Three seams, not two.** The generator emits the DDL, `JdbcBusinessConceptStore` reads and writes
rows, and `SchemaLifecycleExecutor.quotedIdentifier` serves the 40 schema-lifecycle sites that only
run when a column CHANGES on an existing database — the third was found by a live run, not by the
plan. They are pinned together by the twin-pair rule `sql-identifier-quoting-three-seams`, because
quoting one alone is worse than quoting none: the app builds, boots, and cannot find its own table.
`SchemaLifecycleExecutor.safeIdentifier` deliberately stays UNQUOTED for the places a name goes into
a string literal (`information_schema` guards, SQL Server's `sp_rename`).

## 2026-08-09 — `db.definition.json`: a `jdbcUrl` / `h2FilePath` that CONTRADICTS the real connection is now refused (STOR-8)

**What changes.** `database.jdbcUrl` and `database.h2FilePath` are still accepted. A value that
DISAGREES with the connection NPDev will actually make now fails at generation time, naming both the
declared value and the real one.

**Codemod: delete the key, or fix it.** There is nothing to migrate mechanically — a contradicting
value was already not being honoured, so removing it changes no behaviour. `npdev migrate` needs no
rule here, and the refusal message tells you which of the two you meant.

**Why this is a fix and not a restriction.** Both fields read as authoritative. `h2FilePath` is
consulted by nothing at all; `jdbcUrl` is consulted only for H2Server, where `resolveHost`/
`resolveHostPort` parse the host and port out of it and everything else is ignored. So a user who
pointed `jdbcUrl` at an existing production database got **no error, no warning, and a connection to
a different database** — and could then write to it. That is the X0 silent-answer rule broken in the
storage layer, where it is least visible and most expensive.

**The blanket refusal was measured and rejected.** The obvious change was to refuse both fields
outright. **Twelve app definitions set one of them — four of them official samples** (AuxScreen,
Pigmentampa, WmsOffice, WordLab) — and every one declares exactly what NPDev composes anyway.
Refusing the field would have broken all twelve to fix a hazard none of them has. So the guard is on
DISAGREEMENT, and options are ignored when comparing (`MODE=`, `DB_CLOSE_ON_EXIT=`) because failing
on those would be the noisy gate this project refuses everywhere else.

**Honouring an explicit URL remains unbuilt, deliberately.** It is a feature, and it raises a real
question — does an explicit URL bypass the identity check that stops two apps sharing a database? —
which deserves its own design rather than being smuggled into a cleanup.

## 2026-08-08 — `database.engine` gains `MySQL` and `SqlServer` (storage/PLAN.md S4b/S5)

**Not a breaking change — widened, not narrowed. No codemod needed, and that is a claim, not an
omission.** Every existing `db.definition.json` validates identically: `Postgres`, `InMemory`,
`H2Local` and `H2Server` keep their exact meaning, their exact conditional requirements, and their
exact generated output. The enum grew by two values; nothing was renamed, removed or retyped, so
there is no model text for `npdev migrate` to rewrite.

Threaded: `schemas/ai/user-db-definition.schema.json` (enum + a host/port/username/password
requirement for each new engine, matching Postgres's), `DatabaseEngine` (two new values on the
EXISTING `storageMode` axis — both `jdbc`, because that second string is the split a document engine
will use, not a dialect name), `UserDatabaseDefinitionLoader` (driver, JDBC URL, default port,
container naming), and `SqlDialects` (registry).

**`MySQL` and `SqlServer` are SUPPORTED** as of 2026-08-09, run `31296993259` -- and this entry
spent a long time saying the opposite, correctly, so the change is worth stating precisely.

The bar was never "the dialect passes unit tests". It was: **a generated app boots, serves and
persists on this engine, in CI.** That is now true for both, in the same run, in the same job as
Postgres:

| assertion | MySQL 8.4 | SQL Server 2022 |
|---|---|---|
| boots -- schema realized by NPDev's own engine | pass | pass |
| non-BMP unicode round-trips (`cafe (coffee) (rocket)`) | pass | pass |
| filtered + ordered + paginated query | pass | pass |
| rows survive a restart | pass | pass |
| Tier C: nullable column added, rows preserved (E1) | pass | pass |
| Tier C: `renamedFrom` MOVES data (E2) | pass | pass |
| Tier C: nullability and unique/non-unique enforced (I2/I3) | pass | pass |
| the five `_ops` operations, byte-identical to Postgres's | pass | pass |

**Eight defects stood between "the dialect is complete" and this**, each invisible until the one
before it was fixed, and every one of them found by building the artifact a user actually runs:

| # | what | id |
|---|---|---|
| 1 | the app template declared no MySQL/SQL Server **JDBC driver** | STOR-4 |
| 2 | NPDev's own internal tables key on `TEXT`, which neither engine can index | STOR-4 |
| 3 | the realization script is written in Postgres/H2 **guarded-DDL idioms** | STOR-5 |
| 4 | a text column has THREE roles and only two were ever asked about (`TEXT DEFAULT` is MySQL error 1101) | STOR-7 |
| 5 | a row lock is a suffix on three engines and a **table hint** on SQL Server | STOR-9 |
| 6 | five more two-engine assumptions between "it boots" and "it works" -- a Postgres-by-default dialect probe, UUID bound as a serialized Java object, timestamps read back unbindable, a schema differ comparing the catalog against a type the emitter never wrote, a two-way column rename | STOR-10 |
| 7 | a Postgres-only SQLSTATE, so an app booted once and **never again** | STOR-12 |
| 8 | on MySQL a create violating `unique: true` returned **200 and overwrote the row that held the value** | STOR-11 |

**#8 is the one to read.** It was known and documented -- `MySqlUpsertStrategy`'s javadoc described
the divergence exactly -- and then closed with "nothing in NPDev's generated schema puts a second
unique index on a table it also upserts by id today". That sentence was false when written: any
field declaring `unique: true` produces exactly that shape. A record correct about the ENGINE and
wrong about NPDEV is the more dangerous half, because it turns a live hazard into a closed question.

**What is still true and worth knowing** (these are differences, not defects, and each is declared
at the point of choice by `npdev engines` and by the generated `.env.example`):

- **MySQL commits implicitly on DDL.** A migration that fails partway CANNOT be rolled back --
  earlier steps are already permanent. NPDev reports this truthfully (`PartialApplicationTruth`)
  rather than claiming a rollback it did not perform.
- **SQL Server has no suffix row cap** (`TOP` is a prefix), so `SqlDialect.rowLimit()` throws there
  rather than returning a plausible wrong answer. Boundary **B29**; zero production call sites --
  every real site asks `rowLimited()`, which every engine answers.
- **Identifiers are not quoted** (`STOR-6`, open): a field named `value`, `order` or `rows` produces
  DDL the engine rejects. This is engine-INDEPENDENT -- it bites H2 and Postgres too -- and is not a
  MySQL/SQL Server limitation.


`npdev engines` marks MySQL and SQL Server EXPERIMENTAL and says why **at the point of choice**, in
the CLI, in the Manager's dropdown and in `docs/reference/USING_MYSQL_AND_SQL_SERVER.md` — all from one
registry, so none of them can drift into claiming otherwise.

## 2026-08-08 — `build.javaVersion`'s upper enum removed (ROUND2_PLAN.md R1c)

**Not a breaking change — widened, not narrowed.** Every config that validated under the old
`enum: [17, 21]` still validates identically. What's new: any integer `>= 17` is now accepted at
the schema/validation layer, with no upper bound — the 3rd-party user who originally asked for "a
newer Java version" (below) wanted this future-proofed against every Java version to come, not
renegotiated every time a new JDK ships.

Threaded: all 3 `config.schema.json` mirrors (`build.javaVersion.enum` → `build.javaVersion.minimum:
17`), `GeneratorMain.resolveJavaVersion` (the `SUPPORTED_APP_JAVA_VERSIONS` allowlist replaced with a
floor-only check), `GeneratorMainJavaVersionResolutionTest` (new cases: accepts 25, accepts a
version that doesn't exist yet, rejects below the floor).

**What still gates a value above 21 in practice, and everything that had to move to make it real:**
every generated app's bundled Gradle wrapper (`NPDevRuntimeHost/gradle/wrapper`) moved 8.5 → 9.5.1,
`foojay-resolver-convention` 0.8.0 → 1.0.0, `org.springframework.boot` plugin 3.3.2 → 3.5.16 (its
`bootJar` task called a Copy API method Gradle 9 changed), ArchUnit 1.3.0 → 1.4.2 and Mockito
5.11.0 → 5.23.0 / Byte Buddy → 1.17.7 (both couldn't read/instrument Java 25's class file format).
Two more bugs surfaced only by actually booting a packaged jar as a real external process — the
`application-step0.yml` "zero-setup trial" profile never cleared an inherited
`spring.autoconfigure.exclude=DataSourceAutoConfiguration,...` (an empty-string YAML override was
silently ignored; fixed with proper `exclude: []` list syntax), and three `NpdevObservabilityConfig`
beans (`traceSummaryStore`/`executionSummaryStore`/`eventMetaStore`) registered a dual-interface
adapter instance under two type-assignable bean names, breaking any plain
`TraceStore`/`FlowInstanceStore`/`EventStore` injection once a real `DataSource` was available for
the first time. Full chain, live-verification, and how each was isolated as genuinely new (not
pre-existing): `REG-143`. Platform modules (dsl/kernel/generator/adapters/runtimehost source) are
unaffected — they stay on Gradle 8.5 / Java 17; only the template shipped inside every *generated
app* moved.

No `npdev migrate` codemod needed — nothing here requires rewriting an existing config to keep
working.

## 2026-08-07 — `config.json` gains an optional `build` block (deps-and-java/PLAN.md, per-app Java level + declared dependencies)

**Not a breaking change — added, not modified.** `config.json`'s new `build.javaVersion` (originally
17 or 21, default 17 — see the entry above for the same-day widening) and
`build.repositories[]`/`build.dependencies[]` are all optional; an app with no `build` block
generates and behaves exactly as before this change. No `npdev migrate` codemod needed — the
stability policy's codemod rule is for changes that require rewriting an EXISTING model/config to
keep working, and nothing here does.

## 2026-08-03 — `npdev migrate bounded-contexts` codemod; ADR-0011 D4 gap fixed (S3, docs/adr/ADR-0011-bounded-contexts.md addendum)

**Not a breaking change to any existing model — stated plainly, not overstated.** `contexts[]`
(S2, 2026-08-03) was already optional and backward-compatible; this entry is about the codemod that
now exists for authors who want to *adopt* it, plus a real bug fix underneath it.

**The codemod:** `npdev migrate bounded-contexts --input <definition-dir> [--write]`
(`NPDevCli/dsl_v2_migration_bounded_contexts.py`) wraps a model's whole authored content into one new
context. Dry-run by default. It physically relocates any `$ref`-referenced concept/plugin/fragment
files into a `contexts/<name>/` subtree that mirrors their original relative layout — every `$ref`
string stays byte-identical — rather than rewriting paths with `../`, which `model.schema.json`'s
`localModelRef` pattern forbids outright (a corrected premise from the drafting spec, not a design
choice with alternatives; see the ADR addendum for the full reasoning).

**The bug fix, found by running the codemod against real content:** ADR-0011's D4 ("no physical table
prefixing") was accepted but never implemented — a context-qualified concept's table was silently
prefixed exactly like a pack-qualified one (`SqlIdentifierSupport.toSnake` folds `::` into `_`
unconditionally). Fixed in `ModelCompiler.tableNameSource`, gated on the model's own declared
`contexts[]` names so pack-table-prefixing is completely unaffected. A second, smaller gap
(`flowStep.scope` never qualified alongside its concept) was fixed alongside it in
`ModelSourceResolver`. Both are live-proven on a WmsOffice scratch-copy trial
(`__OutsideRepo/s3/wmsoffice-migration-trial-evidence.txt`) — table names, DB schema, and generic-CRUD
REST routes are identical before/after a real migration; only concept identity and the generated Java
class name change, D1's intended qualified-identity consequence.

**No corpus-wide `npdev migrate` sweep** — `contexts[]` stays optional indefinitely (§0 of
`S3_SPEC.md`, confirmed). `AppGen/apps/pack-sample` was migrated for real (the only corpus model
combining a concept `$ref` and a pack `$ref`); every other corpus model, including live WmsOffice, is
untouched — the trial proved the codemod safe, it does not by itself make migrating WmsOffice useful,
and the owner's call was not to.

## 2026-08-02 — built-in `workspace` pack: `Preference` concept retired in favor of `PropertyValue` (RC-A2, Move 14 Phase B item B1)

`Preference(id, userId, category, prefKey, prefValue)` is replaced by
`PropertyValue(id, scopeType, scopeId, propKey, propValue)`, with a new unique index
`(tenant_id, scopeType, scopeId, propKey)` (`tenant_id` implicit, generator-injected on every
composite unique like all business tables). This is the storage layer for the scoped-property
cascade RC-A1 already declared in the DSL (`properties[]`/`propertyScopes[]`, Wave 6) but had
nothing to resolve against yet.

**Why the shape had to change, not just the name:** `Preference`'s `category`/`userId` pair could
not express the cascade's core rule — row presence is the is-set signal (a row with
`propValue = NULL` means explicitly set to null at that scope; no row at all means inherit from the
next-least-specific scope) — because nothing distinguished "this scope never declared an opinion"
from "this scope explicitly declared no value." `scopeType`/`scopeId` name an arbitrary declared
`propertyScopes[].name` and its resolved instance id directly, which is what RC-A3's resolver
(`PropertyResolver.resolve()`/`.explain()`, not yet built — next item) needs to walk the cascade
correctly.

**No `npdev migrate` codemod, deliberately** — same posture as the 2026-07-28 aggregate-boundary
entry below: there is nothing to mechanically rewrite because there are no witnesses. Measured, not
assumed, before writing this entry (Move 14 Phase B item B0, `__OutsideRepo/move13-helpers/
rc-a2-row-count-evidence-2026-08-02.txt`): zero corpus models (`AppGen/apps/**`, `NPDevSamples/**`)
declare `"Preference"` anywhere, and a live row count against every H2 database that actually
realizes the table (`wmsoffice`, plus a leftover `reg39-healthy-control` REG-39 fixture) returned 0
rows in both. `Preference` was realized as a table purely because the built-in `workspace` pack
declared it and `WmsOffice` includes that pack — nothing ever read or wrote it (no resolver existed
to). The next boot of any app including the `workspace` pack will see the old `workspace_preferences`
table as an orphaned/destructive schema diff through the existing schema-lifecycle acknowledgment
mechanism (LNCH-1 P6) — expected and correct, not a gap this entry needs to paper over.

**Swept:** the one private copy of the `workspace` pack (`AppGen/apps/_official/WmsOffice/
definition/packs/workspace/pack.json`, confirmed byte-identical to the built-in before this change —
Move 13's REG-39 drift hazard needs multiple copies and/or existing drift, neither present) was
updated identically in the same commit; `rc-a2-preflight.py`'s private-copy comparison confirms
`[IDENTICAL]` again after the sweep.

## 2026-08-01 — `queries[].where` grammar now accepts `:name` bind placeholders bound against a declared `parameters[]` (REG-101, Move 12 P1.4)

Widens, not breaks, the LC-P0 grammar directly below: a `:name` literal (previously always refused
as "neither a quoted string, a number, nor a boolean") now parses as a bind placeholder, resolved
against the query's declared `parameters[]` at compile time and against a caller-supplied value map
at runtime (`ConceptQueryPredicateCompiler.compile(where, parameters, boundParameters)`). An
unbound or undeclared placeholder is still refused by name (X0), never defaulted. No existing valid
`where` stops compiling — every accepted-before shape is still accepted — so no `npdev migrate`
codemod is needed; only new grammar became legal.

The grammar itself moved to `NPDevContract/dsl` (`com.npdev.dsl.v1.query.QueryPredicateGrammar`) so
`PackValidation.validateQueries` can refuse an uncompilable `where` at AUTHORING time, not just at
runtime — the durable fix REG-101's own detail asked for. `scripts/quality/check-query-predicate-compilable.py`
(the Python reimplementation of the same grammar, AI-knowledge gate step 22) and
`scripts/quality/query-predicate-allowlist.json` are both **deleted**: the corpus-wide check that
script existed for is now done by the real Java validator via `scripts/quality/validate-corpus.py`,
which already runs `SemanticValidator` over every corpus model.

`pack-sample`'s `SalesByStore` (`where: "storeId == :storeId"`, REG-101's own witness, filed
2026-07-31) is the proof: it now compiles clean and, once bound, returns exactly the matching
store's rows — proven live in
`ConceptQueryPredicateCompilerParameterSubstitutionTest`. REG-101 → DONE.

## 2026-07-31 — a declared `queries[].where` the engine cannot compile is now an ERROR, not silently unenforced (LC-P0)

`ConceptQueryFilterSupport` used to hand-parse a `where` with `indexOf("==")` and, per its own
javadoc, leave "a clause outside this shape … unenforced (rows pass through unfiltered)". It now
compiles the predicate with `ConceptQueryPredicateCompiler` and throws
`QUERY_PREDICATE_UNSUPPORTED` (a named `UnsupportedPredicateException`) for anything outside:

```
where   := clause ( "&&" clause )*
clause  := field op literal        op := == | != | >= | <= | > | <
literal := 'text' | number | true | false
```

**What now works that never did:** multi-clause `&&`, the ordered comparisons (`> >= < <=`), a
literal containing `&&`, and `>=` not being mis-read as `>`.

**What now fails loudly that used to return a wrong answer silently:** `||`, `in (...)`, functions
(`upper(x) == …`), nested paths (`a.b == …`), unquoted non-numeric literals, and unsubstituted
`$`/`:` references.

**There is no `npdev migrate` codemod, deliberately, and this is the one entry here without one.**
A codemod rewrites a declaration whose meaning is known; these declarations never had a working
meaning — the engine was ignoring them, over-filtering them to zero rows, or inverting them. There
is no correct automatic rewrite for "your filter never worked"; the author has to say what they
meant. What ships instead is a **detector**:
`scripts/quality/check-query-predicate-compilable.py` (AI-knowledge gate step 22) fails on any
corpus `where` that will now be refused, so this is found by a gate rather than by a running app.
(**Superseded 2026-08-01** — see the entry above this one: the detector and its allowlist are both
deleted, their job now done by the real Java validator at authoring time.)

Its first run found one: `pack-sample`'s `SalesByStore` declares `where: "storeId == :storeId"`
with a matching `parameters[]` entry that **nothing substitutes** — so that query has returned zero
rows for its whole life. Filed as **REG-101**, closed 2026-08-01.

Three prior behaviours are pinned as a before/after table in
`ConceptQueryFilterSupportRedTest`, including the one the finding itself got wrong: a 2-clause
`AND` returned **zero** rows, not "every row".

## Removal trigger (not yet a breaking change): the six retired `transaction.metadata` keys

`recompute`, `derived`, `computed`, `actions`, `visibleWhen`, and `bandPickers` under
`autoPanel.transaction.metadata` (retired below in favor of their typed replacements) now all emit
a deprecation WARNING when present (`PanelValidation`, Move 8 item G4) but still work as a
fallback — no removal date is set, since dates rot. **Trigger:** these six untyped keys are removed
entirely in the next breaking DSL change, whichever that turns out to be; when that change lands,
add the actual removal as its own dated entry here and extend `npdev migrate dsl-2` to reject
(not just rewrite) them. The corpus (`AppGen/apps` + `NPDevSamples`) is confirmed clean of all six
today.

## 2026-07-30 — Aggregate Workbench: `transaction.metadata.actions`/`.visibleWhen`/`.bandPickers` retired in favor of typed `transaction.actions`/`.visibleWhen`/`.bandPickers`

`autoPanel.transaction.metadata.actions` (a list of `{label?, procedure, inputFields?, applyTo?,
afterAction?, visibleWhen?}`), `.metadata.visibleWhen` (an object keyed by collection/band name, a
predicate string), and `.metadata.bandPickers` (an object keyed by band name, `{panel, label?,
columns?}`) are retired in favor of the typed, schema-validated `transaction.actions`/
`.visibleWhen`/`.bandPickers` — same shapes, now with `additionalProperties: false` so a typo'd key
(e.g. `actons`) fails at schema time instead of silently doing nothing. Both old keys still work
for this release (every read site in `AutoPanelExpander` accepts them as a fallback when the typed
slot is absent) — but new authoring should use the typed spelling; the fallback is expected to be
removed in a future release. When both a typed and untyped spelling are declared on the same
surface, the typed one wins entirely (it is not merged with the untyped list/map), matching the
precedent Move 6 set for `hooks`/`derivedFields`.

**Why:** the Move 7 implementation spec, W1 (a working document that was never committed to this
repo — unlike its Move 6 sibling there is no git history for it) — the last three untyped
`transaction.metadata` keys
left over after Move 6 typed `hooks`/`derivedFields`/`regions`. `transaction.actions[].procedure`
and `.afterAction` now also get real semantic validation (must name a declared procedure); a
`visibleWhen`/`bandPickers` key must name a real address/band derived from the aggregate's own
composition tree — the same class of check Move 6 already added for `transaction.regions`.

**Codemod:** `npdev migrate dsl-2 --input <path...> [--write]` (dry-run by default) now also
rewrites `transaction.metadata.actions` → `transaction.actions`, `.metadata.visibleWhen` →
`.visibleWhen`, and `.metadata.bandPickers` → `.bandPickers`, idempotently, dropping only the
malformed sub-fields (an unusable `applyTo`, a missing `procedure`/`panel`, a blank predicate) the
compiler always silently tolerated anyway, and reporting (not guessing) when both an old and new
spelling are present. See `NPDevCli/dsl_v2_migration.py`'s `_migrate_transaction_actions` /
`_migrate_transaction_visible_when` / `_migrate_transaction_band_pickers`.

**Migrated in this change:** no git-tracked corpus model declared `metadata.actions`,
`.visibleWhen`, or `.bandPickers` before this (all three were zero-witness in the tracked corpus;
`dsl-conformance-max` gains the first typed witness alongside this change).

## 2026-07-30 — Aggregate Workbench: `transaction.metadata.recompute`/`.derived` retired in favor of typed `transaction.hooks`/`.derivedFields`

`autoPanel.transaction.metadata.recompute` (a bare procedure name, or `{procedure}`) and
`.metadata.derived` (a list of `{name, expression, label?}`) are retired in favor of the typed,
closed-enum `transaction.hooks.onFieldChange` and the object-keyed `transaction.derivedFields`
(which also gains a `tier: "server"` option `.derived` never had). Both old keys still work for
this release — every read site accepts them as a fallback and `SemanticValidator` emits a
deprecation warning, not an error, when it sees either — but new authoring should use the typed
spelling; the fallback is expected to be removed in a future release.

Also new, additive (no retirement): `transaction.hooks.onLoad`/`.beforeAction` (no prior
untyped equivalent existed), `transaction.hooks.onValidate`/`.onCommit` (an alternate spelling of
the pre-existing `aggregate.onValidate`/`.onCommit` fields — a direct aggregate-level declaration
always wins if both are present), and a per-action `afterAction` (declared alongside, not instead
of, the pre-existing per-action `applyTo`, which it subsumes going forward but does not retire).

**Why:** Move 6 typed-surface work, §B (ADR-0017) — the same feature was typed when it attached to
`panelAction`/`procedure`/`flow`/`aggregate`, and untyped when it attached to
`autoPanel.transaction.metadata`, purely because of which object it happened to land on. A closed
`hooks` enum means an author's typo (e.g. `onRowLoad` for `onLoad`) fails at schema time instead of
silently doing nothing.

**Codemod:** `npdev migrate dsl-2 --input <path...> [--write]` (dry-run by default) now also
rewrites `transaction.metadata.recompute` → `transaction.hooks.onFieldChange` and
`transaction.metadata.derived` → `transaction.derivedFields`, idempotently, reporting (not
guessing) when both an old and new spelling are present with different values. `applyTo` →
`afterAction` is NOT migrated automatically — `afterAction` needs a real procedure written to
receive `{draft, result}`, which is an authoring decision, not a mechanical rewrite. See
`NPDevCli/dsl_v2_migration.py`'s `_migrate_autopanel`.

**Migrated in this change:** `NPDevSamples/dsl-conformance-max` (its only `transaction.metadata
.derived` witness); no other corpus model declared `recompute` or `derived` before this.

## 2026-07-28 — Aggregate transactional boundary enforced: a flow may not write two aggregates

A flow whose `createConcept`/`updateConcept`/`createEntity`/`updateEntity` steps write to concepts
owned by two DIFFERENT declared `aggregates[]` now fails semantic validation (previously silent —
`aggregates` carried `ownership` but nothing enforced it, so the construct was descriptive, not
load-bearing). DDD's core rule: one aggregate = one transaction = one consistency boundary. A
`referenced` (not `owned`) collection is unaffected — that is a normal cross-aggregate pointer, not
a boundary the rule cares about.

**Why:** P6.1 (3.7). Cheap to enforce once written, and the exact class
of "the model says one thing, the runtime does another" gap this repo's own register keeps finding
(REG-52/53-shaped).

**No codemod, deliberately:** unlike a syntax/vocabulary rename, there is nothing safe to
mechanically rewrite here — splitting a boundary-crossing flow into two flows coordinated by a
domain event is a real design decision only the model's author can make correctly (same "refuse
rather than guess" posture as B1's no-automatic-rename-inference boundary in
`docs/ACCEPTED_BOUNDARIES.md`).

**Corpus impact, checked not assumed:** 0 — every git-tracked model in this repo (`NPDevSamples/**`,
`NPDevContract/dsl/resources/Models/**`, `NPDevGenerator/resources/Models/**`, test fixtures, full
`:dsl:test`/`:generator:test`/`:generator:behaviorTest` suites) and WmsOffice's real, currently
deployed model (`AppGen/apps/_official/WmsOffice`, validated directly via
`:NPDevContract:dsl:validateModel`) all pass with zero aggregate-boundary diagnostics. If your own
model trips this and needs a real fix: split the flow at the aggregate boundary, using an
`emitEvent` step in the first flow and an `orchestrationRules` trigger to start the second.

## 2026-07-27 — DSL 2.0: flowStep vocabulary narrowed to 12 canonical names

**"DSL 2.0" names this vocabulary-narrowing milestone, not a value you write anywhere.** It is
unrelated to the `dslVersion` field every model declares (`ModelAst.DEFAULT_DSL_VERSION`), which
stays `"1.0.0"` and means *model-format* version -- `dslVersion` has never changed and this change
does not bump it. Writing `"dslVersion": "2.0.0"` in a model is a mistake, not an upgrade; the
schema rejects it (`/dslVersion const: must be equal to constant`, or -- with `npdev validate
model`'s default semantic check -- the clearer `Unsupported dslVersion '2.0.0'. Supported value:
"1.0.0".`). If you're migrating a model to the new flowStep vocabulary, run `npdev migrate dsl-2`
below; don't touch `dslVersion`. (As of 2026-11-02 `dslVersion` may also be omitted entirely; it defaults to `"1.0.0"`, while a blank or other value still errors.)

`model.schema.json`'s `flowStep.type` enum dropped from 23 accepted spellings to 12
(`invariantCheck`, `capabilityCall`, `generatedAction`, `emitEvent`, `scheduleEvent`, `return`,
`branch`, `awaitEvent`, `createConcept`, `updateConcept`, `map`, `forEach` — the camelCase of the
`FlowStepDefinition.Type` runtime enum, so a reader who sees a name in JSON needs no translation
table to find it in Java). Retired spellings: `validate`/`invariant`/`enforceInvariants`/
`evaluateInvariant`, `capability`/`callCapability`, `event`, `if`, `await`/`waitForEvent`/
`await_event`, `assign`, `loop`, `generated_action`, `createEntity`/`conceptCreate`,
`updateEntity`/`conceptUpdate`. Field aliases `cap`/`op`/`out`/`at`/`target` (on `flowHook`)/
`targetConcept`/`capabilityName`/`eventName`/`fieldMap` are also retired in favor of their longer,
unambiguous names; `orchestrationRule`'s scalar `action` is retired in favor of the always-a-list
`actions`.

**Why:** the alias vocabulary was 61% redundant relative to the 9 real runtime behaviors, and every
extra spelling was a way for an LLM authoring a model to produce an inconsistent one — the single
largest source of avoidable model variance in the AI-authoring path. Full rationale, corpus
measurements, and the naming decision: the DSL2-and-decomposition plan §2.A (moved out of the repo
by md-zero-2026-08-11 Phase 2; git history keeps it).

**Codemod:** `npdev migrate dsl-2 --input <path...> [--write]` (dry-run by default). Structural,
idempotent, and refuses to touch anything it detects as a serialized compiled-model fixture rather
than an authored document. See `NPDevCli/dsl_v2_migration.py`'s module docstring for the full
design.

**Migrated in this change:** every git-tracked model in this repo (`NPDevSamples/**`,
`NPDevContract/dsl/resources/Models/**`, `NPDevGenerator/resources/Models/**`, test fixtures).
**Not yet migrated:** `AppGen/apps/**` — a non-git external directory, deliberately excluded from
this pass; run the same codemod there whenever that's reviewed directly.
