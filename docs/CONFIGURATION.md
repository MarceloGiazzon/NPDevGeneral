# Configuration reference (LNCH-22)

Every generated FinalApp validates its own configuration at startup
(`StartupValidator`/`DatabaseIdentityStartupValidator`/`StrictExecutionValidator`) and fails fast
with a message pointing at this document if something's missing or contradictory. **The section
headings below use the exact anchor IDs those error messages link to** — do not rename them.

## Mode-and-profile contract

Two related but genuinely separate knobs control what a generated app does at runtime — mixing
them up is the single most common startup failure:

- **`npdev.runtime.mode`** (`inproc` | `postgres`, default `inproc`) — checked by
  `StartupValidator`. Must agree with whether the Spring profile `postgres` is active: setting
  `npdev.runtime.mode=postgres` without activating the `postgres` Spring profile (or vice versa)
  fails startup immediately with a message telling you which side is missing. These are
  deliberately independent knobs (the Spring profile selects which `application-*.properties`
  file loads; `runtime.mode` selects which adapter beans get wired) — the platform is checking
  that you set both consistently, not deriving one from the other.
- **`npdev.storage.mode`** (`in-memory` | `jdbc`, default `in-memory`) — a separate switch
  (`NpdevRuntimeModeConfig`) that picks each adapter bean (event store, flow-instance store,
  audit log, concept store, trace store, etc.). Not directly validated against
  `npdev.runtime.mode`, but in practice a Postgres deployment needs both `npdev.runtime.mode=
  postgres` and `npdev.storage.mode=jdbc` set together.
- **`npdev.database.engine`** — baked in at *generation* time from the model's `db.definition.json`
  (`InMemory`/`H2Local`/`H2Server`/`Postgres`/`MySQL`/`SqlServer`), not swappable via environment variables at
  runtime. `npdev.runtime.mode=postgres` names the JDBC storage mode, not the engine, so it is also the correct value for
  MySQL and SqlServer apps (the generated compose sets `NPDEV_RUNTIME_MODE: postgres` for every container engine). Setting
  it against an app generated with an embedded engine (`InMemory`/`H2*`) will still fail — there's no
  server DataSource bean to satisfy it, regardless of what's in your `.env`.

**Gotcha: environment-variable name mangling — narrower than it first looks (REG-154).** Spring
Boot's relaxed env-var binding strips hyphens from property names, so `npdev.auth.api-keys` binds
from `NPDEV_AUTH_APIKEYS`. The generated `docker-compose.yml`/`.env.example` use exactly this
canonical form, so treat it as the one to set. **This note used to claim the more intuitive
`NPDEV_AUTH_API_KEYS` (underscore before `KEYS`) "silently no-ops" — tested directly against a
running app (Windows/PowerShell, Java 17) on 2026-08-13 and found FALSE for this property: both
spellings correctly override the default.** Likely mechanism (not independently verified against
Spring Framework source): `npdev.auth.api-keys` is read via a plain `@Value("${npdev.auth.
api-keys:}")`, not a `@ConfigurationProperties` binding, and the underlying
`SystemEnvironmentPropertySource` tries several name transformations on its own, independently of
the documented relaxed-binding rule. Not re-checked on Linux, so a real platform-specific gap for
THIS property can't be fully ruled out — and other hyphenated `npdev.*` properties (e.g. the JWT
key-path ones below) have not been re-tested at all, so treat their own "silently no-ops" claims as
still standing until someone checks. When in doubt, check the generated `docker-compose.yml` for
the exact env var name the platform itself uses, and prefer it regardless of which spelling
happens to also work.

## Request-and-runtime safety limits

All default to a sane value and must be `> 0` if you override them (`StartupValidator`):

| Property | Default | What it limits |
|---|---|---|
| `npdev.api.max-body-bytes` | `262144` | Max HTTP request body size accepted. |
| `npdev.api.max-json-depth` | `128` | Max nesting depth of a JSON request body. |
| `npdev.capability.circuit.open-after-failures` | `5` | Failures before a capability's circuit breaker opens. |
| `npdev.capability.circuit.open-seconds` | `30` | How long an open circuit stays open before retrying. |
| `npdev.capability.bulkhead.max-concurrent-default` | `8` | Max concurrent in-flight calls per capability. |
| `npdev.capability.idempotency.max-bytes` | `16384` | Max stored size of an idempotency-key response body. |

## Scheduler settings

Only checked when `npdev.scheduler.enabled` (default `true`) — see `docs/reference/SCHEDULED_FLOWS.md` for
what a scheduled flow actually does.

| Property | Default | Notes |
|---|---|---|
| `npdev.scheduler.enabled` | `true` | Set `false` to disable cron-triggered flows entirely. |
| `npdev.scheduler.batch-limit` | falls back to `npdev.resume.limit`, then `1000` | Must be `> 0` when the scheduler is enabled. |
| `npdev.scheduler.tick-millis` | falls back to `npdev.resume.pollMs`, then `2000` | Must be `> 0` when the scheduler is enabled. |

The scheduler also hard-requires a real `EventStore` and `FlowInstanceStore` bean (not the
`FlowInstanceStore.noop()` stub) — this normally follows automatically from `npdev.storage.mode`,
not something you set directly.

## Authentication

Only checked when `npdev.auth.enabled` (default `true`).

- **`npdev.auth.mode`** (`apikey` | `jwt`, default `apikey`). `defaults.auth.mode: none` in the app's config is written as
  `npdev.auth.enabled=false`: no sign-in and one tenant (`npdev.tenant.default-id`).

### `apikey` mode

