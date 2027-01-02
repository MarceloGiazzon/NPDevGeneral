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
to 0.1 CPU and 512 MB, 2026-12-13 — not measured on the provider itself). Where somebody also woke the
service on the provider itself, both numbers are shown, the provider's first: on Render's free plan with a
Neon database the first visit after a sleep waited 81 to 124 seconds (four wake-ups, 2026-12-16), and the
slower local test stays as the cautious bound. The rule is mechanical: a target
with a `sleepsAfterMin` is labelled so, with the `wakeMeasurement` (and, when measured on the provider, the
`providerWakeMeasurement`) recorded next to it in
`scripts/policy/hosting-targets.json`. `npdev host plan --list-targets`, the note `npdev host plan` and
`npdev host deploy` print, and the Manager's Share screen all say it (`demo`, `wakeSecondsMeasured`,
`wakeProviderSecondsMin`/`Max`, `demoNote` in the JSON). The generated `render.yaml` and `koyeb.yaml` open
with the same lines right under their first line (a demonstration and when it sleeps; the measured wake-up
time; how and when it was measured), written by both emitters in the same words. A target that does not
sleep (`vps`, the tunnels, `shared-ingress`) is not labelled and its manifest gets no such lines.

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
  pointed at **this app's own port**, and the command says so. The app must be running. NPDev starts no
  Caddy; only when a shared ingress of yours already answers on port 443 **and** serves this app does the
  tunnel point there instead (the command says that too, and the link then reaches every app the ingress
  routes, each under `/<app>/`; a generated app's screens load their scripts from the top of the address,
  so under that path only API calls work fully). `npdev host down`/`status` stop it and report what is
  live; a second `share` of the same app is refused while the first is up. `down` forgets the tunnel only
  when its process is really gone; otherwise it exits with an error, keeps the record and says how to close
  it. It never ends a process that is not the tunnel it started.
  Visitors can save and sign in through the link with no setting. A tunnel ends https before the app, so on
  the `dev` profile (the one `_ops/Start-App.ps1` runs) the app believes one forwarded header,
  `X-Forwarded-Proto: https`, and only from a program on the same computer; it does not read the forwarded
  host, prefix or client address. `/actuator/health` answers a visitor with the status only.
  An app built by an older NPDev still refuses saves with `403 Invalid CORS request`: build it again, or
  follow the restart lines `share` prints (they set `SERVER_FORWARD_HEADERS_STRATEGY=framework`).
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
  On Render itself the first visit after a sleep waited 81 to 124 seconds (four wake-ups, 2026-12-16).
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
- **`npdev host deploy --app <dir> --api [--action deploy|status|suspend|resume|destroy] [--repo <url> | --github-repo <name> [--public]] [--workspace <id>] [--region <r>] [--keep-on-failure] [--confirm-name <app>] [--dry-run] [--json]`**
  — the `render-neon` target by the providers' own APIs, with no clicking on their pages (see
  "Render + Neon by API" below). The Manager's **Publish online** screen runs exactly this.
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
| `render-neon` | Accounts on GitHub, Neon and Render, the private repository, the three keys to make and the six values Render asks for, the check from outside | **Run by NPDev on the real providers, 2026-12-14 to 2026-12-16** (online, sign-in, create a record, reload, a 36 minute sleep and a 124 second wake-up) |
| `cloudflare-quick` | Keep the app on this computer; Cloudflare gives it a temporary https address (`npdev host share`); no account, no domain | Cloudflare's own Quick Tunnels page read on 2026-12-25; no recorded real run |
| `cloudflare-named` | Keep the app on this computer behind your own domain on Cloudflare (login, create, `config.yml`, route DNS, run) | Cloudflare's locally-managed tunnel pages read on 2026-12-25; no recorded real run |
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

**The sign-in mode is the app's own.** A plan's `authMode` is what the app was configured with (`auth.mode` in its
`config.json`); to change it, change it there and generate the app again. The same mode is the
default in the generated `docker-compose.yml` and `.env.example`, and it decides what `requiredEnv` asks for:

- `apikey` — `NPDEV_AUTH_APIKEYS`, `source: you`. Nothing ships a key: `.env.example` leaves the line empty and
  Compose refuses to start until you set one. The app refuses a `change-me` key and, under the `prod` profile, a key
  shorter than 24 characters. Make one with `openssl rand -hex 32` (or `npdev host keys --new --app <dir>`) and write
  it as `<key>=tenant:actor:ROLE`.
- `jwt` (accounts with a password) — no API key. `NPDEV_AUTH_JWT_ISSUER`, `NPDEV_AUTH_JWT_AUDIENCE`,
  `NPDEV_AUTH_JWT_PUBLICKEYPATH` and `NPDEV_AUTH_JWT_PRIVATEKEYPATH` come already filled (`source: npdev`). The app
  makes its own signing pair on the first start under `/app/data/jwt`; in Compose that is a named volume, so restarts
  and redeploys keep people signed in. On a target with no persistent disk, every restart makes a new pair and signs
  everyone out.
- `none` — the app has no sign-in, so there is nothing to ask for, and anyone who reaches it can read and change all of
  its data. NPDev asks for a clear yes first: `npdev host check` reports it and `share`/`deploy` refuse until
  `"app-has-no-sign-in"` is in the `acknowledged` list of `host.definition.json`, and Compose refuses to start until
  `.env` says `NPDEV_OPEN_APP=yes` (`npdev host deploy --ssh` writes that line when the acknowledgement is there).

**The app's public address.** OAuth sign-in by AI clients and social sign-in need it. Render, Railway, Fly.io,
Koyeb and Azure name it in their own environment variable, which the app reads by itself; the generated Compose file
uses `https://NPDEV_PUBLIC_HOST`. Set `NPDEV_PUBLIC_BASE_URL` for a custom domain, a tunnel, a server reached by an
IP address, or your own reverse proxy. Without any of these, only a request to `localhost` gets those features: the
`Host` header of a request is never published (the order of trust: `docs/reference/AGENT_ACCESS.md`). API keys and
password sign-in work regardless. A quick tunnel gets a new address every time, so set it after `share` has
printed the address, and start the app again.

**How many proxies are in front.** The login, signup and password-reset throttles take the client address from
`X-Forwarded-For`. By default no proxy is trusted, except one on the same machine as the app. The compose file (its own
Caddy) and the Render and Koyeb settings set `NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS` to `1`, which reads the right-most
entry; behind any other proxy set it yourself, or every visitor shares one limit. If your host puts two or more proxies in front, everybody shares one address and a few dozen failed logins lock out all
users: log one request's header, count the entries your host adds and set `NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS` to
that number (`0` if the app is exposed with no proxy). NPDev has not measured the count for Render or Koyeb.

**`NPDEV_AUTH_MFA_SECRET_KEY` — make it once, keep it.** This is the key that encrypts authenticator-app
(two-step sign-in) secrets at rest: Base64 of exactly 32 random bytes (`docs/CONFIGURATION.md`). Every plan
that somebody other than you can reach lists it as `source: you` (so it is in `_ops/host-plan.json`,
`npdev host explain`, `render.yaml`, `koyeb.yaml` and `.env.<target>.example`), and it is **recommended, not
required**: without it the app still boots, but those secrets are stored unencrypted and the log warns; a value
of any other length stops the app from starting. Make it **once** and keep it with your database backups:

```
openssl rand -base64 32
python -c "import base64,secrets;print(base64.b64encode(secrets.token_bytes(32)).decode())"
```

The first is for macOS and Linux; the second is the same thing for Windows (the guides already use Python).
**Never change it on a later deploy.** A new key cannot read the secrets stored under the old one, so every user
with two-step sign-in would have to enrol again; paste the *same* value each time a host asks for it. Setting
it for the first time later is fine: secrets already stored unencrypted stay readable. `npdev host deploy --ssh`
and `--api` make it and keep it for you (below); on the by-hand paths making it and keeping it is yours.

## Deploying to your own server (rung 4, `vps`)

```
npdev host deploy --app <dir> --ssh me@203.0.113.7 --domain app.example.com --acme-email me@example.com
```

