# Your first NPDev app (LNCH-22 golden path)

This walks through the whole loop — read a model, validate it, run it as an app, check it, change it —
with the `simple-contact-intake` model this repo already ships and gate-tests
(`NPDevSamples/simple-contact-intake`). Per `docs/adr/ADR-0006-authoring-path.md`, the primary way to
author a model is conversationally, through an AI agent using the NPDev MCP tools — this page shows
what such a model looks like and the commands you (or the AI on your behalf) run to turn it into a real
app, so it doubles as a reference for reading what an AI produced.

**Why this doubles as a CI gate, not just a doc that can rot:** the model shown below is not a
tutorial-only fixture — it is `NPDevSamples/simple-contact-intake/Input/model.json`, the file
`scripts/quality/run-runtimehost-gate.ps1` regenerates, builds, and tests by default every time
that gate runs.

## Before you start

You need **Java 17+**, **Python 3** and **Git**. This page needs neither PowerShell 7 nor Docker.

```sh
git clone <this repository's URL> NPDevGeneral
cd NPDevGeneral
./npdev doctor       # says what is missing; before `setup` it reports the jars, which is expected
./npdev setup        # once per clone: builds NPDev's own jars (about 10 minutes the first time)
python scripts/docs/generate_dsl_reference.py     # writes the DSL reference (`python3` on Linux/macOS)
```

Run every command on this page from the clone's folder. **On Windows** type `.\npdev.bat` wherever it
says `./npdev` (PowerShell does not run a program from the current folder without `.\`).

NPDev writes build output into a `Build` folder **next to** your clone, never inside it. That includes
the DSL reference, which is generated and not committed: `../Build/docs/DSL_REFERENCE.md`.

## What you're building

A contact-intake form: one concept (`ContactMessage`), one flow (`SubmitContactMessage`) that
validates the input, saves it, sends a notification, and emits an event — the smallest complete
slice through NPDev's concept/capability/flow/event model.

## 1. The model

The sample's file, with lines joined to make it shorter:

```json
{
  "$schema": "../../../NPDevContract/schemas/model.schema.json",
  "namespace": "trial.contactintake",
  "dslVersion": "3.0.0",
  "version": "1.0",
  "concepts": [
    {
      "name": "ContactMessage",
      "ui": { "label": "Contact message" },
      "fields": [
        { "name": "id", "type": "uuid", "id": true, "required": true },
        { "name": "name", "type": "string", "required": true, "ui": { "label": "Name" } },
        { "name": "email", "type": "string", "required": true, "ui": { "label": "Email" } },
        { "name": "message", "type": "string", "required": true, "ui": { "label": "Message" } },
        { "name": "status", "type": "string", "required": true, "ui": { "label": "Status" } }
      ],
      "invariants": [
        { "name": "NameRequired", "expr": "name != null && name != ''" },
        { "name": "EmailRequired", "expr": "email != null && email != ''" },
        { "name": "MessageRequired", "expr": "message != null && message != ''" }
      ]
    }
  ],
  "events": [
    { "name": "ContactMessageReceived", "payload": [
      { "name": "id", "type": "uuid" }, { "name": "email", "type": "string" }, { "name": "status", "type": "string" }
    ]}
  ],
  "flows": [
    {
      "name": "SubmitContactMessage",
      "input": { "concept": "ContactMessage", "mode": "create" },
      "steps": [
        { "name": "validate-contact-message", "type": "invariantCheck", "scope": "ContactMessage",
          "invariants": ["NameRequired", "EmailRequired", "MessageRequired"] },
        { "name": "save-message", "type": "createConcept", "scope": "ContactMessage", "input": "$input",
          "output": "$saved" },
        { "name": "send-notification", "type": "notify", "to": "$saved.email", "message": "$saved.message" },
        { "name": "emit-contact-event", "type": "emitEvent", "event": "ContactMessageReceived", "from": "$saved" },
        { "name": "return-message", "type": "return", "value": "$saved" }
      ]
    }
  ]
}
```

Read it top to bottom: a **concept** is a data shape with fields and invariants (business rules that
must hold). An **event** is a named fact other flows can react to. A **flow** is an explicit sequence
of steps: validate, save, notify, emit, return. A **capability** is a named, swappable side effect;
`notify` uses the notification capability, which NPDev adds for you with an adapter that only writes to
the log, so this model declares none. To send real e-mail, declare a capability with an `adapter` — see
`docs/reference/EMAIL_NOTIFICATIONS.md`.

Because the flow's `input` is the creation of a `ContactMessage`, it is what runs whenever one is created:
from the generated screen, from `POST /api/contact_messages`, or called by name
(`POST /api/flows/SubmitContactMessage/execute`). You write none of those.

If you're prompting an AI to build something like this rather than hand-writing JSON: describe the
concept and what should happen on submit in plain language; the AI should reach for
`npdev_search_examples` (finds a precedent model shape close to what you're asking for) and
`npdev_check_support` (tells it honestly what this platform can and cannot yet build, before it
generates something that will fail) via the NPDev MCP server (`./npdev mcp install` connects it), then
iterate with `npdev validate model` until it's clean.

## 2. Make your own copy and validate it

```sh
./npdev init ../contact-app --from simple-contact-intake
./npdev validate model ../contact-app/model.json
```

`init` creates `../contact-app`, outside the clone: the sample's model (with a `namespace` of its own),
its configuration, and a database kept in files, so your rows survive a restart.

A clean model prints no errors (this one gets one warning: it declares no roles, so every signed-in user
can read and write). To see a refusal, misspell one invariant name in the flow's
`invariantCheck` step: the report carries a stable `code`, a `message` and, where available, a
suggested fix — not a Java stack trace. Put the name back before going on.

## 3. Generate, build and run

```sh
./npdev dev --model ../contact-app/model.json
```

This generates the app into `../contact-app-app`, builds it (a few minutes the first time), starts it
and keeps watching your model. When it is ready it prints `Open http://localhost:8080/#npdev-key=…` —
open that address to use the screens. Leave it running and use a second terminal for the next step;
`Ctrl+C` stops the app. If port 8080 is taken, add `--port 8090` and use that port below.

## 4. Verify it's real

The API key is made on the first start and saved in `../contact-app-app/secrets/api-key.env`, on the
line `NPDEV_AUTH_API_KEYS=<key>=<user>:<role>`; the key is the part between the two `=`. It is also the
end of the `Open` address.

Linux, macOS or Git Bash:

```sh
KEY=$(grep '^NPDEV_AUTH_API_KEYS=' ../contact-app-app/secrets/api-key.env | cut -d= -f2)
curl -i -X POST http://localhost:8080/api/contact_messages \
  -H "Content-Type: application/json" -H "X-Api-Key: $KEY" \
  -d '{"name":"Ada","email":"ada@example.test","message":"Hello","status":"New"}'
```

Windows PowerShell (do not paste the lines above: there `curl` is a different command, and quoted JSON
on the command line arrives broken, so the body goes in a file):

```powershell
$key = (Get-Content ..\contact-app-app\secrets\api-key.env | Where-Object { $_ -like 'NPDEV_AUTH_API_KEYS=*' }).Split('=')[1]
Set-Content -Encoding Ascii ..\contact-app\body.json '{"name":"Ada","email":"ada@example.test","message":"Hello","status":"New"}'
curl.exe -i -X POST http://localhost:8080/api/contact_messages -H "Content-Type: application/json" -H "X-Api-Key: $key" --data "@..\contact-app\body.json"
```

You get `201` and the saved record, with a generated `id` and the platform's own fields (`version`,
`tenantId`). Reload the `Contact message` screen and the row is there.