- **`npdev.auth.api-keys`** — required, must contain at least one mapping. The canonical environment
  variable is `NPDEV_AUTH_APIKEYS` (see the gotcha above — `NPDEV_AUTH_API_KEYS` also works for this
  specific property, but prefer the canonical form).

  **A key anybody can guess is refused at startup:** `change-me`, or anything that starts with it, in every profile;
  and under the `prod` profile any key shorter than 24 characters. Make one with `openssl rand -hex 32` (or
  `npdev host keys --new --app <dir>`). The short keys in the example below are for `dev` only.

  **Grammar:** entries are separated by `;`, each is `apiKey=tenant:actor[:ROLE[|ROLE…]]`.

  | Part | Required | What it sets |
  |---|---|---|
  | `apiKey` | yes | The value the caller sends in the `X-Api-Key` header — everything before the first `=`. |
  | `tenant` | yes | The tenant the request runs in. |
  | `actor` | yes | The caller's id: it becomes `$user.id` in row-level rules (`access.read` / `access.write`, see [ROW_LEVEL_AUTHORIZATION.md](reference/ROW_LEVEL_AUTHORIZATION.md)) and the actor on audit and trace rows. Give each person their own key and actor. |
  | `ROLE`s | no | `\|`-separated, matched case-insensitively against the model's roles. Omitted = the single role `USER`. |

  ```text
  NPDEV_AUTH_APIKEYS=admin-key=dev:admin:ADMIN;emp-key=dev:emp:EMPLOYEE;appr-key=dev:appr:LEAVE_APPROVER|EMPLOYEE;plain-key=dev:plain
  ```

  **An entry with fewer than two `:`-parts is dropped, not rejected.** `key=ADMIN` or `key=tenant`
  (the shape this page used to describe) parses to nothing, and a caller presenting that key gets
  `401 invalid_api_key`. If not one entry parses, startup fails with a message naming the expected
  shape (it never prints the key). If only some do, the app boots and logs at WARN, once at startup,
  how many entries were ignored. `StartupValidator` and the request filter share one parser,
  `com.npdev.kernel.ports.ApiKeyMappings`.

  Credentials of tenants onboarded at runtime are looked up only after these static mappings miss, so
  they need no entry here. When the built-in identity pack holds an active user for
  the (tenant, actor) with role assignments, those stored roles replace the roles written in the
  mapping; with no such user the mapping's roles stand (which is how the very first `ADMIN`
  bootstraps).

### `jwt` mode

`jwt` mode has **two legitimate deployment shapes**, and which keys you need depends on which:

- **Full issuer** — this instance both *mints* its own tokens (via `POST /api/auth/login`) and
  *validates* them. Needs **both** the private (signing) and public (verification) key.
- **Verify-only** — this instance only *validates* externally-issued tokens (e.g. from a central
  identity provider) and never mints its own. The `external-beta` profile is exactly this. Needs
  **only the public key**; the login endpoint returns `503 token_issuance_unavailable` if called.

| Property | Required by | Startup validation (REG-9, 2026-07-21) |
|---|---|---|
| `npdev.auth.jwt.issuer` | token verification (`JwtBearerAuthFilter`) | Required in jwt mode; placeholder-rejected. |
| `npdev.auth.jwt.audience` | token verification | Required in jwt mode; placeholder-rejected. |
| `npdev.auth.jwt.public-key-path` | token verification (both shapes) | Required; placeholder-rejected; **the key file must actually be readable** or startup fails fast with a `#authentication`-linked message (was: opaque per-request `jwt_public_key_not_found`). |
| `npdev.auth.jwt.private-key-path` | token *signing* (`LoginController`) | **Optional** — blank = verify-only. If set, the file **must be readable** or startup fails fast with a `#authentication`-linked message. (Before REG-9 a set-but-missing path crashed the whole context with a raw Spring placeholder / `NoSuchFileException` at bean creation; a blank path *also* crashed, making verify-only impossible.) |
| `npdev.auth.jwt.expiry-seconds` | token signing | No (defaults to `28800`, i.e. 8 hours) |
| `npdev.auth.jwt.reject-tokens-without-tv-after` | token revocation (both claim→context paths) | **Optional (default off).** An ISO-8601 instant (e.g. `2026-08-01T00:00:00Z`); once reached, legacy JWTs carrying **no `tv` (token-version) claim** are rejected. Set it to `≥ max token lifetime` after the `tv` feature shipped, so no legitimate tv-less token can still exist. Unset/blank = today's lenient behavior. A malformed value fails startup fast. (REG-23) |

**Local defaults.** Outside the `prod` profile an app with none of these set still starts and signs its own tokens:
issuer `npdev-app`, audience `npdev-runtime`, and the key pair `secrets/jwt/jwt-public.pem` and
`secrets/jwt/jwt-private-pkcs8.pem` in the app's folder. Any value you set wins, and a private key path set blank stays
verify-only. When both paths are set and neither file exists, the app makes the pair, on every profile; when only one
exists, startup fails.

**The first administrator.** When nobody has an account yet, an app started with the `dev` or `trial` profile makes the
user `admin` with a random password and writes both to `secrets/FIRST_ADMIN.txt`. It needs the identity pack, a private
key and a database that outlives the run. Everywhere else, create the first administrator in `/control-panel.html` with
the Super User key. Both ways give the role `ADMIN` and, when the setting `security.superUserRole` names another role,
that role too.

| Property | Default | Meaning |
|---|---|---|
| `npdev.auth.first-admin.enabled` | unset: on with `dev` or `trial`, off when `prod` is active | `true` turns it on for any profile (the other conditions still apply); any other value turns it off. |

