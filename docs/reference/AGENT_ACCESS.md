# Agent Access — talk to your app from Telegram, WhatsApp, or any MCP agent

Agent Access turns a generated app into something an AI can use: Claude Code / Claude Desktop / any
MCP client can call its data as tools, and (optionally) a Telegram or WhatsApp bot lets your users
chat with the app in plain language. **The agent never gets more power than the user.** Every tool
call goes through the app's own REST API as that user (or a linked user), so the existing role
permissions and row-level `access` rules decide what actually happens — Agent Access only decides
what is *offered* to the agent.

## 1. Turning it on: the `agentAccess` model block

```json
"agentAccess": {
  "assistant": {
    "name": "Pizza Bot",
    "instructions": "Answer in Portuguese. Staff manage stock; customers order pizzas.",
    "language": "pt-BR"
  },
  "channels": {
    "mcp": { "enabled": true },
    "telegram": { "enabled": true }
  },
  "expose": [
    {
      "concept": "StockEntry",
      "operations": ["list", "get", "update"],
      "roles": ["Staff"],
      "description": "Pizza ingredients and how much of each is in stock.",
      "confirmWrites": true
    },
    {
      "flow": "PlaceOrder",
      "description": "Place a new pizza order for the current customer."
    }
  ]
}
```

- `assistant` — only used by chat channels (Telegram/WhatsApp); an MCP client brings its own model.
- `channels` — `mcp` / `telegram` / `whatsapp`, each `{ "enabled": true|false }`. Off by default.
  `telegram`/`whatsapp` additionally need `auth.mode: jwt` and the identity pack composed (account
  linking stores the Telegram/WhatsApp id in `identity::ExternalIdentity`) — the generator refuses to
  build otherwise, with one fixed message that names both prerequisites whichever is missing. MCP works in every auth mode.
- `expose` — one entry per concept, flow or aggregate. A concept entry defaults to `operations: ["list", "get"]`
  (read-only) and every non-sensitive field; narrow either with `operations`/`fields`. `roles` filters
  who is even OFFERED the tool (absent = every linked user) — the app's permissions still enforce every
  call regardless. `confirmWrites` (default `true`) makes chat channels pause for a human Confirm
  before a create/update/delete/save/flow run actually executes.
- An `aggregate` entry offers `get_<Aggregate>` / `save_<Aggregate>` (`operations: ["get", "save"]`,
  default `["get"]`): the root plus every owned collection, read or written WHOLE in one call through
  the same commit the workbench's Save uses (`/api/runtime/aggregate/{aggregate}`) — one transaction,
  the same permissions and invariants. A save REPLACES the tree: child rows left out are deleted, and
  rows need no ids. Use it when a record is mostly its children (a 660-cell mosaic is one tool call,
  not 661).

### Photos: `photoIntake`

A chat channel can also turn a **photo** into a new record. Declare which concept it becomes:

```json
"photoIntake": {
  "concept": "Cap",
  "imageField": "image",
  "captionField": "label",
  "procedure": "IdentifyCapWithAi",
  "defaults": { "status": "SUBMITTED", "rarity": "COMMON", "submittedBy": "$user.username" }
}
```

When a linked user sends a photo (as a photo or as an image file, on Telegram or WhatsApp):

1. The bot fetches the photo — on Telegram the largest size within `imageField`'s `maxSizeBytes`; on
   WhatsApp the one image, refused up front when its declared size is over the limit — and uploads it into
   that `type: file` field (`POST /api/files/{concept}/{field}`), so the field's content types and
   size limit still apply.
2. If `procedure` is set, it runs over the draft `{captionField: <caption>, imageField: <handle>}`
   through the aggregate rooted at `concept` (`POST /api/runtime/aggregate/{aggregate}/invoke/{procedure}`,
   no persistence). Every returned key that names a field of `concept` — top-level, or one map deep
   such as a step `target` — pre-fills the record. This is where an `externalAi.prompts[]` entry with
   an `image` reads the photo (a `capabilityCall externalAi.generate` step in the procedure). Offline
   (no AI vendor configured) the in-process adapter answers with a schema instance, taking each
   property's first `examples` value (else its `default`) — give pattern-constrained properties an
   `examples` entry, e.g. `"dominantColor": { "pattern": "^#[0-9A-Fa-f]{6}$", "examples": ["#C0C0C0"] }`.
