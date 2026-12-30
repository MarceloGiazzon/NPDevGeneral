# NPDev feature guide

What NPDev can do, in the order you are likely to need it. Every section answers four questions:
**what it is** in one paragraph with no class names, **when to reach for it**, **JSON you can
copy**, and **the real app that uses it** — because a feature nothing in the corpus uses is a
feature nobody has proven.

You write a JSON *model*. NPDev generates a complete Spring Boot application from it — database
schema, REST API, web UI, background jobs — and you run that application. Nothing here is a
framework you import; it is all generated code you own (it does build and run against NPDev's kernel and adapter jars, staged next to the app).

Start with `docs/GETTING_STARTED.md` if you have not built an app yet. This guide assumes you
have one and want to know what else is available.

## 1. Concepts and fields — the UI you get for free

**What it is.** A concept is a thing your app stores: a customer, an order, a task. You declare
its name and its fields, and NPDev gives you a database table, a REST API over it, and a
working table-and-form screen — without writing a screen.

**When to reach for it.** Always. Everything else in this guide sits on top of concepts.

```json
{
  "name": "Task",
  "truthLevel": "T2",
  "ui": { "label": "Task" },
  "fields": [
    { "name": "id", "type": "uuid", "id": true, "required": true },
    { "name": "title", "type": "string", "required": true, "ui": { "label": "Title" } },
    { "name": "priority", "type": "integer", "ui": { "label": "Priority" } },
    { "name": "status", "type": "string", "ui": { "label": "Status" } }
  ]
}
```

The `ui.label` is not decoration — it is what the generated screen shows a human. A field
without one gets a warning, because a column headed `ownerEmail` is a column somebody has to
translate in their head.

**Real app:** `NPDevSamples/npdev-canary` — two concepts, a full working app.

**Forgiveness and phones, for free.** `"softDelete": true` on a concept adds **Undo** after a delete
and a **Trash** view with **Restore**; the rows and their files are kept, and there is no
empty-trash. On a touch device a `file` field that takes only images (`file.contentTypes`, or
none declared and a name containing photo, picture or foto) offers **Take photo**, and a large photo
is shrunk in the browser first. A `ui.widget` of `email`, `tel` or `url` opens the matching keyboard.
Apps with JWT sign-in and the identity pack also get a **Users** screen for the administrator
(`/users.html`).

**Personal data (LGPD, GDPR).** Mark what identifies a person with `"personal": true` (name,
e-mail, tax id, birth date, photo, remarks about them), and mark the reference that says whose
record a row is (`patientId` on a consultation) the same way. An administrator can then
anonymise one person from the record's detail view or the Users screen, or over the API (in an app without
sign-in, only with the Super User key): `POST /api/admin/privacy/preview` with `{"concept","id"}` shows what would
change, `POST /api/admin/privacy/anonymise` with `"confirm": true` replaces the values in every
record about them, the trash, their login and the platform's own logs. The records stay, so
totals do not change. It cannot reach backups, server logs, exported files or messages already
sent. An app that keeps its data only in memory and has no sign-in issues no Super User key, so it
cannot anonymise; a restart erases its data. Real app: `NPDevSamples/dsl-conformance-max` (`PrivacyPatient`).

## 2. The five ways to get a screen

**What it is.** NPDev will not make you hand-write a screen, but it will let you. There are
five paths, and the difference is how much control you want in exchange for how much you write.

| # | Path | You write | You get |
|---|---|---|---|
| 1 | Automatic Business UI | nothing — just concepts | a table + form per concept, with CSV/XLSX export and CSV import |
| 2 | a `screens[]` entry with an `admin` block (aggregates: `kind: "workbench"`) | one entry per concept | Selection / Detail / Transaction / Prompt screens |
| 3 | a `screens[]` entry of `kind: "custom"` with a `panel` block | the full screen DSL | exactly the screen you declared, including `dashboard` and `console` layouts (tiles, charts, tables) and `slots` for your own component above, below or instead of the body |
| 4 | a hand-made page, `web/*.html` beside the model | any HTML/JS you write | your page inside the app's shell (navigation, sign-in, roles), or public with no sign-in, calling the app through `NPDevShell.api` — see `docs/reference/HAND_MADE_PAGES.md` |
| 5 | untrusted-extension panel | your own HTML/JS asset | your asset, hash-pinned into the app |