`StartupValidator` also rejects obviously-placeholder values for `issuer`/`audience`/
`public-key-path` — anything containing `example.com`, `your-auth-provider`, `changeme`,
`change-me`, `replace-me`, `set-me`, `<`, or `todo` is treated as "you forgot to fill this in,"
not a real value.

**Supplying keys by environment variable (no key file baked into the image).** The generated
Docker Compose / `.env.example` expose the key paths as env vars so a container can mount its keys
as secrets. Mind the **same relaxed-binding hyphen-stripping** as `NPDEV_AUTH_APIKEYS`: the
property `npdev.auth.jwt.private-key-path` binds from `NPDEV_AUTH_JWT_PRIVATEKEYPATH` (hyphens
removed — **no** underscore before `KEYPATH`), *not* the intuitive `NPDEV_AUTH_JWT_PRIVATE_KEY_PATH`
(not re-tested for this property — plain `@Value` reads may accept it too, as they do for `NPDEV_AUTH_API_KEYS`). Likewise `NPDEV_AUTH_JWT_PUBLICKEYPATH`. `issuer`/`audience` have no
internal hyphens, so `NPDEV_AUTH_JWT_ISSUER` / `NPDEV_AUTH_JWT_AUDIENCE` bind as written.

| Property | Environment variable |
|---|---|
| `npdev.auth.jwt.issuer` | `NPDEV_AUTH_JWT_ISSUER` |
| `npdev.auth.jwt.audience` | `NPDEV_AUTH_JWT_AUDIENCE` |
| `npdev.auth.jwt.public-key-path` | `NPDEV_AUTH_JWT_PUBLICKEYPATH` |
| `npdev.auth.jwt.reject-tokens-without-tv-after` | `NPDEV_AUTH_JWT_REJECTTOKENSWITHOUTTVAFTER` |
| `npdev.auth.jwt.private-key-path` | `NPDEV_AUTH_JWT_PRIVATEKEYPATH` |

Login also needs to know which table/columns hold credentials (defaults match the identity pack's
own schema, override only if you're bonding to a differently-named concept — see
`docs/reference/PASSWORD_RESET.md`):

| Property | Default |
|---|---|
| `npdev.auth.login.credential-table` | `usuarios` |
| `npdev.auth.login.credential-user-id-column` | `user_id` |
| `npdev.auth.login.credential-password-column` | `senha_hash` |

Two-step sign-in (authenticator app, identity pack 1.3.0+, `identity::UserMfa`):

| Property | Environment variable | Meaning |
|---|---|---|
| `npdev.auth.mfa.secret-key` | `NPDEV_AUTH_MFA_SECRET_KEY` | **Optional but recommended.** Base64 of exactly 32 random bytes; encrypts each user's authenticator secret at rest (AES-256-GCM). Unset = secrets are stored unencrypted and a boot WARNING is logged. A malformed value fails startup. **Losing the key means every user with MFA must re-enroll** (a user can still sign in with a recovery code, turn two-step sign-in off and re-enroll; a user without codes needs an operator to delete their `identity::UserMfa` row). Setting a key later keeps already-stored unencrypted secrets readable. |
| `npdev.auth.mfa.issuer` | `NPDEV_AUTH_MFA_ISSUER` | Name shown in the authenticator app (default `NPDev`). |

Apps that keep a private copy of the identity pack older than 1.3.0 have no `identity::UserMfa` table;
MFA is then reported as unavailable and sign-in behaves exactly as before.

**Per-device sessions** (identity pack 1.4.0, `identity::UserSession`): every sign-in opens a session row
(browser, address, last active) and the token carries its id as the `sid` claim, so one device can be
ended without signing out the others. The account security page (`/security.html`) lists them as "Where
you're signed in" with a Revoke per device (`GET /api/auth/sessions`, `DELETE /api/auth/sessions/{id}`);
sign-out, "sign out of all other devices" and a password change also end sessions (the last two also
disconnect OAuth-connected apps; API keys are not sessions and are not revoked). A revoked session is
refused within **30 seconds** (each node caches the verdict that long; the node that handled the revoke
sees it at once). Tokens minted before this feature carry no `sid` and keep working until they expire.
Apps that keep a private copy of the identity pack older than 1.4.0 have no `identity::UserSession`
table: sessions are then simply off, the list is empty and sign-in behaves exactly as before.

Self-signup by e-mail (`POST /api/auth/signup`, **off by default**; needs a bound `mail` capability):

| Property | Environment variable | Meaning |
|---|---|---|
| `npdev.auth.signup.enabled` | `NPDEV_AUTH_SIGNUP_ENABLED` | Default `false`. When `false` the endpoint answers `404 signup_disabled` and the login page shows no e-mail form. When `true`, a visitor enters an e-mail address and is mailed a 24-hour one-time link (`npdev.auth.password-reset.link-base-url` + token + `&signup=1`; the bare code when that is unset) to choose a password; until then the account cannot sign in. Every outcome answers the same generic `200` (no account enumeration), is throttled per (e-mail, IP), and always lands in the home tenant. |
| `npdev.auth.signup.default-roles` | `NPDEV_AUTH_SIGNUP_DEFAULT_ROLES` | Comma list, default `USER`. `ADMIN` or `SUPERUSER` here fails startup (when signup is enabled). |
| `npdev.auth.signup.allowed-domains` | `NPDEV_AUTH_SIGNUP_ALLOWED_DOMAINS` | Comma list of e-mail domains allowed to sign up; empty = any. A foreign domain still gets the generic `200` but no mail and no account. |
| `npdev.auth.oauth.signup-enabled` | `NPDEV_AUTH_OAUTH_SIGNUP_ENABLED` | Default `false`: a provider sign-in with an unknown verified e-mail is refused with `oauth_signup_disabled`. `true` creates the account for it, so limit the domains too. Existing accounts and explicit provider linking are unaffected. |