3. The draft is assembled, lowest precedence first: `defaults` (`"$user.username"` = the linked
   user), the procedure's answer, the caption, the uploaded image.
4. The bot shows the draft with **Save / Cancel** buttons. Nothing is created until Save, which runs
   `POST /api/concepts/{route}` as the user — a user without create permission gets "not allowed".
   If a required field is still empty (typically the caption), the bot asks for the photo again with
   a caption instead of offering Save.

If the procedure fails (AI quota, vendor down), the bot still offers the draft built from the caption
and defaults, and says why the procedure did not answer. Validation refuses a `photoIntake` with no
chat channel enabled, an `imageField` that is not a `type: file` field, a `procedure` with no
aggregate rooted at `concept`, and defaults naming unknown or sensitive fields. A model with no
`photoIntake` answers photos with a "send text" hint.

## 2. Filling in secrets

The generator writes `secrets/agent-access.env.example` into every app. Copy the lines you need into
`secrets/agent-proxy.env` (the one file the launchers already load):

- An AI vendor key for the built-in chat assistant (`NPDEV_EXTERNALAI_GEMINI_API_KEY` or similar) —
  only needed for Telegram/WhatsApp, never for MCP.
- A Telegram bot token + username (`NPDEV_TELEGRAM_BOT_TOKEN`, `NPDEV_TELEGRAM_BOT_USERNAME`) — create
  a bot by messaging **@BotFather** on Telegram, `/newbot`, follow the prompts. Optional
  `NPDEV_TELEGRAM_API_BASE` (e.g. `http://localhost:8081/bot`) points the bot at a self-hosted Bot API
  server instead of `https://api.telegram.org/bot`.
- For WhatsApp, four secrets plus a display number: `NPDEV_WHATSAPP_PHONE_NUMBER_ID`,
  `NPDEV_WHATSAPP_ACCESS_TOKEN`, `NPDEV_WHATSAPP_APP_SECRET`, `NPDEV_WHATSAPP_VERIFY_TOKEN` (any long
  random text you choose), and `NPDEV_WHATSAPP_PHONE_DISPLAY` (shown on the Connect page). The channel
  starts only when all four secrets are set; the boot log names any that are missing. Optional
  `NPDEV_WHATSAPP_API_BASE` (e.g. `http://localhost:18556/`) replaces `https://graph.facebook.com/v21.0/`
  for both sending and media downloads — a proxy, or a fake Graph API for a test without a Meta app.
- `NPDEV_AGENT_MCP_TOKEN_DAYS` (default 30) — how long a "Create MCP token" button's token lasts.

Restart the app after editing `agent-proxy.env`.

### Setting up WhatsApp

Telegram polls, so it works from a laptop. WhatsApp is the other way round: Meta delivers each
message to the app, so the app needs a **public HTTPS address**. In development that's a tunnel —
`cloudflared tunnel --url http://127.0.0.1:<app port>`, or `npdev host share --app <app dir>`.

1. In the Meta developer console, create an app with the **WhatsApp** product. Copy the
   **phone number id**, a **permanent access token** (system user) and the app's **App secret**
   into the variables above.
2. Under WhatsApp → Configuration → Webhook, set the callback URL to
   `<public address>/api/hooks/agent/whatsapp` and the verify token to your
   `NPDEV_WHATSAPP_VERIFY_TOKEN`. Meta calls the URL once to check it; the app answers only when the
   token matches.
3. Subscribe the webhook to the **messages** field.

Every delivery must carry Meta's `X-Hub-Signature-256` signature over the raw body, made with the
App secret; anything else is refused with `401` before it is read. `GET /api/agent/status` shows
`whatsapp.lastInboundAt` — once that has a time, Meta is reaching the app.

## 3. How a user connects

Every app with `agentAccess` gets a **`/agent-link.html`** page (jwt-mode apps only — it needs a
signed-in session). From there a user can:

- **Connect Telegram**: press the button, get a one-time code (10-minute TTL), open the bot via the
  deep link it shows, send `/start <code>`. The bot replies "Connected! You are `<username>`."
- **Connect WhatsApp**: same code, sent as a `link <code>` message to the configured number.
- **Create an MCP token**: shown once, with a ready `claude mcp add --transport http ...` command to
  paste straight into Claude Code.

