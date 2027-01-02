# Changelog

Format: see `docs/RELEASE_PROCESS.md`. Dates are release-tag dates, not commit dates.

## [Unreleased]

## [beta1.26] - 2027-01-02

A security and data-integrity release. On beta1.25 and earlier: a flow started by an event ran with the system's rights, an AI assistant's token opened more than the assistant's address, rich text saved through the API could run a script in another person's browser, and built-in packs let a person approve or confirm their own request. Update NPDev, then regenerate, rebuild and redeploy every application.

### Behavior changes

Upgrading from beta1.25: (1) stop the app, back up its `data` folder and keep a copy of `SUPER_USER_KEY.txt`; (2) in the NPDev folder `git pull`, then `./npdev setup`; (3) `./npdev upgrade --app <app> --model <model.json> --config <config.json> --port <port>`. From beta1.22 or earlier, also do step 4 of the beta1.23 section below.

- An app built before must be built again: many fixes below are in the generated code.
- A flow started by an event runs as the person whose action published the event, with the basic role. A flow that must write what that person may not adds `"runAs": "system"`. Scheduled and webhook flows still run as the system.
- No flow or procedure step reads or writes passwords, reset tokens, two-step secrets or sessions.
- An AI assistant's token is accepted only on `/api/mcp` and stops when the app is disconnected.
- Signing in with Google or GitHub creates no account unless `NPDEV_AUTH_OAUTH_SIGNUP_ENABLED=true`.
- Behind a proxy on another machine, set `NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS`: `X-Forwarded-For` is trusted only from this machine.
- A record in a final state is changed or deleted only by an administrator; a flow cannot create a record in a state the caller chose; a create with a taken id answers 409; a total or group over a field the person is not shown is refused.
- On the `dev` profile, a page opened from disk can no longer call the app, and `/actuator/health` answers only the status on every profile.
- Extension Java in a model may use only a listed set of classes (`docs/reference/PLUGIN_SANDBOX.md`); other code is refused at generation.
- A rule that says who may change a status protects one save: give the field it compares with the person `access.write`. A status that is set can no longer be emptied.
- Built-in packs: `approvals`, `inventory`, `leave`, `purchasing` and `sales` are 4.0.0 and `helpdesk` is 5.0.0. A `^3` requirement does not bring them: change it to `^4` (`^5` for `helpdesk`). An app that mixes a pack asking for version 3 with one at version 4 is refused with a message; it is never given one copy silently. From the public catalog, use them with `shipping`, `ecommerce`, `mrp` and `marketplace` 2.0.0. An app already locked on the 3.0.0 packs keeps them.

Listed in `BREAKING.md`.

### Added

- Added: every query of a concept that needs no input appears as a ready list on that concept's screen, offered only to who may read the fields it filters or sorts on. An app built before this needs to be built again.

### Changed

- Security: third-party extension Java in a model could add its own web address to the app, or put a class of its own in place of a library's. What it may use is now a list (classes, and members for `System`, `PrintStream`, `ImageIO`, `BufferedImage` and the XML parser) instead of a list of what is forbidden, and the plugin worker's XML parser refuses `DOCTYPE`. The list is in `docs/reference/PLUGIN_SANDBOX.md`. On Windows and macOS the tools warn that such Java runs without an operating-system block. An app built before this needs to be built again.
- Changed: every status change of the `sales`, `purchasing` and `inventory` packs now says who may make it. In `inventory`, only an inventory manager or an administrator reverses a posted stock movement; a stockkeeper no longer can. An app that imports `inventory@^3` moves to `^4`.
- A `pack.json` checked alone gets the same `LINT_*` findings as a model, online and on a computer.
- A message about a `pack.json` keeps the quoted text when that text holds " - ".
- An error found after the schema step (an unknown reference, say) about an element of a pack, a module or a fragment ends with the file that wrote it.
- The connector answers 400 to an `MCP-Protocol-Version` header that it does not support, as the MCP specification says.
- Changed: `LINT_OWNER_WRITE_NO_BLANK` is a warning, and is quiet for an owner field that its default fills and for assignees beside such a field.
- `npdev validator --help` names the online page and connector.

### Fixed

- Fixed: on Postgres, a flow step or a save that sends only some fields of an existing record was refused when it left out a required field. It now changes only what it sends. On every database, two such writes at the same moment each move the record's version, and a record deleted meanwhile is not created again by a flow's update.
- Fixed: a flow step that reads, updates or deletes a record failed when its table or a field has a name the database reserves, such as `order`.
- Fixed: a waiting flow whose saved data held an empty field could not be read back, and stopped every other waiting flow from resuming. One unreadable or failing flow no longer holds up the others.
- Fixed: a rule that says who may change a status by naming a field (`recipient == $user.id`, `requester != $user.id`) could be passed by rewriting that field in the same save. The fields a rule compares with the person are now also read as they were before it. An app built before this needs to be built again.
- Fixed: a status could be emptied and then set to anything, with no transition or guard checked. A status that is set can no longer be emptied.
- Fixed: an AI assistant's token works only on the MCP endpoint and stops at once when the app is disconnected.
- Fixed: a sign-in session that was ended is refused by every endpoint.
- Fixed: the sign-in page no longer follows a return address that leaves the site.
- Fixed: changing the password is limited like signing in, and a made-up `X-Forwarded-For` no longer gets around the limit per address.
- Fixed: signing in with Google or GitHub no longer creates an account for anyone, unless you turn it on.
- Fixed: the Manager now checks what its window asks for. Open folder opens only folders on this computer, links only web pages, download and remove take only listed or installed versions, scripts run only from a folder of this computer, the local NPDev folder is picked only in the system dialog, and an app's key goes only to an address of this computer. A database password is no longer on the command line, in the error report or in a job record (Manager 0.13.74; `npdev init` and `npdev db test-connection` also read `NPDEV_DB_PASSWORD`).
- Fixed: a pack fetched from an `oci://` registry is asked over HTTPS (plain HTTP only from this machine) and used only when it matches its sha256 digest.
- Fixed: a signature a pack carries for itself is reported as self-signed, which proves no trust, no longer as verified.
- Fixed: `npdev upgrade --package` refuses the package of another app, and says it did not start the app or check that it starts.
- Fixed: a flow started by an event ran with the system's rights, so anyone who could make that event happen got them. It now runs as the person whose action published the event, with the basic role, unless the flow declares `runAs: "system"`. No flow or procedure step reads or writes passwords, reset tokens, two-step secrets or sessions any more. An app built before this needs to be built again.
- Fixed: rich text saved through the API can no longer run a script in another person's browser: screens rebuild it from a short list of tags (bold, italic, paragraphs, line breaks, lists) and keep nothing else but its text. An app built before this needs to be built again.
- Fixed: text from the public pack catalog, an AI server's model list or an app folder could run as code inside the Manager window. It is now shown as text, and the window refuses inline script (Manager 0.13.73).
- Fixed: a save from a screen, a bulk action, a procedure or an import now moves the record's version, so a form opened before it is refused instead of overwriting it in silence.
- Fixed: a REST update by a person who may not see a field no longer erases it, and its answer no longer shows them a hidden total or calculated value they named in the request.
- Fixed: a file is downloaded only by someone who reads a record whose file field holds exactly that file. Before, a record of one's own whose file name spelled another file's key was enough.
- Fixed: any signed-in person could move an app's release stage (S1 to S6) and write its evidence. Only an administrator advances it now.
- Fixed: deleting a record whose lines the database removes with it (a sale and its lines) now updates the totals those lines fed, such as a product's stock. A delete that would break a rule on such a total is refused.
- Fixed: the edit form, the board and "Set field" offer only the status changes the record's state and the person's roles allow. An app built before this needs to be built again.
- Fixed: My tasks, Executions and hand-made pages keep the app's menu and a way home.
- Fixed: the calendar view no longer shows the list's page controls, and the Executions page opens on the signed-in person's tenant.
- Fixed: a query over a concept with a row rule no longer loses rows when it is paged.
- Fixed: a field with a write rule is locked on screen only for someone the rule refuses by role; before, it was locked for everyone, the create form included, so a required one could not be filled.
- Fixed: the built-in packs approvals, purchasing, sales and inventory (4.0.0) and helpdesk (5.0.0) no longer let a person approve or confirm their own request or order, change it once decided, or delete a paid, invoiced or posted record.
- Fixed: the built-in pack `leave` 4.0.0 no longer lets a person approve their own request or change it once decided. An employee can no longer cancel an approved request (HR does).
- Fixed: a record in a final state is changed or deleted only by an administrator (the save or flow that puts it there still finishes its own work on it, such as recording who cancelled); an owned child with no access rule follows its parent's; a total, group, filter or sort cannot use a field the person is not shown; a flow cannot create a record in a state the caller chose; a file field takes only a file; persistence errors no longer show table names or SQL. An app built before this needs to be built again.
- Fixed: a row write rule is asked about the row as it will be stored. A screen's save or a flow's update can no longer pass it with an old or a sent derived value, a sent rollup value (on an update), or a text a domain type then changes. A screen's save that sends only some fields computes derived values from the whole row (before, they were computed from what was sent). An app built before this needs to be built again.
- Fixed: a long chain of derived values (one reads the next) is computed to the end before a create's write rule is asked, and again after a child record changes a rollup. Before, a rule could pass on a value that was still empty, and a value declared before the one it reads kept its old content. An app built before this needs to be built again.
- Fixed: `npdev host down` no longer says it stopped when the tunnel would not stop: it keeps the link and the process number, says how to close it and exits with an error. A process that is not the tunnel is never ended.
- Fixed: saving and password sign-in work through the link of `npdev host share` without a restart. An app built before this needs to be built again.
- Fixed: the health page of an app answers only the status, so a shared link no longer shows the app folder's path. Component details are no longer served over HTTP on any profile. An app built before this needs to be built again.
- Fixed: a create that leaves an owner field blank is the caller's on every write path (flow, screen, import, aggregate commit), as on the REST create, which now also accepts an empty text there.
- Fixed: a write rule judges the value that will be stored. An empty text on a field with a default can no longer pass a rule that forbids the default where the default is what gets stored. A screen's update, which stores the field empty, is judged on the empty value. An empty text already stored stays empty and refuses nothing. An app built before this needs to be built again.
- Fixed: an update that leaves out a field with a fixed default keeps the stored value instead of putting the default over it.
- Fixed: a data import shows that it ended (`SUCCEEDED`, `FAILED` or `CANCELLED`) only after its rejected-rows file is complete and its upload is removed.
- Fixed: after an interrupted `npdev upgrade --app`, an app rebuilt by the AppGen build scripts is kept instead of being replaced by the old version.
- Fixed: a page opened from disk (it sends `Origin: null`) can no longer call an app on the `dev` profile, the one `npdev host share` puts online, because any website can send that origin. Serve the page from `http://localhost` instead. An app built before this needs to be built again.
- Fixed: on the `dev` profile, a browser's preflight from a page on `localhost` is answered before sign-in is checked, so such a page can call an app that asks for a key. An app built before this needs to be built again.
- Fixed: the validation service on a computer takes the packs that a `pack.json` needs from `files`, as the online one does.
- Fixed: `npdev pack push` names a needed `pack.json` that cannot be read, instead of crashing.
- Fixed: a connector address with a trailing slash (`/mcp/`) works, online and on a computer (there, with the token in the header).
- Fixed: `npdev upgrade --package` kept no copy of what it replaced. An installed app now gets its code and H2 data copied into `data/backups/` first, a swap that fails or is interrupted is undone, and for Postgres/MySQL without `deploy/backup.sh` the result says the database was not backed up.
- Fixed: on Linux, `npdev upgrade` killed by force left its build running.
- Fixed: a second `npdev upgrade` of the same app is refused while one is running, so neither can put an old version back under the other.
- Fixed: a package no longer replaces the upgrade history of the app it is installed on.

## [beta1.25] - 2026-12-31

Two fixes that protect data, and the model validator without Java. After a person's data was anonymised, a screen or an API client that had read the record before could still save the old values back: if you use "Anonymise personal data", update NPDev, then regenerate, rebuild and redeploy the application. And building an app again deleted its database dumps in `backups/` and its `.env` files: update NPDev before you build an app again.

### Behavior changes

Upgrading from beta1.24: (1) stop the app, back up its `data` folder and keep a copy of `SUPER_USER_KEY.txt`; (2) in the NPDev folder `git pull`, then `./npdev setup`; (3) `./npdev upgrade --app <app> --model <model.json> --config <config.json> --port <port>`. From beta1.22 or earlier, also do step 4 of the beta1.23 section below.

- A `$ref` path is now judged the same way on every operating system: one that starts with `/`, `\` or a drive letter, or holds `< > : " | ? *`, is refused on Linux and macOS too.
- The built-in pack `helpdesk` is 4.0.0: a model that requires it at `^3` needs `^4`.

Listed in `BREAKING.md`.

### Added

- Added: the model validator for JavaScript (Node and browsers) and Python, generated from the Java one, with the same answers. It reads models split into files, packs and `npdev.lock`. Not published to npm or PyPI yet; see `NPDevContract/portable-validator/README.md`.
- Added: a version of the validation service for Cloudflare's free plan: a page that validates in the visitor's browser, and a connector for chat AIs, with no computer to keep on. The connector has 20 of the 30 MCP tools, the ones that need neither Java nor files of a computer: guides, schemas, examples, known limits, fixes, the public pack catalog, validation and questions about one model. See `NPDevContract/portable-validator/README.md`.
- Added: the validation service, its page and the online connector take a model split into several files: `model` plus `files`, or the whole folder on the page. Missing files are all named at once.
- Added: the online page and connector read the packs that a model names by `from` in any public GitHub repository, so such a model is validated without a computer.
- Added: the online page and connector check a `pack.json` on its own, and give the `LINT_*` warnings about the access rules of a model.
- Added: the online connector compares two versions of a model (`npdev_migration_diff`, `npdev_author_diff_gate`, `npdev_impact`), with the Java of the command line converted to JavaScript.
- Added: the MCP tool `npdev_docs` explains NPDev to an AI: what it is, how it works, its commands and every DSL keyword, one section at a time.

### Changed

- Changed: a model file that is not valid JSON now gets a message that says what was found, at which line and column, and what belongs there, instead of the JSON library's text.
- Changed: the message for a regular expression that cannot be read shows the expression, without Java's reason and position.

### Fixed