Apps whose credential table has extra required columns (WmsOffice's `entidade_id`) cannot use self-signup:
the account insert fails, one WARNING is logged, and the response stays the generic `200`.

### Passwords and invitations

| Property | Environment variable | Default | Meaning |
|---|---|---|---|
| `npdev.auth.password.min-length` | `NPDEV_AUTH_PASSWORD_MIN_LENGTH` | `8` | Shortest password accepted wherever one is set; a value below 8 counts as 8 (the maximum is fixed at 256). |
| `npdev.auth.invite.expiry-hours` | `NPDEV_AUTH_INVITE_EXPIRY_HOURS` | `168` | How many hours an invitation (`POST /api/auth/invite`, `jwt` mode) stays valid; `0` or less means 168. |

### Sign in with Google, GitHub or OpenID Connect

The login page shows a provider button only when `npdev.auth.mode=jwt`, `npdev.auth.jwt.private-key-path` is set (a
verify-only instance offers no provider) and that provider has its settings below. Signing in also needs a database and
the identity pack (`identity::ExternalIdentity`). These settings never go in `model.json`.

Register this redirect URI at the provider: `<app address>/api/auth/oauth/<id>/callback`, where `<id>` is `google`,
`github` or your OpenID Connect id.

`<app address>` is the app's public address, never the `Host` header of the request: `NPDEV_PUBLIC_BASE_URL`, else
the variable the hosting provider sets (Render, Railway, Fly.io, Koyeb, Azure), else the request's own address when
it is `localhost`; the generated Compose file passes `https://NPDEV_PUBLIC_HOST`. Start the sign-in from that
address. With none of these, a provider button answers "not ready" and names `NPDEV_PUBLIC_BASE_URL`
(`docs/reference/AGENT_ACCESS.md`).

An unknown verified e-mail creates an account only when `npdev.auth.oauth.signup-enabled` (above) is `true`. An e-mail that belongs to an
existing account not yet linked to the provider is refused (`email_exists_requires_link`): sign in with the password,
then open `/api/auth/oauth/<id>/authorize?purpose=link` (there is no button for this yet).

| Property | Environment variable | Default | Meaning |
|---|---|---|---|
| `npdev.auth.oauth.google.client-id` | `NPDEV_OAUTH_GOOGLE_CLIENT_ID` | blank | Google OAuth client id; Google is offered when id and secret are both set. |
| `npdev.auth.oauth.google.client-secret` | `NPDEV_OAUTH_GOOGLE_CLIENT_SECRET` | blank | Google OAuth client secret. |
| `npdev.auth.oauth.google.allowed-domains` | `NPDEV_AUTH_OAUTH_GOOGLE_ALLOWED_DOMAINS` | blank (any) | Comma list of e-mail domains that may sign in with Google. |
| `npdev.auth.oauth.github.client-id` | `NPDEV_OAUTH_GITHUB_CLIENT_ID` | blank | GitHub OAuth client id; GitHub is offered when id and secret are both set. |
| `npdev.auth.oauth.github.client-secret` | `NPDEV_OAUTH_GITHUB_CLIENT_SECRET` | blank | GitHub OAuth client secret. |
| `npdev.auth.oauth.github.allowed-domains` | `NPDEV_AUTH_OAUTH_GITHUB_ALLOWED_DOMAINS` | blank (any) | Comma list of e-mail domains that may sign in with GitHub. |
| `npdev.auth.oauth.state-ttl-seconds` | `NPDEV_OAUTH_STATE_TTL_SECONDS` | `600` | Seconds a person has to finish any provider sign-in; pending sign-ins live in memory, so a restart or a second instance loses them. It must end in the browser it started in. |

The endpoint settings (`google.authorization-endpoint`, `google.token-endpoint`, `google.tokeninfo-endpoint`,
`github.authorization-endpoint`, `github.token-endpoint`, `github.user-endpoint`, `github.user-emails-endpoint`, all
under `npdev.auth.oauth.`; environment form `NPDEV_OAUTH_GOOGLE_TOKEN_ENDPOINT` and so on) default to the providers'
public URLs. Change them only to point at a stand-in provider.

Any OpenID Connect provider (in `<ID>`, write the id in capitals):

| Property | Environment variable | Default | Meaning |
|---|---|---|---|
| `npdev.auth.oidc.providers` | `NPDEV_AUTH_OIDC_PROVIDERS` | blank (none) | Comma list of provider ids: `a-z`, `0-9`, `-`, at most 40 characters; `google`, `github`, `telegram`, `whatsapp`, `mcp` and `config` are reserved. |
| `npdev.auth.oidc.<id>.issuer` | `NPDEV_AUTH_OIDC_<ID>_ISSUER` | required | Issuer URL; the app reads `<issuer>/.well-known/openid-configuration` at the first sign-in. |
| `npdev.auth.oidc.<id>.client-id` | `NPDEV_AUTH_OIDC_<ID>_CLIENT_ID` | required | Client id registered at the provider. |
| `npdev.auth.oidc.<id>.client-secret` | `NPDEV_AUTH_OIDC_<ID>_CLIENT_SECRET` | required | Client secret, sent in the token request body (`client_secret_post`). |
| `npdev.auth.oidc.<id>.scopes` | `NPDEV_AUTH_OIDC_<ID>_SCOPES` | `openid email profile` | Scopes requested. |
| `npdev.auth.oidc.<id>.label` | `NPDEV_AUTH_OIDC_<ID>_LABEL` | the id | The button reads "Continue with *label*". |
| `npdev.auth.oidc.<id>.allowed-domains` | `NPDEV_AUTH_OIDC_<ID>_ALLOWED_DOMAINS` | blank (any) | Comma list of e-mail domains that may sign in. |
| `npdev.auth.oidc.<id>.email-claim` | `NPDEV_AUTH_OIDC_<ID>_EMAIL_CLAIM` | `email` | ID-token claim that holds the e-mail. |
| `npdev.auth.oidc.<id>.name-claim` | `NPDEV_AUTH_OIDC_<ID>_NAME_CLAIM` | `name` | ID-token claim that holds the display name. |
| `npdev.auth.oidc.<id>.picture-claim` | `NPDEV_AUTH_OIDC_<ID>_PICTURE_CLAIM` | `picture` | ID-token claim that holds the picture URL. |
| `npdev.auth.oidc.<id>.assume-email-verified` | `NPDEV_AUTH_OIDC_<ID>_ASSUME_EMAIL_VERIFIED` | `false` | `true` treats every e-mail from this provider as verified (Entra ID sends no `email_verified`); use it only if the provider guarantees the addresses. |

The ID token must be signed with RS256. The app sends no PKCE parameters, so do not make PKCE mandatory on the client. A
provider with a bad id or a missing required setting is skipped with a WARNING; the app still starts.

**Example: Keycloak with Docker Compose.** In Keycloak, create a confidential OpenID Connect client with the standard
(authorization code) flow and the redirect URI `https://app.mycompany.com/api/auth/oauth/kc/callback`; each user needs an
e-mail marked as verified. In the folder that holds `docker-compose.yml`, create the app's own signing keys (the container runs as the non-root user `npdev`,
which must be able to read them, so restrict who can enter this folder):