**When to reach for each.** Start at 1 and move down only when you hit something it will not
do. Most apps never leave 2. Reach for 3 when a screen shows data from more than one concept at
once, or when the layout matters. Reach for 4 when no declaration fits: a drawing board, a map,
a storefront, a public gallery, a screen with your own design. Reach for 5 only when you are
bringing an existing page that must be hash-pinned.

```json
{
  "name": "TaskAdmin",
  "kind": "list",
  "concept": "Task",
  "admin": {
    "route": "/tasks",
    "surfaces": ["selection", "detail"],
    "selection": { "columns": ["title", "priority", "status"], "filters": ["status"] },
    "detail":    { "fields":  ["title", "priority", "status"] }
  }
}
```

That is a `screens[]` entry whose `admin` block declares the generated back-office pages: a filterable list and an editable detail form. (An aggregate's workbench is a `screens[]` entry of `kind: "workbench"`.)

**Real apps:** path 1 is every sample; path 2 is `dsl-conformance-max`'s
`WidgetOrderTypedActionsWorkbench`; path 3 is `invoice-bonds-demo`'s `InvoiceConsolePanel`, and
`NPDevSamples/f6-showcase` for the dashboard, console and slot layouts; path 4 is
`NPDevSamples/pigmentampas` (`studio.html` signed in, `gallery.html` public); path 5 is the
AppGen `WmsOffice` app, whose panels and flows declare `metadata.untrustedExtensionEntrypoint`.

## 3. Server-side logic without a public endpoint

**What it is.** A flow marked `"expose": "internal"` is server-side logic with no public endpoint:
another flow runs it with a `callFlow` step. `"expose": "ui"` lets a panel button start it. There
is no separate procedure block; the model has no `procedures[]` array.

- **DSL steps** — a small script of declared steps (`readConcept`, `map`, `updateConcept`,
  `return`). No Java, no build step of your own.
- **Untrusted-extension Java** — your own class, hash-pinned so the app refuses to run a
  modified one.
- **Pack-contributed** — a flow a library brings with it (see §6).

**When to reach for each.** DSL steps first; they are inspectable and they survive a
regeneration. Untrusted-extension Java when you need something the step vocabulary does not
have.

```json
{
  "name": "RenameTaskStatus",
  "concept": "Task",
  "expose": "internal",
  "steps": [
    { "type": "updateConcept", "id": "$input.id", "set": { "status": "$input.status" }, "output": "$task" },
    { "type": "return", "value": "$task" }
  ]
}
```

**A word about "Coda".** You may see the word in older notes. It means the author-code hook in
the generated CRUD path (`coda.allowed`), NOT a flow. The two are unrelated.

**Real app:** `dsl-conformance-max` — flows marked `"expose": "internal"`, run with `callFlow`.

## 4. Flows, events and event-triggered flows — behaviour that reacts on its own

**What it is.** Three escalating levels of "something happens without a user clicking it".

- A **flow** is an operation with a public endpoint — multi-step, transactional, callable.
- An **event** is an announcement your app broadcasts when something happened.
- An **event-triggered flow** is automation with no explicit caller: a flow whose `trigger` names
  an event (and optionally a `condition`), so it runs by itself when this event arrives and
  this condition holds.

**When to reach for it.** A flow when the caller waits for the answer. An event when something
else might care but the caller should not wait. An event-triggered flow when the reaction belongs
to the system rather than to any one caller.

Flows also `awaitEvent` — a flow can pause, durably, until something arrives, and resume days
later across a restart.

**Real app:** `await-resume-rehearsal` — a flow that pauses on an approval and resumes.

## 5. Bonds and references — how concepts point at each other

**What it is.** A reference field is a pointer from one concept to another, and NPDev treats it
as a first-class *bond*: it drives the foreign key, the picker widget in the UI, the delete
rule, and the join in a grouped query.

```json
{ "name": "owner", "type": "reference",
  "reference": { "target": "Person", "via": "id", "displayField": "fullName",
                 "onDelete": "restrict" } }
```

`displayField` is what a human sees in the picker instead of a UUID. `onDelete` decides what
happens to this row when the target is deleted, and it is enforced in the database.

A person who may read the record that holds the reference but not the target concept still sees
the target's display name, and nothing else: when the target itself is refused (403/404), the
screen asks `GET /api/concepts/_labels?from=<Concept>.<field>&ids=...`, which answers with the
display label only. There is no model keyword for it.

See the whole shape at once:

```sh
./npdev inspect bonds --model <model.json> --diagram bonds.html
```

Every generated app also draws its whole model for an administrator at `/model-map.html`: concepts
grouped by pack, references with their cardinality, each lifecycle and each process (flow), and
who may read or write each concept, read from the access rules. Filter it (`pack:payments`,
`role:CLINICMANAGER`, `near:Order`, `has:lifecycle`), hide elements or whole packs, drag them,
and save the arrangement in the app or as a file to keep or send. **Share as page** writes one
HTML file that opens in any browser with no app running; it keeps its scripts compressed
(about 0.7 MB instead of 1.7 MB), so the browser must be a current one (Chrome or Edge 103,
Firefox 113, Safari 16.4), and a browser that is not says so on the page. An administrator finds it in the app's
menu under **NPDev > Model map**, and in the NPDev Manager **Open the model map** on Start and
stop opens it already signed in. The same page for a pack, or for an app you are not running:

```sh
./npdev model-map bake --app <generated app> --out map.html [--pack <pack id>] [--plain]
```

`--plain` keeps every script readable in the page (1.7 MB) for a browser that cannot unpack the compressed one.

Views shipped with the app go in `definition/model-map/<id>.view.json` (save one from the page
with **Save view file**); the page opens one named `default` automatically.

Four more views open from the same toolbar. **Access matrix**: every role against every
concept, with what the access rules let it read, write and delete (on every row, or only on
some), ordered so that roles and concepts with the same rights sit together; a rule that names
no role (owner-only, for example) is marked, never shown as "nobody". Click a role to highlight
its concepts on the map, or download the matrix as CSV. **Events**: who emits each event (a
lifecycle transition, a process step, an inbound webhook) and who reacts to it (a process it
starts or one waiting for it), with the events nobody emits and nobody reacts to flagged.
**Compare**: load another version of the same model (its `model-graph.json`, or a shared or
baked page) to see what was added, removed or changed, which changes break whoever relied on
the older version, and the version bump they suggest. A page shared while comparing opens in
the comparison, and a pack's comparison can be baked:

```sh
./npdev model-map bake --app <generated app> --out diff.html --pack <pack id> --compare <older page or model-graph.json>
```

**What it becomes** (also a button on every concept's panel): for one concept, what the
platform made of it -- the routes it is served on (the records API, its own API, its screen),
every file generated for it with the generator step that wrote it, and who in the model uses
it (queries, screens, processes, the concepts that point to it). It reads the app's own
concept trace (written into the app at generation) through the ADMIN-only route, so a shared page says to open the map
inside the app instead.

**Impact** (also a button on every concept's panel): what would stop working if you removed a
concept, or one field of it. For the concept as a whole it lists every query, screen, process
and other concept that uses it; for each field it lists what uses that field, and the
identifier's row holds the concepts that point to it. It only reads: nothing here changes the
model, and it says that removing data also needs the acknowledgment the app asks for at
start-up. It lists what the model declares, so hand-written code and outside programs that
call the app are not seen. It reads the same concept trace as **What it becomes**, so a shared
page says to open the map inside the app instead.

**Methods** (a line on every concept's box that has any, and a section of its panel): what can
happen to the concept -- its lifecycle transitions (who may fire each one and the event it
emits), the processes that touch it, and the events it owns or its transitions emit. It is
read from the model graph, so there is nothing to declare.

**Real app:** `invoice-bonds-demo`.

## 6. Pack, module, `$ref` — three ways to split a model

**What it is.** Three mechanisms that take content out of one `model.json`. They are not
interchangeable.

| | `packs[]` | `modules[]` | a `$ref` entry |
|---|---|---|---|
| What it is | a distributable **Library** | an in-project **Module** | a file split |
| Namespaced | yes (`pack::X`, or an `as` alias) | yes (`module::X`) | no — flat merge |
| Versioned | semver + `npdev.lock` | no | no |
| Can live elsewhere | yes (`git+https`, `oci`) | no | no |
| Boundary enforcement | `requires` / `provides` | `imports[]`, acyclic, **compile error** | none |
| Physical DB isolation | no | `physicallyIsolate` | no |

**When to reach for each.** Organising ONE project: `modules[]` — it is the module mechanism,
and the reason is the boundary column. A module may only reference another it has declared,
the graph must be acyclic, and a violation is a compile error rather than a convention.
Shipping something for OTHER projects: `packs[]`. Splitting a file that got long:
a `$ref` entry in the array that got long, which is not a boundary at all.

A pack or module contributes its members under a qualifier, and references *inside* the
contribution are rewritten to match — a pack-contributed panel naming `Label` gets
`labeling::Label`, because that is what the concept is called once composed.

**Real app:** `dsl-conformance-max` — four modules (two physically isolated) and a `labeling`
pack contributing a concept, a query, an `admin` screen and a guide page.

## 7. Data lifecycle — what happens to your rows when the model changes

**What it is.** Your model changes; your database already has rows in it. `schemaLifecycle`
declares what NPDev may do about that. This is the section worth reading before you deploy
anything twice.

| `strategy` | What it does |
|---|---|
| `KeepExistingIfCompatible` | keep what is there when it still fits the model. **Start here.** |
| `DropAndRecreateOnStructureChange` | authorizes itemized column drops and type narrowings — and *only* those |
| `Ephemeral` | this app's data is disposable: every start drops the tables NPDev owns and rebuilds them |

**When to reach for `Ephemeral`.** A dev or CI app whose rows are throwaway. Never anything
whose data you would miss. It is scoped to tables the manifest says NPDev owns, so an app
sharing a database cannot take a neighbour's tables with it, and it must say so out loud:

```json
{
  "strategy": "Ephemeral",
  "allowDestructiveRecreate": true,
  "destructiveRecreateConfirmation": "I_UNDERSTAND_ALL_DATA_IS_DELETED_ON_EVERY_START",
  "scope": "NpdevOwnedTablesOnly"
}
```

**Renaming is not dropping-and-adding.** From a diff alone, "renamed `birthDay` to `birthDate`"
and "dropped `birthDay`, added `birthDate`" look identical, and guessing wrong destroys a
column. So a rename is DECLARED:

```json
{ "name": "birthDate", "renamedFrom": "birthDay", "type": "date" }
```

Declared that way it applies in place, with no data loss and no acknowledgment. Undeclared, it
is either refused or it costs you the column.

**A genuinely destructive change asks first.** Dropping a concept, or any change that cannot be
applied item by item, refuses the boot and prints the token that would authorize it. Run
`Build-NpdevApp.ps1 -Upgrade -PlanOnly` to see the itemized plan before you commit to it.

`npdev monitor` shows each app's posture as a DATA badge, so you can see at a glance which of
your running apps keeps its rows.

## 8. Show usage — what breaks if I change this?

**What it is.** A field is referenced from more places than it looks: panel columns and field
bindings, a query's `orderBy` and `where`, flow steps, visibility rules. `inspect usage`
lists every one of them.

```sh
./npdev inspect usage --model <model.json> --of Patient.birthDate
./npdev inspect usage --model <model.json> --orphans
./npdev inspect usage --model <model.json> --of Patient --diagram usage.html
```

**When to reach for it.** Before renaming or removing anything, and in a pre-commit hook —
`--orphans` exits non-zero when a reference points at something that does not exist.

Each result carries the exact structural path of the reference, which is what the rename
cascade edits:

```sh
./npdev migrate rename --model <model.json> Patient.birthDay birthDate --cascade --write
```

That stamps `renamedFrom` AND rewrites every reference, at a known location rather than by
string replacement. It refuses outright — changing nothing — if any reference is one it cannot
follow, because a rename that fixes what it can see and silently leaves the rest is worse than
one that stops: it looks finished.

Three outcomes appear in the output, and the third matters. **RESOLVED**: the target exists.
**UNRESOLVED**: nothing by that name exists, and `npdev validate model` now fails on it.
**UNDECIDABLE**: it could not be worked out without running the app. That is reported, never
counted as clean — "we could not check this" and "we checked it and it was fine" are different
answers, and a tool that prints them identically is how a broken model comes to validate.

## 9. Custom capabilities — code NPDev does not generate

**What it is.** A capability is a verb your app needs but does not implement itself: send an
email, call a payment provider, score a risk. The model declares the verb; an adapter provides
it. Swap the adapter and nothing in the model changes.

**When to reach for it.** Anything that leaves the process. Declaring it as a capability keeps
it out of your flows' logic and makes it substitutable in tests.

`plugin:java-source` lets you ship the implementation as your own Java, compiled into the
generated app with its dependencies declared alongside it.

**Trust boundary.** A `plugin:java-*` handler is admission-checked at generation and boot
against a shared bytecode denylist (B30) — refused if it references filesystem/network IO,
process/system control, reflection, threads, scripting or detached async work — and then runs
in a separate OS process on a restricted classpath with a runtime class denylist and
memory/CPU ceilings (B30). That bounds a hostile plugin; it does not fully contain one: on
Windows its network egress is not OS-blocked, and a plugin that busy-loops under the ceiling
is not caught, so review plugins you did not write.

## 10. Properties and scoped settings — configuration that is not a rebuild

**What it is.** A typed setting with a resolution order. Declare the scopes most-specific-first,
and a lookup walks them until it finds a value.

```json
"propertyScopes": [
  { "name": "user", "from": "$user.id" },
  { "name": "tenant" }
],
"properties": [
  { "name": "pageSize", "type": "int", "default": 25, "settableAt": ["tenant", "user"] }
]
```

The scope with no `from` is the root and must be declared last — enforced at compile time.

**When to reach for it.** Anything an operator should be able to change without regenerating
the app. Values live in the database and are served by `GET/PUT /api/properties`, with a
generated admin page at `/properties.html`.

## 11. Themes and the Display menu — how the generated app looks, and who chooses

**What it is.** The author picks the app's look; the end user may be allowed to pick their own.
Both are settings, not code: nothing here needs a rebuild of your model's logic. They live in
the app's `config.json`, under `defaults`:

```json
"defaults": {
  "ui.theme.name": "npdev-dark",
  "ui.theme.choices": "npdev-default,npdev-dark,high-contrast",
  "ui.a11y.menu": true
}
```

`ui.theme.name` is the app's default theme (a built-in, or your own `themes/<id>.json` beside
`model.json`). `ui.theme.choices` lists the themes an end user may switch to (`*` = every bundled
theme); empty means no picker. `ui.a11y.menu` (on by default; `false` hides the menu) offers Appearance
(Auto / Light / Dark), text size, motion, focus, spacing, link and colour-blind-safe status options in the
Display menu.

**What you get for free.** The business screens, the workbench and the sign-in, reset-password,
invitation, change-password and security pages all follow the same theme, and the choice is
remembered in the browser. Only the default theme and the listed choices are shipped in the app,
so a theme that is not listed cannot be selected.

**When to reach for it.** Branding an app, offering a dark or high-contrast option, or giving
users with low vision or motion sensitivity the controls they need. Every built-in theme is
checked for text contrast when the platform is built; a theme of your own is checked when you
generate, and a failing one stops the generation with the pair of colours that miss.

## Where to go next

- `docs/GETTING_STARTED.md` — validate, generate, run, change, regenerate.
- `docs/NPDEV_CONCEPTS_DEEP_DIVE.md` — the same pieces, in much more detail.
- `docs/SCHEMA_EVOLUTION.md` — the full data-lifecycle worked example.
- `docs/FLOWS.md` — the durable flow engine.
- `docs/MONITOR.md` — the Monitor and Scrap Manager.
- `npdev capabilities` and `npdev engines` — what this build actually supports, printed from
  the code so it cannot drift from it.
