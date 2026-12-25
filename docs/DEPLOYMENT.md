# Deploying a generated FinalApp (LNCH-7)

**Sharing a running app with someone else, or hosting it on a platform (Render, Koyeb, a VPS)
instead of your own infrastructure?** See [`HOSTING.md`](HOSTING.md) — `npdev host` builds on the
same Docker artifacts this document describes. This document stays the reference for running a
FinalApp yourself, on infrastructure you operate.

Every generated FinalApp ships with a `Dockerfile`, `docker-compose.yml`, `.env.example`, and
`deploy/Caddyfile` at its root (emitted by `DockerDeploymentEmitter`). This is the "run this
outside a Windows dev machine" answer: containerized packaging + orchestration, config entirely
via environment variables, nothing environment-specific baked into the image.

## Two shapes, chosen by the model's `db.definition.json` engine

- **A container-backed engine (`Postgres`, `MySQL` or `SqlServer`)** → the **server** compose: an `app` service + a
  `database` service (`postgres:16-alpine`, `mysql:8.4` or SQL Server 2022 respectively; the service is always named
  `database`), both healthchecked, `app` waiting on `database` before starting. This is the production-grade path —
  the database is a durable, separately-operable service. (MySQL and SqlServer apps also run with the `postgres` JDBC
  storage profile: `SPRING_PROFILES_ACTIVE=prod,postgres`.)
- **`InMemory` / `H2Local` / `H2Server`** → a **standalone** compose: just the `app` service. These
  are dev/test storage engines, embedded in the app process itself — there is nothing to run
  alongside them. To get the server compose, regenerate the app with `db.engine: Postgres` (or `MySQL` / `SqlServer`) in
  `db.definition.json` (and set `databaseName` explicitly — see below).

Which engine supports which capability, and the CI job that proves each claim, is in the generated
[engine support matrix](reference/ENGINE_MATRIX.md).

Both shapes optionally add a `proxy` service (`docker compose --profile proxy up`) — a Caddy
TLS-terminating reverse proxy in front of the app (see `deploy/Caddyfile`). Generated apps never
terminate TLS themselves.

**Only the proxy answers on the network.** The app's own port, the mail catcher, Prometheus, Alertmanager and Grafana
are published on `127.0.0.1`: from another machine use the `proxy` profile, or an SSH tunnel for the monitoring pages.
`APP_BIND=0.0.0.0` in `.env` publishes the app's port on the network, without TLS; set
`NPDEV_CLIENT_ADDRESS_TRUSTED_HOPS=0` with it if no proxy is in front. Grafana (`--profile observability`) has no
default password and does not start until `GRAFANA_ADMIN_PASSWORD` is set in `.env`.

## First run

```powershell
# From the generated FinalApp root (e.g. <sample>/Output/App):
./gradlew.bat bootJar                     # build the jar first -- Docker packages it, doesn't build it
copy .env.example .env                    # then fill in real secrets in .env (never commit it)
docker compose up -d --build
```