```sh
mkdir -p secrets
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out secrets/jwt-private.pem
openssl pkey -in secrets/jwt-private.pem -pubout -out secrets/jwt-public.pem
chmod 644 secrets/jwt-private.pem secrets/jwt-public.pem
```

Set these in `.env`. An app configured with jwt sign-in needs no `NPDEV_AUTH_APIKEYS`; in an app configured with API
keys the compose file still requires one in every mode, so give it a key of your own (`openssl rand -hex 32`, written as
`<key>=prod:deploy:ADMIN`):

```text
NPDEV_AUTH_MODE=jwt
NPDEV_AUTH_JWT_ISSUER=leave-app
NPDEV_AUTH_JWT_AUDIENCE=leave-app
NPDEV_AUTH_JWT_PUBLICKEYPATH=/app/secrets/jwt-public.pem
NPDEV_AUTH_JWT_PRIVATEKEYPATH=/app/secrets/jwt-private.pem
NPDEV_PUBLIC_HOST=app.mycompany.com
NPDEV_ACME_EMAIL=ops@mycompany.com
KC_CLIENT_SECRET=paste-the-client-secret-here
```

Create `docker-compose.override.yml`:

```yaml
services:
  app:
    environment:
      NPDEV_AUTH_OIDC_PROVIDERS: kc
      NPDEV_AUTH_OIDC_KC_ISSUER: https://keycloak.mycompany.com/realms/staff
      NPDEV_AUTH_OIDC_KC_CLIENT_ID: leave-app
      NPDEV_AUTH_OIDC_KC_CLIENT_SECRET: ${KC_CLIENT_SECRET}
      NPDEV_AUTH_OIDC_KC_LABEL: Company account
```

Start with `docker compose --profile proxy up -d --build`; the login page then offers "Continue with Company account".

### ControlPanel Super User key

The Super User key is **issued by default, and supplied by configuration when a deployment needs
that instead**: with nothing set, `SuperUserBootstrapper` generates it on first boot (when none is
active), persists it hashed, and writes the raw value once to `SUPER_USER_KEY.txt` in the app's
`secrets` folder (a rebuild keeps it). Retrieve the issued key from the file / mounted volume after first boot; see
`docs/DEPLOYMENT.md`. This is the right default for a persistent-disk deployment.

For a host with no persistent disk (most PaaS free tiers), supply the key instead:

- **`npdev.superuser.bootstrap-key-hash`** — supply the **SHA-256 hash** of a key you already hold;
  the app never sees or prints the raw value. Mint the hash with `npdev admin hash-key`. Prefer this
  over `-raw` so the raw key never has to sit in an environment variable. Env var:
  `NPDEV_SUPERUSER_BOOTSTRAPKEYHASH` (hyphens stripped — no underscore before `KEYHASH`).
- **`npdev.superuser.bootstrap-key-raw`** — supply the raw key directly; length-validated. Env var:
  `NPDEV_SUPERUSER_BOOTSTRAPKEYRAW`.
- **`npdev.superuser.key-file-dir`** (default `secrets`, under the working directory) — relocate
  `SUPER_USER_KEY.txt`, e.g. to a volume that does persist. The emitted `docker-compose.yml` already
  sets this to `/app/secrets`. Env var: `NPDEV_SUPERUSER_KEYFILEDIR`.
- **`npdev.superuser.force-reissue`** (default `false`) — set `true` for one boot to revoke the
  current key and issue a fresh one (see `Reissue-SuperUserKey.ps1`). **Relaxed-binding gotcha,
  same as the JWT/apikey ones above:** the environment variable is `NPDEV_SUPERUSER_FORCEREISSUE`
  (hyphen stripped — no underscore before `REISSUE`), *not* `NPDEV_SUPERUSER_FORCE_REISSUE` (also a plain `@Value` read, so the underscore spelling probably resolves too; not re-tested).

## Postgres-mode required variables

Only checked when running in Postgres mode (see "Mode-and-profile contract" above).