It ships only what the emitted `Dockerfile` needs (`Dockerfile`, `docker-compose.yml`, `deploy/`,
`npdev-generated/` and the built `build/libs/FinalExec-*.jar`; never `data/` or `secrets/`) to
`~/npdev-apps/<appId>/` on the server over plain OpenSSH, then runs `docker compose --profile proxy up
-d --build` there — plus the nightly `backup` sidecar for Postgres, MySQL and SQL Server apps (H2 apps back
themselves up, see `docs/reference/BACKUP_RESTORE.md`). With `--domain`, it finishes by running the
remote checks against `https://<domain>` and prints them like `npdev host check --target`.

What it does for you on the server, and what it leaves alone:

- **The server's `.env` is made once and never overwritten.** It gets a random API key (an API-key app), a random database
  password and a random `NPDEV_AUTH_MFA_SECRET_KEY` (the key that encrypts authenticator-app secrets at rest;
  see `docs/CONFIGURATION.md`). A server whose `.env` is older and has no such key gets one added on the next
  deploy, made on the server and never printed or sent over the connection. Once there it is never replaced:
  a new key could not read the secrets stored under the old one, so **keep `.env` with your database
  backups**. A compose file generated by an older NPDev does not pass that variable to the app, so the deploy also
  writes a small `docker-compose.override.yml` that does; a `docker-compose.override.yml` you wrote yourself is never
  touched, and the deploy tells you which line to add to it.