Settings that `docker-compose.yml` does not pass to the app go in an optional `.env.app` next to it. Compose reads
that file as well; it needs Docker Compose 2.24 or later. See [CONFIGURATION.md](CONFIGURATION.md#settings-the-compose-file-does-not-pass).

Why the jar is built outside Docker: the original reason was that generated apps depended on
locally-staged NPDev jars (`runtimehost-libs`) and a Docker-internal Gradle build would need that
whole cache copied into the build stage. That is historical since D1 (2026-08-28): the generator
now stages the platform jars inside the app (`libs/npdev-runtime/`), so a Docker-internal build
would work — building outside is kept anyway because it is simpler, faster, and matches how every
other NPDev build step works; Docker's job here is packaging and orchestration, not compilation.

## What survives a redeploy

The image holds the code (`/app/app.jar` and `/app/npdev-generated/`). The compose file mounts storage only on the
directories the app writes, so `docker compose up -d --build` runs the new code on the old data:

| In the container | Kept in | Holds |
|---|---|---|
| `/app/data` | volume `app-data-dir` | the embedded database (H2 apps), imports, saved model-map views, in-app backups |
| `/app/data/files` | volume `npdev-files` | uploaded files |
| `/app/logs` | volume `app-logs` | `app.log` and its rolled segments |
| `/app/runtime-data` | volume `app-runtime-data` | governance and publication records, snapshots taken before a column drop |
| `/app/npdev-external-ai-packs` | volume `app-ai-packs` | packs waiting to be carried to an external AI |
| `/app/secrets` | `./secrets` on the host | the Super User key, signing keys |

A server engine (Postgres, MySQL, SQL Server) keeps its rows in the `dbdata` volume of the `database` service.
Everything else written inside the container is gone when the container is recreated; that includes a metadata or
model hot reload, which the next image replaces. Never add a volume over `/app`: Docker fills a named volume from the
image only while the volume is empty, so the app would keep running the first jar after every later deploy.
If you move a directory by setting (`npdev.filestore.root`, `npdev.imports.dir`, `npdev.backup.dir`,
`npdev.signature.key-dir`), keep it under one of the rows above or add your own volume for it.

## Retrieving the Super User (ControlPanel) key

`SuperUserBootstrapper` auto-issues a credential on first boot (if none is active) and writes the
raw key to `SUPER_USER_KEY.txt` in the directory named by `npdev.superuser.key-file-dir` (default:
the app's `secrets` folder). The generated compose file sets `NPDEV_SUPERUSER_KEYFILEDIR=/app/secrets`
and bind-mounts `./secrets` there, so the key is `/app/secrets/SUPER_USER_KEY.txt` in the
container and `./secrets/SUPER_USER_KEY.txt` on the host (it survives container recreation).
Retrieve it with:

```
cat ./secrets/SUPER_USER_KEY.txt
# or, from inside the running container:
docker compose exec app cat /app/secrets/SUPER_USER_KEY.txt
```

This key opens `/control-panel.html` only; it is not the business-API `X-Api-Key`.

Note: `SuperUserBootstrapper` skips issuing a key entirely when there is no physical database
configured (`InMemory` engine) — Super User credentials require a physical database (`H2Local`, `H2Server`, `Postgres`, `MySQL` or `SqlServer`).
This is existing, correct platform behavior, not a Docker-specific limitation.

## JWT authentication: supplying keys without baking them into the image (REG-9)

`NPDEV_AUTH_MODE=jwt` needs a token **verification** (public) key, and — only if this instance also
**mints** tokens via `POST /api/auth/login` — a **signing** (private) key. Supply both by path via
environment variable so no key material is baked into the image. The sign-in mode in the generated
`docker-compose.yml` and `.env.example` is the app's own (`auth.mode` in its `config.json`), and
`.env` can still change it.

**An app configured with jwt needs nothing here.** Compose gives the four variables working defaults (issuer
`npdev-app`, audience `npdev-runtime`, key files `/app/data/jwt/jwt-public.pem` and `jwt-private-pkcs8.pem`), no API key
is asked for, and on its first start the app makes its own RSA pair there. `/app/data` is a named volume, so the pair
survives restarts and redeploys; removing the volume (`docker compose down -v`) signs everyone out. To use your own
keys, or an issuer elsewhere, set the variables below in `.env`.

**An app configured with API keys** carries the four with empty defaults (commented out in `.env.example` — uncomment
and point them at mounted files):

```
NPDEV_AUTH_MODE=jwt
NPDEV_AUTH_JWT_ISSUER=https://issuer.example.com
NPDEV_AUTH_JWT_AUDIENCE=npdev-runtime
NPDEV_AUTH_JWT_PUBLICKEYPATH=/run/secrets/jwt-public.pem     # verify-only needs ONLY this
NPDEV_AUTH_JWT_PRIVATEKEYPATH=/run/secrets/jwt-private.pem   # add for a full token issuer
```

Mount the key files into the container — e.g. a bind mount or Docker/Compose `secrets:` entry that
lands them at those paths. Two deployment shapes are supported:

- **Verify-only** (e.g. the `external-beta` profile): set only `NPDEV_AUTH_JWT_PUBLICKEYPATH`. The
  app validates externally-issued tokens; `POST /api/auth/login` returns `503
  token_issuance_unavailable`. No private key file is needed anywhere. In an app configured with jwt, write
  `NPDEV_AUTH_JWT_PRIVATEKEYPATH=` with nothing after it, or the default path stays.
- **Full issuer**: set both. The app both mints and validates its own tokens.

**Env-var name gotcha** (identical to `NPDEV_AUTH_APIKEYS`): Spring Boot's relaxed binding strips
hyphens, so `npdev.auth.jwt.private-key-path` binds from `NPDEV_AUTH_JWT_PRIVATEKEYPATH` — **no**
underscore before `KEYPATH`. Use that canonical spelling; the underscore spelling `NPDEV_AUTH_JWT_PRIVATE_KEY_PATH` was
not re-tested for this property (Spring's `@Value` reads may accept it, see `CONFIGURATION.md`).

`StartupValidator` fails fast at boot with a message linking `docs/CONFIGURATION.md#authentication`
if `jwt` mode is active and the public key path (always) or a *set* private key path points at a
file that isn't readable — rather than the old failure modes (an opaque per-request
`jwt_public_key_not_found`, or a raw `NoSuchFileException` deep in `LoginController` bean creation).

## The signing key of the `signature` capability

An app that uses the built-in `signature` capability keeps its Ed25519 key pair in `secrets/signature/`
(`/app/secrets/signature` in the generated compose; override with `npdev.signature.key-dir`), created on the first
`sign`. Deleting that directory makes every signature made before it unverifiable (`UNKNOWN_KEY`), so back it up with
the rest of `secrets/` and never commit it. To rotate, move the current public key `signing-key.pub.pem` to
`secrets/signature/retired/<keyId>.pub.pem` (the `keyId` is in every signature), delete the private key
`signing-key.pem` (a lone half of the pair is refused, not replaced) and restart the app; the next `sign` mints a new
pair, and old signatures keep verifying against the retired public key.

## The certificate of the `signature-x509` adapter

A model that says `"adapter": "signature-x509"` for its `signature` capability signs with an X.509 certificate instead of the
app-local key above. Everything lives in `secrets/signature/` (`/app/secrets/signature` in the generated compose), never in
`model.json`, and `secrets` is spared by regeneration:

- `certificate.pfx`: ONE PKCS#12 file with the signing key, its certificate and, ideally, the chain (an A1 file from your
  certificate authority, or a test one). One certificate per app: an organisation seal, not a signature per person.
- `certificate.pass`: its password (a trailing line break is ignored), or the environment variable `NPDEV_SIGNATURE_PASSWORD`
  (the variable wins). Never in an `application.properties`.
- `trust/`: the roots and intermediates this app trusts (`.crt`, `.cer`, `.pem`, `.der`); empty means only the app's own
  certificate. A root in `trust/icp-brasil/` or `trust/eu/` lets a verdict report the level `ICP_BRASIL_CHAIN` / `EU_QUALIFIED_CHAIN` when
  the certificate also carries the matching statement; `trust/tsa/` holds roots trusted only to vouch for time stamps. NPDev ships
  no roots: download the ones you need from whoever publishes them, and keep them current, because they change over time.

The settings are `npdev.signature.provider` (`pkcs12`), `pkcs12.file`, `pkcs12.password-file`, `trust-dir`, `revocation`
(`off`, `soft` by default, or `hard`), `revocation-cache-dir`, `revocation-timeout-ms`, `timestamp.url` (an RFC 3161 time
stamp authority; blank means none), `timestamp.timeout-ms` and `pdf` (`pades`, the default, or `detached`). A typo in
`revocation`, `timestamp.url` or `pdf` refuses the boot.

What a verdict says: the content is intact, the signer's certificate chains to a root you filed, it was valid and (with the
policy you chose) not revoked, and, when a time stamp authority is configured, when the signature was made. The `level` classifies
the certificate and chain; it is not a legal opinion, and NPDev claims nothing about legal standing or about ICP-Brasil or eIDAS
recognition. Back `secrets/` up with the rest; the `.pfx` expires, and a time stamp is what keeps an older signature checkable.
Do not put a test certificate in production.

