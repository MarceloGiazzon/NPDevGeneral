# NPDev

[![NPDev CI Validation](https://github.com/MarceloGiazzon/NPDevGeneral/actions/workflows/npdev-ci-validation.yml/badge.svg?branch=main)](https://github.com/MarceloGiazzon/NPDevGeneral/actions/workflows/npdev-ci-validation.yml?query=branch%3Amain)

**The layer between the prompt and the code.**

AI made *creating* software effortless. It did not make *owning* it effortless — and that is where
projects now die: business rules drift, nobody can say what the system guarantees, and every change
means asking the AI again and hoping.

NPDev puts an inspectable specification between human intent and running code. You declare what
your application **is** — its concepts, its invariants, its capabilities, its events, its
orchestration. NPDev deterministically compiles that into a hardened Java/Spring Boot system —
database, REST API, admin screens, role-based access, durable background processes — as source you
own outright, operable from a GUI without ever opening a terminal.

**An AI can write the specification. An AI cannot quietly mutate the rules you declared in it.**

---

## The problem this exists to solve

An AI can build you an invoicing app from one sentence. It works. Then:

- You cannot inspect what it guarantees.
- You cannot reason about whether it is still correct.
- You cannot evolve it safely.
- Every change goes back through a prompt, and the answers stop being consistent.

Creation was easy; understanding is absent; evolution becomes impossible. Eventually the system is
rewritten, or handed to specialists who cannot reason about where it came from. The promise of
simplicity collapses exactly when the system starts to matter.

**The problem is not the AI. It is that nothing sits between intent and implementation.**

NPDev is that missing layer — model-driven development and domain-driven design, re-engineered for
an age where the model is machine-authored and the code is disposable.

---

## Don't encode accidents. Declare invariants.

| | |
|---|---|
| **Accidents** | which framework, which table layout, which endpoint shape, which widget |
| **Invariants** | *there cannot be two users with the same document number* |

AI can regenerate accidents infinitely and should. **AI must never invent an invariant.** Humans own
those. NPDev's design follows from that split: the specification holds the truths, the generator
owns everything downstream of them, and regeneration is cheap precisely because nothing you care
about lives in the generated code.

---

## The five things the layer has to contain

Not a manifesto — these are keys in the model file, checked by a JSON Schema and a semantic
validator before anything is generated.

| The idea | In your model | What it buys you |
|---|---|---|
| **Concepts are open boxes** | `concepts[]`, each with fields, rules, a `truthLevel` | Nothing is a black box. Look once and see a concept; look deeper and see its fields, its validations, its generated code |
| **Invariants are declared, not encoded** | `concepts[].invariants[]` (`unique`, `expression`), `concepts[].composition.invariants[]` | Business truth enforced server-side where it cannot be bypassed — and where a regeneration cannot quietly drop it |
| **Capabilities are contracts** | `capabilities[]` (with `adapter`) | A named promise: inputs, guarantees, outcomes. The implementation is swappable; the contract is not |
| **Events are semantic facts** | `events[]` | `InvoiceCompleted`, not `invoiceService.complete()`. Causality is visible instead of buried in a call stack |
| **Orchestration is declarative** | `flows[]` (with a `trigger`) | *When `InvoiceCompleted`, require payment, then emit the fiscal document, then notify.* No glue code, full traceability, safe to regenerate |

Every box carries a **truth level** — `T0` idea, `T1` declared, `T2` generated, `T3` runs locally,
`T4` tested, `T5` evidence-backed, `T6` release-approved. Strictness rises only when you claim
stronger truth. **Release gates block false release claims; they never block imagination.**
Doctrine: [`docs/architecture/NPDEV_BOX_OBJECT_TRUTH_VISION.md`](docs/architecture/NPDEV_BOX_OBJECT_TRUTH_VISION.md).

---

## Prefer not to use a terminal?

**NPDev Manager** installs everything for you — Java included — and runs your app from a window.
[Download it](https://github.com/MarceloGiazzon/NPDevGeneral/releases/latest) (Windows: the
`NPDev.Manager_*_x64-setup.exe` asset; Linux: the `.AppImage`), double-click, and you never touch a
command line. Full manual, Linux instructions, and
troubleshooting → [`docs/MANAGER.md`](docs/MANAGER.md)

---

## Use it from Claude Code

From a clone of this repository, inside Claude Code:

    /plugin marketplace add <path to your NPDev clone>
    /plugin install npdev@npdev

Then say what you need, for example "build me an app for a vet clinic". The plugin brings the
authoring skill, the MCP tools and a check of `model.json` after each edit. On Linux and macOS set the
Python option to `python3` with `/plugin configure npdev@npdev`.

---

## See it run

**Requires Java 17+ and Python 3** — Docker is optional, only needed for the Docker run path.
`./npdev doctor` checks all of it and tells you exactly what is missing. (It runs from the clone —
there is nothing to install on your PATH first.)

```sh
./npdev doctor                       # is this machine ready? (Java 17+, Python, disk)
./npdev setup                        # one-time: build NPDev's own jars locally
./npdev init ../my-app               # a small, runnable app, OUTSIDE the clone
./npdev dev --model ../my-app/model.json    # build it, run it, and watch it
```

**On Windows:** type `.\npdev.bat` in place of `./npdev` — same arguments throughout (PowerShell runs a
program from the current folder only with `.\` in front).

**→ open http://localhost:8080**

The first time the app is up, `npdev dev` prints the exact address to open, with the API key in the
address fragment (`Open http://localhost:8080/#npdev-key=…`: that one address signs the business
screen in), and one real API route of your app (for example `GET /api/concepts/customers`; the REST
API takes the key in the `X-Api-Key` header). If the model has warnings — for instance no `roles`,
so every signed-in user can read and write — they are printed once, at startup, not on every save.

Your app lives **outside** the clone (`../my-app`), and `npdev init` refuses to scaffold inside it —
an app buried in NPDev's own git history is one nobody else could clone, and one this repo would try
to track. Every command above runs from the clone, so nothing depends on what you named the folder.

To sign in by hand, use the API key saved in `../my-app-app/secrets/api-key.env` (the text between
`NPDEV_AUTH_API_KEYS=` and the next `=`). `my-app-app` is the generated app, a sibling of the model
folder. `SUPER_USER_KEY.txt`, written into its `secrets` folder on the first start, is a different key: it
signs in only to `/control-panel.html`. An app made from a `starter-*` sample has accounts instead of an
API key: sign in as `admin` with the password in `FIRST_ADMIN.txt`, in the same `secrets` folder.

**Four commands.** You now have list and edit screens, a REST API behind them, a database, and
authentication.

Leave `npdev dev` running. Change `model.json`, save, and watch:

```
14:09:02  changed: model.json
14:09:02  validate ......................................... ok
14:09:47  ready in 45.2s   http://localhost:8080
```

Many changes never restart the app at all. A new flow, query, role grant, enum value, concept,
or optional field is applied to the **running** app (`change applied live (model-reload)`).
The app is regenerated, rebuilt and restarted only when it has to be: a field removed, renamed
or retyped, or a required, unique or reference field added to an existing concept. `npdev dev`
prints which of the two happened, and why.

On Windows the app stops for a rebuild, because Windows will not replace a jar that a running
process holds. So there is a short gap with no app while it rebuilds. On Linux and macOS the
old app keeps serving until the new one is ready.

The screens, the API and the database column are all there. **Get it wrong and it says so without
taking your app down** — validation runs before anything is touched. So does the check for a
removal or a rename you have not declared: with a file-backed database (what `npdev init` sets
up) `npdev dev` stops before anything is generated or built, prints the `renamedFrom` line to add
and the `npdev migrate rename` command, and your app keeps serving the previous model. The one
time the app can be down is once a rebuild has started (on Windows it starts by stopping the
app). If the new build then fails to boot, `npdev dev` shows the refusal from the app's own boot
log, keeps that log in `.npdev-dev/app.failed-boot.log`, and restarts the previous build from the
copy it made aside before the rebuild (`.npdev-dev/previous/`), so the app serves again on the
previous model — that edit is not live. When it cannot — the failed boot had already committed
schema steps on the database, the copy could not be made, or the previous build does not start
either — it says **the app is DOWN** and why.

---

## What you can build

This is the part worth reading. **Every row below is a declaration in your model file — not code
you write.**

### Data

| You write | You get |
|---|---|
| a concept with fields | table, REST API, list/create/edit screens, validation |
| **14 field types** — text, uuid, numbers (int, integer, long, decimal), boolean, dates, enums, references, files, arrays, objects | the right column type, the right input widget, the right validation |
| a `domainType` | format, validation, widget and label defined **once**, reused everywhere |
| `{"type":"unique","fields":["isbn"]}` | a real DB constraint, server validation, and a clear error |
| an `expression` invariant | business rules enforced where they cannot be bypassed |
| a `reference` field | foreign key, joins, cascade rules, and a searchable picker in the UI |
| `specializes` on a concept | inheritance — shared fields declared once |
| `derivedExpression` | computed values evaluated server-side, so every client agrees |
| `indexes` | the indexes your queries need, created and tracked |
| a `lifecycle` | a state machine on a status field: declared states and transitions, and a move the model does not allow is refused |
| `softDelete` / `temporal` | rows that are never physically deleted (and can be restored), and effective-dated rows such as price lists and tax rates |
| `sequences` + `nextNumber('…')` | document numbers such as `INV-2026-0001`, allocated atomically |
| `rollups` | a stored count, sum, minimum, maximum or average on a parent (`likeCount`, `highestSlotRow`) kept equal to its children on every save |
| `collaboration` | a comment thread with `@mentions`, and optional file attachments, on every record |

### Behaviour

| You write | You get |
|---|---|
| a `flow` with steps | **19 step types**: invariant check, capability call, generated action, emit event, schedule event, return, branch, await event, create, update, map, for-each, call procedure, set, read, list, run query, delete, call flow |
| any flow | **durable execution: it survives a process restart and resumes where it stopped** |
| `awaitEvent` | a process that pauses for an approval or a webhook — for days, across deploys |
| `awaitEvent` + `task` | a **human task** in the assignee's inbox, with a form and named outcomes, that resumes the flow when it is completed |
| `onFailure` on a step | saga-style compensation: completed steps are undone in reverse order if a later step fails |
| `forEach`, including parallel | isolated iterations that each resume correctly after a crash |
| `scheduleEvent` / `schedule` | delayed and recurring work, with no separate scheduler |
| a flow `trigger` (`event`, `schedule` or `webhook`) | when *this* event happens, run *that* flow |
| a `capability` + `binding` | name an operation, swap its implementation without touching the model |
| an operation `policy` | retries, timeouts, circuit breaker, bulkhead and idempotency keys, declared per operation |
| a capability's `inbound` | an inbound `POST /api/hooks/{path}`, HMAC-verified, that wakes a waiting flow or starts a new one |
| a capability bound to `http-connector` | calls to an outside REST API with no client code; the base URL can be a property overridden per tenant |

### Screens

| You write | You get |
|---|---|
| nothing | a generated UI for every concept from day one: list, search, create, edit, CSV/XLSX export, CSV import with review |
| a `custom` screen's `panel` | a real screen with a route, several data sources, layout, and actions |
| a panel with `layout: dashboard` or `console` | tiles, charts (bar/line/donut), tables, an action bar and a run history, declared as `widgets[]` |
| `visibility` / `enabledWhen` | conditional display driven by rules, not JavaScript |
| an `action` | a button that runs a flow — including ones that stream a generated file back |
| an `aggregate` | a **master-detail-detail workbench**, saved in one transaction, with commit hooks |
| a `screens[]` entry of kind `document` | printable output: one-record documents, and list reports with grouping and totals as PDF and CSV |
| a `guidePage` | in-app guidance attached to the screen it explains |
| an `admin` experience (`admin.navigation`, `admin.strings`), a theme | your own navigation and start page, your own wording in any language, and your own colours (`themes/<id>.json`) |
| a `web/*.html` page beside the model | **a screen you design yourself**, inside the app's shell or **public, with no sign-in**, talking to the same API (see the escape hatches below) |

### Access

| You write | You get |
|---|---|
| `roles` + `grants` | roles and what they may do |
| `permissionRequirements` on queries and panel actions; `visibility` on panels | the permissions a caller needs, declared next to the thing they protect |
| row-level rules | control over *which rows* each user sees |
| `access.public` on a concept | the fields anonymous visitors may read, served at `/api/public/**` |
| `sensitive` on a field | the value is masked in traces, event payloads, execution records, audit-trail diffs and AI review packs (CSV export does not mask it) |
| — | JWT or API-key auth, a super-user key issued on first boot, and a built-in ControlPanel for users, roles and schedules |
| the `identity` pack | self-service sign-up, password reset, invitations, change password, two-factor (TOTP) and session revocation |
| — | optional Google, GitHub or any OpenID Connect sign-in (configured by environment or keyring, no model change), on top of username and password |

### Queries and reporting

| You write | You get |
|---|---|
| a named `query` | parameterised, permission-checked queries — no SQL built by hand in a controller |
| `groupBy` + `aggregates` + `having` | roll-ups (`count`, `sum`, `avg`, `min`, `max`) **joined across concepts** — dashboards without a reporting layer |
| `lookups` + `computed` on a grouped query | a second concept's per-key total in each row, and arithmetic over the columns |
| *(nothing)* | an audit trail: every create/update/delete/restore is logged automatically, with a field diff, whether or not you ask |

### Changing it later

| You write | You get |
|---|---|
| **save the file** | `npdev dev` validates, then applies the change to the running app, or regenerates, rebuilds and restarts when a live apply is not possible — automatically |
| a new field | the schema evolves against the live database — it is not dropped and recreated |
| `renamedFrom` | the column and its contents move together |
| `conversions` | reshape existing data as part of the change: copy, split, lookup, merge, convert, coalesce, case |
| a typo, or a rename you forgot to declare | an error naming the exact path (or the `renamedFrom` line to add), **and your app still running on the last good model** |
| — | destructive changes refused unless you acknowledge them explicitly |
| — | snapshots around risky migrations, and a real lock so two instances cannot migrate at once |

### Growing it

| You write | You get |
|---|---|
| `{"$ref": "file.json"}` entries | split a large model across files |
| `packs` | reusable model modules shared between applications — built in: identity, workspace, approvals, contacts, helpdesk, inventory, leave, notification, products, purchasing, sales, tracing |
| `modules` + `imports` | bounded contexts, so one team's `Order` is not another's |
| `propertyScopes` + `properties` | typed settings that cascade: the model's `default`, then per tenant, then per user, in the order you declare |
| `agentAccess` | an AI assistant (MCP, Telegram, WhatsApp) that acts through the app's own API as the signed-in user, under that user's permissions |
| — | multi-tenancy, H2 for development and PostgreSQL, MySQL or SQL Server for production |

**Full reference: `docs/FEATURES.md`.**

---

## The escape hatch, and why it does not drift

Every standard needs an escape hatch, or people route around the standard entirely. Reality will
always produce a requirement the declared step vocabulary does not cover.

**So NPDev never asks you to edit generated code.** Your code is referenced *from* the model and
lives *beside* the generated app, hash-pinned, so a regeneration cannot overwrite it and a modified
copy cannot silently run:

| Escape hatch | How it survives a regeneration |
|---|---|
| a hand-made page, `web/*.html` beside the model | **any screen you can build in HTML/JS** (a drawing board, a map, a storefront, a public gallery). It is copied into the app on every generate, wrapped by the shell (navigation, sign-in, roles) or marked public, listed in the menu from `pages.json`, and calls the app through `NPDevShell.api` with the same token and errors as the generated UI. How-to: [`docs/reference/HAND_MADE_PAGES.md`](docs/reference/HAND_MADE_PAGES.md) |
| a panel `slot`, a custom region, a custom widget | your own component above, below or **instead of** a generated panel body, inside a generated workbench (`render: "component"`), or for one field (`ui.widget: "custom"`) |
| `metadata.untrustedExtensionEntrypoint` on a flow | your own Java class (the flow keeps a placeholder step), pinned by hash in the app's `untrusted-extension-manifest.json`, admitted through the same bytecode/AST safety gate as a mounted plugin |
| `metadata.untrustedExtensionEntrypoint` on a panel | your own HTML/JS asset, hash-pinned into the app — for bringing an existing page with you |
| a `capability` with a swapped `binding`, or a `plugin:*` capability entry | the contract stays in the model; the implementation is yours and is resolved at runtime |
| the generated REST API (with an OpenAPI description) | a separate frontend, mobile app or other service is just another client — outside the blast radius of a regeneration entirely |

Regeneration deliberately spares what is yours inside a built app — `data`, `logs`, `secrets`, `backups`,
`.env` and `.env.app` — so a rebuild never costs you your database, its dumps, your history, or your keys.

**"Untrusted" names the safety posture the platform applies, not a judgement on the author.** Where
each hatch sits relative to the declarative paths — and when *not* to reach for one — is
[`docs/NPDEV_FEATURE_GUIDE.md`](docs/NPDEV_FEATURE_GUIDE.md).

### Custom code is a fork signal

One exception is an exception. Five exceptions piling up inside one concept mean the concept was
wrong: `Invoice` was never one thing — it was `MedicalInvoice` and `RentalInvoice` all along.

`specializes` says exactly that in the model: this concept is a specialization of that one. When the
parent comes from a pack, the parent version is **pinned** to the pack version you last generated
against, and generation refuses once the pack has moved — unless you set `specializesFloat` to opt
that concept into tracking the pack's current version. **Inheritance drift becomes a decision you
make, not something that happens to you.**

---

## What you actually get

```
Java 17 · Spring Boot · Gradle · H2 (dev) / PostgreSQL, MySQL or SQL Server (production)
REST API + OpenAPI · generated UI · JWT, API-key or OIDC sign-in · Docker Compose + Caddy TLS recipe included
```

**A normal Gradle project.** Open it in your IDE, read it, commit it, deploy it anywhere you deploy
Spring Boot. **If you stopped using NPDev tomorrow, your application would keep working.**

### Enterprise infrastructure without a platform team

The JVM is the point, not the price of admission. Someone building their first real system is
usually pushed onto fragile serverless wiring or a low-code vendor's lock-in, and both buckle under
real load, real data, and real audit questions. NPDev hands that same person a multi-threaded,
transactional, battle-tested backend — the stack banks run on — with connection pooling,
migrations, durable execution and role enforcement already wired.

The trade-off is explicit, and it is a good one: **a small VPS running a JVM container is a rounding
error next to hiring someone to configure Kubernetes, connection pools and backup pipelines.** NPDev
absorbs the architectural complexity; you keep full ownership of the stack, and you can walk away
from NPDev without losing it.

---

## Changing your mind is the normal case

Add a field to your model, regenerate, and the app follows — the screens, the API, and the database
schema. Rename something and say so with `renamedFrom`, and it is understood as a rename.

Most business applications are wrong three times before they are right. **NPDev is built for the
third version, not the first.**

---

## Who this is for

**A good fit for** internal tools, admin systems, operations back-offices, line-of-business
apps — anything with real entities, real rules, real users, and a schema that will change a dozen
times before it settles.

**Also a good fit if you want an AI to write it.** The model is JSON with a strict schema and a
validator that returns typed, machine-readable errors, so an agent can author, check its own work,
and correct itself — and every rule it must not touch is declared somewhere a human can review it.
See `docs/AUTHORING_WITH_AI.md`.

**And a good fit for the senior developer who is nobody's idea of a beginner.** The declarative
layer is not there because you cannot write the code; it is there so you do not write it for the
fifth time — and so that when you do reach for code, the reach is surgical and it survives the next
regeneration.

**And it is not limited to back offices.** An app can have public pages that need no sign-in,
self-service sign-up, Google, GitHub or OpenID Connect sign-in, screens you design yourself, its
own theme and wording, and `npdev host` to put it on the internet. So it can serve customers as
well as staff.

**What NPDev does not do *for* you:**
- **It does not design your brand.** The generated screens are functional, themable and
  consistent, but they are not a designed product surface. A polished customer-facing screen is
  one you write as a hand-made page, and it survives every regeneration (see the escape hatches
  above).
- **It does not split your system into microservices.** One model is one deployable app. Several
  services are several apps, connected by their REST APIs, HTTP connectors, webhooks and shared
  packs.
- **It does not offer frozen APIs yet.** It is pre-1.0 (see below).

---

## Honest limitations

- **A designed screen is one you write.** The generated UI, declared panels, dashboards and
  workbenches are functional, not branded. A bespoke screen is a hand-made `web/*.html` page,
  inside the app's shell or public, and regeneration keeps it.
- **Public pages are read-only.** A page open to anonymous visitors reads only what
  `access.public` declares, under `/api/public/**`. Anything that writes needs a signed-in user,
  and self-service sign-up provides one.
- **One model is one deployable app.** Bounded contexts exist inside a model; this is not a
  microservice generator.
- **Some model changes still restart the app.** A new flow, query, role grant, concept or optional
  field goes live with no restart. Removing, renaming or retyping a field, or adding a required,
  unique or reference field, means a rebuild and restart. `npdev dev` does that automatically and
  says which one happened.
- **Pre-1.0 and deliberately unstable.** See below.

The current, complete list of designed limits is `docs/ACCEPTED_BOUNDARIES.md` — kept accurate on
purpose, because a stale limitations page costs more trust than a short feature list.

---

## The CLI

```sh
./npdev doctor                    # check this machine
./npdev setup                     # build NPDev's jars locally (once per clone)
./npdev init <name>               # scaffold a new model, with git history
./npdev dev                       # watch the model; apply live, or rebuild + restart, on save
./npdev run app                   # generate, build, boot, health-check (one shot)
./npdev validate model <path>     # full structural + semantic check, no generation (or just `./npdev validate <path>`)
./npdev generate app --model <m> --config <c> --output <dir>
./npdev mcp install               # connect an AI tool to NPDev
./npdev why B13                   # explain an accepted design limit (id or the code you just hit)
./npdev db verify --app <dir>     # does the live database match the model? No app boot required.
```

`npdev --help` describes every command. **Windows:** `.\npdev.bat`, same arguments. Beyond the
ones above, it groups commands by when you need them:

- **Test it:** `test` runs model-derived, REST and browser checks against one booted app.
  `acceptance` and `seed` are here too.
- **Start from what you have:** `import db` drafts a model from an existing JDBC database.
  `add` scaffolds one concept, panel or flow.
- **Put it in front of real users:** `host` (`plan`, `check`, `share` through a tunnel,
  `deploy` to your own server), `package` and `upgrade` for a runnable bundle, and `service`
  for OS-level supervision. See [`docs/HOSTING.md`](docs/HOSTING.md).
- **Its database:** `db` (`verify`, `export`, `import`, `restore`, `promote`, …), `engines`,
  `capabilities`.
- **AI:** `ai` (bring your own provider), `providers`, `mcp`, `review`, `loop`.

For AI-authored models, `./npdev normalize desire-paths <model.json>` rewrites the shapes AI
authors commonly guess into canonical form before validation, reporting every change. AIs author
canonical `model.json` only; `./npdev normalize ai-model <path>` just converts a legacy, deprecated
`ai-model.v1` draft.

---

## Stability policy (pre-1.0)

NPDev is pre-1.0 and **deliberately unstable**. The model DSL, generated code layout, and internal
APIs will change without deprecation cycles.

**This is a design position, not an apology.** NPDev models are meant to be machine-authored — an
agent writes them from your specification. **A breaking DSL change costs one regeneration, not a
migration project.** We would rather fix a design mistake than carry it for a decade.

Every breaking change gets a one-line entry in `BREAKING.md` with the reason it was worth breaking.
While NPDev has no outside users, changes ship without an `npdev migrate` codemod; codemods return
with the first users.

**If you need frozen APIs today, NPDev is not ready for you.** We freeze at 1.0, and not one release
before.

---

## Where to go next

| If you want to… | Go to |
|---|---|
| **build your own app** | `docs/YOUR_FIRST_APP.md` — about 15 minutes |
| **have an AI write the model** | `docs/AUTHORING_WITH_AI.md` |
| **check a model with nothing installed** | <https://npdev-validator.npdev-app.workers.dev>, or give its `/mcp` address to a chat AI ([how](docs/AUTHORING_WITH_AI.md#check-a-model-online-with-nothing-installed)) |
| **see everything it can do** | `docs/FEATURES.md` |
| understand the concepts | `docs/NPDEV_CONCEPTS_DEEP_DIVE.md` |
| deploy properly (Postgres, Docker, env vars) | `docs/DEPLOYMENT.md` |
| use MySQL or SQL Server | `docs/reference/USING_MYSQL_AND_SQL_SERVER.md` — supported, with caveats the page calls out |
| know how schema changes work | `docs/DATABASES_AND_MIGRATIONS.md` |
| know what NPDev **won't** do | `docs/ACCEPTED_BOUNDARIES.md` |
| fix a broken setup | `npdev doctor`, then `docs/GETTING_STARTED.md` |
| see where the platform is heading | `docs/architecture/NPDEV_BOX_OBJECT_TRUTH_VISION.md` |
| browse everything else | [`docs/README.md`](docs/README.md) — the full documentation index |

---

## License and status

Apache-2.0 (see `LICENSE`). Pre-1.0; the git tag (e.g. `beta1.4`) is the authoritative release
version. Two other numbers exist and mean something narrower: `npdev --version` reports the
portable CLI wrapper's own version, and the Gradle module version pinned in each module's
`build.gradle` (e.g. `NPDevContract/dsl/build.gradle`) is an internal JAR-artifact version, not the
platform's. Separately, a model may declare `"dslVersion": "3.0.0"` (optional; omitted means 3.0.0) — that is the *model JSON
format* version, unrelated to any of the above. It went from `1.0.0` to `3.0.0` in November 2026, and
`1.0.0` is refused since then (`BREAKING.md`).

The latest tag as of this writing is `beta1.24` (published 2026-12-30); `main` moves continuously between
tags, so a tag is a point-in-time cut, not a live mirror of `HEAD` — check
`git tag --sort=-creatordate` for the current one rather than trusting a number written into this
file. (`beta1.5` and `beta1.6` each accumulated drift against `main` before being superseded; the
practice since is to cut the next tag fresh at `main` rather than try to move a published one.)

**`main` is the only branch.** All work is committed directly to `main`. No feature, topic or
release branch exists, locally or on `origin`. A stray branch, for example one opened by
Dependabot, is folded into `main` or deleted when it is found. See `docs/RELEASE_PROCESS.md`'s
"Merge cadence" section for why a drifting second working branch was a real, recurring problem
(150 and then 71 commits of drift), and why having one branch removes that failure mode by
construction.