- Fixed: the validation service on a computer refused a good `pack.json` whose access rules use `role(...)`, and answered with an internal error to one with a wrong JSON type.
- Fixed: some validator messages listed the accepted names in a different order on every run, and one quoted the operating system's own language.
- Fixed: after a person's data was anonymised, a screen or an API client that had read the record before could still save the old values back, since beta1.22. Anonymising now also moves the record's `version`, so that save is refused. Regenerate the app.
- Fixed: building an app again, also by `npdev upgrade`, deleted its `backups/` folder with the database dumps of `deploy/backup.sh`, and the `.env` and `.env.app` files with the person's settings. They are now kept, like `data/`, `logs/` and `secrets/`.
- Fixed: `npdev upgrade --app` that was interrupted (Ctrl+C, a killed process) could leave the app with no jar to roll back to, or no longer recognized as an app. An interruption now stops the build the upgrade started, and the next run first puts the version from before it back. If it was interrupted while the new version was starting, the data from before is put back too and what was there is kept in the backup folder; a server database is not changed back. An app you rebuilt or started since is left as it is.
- Fixed: `npdev upgrade --package` interrupted while it copied the jar or wrote its history file could leave half a jar, or fail on every later run.
- Fixed: a schema error inside a pack, a module or a `$ref` file now names that file at the end of the message (a downloaded pack by its `from` address).
- Fixed: the `LINT_*` warnings also read the fragments of a model split into several files (never `packs` or `modules`), and say which file a finding is in. They no longer flag the translations of a label, nor a child that only roles which read every parent row can read.
- Fixed: built-in pack `helpdesk` 4.0.0: a flow, a screen's save or an import no longer refuses a requester's new ticket that leaves `requesterId` blank.
- Fixed: `npdev host share` points the tunnel at the app (it used to point at a web server that nothing starts, so the link answered 502), and warns, with the commands, when the app would refuse saves through the https link. Manager 0.13.71.

## [beta1.24] - 2026-12-30

A fix release for data integrity and load: on SQL Server and on MySQL, two bookings could take the same slot under a `conflicts()` rule, and on every database ten simultaneous creates could stall the app. Update NPDev, then regenerate, rebuild and redeploy every application.

### Behavior changes

Upgrading from beta1.23: (1) stop the app, back up its `data` folder and keep a copy of `SUPER_USER_KEY.txt`; (2) in the NPDev folder `git pull`, then `./npdev setup`; (3) `./npdev upgrade --app <app> --model <model.json> --config <config.json> --port <port>`. From beta1.22 or earlier, also do step 4 of the beta1.23 section below.

- On MySQL and MariaDB the app runs its transactions at `READ COMMITTED`. A server with `binlog_format=STATEMENT` refuses writes at that level: use `ROW`, the default.
- On SQL Server, an app that ran outside UTC keeps the shifted date-times it already stored; only new writes are correct.

Listed in `BREAKING.md`.

### Fixed

- Fixed: on SQL Server, an app running outside UTC stored date-times shifted by the server's offset, so `conflicts()` missed overlapping bookings and filters by date-time missed records. Rows already stored keep the shifted value. Regenerate the app.
- Fixed: on SQL Server, restoring a deleted booking over a newer one was accepted. Regenerate the app.
- Fixed: on MySQL, two simultaneous bookings could both pass `conflicts()`, and some simultaneous writes answered 500. The app now runs at `READ COMMITTED` there. See `BREAKING.md`. Regenerate the app.
- Fixed: ten or more simultaneous creates (the size of the database connection pool) could stall for 30 seconds and answer 401, 403, 500 or 503, also in beta1.22 and earlier. A write now uses one connection. Regenerate the app.
- Fixed: with an automatic number and a `conflicts()` rule on the same record type, a booking made by a flow while another was made on the screen could fail with a database deadlock, since beta1.23. Regenerate the app.
- Fixed: the checksum files of the Manager installer and AppImage named a path on the build machine, and the name with a space, so `sha256sum -c` did not find the downloaded file. From the next release they name the published file.

## [beta1.23] - 2026-12-29

A security release: the sign-in and password pages of beta1.22 and earlier could put a password in the address, a request's `Host` header could become the app's public address, and a flow could show the name of a record the person may not read. Update NPDev, then regenerate, rebuild and redeploy every application.

### Behavior changes

Upgrading from beta1.22: (1) stop the app, back up its `data` folder and keep a copy of `SUPER_USER_KEY.txt`; (2) in the NPDev folder `git pull`, then `./npdev setup`; (3) `./npdev upgrade --app <app> --model <model.json> --config <config.json> --port <port>`; (4) if the app is reached by your own domain, a tunnel, an IP address or your own proxy, set `NPDEV_PUBLIC_BASE_URL`, or AI-assistant connections and sign-in with Google, GitHub or OpenID Connect stop working there.

- A new reference to a record the writer cannot read is refused, like a reference to a missing one, also in flows, procedures and panel buttons.
- A deleted record the person cannot read is no longer restored by them.
- Writes to a record type that has a `conflicts()` rule are done one at a time in each workspace.
- The invitation and Users routes answer 400 to a misnamed role list; before, they ignored it.

Listed in `BREAKING.md`.

### Fixed, added and changed

- Fixed (security): a write that did not go through the record API (a flow, a procedure, a panel button) could point at a record the person cannot read, and its name then showed in the labels. It is refused now. Regenerate the app.
- Fixed (security): where a record type declared no `access.write`, a person allowed to delete could restore a deleted record they cannot read. Regenerate the app.
- Fixed: two writes made by flows could book the same slot under a `conflicts()` rule, and on a database a deleted record went on holding its slot. Regenerate the app.
- Fixed: an app keeping its records in memory beside a database connection did not undo a refused restore or other all-or-nothing write. Regenerate the app.
- Added: a rule can read the referenced record with `parentField` in invariants, default values and `access.read` (before, only `access.write`). It reads one record, one step away; it is not checked again when that record later changes, nor on delete.
- Added: `conflicts([a, b], ...)` checks several resource fields against each other, so one person cannot be booked twice under two different columns (writes made by a flow are checked but not locked).
- Fixed: two simultaneous writes could both pass `conflicts()`; a resource held as a name or code was not checked on a database through REST; an app without a database ignored bookings the caller could not read.
- Changed (security): the request's `Host` header is no longer published as the app's address. The app takes `NPDEV_PUBLIC_BASE_URL` or the hosting provider's variable, and the request's own address only on this computer. See `BREAKING.md`.
- Fixed: in an app with accounts whose `security.superUserRole` is not `ADMIN`, the first administrator, and one created in the Control Panel, was refused on the concepts a role restricts. Both now get that role as well as `ADMIN`. Regenerate the app; an administrator it already has keeps the roles they had.
- Fixed: a panel button that copies a row into another concept asked for `update` as well as `create`. It asks for `create` when the copy is new, and `update` when it overwrites a record.
- Fixed: the `npdev` commands that wait for Gradle without showing its output (`author diff-gate`, `author submit`, `impact`, `validate`, `pack diff`, `pack publish`, the pack checks, the model cross-reference) could wait forever for a stuck Gradle. They are stopped after 15 minutes, with everything they started; `acceptance run --in-process` after 30.
- Fixed: on Windows, `run app --timeout` could not stop a build that had passed its limit: only `cmd.exe` was stopped, and the command waited for Java to end. Everything it started is now stopped.
- Added: "Anonymise personal data" on the detail screens of the app's own screens (`/x/`), for administrators. Regenerate the app.
- Fixed: a record type added while the app was running was refused or left out by panels, documents, saved queries, search, live updates, the `/x/` screens and record comments until the app was regenerated. The running model's roles now answer for it everywhere. Regenerate the app.
- Fixed: the invitation route ignored a role list sent as `roles` and invited the person as an ordinary user, and the Users screen's routes did the same with `roleNames`. Both now answer 400 naming the right field.
- Fixed: under Git Bash on Windows, `_ops/status-app.sh` reported a running app as DOWN, and other `_ops` scripts that read the plan failed, when `python3` is the Microsoft Store placeholder. They use `python` then. Regenerate the app.
- Fixed: after a change applied while the app ran (a record type or field added, or a label changed by Studio in the Manager or by `monitor hotswap`), the app could refuse to start again (`Strict execution signature mismatch`): the change rewrote one of the generated files the app checks. Added types and fields are now merged into the screens as they are served, and the CLI signs the files again when it edits one. After a restart without a rebuild, what was added while it ran is gone (screens and routes; the data stays in the database) until you regenerate. Regenerate the app.
- Fixed: `npdev normalize ai-model`, the converter for the old `ai-model.v1` format, wrote flows that the model validator has refused since beta1.22 (a direct persistence call), so the apps it converted could not be generated. It writes `createConcept` / `updateConcept` steps, and refuses the flow operations it never supported (`read`, `delete`, `list`) by name.
- Fixed (security): on the sign-in, password reset and password change pages, a click or Enter before the page had finished loading sent the form directly and put what was typed, passwords included, in the address (and so possibly in server or proxy logs and the browser history). The buttons now stay disabled until the page is ready. beta1.22 and earlier have the defect. Regenerate the app.

## [beta1.22] - 2026-12-26

A security release: it closes access control flaws in applications generated by beta1.21 and earlier. Update NPDev, then regenerate, rebuild and redeploy every application.

### Behavior changes

Upgrading from beta1.21: (1) stop the app, back up its `data` folder and keep a copy of `SUPER_USER_KEY.txt`; (2) in the NPDev folder `git pull`, then `./npdev setup`; (3) `./npdev upgrade --app <app> --model <model.json> --config <config.json> --port <port>`; (4) if a flow calls `persistence.save`, run `./npdev migrate dsl-2 --input model.json --write` and repeat (3); (5) remove `step0` from `runtime.springProfile` in `config.json`, or records are kept in memory only.

The starter apps no longer take an API key. An app you already made from one keeps its key.

Listed in `BREAKING.md`. Back up a Docker deployment before updating it: the old `app-data` volume is not migrated.

### Fixed, added and changed

