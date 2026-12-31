# NPDev Manager — Manual

> **New machine, no terminal?** The short path is
> [`INSTALL_ON_A_NEW_MACHINE.md`](INSTALL_ON_A_NEW_MACHINE.md) — download, install, the private
> runtimes, the Ready screen, first app, in six steps. This page is the full manual.

Installs and runs NPDev on a machine that has nothing on it — no Java, no Python — and never asks
you to open a terminal.

> **git is optional and the Manager does not install it.** Nothing here needs it: versions download
> as a zip, apps scaffold, build and run without it. The one thing it affects is your app's own
> version history — with git absent, `npdev init` says so and creates the app anyway, and the Ready
> screen's `git-present` check warns rather than fails.

**Windows · Linux · 24 screens · Private runtimes**

## Contents

- [What it is](#what-it-is)
- [Installing it](#installing-it)
- [1 · Ready](#1--ready)
- [2 · Install](#2--install)
- [3 · Apps](#3--apps)
- [4 · Run](#4--run)
- [5 · Share](#5--share)
- [6 · Versions](#6--versions)
- [7 · The Monitor](#7--the-monitor)
- [8 · Scrap Manager](#8--scrap-manager)
- [9 · Packs](#9--packs)
- [Files & folders](#files-and-folders)
- [The checks](#the-checks)
- [Commands it runs](#commands-it-runs-for-you)
- [Action reference](#action-reference)
- [Progress events](#progress-events)
- [Environment variables](#environment-variables)
- [Preview mode](#preview-mode)
- [Troubleshooting](#troubleshooting)
- [Uninstalling](#uninstalling)
- [What it doesn't do](#what-it-deliberately-does-not-do)

## What it is

A small desktop application that gets NPDev onto your computer and keeps it working. It is not
NPDev itself, and it is not the editor you author models in.

Building an NPDev application normally needs Java 17, Python 3, git, and a terminal. The Manager
removes all four. It downloads its own copy of Java and Python into a single folder, fetches
NPDev as a zip file, creates an app from a form, runs it, and shows you the log in a window.

**Nothing is installed system-wide.** No PATH changes, no registry entries, no administrator
prompt. The private Java is used only by the programs the Manager starts, which is why a wrong
Java version on your machine cannot break it. Removing everything means deleting one folder.

### How it relates to the other pieces

| Piece | What it does | When you use it |
|---|---|---|
| **NPDev Manager** | Installs NPDev, creates apps, runs them | Before anything exists |
| **NPDev** (the CLI) | Validates models, generates and runs apps | The Manager calls it for you |
| **Model authoring page** (`static/model-authoring.html`) | Edits a model in the browser; the generator writes it into the app (`ModelAuthoringEmitter`) | Inside a generated app that is already running |

Every button in the Manager runs a command that also works on its own in a terminal. The Manager
adds little behaviour of its own — downloading runtimes, showing you output, keeping secret profiles in the OS
credential store, and calling an AI provider from the Prompter — so nothing you do here is a dead end if you later
want the command line.

## Installing it

One download. No prerequisites — with one exception, stated at the end of this section because it
decides which engines you can use.

### Windows

1. **[Download the installer from the latest release](https://github.com/MarceloGiazzon/NPDevGeneral/releases/latest)**
   — the `NPDev.Manager_*_x64-setup.exe` asset.

   <!-- Deliberately /releases/latest, not a pinned tag. This link read `beta1.7` for five releases
        after beta1.7 stopped being current, and the one thing a new person does with this document
        is click it. A version-pinned download link in an install guide goes stale by default. -->

2. Run it. Windows may show **"Windows protected your PC"** — the application is not yet
   code-signed. Choose **More info → Run anyway**.
3. Launch **NPDev Manager** from the Start menu.

### Linux

1. Download the `NPDev.Manager_*_amd64.AppImage` asset from the
   [latest release](https://github.com/MarceloGiazzon/NPDevGeneral/releases/latest).
2. Make it executable and run it:

```bash
chmod +x NPDev.Manager_*_amd64.AppImage
./NPDev.Manager_*_amd64.AppImage
```

The AppImage carries its own browser engine, so there is nothing to install first.

> Verified inside a container, not in a real desktop session — no display server, GPU or window
> manager has been exercised. If it fails to start on a real desktop, that is a known-unverified
> surface and worth reporting rather than working around.

### Building the installer from a checkout

`scripts/release/New-ManagerInstaller.ps1` builds this platform's bundle (`cargo tauri build`: the
NSIS `.exe` on Windows, the AppImage on Linux) and prints where it landed — under the cargo target
dir that `NPDevManager/.cargo/config.toml` names. It needs Rust and the Tauri CLI
(`cargo install tauri-cli --version '^2' --locked`).

```powershell
pwsh -NoProfile -File scripts/release/New-ManagerInstaller.ps1                        # build only
pwsh -NoProfile -File scripts/release/New-ManagerInstaller.ps1 -Install -StopRunning -Launch
```

`-Install` (Windows) runs the installer silently and fails unless Windows then lists the version
just built. It refuses while the Manager is open unless `-StopRunning` closes it; `-Launch` starts
the installed Manager afterwards; `-DryRun` only prints the plan.

### The one prerequisite: Docker, and only for some engines

**H2Local, H2Server and InMemory need nothing.** They are embedded — no server, no container —
and H2Local is the default. (Those are the names in the picker; there is no "H2 (file)" entry.)

**Postgres, MySQL and SqlServer need Docker.** NPDev starts them as containers
(`postgres:16`, `mysql:8.4`, `mcr.microsoft.com/mssql/server:2022-latest`), so `npdev db start` and
the Start/Stop/Reset buttons cannot work without it.

For an app on one of those three engines the doctor reports Docker as **required** and **fails** when it is absent and
nothing listens on the database port (it passes with "not required" when the server is externally provisioned). It
reports Docker as **warn / optional** only for the embedded engines or when no app is selected. Pick an embedded
engine and you can ignore Docker entirely.

> **Pointing NPDev at a database server you already run** connects and works — but read this before
> pressing anything in the Database group. The refusal to Start, Stop or Reset (STOR-14) fires only
> when the app's `db.definition.json` declares `"externallyProvisioned": true`. Tick **"This database was here before NPDev"**
> on the Apps screen (it passes `--externally-provisioned`; the CLI flag is the same) to set it. A server-engine app must declare
> the flag one way or the other (generation refuses a definition that omits it, F3); `false` means NPDev owns the
> server and `Reset` deletes the data root, so tick the box before pointing an app at a server you run yourself.

**First run creates one folder and touches nothing else.** Windows: `%LOCALAPPDATA%\NPDev`.
Linux: `~/.local/share/npdev`. Everything the Manager downloads lives there.

### The screens, in the order you will use them

The bar across the top has five **places** (Home, Set up while the computer is not ready yet, My apps, Activity, Settings), each with a strip of its screens
(`NPDevManager/ui/navigation.json`); a language picker beside them switches the navigation between
English and Portuguese. Every screen this manual describes keeps its own heading, so the sections below
still use the screen names:

| Place | Screens (heading on the screen) |
|---|---|
| **Set up** | Check my computer (*Ready*), Install what is missing (*Install*) |
| **Home** | Home (what to do next) |
| **My apps** | All apps (*Apps*), Start & stop (*Run*), Edit (*Studio*), Use a browser AI, Use an AI with an API key (*Prompter*), Data (*DB Import/Export*), Share, Publish online, My parts, Ready-made parts (*Packs*), Browser (*Scrap Manager*), Data rules (*GPU Checks*), Impact |
| **Activity** | Running apps (*The Monitor*), Tasks |
| **Settings** | AI (*Providers*), Credentials (*Secrets*), Appearance, Versions, Computer (*Ready*), Install, Checks (*Verification*), Evaluations (*Evals*) |

A first run uses **Set up** (check the machine, install NPDev), then **My apps** (create an app, run it);
**Activity** watches every app on the machine. For first users there is a shorter, plain-language guide
in English and Portuguese: [`guides/MANAGER_GUIDE.md`](guides/MANAGER_GUIDE.md). The numbered sections
below cover the original screens in depth; **Prompter** (AI-assisted model authoring that writes
`model.json`), **Studio** (edits a model node and applies it live), **Secrets** (profiles kept in the OS
credential store) and the remaining screens are listed in the action reference.

## 1 · Ready

Eleven machine checks that tell you whether this machine can build an NPDev app — before you spend time
finding out the hard way. Pick an app in the Ready screen's app picker and the doctor adds that app's database checks
(`database-reachable`, `database-credentials`, `database-exists`, `database-privileges`, `database-charset`, ...).

```
  ✓ Java 17+             17.0.11   (private JDK)
  ✓ JAVA_HOME            agrees
  ✓ Python 3.9+          3.11.9
  ! git                  not found -- optional, version history only
  ✓ Disk space           42 GB free
  ✗ NPDev jars           not staged                         [ Fix ]
  ! AI knowledge index   not built
  ! Docker               not found -- optional
  ! PowerShell 7         not found -- needed for verify --tier T1+ and _ops/*.ps1
  ! Browser exploration  not found -- optional
```

### What the marks mean

Each row carries a **mark**, not the word: the words below are the names used in this manual and in
`npdev doctor --json`, and a fourth mark, **–**, means the check did not apply to this app.

| Mark | State | Meaning | What to do |
|---|---|---|---|
| **✓** | pass | Requirement met. | Nothing. |
| **✗** | fail | You cannot build an app until this is resolved. | Press **Fix** on the row: it takes you to the step of the Install screen that solves it. |
| **!** | warn | Optional. Something is missing that only some paths need. | Usually nothing. git is never required. Docker is required only for the Postgres / MySQL / SqlServer engines — see "The one prerequisite" above. PowerShell is *not* optional in the same sense: it is needed to **run** an app (`npdev run app`, and `npdev verify` from tier T1 up) though not to author one (`npdev db *` falls back to a POSIX `.sh` twin when it is missing) — install it when the run buttons are your next step. |

### Controls

- **Re-check** — Re-runs every check. Use it after installing something.
- **Fix** — Appears only on a failing row that a step of the Install screen can repair (Java, Python, **NPDev jars**,
  the AI knowledge index). It **navigates** to that step; it does not run anything.

Above the rows, one sentence says whether the computer is ready. While everything passes, the rows are closed under
**Details: every check**; they open by themselves when something fails.

**Passing rows are shown on purpose.** A list that displayed only problems would leave you unable
to tell a healthy machine from a check that never ran.

The full list of checks, with what makes each one fail, is in [the reference section](#the-checks).

## 2 · Install

Gets Java, Python, and NPDev itself. Run once per version.

### What each button does

| Button | What happens | Where it lands |
|---|---|---|
| **Install Java for NPDev** | Only if your machine has no usable Java. Downloads Java 17 for your platform (from Adoptium; if that fails for any reason, Amazon Corretto), checks the published SHA-256 and extracts it. A download with no checksum, or a different one, is refused. | `<home>/jdk-17` |
| **Install Python for NPDev** | Only if your machine has no Python 3.9+. Otherwise it uses the one you have. | `<home>/python` |
| **Install NPDev** | Downloads the newest version and prepares it, in one go. Shown while no version is installed. | `<home>/versions/<tag>` |
| **Refresh list** (under Details) | Fetches available NPDev versions from GitHub. | — |
| **Download this version** (under Details) | Downloads the selected version as a zip and unpacks it. | `<home>/versions/<tag>` |
| **Use a local NPDev repo checkout&hellip;** (under Details) | Runs every Manager action against a repo folder on disk instead of a downloaded version. | wherever you point it |
| **Prepare NPDev** | Prepares NPDev's internal build files (`npdev setup`). Progress appears line by line. **Install NPDev** already does this; use it after choosing another version. | `<home>/runtimehost-libs` |

### Order

1. **Install Java for NPDev** — a few minutes, roughly 180 MB. The button appears only when Java is missing.
2. **Install Python for NPDev** — the same: only when it is missing.
3. **Install NPDev** — downloads the newest version and prepares it.

**If Java cannot be downloaded** from either source, the screen says so. Install any Java 17 or newer
yourself and open the Manager again: a Java already on the computer is used as it is.

**Setup takes either about a minute or about ten.** Released versions include prebuilt files it
can download; anything else has to be built on your machine. The Install screen says which happened — it
reports "jars downloaded (fast)" or "built locally (slow)" (the CLI's own narration says `Jars source: download` or
`Jars source: build`). Both end in a working install.

### Running NPDev straight from a repo checkout

If you're developing NPDev itself, step 3 has a second mode: **Use a local NPDev repo checkout
instead of a downloaded version**. Check it, pick the folder (the one holding `NPDevContract`,
`NPDevGenerator`, `NPDevKernel`, and `NPDevCli`), and every Manager action — Prepare NPDev, Doctor,
create/build/run an app, host/share — runs against that checkout instead of a downloaded tag. It's
the same source you'd already be building from in a terminal, so there's no separate build step to
keep in sync: edit the repo, and the next action the Manager runs picks it up.

The remembered path survives unchecking the box — flipping it back on later doesn't ask you to
re-pick the folder. Uncheck it to go back to whichever downloaded version was current before.

When setup finishes, return to **Ready** and press **Re-check**. **NPDev jars** should now pass.

## 3 · Apps

Your applications. Each one is a folder with a model file in it — that file is the app.

### Creating one

| Field | Meaning | Example |
|---|---|---|
| **Start from** | A small basic app, or a ready-made one (Appointments, Field service, Small shop). | Basic |
| **Name** | Folder name for the new app. Letters, digits, hyphens. | `my-library` |
| **Folder** | Where to create it. Anywhere you can write. | `C:\Users\ana\Projects` |
| **Create** | Scaffolds the app and starts a git history for it. While it works, a line under the button shows the step and the time elapsed. | — |

#### What Create produces

| File | What it is |
|---|---|
| `model.json` | **Your application.** Concepts, fields, rules, screens. |
| `config.json` | Build settings. |
| `db.definition.json` | Database settings. Set up to keep your data between runs. |
| `README.md` | What this app is and the next command. |
| `.gitignore` | Keeps generated output out of version control. |

**The model file is the part worth keeping.** Generated code can be rebuilt from it at any time;
the model cannot be rebuilt from anything. Create starts a git repository in the folder for
exactly this reason — commit as you go. (If this machine has no git, Create says so and makes the
app anyway; there is simply no history until you install git and `git init` the folder.)

### Controls

Each app's row has **Open** (work on this app: every screen of My apps follows it, until you press **Change app** at the
top), **Open folder** (opens it in your file manager) and **More**, with these operations:

| Operation | What it does |
|---|---|
| **Rename** | Changes the name shown in the Manager. The folder on disk keeps its old name. |
| **Duplicate** | Makes a second app with the same design: the model, settings and parts. The copy starts without the records, passwords, keys, logs or change history. |
| **Backups** | Saves the app's records as spreadsheet files in a `Backups` folder inside the app's folder. It also lists the copies an update made. Nothing is restored from this screen. |
| **Delete** | Removes the app's folders from this computer, after you type the app's name. It refuses while the app is running. Records kept in a database server stay on that server, and your backups stay. |

## 4 · Run

Builds your app, starts it, and watches the model file. Save a change and it rebuilds itself.

```
  ✓ my-library is running.

  [ ▶ Start the app ]   [ Open in the browser ]   [ Open the model map ]   [ ■ Stop ]

  Advanced: app folder, port, database and log

  14:09:02  changed: model.json
  14:09:02  validate ................................. ok
  14:09:02  structural change — full rebuild
  14:09:47  ready in 45.2s   http://localhost:8080
```

### Controls

| Control | What it does |
|---|---|
| **▶ Start the app** | Builds, starts, then watches the model for changes. While it builds, a line under the button shows the step and the time elapsed. |
| **■ Stop** | Stops the app and everything it started. |
| **Open in the browser** | Opens the running app, already signed in when the app uses a key. |
| **Open the model map** | Shows a drawing of the app's kinds of records and how they link to each other. |
| **Advanced › App folder** | Which app to run. Filled in when you open an app. |
| **Advanced › Port** | Where it will be reachable. Default `8080`. Change it if something else is using that port. |
| **Advanced › Address** | The address itself, to copy or to open. |

### The first start takes longer

Two to four minutes the first time — it is building an entire application. After that, saving a
change applies live in seconds when the running app can take it, or rebuilds in under a
minute when it changes the database.

### Signing in

An app made from a ready-made app (Appointments, Field service, Small shop) asks for a username and password. The
first ones are in the app's `secrets/FIRST_ADMIN.txt`; **Show me the file**, on Start & stop, opens it.

Any other new app uses an **API Key**. **Open in the browser** hands it to the page, so you are signed in at once. You need
the key only when you open the address by yourself. The first successful start prints it once in the log,
right after the `ready in …` line, as `X-Api-Key: <key>`, and keeps it in the app's
`secrets/api-key.env` (the line `NPDEV_AUTH_API_KEYS=<key>=dev:developer:admin`). Paste it into the
**API Key** field, then **Open business screens**. `SUPER_USER_KEY.txt` is a different key, for the
platform ControlPanel (`/control-panel.html`), not for using your own app.

**A mistake will not cost you the running app.** The model is checked before anything is
rebuilt. If you save something invalid, the log shows the error — naming the exact place — and
your app keeps running on the last version that worked. Fix it and save again.

### Reading the log

| Line | Meaning |
|---|---|
| `changed: model.json` | A save was noticed. |
| `validate ...` then `  -> ok` | The model is valid; rebuilding. |
| `validate ... FAILED` | Something is wrong. The error follows. The app stays up. |
| `change applied live (model-reload)` | The running app took the change without a restart — flows, rules, roles, queries, enum values and brand-new concepts, in seconds. Needs a database that keeps a key (`H2Local`). |
| `needs a rebuild -- ...` | The change cannot go live (for example a new column on an existing concept), or the app has no key to apply it with. The reason follows; a full rebuild and restart come next. |
| `ready in 45.2s` | Running again. Refresh your browser. |

## 5 · Share

Give a generated app an address other people can open. Every panel here is a thin render of what
`npdev host status|check|share|deploy` already returns — the Manager and a terminal can never reach
different conclusions about the same machine.

### The ladder

Five rungs, from private to an external paid host. Rungs 3-4 group the targets in
`scripts/policy/hosting-targets.json`; a target that needs an engine this app was not generated with
is greyed out with the reason inline (**"Needs a Postgres app — this one uses H2Server"**), never a
bare disabled control. Picking a rung only updates what this screen shows — nothing is written until
you press the button below it.

### Fix N things, then share

The primary button is never disabled. If sharing would be blocked, it reads **"Fix 2 things, then
share"** — pressing it fixes what can be fixed automatically, shows what cannot be (usually: the app
itself is not running, or its database is not reachable), and opens a tunnel the moment everything
that can be fixed is fixed. Progress ticks through five steps as it goes; watch the log
(`logs/manager.log` under the Manager's home folder — `%LOCALAPPDATA%\NPDev\logs\manager.log` on Windows, `~/.local/share/npdev/logs/manager.log` on Linux) if a step reports an error.

### Once it is live

The address is the largest thing on the screen. **Copy link** and **Open it** sit beside it, and so
does **Stop sharing** — easy exposure without an equally easy way to stop it would be a trap. A line
underneath always says how many API keys exist; visitors need one of them, minted from the **Keys**
panel below. A key's full value is shown exactly once, right when you mint it — copy it then, because
NPDev does not show it again.

### External targets (rungs 3-4)

Picking an external target (Render, Koyeb, a VPS) shows a **Deploy** button instead. If the app was
generated with a different database engine than the target requires, deploying offers to **rebuild
this app on the engine the target needs** — the honest line is on that screen too: the app's current
records do not come with the rebuild. Once deployed, the required environment variables split into
what NPDev already resolved and what you must still supply yourself (each with a reason and a Copy
button), and **Check it again** runs the same check catalogue against the live URL.

## 6 · Versions

Which NPDev versions you have, which one is in use, and how to add or remove one.

| Control | What it does |
|---|---|
| **Installed list** | Every version you have downloaded. The current one is marked. |
| **Use this version** | Chooses which version new builds use. |
| **Remove** | Deletes that version's folder. |

The Versions screen has no download control: to get another version, use the Install tab (the empty state points there).

Versions sit side by side in separate folders, so switching is instant and nothing is overwritten.
Your apps are stored separately and are never touched by any of this.

**NPDev is pre-1.0 and changes deliberately.** A new version can change the model format. When
that happens the release notes and `BREAKING.md` say what to change in an existing model. Keep your model in git before
updating.

## 7 · The Monitor

Every generated app on this machine, on one wall of screens. Full reference: [MONITOR.md](MONITOR.md).

| Control | What it does |
|---|---|
| **Inspect paths** | Read-only here ("✎ EDIT IN INSTALL"): the folders to search for apps are edited in Install step 5, "Monitored App Paths". The Monitor also always shows the apps this Manager created. Empty by default — it will not guess where you keep things. |
| **⊞ / ☰** | Card wall, or a dense list with each app's details beside it. |
| **Filters** | All · Running · Attention · Idle. |
| **Open** | Opens the app in your browser. |
| **Start / Stop** | Runs the app's own runbook. Stop kills the whole process tree when this window started it, and uses the app's own `Stop-Environment` when something else did. |
| **Logs** | The app's own output, the ops scripts you ran, and the Manager's log — plus **Export support bundle**. |
| **Actions** | The card menu offers 7 `_ops` runbook scripts (the CLI allowlist, `npdev monitor ops --script`, has 9: `create-environment` is not in the menu and `run-finalapp` is reachable only through Start), the app and `_ops` folders, and "Explore this app". |
| **Click a screen** | Opens the inspector: every URL, flow and concept from the app's own `info.json`, plus the paths, port, PID and health that only this machine knows. |

A card is drawn from what `npdev monitor probe` just saw, never from what the window remembers — so
closing the Manager while apps keep running and reopening it shows the truth.

**Reset-Environment deletes data**, so it arms first: one click arms it visibly, a second within five
seconds runs it, and the Manager passes the same acknowledgement token the terminal makes you type.

**"Port taken" is its own state.** If a *different* app is already serving on this app's port, the
card says so and names the other jar, rather than showing green because something healthy answered.

## 8 · Scrap Manager

Does this app still work in a real browser, and did that change? Full reference:
[MONITOR.md](MONITOR.md).

| Control | What it does |
|---|---|
| **App** | Which app's explorations you are looking at. |
| **Routines** | The saved explorations for that app. ▶ plays one. |
| **History** | Every run, newest first, green or red, with the driver that produced it. |
| **Run detail** | Verdict, the three identity hashes, a step-by-step timeline with the failing step highlighted, evidence, and screenshots. |
| **+ New exploration** | Write a routine in the JSON tab, Validate, Play. Validation is the CLI's, shown verbatim — "valid here" means "the engine accepts it". |
| **✦ Assistant** | Optional. Composes a request, shows you exactly what would be sent, and only sends when you press Send. |
| **Engine chip** | The browser engine, discovered rather than configured. |

The engine is found by looking, not by asking: a running service first, then anything you have
declared, then the usual places on this machine. If it is not installed the tab still shows your
routines and history — only ▶ is disabled, and it says why.

**Excused errors are shown, not hidden.** Every NPDev app logs a `theme.css` 404 when it has no
custom theme, and a 401 on the first pre-auth load. Those are excused so runs are not red forever —
but each one is listed on the run, struck through, with the rule that excused it. An app that ships a
real theme does not inherit that excuse.

## 9 · Packs

The screen is **Ready-made parts** (`screen-packs` in `NPDevManager/ui/index.html`, code in
`NPDevManager/ui/packs.js`). It has two halves: the parts the chosen app already uses, and a search of
the public catalog for parts you can add to it. It reads the app's lock through `npdev pack list` and
`npdev pack why`; it does not decide resolution, digests or signatures itself. The status chips and the
"Replaced by a newer part" banner show what the CLI recorded (`signature`, `trustUntil`, `deprecated`).

| Control | What it does |
|---|---|
| **App picker** | Which app's parts you are looking at (shown when the Manager has apps to pick from). |
| **⟳ Refresh** | Re-reads the lock of the chosen app. |
| **Part row** | Id, resolved version and a status chip: **Checked** (verified signature), **From your catalog — accepted until &lt;date&gt;** (unsigned, accepted by a temporary trust rule), **Not checked**, or **Part of your app** (local, nothing to check). |
| **Update to &lt;version&gt;** | Shown on a row only when a newer version exists; updates that part in the app. |
| **Why is it here?** | Shows which other part requires this one, or that the app declares it directly. |
| **Replaced by a newer part** | Banner under a row only when its `pack.json` has a `deprecated` block: the date, the reason, and "use &lt;pack&gt; &lt;version&gt; instead" when a successor is named. |
| **Find more → SEARCH** | Searches the public catalog (the search box takes words such as *customers* or *stock*). |
| **Add to this app** | On a catalog result: adds that part to the chosen app. Disabled until an app is picked. |
| **Rebuild the app** | Offered after a part is added, to regenerate the app with it. |

The screen has no export button, and no trust button: trust comes from the temporary rule the CLI
applies, shown as the chip above. An app with no `npdev.lock` yet shows "This app has no ready-made parts
yet. Add one below." rather than an empty list.

The part-publishing controls (*My parts*) are a separate screen with its own heading; see the action
reference.

## Files and folders

Everything the Manager creates lives in one place.

| Platform | Location |
|---|---|
| Windows | `%LOCALAPPDATA%\NPDev` |
| Linux | `~/.local/share/npdev` |
| Override | Set `NPDEV_MANAGER_HOME` to any path |

```
<home>/
  manager.json          which version is current, and install history
  jdk-17/                the private Java — used only by NPDev
  python/                the private Python — only if you had none
  versions/
    beta1.6/              one downloaded version
    beta1.7/              another, side by side
  runtimehost-libs/      NPDev's internal build files
  apps/                   reserved; created at startup, but apps are always created in the folder you choose
  logs/                   manager.log -- what the Manager itself did (send this if it will not start)
```

Your own apps live wherever you chose when creating them. Nothing outside this folder is
modified, and no system settings are changed.

## The checks

What the Ready screen tests, and what makes each one fail.

| Check | Needs | Fails when | Fix |
|---|---|---|---|
| `java-present` | Java installed | No Java found at all | Install Java for NPDev |
| `java-version` | Version 17 or newer | Java is present but older than 17 (a newer major version warns instead of failing up to Java 26, above which it fails — see below) | Install Java for NPDev |
| `java-home-agreement` | Consistent Java | A `JAVA_HOME`/`PATH` disagreement **fails** (it passes when `JAVA_HOME` is the Manager's own JDK; it only warns when `JAVA_HOME` is unset) | Use the private JDK |
| `python-version` | Python 3.9+ | Older or missing | Install private Python |
| `git-present` | Optional | **warn** Not found | Nothing — only your app's own version history |
| `disk-space` | 5 GB free | Below 5 GB | Free up space |
| `runtimehost-jars` | Setup has run | Not yet prepared | **Prepare NPDev** |
| `ai-knowledge-index` | Setup has run | **warn** Not built | Prepare NPDev — only needed for AI authoring |
| `docker-present` | Required for Postgres / MySQL / SqlServer apps | **fail** for those engines when absent and nothing listens on the database port (**warn / optional** for embedded engines or no app) | Install Docker, or point at a server you provision and tick "This server is mine" |
| `pwsh-present` | Needed to *run* an app | **warn** Not found | Install PowerShell 7 (https://aka.ms/powershell) when the run buttons are your next step — authoring (validate/generate/init) needs none |
| `scrapforai-engine` | Optional | **warn** Not found | Nothing — browser explorations only |

**Wrong-Java used to be the classic failure; the Manager mostly removes it now.** The private JDK
is passed only to the programs NPDev starts, so whatever Java is on your machine is irrelevant —
including none at all. A Java from 18 to 26 on your machine **warns** rather than fails (Java above 26 fails: it is past the Gradle 9.5.1 wrapper's ceiling) (the
generated app's own build can target any Java version 17 or newer per-app, and Gradle's toolchain
resolver can provision whichever one a given app needs), so a warn here is informational, not a
blocker.

## Commands it runs for you

Every button maps to a command that works on its own in a terminal, with a few Manager-only exceptions: secret profiles in the OS credential store (`secrets.rs`), the Prompter / AI-loop provider calls (`ai_loop.rs`), and the Packs "export…" file copy.

| Screen | Button | Command |
|---|---|---|
| Ready | Re-check | `npdev doctor --json` |
| Install | Prepare NPDev | `npdev setup --json` |
| Apps | Create | `npdev init <folder> --json` |
| Run | ▶ Start the app | `npdev dev --port <port> --json` |

Each runs with the private Java and Python supplied through the environment, from the version
folder you have marked as current. If you ever prefer the terminal, the same commands work
there — the Manager is a convenience, not a dependency.

## Action reference

The core internal surface (part of the 193 registered commands: the commands of the browser AI, Publish online, Packs, Edit, Data, Checks, Credentials, Appearance and Evaluations screens are not all listed) — useful when reporting a problem or reading the logs.

#### Checks and status

| Action | Purpose |
|---|---|
| `check_doctor` | Run the eleven machine checks (plus the selected app's database checks) |
| `jdk_status` | Is the private Java installed |
| `python_status` | Is Python available or installed |
| `is_fake_mode` | Whether preview mode is on |

#### Installing

| Action | Purpose |
|---|---|
| `install_jdk` | Download and extract Java 17 |
| `install_python` | Download and extract Python |
| `list_tags` | Available NPDev versions from GitHub |
| `install_npdev_version` | Download and unpack a version |
| `pick_local_repo_folder` | Native folder picker for a local NPDev repo checkout |
| `set_local_repo_path` | Validate and switch to running from a local checkout |
| `use_downloaded_npdev_version` | Switch back to the selected downloaded tag |
| `local_repo_config` | The remembered local-repo path and whether it's active |
| `run_setup` | Prepare NPDev's build files |

#### Apps and running

| Action | Purpose |
|---|---|
| `list_apps` | Known apps |
| `create_app` | Scaffold a new app |
| `start_dev` | Build, start, and watch |
| `stop_dev` | Stop the app and its children |
| `open_folder` | Open in the file manager |
| `open_url` | Open in the browser |

#### Share

Every one of these is a pipe to `npdev host ...`. Which rung is available, whether a finding blocks,
and what a target requires are all decided by the CLI, never in the window.

| Action | Purpose |
|---|---|
| `host_status` | What is live right now: URL, provider, since when |
| `host_check` | The check catalogue; `fix: true` repairs what can be repaired |
| `host_explain` | Terminal-only provenance table (not rendered here; kept for parity with the CLI) |
| `host_targets` | The ladder's targets, annotated `compatible`/`incompatibleReason` against this app's engine |
| `host_plan` | Write the picked rung (and target, at rung 3-4) to `host.definition.json` |
| `host_share` / `host_share_streaming` | Open a tunnel; the streaming form emits `host-event` progress |
| `host_down` | Stop sharing |
| `host_deploy` | Write an external target's deployment manifest, or refuse on an engine mismatch |
| `host_keys` | List keys masked, or mint one (`new: true`) |
| `rebuild_app_engine` | Regenerate this app on the engine an external target requires |
| `fake_host_scenarios` / `set_fake_host_scenario` | Preview-mode scenario switch (needs-fixing / clean / live / engine-mismatch / deploy-written) |

#### Versions and preview mode

| Action | Purpose |
|---|---|
| `list_installed_versions` | What is downloaded |
| `current_version` | Which one is in use |
| `set_current_version` | Switch versions |
| `remove_installed_version` | Delete a version |
| `fake_doctor_scenarios` | List preview scenarios |
| `set_fake_doctor_scenario` | Choose one |

#### The Monitor

Every one of these is a pipe to `npdev monitor ...`. Nothing about what counts as an app, what
counts as healthy, or where the engine lives is decided in the window.

| Action | Purpose |
|---|---|
| `monitor_scan` | Find every app under the inspect paths + the Manager's own apps |
| `monitor_probe` | Refresh one card |
| `read_info_json` | The inspector's data (probe + the app's generated `info.json`) |
| `get_inspect_paths` / `set_inspect_paths` | Which folders to search |
| `start_app` / `stop_app` | Run or stop an app through its own runbook |
| `run_ops_script` | Run one `_ops` script, streaming |
| `owned_processes` | Which apps THIS window is holding a process for |
| `monitor_logs` | Read the app's, the ops and the Manager's logs |
| `export_logs` | Write one support zip, credentials redacted |
| `manager_log_path` | Where the Manager's own log is |

#### Scrap Manager and the engine

| Action | Purpose |
|---|---|
| `engine_status` | Where the exploration engine is, if anywhere |
| `start_engine` / `stop_engine` | Start it (dies with the window) or stop what this window started |
| `remember_engine_root` | Remember a discovered engine so it need not be found again |
| `explore_list` / `explore_show` | Definitions and history; one full run |
| `explore_validate` | Schema + lint, through the CLI |
| `explore_preflight` | Each precondition as its own row |
| `explore_run` | Run a routine and record it |
| `explore_accept_baseline` / `explore_pin` | Accept a baseline; keep evidence indefinitely |
| `explore_context` | The assistant's context pack |
| `save_routine` | Write a routine into the app's `explorations/` folder |

#### Assistant

| Action | Purpose |
|---|---|
| `assistant_config` / `set_assistant_config` | Your provider (NPDev bundles no key) |
| `assistant_compose` | Build the request and send nothing |
| `assistant_generate` | Send exactly what you were shown |

## Progress events

Long operations stream progress rather than freezing. These names appear in the logs (ten events in all).

| Event | Emitted during |
|---|---|
| `jdk-progress` | Downloading and extracting Java |
| `python-progress` | Downloading and extracting Python |
| `version-install-progress` | Downloading an NPDev version |
| `setup-event` | Each phase of setup |
| `setup-narration` | Every line setup prints while it works |
| `dev-event` | Every line of the run log |
| `host-event` | Each step of "Fix N things, then share" (check, fix, ingress, tunnel, confirm) |
| `ops-event` | Each `_ops` runbook script run from the Monitor |
| `ai-loop-event` | Each step of an AI-loop run |
| `cloud-event` | Each step of Publish online, then its result |

**If a progress bar never moves, that is worth reporting.** These events are how the window
knows anything is happening; silence means something upstream stopped, not that the operation is
merely slow.

## Environment variables

| Variable | Effect | Default |
|---|---|---|
| `NPDEV_MANAGER_HOME` | Where everything is stored | `%LOCALAPPDATA%\NPDev` / `~/.local/share/npdev` |
| `NPDEV_MANAGER_FAKE` | Preview mode — set to `1` | off |
| `NPDEV_MANAGER_FAKE_HOST` | Preview mode's Share scenario before the window has set one at runtime | `needs-fixing` |
| `NPDEV_MANAGER_FAKE_PACK` | Preview mode's Packs scenario before the window has set one at runtime | `normal` |

Set `NPDEV_MANAGER_HOME` to keep everything on a different drive, or to run two independent
installations side by side.

## Preview mode

Explore every screen without installing anything.

```bash
# Windows
set NPDEV_MANAGER_FAKE=1 && "NPDev Manager.exe"

# Linux
NPDEV_MANAGER_FAKE=1 ./NPDev.Manager_*_amd64.AppImage
```

Nothing is downloaded and no commands are run. A banner marks the window as preview. The Ready
screen can be switched between prepared situations:

| Scenario | Shows |
|---|---|
| `doctor-all-green` | A fully prepared machine |
| `doctor-missing-java` | No Java at all |
| `doctor-wrong-java` | An older Java than 17 installed |
| `doctor-acceptable-newer-java` | A newer Java than 17 installed (warns, does not fail) |
| `doctor-no-jars` | Setup has not been run yet |

The Share screen has its own set, switched the same way (`fake_host_scenarios` /
`set_fake_host_scenario`, or `NPDEV_MANAGER_FAKE_HOST` before launch):

| Scenario | Shows |
|---|---|
| `needs-fixing` | Two things to fix before sharing (the default) |
| `clean` | Every check passing, ready to share |
| `live` | A tunnel already open, with routed apps and hops |
| `engine-mismatch` | An external target refused for the wrong database engine |
| `deploy-written` | A successful deploy hand-off, with required environment variables |

The Packs screen has its own set too (`fake_pack_scenarios` / `set_fake_pack_scenario`, or
`NPDEV_MANAGER_FAKE_PACK` before launch):

| Scenario | Shows |
|---|---|
| `normal` | A few ordinary resolved packs — local and remote, none deprecated (the default) |
| `deprecated` | One resolved pack carrying a `deprecated` block naming a successor |

Useful for a demonstration, for learning the screens before committing to a download, or for
seeing what a failure looks like on a machine where nothing is wrong.

## Troubleshooting

### Windows says the app is not trusted

Choose **More info → Run anyway**. The application is not yet code-signed, which is a purchase
and a release process rather than a defect.

### The Linux AppImage will not start

Make sure it is executable: `chmod +x NPDev.Manager_*_amd64.AppImage`. If it still refuses, run it from a
terminal — the error printed there will name what is missing.

### "NPDev jars — not staged" after running setup

Press **Re-check** on the Ready screen; results are from the last run. If it persists, open
**Install** and read the setup log for the first red line.

### The app will not start on port 8080

Something else is using that port. On Start & stop, open **Advanced** and change the port: any free number works,
and the address updates with it.

### A download fails or stalls

Press the button again; downloads restart cleanly and a partial file is discarded rather than
reused. Behind a corporate proxy, the GitHub addresses need to be reachable, and for Java
`api.adoptium.net` or `corretto.aws`.

### "An app from a previous session is still running"

Normal after a crash. The Manager finds the old app and stops it before starting a new one. No
action needed.

### Something else

The `logs/` folder in the Manager's home directory keeps what happened. Include the relevant
file and the version shown on the Versions screen when reporting a problem.

## Uninstalling

1. Stop any running app (**Run → Stop**).
2. Delete the Manager's home folder — `%LOCALAPPDATA%\NPDev` or `~/.local/share/npdev`.
3. Windows: uninstall **NPDev Manager** from Settings. Linux: delete the AppImage.

That is everything. Nothing was placed elsewhere, no system settings were changed, and the
private Java and Python go with the folder.

**Your apps are not in that folder** unless you chose to put them there. Apps created in your own
directories are untouched — and since the model file is the app, they can be rebuilt at any time
by installing NPDev again.

## What it deliberately does not do

| Not this | Use instead |
|---|---|
| Replace a text editor for whole models | The Studio tab edits one model node and applies it live, and the Prompter writes `model.json`; for anything larger use your editor or the in-app model authoring page |
| Push to any server | **Publish online** puts an app on Render and Neon. For the other targets, the Share screen's **Deploy** button writes the deployment manifest and hand-off (env vars) but does not push; see NPDev's deployment documentation |
| Run several `npdev dev` loops at once | The Run screen's dev loop is one at a time; The Monitor starts and stops several apps, one runbook each |
| Update itself | Download a newer Manager |
| macOS | Not yet supported |

**The Manager's job is to stop being needed.** It carries you from an empty machine to a running
application, then gets out of the way — the editor takes over for authoring, and everything it
did is a command you could have typed yourself.

---

NPDev Manager · Windows and Linux · Pre-1.0, under active development.
Twenty-four screens, 193 registered commands, ten progress events, eleven machine checks.