## 4. Connecting an MCP agent

```
claude mcp add --transport http my-app http://localhost:8080/api/mcp --header "Authorization: Bearer <token>"
```

Or point the **MCP Inspector** (`npx @modelcontextprotocol/inspector`) or Claude Desktop (via
`mcp-remote`) at the same `/api/mcp` URL with the same bearer token. `tools/list` returns exactly the
tools the token's own roles are offered; `tools/call` executes through the app's real API.

## 5. Use your app from claude.ai

Claude (claude.ai, the desktop and mobile apps, Claude Code) can use the app as a **connector**: the
same tools as any MCP agent. The app must be reachable over **public HTTPS** for claude.ai (a tunnel is
fine for a test). Claude Code also works with `http://localhost`.

### Fixed token (works today)

1. In the app, open `/agent-link.html` and press **Create MCP token**.
2. In Claude, open <https://claude.ai/customize/connectors>, press **Add**, then **Add custom connector**. URL:
   `https://<your-app>/api/mcp`, then **Continue**. For the sign-in choose **API key**, paste the token and
   pick **Send as: Authorization: Bearer**. If the dialog offers **Request headers** instead, add
   `authorization` with the value `Bearer <token>` (one space after `Bearer`).
3. Claude Code: `claude mcp add --transport http my-app https://<your-app>/api/mcp --header "Authorization: Bearer <token>"`.

A static token makes **everyone who uses that connector act as the token's owner**, with that user's
roles and data. Use it for yourself; do not share a token-based connector with other people. Never put
the token in the URL: send it only in the header.

The token works only in apps with `auth.mode: jwt` (the mode where `/agent-link.html` creates MCP tokens).
An app in the default `apikey` mode takes its key in the header `X-Api-Key: <key>` instead.

If claude.ai reports 401 for every call, the header is missing or mistyped, or the token was revoked:
create a new token and update the connector.

### B. Sign in with OAuth (each person as themselves)

With OAuth there is no token to copy. The app is its own authorization server for `/api/mcp`: each
person who adds the connector signs in to the app, and Claude then acts as that person. It needs
`auth.mode: jwt` and the identity pack.

The app must really *run* in JWT mode: `"defaults": { "auth.mode": "jwt" }` in `config.json` does it on
every Spring profile. On your computer nothing else is needed; with the `prod` profile the app also needs the
issuer, the audience and the JWT key paths (see `docs/CONFIGURATION.md`). Before 2026-12-21 the `dev` and `prod` profiles pinned `apikey` and
won over the config (gap V-8), so an app built earlier needs a regeneration. In API-key mode `/api/mcp`
answers `401 missing_api_key` and never sends the OAuth challenge.

```json
"agentAccess": { "channels": { "mcp": {
  "enabled": true,
  "oauth": { "enabled": true, "accessTokenMinutes": 60, "refreshTokenDays": 30 }
} } }
```

- `enabled` — turns OAuth on for the MCP channel.
- `accessTokenMinutes` — how long an access token lasts (default 60).
- `refreshTokenDays` — how long a refresh token lasts (default 30).
- `extraRedirectUris` — extra redirect addresses to allow, beyond claude.ai and Claude Code.

To connect:

1. In Claude, open <https://claude.ai/customize/connectors>, press **Add**, then **Add custom connector**. URL:
   `https://<your-app>/api/mcp`, then **Continue**. Keep **OAuth** as the sign-in; there is nothing to paste.
2. Claude opens the app: sign in, read what Claude will be able to do, press **Allow**.
3. Claude Code: `claude mcp add --transport http my-app https://<your-app>/api/mcp` (it opens the browser).

Claude acts with that person's roles and `access` rules, so two people see different numbers and
tasks. To disconnect: `/agent-link.html` → **Connected apps** → **Disconnect**. Claude can no longer
renew its access, so it stops working when the current access token runs out (at most
`accessTokenMinutes`). Ending a person's sessions ("Sign out everywhere" on the Users screen, "Sign out of all
other devices" on the Security page), changing or resetting their password, or deactivating them cuts Claude
off for that user at once; they connect again by pressing **Allow**.

**The app's public address.** The discovery documents, the sign-in pages, social sign-in callbacks and the Connect
page need it. The app takes it, in this order:

1. `NPDEV_PUBLIC_BASE_URL` (for example `https://app.example.com`), when it is a valid `http(s)` URL.
2. The variable the hosting provider sets by itself: `RENDER_EXTERNAL_URL` (Render), `RAILWAY_PUBLIC_DOMAIN`
   (Railway), `FLY_APP_NAME` (Fly.io, `<name>.fly.dev`), `KOYEB_PUBLIC_DOMAIN` (Koyeb), `WEBSITE_HOSTNAME` (Azure
   App Service), `CONTAINER_APP_NAME` + `CONTAINER_APP_ENV_DNS_SUFFIX` (Azure Container Apps).
3. The request's own address, only when it is a loopback one (`localhost`, `127.x.x.x`, `[::1]`).
4. Otherwise there is none: the discovery documents, `/oauth/register` and `/oauth/authorize` answer 503 naming
   `NPDEV_PUBLIC_BASE_URL`, social sign-in says the same, and the `401` of `/api/mcp` carries no challenge. API keys,
   password sign-in and bearer tokens keep working. The `Host` header of a request is never published.

A web page may call `/api/mcp` (the request carries an `Origin` header) only from that address or from a loopback
one; anything else gets 403. MCP clients that are not browser pages send no `Origin` and are not affected.

Set `NPDEV_PUBLIC_BASE_URL` for a custom domain (a provider variable names the provider's own domain), for a tunnel
(`cloudflared`, `ngrok`: its address, then restart the app), for a server reached by an IP or a network name, and
behind your own reverse proxy. The generated `docker-compose.yml` already uses `https://NPDEV_PUBLIC_HOST` when only
that is set.

What the app serves when OAuth is on (every route answers 404 when it is off):

| Route | Purpose |
|---|---|
| `/.well-known/oauth-protected-resource/api/mcp`, `/.well-known/oauth-authorization-server` | Discovery documents |
| `POST /oauth/register` | Claude registers itself (JSON; 20 per minute per address) |
| `GET /oauth/authorize` → `/oauth-consent.html` | Sign-in and consent page of the app |
| `POST /oauth/token` | Code and refresh exchange (form-encoded only, JSON gets 415; 300 per minute per address) |
| `POST /oauth/revoke` | Revoke a refresh token |
| `GET /api/oauth/connections`, `DELETE /api/oauth/connections/{clientId}` | The signed-in person's connections (the Connected apps list) |

A request to `/api/mcp` with no credential gets `401` with
`WWW-Authenticate: Bearer resource_metadata="<base>/.well-known/oauth-protected-resource/api/mcp"`;
that header is what makes Claude start the sign-in. Refresh tokens rotate on every use, and a refresh
token used twice cuts off that whole connection.

### C. Dashboards, tasks, cards and widgets

Two new `expose` entries give Claude tools:

```json
"expose": [
  { "dashboard": "dispatch-board", "description": "Today's ride numbers." },
  { "tasks": true, "description": "Your pending approvals." }
]
```

- `{ "dashboard": "<screen>" }` → tool `get_dashboard_<screen>`, with `-` turned into `_`
  (`dispatch-board` → `get_dashboard_dispatch_board`). It returns the screen's tiles as
  `npdev-widget-feed.v1`. The values are computed as the caller, through the same `/api/x/eval` the
  app uses. A tile whose expression the caller's experience does not contain comes back with
  `value: null`. Only screens of `kind: "dashboard"` are offered.
- `{ "tasks": true }` → `list_my_tasks`, `get_task` and `complete_task`: the caller's open human tasks.
  On chat channels, completing a task asks for a human Confirm unless `confirmWrites` is `false`.
- `channels.mcp.apps: { "enabled": true }` → in Claude, task results and dashboard tiles show as
  **interactive cards** (a task with its buttons; tiles as numbers and bars). Other clients still get
  the plain text.

**A report page.** A claude.ai page with the `mcp` capability can call `get_dashboard_<screen>` and
`list_my_tasks` through the viewer's own connector. It names the connector by the name shown in claude.ai,
so every viewer has to give it that name. With OAuth each viewer sees their own numbers and tasks.

**A phone widget.** Ask Claude on the phone for a widget with the numbers of your connector's dashboard. It
reads the connector by itself, so no scheduled task is needed. Widgets are in beta on the Pro, Max and Ultra
plans, use one connector, and cannot use most finance, health or fitness connectors. A widget shows the
numbers of the person whose connector it uses and cannot be shared.

### Troubleshooting (Claude)

| Symptom | Likely cause |
|---|---|
| claude.ai says it cannot reach the server | The URL is not public HTTPS, or the tunnel address changed. |
| Connector added with a token, every call fails with 401 | Header typed wrong (`Authorization`, value `Bearer <token>` with one space), or the token was revoked or expired — create a new one. A missing credential gets HTTP 401 with `{"error":"missing_bearer_token"}` (jwt mode) or `{"error":"missing_api_key"}` (apikey mode). Today the 401 has no `WWW-Authenticate` header. With OAuth on (part B) it carries `WWW-Authenticate: Bearer resource_metadata="<base>/.well-known/oauth-protected-resource/api/mcp"`, which starts sign-in. |
| OAuth: "redirect URI not allowed" | The client is not claude.ai, Claude Code (loopback) or listed in `oauth.extraRedirectUris`. |
| OAuth: Claude keeps asking to reconnect | The refresh token was revoked (Disconnect, reuse detection) or expired (`refreshTokenDays`). Reconnect. |
| Discovery documents show `http://` or an internal host | Set `NPDEV_PUBLIC_BASE_URL`. |
| App refuses to generate, naming `channels.mcp.oauth` | OAuth needs `auth.mode: jwt` and the identity pack. |
| Dashboard tool missing | The screen is not `kind: "dashboard"`, has no tile or expression chart, or the caller's roles do not reach it. |
| Cards do not appear, only text | `apps.enabled` is off, or the client does not support MCP Apps (text is the normal fallback). |

## 6. What the assistant can never do

- More than the authenticated/linked user could do by hand in the web UI — the generated controller's
  permission checks, row-level `access` rules and audit trail run on every call, unchanged.
- See a `sensitive: true` field, ever — it is never offered, even if listed in `fields`.
- Execute a confirm-gated write without a human pressing Confirm in the chat.
- Read another user's data by asking differently — Telegram/WhatsApp only ever acts as the specific
  user linked to that chat.

## Troubleshooting

| Symptom | Likely cause |
|---|---|
| App refuses to generate, naming `agentAccess.channels.telegram` | `auth.mode` is not `jwt`, or the identity pack is not composed. Both are required for Telegram/WhatsApp. |
| Telegram bot never answers | Check the boot log: `"Telegram channel NOT started: ..."` (a WARNING) means `getMe` failed; a missing token logs `"... Telegram channel not started."` at a lower level. |
| Every chat answer is an error | No AI vendor key configured (`secrets/agent-proxy.env`) — `GET /api/agent/status` (SUPERUSER) reports `ai.keyPresent: false`. |
| `409 Conflict` in the boot log | Another copy of this app (or a Telegram webhook) is polling with the same bot token. |
| `401` and the Telegram channel stops | The bot token was rejected — check it was pasted correctly, no extra whitespace. |
| Meta says the callback URL "couldn't be validated" | The app is not reachable at that address, `NPDEV_WHATSAPP_VERIFY_TOKEN` differs from what you typed in Meta, or the channel is not running (`/api/hooks/agent/whatsapp` answers `404` until all four `NPDEV_WHATSAPP_*` secrets are set). |
| WhatsApp messages never get an answer, `lastInboundAt` stays empty | Meta is not delivering: the webhook is not subscribed to **messages**, or the tunnel address changed (a new tunnel means a new callback URL). |
| `lastInboundAt` updates but nothing is answered | Deliveries are refused with `401` (look for "signature verification failed" in the log — wrong `NPDEV_WHATSAPP_APP_SECRET`), or sending fails (`lastSendOk: false` — check `NPDEV_WHATSAPP_ACCESS_TOKEN`). |
| MCP client gets 404 on `/api/mcp` | `agentAccess.channels.mcp.enabled` is `false` or the model declares no `agentAccess` block at all. |

## See also

- [`docs/UI_CONTRACT.md`](../UI_CONTRACT.md) for how `agent-link.html` fits the generated shell.
- `AgentMcpController` and `TelegramChannel` (runtimehost-core `agent/`) for the exact wire shapes MCP/Telegram/WhatsApp use (their Javadoc cites a `helpers/agent/wire-formats.md` that is not in the repo).