- `spring.datasource.url`, `spring.datasource.username`, `spring.datasource.password` — all
  required; no DataSource bean means startup fails immediately with a message telling you which
  is missing.
- Beyond presence, `StartupValidator` also runs a live connectivity check (`SELECT 1`) and
  confirms Flyway actually has a schema-history table with at least one successful migration —
  a reachable-but-empty database (e.g. a fresh container nobody ran migrations against yet) fails
  just as loudly as an unreachable one.
- Separately, `DatabaseIdentityStartupValidator` checks that the database you actually connected
  to matches what the model's `db.definition.json`/`resolved-db-plan.json` expected (by name) —
  this catches "pointed at the wrong Postgres instance" even when the connection itself succeeds.
  Set `npdev.trial.database-override=true` to deliberately skip this check for local/trial
  profiles where you intentionally want a different database than what was resolved at generation
  time.

## Strict execution (the `npdev-generated/` hash guard)

Not part of the mode/auth/postgres contract above, but its own set of startup-time checks — see
`docs/architecture/APP_UPGRADE_CONTRACT.md` for the full mechanism (SHA-256 hash of the entire
`npdev-generated/` tree, checked on every boot in governed mode).

| Property | Default | Notes |
|---|---|---|
| `npdev.strict-execution.enabled` | `true` | Cannot be set `false` while `npdev.execution.mode=governed` — startup refuses that combination outright. |
| `npdev.strict-execution.generated-root` | `${user.dir}/npdev-generated` (the Java default; under the `default` Spring profile `application-default.properties` overrides it with a backslash form that does not resolve on Linux) | The directory whose contents get hashed and verified. |
| `npdev.execution.mode` | `governed` | `governed` or `relaxed`. `relaxed` (used by the `dev` profile) only allows `npdev.strict-execution.enabled=false`; with the default `enabled=true` a present `npdev-generated/` tree is still hash-verified, and an edited one refuses to start. Never use it in a real deployment. See `docs/reference/LEAVING_NPDEV.md`. |
| `npdev.runtime.surface-profile` | `supported-core` | In governed mode, must be exactly `supported-core`. |
| `npdev.runtime.supported-surface-enforced` | `true` | Must stay `true` in governed mode. |

**Never hand-edit a file under `npdev-generated/`** — see
`docs/architecture/APP_UPGRADE_CONTRACT.md` for what's platform-owned vs. app-owned, and where
your own customizations (`web/` assets) actually belong instead.

## File storage / email (adapter-specific, not validated by `StartupValidator`)

These gate which capability adapter gets bound, not checked by `StartupValidator`. With `NPDEV_FILESTORE_PROVIDER=objectstore`
an unset bucket does fail at boot (`NpdevFileStoreConfig` throws at bean creation); the other values fail later, at first use:

| Property (env var) | Purpose |
|---|---|
| `NPDEV_FILESTORE_PROVIDER` | `inproc` (default) or `objectstore` (S3/MinIO-compatible). |
| `NPDEV_FILESTORE_OBJECTSTORE_BUCKET` / `_ENDPOINT` / `_REGION` / `_ACCESSKEYID` / `_SECRETACCESSKEY` | Only the bucket is required when `NPDEV_FILESTORE_PROVIDER=objectstore`; region defaults to `us-east-1`, endpoint and credentials default to blank. See `docs/DEPLOYMENT.md`. |
| `NPDEV_MAIL_SMTP_HOST` | SMTP host when the `mail-smtp` adapter is bound instead of `mail-inproc`. See `docs/reference/EMAIL_NOTIFICATIONS.md`. |

### SMTP settings

Read by the `mail-smtp` adapter and by the operator alert e-mails.

| Property | Environment variable | Default | Meaning |
|---|---|---|---|
| `npdev.mail.smtp.port` | `NPDEV_MAIL_SMTP_PORT` | `25` | SMTP port. |
| `npdev.mail.smtp.username` | `NPDEV_MAIL_SMTP_USERNAME` | blank | SMTP user; the app authenticates only when user and password are both set. |
| `npdev.mail.smtp.password` | `NPDEV_MAIL_SMTP_PASSWORD` | blank | SMTP password. |
| `npdev.mail.smtp.from` | `NPDEV_MAIL_SMTP_FROM` | `no-reply@example.com` | Sender address; must not be blank. |
| `npdev.mail.smtp.starttls` | `NPDEV_MAIL_SMTP_STARTTLS` | `true` (`false` in the generated compose file) | Uses STARTTLS when the server offers it; it is not enforced, and there is no implicit-TLS (port 465) mode. |

The generated compose file passes these and `NPDEV_MAIL_SMTP_HOST` from `.env`. It is set up for the local MailHog
catcher, so for a real server also set `NPDEV_MAIL_SMTP_STARTTLS=true` (`.env.example` does not list it, nor the user
and password).

### Uploaded files

| Property | Environment variable | Default | Meaning |
|---|---|---|---|
| `npdev.filestore.root` | `NPDEV_FILESTORE_ROOT` | `data/files` under the working directory (`/app/data/files` in Docker) | Folder where the `inproc` file store writes uploads; in Docker keep it on a volume. |
| `npdev.filestore.sweep.enabled` | `NPDEV_FILESTORE_SWEEP_ENABLED` | `false` | `true` periodically deletes stored files that no record references. |
| `npdev.filestore.sweep.graceHours` | `NPDEV_FILESTORE_SWEEP_GRACEHOURS` | `24` | With the sweep on, an unreferenced file is kept until it is this many hours old. |

## Push notifications (optional, off by default)