- Security: a new record could be created already approved by a plain user.
- Security: reading or saving a record with its lines through the aggregate routes skipped the role's permissions: a role that may not delete could delete a line, and a person with no role for a concept could read and create it.
- Security: panels, documents, saved queries, search, live updates, dashboards, comments and concepts added to a running app also skipped the role's permissions. They now refuse or leave out what the role may not see or change, and a panel no longer offers a button or a row control the person would be refused.
- Security: a flow that runs as the system could be started by name by any signed-in person when it had a trigger. It now starts only from its trigger, from another flow or from a panel button the model binds to it.
- Security: the `permissionRequirements` of a panel button were declared but never checked by the server.
- Security: a signed-in person with no role could read every run, trace and event of the workspace.
- Security: creating a user without naming a role created an administrator.
- Security: an administrator of any workspace could change the packs every workspace uses.
- Security: anyone signed in could read the steps of every flow.
- Security: any signed-in user of a workspace could delete or upload attached files, and a download did not check read access.
- Security: a pack fetched from git that holds a symlink is refused.
- Security: a flow reads and writes records only through the concept steps, which apply the access rules as the person running the flow. A direct call to the record store is refused when the model is validated.
- Security: a flow step can no longer get around the access rules through an undo step, another spelling of a field or id, a create over an existing row, or a wait for an event. On a SQL database a second spelling of the id could reach a row of another tenant.
- Security: `access.write` row and field rules, and the lifecycle, apply to any spelling of a field name on every write path (aggregates, panels, batch update, live concepts, procedures).
- Security: a soft-deleted record can no longer be overwritten, deleted or brought back through a save.
- Security: `npdev pack push` and the pack checks refuse a secret written under any key of a property named like one.
- Security: a password typed in a browser routine is masked before the routine is sent to an AI.
- Security: the `dev` profile no longer writes request contents to `logs/app.log`. Delete log files written by an earlier version.
- Security: the generated Docker files publish the app, the mail catcher and the monitoring pages on this machine only; the network reaches the app through the proxy. Grafana has no default password.
- Security: an app without sign-in starts in Docker, and is shared or deployed by `npdev host`, only after an explicit yes.
- Security: the runtime schedule and model-check routes answer only an ADMIN or SUPERUSER.
- Security: a sign-in with Google, GitHub or OpenID Connect must end in the browser that started it.
- Security: the generated `.env.example` no longer holds a working example API key, and an app refuses to start with one.
- Security: the first administrator of a deployed sign-in app is now created with the Super User key, in the Control Panel. `POST /api/auth/bootstrap-admin` is removed.
- Security: a flow that takes the record type from the request is now held to the concepts the model declares.
- Security: a list filter or search, and the global search, could be used to guess a value the person is not allowed to see. They now never match on such a field.
- Security: in a sign-in app, a tenant administrator could read every account's password hash through the record list and CSV export of the identity pack's system records, and write them with a batch edit. They are now refused to everyone but the platform operator.
- Security: a tenant administrator could change identity records through the generic record API, past the last-administrator rule and the audit. In sign-in apps those records are now written by the Users screen and its API.
- Security: a request that reached a generated record endpoint without an established identity was treated as a signed-in user with the basic role. With sign-in on it is now answered 401.
- Security: a webhook NPDev sends could be captured and replayed. The signature now covers a timestamp and the delivery id, and NPDev's own inbound door does not run a delivery it has already processed. A door on the `npdev` scheme may set `signature.toleranceSeconds` (300 by default).
- Security: an `ADMIN` key could list every workspace. The list now needs the Super User key.
- Security: a flow that took the record type from the request could read or write password hashes, reset tokens and the platform's own tables. Its `persistence` calls on them are now refused.
- Security: a storage capability bound under any name other than `persistence` got no workspace scope, so a flow using it could read, change, add or delete another workspace's records. It is now recognised by its type.
- Security: for such a capability, flows were also not refused password hashes, sessions or platform tables. They are now.
- Security: in a sign-in app, a flow that took the record type from the request let an ordinary user write user and role records, and so give themselves a role. Such writes are now refused.
- Security: a tenant administrator could see other workspaces' records and flow inputs in the direct-execution gateway history.
- Security: when a session or identity lookup failed, the request went on as if the session were valid. A database error now refuses it with 503; an app whose identity tables have no such column is still served.
- Security: `GET /api/support/business-persistence-evidence` counted every workspace's rows. It now counts only the caller's, unless the caller is the Super User.
- Security: the support pages for issues, traces, blocked states and diagnostics showed every workspace's flow names and error texts, and the database address was shown to an `ADMIN`. Both are now limited to the caller's workspace, with the address for the Super User only.
- Security: a tenant administrator could create a user with the `superuser` role and so reach the platform's ControlPanel. That role is now refused, and an identity-table row with that name grants nothing.
- Security: a tenant administrator could create, disable or enable any workspace and change its persistence mode. Those four operations now need the Super User key.
- Security: in a sign-in app on H2 or PostgreSQL, an anonymous caller could bootstrap `Dev` next to `dev` and sign in with the real administrator's roles. Tenant ids are now lower case everywhere.
- Security: "Resend invitation" gave an administrator the password link of any account, including another administrator's. It is now only for someone who has not signed in.
- Security: an API path written with encoded characters or `;parameters` (`/%61pi/…`) skipped the sign-in filters and reached the app as an anonymous caller. The filters now read the path the app routes.
- Security: an older invitation or password-reset link kept working after the person had chosen a password. Setting a password now closes every open link of that account.
- Security: an API key or a ControlPanel user operation naming a tenant with capitals stored or looked it up apart from the lower-case tenant; the tenant's administrator could not list or revoke that key.
- Security: a flow could read or overwrite another tenant's record through its persistence operations. They are now limited to the flow's tenant.
- Security: "Sign out everywhere", deactivation and a password change now disconnect OAuth-connected apps; in `apikey` mode a deactivated person's API key is refused.
- Security: `npdev validate model` and `canonicalize` no longer pass a path with shell characters to `cmd.exe`.
- Fixed: after updating NPDev, commands say when the built parts are older than the sources and name `npdev setup`; `upgrade` refuses before it stops the app.
- Fixed: `upgrade` finds the model and config of an app generated by this version; for an older app it gives the exact command.
- Fixed: `pack update` gives the roles of a new part version their access. A part that needs a connection says so, and `--provides` records that you supply it.
- Fixed: saving a record somebody else changed meanwhile is refused, and you can load their changes while keeping what you typed. A stale history restore or offline edit is refused in plain words.
- Fixed: the edit form can empty any optional field, numbers and dates included; a required one is refused.
- Fixed: a soft delete now does what the relation says (refuse, delete the children too, or empty the link).
- Fixed: a rebuild deleted the Super User key, which was never issued again. It lives in the app's `secrets` folder.
- Fixed: a model rule the app could not read used to validate and then refuse every save, or silently pass; validation now says what is wrong.
- Fixed: a total kept by a rollup is checked against the parent's rules when a line changes.
- Fixed: the sample expense app decides by the amount whether approval applies.
- Fixed: an upload sent in the wrong form answered 500; it now answers 415.
- Fixed: saves that do not come from the REST API (flow steps, panels, imports, seeds, procedures) now refuse overlapping bookings, missing linked records, repeated unique values and forbidden status changes.
- Fixed: a flow that updates a whole record could make a status change the person was not allowed to make.
- Fixed: generated apps can save prices with cents; new records start with the model's defaults and the lifecycle's first state; refusals are said in plain words in English and Portuguese; a panel's guide page is applied and no longer leaks into later pages.
- Fixed: on a Windows that is not in English, `npdev upgrade` and other commands run by the Manager crashed on accented output.
- Fixed: the tutorial works in the PowerShell that ships with Windows, and a first run no longer ends in a Java log after a refused edit.
- Fixed: Manager 0.13.68: a change refused because it could lose data no longer leaves Start & stop on "starting".
- Fixed: a flow's `createConcept` / `updateConcept` step stored records that broke the concept's own invariants.
- Fixed: a panel's "add row" answered 422 for a concept with a required id.
- Fixed: on a Windows that is not in English, an app stopped in the Manager could not be started again on the same port.
- Fixed: "Add a part" binds the roles a part names, so parts with access rules can be added.
- Fixed: when a build or start fails, the Manager's log shows why, and it no longer says an app is still running when none is.
- Fixed: the Share guides match the providers' current pages (Render, Neon, Cloudflare).
- Fixed: a pack published from Windows is signed over the bytes a consumer fetches, its digest is the same on Windows and Linux, and only the pack's folder is downloaded.
- Fixed: `acceptance run` no longer passes when nothing was checked, and `--in-process` keeps Gradle's error text on a non-UTF-8 console.
- Fixed: the pack catalog builder can pin the public version; `requires` lists only what a pack declares.
- Fixed: the capabilities page and its completeness check read only this repository, and the sample uses the 15 keywords that only private definitions exercised.
- Fixed: a new app keeps its records when it stops. It started on a temporary in-memory database; a run that still does says so first.
- Fixed: `npdev pack push` no longer refuses a pack because a property is named `token` or `accessKey`. A value written for it is still refused.
- Fixed: the Manager's routine assistant sends the AI everything its screen shows, not only the typed sentence.
- Fixed: `createConcept` with `ifExists: "skip"` skips when the id exists. It overwrote the record.
- Fixed: the MCP tools described a `config.json` shape that the generator refuses.
- Fixed: `npdev pack add --from-catalog` also adds the packs it needs.
- Fixed: `npdev pack push` sends the commit and the tag together or not at all.
- Fixed: pack pages show the pack's own screens first and long lists whole, and demo rows only use `example.com` addresses.
- Fixed: the pack site and every generated app ship the ELK layout library with its licence.
- Fixed: on SQL Server and MySQL an app with sign-in creates accounts, signs people in, resets passwords and seeds its menu.
- Fixed: on SQL Server an app with relations between records creates its tables. A second `cascade` or `nullify` path to the same table refuses the delete there, and generation says which relation; several records may leave a unique field empty, and a text longer than 4000 characters is accepted.
- Fixed: on SQL Server and MySQL an app creates, checks, removes and lists records that point at other records.
- Fixed: on Postgres a relation field whose name does not end in `Id` is saved and searched, from a form, the API or a flow.
- Fixed: `npdev host check` follows the app's own sign-in mode, and `npdev host plan` never plans the `dev` profile.
- Fixed: an app on SQL Server starts under the `prod` profile, as the generated Docker files run it.
- Fixed: an app with sign-in keeps its sign-in when started with the generated Docker files; they always switched it to API keys.
- Fixed: `npdev setup` downloads the published jars only when they were built from the sources in your checkout, and builds them locally otherwise.
- Fixed: the grid search looks at every record, not the first 1000, and counts only the rows you may see. Lists with a row rule return full pages and a correct total.
- Fixed: `pack push --dry-run` refuses a published version with changed content, `pack workshop test` boots plain packs again, and generated seed decimals stay inside their declared bounds.
- Fixed: an app without sign-in stored records under one workspace and read comments, search, schedules and export under another. It now uses one.
- Fixed: `npdev.auth.enabled` set as `1`, `yes` or `on` was read as off by the sign-in page and by the first-start key.
- A sign-in or a password reset with a name that differs from the stored one by an accent is refused on every engine.
- Manager 0.13.66: when Adoptium cannot provide Java, the Manager installs Amazon Corretto 17 instead, after checking its published SHA-256.
- A chat write waiting for Confirm now survives a restart (new table `npdev_agent_pending_action`).
- `npdev pack new` scaffolds a pack that passes lint; `npdev pack lint` reports what `pack push` would refuse.
- MCP: two one-call tools, `npdev_new_app` (create an app folder) and `npdev_run` (build and start the app in a folder).
- Generated screens declare a tab icon.
- Screens offer New, Edit, Delete, Import and bulk changes only to a person who may use them, and identity records say where they are managed.
- "Resend invitation" refuses when it cannot check that the invitation is still pending, and a password sign-in now records the last sign-in time.
- `npdev upgrade --check` reports what an upgrade would do (blockers, steps, model changes) without doing it.
- `npdev upgrade --package` no longer deletes the installed jar when the package has none.
- `npdev validate model --watch` checks again each time a file changes; the path defaults to `model.json`.
- `npdev init` writes `.vscode/settings.json`, so the editor checks and completes `model.json` as you type.
- The `npdev db` commands and `npdev admin create` accept the model folder of an app made by `npdev init` or the Manager, not only the built app beside it.
- The validator reports a misspelt `$name` in a flow step, with the spelling to use when only the case differs.
- A refused write names the rule by its declared name, or by its expression when it has none, never `expressionInvariantN`.
- Generated `docker-compose.yml` passes the sign-in, sign-up, invitation and PDF-signature settings and reads an optional `.env.app`.
- On an externally managed database, a plain foreign key to the natural-key column satisfies a tenant-scoped link, so the app starts.
- Manager: creating and building an app shows the step it is on and how long it has taken.
- Manager: each app has Rename, Duplicate, Backups and Delete. Delete lists what will be lost, asks for the app's name, refuses while the app is running and keeps the backups you made.
- Manager: "Bring data out" and "Bring data in" work for apps created in the Manager, and a backup holds only your app's records.
- Project dashboard: CI workflows older than the newest 200 runs are read too, a run no hosted machine picked up is not counted as red, and a failed gate record with newer passing evidence shows as out of date.
- Bringing records back restores multi-line text, linked records (including self and two-way links), documents and auto-number counters, all or nothing.
- `npdev db export` works for fields and tables named like SQL words.
- `npdev db import` refuses a cut or edited export instead of bringing in half of it.
- Generated apps: a CSV or Excel export that had to be cut now says the file is incomplete and why.
- Generated apps: dates and numbers follow the person's region on the screens that still ignored it, and a date-only value no longer shows the previous day.
- Generated apps: Record History can put one past value back ("Restore this value").
- Generated apps: the Administration group lists each platform page only to a caller that page admits (Store, Box Inspector and Promotion also in apps with no admin concepts; Executions for SUPERUSER). An ADMIN without the SUPERUSER role keeps a menu link to flow analytics.
- Rebuilding an app no longer deletes the data snapshot taken before a column drop, and a container build no longer receives the app's `data/` folder or `.env.*` files.
- A generated app's start scripts work from folders with spaces, apostrophes or ampersands.
- `npdev run app` shows the generator's own error even when Gradle prints text that is not UTF-8.
- A deactivated person's browser can still open the sign-in page.
- Records of soft-delete concepts can be brought back: "Undo" right after a delete, and a Trash view with Restore. A soft delete no longer destroys the record's files.
- Apps with sign-in have a Users screen (`/users.html`) for the workspace administrator: roles, last sign-in, invite, deactivate, reset two-step sign-in, sign out everywhere.
- Accessibility in the Business UI: row buttons name their record, form errors get a focusable summary, column headers sort from the keyboard, content behind a dialog is inert.
- Phones: photo fields offer the camera and shrink large photos before upload; role-experience forms upload photo and file fields; e-mail, phone and web fields open the right keyboard.
- Telegram and WhatsApp: confirmations are readable, in the app's language, and say what they do not show; a location pin is passed to the assistant; other message types get a polite answer.
- `npdev validate` shows file, line, column and a caret for each problem; `npdev why <code>` explains 22 validator codes. MCP `npdev_validate` no longer fails on auto-fixable models.
- Claude Code plugin: from a clone, `/plugin marketplace add <clone>` then `/plugin install npdev@npdev`; authoring skills, the MCP tools and a `model.json` check after each edit.
- `npdev dev` prints numbered stage lines with the time each took.
- Three starter apps for `npdev init --from`: `starter-field-service`, `starter-appointments`, `starter-shop` (demo data, roles, lifecycle, dashboard, a "what to try first" guide). `npdev init --list` shows them first.
- Manager 0.13.63: a new app gets a "Start it now" button; messages name the screens as the menu does.
- Seed, import, procedure and flow writes apply the same field rules as the REST API (length, pattern, check digits, range, precision, enum, date formats); a value a rule refuses answers 422.
- CSV import reads a Windows-1252 file (what Excel writes by default in Portuguese) and says so in the dialog.
- The two contributor graph pages pass an accessibility check (contrast, headings, keyboard use, no sideways scroll), which now gates their publication.
- A failed "load sample data" message is translated like other server messages.
- `NPDEV_LANG=en` wins over a Portuguese machine locale in the hosting guides.
- The refusal of the old `procedures` key names the flow step that replaces each procedure step.
- Workspace layout: the sample apps and solution apps live under `Definitions`, beside the app definitions and the pack workshop.
- Generated apps: the side menu stays on dashboard pages that declare no `regions`; a list reopened from the menu reads the server again; dashboard charts show enum labels; dashboard drill-down controls are named by their visible text; global search keeps Tab inside the dialog; an error summary link reaches file and picker fields.
- Role grants and removals, account creation and invitations made by a workspace administrator are in the audit log, and the last administrator can no longer be removed through the role API.
- A refused rule or guard reads as a plain sentence naming the fields, in English or Portuguese; the expression is in the response's `expression` field.
- Flow writes (create, update, save, delete) now recompute rollups and announce the change, on JDBC and in memory.
- A flow's delete is limited to the flow's own tenant.
- `npdev validate model --structural-only` (MCP `npdev_validate_structural`) no longer rejects a model composed from packs for the `pack::member` names composition creates.
- Generated `docker-compose.yml`: a redeploy now runs the new jar (the old volume over `/app` kept serving the first one).
- Generated `docker-compose.yml`: `docker compose up` no longer fails when `NPDEV_SUPER_USER_KEY` is unset; only the observability profile needs it.
- Generated apps serve `/actuator/prometheus` (Super User key required); it answered 404, so the observability profile collected nothing.
- `npdev host deploy --ssh` waits for the new version to become healthy and, when it does not, puts the previous image back, keeps the new version's log and exits 1. `NPDEV_DEPLOY_HEALTH_TIMEOUT` changes the 300 s wait.
- `npdev validate model --structural-only` (MCP `npdev_validate_structural`) no longer runs `npm install` in the repository; without the Node packages it uses the built-in validator.
- Redeploying a generated app with Docker Compose now runs the new version; it kept running the first one.
- With in-memory storage, a flow's `findById`, `query`, `exists` and `unique` found nothing; they now read the stored records.
- Added: anonymise a person's data (LGPD, GDPR). Mark fields `"personal": true`; an admin of the workspace previews it, types to confirm and gets a printable receipt, on a record, on the Users screen (English and Portuguese) or through `/api/admin/privacy`. The values leave records, the trash, history, traces and files. Counts and sums do not change.
- Added: generated apps let you edit a cell directly in the list, if you may update the record (English and Portuguese).
- Improved: the guide an AI author reads shows how to limit a status change to a role, freeze child rows and hold one open row.
- Added: the Manager's New app can start from a ready-made app (Appointments, Field service, Small shop), shows what to try first and proposes a folder.
- Added: adding a ready-made part in the Manager says who does its work and who can change its new lists.
- Added: tests for your own model. A guide (`docs/reference/MODEL_TESTS.md`), a knowledge card and the MCP tool `npdev_test_model` show an AI how to write and run them.
- Added: web push (optional, off by default). With `notify.webPush.enabled` in `config.json`, bell notices and @mentions also reach each person's phone or computer while the app is closed, title only. Each person turns it on per device, in the business UI bell or on an `/x/` screen. Not yet tried against a real push service or phone. See `docs/CONFIGURATION.md`.
- Fixed: generated apps no longer offer Edit, or let a board card be dragged, on a row the write rule refuses (`GET /api/concepts/_can` answers `update` as well as `delete`), nor offer later lifecycle states when a plain user creates a record in a form, a panel's add row or a workbench. Regenerate to get this.
- Fixed: refusals for records still in use are written in plain words.
- Fixed: record @mentions show in the bell also in an app with no `notify` binding.
- Fixed: a person who may not read accounts sees `Account …1a2b3c4d (name hidden)` on a list instead of a raw id.
- Fixed: SQL errors on MySQL, PostgreSQL and SQL Server in webhooks, file and object fields, anonymise and web push. Sign-in now records the stored user name, not the typed one.
- Added: an app with accounts (`auth.mode` `jwt`) starts on your computer with no other setting. With the `dev` or `trial` profile, when nobody has an account yet, it makes the user `admin` with a random password and writes both to `secrets/FIRST_ADMIN.txt`. `npdev.auth.first-admin.enabled=false` turns this off; with the `prod` profile it stays off unless you set it to `true`.
- Added: the three starter apps sign people in with a username and password. Their plain staff role cannot delete; in the shop it cannot change products or prices either.
- Added: for an app with accounts the command line makes and shows no API key, and signs in by itself where it must call the app (`NPDEV_APP_USERNAME` and `NPDEV_APP_PASSWORD` choose another account). `npdev acceptance run --app-dir` reads the app's own credential.
- Added: Manager 0.13.70 shows where the first username and password are when the running app asks for them.
- Fixed: `npdev dev` shows the generator's error for a bad `config.json`, and regenerates when that file is saved.
- Fixed: `npdev dev` applies a save live again for a model with packs or split files, warns again before a change that could lose data there, and the app can still be started afterwards.
- Fixed: when a rebuild fails, `npdev dev` puts the previous screens back too. It refuses a port another program is using. Commands with `--app-dir` find the app on the port it runs on.
- Fixed: the sign-in page offers "Create account" only when an account can be created there.
- Added: in an app with accounts, the generated start scripts say where the first password is and make no API key, and the smoke test (`Test-App.ps1` too) signs in.
- Improved: an app that uses the built-in identity pack no longer gets warnings about labels that pack does not declare.
- Fixed: on PostgreSQL, two people added at the same moment as the first of a new workspace no longer make one of them fail.
- Fixed: when the Control Panel cannot create an administrator, the app's log says why.

