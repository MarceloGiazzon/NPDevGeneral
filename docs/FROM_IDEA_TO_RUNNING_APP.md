# From idea to running app

What NPDev is, and the six stages every app passes through between a `model.json` and a running
Spring Boot application. For someone who *uses* NPDev; the same journey at class altitude, for
someone who works on NPDev itself, is [maintainers/INSIDE_NPDEV.md](maintainers/INSIDE_NPDEV.md).

## What NPDev is

NPDev is a model-driven application platform. Instead of writing a backend, you write a
specification: a `model.json` file that declares what your application is. It lists the things the
app stores (concepts), the rules those things must always obey (invariants), the actions it performs
(flows), who may do what (roles) and what people see (screens). NPDev checks that specification, then
deterministically compiles it into a complete Spring Boot application with a database schema, a REST
API, role-based access, durable background processes and a working web interface. The generated
application is an ordinary Gradle project that you own. You can open it, read it, commit it and deploy
it anywhere you deploy Spring Boot, and if you stopped using NPDev tomorrow it would keep running.

The specification sits between intent and code. It is small, strict and inspectable: a JSON Schema and
a semantic validator reject a malformed or inconsistent model before anything is generated, and they
report typed, machine-readable errors. A person can therefore write it, and so can an AI, with the
validator catching mistakes instead of a runtime crash three steps later. Generated code is disposable
and regenerated from the model, so change is cheap: add a field and the screens, the API and the
database schema follow, with data-preserving schema evolution and an explicit refusal for destructive
changes. When declarations are not enough you reach for an escape hatch such as a hand-made page or
custom code referenced from the model; these live beside the generated app and survive every
regeneration.

NPDev fits internal tools, back offices and line-of-business applications: anything with real
entities, real rules and real users, and a schema that will change many times before it settles. It
does not design your brand, and it does not split a system into microservices; one model is one
deployable app. It is pre-1.0 and deliberately unstable, so expect breaking changes between versions
(see [../BREAKING.md](../BREAKING.md)). The designed limits are listed in
[ACCEPTED_BOUNDARIES.md](ACCEPTED_BOUNDARIES.md).

## The six stages

Every NPDev app goes through the same six stages, whether you drive it from the `npdev` command line,
from the NPDev Manager window, or from the PowerShell scripts the reference apps use. Only the commands
differ. The `model.json` is the same on all three paths, and it is the only thing you need to keep:
everything else can be regenerated.

### 1. Authoring

You describe the application. The quickest start is `npdev init ../my-app`, which scaffolds a small,
runnable app folder outside the NPDev clone: a model, a config, a real local database, a README and a
git history. From there you edit `model.json` by hand, use the browser authoring page
(`/model-authoring.html`, built into every generated app), scaffold pieces with `npdev add`, or have an
AI write it through NPDev's MCP tools ([AUTHORING_WITH_AI.md](AUTHORING_WITH_AI.md)). A chat AI can also use
the [online checker](AUTHORING_WITH_AI.md#check-a-model-online-with-nothing-installed), with nothing installed. An AI draft can be
cleaned up with `npdev normalize desire-paths`, which rewrites the shapes AIs commonly guess into
canonical form. Before you change an existing field, `npdev inspect usage` tells you every place that
references it.

### 2. Parse

NPDev reads the model and splices in any files you split it across with `$ref`. It composes the packs
you included and checks the result strictly against the JSON Schema, where an unknown key is an error,
not a warning. It then runs the semantic validator, which asks whether the model means anything
coherent: references resolve, lifecycles and flows are well formed, roles exist, expressions are typed,
pack contracts hold. A problem is reported with the exact path of the offending element.

You can run this stage alone with `npdev validate model <model.json>`. The `--structural-only` flag
gives a fast schema-only check and says plainly that the semantic checks did not run. Validation does
**not** compile the model, so a model can pass it and still be refused in the next stage.

### 3. Compile

The validated model is resolved and compiled into one canonical, fully resolved description of the
app: the compiled model. Pack contributions are namespaced and rewritten to match, the built-in
identity and workspace tables are composed in, and the database plan is loaded for the engine you
chose. NPDev then makes its refusals, all before a single file is written. If the chosen database
engine cannot honour something the model asks for, generation stops. If the change would be destructive
for an existing database (dropping a field, narrowing a type), NPDev writes a migration plan and
demands an explicit acknowledgment ([SCHEMA_EVOLUTION.md](SCHEMA_EVOLUTION.md)). The same compiled
model, in a canonical JSON form, ships inside the generated app, so the running app reads exactly the
facts the generator used.

### 4. Codegen

The generator turns the compiled model into source: entities and DTOs, services, REST controllers with
an OpenAPI description, the seed data you declared, the screens and navigation, the login and account
pages, a model map and the authoring page. It then assembles the complete app folder: the generated
code, NPDev's runtime host (a Spring Boot template) and the pre-built runtime libraries, plus a small
`_ops` toolbox of scripts to build, start, stop and test the app. Generation is deterministic: the same
model produces the same files. Regeneration never touches what holds your state
(`data`, `logs`, `secrets`, `backups`, `.env` and `.env.app`), and your hand-made pages and referenced custom code are copied or
restored, not overwritten. The commands are `npdev generate`, or `npdev run app` to continue through to
a running app; in the AppGen folder workflow it is `scripts\appgen\Build-AppGenApp.ps1 -App <name>`.

### 5. Build

The generated folder is a normal Gradle project, and building it compiles a single runnable jar.
`npdev dev` and `npdev run app` do this for you; in the PowerShell workflow it is
`_ops\Build-FinalApp.ps1`. This stage depends on NPDev's own runtime libraries having been staged once
with `npdev setup`, which you repeat after the NPDev engine itself changes.

### 6. Run

The app boots, brings its database up to the model's shape (first boot creates the schema, later boots
evolve it) and reports healthy. On first start it writes `SUPER_USER_KEY.txt` into its own `secrets` folder, and
you sign in to `/control-panel.html` with that key. You now have list and edit screens, a REST API
(described at `/v3/api-docs`, which answers administrators only), authentication, and any flows you
declared, including durable ones that can wait on an event and survive a restart ([FLOWS.md](FLOWS.md)).