Now send the same request with `"name":""`. You get `422` with the `NameRequired` invariant's code and
message, not a stack trace — the same invariant declared in the model above, enforced where the flow
says to enforce it.

## 5. Change your model later

With `npdev dev` still running, add one field to `../contact-app/model.json`, after `status`:

```json
{ "name": "phone", "type": "string", "ui": { "label": "Phone" } }
```

Save. `npdev dev` says whether it applied the change to the running app or rebuilt it, and the row you
posted is still there. When it applied the change live, `POST /api/contact_messages` starts to accept
`phone` only after the next start of `npdev dev` (until then it ignores it).

Adding an optional field is automatic. Renaming a field or a concept needs one line (`renamedFrom`) so
the platform applies it in place instead of treating it as an unrelated drop+add. Anything genuinely
destructive — dropping a field, tightening a type — is never applied silently: you get an itemized plan
and a token to acknowledge before it touches anything. `docs/SCHEMA_EVOLUTION.md` covers the full mental
model, the exact `renamedFrom` syntax, and a worked example of a 3-change upgrade.

## Where to go from here

- `docs/YOUR_FIRST_APP.md` — an app of your own, from an empty model.
- `docs/SCHEMA_EVOLUTION.md` — changing the model of an app that already has data.
- `../Build/docs/DSL_REFERENCE.md` — every field, step and capability shape the schema supports, generated
  from the schema itself.
- `docs/NPDEV_CONCEPTS_DEEP_DIVE.md` — the ideas behind concepts, flows and capabilities.
- `docs/architecture/FLOW_TRANSACTION_CONTRACT.md` — what happens when a flow step fails partway through.
- `docs/DEPLOYMENT.md` — putting an app on a server.
- `docs/GETTING_STARTED.md` — the CLI's other commands.