## [beta1.21] - 2026-12-22

Highlights of what landed on `main` since the `beta1.20` tag (not exhaustive; the model language is now 3.0.0). Behaviour changes are listed in `BREAKING.md`.

### Fixed before this release (2026-12-22)
- `npdev dev` refuses an undeclared rename or a removal before it builds, restores the previous build from a real copy and says when the app is down.
- Login, signup and reset throttles read the address the proxy wrote, not one the caller can choose; generated apps send security headers, compress responses and cache static files.
- `npdev host deploy --ssh` dumps the database before a redeploy (Postgres, MySQL, SQL Server) into `backups/pre-deploy/`, apart from the nightly restore points; the `--ssh` and `--api` (Render) deploys set an encryption key for authenticator-app secrets.
- Foreign keys are indexed on PostgreSQL and SQL Server; values placed in an HTML e-mail are escaped; a truncated search says so.
- The Business UI grid's CSV export and import follow the person's locale (report CSV downloads are unchanged).

### Added before this release (2026-12-22)
- `admin.timeZone`: the day `today()` and `isToday()` read, and the zone of scheduled flows.
- A CPF/CNPJ check-digit rule (`checksum`), the `alphanumericOnly` normalizer and Brazilian identifier generators for seed files.


### Added
- **The NPDev validator accepts a connector header** (R1) -- the online validator's `POST /mcp` accepts `Authorization: Bearer <token>`, so no secret is needed in the URL. Not yet proven from claude.ai (SURF-1).
- **Generated apps usable as a connector** (R2, not yet tried from claude.ai) -- an app's existing MCP token works as a connector header; `/api/mcp` answers a missing or wrong credential with 401. Steps in `docs/reference/AGENT_ACCESS.md` section 5.
- **KPI tools and task tools for agents** (R3) -- `expose` entries `{ "dashboard": "<screen>" }` (tool `get_dashboard_<screen>`, `npdev-widget-feed.v1` values computed as the caller) and `{ "tasks": true }` (`list_my_tasks`, `get_task`, `complete_task`, confirm-gated on chat channels). MCP `tools/call` results carry `structuredContent` next to the text.
- **Per-user OAuth for `/api/mcp`** (R4) -- `agentAccess.channels.mcp.oauth` (`enabled`, `accessTokenMinutes`, `refreshTokenDays`, `extraRedirectUris`): Claude and Claude Code connect as each signed-in person, with no token copy-paste; Connected apps on `/agent-link.html` lists and disconnects them. Needs `auth.mode: jwt` and the identity pack. Proven locally with a scripted OAuth flow, not yet connected from claude.ai.
- **Interactive cards in Claude** (R5) -- `agentAccess.channels.mcp.apps: { "enabled": true }` shows task approvals and dashboard tiles as MCP Apps cards; text stays the fallback. Proven locally (cards driven in a host harness), not yet shown inside claude.ai.
- **NPDev health snapshot** (R6, partly) -- `scripts/ai/build_health_snapshot.py` writes `npdev-health-snapshot.v1`. The validator artifact page, the app report page and the widgets are templates that are not part of this release.
- **`npdev ai relay calibrate --from <kit> [--dry-run]`** -- turns a calibration run (answers + results.json) into `outputBudgetChars`, `maxPasteChars` and `calibrated: true` in `NPDevCli/relay-targets.json` (margins 0.8 output, 0.9 paste), refusing a target whose run is inconclusive or lacks plan and model, and keeps the Manager's fixture in step. `relay stats` now measures the MODEL's characters (not the raw answer), counts prompts in characters (CSV column `prompt_bytes` is now `prompt_chars`, new `model_chars`) and keeps cut-off answers as an upper bound (`smallestCutOffModelChars`, `outputEvidence`). Manager 0.13.56: the picked AI shows its limits and says "estimated" until calibrated.
- **`signature-x509`: a certificate-backed `signature` adapter** (REG-384, slice 1) -- same port as `signature-inproc`, so a model changes `"adapter"` and nothing else. Signs with an X.509 certificate from a PKCS#12 file under `secrets/signature` (password from a file or `NPDEV_SIGNATURE_PASSWORD`) as a detached CAdES-B-B signature that a third party can verify against the real file (checked here with `openssl cms -verify`), and verifies the chain against `secrets/signature/trust/`, the certificate's validity and key usage. New verdict reasons `CERT_UNTRUSTED`, `CERT_EXPIRED`, `CERT_NOT_YET_VALID`, `KEY_USAGE_INVALID`, `CERT_REVOKED`, `REVOCATION_UNKNOWN`. Revocation (slice 2) is asked over OCSP, then CRL, for the whole chain below the anchor: `npdev.signature.revocation=off|soft|hard` (default `soft`: an answer that cannot be had is `revocation:"unknown"` on a valid verdict; `hard` refuses it), only signed answers count, and they are kept under `data/signature/revocation-cache/`. Slice 4 verifies a signature made OUTSIDE the app (a detached `.p7s` beside a PDF, from a person's certificate): `verify` also takes `{"algorithm":"CMS-DETACHED","signature":"<Base64 or PEM>"}` and checks it against the real bytes with the same chain, validity and revocation rules (one signer, a detached CMS, signed attributes and a signed reference to the certificate are required). A valid verdict of either kind now carries `certSubject` and a `level`: `ICP_BRASIL_CHAIN` / `EU_QUALIFIED_CHAIN` only when the operator filed the root under `secrets/signature/trust/icp-brasil/` or `trust/eu/` AND the certificate says so (an ICP-Brasil policy OID, not confirmed against a real ICP-Brasil certificate; QcCompliance plus QcSSCD for the EU, tried only with a test PKI), otherwise `ADVANCED`; the level classifies the certificate and chain, it is not a legal opinion. Slice 3 adds a TRUSTED signing time (RFC 3161): with `npdev.signature.timestamp.url` set, `sign` asks that time stamp authority for a token over the signature and writes `CAdES-B-T` (when it cannot, `sign` fails with `SIGNATURE_TIMESTAMP_UNAVAILABLE`, never a silent downgrade to a signature without the time the operator asked for), and `verify` reads the token of ANY signature: a certificate that expired after signing still verifies, a revocation later than the token is `revocation:"revoked-after-signing"` (a key compromise is never excused), and the verdict carries the authority's time as `timestamp`; a token that does not belong to the signature is `TIMESTAMP_INVALID`, one from an authority nobody trusts is ignored and reported as `timestamp:"untrusted"`. The authority's certificate goes in `secrets/signature/trust/tsa/` (trusted for tokens only, never as a root for signers) or in any trust folder. Bouncy Castle `-jdk18on` 1.87 is the new dependency. Slice 5 signs a PDF as PAdES (the label names the format the code writes; no PDF viewer or ITI validator has opened a produced file yet): a document map with `contentType: application/pdf` (what `documentRender` returns) is signed INTO the PDF (`PAdES-B-B`, or `PAdES-B-T` with a time stamp authority) as an incremental update that leaves every original byte in place, and the signed PDF comes back in the record's new optional `artifact` (`contentBase64`, `contentType`; additive, `SignedDocument.fromMap` ignores it): keep it and pass THAT PDF to `verify` with the record (the record's `digest` is the SHA-256 of the bytes the signature covers). `verify` also judges a PDF somebody else signed: `{"algorithm":"PAdES-EMBEDDED"}` reads the one signature out of the file; a PDF with several signatures, a document time stamp or encryption is `ALGORITHM_UNSUPPORTED`, anything appended after the signed range is `DIGEST_MISMATCH`. `npdev.signature.pdf=pades|detached` (default `pades`; a typo refuses the boot) chooses what a PDF becomes, `detached` keeps the CMS beside the file as before. PDFBox 2.0.37 is the new dependency, declared in both RuntimeHost build files and forced over the 2.0.24 that openhtmltopdf asks for (document-render-inproc is tested on it).
- **Built-in `signature` capability** (REG-383) -- `SignatureCapability` is no longer a reserved placeholder: adapter `signature-inproc` signs (`sign(document, signer?)`) and verifies (`verify(document, signature)`) text, a `documentRender`-shaped bytes map or any record, with an Ed25519 key in `<app>/secrets/signature` (created on the first sign, rotation through `retired/<keyId>.pub.pem`). A changed document or an altered signature is a verdict (`valid:false`, reason `DIGEST_MISMATCH` / `BAD_SIGNATURE` / `UNKNOWN_KEY` / `TENANT_MISMATCH`), not an error; no document or no signer is refused (`SIGNATURE_DOCUMENT_REQUIRED`, `SIGNATURE_SIGNER_REQUIRED`). Dev adapter only: no certificate, no trusted time (local key, app clock); no statement about legal standing. Example and live probe in `dsl-conformance-max`.
- **Push for `notify.send`** (N1) -- `npdev.notify.push.url` (+ `key-env`, `format` generic|ntfy, `ntfy-topic-prefix`) forwards each in-app notification to a push gateway in the background (3 attempts, never blocks or fails the step). Off by default; see `docs/CONFIGURATION.md`.
- **Arithmetic in a flow `set` step** (K1) -- an expression with `+ - * /`, `min`, `max`, `round(x, places)` (HALF_UP); a division by zero fails the step.
- **`runQuery` step `params`** (K2) -- binds the query's declared parameters (literal or `$ref`); at run time an unbound parameter is refused instead of returning every row.
- **`capabilityCall` `errorTarget`** (K3) -- a failed outside call stores `{code,message,kind,retryable,httpStatus?,details}` under that state key and the flow goes on; success clears it. Without it a failed call still fails the flow.
- **`geo.closest`**: `excludeIds` (ids or `{id}` maps) and `withinCount` in the result (G1).
- **`flows[].runAs: "system"`** -- a flow that must act on rows its caller may not touch (a rider's request marking a driver busy)
  runs its steps, and the flows it calls, as the tenant's system principal (`$user.isSystem`); the tenant never changes and
  audit/capability state record `onBehalfOf` (the original caller). A `system` flow must be `expose: internal` (reached by
  `callFlow`) or started by an event, schedule or webhook. Probe `96-run-as-system.json`.
- **Temporary trust for unsigned packs from the owner's NPR** -- `NPDevCli/pack-trust-defaults.json` lets `pack add`/`pack update` accept an unsigned pack whose source starts with a rule's `match`, without `--allow-unsigned`, until the rule's `until` date (2027-02-28). The lock records `signature.acceptedBy: trust-defaults:<id>`; an app in `enforce` mode still refuses; signed packs are unaffected; after the date the refusal says the trust ended.
- **The browser-AI relay accepts a model that imports NPR packs** (REG-332) -- an answer whose `packs[]` has a remote `from` is resolved with `pack update` into the staged folder (unsigned packs only through the temporary trust rule above); the `npdev.lock` is written with the model on apply. No internet, an invented pack or an untrusted one is a plain NEEDS_FIX. The briefing's hand-pasted pack list is replaced by a "Pack catalog" section generated from the NPR catalog (compact bundle 24,275 -> 25,149 chars).
- **Manager 0.13.37: Packs becomes "Ready-made parts"** (REG-333) -- in the main list under My apps, no longer under Advanced. Shows the parts an app uses with a plain status (Checked / From your catalog -- accepted until <date> / Not checked), an Update button when the saved catalog has a newer version, and a Find more list (search, Add to this app). New CLI: `pack add|update --json` print one `npdev-pack-change.v1` document and put model.json and npdev.lock back when the part is refused (untrusted, not in the catalog, no internet) or the app would stop validating with it; `pack list` adds `trustUntil` and `latestVersion`. The screen holds no pack logic.
- **A built-in `geo` capability: distance and "nearest" with no code** -- new adapter module `NPDevKernel/adapters/geo-inproc`
  (`geo-inproc`, type `GeoCapability`) with `distanceKm` (`fromLat,fromLng,toLat,toLng`) and `closest` (`lat,lng,candidates[{id,lat,lng}]`,
  optional `limit`, `maxKm`, `speedKmh`; returns `found,id,distanceKm,etaMinutes,ranked[]`). A model declares `{"name":"geo","type":"GeoCapability","adapter":"geo-inproc","operations":["distanceKm","closest"]}`
  in `capabilities[]` -- no Java to write or review, so a browser AI can use it through the relay (user code still
  needs T4.4). Takes one map OR a flow step's `args` list read positionally in key order, like `notify`
  and `mail`. Wired in `NpdevPluginConfig`, both plugin manifests, `dev`/`alt` bindings and both CI test lists. Proven end to end on the ride-hailing
  sample (nearest of three available drivers assigned, an offline closer one ignored, a fourth ride ending `NO_DRIVER`); 11 adapter tests.
- **The AI authoring briefing now teaches packs, splitting a model with `$ref`, saving flows, flows that hand queried rows to your own
  code, custom capabilities and HTTP connectors** (REG-327 for the persistence gap it exposed) -- `docs/content/authoring-for-ai.yml`
  gained "Reuse and extend". A chat reply that carries only `model.json` is told not to split the model or write Java.
- **A browser-AI answer can be an element upsert, for a model too big to send back whole** (REG-323, T4.2) -- with `--phase f4` a change or
  fix may answer `npdev-elements.json` (`upsert` of complete elements by `name`, `remove`, `renames`) instead of `model.json`. NPDev applies
  it to the model the AI was shown and then treats the result exactly like a whole-file answer: same validation, same authoring gate,
  same preview, same apply and undo, and the same model (test). 14 root arrays can be upserted (their elements require `name` in
  `model.schema.json`; a test pins the list to the schema); the others say why and ask for the whole file. It absorbs the usual
  slips instead of failing: a key in the singular or another case, one element sent as an object, the same element twice (last wins), a
  rename with or without the new content, a removal of something already gone, an element that shrank to under half (warned: an AI that
  thinks upsert merges). An element kept in a fragment file, or a base that moved since the AI was shown it, is refused with the way
  out and never guessed. Removing a concept still needs the owner's confirmation. The Manager opens a change or fix conversation as
  phase f4; a new app stays on the base phase.
- **A browser AI's suggestions about settings are shown, and nothing is written without the owner's tick** (REG-323, T4.5) -- with
  `--phase f4` an answer may carry `npdev-config-proposal.json`. Each change is sorted into "you can do that in Settings" or
  "refused" (database, ports, secrets, identity, egress and the app's own name are never changed from a chat; the value is not
  echoed back), and `relay ingest` returns them as `configProposals`. The only setting a chat may propose for applying is the
  app's theme (`ui.theme.name` / `ui.theme.choices`, T4.5b below); a knob needs an existing CLI command that writes it before it
  earns an entry.
- **The f4 prompt was measured with a new bench arm, and the bench found three defects in it** (REG-323, F4) -- `scripts/ai/bench/relay_f4_arm.py`
  runs an f4 change through the real engine against one free model (smoke test: 5 cases, one run each; not a pass rate). With the new
  text 4 of 5 cases were complete in the first round; without it no AI used a theme, page, menu or seed. Fixed: a repair follow-up
  now says to resend EVERY file (it said `files=2` and, for a partial answer, "send only the model and the manifest", so an AI that fixed
  a theme's contrast lost its page, menu and sample data); an app too big to send whole can now be changed by a look, page, menu or
  sample data alone (an empty `npdev-elements.json` is accepted when other files carry the change; alone it is still refused); and
  the prompt lists the colour names a theme may use.
- **The f4 prompt now tells a browser AI it may send themes, pages, a menu and sample data -- and the Manager shows the app-look change as an optional tick** (REG-323, F4) --
  every `--phase f4` change or fix prompt carries a short section after its file briefing: `themes/<id>.json` (with `basedOn`), `web/*.html|css|svg`
  plus `pages.json`, `menu.json`, `seeds/<id>.json`, and `npdev-config-proposal.json` as the way to choose the app's theme; each with an
  example the tests run through the real checker, so the text cannot teach a shape ingest refuses. A small f4 model's prompt is now the
  measured prompt plus that section (before, it got nothing extra); other phases and a create are unchanged. The text has NOT been
  measured with the relay bench. In the Manager's browser-AI preview, a theme or theme-choice
  change the AI asked for is one optional box, unticked and never blocking Apply, with the sentence in the person's language; a
  suggestion or a refusal is a plain line. Apply sends the ticked `config:<property>` codes and the done line says the settings were
  applied. Proved by the render test with a stubbed CLI, not yet on the real window.
- **A browser-AI answer can carry sample data and the menu tree, and `npdev dev` / `run` now carry a model's seeds** (REG-323, F4) --
  with `--phase f4` an answer may carry `seeds/<id>.json` and `menu.json`, written with the model all or nothing and undone with
  it. A seed is checked with the seed schema's and the seed runner's rules before anything is written: its `id` must be its file name
  (otherwise the whole app cannot be generated) and it needs a `label`; the concept must be one of the model's; a `$ref:` needs an
  alias declared in an earlier record, a `$gen:` generator must exist, a `raw` seed cannot template, a `$file:` is refused (a chat
  cannot send the file) and one seed may make at most 10,000 rows. `menu.json` (`{label, kind?, target?, ordinal?, requiredRole?,
  children?}`, nesting allowed) is MERGED with the app's own the way `pages.json` is: the AI may send only the new node, a node
  already there is updated in place, nothing is dropped; a PAGE node whose page was not sent is sent back, the platform's INTERNAL
  kind is refused, and a `url` or `items` the menu would ignore, an unknown concept, or a role the model does not declare is a
  warning. A page linked by `menu.json` is no longer reported as unlinked. **A bug found on the way:** `npdev dev` and `run` (how the
  Manager runs an app) never staged `seeds/` into the app, only `generate app` did, so "Load sample data" was empty for an app run
  from the Manager; both now stage them, and a seed that is not JSON stops the phase with the reason. Proved on a real generation of
  a relay-made folder (seed staged, menu rows `Shop > Customers` + `Shop > Orders page`, page in the static folder); the app was not
  booted.
- **A browser-AI answer can carry hand-made pages, and a `web/` folder beside the model is now mounted without a flag** (REG-323,
  T4.3b) -- with `--phase f4` an answer may carry `web/*.html|css|svg` and a `pages.json` (`[{path, label, requiredRole?,
  ordinal?}]`, `path` relative to `web/`). They are written with the model all or nothing and undone with it. The generator
  fails generation of the WHOLE app when a web file has a name the platform ships (`shell.js`, `info.html`, anything under
  `themes/` ...), so that is said first, naming the rule; the names live in `relay-ingest-policy.json` and are pinned to
  `FinalAppAssembler` by a twin-pair rule. `pages.json` is MERGED by path with the one in the app when the owner applies (an AI
  that sends only the page it adds does not delete the other menu entries); `web/orders.html` in an entry's path, a missing label
  and the same page twice are understood; an entry whose page was not sent, a role the model does not declare and a new page
  nobody links are told (error / warning / warning). A page that loads from another site, or a `web/theme.css` that restyles every
  screen, is a warning. An answer that only adds a page is a change, not "nothing changed". **A script is still never accepted:**
  `<script>`, `on*=` handlers and `javascript:` in html were quarantined before; an `.svg` was NOT scanned at all (a script in it
  would have walked past the JS quarantine) and now is, and css gets its legacy script hooks (`expression(`, `-moz-binding`,
  `behavior:`, `javascript:`) checked too. To make pages reachable, `npdev dev`, `run` and `generate app` now mount `<model
  folder>/web` when `--web-assets` is absent (before, `npdev dev` -- how the Manager runs an app -- mounted nothing, and
  `generate app` only with the flag); a mistyped `--web-assets` is still an error. Proved on a real generation: a relay-made app's
  `orders.html` is in the static folder, its menu seed has the "Orders overview" entry, and the theme the owner confirmed is the
  generated default.
- **`npdev config set-default`, and the first settings a browser AI may change -- with the owner's tick** (REG-323, T4.5b) --
  `npdev config set-default --app <folder> --key ui.theme.name --value sunny` writes one flat key of `config.json`'s `defaults`
  (the only way before was editing the file by hand); everything else in the file is kept. With `--phase f4` an answer's
  `npdev-config-proposal.json` may now propose `ui.theme.name` (a theme that exists, or arrives in the same answer) and
  `ui.theme.choices` (a list of themes, or `*`): they come back as `configProposals[]` with `status: applicable` and a
  `confirmCode` (`config:ui.theme.name`). `relay apply --confirm-warning config:ui.theme.name` writes the setting inside the same
  all-or-nothing step as the model and the theme file, and `relay undo` puts the old `config.json` back byte for byte; a proposal
  nobody confirmed is not applied (the result's `configSkipped` says so), the stored value is checked again at apply time, and an
  app with no `config.json` gets the rest of the answer and is told. An answer that only selects a theme is a change, not
  "nothing changed". Every other setting stays "you can do that in Settings", and the never-from-a-chat list (database, ports,
  secrets, identity, egress) is unchanged. The Manager offers the theme setting as an optional, unticked box.
- **A browser-AI answer can carry themes, checked with the generator's own rules before they are written** (REG-323, T4.3a) -- with
  `--phase f4` an answer may carry `themes/<id>.json`; it is written with `model.json` all or nothing and undone with it. The
  generator fails generation of the WHOLE app on one bad theme, so each is checked first, in the same words: file named `<id>.json`,
  at most 20,000 bytes, valid JSON, not a built-in id, structure and WCAG contrast of the theme as used after `basedOn` (the failing
  colour pair is named), and a `model.json` that tries to pick the theme (`settings.ui.theme`, which the schema does not have) is sent
  back with the way out. An answer that changes only a theme, leaving `model.json` identical, is no longer refused as "nothing
  changed". Which theme the app USES is `config.json`'s `ui.theme.name`, which a chat cannot write by itself (the owner's tick,
  below): an unselected theme is saved with a `theme-not-selected` warning naming that setting. The Python theme validator moved to `NPDevCli/npdev_theme_validate.py`
  (one copy; `scripts/quality/check-themes.py` imports it).
- **A phase-f4 prompt now tells the AI what to send back** (REG-323, T4.1 composer + T4.2 choice) -- `relay start` returns `answerMode`:
  `files` for an app made of several files (every fragment and context is shown as it is, with how to return the changed ones; the size
  rule uses the largest single file), `upsert` for one file above 60% of the answer budget (ask for `npdev-elements.json` instead of
  `model.json`), `whole` for everything else, which adds NOTHING. The text is in its own file, `NPDevCli/relay-prompts-f4.json`, so the
  bench-measured `relay-prompts.json` is untouched and every other prompt is byte-identical to the measured one.
- **A browser-AI answer can carry fragments, written all or nothing and undone file by file** (REG-323, T4.1) -- with `--phase f4`
  an answer may hold `fragments/*.json` and `contexts/*.json` beside `model.json`, for a new app or a change. The check stages the
  app's current files plus the answer's into a folder, so the Java gate and the plain-words preview see the ONE model the files make
  together (an app whose model is already split can also be changed by an answer that sends `model.json` alone). Apply saves the
  previous bytes of every file -- or ABSENT -- and writes the fragments BEFORE `model.json`; if any write fails every file already
  touched is put back and nothing is recorded as applied (a file that cannot be put back is named, not hidden). Undo puts every file
  back, `model.json` first, deletes the ones the answer created, and refuses -- naming them -- when one was edited since. A kind of
  file apply cannot write sends the answer back by name instead of being dropped. Also fixed:
  a create that failed after the scaffold left a half-made app behind on Windows (the scaffold's read-only `.git` defeated `rmtree`).
- **`npdev ai relay start --answer-size`, and a repeated cut-off now asks for less** (REG-326) -- a chat AI that cuts its answer
  short used to be asked for the same size again, and twice in a row sent the conversation to a fresh chat with the same demand.
  Now the first cut-off keeps the measured follow-up, and each repeat asks a NEW app for half the size (its core first, down to
  4000 characters) in the same chat. `--answer-size auto|small|medium|large|CHARS` (default auto) states a size up front for a new
  app; auto adds nothing, so every default prompt is byte-identical to the measured one. `start` also reports `wholeFileFits` for a
  change or a fix: whether that model can be written out whole in one answer (it cannot above 60% of the chat's answer budget;
  fragments and element upserts, REG-323, are what lets such a model be changed). The budget numbers are still placeholders until
  the calibration run; no provider publishes its chat answer limit.
- **`npdev ai relay`** -- use a chat AI in a browser, no API key and no MCP: `start`, `prompt`,
  `ingest`, `apply`, `undo`, `status`, `list`, `abort`. It composes the measured prompt, sorts
  whatever comes back into one outcome (ready, cut off, left parts out, asked questions, out of
  quota, ...) with the next message to paste, validates it, runs the authoring gate for a change
  (a rename, removal or security change needs the owner's explicit yes), applies with a backup and
  undoes byte for byte. The Manager's Prompter now shows this same prompt and has a paste-back box.
  See `docs/AUTHORING_WITH_AI.md`.
- **Use a browser AI** (Manager 0.13.24) -- a new screen under My apps for the same job with no API
  key: say what you want, COPY one text, give it to any chat AI you already use, paste its answer
  back, read what it would change in plain words, tick the box a removal or rename asks for, and
  Apply; a change can be undone. Ask AI on Home and Edit now lead here, and the API-key screen is
  one button away on both, carrying the request across. `npdev ai relay apply` now refuses a new
  app's name that is not one plain folder name (`../x`, `a/b`, `C:x`).
- **Use a browser AI takes the answer three more ways** (Manager 0.13.25) -- on step 3, Ctrl+V works
  anywhere (no need to click the box first), a Choose a file button opens the system dialog for the
  file the AI made (`.json`, `.txt`, `.md`, `.zip`), and dropping that file on the window works too.
  All three go through the same check as a pasted answer and tell the CLI how they arrived
  (`paste`, `file-picker`, `drop`).
- **Use a browser AI finishes the job** (Manager 0.13.26) -- after Apply the app is generated, built,
  started and waited for until it answers, with one live sentence per stage, then Open the app. A
  change to an app that is running stops it first (a running app holds its own files). A failed build
  or start says so in a sentence, keeps the reason under See what happened and offers another try;
  Undo makes Update the app now available again. `npdev ai relay apply --parent-dir D` now puts a new
  app in `D/<name>/<name>`, the folder layout New app makes, so two apps never share one `ArtifactNP`.
- **Use a browser AI: follow-ups and a history** (Manager 0.13.27) -- "Take it to another AI" (free
  limit reached) and "Copy for a new conversation" (going in circles) now copy the CLI's
  `next.freshChatPrompt`, the whole request for a new chat; every other follow-up button still copies
  `next.prompt`, the short message for the conversation already open. A small list under the answer
  box, drawn from `npdev ai relay status`, shows the rounds so far (cut off, mistakes to fix, new
  conversation, waiting for the answer).
- **Use a browser AI: changing the app you just made works** (Manager 0.13.28) -- four defects found
  driving the real window, none visible to the mocked render check. (1) `npdev ai relay` found the
  model of a Manager-made app (its `<name>-app` folder, the model beside it) when starting a change
  but not when checking or applying one, so every answer came back as "the app changed since" and
  nothing could be applied; start, check, apply and undo now share one resolver. (2) A change to a
  running app regenerated it before stopping it, and Windows refused to replace the folder the
  running app held open ("The app could not be built"); it is now stopped first. (3) After creating an
  app, Make another change listed the apps read before the new one existed, and switching to the
  API-key screen and back brought the other screen's older app choice with it; starting over now
  re-reads the list and the switch carries the chosen app once the other screen has re-read its own.
  (4) An app this window started that then stopped by itself (the schema guard refuses to boot a
  destructive change, on purpose) stayed in the Manager's table of running apps, so every later start
  answered "already running from this window" and nothing ran, even after Undo; an exited process is
  now forgotten.
- **Use a browser AI: a second app on the same address says so** (Manager 0.13.29) -- generated apps
  share port 8080 by default, so making a second app while the first runs could not start. The
  screen waited three minutes and said only "started but has not answered yet"; it now stops waiting
  once the probe has said another app holds the port for 30 seconds (a new app needs a while before it
  even tries the port, and the other one may just be stopping) and says in one sentence which problem
  it is and what to do (stop the other app in Running apps, then try again); the app's own
  explanation stays under See what happened. Try again on a new app that is already running now stops
  it before regenerating it, as a change always did.
- **Use a browser AI: the answer is picked up when you copy it** (Manager 0.13.30) -- while step 3 waits,
  the Manager looks at the clipboard once a second, so pressing the chat AI's own Copy button is the
  whole job: no switching back, no paste. Only the Rust side reads the clipboard (`arboard`, text only,
  `src/relay_watch.rs`); the page starts and stops it and always shows a notice with a Stop button.
  A text is looked at only if it carries this conversation's `NPDEV-BEGIN <code>` marker, or carries no
  marker and is a JSON object with `concepts`; anything else is dropped on the spot (not stored, not
  logged, not even its length -- only a SHA-256 of the last text stays in memory). A match goes to
  `npdev ai relay ingest --source clipboard-watch` and is drawn exactly like a pasted answer; the
  prompt echo and a wrong-conversation answer stay silent. It stops when the step is left, the answer
  is ready, the conversation ends, or the switch **Watch the clipboard while waiting for an AI**
  (Settings > AI, on by default) is turned off. A clipboard that stays unreachable for ten seconds
  (a locked-down desktop, another program holding it) turns the notice into "cannot watch the clipboard
  on this computer, paste the answer" instead of claiming to watch. New events `relay-answer` and
  `relay-watch-state`.
- **Use a browser AI: what the answer would change, in Portuguese** -- the preview sentences and the
  removal/rename warnings were English in a Portuguese window. `npdev ai relay` now writes them in
  the conversation's language (`npdev_relay_preview_pt.py`, from each line's `code` and `params`, so
  the words change but what a tick confirms does not); other languages are untouched, and a line it
  cannot write keeps its English text. Model names and the AI's own words stay as they are.
- **Use a browser AI: the answer is picked up when you save it** (Manager 0.13.31) -- some chat AIs
  hand the answer over as a file (a `model.json`, a zip) instead of text to copy. While step 3 waits
  the Manager now also looks at the Downloads folder every two seconds, so saving the file is the whole
  job. Only the Rust side reads it (`src/relay_downloads.rs`, `src/relay_watch.rs`): files that appeared
  after the waiting began (created or changed, so a browser's old `Last-Modified` does not hide one),
  top level only, `.json` `.zip` `.txt` `.md`, up to the CLI's own size limits, and only once two polls
  in a row saw the same size (a download still being written is never read). A file is kept only if its
  text carries this conversation's `NPDEV-BEGIN <code>` marker or is a JSON object with one of the
  protocol's keys (`concepts`, `upsert`, `remove`, `renames`, ...); a zip needs such a `model.json`,
  `npdev-elements.json` or `npdev-submission.json` inside, read in memory and never extracted. Every
  other file is forgotten (nothing stored or logged), and the Manager never moves, renames or deletes
  anything. A match goes to `npdev ai relay ingest --file --source downloads-watch` and is drawn like
  a pasted answer, saying "Got the answer from your Downloads folder". The same answer arriving by
  Copy and by Download within ten seconds is checked once. One notice, one Stop and one switch cover
  both places -- the switch is now **Watch the clipboard and the Downloads folder while waiting for
  an AI**, so a person who had turned the clipboard watching off keeps it off -- and `relay-watch-state`
  carries `sources`, so the notice names only the places really being read.
- **Use a browser AI: a conversation left half-way comes back from Home** (Manager 0.13.32) -- the CLI
  already kept every conversation on disk, but a window closed in the middle of one had no way back in.
  Home now asks `npdev ai relay list` once it is drawn (the CLI takes one to three seconds while the
  Manager starts, so Home does not wait for it; a failure means no card) and, when a conversation is still
  open, makes it the next step: **You have a conversation with an AI in
  progress -- Continue**, with the person's own request (cut to 80 characters) under it. Continue opens
  the screen and lands on the step the conversation is really at, from `relay status` and the new
  `relay_stored_prompt` command (`npdev ai relay prompt --code`, the latest round's stored text, nothing
  composed again): an answer that was READY and never applied goes to its preview; an answer that was
  not ready goes to step 3 with the same sentence and the message to send that it had; a conversation
  never answered goes to step 2 with the text to copy again. Coming back to the conversation the window
  is already in changes nothing, and one that cannot be read, or was finished meanwhile, says so in a
  sentence and leaves a fresh step 1. A conversation nobody touched for 14 days is left alone (it
  stays on disk): one forgotten chat would otherwise be the next step for good, hiding every other
  card. A re-read of the app list no longer turns an open change into a
  create. Home's card text now fills `{app}`/`{ask}`/... with function replacers, so a request or an
  app name containing `$&` shows as typed.
- **Use a browser AI: pick the chat AI, and send a long text as a file** (Manager 0.13.33) -- step 2
  now has a button for each AI the CLI knows (`NPDevCli/relay-targets.json`, read by
  `npdev_relay_targets.py`, listed by `npdev ai relay targets`): ChatGPT, Gemini, Claude, Grok, Kimi,
  DeepSeek, Google AI Mode (its own target, not Gemini) and Another AI. A button opens that AI's
  https address (the window holds no address of its own and never opens one from an AI's answer) and
  `npdev ai relay target --code X --target T` records the choice on the conversation and says whether
  the latest prompt fits that chat as a plain paste (`maxPasteChars`, a conservative placeholder per
  AI until the owner's calibration run flips `calibrated`). When it does not fit -- today only Google
  AI Mode (8000 characters against a 19,000-character prompt) -- **Save as a file to attach** writes
  the prompt into the conversation's own folder (never Downloads, where the watcher would read it
  back), opens that folder with the file selected (`relay_prompt_attachment`, the opener's reveal),
  puts the one short line to write beside it on the clipboard (`attachmentMessage` in
  `relay-prompts.json`), records the round as delivered by attachment and goes on to step 3. The
  window shows no path unless the folder could not be opened. Picking up a conversation marks the AI it
  was taken to. New commands `relay_targets`, `relay_choose_target`, `relay_prompt_attachment`.
- **Use a browser AI: an answer that deletes data goes through a guarded upgrade** (Manager 0.13.34, REG-320 and REG-321) -- a
  change that removed a kind of record or a field could be ticked and applied, and the app then refused to
  boot: dropping a table or a column needs the app's own separate, itemized acknowledgment, which this
  window did not give, and by then the running app had been stopped. The CLI's preview now says so as data
  (`needsSchemaAcknowledgment` on the warning and on the preview, in `schemas/ai/ai-relay-ingest-result.schema.json`).
  For a change to an app whose folder it knows, the screen shows one box per removal and, once all are ticked,
  upgrades the app in place with an itemized acknowledgment (backup, rebuild, boot, automatic rollback;
  REG-321). Any other answer that needs the acknowledgment is declined. A rename (the data is kept) still asks
  for the person's yes. `relay apply` on the command line is unchanged.
  Found on the way, and fixed here: confirming a rename failed in the Manager because the pipe's own check
  refused the `>` every RENAME code carries (`RENAME:field:Customer.firstName>givenName`); and when two
  translation templates both matched a sentence, the shorter won and a Portuguese rename read half in
  English -- the template with more fixed words is now tried first (`ui/i18n.js`). After a check, focus
  now lands on the preview's button (it was requested while the buttons were still disabled).
- **Use a browser AI: a failed build or start can ask the AI to fix it** (Manager 0.13.35, REG-322) --
  when the app just made or changed could not be built, or was started but never answered, the screen
  kept only an exit code and a log path. It now offers Ask the AI to fix this: the Manager (`relay_fix.rs`)
  finds that run's own newest log inside the app's `logs` folder -- the page names the app and which run
  failed and can never name a file -- reads the last ~6000 characters with the Java stack frames left
  out (a Gradle `--stacktrace` build ends in tens of thousands of characters of `at org.gradle...` with
  the cause above them; the plain tail held only frames), and `relay start --intent fix`
  scrubs it (secrets redacted, the app's folder and the home folder anonymised) before it goes into the
  prompt. The conversation is a change to the same app and its Apply builds and starts it again. Not
  offered when the run left no log, when the app could not even be started (no fresh log of its own to
  learn from), or when another app holds its port (not a fault in the app).
- **Fixed: the Manager never saw whether a script failed** (REG-324) -- `npdev monitor ops --json` ended
  its stream with an indented, multi-line result; the Manager reads that stream one line at a time, so
  every script's `done` event said exit 0 with no log file. A failed build was "started" and the person
  waited minutes for an app that could not run ("The app was started but has not answered yet"); Studio's
  rebuild said "rebuilt and restarted"; the AI loop only coped by scanning for "BUILD FAILED" (RUN-35).
  The verdict is now one JSON line (`exitCode`, `ok`, `logFile`; without `output`, which was already
  streamed and which the Monitor's run box would print twice). A real failing build now ends in about
  45 seconds on "The app could not be built." with its exit code and log path.
- **Fixed: with an app selected, asking for a NEW app on "Use a browser AI" turned into "change that app"**
  (Manager 0.13.36, REG-325) -- the workspace puts its selected app back in a screen's app list whenever the
  list is rebuilt, by firing the same `change` a click fires, and this screen read that as the person picking
  an app. Within seconds the choice flipped to "change", the new-name field vanished, and Apply then said "Give
  the new app a name first" for a name that had been given. The workspace now flags its own `change`, the
  screen ignores the flag, and a choice the person made with the two buttons stays until they pick an app.
- **`npdev ai relay stats`: what the conversations on this computer say about each chat AI** -- read-only,
  from the stored conversations, nothing sent anywhere. `--csv` prints one row per round in the calibration
  log's column order (`date,target,plan,prompt_id,intent,round,prompt_chars,paste_ok,answer_chars,model_chars,copy_method,outcome,findings,final,rounds_to_pass,minutes,notes`;
  plan, prompt_id and notes are the person's to fill in), so a calibration run no longer means writing rows by
  hand; `--json` adds, per AI, how many conversations passed, the average rounds, how many passed in two or
  fewer, the largest prompt that got an answer and a suggested output budget (80% of the smallest cut-off model size,
  else of the largest complete one). Conversations made while testing NPDev are in there too: filter by `target`.
- **`fix` conversations scrub the error text themselves** (`npdev ai relay start|prompt --intent fix --errors-file`) -- the
  prompt template told the AI the failure text had "secrets and personal paths removed", but nothing in the CLI did it: it
  trusted whoever called. `npdev_relay_scrub.py` now makes the text safe before it enters a prompt that leaves the computer:
  the app's own folder (generated app and the model folder beside it) becomes `<app>`, the home folder `<home>`, any other
  absolute path `<path>/<last name>` (a stack trace still says which file), then the credentials and privacy data of
  `npdev_redact` (one definition of "secret" for everything that leaves the machine). `start` reports how many of each kind it
  replaced (`errorRedactions`, never what). Found while testing it, fixed before landing: a drive pattern that mangled
  `https://` URLs, paths with spaces that leaked their tail, and redacting before anonymising, which rewrote the user name
  inside the app's own folder so it no longer matched. The Manager's **Ask the AI to fix this** button (0.13.35) goes through the same scrub.
- **Agent Access** (`agentAccess` model block): a generated app serves a standard MCP endpoint
  (`/api/mcp`) so Claude Code/Desktop or any MCP client can use its data as tools, and optionally
  runs a Telegram bot linking a Telegram account to an app user for plain-language chat -- every
  tool call executes through the app's own REST API as that user, so existing role permissions and
  row-level `access` rules decide what happens, never a second permission system. See
  `docs/reference/AGENT_ACCESS.md`.
- **Agent Access over WhatsApp**: `agentAccess.channels.whatsapp` now runs a WhatsApp Cloud API
  channel next to Telegram -- Meta delivers to `/api/hooks/agent/whatsapp` (signature-checked), a
  user links with `link <code>` from the Connect page, and writes still wait for a Confirm button.
- **Verification panel** (`npdev verify --panel`): one inventory of what verifies this system --
  name, category, command, last result, last run, last duration -- rendered as a Kanban and a table.
  A new Manager tab for the repo, and a READ-ONLY `verification.html` emitted into every generated
  app. One contract (`npdev-verification-panel.v1`), two producers, one renderer.
- **`npdev probe`**: an occasional runtime diagnostic that boots a generated app under the JaCoCo
  agent and reports EXECUTION REACH -- what a real session actually executed, including code
  delivered as prebuilt jars that build-time coverage structurally cannot see. Deliberately never
  called "coverage", and it never writes a coverage floor.
- **`npdev verify --run <id>`**: run a declared verification item from the Manager. ID-only input
  resolved from the cadence ledger, executed through the existing controlled-command runner. No HTTP
  surface; the generated app's panel has no execute path at all.

### Fixed
- The generated business UI's two fallback navigation groups were hard-coded Portuguese
  ("Dados"/"Paineis") in every app, so an English app's sidebar showed Portuguese headings. They are
  now the platform strings `shell.navData`/`shell.navPanels`: "Data"/"Panels" by default,
  "Dados"/"Paineis" for an app whose `experiences[].admin.locale` is `pt`. The `shell.*` string ids, which the generator
  already applied but `model.schema.json` refused, can now be overridden in `experiences[].admin.strings`.
- The **Beta 0 release gate** had never completed a run since April, for three stacked reasons in its
  own plumbing, none of them a defect in NPDev: `npm --prefix` ENOENTing on Windows so the schema
  validator never started (gate 1 of 27); the gate installing Java 21 while the builds request a
  Java 17 toolchain (gate 8); and a hygiene script deleting `NPDevRuntimeHost/build.gradle` -- a
  TRACKED file -- which dirtied a clean checkout and blocked release eligibility outright.
- `docker-linux-proof` now records SKIPPED with a reason on a non-Linux Docker daemon instead of
  failing. It builds a Linux image, so on a Windows-container daemon it cannot run at all. Skipped is
  never reported as passed.
- `runtimehost-core/gradlew.bat` was committed with CRLF in the object database, so it read as
  modified on every checkout since the Gradle wrapper bump. Renormalized.

## [beta1.20] - 2026-08-26

Scoped to the 214 commits between `beta1.19` (`522b0c8c`, 2026-08-15) and this tag (`6ca4edfb`).
Every releases since `beta1.8` landed with no `CHANGELOG.md` entry (recorded as a known gap in
`scripts/policy/changelog-versions.json`); this entry does not attempt to reconstruct that backlog
retroactively, only to bring the file current from here forward. Highlights, not an exhaustive
commit-by-commit list — see `git log beta1.19..beta1.20` for that.

### Added
- New `npdev` CLI verbs: `impact` (change-preview report over the existing migration-diff/
  inspect-usage/pack-diff backends, R1.6), `bench` (per-app latency probe with saved baselines,
  R3.7), `service` (install/uninstall wrappers around the guarded launchers, R9.6/R8.4),
  `package`/`upgrade` and `pack verify` (R9.5/R8.3), `pack search` + NPR catalog (R8.4), `monitor
  hotswap` and `monitor clone` (isolated instances for parallel testers, R3.8), `inspect bonds
  --diagram` (self-contained ER-diagram HTML/SVG), and pixel-diff visual regression with
  incremental dev-loop builds (R3.6/R1.2/R9.8).
- Pack system: an `extends` keyword on `pack.json` (PACK-10, R8.11), sealed-pack jar building with
  real REST-layer CRUD wiring (BUILD-2), Ed25519 pack signing + a trust policy (PACK-8/R8.7), OCI
  Distribution API v2 pull, `pack publish --push` with digest pinning and shared multi-app ingress,
  transitive pack dependencies with mutable tag pinning, pack-declared seed data (R8.8), pack role
  bindings and document bands (PACK-9/R8.9, R5.7), and additive pack extensions with collision/
  sealedness refusal (R8.11).
- DSL: effective-dated values (`concept.temporal` + `asOf` resolution, R5.8), `concept.softDelete`
  (R5.4), declarative `sequences[]`/`nextNumber()` (R5.3), cross-concept invariants at aggregate
  scope (R4.4), per-locale label maps (R5.6), predicate grammar v2 — OR/IN/contains/null tests/
  reference paths (R4.3), inbound `webhooks[]` with HMAC (R6.2) and a real outbound webhook adapter
  (R6.1), document rendering with real MIME mail (R6.3), and a cross-app messaging event bridge
  (R6.4).
- UI: bulk selection and bulk actions on every concept grid (R7.8, with batched PATCH/DELETE
  endpoints), a generic CSV import wizard (R7.6), keyboard-first entry in modal/picker/workbench
  grid (R7.9), a responsive pass on grid/forms/workbench/sidebar (R7.10), dashboard gadgets that
  drill through to a pre-filtered grid (R7.5), an async-flow-execution rail (R7.7), and a routine
  recorder in the generated shell (R3.9).
- Ops: scheduled backups with retention and an observability profile (R9.9/R9.10), model-wide
  reference index + orphan validation + `rename --cascade` (xref), and server-enforced field-level
  access (R5.5).
- Quality: JaCoCo coverage ratchet baseline across all four Java builds (R3), Dependabot + CodeQL +
  workflow-permissions hardening (R2).

### Changed
- **`NPDevKernel/adapters/expression-cel` renamed to `runtime-support`** (RUN-5, 598 references
  across settings/build files, CI workflows, policy JSON, docs and ledger) — the module never had a
  CEL library dependency; the old name was simply wrong. Zero functional change.
- `EDIT-12`/`R10.3`: the frozen `npdev-templates/static-react/` bundle was deleted (owner decision)
  now that `static/model-authoring.html` covers starter templates and all seven scaffolding
  actions — a generated app no longer serves `/npdev-ui-react/` at all. See `BREAKING.md`.
- `RUN-24`/`RUN-22`: `npdev dev` now hot-swaps a `METADATA_ONLY` model edit with no app restart,
  and the served UI manifest patches in place — proven live by a real browser routine, not staged.

### Fixed
- **R5.2/RUN-1 (the last one): a concept's uniqueness check no longer loads the whole tenant table
  into memory to compare in the JVM.** `ConceptStore#existsUnique` pushes a candidate-narrowing `WHERE`
  down to SQL first; every row it returns is still re-checked in Java against the canonical rule, so a
  dialect formatting wrinkle can only ever cost a harmless false positive. Measured 7.4x on 100k rows.
- **RUN-11/R9.3: a `MigrationMutex` now stops two instances booting against the same database from
  both running the schema migration at once** — closes a real hole where a concurrently-applied,
  half-finished migration could leave a database in an inconsistent, half-migrated state.
- **REG-193 (found live, not staged): a platform-added internal table now self-heals onto an
  already-migrated database.** Internal-table `CREATE TABLE` was emitted only into Flyway's
  one-time `V1__` script, so a newly-registered internal table appeared on fresh databases and was
  silently absent from existing ones — hit in the wild via `npdev_cron_fire_claim`, causing an HTTP
  503 on three app/config combinations.
- REG-195: access rules using `$user.roles.contains(...)` no longer always deny.
- RUN-4/R2.6: capability calls (`external-ai-http`, `mail-smtp`) now carry an enforced deadline via
  a context-propagating executor, closing a case where a hung adapter call never timed out.
- RUN-3/R8b: `NULLS FIRST` ordering now routes through `SqlDialect` instead of being hardcoded,
  fixing a cross-engine ordering divergence.
- QUAL-22/R2.7: the cron scheduler no longer hard-requires a `DataSource`, and each cron window is
  claimed so two instances cannot double-fire it.
- SCALE-2: the JVM's 255-constructor-parameter ceiling no longer silently caps a model at 255
  concepts with a compile failure nobody had read (`SCALE-1`'s nightly ladder had been red every
  night since its first run).
- QUAL-12/13/14, REG-182/183: `engine-support.yml` now runs on every push to `main`, not only a tag
  or manual dispatch — it had gone dark for 15 merges, including the one that shipped a
  non-executable `gradlew` into `beta1.18`. `run-runtimehost-core/gradlew` itself is restored to
  executable, which is what unblocked this release's own CI.
- Security: `fast-uri` bumped 3.1.4 → 3.1.5 in `json-schema-validator` (audit finding).
- Manager: an ops-lock leak, Flyway/DB-identity test gaps, and a JWT cookie-auth NPE.

## [beta1.8] - 2026-08-08

Everything below is scoped to the 12 commits that landed on `main` between `beta1.7`
(`6a87d8e`) and this tag, plus ROUND2_PLAN.md's R1 work landing directly before the tag — not a
retroactive pass over the much larger "Earlier changes" backlog below, which predates this entry and
is tracked separately.

### Added
- Per-app Java level (`config.json`'s `build.javaVersion`) and declared third-party dependencies
  (`build.repositories[]`/`build.dependencies[]`) for generated apps (deps-and-java/PLAN.md,
  REG-140/REG-141). `AppDependenciesEmitterTest` added as regression cover for the dependency
  emitter, which had shipped with none (ROUND2_PLAN.md R1a).
- Semantic-behavior-writeback shipped for real (REG-138) — `execute()` now actually mutates the
  model instead of the excluded-by-default stub.

### Fixed
- REG-139: blank-page-on-fresh-boot crash in the editor's `ModelEditorPanel`, three-layer fix,
  verified live (RED/GREEN).
- Editor: removed dead structural-writeback code; fixed an asset-copy bug that dropped JS chunks.
- A generated app's "step0" zero-setup trial profile could fail to boot at all
  (`UnsatisfiedDependencyException` for `DataSource`, then a second one for a duplicate
  `TraceStore`/`FlowInstanceStore` bean) whenever its model resolved to the InMemory engine at
  generation time — exactly the case for any app generated without a live database connection, and
  exactly the path the Manager's "New app" zero-setup flow depends on. Found and fixed as part of
  the Gradle/Spring Boot bump below; see `REG-143`.

### Behavior changes
- **`build.javaVersion` widened from `enum [17, 21]` to a floor-only `minimum: 17` — any integer
  >= 17 is now accepted, with no upper bound (ROUND2_PLAN.md R1c).** Not a breaking change (every
  config valid under the old enum stays valid). To make values above 21 actually buildable, not
  just schema-accepted, `NPDevRuntimeHost`'s own bundled Gradle wrapper (copied into every
  generated app) was bumped 8.5 → 9.5.1, `foojay-resolver-convention` 0.8.0 → 1.0.0,
  `org.springframework.boot` plugin 3.3.2 → 3.5.16 (its `bootJar` task called a Copy API method
  Gradle 9 changed — the only thing in the whole corpus that caught this was the generator's own
  packaged-app boot-proof tests, which are also the only tests that run `bootJar` at all), ArchUnit
  1.3.0 → 1.4.2, and Mockito 5.11.0 → 5.23.0 (with an explicit Byte Buddy 1.17.7 override) — all
  three of the last found live to fail against Java 25's class file format otherwise. Platform
  modules (dsl/kernel/generator/adapters/runtimehost source) are unaffected; only the template
  shipped inside generated apps moved. See `BREAKING.md` and ledger `REG-143`.

### Chore
- Stale branches cleared, `docs/MANAGER.md` made discoverable from the README (FINAL_PLAN.md
  F1+F2).
- REG139_PLAN.md I2/I3: delete stale branch, sync remaining Java 17+ fixtures.

## Earlier changes (released by beta1.20, not split by version)

### Added
- LNCH-12: scheduled/background flow execution (`flow.schedule`, cron-triggered, ControlPanel
  visibility at `/api/admin/cron-schedules`).
- LNCH-16: optimistic locking on concept writes (`row_version`, compare-and-swap through
  `ConceptGateway`, 409-with-current-record conflict contract). See `docs/reference/OPTIMISTIC_LOCKING.md`.
- LNCH-17: flow transaction-boundary contract — `onFailure` compensation steps (saga pattern,
  crash-resumable), documented atomicity/durability guarantees. See
  `docs/architecture/FLOW_TRANSACTION_CONTRACT.md`.
- LNCH-10 slice 1: CSV export (`GET /api/concepts/{concept}/export.csv`, streaming/paged, an
  Export CSV button on every generated grid). See `docs/reference/CSV_EXPORT.md`.
- LNCH-21: `docs/architecture/APP_UPGRADE_CONTRACT.md` — the platform-owned/app-owned boundary in
  a generated FinalApp, written down precisely for the first time.
- LNCH-22: `docs/DSL_REFERENCE.md` (generated from the schema —
  `scripts/docs/generate_dsl_reference.py`), `docs/TUTORIAL_FIRST_APP.md` (golden-path tutorial,
  gate-tested by reusing the `simple-contact-intake` sample).
- LNCH-23: `LICENSE` (Apache-2.0, copyright Marcelo Giazzon), `docs/RELEASE_PROCESS.md`,
  `docs/adr/ADR-0007-distribution-model.md`, `scripts/quality/run-release-checklist-gate.ps1`.
  License, telemetry ("none at launch"), and distribution model ("self-hosted, source-first")
  decisions ratified 2026-07-17; trademark clearance remains open (a preliminary search found a
  real naming collision — see ADR-0007 §5 — a professional search is still required).
- `docs/adr/ADR-0006-authoring-path.md`: the AI-first, editor-secondary authoring-path decision
  (LNCH-18); `docs/NON_AUTHOR_FRICTION_LOG_TEMPLATE.md` for recording the DoD's still-outstanding
  non-author test run.
- `docs/CONFIGURATION.md` (LNCH-22): full reference for every `npdev.*`/`NPDEV_*` startup-config
  property, matching the exact anchor IDs `StartupValidator`'s error messages already link to.
- `scripts/quality/run-app-upgrade-contract-gate.ps1` (LNCH-21): proves live that a `web/`
  customization survives two full regenerations byte-identical — the gap
  `docs/architecture/APP_UPGRADE_CONTRACT.md` had flagged as "true by construction but not yet
  proven by a test."

### Behavior changes
- **`npdev doctor`'s `git-present` check is a `warn`, not a `fail`.** Its detail named two reasons
  that were both false -- git is not needed to clone NPDev on the Manager's path (versions arrive as
  a zip) and, since the fix above, is not needed by `npdev init` either. A hard failure took the
  Manager's whole Ready screen red on a machine that works perfectly well, and
  `_scrapforai_check`'s own docstring already wrote the rule: a doctor that goes red over an
  optional tool teaches people to ignore red. The check id is unchanged.
- **`engine-support.yml` and `storage-dialect-conformance.yml` now run on `push: tags`.**
  `release_candidate.py` requires a run of both AT THE TAG'S EXACT SHA, and nothing produced one --
  the first is dispatch-only and the second's `paths:` filter matched nothing on a typical release
  commit. The RC gate refused twice on 2026-08-10, ~20 minutes each time. (GitHub does not apply
  path filters to tag pushes, which is why the conformance one is a `tags:` key inside the existing
  `push:` entry rather than a second trigger.) **Unverified until a real tag fires it.**
- **LNCH-1 T1 (data-integrity fix): an upgrade no longer relaxes `NOT NULL` on the platform-managed
  columns, and repairs databases an earlier build already loosened.** Every fingerprint-changing boot
  used to strip `NOT NULL` from `version`, `row_version` and `tenant_id`, because they appear in the
  manifest's full column set but never in its model-derived *required* set (only `id` escaped, via the
  live primary-key read). A `NULL` `tenant_id` makes a row invisible to every tenant-scoped read; a
  `NULL` `row_version` silently defeats LNCH-16's compare-and-swap. On the next boot, any already-
  loosened platform column is backfilled (`NULL`s only — real values are never overwritten) to its
  platform default and restored to `NOT NULL`, recorded as a `TIGHTEN_PLATFORM_COLUMNS` row in
  `npdev_schema_history`. **Operators upgrading an app built before this change will see one repair
  pass on the next boot.** Verified live on real Postgres with real data.
- **LNCH-1 T2: the platform `version` column is now additive-eligible, so a table missing it
  self-heals.** Previously `version` was declared by the manifest but never added by any migration, so
  a table missing it produced an `UNKNOWN` delta item — which, since closeout C1, refuses the boot
  unless an itemized token authorizing a **whole-schema wipe** is supplied. This removed the most
  likely real-world trigger of a total data-loss event. `version` and `row_version` remain separate
  columns. A consequence worth knowing: the missing-column route to the whole-schema recreation is now
  unreachable from any diff the current generator can emit; the path is deliberately kept, and kept
  token-gated, as a safety net for hand-modified schemas, pre-T2 manifests, and future non-additive
  column kinds — see `docs/SCHEMA_EVOLUTION.md`.
- `BuildInfoEmitter`'s `npdev.generator.version` (embedded in every generated app's
  `npdev-build-info.properties`) now reads `git describe --tags --always` against the platform's
  real release tags instead of a hardcoded `"0.1.0"` literal, falling back to that literal only
  when there's no git checkout to read.
- `JdbcBusinessConceptStore` now joins the ambient Spring transaction (via `DataSourceUtils`)
  instead of always opening an independent auto-committing connection. A generated concept's
  `create`/`update` service method (`@Transactional`) now genuinely rolls back its kernel-gateway
  write if a later step in the same method (e.g. the JPA persist) fails — previously these were
  two independent writes. No model-schema change; a pure correctness fix, but noted here since it
  changes observable rollback behavior under failure.

### Changed
- **LNCH-1 closeout C1 (operator-visible): the whole-schema recreation now requires an itemized
  acknowledgment token.** Hardening X4.4 established that destroying *one* table's data needs a
  token; the whole-schema recreation destroys *every* table's data and was still reachable on the
  deprecated blanket `destructiveAllowed` flag alone — the most destructive operation in the system
  had the weakest authorization requirement. On a blanket-posture app, a boot whose delta report
  cannot be executed item by item (any `UNKNOWN` item) now **refuses** instead of dropping and
  recreating every table. The refusal names the unexplainable item(s), states plainly that
  proceeding would destroy all data in every table, and prints the token that authorizes it.
  **The blanket flag now authorizes exactly two things: a surgical `DROP_COLUMN` and a
  `NARROW_TYPE`.** Dev/CI loops that relied on "recreate everything on boot" should delete the
  database between runs or use a `freshdb`-style definition — note that `RecreateOnAppStart` is
  inert and is *not* an escape hatch. See `docs/SCHEMA_EVOLUTION.md`.
- LNCH-1 closeout C3: `AppGen\apps\simple-user-registry-h2local` now ships the **recommended**
  `schemaLifecycle` posture (`KeepExistingIfCompatible` + `allowDestructiveRecreate: false`) as a
  copyable worked example, and the authoring docs no longer pair `allowDestructiveRecreate: false`
  with the `I_UNDERSTAND_TABLE_DATA_WILL_BE_DELETED` confirmation string. Existing definitions are
  untouched; most still carry the deprecated blanket posture for backward compatibility, which the
  docs now state explicitly is history rather than a recommendation.
- LNCH-1 remediation R1: a destructive-acknowledgment token for a dropped concept (`DROP_TABLE`) no
  longer includes the live row count in its hash, so a token copied from `-PlanOnly` now matches the
  executor's boot-time token on the first attempt (previously impossible for a concept drop). Both
  token producers also route every SQL-type string through one shared normalizer
  (`SqlTypeNormalization`). **Any acknowledgment token computed before this change no longer
  matches** — re-run `Build-NpdevApp.ps1 -PlanOnly` to obtain the new token (a stale token simply
  refuses the boot with the new expected token printed; no data is at risk).

### Fixed
- **The first ten minutes on a machine that is not the author's** (close-the-gaps-2026-08-10 Wave 1).
  Four defects that only appear on a machine the NPDev Manager was actually built for, none of them
  reachable by any gate this repo runs, because every gate runs where git and java are already
  installed:
  - `npdev init` called `git init` unconditionally. With git absent that raised `FileNotFoundError`,
    which `main()` catches nowhere, so the Manager's **Create** button died with a raw traceback at
    the very first step -- on the machine `docs/MANAGER.md` advertised as needing "no git". The
    scaffold never needed git: every file is written before that call. It now reports the missing
    repository, corrects the README sentence that promised one, returns `gitInitialised: false`, and
    exits 0.
  - The built app was launched with a bare `["java", "-jar", ...]` at both launch sites
    (`npdev run app`'s BOOT phase and `dev_loop.boot`). The Manager passes its private JDK as
    `JAVA_HOME` only -- Gradle honours that and a bare `java` cannot see it -- so generate and build
    succeeded on the private JDK and the app then failed to start with the working JDK sitting
    unused, printing nothing, because `Popen`'s exception went to a stream the Manager discards. Both
    sites now use `java_launcher()` (JAVA_HOME first, PATH second, `None` reported as a diagnostic),
    and `npdev doctor` consumes the same function so the two can no longer disagree.
  - `HANDOVER.md` 2.6, the step it calls "the whole product", asked the tester to rename a field --
    the one edit NPDev refuses by design (`ACCEPTED_BOUNDARIES.md` B1). It now asks for an added
    field and says why.
  - `docs/INSTALL_ON_A_NEW_MACHINE.md`, `docs/MANAGER.md` and `HANDOVER.md` described controls that
    do not exist ("Doctor" button, an Apps-screen Run button, **Refresh**/**Start** where the window
    says **Re-check**/**▶ Run**), invented six database labels none of which is in the picker, and
    promised a Reset refusal that `STOR-15` shows nothing can switch on. Re-audited row by row
    against the running UI and CLI; the code half is filed, not papered over.
- **LNCH-1 T5 (`GATE-OBS-1`): `run-runtimehost-gate.ps1`'s exit code is truthful again.** The gate had
  exited 1 for four consecutive rounds on one check, `runtime-surface-reports-current`, while
  contradicting itself: it already passed `-PendingOk` to the surface-evidence step for exactly those
  package-namespace convergence checks, then re-read the same reports in the observability step and
  failed on them. The six named checks are now accepted as advisory, and **only** when they are the
  sole failures — any other failing sub-check still fails the gate, naming it. Build-time allowlist
  enforcement was and remains green. The governance realignment is tracked separately as
  `GATE-OBS-1a`, still open and needing an owner.
- **LNCH-1 T9.2: `LNCH-1-B8`'s refusal printed an unactionable remedy.** It advised rebuilding
  "without `-PlanOnly`", but the guard covers `-PlanOnly` *or* `-Upgrade`, so an `-Upgrade` run hit the
  same refusal and the instruction looped. It now says to rebuild with neither flag.
- **LNCH-1 closeout C4 (`LNCH-1-B8`): a failed `-Upgrade` no longer degrades the next migration plan
  into a false "fresh install".** `Build-NpdevApp.ps1` reads the previous compiled model from the
  output root and then wipes that root; a run that failed after the wipe destroyed the model, so the
  next `-PlanOnly` reported *"Fresh install — no previous compiled model to diff against"* **and
  exited 0** — the documented script-friendly "safe to proceed" gate signal — for a database that
  may need a destructive change. The snapshot is now preserved durably beside the plan echoes (keyed
  by definition folder, since several shipped definitions deliberately share one `scenario.name`),
  and a plan requested with no model available but durable evidence of a prior deployment now
  **refuses** with an actionable message instead of degrading. `GeneratorMain` gained an opt-in
  `--requirePreviousCompiledModel` so other callers get the same protection.
- LNCH-1 closeout C7.1: the RuntimeHost gate's `health-indicator-coverage` check no longer fails
  vacuously. It scraped `NpdevRuntimeModeConfig` for `public <Type> postgresXxx(...)` beans, a
  naming convention that no longer exists (they are `jdbcXxx`), so it matched zero surfaces and
  reported a coverage gap that did not exist.
- **LNCH-1 X1 (critical, operator-visible): a destructive upgrade authorized only by the blanket
  `destructiveAllowed` flag no longer wipes the whole schema.** On any app with
  `allowDestructiveRecreate: true` — the shape of every shipped app definition — a destructive change
  fell through to the whole-schema recreation even when every item in the delta report was
  surgically executable. Because that path drops the tables the *new* manifest lists, dropping a
  concept destroyed the data of every concept still in the model, while the orphaned table the
  upgrade was meant to remove survived. Authorization and execution strategy are now separate:
  authorization decides *whether* destruction may happen, and the report's content decides *how* —
  the whole-schema recreation is reached only when the report contains an `UNKNOWN` item. This is
  strictly less destructive in every case it changes. The blanket-flag deprecation warning now also
  itemizes exactly what is about to be executed.
- LNCH-1 X2: a table dropped from the model but still physically present (it survived a wipe, a
  crash, or a refusal) no longer loses its NPDev-ownership record on the next boot, which had made
  it permanently un-droppable. `ownedBusinessTables` is now `(previous ∪ current manifest) ∩ live
  tables`.
- LNCH-1 X3: the schema-ahead-of-build detector (which refuses an old jar redeployed against a
  database a newer build already migrated) was effectively inert — it skipped every
  additive-eligible column, which in a real manifest is nearly every column. It now also fires when
  a missing column coincides with an *unexplained extra* live column on the same table (the
  signature of a rename by a newer build), and reports an entirely-absent table once instead of
  column by column. A pure column *drop* by a newer build remains undetectable — documented in
  `docs/SCHEMA_EVOLUTION.md#refusals-and-rollback`.
- LNCH-1-B7: dropping a concept now actually drops its table. Previously `-PlanOnly` previewed a
  `DROP_TABLE` and demanded an acknowledgment token, but at boot `classify()` only enumerated
  manifest-declared tables, so the orphaned table was invisible, the boot classified as
  safe-additive, and the destructive path (and the token check) was never entered -- the table and
  its rows survived and the acknowledgment was never consumed. The executor now records the business
  tables it owns (`npdev_schema_metadata.ownedBusinessTables`) on every successful boot and acts only
  on orphans it can prove it created, so a table an operator added by hand in the same schema is
  never dropped. Apps with no ownership recorded yet keep the previous behaviour for one boot.
- LNCH-1 remediation R8: `scripts/quality/run-stateful-additive-migrations-check.ps1` could not parse
  at all (its `findings` strings used `\"`, which PowerShell does not treat as an escape) — so the gate
  had been dead, not merely reporting oddities. Fixed, and its permanently-red steps were either
  replaced with a real assertion (`old-migration-authority-quarantined`, a direct filesystem invariant)
  or removed with recorded rationale (a task that does not exist; CLI flags that subcommand never had).
- LNCH-1 remediation R6: a stale `renamedFrom` marker (one naming a column the previous model no
  longer has — the "renamed twice, marker never updated" case, which silently degrades a rename into
  a destructive drop) now surfaces a `WARNINGS` block in the `-PlanOnly` preview and a WARN log line
  at boot. Documented the marker lifecycle in docs/SCHEMA_EVOLUTION.md.
- LNCH-1 remediation R4: every mutating migration pass (table rename, column rename, NOT NULL
  relaxation, type widening, required-field backfill) now writes a write-before-execute
  `npdev_schema_history` row carrying the step name and per-item detail; the unique-precheck refusal
  row now records the violating tuples with a `UNIQUE_PRECHECK` label instead of an empty row.
- LNCH-1 remediation R3: a schema-ahead-of-build detector now refuses a fingerprint-MATCH boot whose
  live database is missing a core (non-additive) column this build requires — the "redeployed the
  old jar against a database a newer build already migrated" case, which previously booted deceptively
  clean and then failed at runtime. Recovery is roll-forward or restore (see docs/SCHEMA_EVOLUTION.md).
- LNCH-1 remediation R2: a new required field added in the SAME upgrade as an acknowledged
  destructive item is now backfilled-and-tightened (or refused if it has no literal default) on that
  boot, instead of being silently skipped and left permanently nullable. Enforcement moved to a
  single `afterMigrate` call site every boot path crosses.
- A pre-existing gap where a `forEach` flow step's loop body (`collectionRef`/`itemKey`/
  `loopSteps`/`maxLoopIterations`) was silently dropped by the canonical-JSON round trip every
  generated app's `NPDevModelProvider` reads at boot — found while wiring LNCH-17's
  `onFailureSteps` through the same writer/reader.
- CSV export header repeating the `id` column twice (LNCH-10 slice 1).

## Prior history

Everything before this entry was tracked via `docs/LAUNCH_READINESS_GAPS.md`,
`docs/OPEN_GAPS_AND_ROADMAP.md`, and `docs/MATURITY_CLOSURE_LEDGER.md` rather than a changelog —
this file starts fresh from here forward. See those documents for the full history of Waves 1-4
and the platform's earlier maturity checkpoints.