- **A redeploy replaces the code and keeps the data.** The compose file mounts volumes only on what the app writes
  (database, uploads, logs, `runtime-data/`, `secrets/`), never on the folder that holds the jar; the list is in
  [`DEPLOYMENT.md`](DEPLOYMENT.md#what-survives-a-redeploy).
- **A redeploy dumps the database first.** For Postgres, MySQL and SQL Server apps whose database is running, it runs
  the app's own `deploy/backup.sh` (the dump lands in `backups/`) **before** anything is replaced. If the dump
  fails, the deploy stops with nothing changed. A first deploy has nothing to dump and skips this.
- **The previous app image is kept for a way back.** Before the new one is built, the running app image is
  tagged `npdev-rollback-<appId>:previous`, and the deploy prints the two commands that put it back
  (`docker tag … && docker compose up -d --no-build app`). This returns the code, not the data: if the new
  version changed the database, restore the dump from `backups/` too (`deploy/restore.sh`). A deploy that
  comes up healthy also tags its image `npdev-rollback-<appId>:healthy`; if the app is not healthy when the next
  deploy starts, the way back goes to that version and not to the broken one.
- **A new version that does not come up is taken back out.** After `up`, the deploy waits for the app
  container's healthcheck (`GET /actuator/health`) for up to 300 seconds; set `NPDEV_DEPLOY_HEALTH_TIMEOUT`
  (seconds, at most 600) on the machine you deploy from if your server needs more or less. If it never turns
  healthy, the deploy:
  - keeps the new version's log in `deploy-failed/` (the newest 10);
  - puts the previous image and the previous `docker-compose.yml` back, recreating only the app container
    (the new compose file is kept as `docker-compose.failed.yml`);
  - says whether the previous version is healthy again, and ends with exit code 1.

  **The database is never restored for you**, because that would throw away whatever was written since the
  dump. The new version may have changed it while starting, so the message names the pre-deploy dump and the
  command that restores it (`bash deploy/restore.sh backups/pre-deploy/<file> --yes && docker compose restart
  app`). H2 apps have no pre-deploy dump. On a first deploy there is no previous version to go back to: the
  log is kept, the containers are left as they are, and the deploy says so. A build that fails replaces
  nothing. The folder on the server holds the new version's files either way: fix the problem and deploy again.
- **SQL Server's backups come from the same sidecar** (`BACKUP DATABASE` to a file the sidecar moves into
  `backups/`; the generator's own tests cover its scripts). It has not been run against a real server by
  this command yet — the first real deploy of a SQL Server app is that proof.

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
   without `sudo` (add it to the `docker` group and log in again). The image the VPS deploy uses
   (`Dockerfile`) runs on `eclipse-temurin:21-jre-alpine`, which has an arm64 build. `Dockerfile.build`,
   for hosts that build from a repository, builds with the app's own JDK, and `17-jdk-alpine` exists for
   amd64 only (read in Docker's official image list, 2026-12-16): do not use it on this machine for a Java 17 app.
5. From your machine: `npdev host deploy --app <dir> --ssh <user>@<public-ip> --dry-run` shows what would
   ship and the exact `ssh` command; run it again without `--dry-run`, with `--domain` and
   `--acme-email` once a DNS A record points at the VM.
6. `npdev host check --app <dir> --target https://<domain>` is the outside check.

Oracle reclaims an Always Free instance it considers idle (see the `vps` target's caveats in
`scripts/policy/hosting-targets.json`): a real app that gets visitors is not idle, an empty one may be.

The server's `.env` is created **once**, with a random API key (`NPDEV_AUTH_APIKEYS`, an API-key app) and database
password, plus `NPDEV_PUBLIC_HOST`/`NPDEV_ACME_EMAIL` when given. A copy is saved locally at
`<app>/secrets/deploy-<user@host>.env` (the command prints that path, never the values). Later
deploys never overwrite the server's `.env`: it holds the password the database volume was initialised
with. `--dry-run` prints the files that would ship and the exact `ssh` command and contacts nothing.

## Deploying with no persistent disk

Most free tiers (`render-neon`, `koyeb-tidb`, `render-h2`) have no persistent disk. Two
consequences, both surfaced by `npdev host check`:

- **The super-user key.** By default it is issued on first boot and written to `SUPER_USER_KEY.txt`
  in the app's `secrets` folder — which disappears the moment the container restarts on an ephemeral disk. Supply it instead:
  `npdev.superuser.bootstrap-key-hash` (env `NPDEV_SUPERUSER_BOOTSTRAPKEYHASH`), the SHA-256 hash of
  a key you mint with `npdev admin hash-key` — the app never sees or prints the raw value. See
  `docs/CONFIGURATION.md`'s "ControlPanel Super User key" section for the full property set.
- **Application data**, on a target whose `databaseKind` is `ephemeral` (`render-h2`): everything is
  erased on restart. `npdev host plan` will not let this pass silently — it records the
  acknowledgement in words in `host.definition.json`, and `npdev host check`/the publish gate block
  until it is there.

## Render + Neon: what to know first

What the real run on Render and Neon (2026-12-14 to 2026-12-16) taught, in the order you meet it:

- **A managed database is not created by NPDev.** The app must use the PostgreSQL engine and its
  `db.definition.json` must say `"externallyProvisioned": true` (`database` section): Neon creates the
  database, so NPDev must not try. The engine is fixed when the app is generated; change it, generate again.
- **`npdev host plan/deploy/export` work on the generated app or on the AppGen app folder.** When you pass
  the generated `App` folder, `host.definition.json` is read and written in the definition the build
  report beside it names (`build-app-report.json`, `appFolder`), because that is where the generator reads it.
  Generate the app again after `host plan` so `_ops/host-plan.json` and the manifests pick it up.
- **Neon's console may be tied to Vercel.** If you signed up through Vercel, "New project" is disabled:
  create an organization directly in Neon (Free plan) and make the project there. Choose Postgres 17 when
  the form offers a version: the migration tool inside the app names 17 as the newest it knows, and on
  18 the proof ran with only a warning.
- **Warnings in the first boot log**, none of them a failure of the host:
  - *Flyway: PostgreSQL 18.x is newer than the supported 17* — see above; pick 17.
  - *Two-step sign-in without an encryption key* — set `NPDEV_AUTH_MFA_SECRET_KEY` (Base64 of 32 random
    bytes, `docs/CONFIGURATION.md`) before anyone turns on two-step sign-in, or authenticator secrets
    are stored unencrypted. `npdev host deploy --ssh` and `--api` set it for you; on this by-hand path it is
    yours to set — **once**: the `render-neon` guide's keys step makes it, `render.yaml` asks Render for it, and
    a later deploy keeps the value Render already holds (see "The environment contract" for why it must never change).
  - *The model declares no roles* — any signed-in user reads and writes everything. That is the model, not
    the host; declare roles before the app holds real people's data.
- **Line endings.** The generator writes every text file of `npdev-generated/` with LF, on any machine, before it
  signs the folder (before this, a Windows checkout put CRLF into about 80 of them). The signature hashes
  the raw bytes, so a copy that Git rewrote (`core.autocrlf`) used to fail at boot with "signature
  mismatch"; `host export` also writes `npdev-generated/** -text` into the repository's `.gitattributes`.
  Regenerate an app made before this to get the LF bytes.
- **The port.** Render (and Koyeb) tell the app which port to listen on in `PORT`. `Dockerfile.build`
  passes it on the command line (`--server.port=${PORT:-${SERVER_PORT}}`): an `ENV SERVER_PORT` baked
  into an image outranks `application.properties`, so before this the app listened on its own port
  (8082 in the proof) and Render restarted the deploy once it noticed. The plain `Dockerfile`, for docker
  compose, keeps the port from `SERVER_PORT`.

## Render + Neon by API

`npdev host deploy --app <dir> --api` does by the providers' APIs what the `render-neon` guide has you do by
hand: creates the Neon database, the Render service (always the **free** plan; the command has no way to ask for
another), gives the service the values it needs (the database connection, the two login keys and the key that
encrypts two-step sign-in secrets), waits until `/actuator/health` answers and prints the
address. **Status: proven only against fake servers** that check every request and every answer against the
providers' own OpenAPI documents (frozen in `NPDevCli/tests/fixtures/host_cloud/`); it has not yet been run by
NPDev on real Render, Neon and GitHub accounts, so the by-hand guide above stays the path that was proven. A
real run is the next step (plan item 2.5).

- **The keys come from the environment only**, never from a flag, so they are not on any process listing and
  not in a shell history: `NPDEV_RENDER_API_KEY`, `NPDEV_NEON_API_KEY` and, for the repository path below,
  `NPDEV_GITHUB_TOKEN`. Nothing prints them; error text from a provider is scrubbed of them. The Manager keeps
  them in the operating system's key store and puts them in the child's environment itself.
- **Two ways for the code to reach Render.** *A:* `--repo <https url>` — you made an empty repository; NPDev pushes
  the exported deploy tree to it with the git login already on this computer (a token never goes in the URL or in
  `.git/config`), and refuses a repository that already has commits unless NPDev pushed them. *B:*
  `--github-repo <name>` — NPDev creates the repository with `NPDEV_GITHUB_TOKEN` (a classic token with the
  `repo` scope, plus `delete_repo` if you want `destroy` to remove it); private unless `--public`.
- **`--dry-run` prints the plan and contacts nobody.** A deploy that fails undoes what this run created, in
  reverse order, and says what it could not undo (`--keep-on-failure` leaves it for you to look at). Deploying
  again updates the same service instead of making a second one.
- **`--action status|suspend|resume`** read or change the service; **`--action destroy`** deletes the Render
  service, the Neon project and the repository NPDev made, and refuses until you type the app's name
  (`--confirm-name <app>`): without it, it prints what would go and which parts cannot be restored.
- **What stays on this computer**: `<app>/data/host-cloud-state.json` (ids, addresses and the names — never the values —
  of the variables sent to the service; nothing secret) and
  `<app>/secrets/host-cloud-keys.env` (the app's own login key, super-user key and `NPDEV_CLOUD_MFA_SECRET_KEY`,
  the key that encrypts two-step sign-in secrets; the command never prints them). Each is made once and reused,
  also after a `destroy` and a new deploy. **Keep the file**: it is what gives a re-created app the same key, and a
  new key cannot read secrets stored under the old one. Render keeps a service's variables, so they are sent when the service is
  created and an update does not resend them; a service made before this key existed does not have it, and the
  command says so and names the variable to add on Render's page.
- **For a program**: with `--json`, stdout is one JSON document and the progress lines go to stderr. A refusal is
  `{"ok": false, "error": {"code", "message", "fix", "details"}}` with a stable `code` (for example `NO_TOKEN`,
  `NEEDS_OWNER`, `REPO_NOT_EMPTY`, `NAME_MISMATCH`, `PROVIDER_ERROR`).

## Relationship to `docs/DEPLOYMENT.md`

`DEPLOYMENT.md` stays the reference for the Docker/compose path this repo has always shipped
(`docker-compose.yml`, `Dockerfile`, `deploy/Caddyfile`) — running a FinalApp yourself, on your own
infrastructure. This document is the ladder above that: sharing a running app with someone else, and
the platforms (Render, Koyeb, a VPS) that host it for you. `npdev host deploy`'s manifests build on
the SAME `Dockerfile.build` self-building image `DockerDeploymentEmitter` already emits.