## A stable database identity across redeploys

If `db.definition.json`'s `database.databaseName` is left unset, the generator appends a fresh
timestamp to the resolved database name on every regeneration. `DatabaseIdentityStartupValidator`
refuses to start if the database it connects to doesn't match what the model was generated
against ("Configured database is 'X', but connected database is 'Y'"), so an unset `databaseName`
means every regeneration needs a matching new Postgres database. For a stable production identity
across redeploys, set `database.databaseName` explicitly. `.env.example`'s `DB_NAME` default
is generated to match the model's resolved database name either way.

## Object storage (LNCH-14, Postgres-first shape only)

By default the app stores uploaded files via `file-store-inproc` (a local filesystem directory,
`npdev-files:/app/data/files` in the compose file) — fine for a single instance, but not
multi-instance-safe and not externally durable. The `file-store-objectstore` adapter (S3-compatible:
AWS S3, MinIO, Cloudflare R2) is a complete, independently-tested alternative — proven against a
real S3-compatible endpoint in its own Testcontainers suite (`S3ObjectStoreFileStoreAdapterMinioLiveTest`).

To switch a Postgres-engine app to it locally via the optional `objectstore` compose profile — this
bundles LocalStack, a local S3-compatible dev/test emulator, NOT a production object store (see
below for production):

```powershell
docker compose --profile objectstore up -d --build
# LocalStack does not auto-create its bucket -- one-time setup after it is up:
docker compose exec objectstore awslocal s3 mb s3://npdev-files
docker compose restart app   # NPDEV_FILESTORE_PROVIDER=objectstore must be set in .env first
```