`notify.send` always writes the in-app notification (the bell). When `npdev.notify.push.url` is set it ALSO forwards each notification to a push gateway,
in the background (3 attempts, 1 s / 2 s backoff, 5xx or IO errors only; a 4xx is given up at once; one log line per give-up). It never fails or slows `notify.send`.

| Property | Purpose |
|---|---|
| `npdev.notify.push.url` | Gateway URL. Empty (default) = push off. |
| `npdev.notify.push.key-env` | The NAME of the environment variable holding a bearer key (never the key itself). |
| `npdev.notify.push.format` | `generic` (POST `{to, title, body, link, data}` as JSON) or `ntfy` (POST the body as text to `<url>/<prefix><to>`, title in the `Title` header; ntfy.sh is a free push service with a phone app). |
| `npdev.notify.push.ntfy-topic-prefix` | Prefix for the ntfy topic. ntfy.sh topics are PUBLIC: anyone who knows a topic can read it, so use a long unguessable prefix. |

## Web push: notices on people's devices (optional, off by default)

Whatever reaches the bell (`notify.send`, an @mention) can also reach the person's phone or computer while the app is
closed, straight from the app to the browser's own push service (no gateway and no third-party account). Turn it on in
the app's `config.json`:

```json
{ "defaults": { "notify.webPush.enabled": true, "notify.webPush.contact": "mailto:you@your-domain" } }
```

It needs a `notify` binding in the model and logins (`auth.mode` `jwt` or `apiKey`); generation stops otherwise. Each
person then presses **Notify me on this device** (in the bell, or in the **Notifications** button of an `/x/` screen).
The browser asks for permission only then. Signing out turns it off for that device.

- The notice shows **the title only**. A lock screen is not private, so the body stays in the app.
- The page must be served over **https** (`http://localhost` also works for trying it).
- **iPhone and iPad** (iOS 16.4 or later): the app must first be added to the Home Screen and opened from there.
- The server POSTs only to the known push services (`fcm.googleapis.com`, `*.push.services.mozilla.com`,
  `*.push.apple.com`, `*.notify.windows.com`), over https, without following redirects. A browser that uses another one
  is refused until its host is added to `allowed-hosts`.
- A device stops receiving when its user signs out on it, is deactivated, changes the password or signs out
  everywhere, has that session revoked, or has not opened the app for 60 days. A user keeps at most 10 devices.
- A sign-in that merely expired (no sign-out) keeps receiving titles until one of the above happens.

| Property | Environment variable | Default | Meaning |
|---|---|---|---|
| `npdev.notify.web-push.enabled` | `NPDEV_NOTIFY_WEBPUSH_ENABLED` | `false` (generated from `config.json`) | The switch. |
| `npdev.notify.web-push.contact` | `NPDEV_NOTIFY_WEBPUSH_CONTACT` | none | `mailto:` or `https://` address push services may use to reach you; some refuse messages without one. |
| `npdev.notify.web-push.key-file` | `NPDEV_NOTIFY_WEBPUSH_KEYFILE` | `secrets/web-push-vapid.properties` (`/app/data/webpush/vapid.properties` in Docker) | The app's key pair, made on first start. Keep it: with a new pair every device has to subscribe again. |
| `npdev.notify.web-push.vapid-public-key` | `NPDEV_NOTIFY_WEBPUSH_VAPIDPUBLICKEY` | unset | Your own pair (base64url), used instead of the file. Set both. For hosts that lose their disk. |
| `npdev.notify.web-push.vapid-private-key` | `NPDEV_NOTIFY_WEBPUSH_VAPIDPRIVATEKEY` | unset | Secret. Never served or logged. |
| `npdev.notify.web-push.allowed-hosts` | `NPDEV_NOTIFY_WEBPUSH_ALLOWEDHOSTS` | none | More push-service hosts, comma separated (`host` or `*.suffix`). |

## Document signing certificate (`signature-x509`)

Used when a model binds `signature` to `signature-x509`; what goes in each file is in `DEPLOYMENT.md`, "The certificate of
the `signature-x509` adapter". Default paths are under the working directory (`/app` in Docker).

| Property | Environment variable | Default | Meaning |
|---|---|---|---|
| `npdev.signature.pkcs12.file` | `NPDEV_SIGNATURE_PKCS12_FILE` | `secrets/signature/certificate.pfx` | PKCS#12 file with the one signing key and its certificate. |
| `npdev.signature.pkcs12.password-file` | `NPDEV_SIGNATURE_PKCS12_PASSWORDFILE` | `secrets/signature/certificate.pass` | File that contains the PKCS#12 password. |
| (environment only) | `NPDEV_SIGNATURE_PASSWORD` | unset | The password itself; it wins over the password file. |
| `npdev.signature.trust-dir` | `NPDEV_SIGNATURE_TRUSTDIR` | `secrets/signature/trust` | Folder of trusted root or pinned certificates (`.crt`, `.cer`, `.pem`, `.der`). |
| `npdev.signature.revocation-cache-dir` | `NPDEV_SIGNATURE_REVOCATIONCACHEDIR` | `data/signature/revocation-cache` | Folder where OCSP answers and CRLs are cached. |
| `npdev.signature.revocation-timeout-ms` | `NPDEV_SIGNATURE_REVOCATIONTIMEOUTMS` | `5000` | Time limit of one revocation download; `0` or less stops the app at boot. |

## Health runs from the ControlPanel

| Property | Environment variable | Default | Meaning |
|---|---|---|---|
| `npdev.ops.dir` | `NPDEV_OPS_DIR` | blank | The app's `_ops` folder; the `_ops` launchers set it, and without it the health panel lists the checks but cannot run them. |
| `npdev.health.run-timeout-seconds` | `NPDEV_HEALTH_RUN_TIMEOUT_SECONDS` | `600` | A health script still running after this many seconds is stopped. |

