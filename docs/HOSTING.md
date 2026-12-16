# Hosting a generated app (HOST-1)

`npdev host` takes a generated app from private (only you can reach it) to hosted for real users,
in five rungs. Every rung is a real, usable stopping point — you do not have to climb to rung 4.

| Rung | What it means | Typical target |
|---|---|---|
| 0 | Private — nobody but you can reach it | (default; nothing to do) |
| 1 | Shared by link — a tunnel; the address changes each time you open one | `cloudflared`, `ngrok` |
| 2 | Permanent address, your own box — a domain you point at this machine | `shared-ingress` (this box's own Caddy) |
| 3 | External free tier — a managed platform, usually with real constraints (sleep, no persistent disk). **A demonstration, not production**: every target here sleeps | `render-neon`, `koyeb-tidb`, `render-h2` |
| 4 | External paid host — no sleep, no cold starts, you administer the machine | `vps` |

Full target facts (required engine, memory ceiling, sleep behaviour, persistent disk, caveats) live
in `scripts/policy/hosting-targets.json` — read that file, or run `npdev host plan`, rather than
trusting a table here to stay current.

Those facts are claims about each provider, so every target carries a `verification` block: the
date someone last read the provider's own pages (`checkedAt`), which pages (`sources`), which fields
that covered (`verified`) and which nobody has confirmed (`unverified`). `npdev host plan
--list-targets` shows it per target, and choosing a target prints a note when its facts were never
checked, are more than 60 days old, or include unconfirmed ones. A target still showing "never
checked" is a claim to confirm before you rely on it, not a measured fact. `needsCard` is `true` or
`false` once someone has read the provider's page, and `null` while nobody has.

**A target that sleeps is a demonstration.** The first visit after a sleep waits for the whole boot, and
at the free tier's 0.1 CPU that boot was measured at about 4 minutes (247 s, one run in a container limited
to 0.1 CPU and 512 MB, 2026-12-13 — not measured on the provider itself). The rule is mechanical: a target
with a `sleepsAfterMin` is labelled so, with the `wakeMeasurement` recorded next to it in
`scripts/policy/hosting-targets.json`. `npdev host plan --list-targets`, the note `npdev host plan` and
`npdev host deploy` print, and the Manager's Share screen all say it (`demo`, `wakeSecondsMeasured`,
`demoNote` in the JSON). The generated `render.yaml` and `koyeb.yaml` open with the same three lines
right under their first line (a demonstration and when it sleeps; the measured wake-up time; how and when
it was measured), written by both emitters in the same words. A target that does not sleep (`vps`,
the tunnels, `shared-ingress`) is not labelled and its manifest gets no such lines.

## The verbs

- **`npdev host plan --app <dir>`** — author `host.definition.json`: which rung, which target, who
  may reach it. Interactive by default (`--yes --rung N [--target ID]` to script it). Reads
  `_ops/resolved-db-plan.json` first and refuses — writing nothing — if the app has not been
  generated yet, or if the chosen target's required engine does not match this app's (the engine is
  baked in at generation time; no environment variable changes it).
- **`npdev host check --app <dir> [--fix]`** — the check catalogue: what would a real user hit
  right now (one of the checks, `secrets-not-in-git`, stops your keys reaching a Git repository: the
  folder's `.gitignore` must keep `secrets/`, `data/`, `logs/`, the `.env` files and
  `SUPER_USER_KEY.txt` out, and `--fix` adds whatever is missing). Every non-`ok` row states the consequence before the property. `--fix` repairs whatever
  can be repaired unattended, then re-runs the checks so the output is the new state.
- **`npdev host check --app <dir> --target <url>`** — the same idea against a URL you have already deployed (`--app` is required by the CLI even with `--target`):
  reachability, TLS, whether forwarded headers actually work end to end, whether health details
  leak, whether auth rejects an unkeyed call. `unknown` is a valid answer here — a fact this command
  cannot see from outside is reported as unknown, never guessed.
- **`npdev host explain --app <dir>`** — the provenance table: every hosting-relevant setting, its
  value now, where it came from (`npdev` resolved it, or `you` must supply it), and what breaks if
  it is wrong. Terminal-only twin of the generated `static/hosting.html` screen.