For a real cloud provider (AWS S3, R2, ...) or a production object-store deployment instead of the
local LocalStack service, set
`NPDEV_FILESTORE_OBJECTSTORE_ENDPOINT`/`_BUCKET`/`_REGION`/`_ACCESSKEYID`/`_SECRETACCESSKEY` in
`.env` directly and skip the `objectstore` compose profile (no local container needed).

## TLS

The `proxy` profile (`docker compose --profile proxy up -d`) runs Caddy in front of the app. By
default (nothing set) `deploy/Caddyfile` listens on `:443` with `tls internal` — Caddy issues its own
locally-trusted self-signed certificate, so HTTPS termination is provable without owning a domain.

For a real, browser-trusted Let's Encrypt certificate, point a DNS name at the server and set two
lines in `.env` (no edit to the generated Caddyfile, so regeneration never overwrites anything):

```
NPDEV_PUBLIC_HOST=app.example.com
NPDEV_ACME_EMAIL=you@example.com
```

then `docker compose --profile proxy up -d`. Ports 80 and 443 must be reachable from the internet
for the ACME challenge. Set both, or neither.

## Concurrent instances and external databases

**As of R9.3, migration is a real lock, not detect-and-refuse.** Two instances booting concurrently
against the same database **serialize** on the migration mutex rather than one of them being killed:
Postgres/MySQL/SQL Server take the engine's own session advisory lock; H2 takes a row lock in a
dedicated schema Flyway never inspects. Both are connection-scoped, so a crashed holder releases
automatically the instant its socket dies — no lease, no heartbeat, no operator step. A boot that
waits out its configured budget (`npdev.schema.lock.waitSeconds`, extended automatically while
`npdev_schema_history` shows the holder genuinely still progressing — see
`docs/SCHEMA_EVOLUTION.md#collision-detection`) refuses loudly, naming the holder and its last
recorded activity, rather than interleaving migrations.

**The production answer for a real multi-instance rolling deploy is `npdev.schema.lifecycle.mode=
MIGRATE_ONLY`** (`Migrate-Only.ps1` / `Build-NpdevApp.ps1 -MigrateOnly`, REG-200): run it once, as a
one-shot job (a K8s init/Job container, a CI deploy step), before ANY serving instance boots. With
migration ordered ahead of every instance this way, no two instances ever contend the lock in the
first place — see `docs/SCHEMA_EVOLUTION.md#collision-detection` for the exact mechanism, the manual
display-only escape hatch for a crashed holder's claim row (`POST
/api/admin/schema-migration/clear-claim`), and the one honest remaining limitation (the human-readable
claim/history row is not recorded on a genuinely virgin database's first-ever boot — narrow, named,
and made unreachable by `MIGRATE_ONLY` in a correctly-ordered deployment).

If your database schema is managed outside NPDev (a pre-existing legacy system, or an operator running
the DDL by hand), declare `schemaLifecycle.ownership: "ExternallyManaged"` in `db.definition.json` —
NPDev then issues zero schema DDL against it and only verifies compatibility at boot. See
`docs/SCHEMA_EVOLUTION.md#external-unmanaged-database`.

## The `prod` Spring profile (R7 Stage B, SEC-1)

`SPRING_PROFILES_ACTIVE` above defaults to `prod` (or `prod,postgres` for a Postgres-engine app),
backed by `application-prod.properties` — deliberately minimal: it does not seed a storage mode (the storage mode is baked at generation into
`application-npdev-db.properties`; see `docs/CONFIGURATION.md#mode-and-profile-contract`) and does not seed an admin API key
(neither does `application-dev.yml` any more — T1/C2 removed its known `api-dev`/`dev-key` pair). In API-key mode startup
refuses to proceed until `NPDEV_AUTH_APIKEYS` is supplied — the compose file already enforces that
(`${NPDEV_AUTH_APIKEYS:?NPDEV_AUTH_APIKEYS must be set in .env}`), and `.env.example` ships the line empty. Make your own
with `openssl rand -hex 32` and write it as `<key>=prod:deploy:ADMIN`. The app also refuses a `change-me` key in every
profile and, under `prod`, a key shorter than 24 characters. An app configured with jwt asks for no API key.

## Known gaps (deliberately out of scope for LNCH-7)

- **Backup/restore**: see [`reference/BACKUP_RESTORE.md`](reference/BACKUP_RESTORE.md) (compose `backup` profile for Postgres/MySQL, nightly in-app backup for H2).
- **CI-driven image publishing**: this doc covers building/running locally; a registry-push
  pipeline is not part of LNCH-7.
- **`docs/CONFIGURATION.md`** (referenced by `StartupValidator`'s config-error messages, e.g.
  `#mode-and-profile-contract`, `#postgres-mode-required-variables`) now exists — this line
  originally flagged it as missing; it was written after this doc and the cross-reference is
  current as of R7 Stage B.