Then you loop: change `model.json` and `npdev dev` validates first, so a typo names its exact path and
leaves the running app alone. Many changes (a new flow, query, role grant, enum value, concept or
optional field) are applied to the running app with no restart. Removing, renaming or retyping a field,
or adding a required, unique or reference field to an existing concept, regenerates, rebuilds and
restarts, and `npdev dev` tells you which of the two happened and why ([FEATURES.md](FEATURES.md)).

## The commands, by stage

| Stage | Command |
|---|---|
| Authoring | `npdev init <dir>`, `npdev add ...`, `npdev inspect usage --model <m> --of <Concept.field>` |
| Parse | `npdev validate model <model.json>` (`--structural-only` for a schema-only check) |
| Compile + Codegen | `npdev generate ...` |
| Build + Run | `npdev run app`, or `npdev dev --model <model.json>` for the watch loop |
| Machine readiness | `npdev doctor`, and `npdev setup` once per clone |

`npdev --help` groups every command by when you need it; `npdev <command> --help` is always current.

## Where things live

NPDev keeps three layers apart. The platform repository holds the generator, the runtime and the CLI,
and you do not edit it to build an app. Your app definition (the model and its config) lives in a
folder of your own, outside the repository. Build output lives in a disposable `Build` directory next
to the clone, which you can move with `NPDEV_BUILD_ROOT`. Never edit a file under `Build`: the next
regeneration silently discards it ([BUILD_OUTPUT_LOCATION_POLICY.md](BUILD_OUTPUT_LOCATION_POLICY.md)).

## When a stage fails

Each stage fails in its own way, and the fix is almost always in that stage.

| Stage | What you see | What to do |
|---|---|---|
| Authoring | Nothing yet: mistakes surface in the next stage. | Before changing an existing field, `npdev inspect usage` lists every reference to it. |
| Parse | An error naming the exact path of the offending element: an unknown key, an unresolved reference, a missing role, an untyped expression. | `npdev validate model <model.json>` to iterate quickly. `npdev why <code>` explains a refusal you copied from the output. |
| Compile | A refusal before any file is written: the database engine cannot honour something the model asks for, or a destructive change needs acknowledgment. | `npdev capabilities` shows what each engine can do; [SCHEMA_EVOLUTION.md](SCHEMA_EVOLUTION.md) explains the acknowledgment. |
| Codegen | A surprising generated file. Generation is deterministic, so the cause is the model or a stale generator. | Re-read the model; if you changed NPDev's own generator code, restage it before regenerating. |
| Build | A stale library or a mismatched constructor. | Run `npdev setup` again: the runtime libraries were not restaged after the engine changed. |
| Run | The app exits during boot, or a health check says the connection was refused. | Read the boot log first: "Process exited before health check passed" is the real crash, and the refused connection is only its echo. `npdev doctor` checks the machine. |

## Words you will meet

- **Model.** The `model.json` you write. Concepts, flows, roles, screens, packs.
- **Pack.** A versioned library of concepts, flows and screens that you install instead of writing
  ([PACK_DESIGN.md](PACK_DESIGN.md)).
- **Compiled model.** The fully resolved form of your model, as a canonical JSON file. The generator
  reads it, and so does the running app.
- **FinalApp.** The generated, runnable Spring Boot application.
- **RuntimeHost.** NPDev's Spring Boot template: the part of every FinalApp that handles login, the
  control panel, metadata and the generic routes. It is copied into each app, so the app is self-contained.
- **AppGen.** The folder workflow the reference apps use: definitions under `Definitions/AppGen/apps`, built with
  PowerShell scripts instead of the `npdev` CLI.
- **Build root.** The disposable directory where generated apps and other build output go.
- **Super User key.** The key the app writes to `SUPER_USER_KEY.txt` in its `secrets` folder on first start; it signs you in to
  `/control-panel.html`.

Next: [GETTING_STARTED.md](GETTING_STARTED.md) to do it, [YOUR_FIRST_APP.md](YOUR_FIRST_APP.md) to
build something of your own, [NPDEV_CONCEPTS_DEEP_DIVE.md](NPDEV_CONCEPTS_DEEP_DIVE.md) for the nouns.