- **`npdev host share --app <dir> [--provider cloudflared|ngrok]`** — preflight, then a tunnel
  pointed at the **shared ingress** (not at this one app), so one tunnel serves every healthy app on
  this box. `npdev host down`/`status` stop it and report what is live.
- **`npdev host keys --app <dir> [--new] [--superuser]`** — list the API keys this app accepts
  (masked), mint a new one, or surface the ControlPanel super-user key.
- **`npdev host deploy --app <dir>`** — writes the deployment manifest for the app's target
  (`render.yaml`/`koyeb.yaml` + `.env.<target>.example`). Refuses — writing nothing — on an
  engine/target mismatch, naming the three fix steps. On success, prints the split: which variables
  NPDev already resolved, and which the operator must supply.
  On Render the manifest asks for the `free` plan (the target's `renderPlan` in
  `scripts/policy/hosting-targets.json`); Render's own default, `starter`, is paid.
  `koyeb.yaml` is different: Koyeb's documentation names no such file that it reads from a repository
  (checked 2026-12-13), so it is NPDev's reference sheet of the values to type into Koyeb's control panel
  or to pass to `koyeb app init`, and its first lines say so.
  On the free-tier targets (`render-neon`, `render-h2`, `koyeb-tidb`) the plan also sets
  `JAVA_TOOL_OPTIONS` (the target's `jvmOptions`): the Dockerfile's own options plus
  `-XX:TieredStopAtLevel=1`, because a free host gives 0.1 CPU and the JVM's start-up is CPU-bound
  there. Measured in a container limited to 0.1 CPU and 512 MB: the app answered after about 4
  minutes and used about 240 MB (one run, 2026-12-13); a wake-up from sleep pays that boot again.
  The value replaces the Dockerfile's, so it repeats the Dockerfile's options. A VPS and the tunnels
  keep the Dockerfile's default.
- **`npdev host export --app <dir> --out <folder>`** — for the targets that build from a Git
  repository (`render-neon`, `koyeb-tidb`, `render-h2`): writes a clean deploy tree into `<folder>`
  — the Gradle files and wrapper, `src/`, `libs/npdev-runtime/`, `npdev-generated/`,
  `Dockerfile.build`, the target's manifest and its own `.gitignore` — and nothing secret. Make the
  repository from **that folder**, not from the app folder: the app folder's `.gitignore` leaves out
  `libs/` and `npdev-generated/`, which the host's build needs, so a repository made straight from it
  cannot build. The copy is an allowlist, so `secrets/`, `data/`, `logs/`, `_ops/`, the `.env` files
  and `SUPER_USER_KEY.txt` are never in it. Run it again after a regeneration over the same folder: it
  refreshes the files and leaves `.git` alone. Same refusals as `deploy`; use a private repository.
- **`npdev host deploy --app <dir> --ssh user@host [--domain d --acme-email e] [--dry-run]`** — the
  `vps` target in one command: ships the built app to your own Linux server and starts it behind
  HTTPS (see "Deploying to your own server" below). No `npdev host plan` step needed.
- **`npdev host guide [--app <dir>] [--guide <id or target>] [--lang en|pt] [--text|--json] [--list]`** —
  the step-by-step way to put the app online: create the accounts and deploy to an external host, or
  keep the app on this computer and open it with a Cloudflare tunnel. By default it writes one
  self-contained page (English and Portuguese, a language switch, a copy button on every command)
  into the app's `_ops/` and opens it in the browser; `--text` prints it in the terminal, `--json`
  gives it to a program, `--list` names the guides. With `--app` it fills in that app's own paths and
  port, and when no guide is named it picks the one for the target `host.definition.json` chose. See
  "Step-by-step guides" below.

## Step-by-step guides

`npdev host guide --list` shows them; the Manager shows the same ones in its Share screen ("Step-by-step
guide for ..." under the ladder, and "All step-by-step guides"), in the Manager's language.

| Guide | What it covers | How far NPDev has taken it |
|---|---|---|
| `render-neon` | Accounts on GitHub, Neon and Render, the private repository, the five values Render asks for, the check from outside | **Run by NPDev on the real providers, 2026-12-14** (online, sign-in, create a record, reload, a 36 minute sleep and a 124 second wake-up) |
| `cloudflare-quick` | Keep the app on this computer; Cloudflare gives it a temporary https address (`npdev host share`); no account, no domain | Cloudflare's own Quick Tunnels page read on 2026-12-16; no recorded real run |
| `cloudflare-named` | Keep the app on this computer behind your own domain on Cloudflare (login, create, `config.yml`, route DNS, run) | Cloudflare's locally-managed tunnel pages read on 2026-12-16; no recorded real run |
| `generic-<target>` | Any other target (ngrok, shared ingress, Koyeb, Render + H2, VPS): only NPDev's own commands and the provider's pages NPDev read | Built from `hosting-targets.json`; says on its first lines that NPDev has not run it |

The guides are data, not code: `scripts/policy/hosting-guides.json`, every text in English and
Portuguese. The CLI and the Manager only render them (`NPDevCli/npdev_host_guide.py`; the Manager gets
them inside `npdev host plan --list-targets --json`). A guide may say `proven` only where a real run is
recorded, and the tests refuse a text missing in either language, a link that is not https, and
anything shaped like a secret. A new guide means a new entry there, nothing else. Two things to know when
you follow one: Cloudflare's Zero Trust sign-up page says it asks for payment details even on the Free
plan (a named tunnel needs a domain, which also costs money, so the quick tunnel is the card-free path),
and a free host that sleeps is a demonstration, not a place for real work.

## The three files

| File | Who writes it | Where | Survives regeneration |
|---|---|---|---|
| `host.definition.json` | you, via `npdev host plan` | the app **definition** directory, beside `db.definition.json` | yes — never inside the generated app |
| `_ops/host-plan.json` | the generator, every run | inside the generated app | no, and it must not be hand-edited — it is derived |
| `data/host-state.json` | `npdev host share`/`down` | inside the generated app | yes — `data/` is one of the three directories regeneration spares |

`host.definition.json` is the analogue of `db.definition.json`: decisions only. `_ops/host-plan.json`
is the analogue of `_ops/resolved-db-plan.json`: decisions merged with resolved facts (engine, port,
the full `requiredEnv` contract) — every hosting artifact and `npdev host check` read this file and
nothing else.

## The environment contract

`requiredEnv` (in `_ops/host-plan.json`, and what `npdev host explain`/`deploy` print) names every
variable a given hosting shape needs, and for each: a concrete value when NPDev already resolved it
(`source: npdev`), or `null` when an operator must supply it (`source: you`). Two variables move as
a pair and must agree, or `StartupValidator` refuses to boot naming the missing side:

```
SPRING_PROFILES_ACTIVE=prod,postgres     # selects which properties file loads
NPDEV_RUNTIME_MODE=postgres              # selects which adapter beans wire
```

Both are resolved automatically from the app's baked-in engine — never hand-set unless you know
why. Environment variable names strip the hyphen from their property name; the canonical
spelling the generated files use is the hyphen-stripped one (`npdev.auth.api-keys` → `NPDEV_AUTH_APIKEYS`); plain `@Value` reads
also resolve the underscore spelling for this property (`NPDEV_AUTH_API_KEYS`), see `docs/CONFIGURATION.md`.

## Deploying to your own server (rung 4, `vps`)

```
npdev host deploy --app <dir> --ssh me@203.0.113.7 --domain app.example.com --acme-email me@example.com
```

It ships only what the emitted `Dockerfile` needs (`Dockerfile`, `docker-compose.yml`, `deploy/`,
`npdev-generated/` and the built `build/libs/FinalExec-*.jar`; never `data/` or `secrets/`) to
`~/npdev-apps/<appId>/` on the server over plain OpenSSH, then runs `docker compose --profile proxy up
-d --build` there — plus the nightly `backup` sidecar for Postgres and MySQL apps (H2 apps back
themselves up, see `docs/reference/BACKUP_RESTORE.md`). With `--domain`, it finishes by running the
remote checks against `https://<domain>` and prints them like `npdev host check --target`.

Prerequisites:

- the app is built (`_ops/Build-FinalApp.ps1`), so `build/libs/` holds the jar;
- the server has Docker with Compose v2, and you can `ssh user@host` with a key (the command uses
  `BatchMode`, so a password prompt fails fast instead of hanging);
- for `--domain`: a DNS A record pointing at the server, and ports 80 and 443 open to the internet
  (Caddy obtains the Let's Encrypt certificate itself; `--domain` and `--acme-email` go together).
  Without them the proxy serves a self-signed certificate on :443.

### First time on an Oracle Cloud Always Free VM

The free Ampere A1 allowance (2 OCPU, 12 GB in total, ARM64) is the always-on host this rung was designed
around. The steps below come from Oracle's and Docker's own pages, read on 2026-12-13
([Oracle: enabling network traffic to Ubuntu images](https://blogs.oracle.com/developers/enabling-network-traffic-to-ubuntu-images-in-oracle-cloud-infrastructure),
[Oracle: create a web server on a compute instance](https://docs.oracle.com/en/learn/lab_compute_instance/index.html),
[Docker: install Docker Engine on Ubuntu](https://docs.docker.com/engine/install/ubuntu/)).
**They have not been run on a real VM yet**: the first real deploy is the proof (hosting plan, step 5), and
whatever it finds replaces this text.

1. Create the instance on the Ampere A1 shape with an Ubuntu image and your SSH public key, then
   `ssh <user>@<public-ip>` once by hand to accept the host key.
2. **Open the cloud network.** Add ingress rules for TCP 80 and 443 (source `0.0.0.0/0`) to the security
   list or network security group of the instance's subnet.
3. **Open the machine's own firewall.** Ubuntu images on Oracle do not use UFW: the ports are opened in
   `iptables` (`/etc/iptables/rules.v4`), and the default rules end with a REJECT, so a new ACCEPT rule
   placed after it is ignored. Put the 80 and 443 rules above it and make them persistent. Both layers
   must allow the traffic; the error from a blocked one ("no route to host") does not say which.
4. **Install Docker Engine and the Compose plugin** from Docker's apt repository (it picks the arm64
   packages by itself), removing a distribution `docker.io` first if there is one, and check
   `docker compose version`. The user that runs `npdev host deploy --ssh` must be able to run `docker`
   without `sudo` (add it to the `docker` group and log in again).
5. From your machine: `npdev host deploy --app <dir> --ssh <user>@<public-ip> --dry-run` shows what would
   ship and the exact `ssh` command; run it again without `--dry-run`, with `--domain` and
   `--acme-email` once a DNS A record points at the VM.
6. `npdev host check --app <dir> --target https://<domain>` is the outside check.

Oracle reclaims an Always Free instance it considers idle (see the `vps` target's caveats in
`scripts/policy/hosting-targets.json`): a real app that gets visitors is not idle, an empty one may be.

The server's `.env` is created **once**, with a random API key (`NPDEV_AUTH_APIKEYS`) and database
password, plus `NPDEV_PUBLIC_HOST`/`NPDEV_ACME_EMAIL` when given. A copy is saved locally at
`<app>/secrets/deploy-<user@host>.env` (the command prints that path, never the values). Later
deploys never overwrite the server's `.env`: it holds the password the database volume was initialised
with. `--dry-run` prints the files that would ship and the exact `ssh` command and contacts nothing.

## Deploying with no persistent disk

Most free tiers (`render-neon`, `koyeb-tidb`, `render-h2`) have no persistent disk. Two
consequences, both surfaced by `npdev host check`:

- **The super-user key.** By default it is issued on first boot and written to `SUPER_USER_KEY.txt`
  — which disappears the moment the container restarts on an ephemeral disk. Supply it instead:
  `npdev.superuser.bootstrap-key-hash` (env `NPDEV_SUPERUSER_BOOTSTRAPKEYHASH`), the SHA-256 hash of
  a key you mint with `npdev admin hash-key` — the app never sees or prints the raw value. See
  `docs/CONFIGURATION.md`'s "ControlPanel Super User key" section for the full property set.
- **Application data**, on a target whose `databaseKind` is `ephemeral` (`render-h2`): everything is
  erased on restart. `npdev host plan` will not let this pass silently — it records the
  acknowledgement in words in `host.definition.json`, and `npdev host check`/the publish gate block
  until it is there.

## Relationship to `docs/DEPLOYMENT.md`

`DEPLOYMENT.md` stays the reference for the Docker/compose path this repo has always shipped
(`docker-compose.yml`, `Dockerfile`, `deploy/Caddyfile`) — running a FinalApp yourself, on your own
infrastructure. This document is the ladder above that: sharing a running app with someone else, and
the platforms (Render, Koyeb, a VPS) that host it for you. `npdev host deploy`'s manifests build on
the SAME `Dockerfile.build` self-building image `DockerDeploymentEmitter` already emits.