The scripts run with `pwsh` (PowerShell 7). The generated Docker image has neither the scripts nor PowerShell, so health
runs are not available there.

## Settings the compose file does not pass

The generated `docker-compose.yml` hands the app only what is listed under `services.app.environment`; any other line in
`.env` never reaches the app. The list covers the sign-in, sign-up, password, invitation, PDF signing, SMTP and file store
settings on this page. For any other setting, put it in an optional `.env.app` file next to `docker-compose.yml`. Compose
reads it as a second env file (Docker Compose 2.24 or later; a missing file is fine). A setting listed under
`environment:` ignores its `.env.app` line.

You can also add a setting in a `docker-compose.override.yml` next to it
(plain `docker compose` commands read it automatically; with `-f`, name it too):

```yaml
services:
  app:
    environment:
      NPDEV_AUTH_PASSWORD_MIN_LENGTH: "12"
      NPDEV_AUTH_INVITE_EXPIRY_HOURS: "72"
```

Keep a copy outside the app folder: regenerating the app keeps only `data/`, `logs/`, `secrets/`,
`backups/`, `.env` and `.env.app`. On a server
deployed with `npdev host deploy`, an override file marked `managed by npdev host deploy` is rewritten on every deploy:
delete that comment line when you add your own settings, so the file counts as yours.

## Persistence capability binding (checked at boot)

A model whose flows persist data — `createConcept`/`updateConcept`/`saveConcept` steps, or a direct
`persistence.*` capability call — must declare a `persistence` binding in `model.json`'s `bindings`
array (see `docs/NPDEV_USER_MANUAL.md` section 6 for the `capabilities`/`bindings` block shape). A
binding can legitimately come from a built-in pack instead of the model's own `bindings` array, so
model *validation* cannot assume its absence is an error — but a generated app that reaches runtime
with flows that persist and **no bound adapter for `persistence`** (neither `persistence-inproc` for
dev nor `persistence-postgres` for prod) refuses to boot with an `IllegalStateException` naming the
offending flow, instead of failing opaquely on the first `createConcept` call (LEDGER-1).

## Identity pack freshness (checked at boot)

An app can carry its **own copy** of a built-in pack (a local `$ref` under its model root) instead of
composing `NPDevContract/packs/<alias>/pack.json` fresh at every generation (the normal path, via
`BuiltinPackComposer`). When the platform's pack later gains a field that platform code then reads
**unconditionally**, every app whose copy predates that addition breaks at runtime — and breaks
*misleadingly*: a missing-column `SQLException` gets caught by generic error handling and reported as
something else entirely (REG-39 — a stale copy of the identity pack's `token_version` column made
`LoginController` fail every login with `invalid_credentials`, not a schema error).

If the generated model declares an `identity::User` concept (i.e. this app uses the built-in identity
pack, by whatever mechanism), `StartupValidator` requires it to carry the `tokenVersion` field the
platform's identity pack has had since LNCH-4. A stale copy refuses to boot with an
`IllegalStateException` naming the missing field and the fix (regenerate so the app composes the
platform's current pack, or update a locally-committed copy to match) — instead of surfacing later as an
unrelated-looking auth failure. An app that doesn't use the identity pack at all has no `identity::User`
concept and skips this check entirely.

## Environment variables of the `npdev` command line

Read by the tools on your machine, not by the running app.

| Variable | Default | Meaning |
|---|---|---|
| `NPDEV_PACK_CACHE_ROOT` | `~/.npdev/packs` | Folder where downloaded remote packs are cached (used by the CLI and by generation). |
| `NPDEV_VAULT_PATH` | `%APPDATA%\NPDev\providers.vault.json`; without `APPDATA`, the same file under `$XDG_CONFIG_HOME/NPDev` or `~/.config/NPDev` | Key-store file of `npdev providers`. |
| `NPDEV_AI_API_KEY` | unset | Key sent as a Bearer token by `npdev ai generate-routine --provider http`; `--api-key` wins. |
| `NPDEV_LANG` | unset | A value starting with `pt` makes `npdev host guide` Portuguese; `--lang en\|pt` wins. `en` here does not force English when `LC_ALL`, `LANG` or the system locale is Portuguese (use `--lang en`). |

## Where these come from

Every property above ultimately resolves through Spring's normal
`application.properties`/`application-<profile>.yml`/environment-variable layering. Generated
apps ship several profile files (`application-default`, `application-dev`, `application-prod`,
`application-external-beta`, `application-wmsoffice`-style examples, etc.) — check
`NPDevRuntimeHost/src/main/resources/application*.{properties,yml}` for what a specific profile
already sets before assuming you need to set something yourself.

**`dev` is no longer the implicit Spring default profile (R7 Stage B, SEC-1).** Booting the jar
with no `--spring.profiles.active` flag at all now activates Spring's own reserved `default`
profile (`application-default.properties` — governed execution mode, no seeded auth keys) rather
than silently running as `dev`, so an un-profiled boot fails closed at `#authentication` instead of
quietly picking up a dev key (`application-dev.yml` no longer seeds one either, so dev fails closed too). Every supported launcher passes an explicit
profile: `_ops/Run-FinalApp.ps1` defaults to `-Profile dev` (pass `-Profile prod` to boot against
`application-prod.properties` instead). `_ops/Start-App.ps1` uses `runtime.springProfile` from `config.json`;
when that is absent it uses `dev,trial`, or `dev,step0,trial` for an app on the `InMemory` engine.

**`step0` keeps records in memory.** It replaces the app's database with a temporary one, so everything is
lost when the app stops. Both launchers say so before they start.
