# Your first app

You have run the demo. Now build something of your own.

This takes about 15 minutes and produces a working application — database, REST API, admin
screens, login — from a file you can read.

## What you are actually building

An NPDev app is described by one file: `model.json`. Everything else is generated from it.

**That file is your application.** The generated code is disposable — you can delete and
regenerate it any time. The model is the part worth keeping, backing up, and putting in git.

We will build a small library: **Books** and the **Members** who borrow them.

## 1. Scaffold it

```sh
./npdev init ../my-library
```

This one command gives you `model.json` (a small, valid, already-runnable example), `config.json`,
`db.definition.json`, a `README.md`, a `.gitignore` — and a git history: the directory is already a
repository with one commit. **That matters:** your model is the app, and the version you'd most
want back if you broke something is the one you never lost.

`init` also writes `../my-library/.vscode/settings.json`, which tells VS Code to check `model.json` against the model
schema as you type. It points at the NPDev checkout you ran `init` from, so `.gitignore` leaves it out of Git.

**Without `db.definition.json`, `generate app` would silently default to an in-memory database
that forgets everything the moment the app stops.** `npdev init` gives you a real one (H2Local)
from the start, for exactly the reason step 5 below needs it: proving your data survives a schema
change.

If your app is close to a job tracker, a booking diary or a small shop, start from one of the
`starter-*` samples instead (`npdev init --list`, then `--from starter-shop`). This walkthrough
uses the default seed, which signs you in with an API key. A `starter-*` app has accounts instead: sign
in as `admin` with the password in `FIRST_ADMIN.txt`, a file the app writes into its `secrets` folder the
first time it starts.

## 2. Make it yours

Open `../my-library/model.json`. Replace its `concepts` array — the scaffold's own Customer/
Order example — with two of your own:

```json
"concepts": [
  {
    "name": "Book",
    "ui": { "label": "Book" },
    "fields": [
      { "name": "id", "type": "uuid", "id": true, "required": true },
      { "name": "title", "type": "string", "required": true, "ui": { "label": "Title" } },
      { "name": "isbn", "type": "string", "ui": { "label": "ISBN" } },
      { "name": "copies", "type": "int", "ui": { "label": "Copies" } }
    ],
    "invariants": [
      { "name": "BookIsbnUnique", "type": "unique", "fields": ["isbn"] }
    ]
  },
  {
    "name": "Member",
    "ui": { "label": "Member" },
    "fields": [
      { "name": "id", "type": "uuid", "id": true, "required": true },
      { "name": "fullName", "type": "string", "required": true, "ui": { "label": "Full name" } },
      { "name": "email", "type": "string", "ui": { "label": "Email" } }
    ]
  }
]
```

**The scaffold's seed is deliberately just concepts — nothing that references them from elsewhere.**
Replacing the whole array is safe: there is no `domainTypes`/`capabilities`/`flows` block anywhere
in the scaffold that points back at Customer or Order and would break when they disappear.

## 3. Check it before you build it

```sh
cd ../NPDevGeneral
./npdev validate ../my-library/model.json
```

Expect `"status": "passed"`.

**If it fails, read the `message` and `suggestedFix` on each diagnostic** — they name the exact
path in your file, and `location` gives the line and column when it can be found. `npdev why <code>`
explains the common codes. Fix and re-run. Getting errors here is normal and cheap; getting them after a
five-minute build is not.

On a computer without Java, <https://npdev-validator.npdev-app.workers.dev> does the same check in the
browser: choose the `model.json` and press **Validate**.

## 4. Build and run it

```sh
./npdev generate app --model ../my-library/model.json --config ../my-library/config.json --output ../my-library-app
cd ../my-library-app
./gradlew bootJar
java -jar build/libs/FinalExec-0.1.0.jar --spring.profiles.active=dev
```

Open **http://localhost:8080**. The first boot generates an admin API key, prints it once in the
console and saves it to `secrets/api-key.env` in the app folder. Paste it into the API Key field on
the page that greets you.

That first page is the **operator console** (flows, executions, traces). Your own screens are one
click away: press **Open business screens**, or go straight to **http://localhost:8080/npdev-business-ui/**.

**You should see Book and Member as real screens** there — list, create, edit — with a database and a
REST API behind them. (There is a second, separate key file — `SUPER_USER_KEY.txt` in the app's `secrets` folder — but that is
for the platform ControlPanel, not for using your own app; ignore it for now.)

## 5. Change it and watch it follow

This is the part that matters. Stop the app (**Ctrl+C, and give it a couple of seconds** — on
Windows especially, regenerating before the old process has fully released its jar file fails with
a file-in-use error), and add a field to `Book` in `model.json`:

```json
{ "name": "publishedYear", "type": "int", "ui": { "label": "Published year" } }
```

Then validate, regenerate, and restart:

```sh
cd ../NPDevGeneral
./npdev validate ../my-library/model.json
./npdev generate app --model ../my-library/model.json --config ../my-library/config.json --output ../my-library-app
cd ../my-library-app && ./gradlew bootJar && java -jar build/libs/FinalExec-0.1.0.jar --spring.profiles.active=dev
```

**The Book screen now has "Published year". The column exists. The API accepts it. Your existing
book is still there** (with `publishedYear` blank, since it existed before the field did) — NPDev
evolves the schema rather than recreating it.

### Let it do that for you

Doing this by hand once is worth it — you have now seen every step. After that, use the watch loop:

```sh
cd ../NPDevGeneral     # back to the clone -- `npdev` is not on your PATH, it lives here
./npdev dev --model ../my-library/model.json
```

It generates, builds, boots, and then watches your model. **Save a change and it does the whole
sequence above for you**, printing what it did:

```
14:09:02  changed: model.json
14:09:02  validate ......................................... ok
14:09:47  ready in 45.2s   http://localhost:8080
```

The first time the app is up it also prints the address to open — `Open http://localhost:8080/#npdev-key=…`
signs the business screen in with the app's API key — and one real API route of your app.

Two things worth knowing:

- **A mistake does not cost you the running app.** `npdev dev` validates before it touches
  anything, so a typo'd field type prints the error and leaves your app serving the last good
  model. Fix it, save again. (A rename or removal is stopped the same way — step 6. If a rebuild
  has already started and the new build fails to boot, it restarts the previous build.)
- **Your data survives**, because `npdev init` gave you a real file-backed database. If you see
  `data IN-MEMORY` in the banner, your `db.definition.json` says `InMemory` and rows will be lost
  on every reload.

Press Ctrl+C to stop.

Commit the change:

```sh
cd ../my-library && git commit -am "add publishedYear to Book"
```

## 6. Rename a field — and meet your first refusal

This one is worth triggering on purpose, once, so the first time it happens for real you
already know what it means. Start the watch loop again if you stopped it:

```sh
cd ../NPDevGeneral
./npdev dev --model ../my-library/model.json
```

Now, without declaring anything, rename `isbn` to `isbnCode` in `model.json` and save. NPDev
refuses — before it generates or builds anything, and without stopping your app, which keeps
serving the previous model:

```
hotswap ................................ REFUSED
REFUSED: this edit is destructive or needs a manual review. Nothing was generated or built, and your app was NOT stopped.
  - Field removed: column 'books.isbn' will be dropped, deleting its data. ...
Looks like a RENAME: Book.isbn -> isbnCode (score N/M). NPDev never guesses a rename: a wrong guess deletes the column's data.
To keep the data, declare it, either:
  1. in model.json, on the new field:   "isbnCode": { ..., "renamedFrom": "isbn" }
  2. or put the old name back first (the command renames the field it finds), then run:
       npdev migrate rename --model .../model.json Book.isbn isbnCode --write
Your app is still serving the previous model on http://localhost:8080. Fix model.json and save: this loop is still watching.
```

**NPDev cannot guess that a rename is a rename.** "renamed `isbn`→`isbnCode`" and "dropped
`isbn`, added `isbnCode`" are the same shape diff, and guessing wrong destroys a column of
real data — so it never guesses, and `npdev dev` never writes `renamedFrom` for you. It
refuses, and tells you exactly what to declare. Two ways to declare it — hand-edit `model.json`:

```json
{ "name": "isbnCode", "renamedFrom": "isbn", "type": "string" }
```

or let the tool make the edit. It renames the field it finds, so put the field back to `isbn`
first, then run it:

```sh
cd ../NPDevGeneral
./npdev migrate rename --model ../my-library/model.json Book.isbn isbnCode --write
```

Save again and the watch loop picks it up: your data moves with the column, nothing is
dropped. See `docs/DATABASES_AND_MIGRATIONS.md` for removals and other destructive changes
this same refusal covers.


**A related refusal you may meet later:** adding a *required* field whose default is an
*expression* (not a literal) to a table that already has rows needs the same kind of explicit
declaration — NPDev previews what the expression would backfill and asks you to acknowledge it
before applying it, rather than guessing it is safe. See `docs/SCHEMA_EVOLUTION.md` for the
preview/acknowledge flow.

## Where to go next

- **Connect the two concepts** — a `Loan` linking Book and Member is the natural next step;
  see `docs/NPDEV_CONCEPTS_DEEP_DIVE.md` on bonds.
- **Let an AI write the model for you** — `docs/AUTHORING_WITH_AI.md` (MCP setup and the
  chat-only fallback, where `./npdev ai context --output npdev-context.md` writes what to paste);
  `docs/ai/AUTHORING_FOR_AI.md` is the underlying contract either path follows.
- **Edit in the browser** — the authoring editor lives at `/model-authoring.html` on your running app;
  see `docs/GETTING_STARTED.md`.
- **Go to production** — `docs/DEPLOYMENT.md` (Postgres, Docker, environment variables).
- **What NPDev deliberately does not do** — `docs/ACCEPTED_BOUNDARIES.md`.
