# The NPDev UI Contract

Every generated NPDev app publishes a machine-readable description of its own user interface: what
data exists, how it should be presented, what a user may do, and **how to invoke each action**. This
is the contract a frontend — hand-written, generated, or AI-authored — builds against.

## One call

```
GET /api/v1/runtime/metadata/ui/bundle?concept=ExpenseRequest
Authorization: Bearer <token>
X-Tenant-Id: acme
```

(`/api/runtime/metadata/ui/bundle` — no `/v1` — is an equivalent alias, same as every other route
under this controller.) Omit `concept` for an unscoped bundle covering every concept; pass `panel=`
instead to scope `invocations` to one panel's actions/row-ops (see "Scoping" below).

## Response shape

```jsonc
{
  "schemaVersion": "npdev-ui-contract.v1",
  "modelHash": "sha256:…",
  "generatedAt": "2026-07-28T14:27:35.56Z",
  "namespace": "wmsoffice.core",
  "permissionAware": true,
  "scope": { "concept": "ExpenseRequest" },
  "concept": { "name": "ExpenseRequest", … },
  "fields": [ … ], "layout": [ … ], "enums": [ … ], "references": [ … ],
  "actions": [ … ], "transitions": [ … ], "validation": [ … ], "invocations": [ … ],
  "apiBase": "/api/v1",
  "auth": { "scheme": "bearer", "tenantHeader": "X-Tenant-Id" }
}
```

## Only two arrays are permission-filtered — read this before trusting anything

**`fields` and `actions` are filtered for the calling user's role. The other six —
`layout`, `enums`, `references`, `transitions`, `validation`, `invocations` — are NOT filtered.**
They describe the concept's full structure regardless of caller, the same way the model itself is
not a secret. Do not treat their presence as an authorization signal, and do not build a screen that
shows a `transitions` entry or an `invocations` route as if reaching it were guaranteed to succeed —
`fields`/`actions` are where permission denial is actually expressed (`permissionState: "hidden"` /
`"readonly"`, `available: false` + a `denial` object). This is a deliberate scope boundary, not an
oversight: no per-actor filter exists anywhere in the platform for those six catalogs today, so this
endpoint composes what actually exists rather than inventing six new filters.

## Reference labels for a record the person may not read

A screen shows what a reference points at by its display name (a Lot lists its Warehouse as "North depot", not as an id).
The generated UI first reads the target's own record (`GET <references[].endpointBase>/{id}`). A person who may read the
Lot but not Warehouses gets 403 or 404 there, so on exactly those two statuses it asks the label route instead:

`GET /api/concepts/_labels?from=<SourceConcept>.<field>&ids=<id1>,<id2>,...` — at most 50 ids; the UI sends one request per
source field for the ids a page needs, not one per row. The manifest names the source for it: an ordinary concept's
reference field carries `reference.sourceConcept` and `reference.sourceField` (a reference inside an aggregate part, or inside
a nested object, carries neither and keeps the quiet fallback below).

- **Who may ask.** A person who can read the *source* record sees the target's display name — nothing else. The route checks
  the caller's read right on the source concept, not on the target. Built-in concepts (identity, admin) are never served this
  way (403). The caller must be able to SEE a source record that holds the id, so for a person who can only READ the source, the
  source's own tenant, row and field rules decide which ids are answered. **A write cannot plant a pointer:** when a person's
  create or update SETS a reference to a new value and the target concept declares an `access.read`, the target must be one that
  person could read (tenant, the target's `access.read`, field visibility); otherwise the write is refused with the same
  `422 bond_target_not_found` a nonexistent id gets, so "forbidden" and "does not exist" look alike. An update that re-sends the
  value already stored is not re-checked (editing a Lot's quantity still works for a person who cannot read its Warehouse); a
  target with no `access.read`, a built-in target, and model seeding keep the plain tenant + existence check. **The one
  opt-in exception is `reference.linkWithoutRead: true` on a single reference field:** its writer may then point it at any
  row of the tenant that exists, without being able to read it (a device naming its vehicle), and sees only the label. That
  reopens the write-then-label oracle for that one field, so it is the source pack author's explicit choice, never a default
  (REG-372; the workshop's access lint lists each use and warns when the label field is `sensitive`). It cannot be combined with
  `via`: validation rejects the pair, because a business-key anchor is enumerable and returns no label. A reference matched
  on a business-key anchor (`via`, enumerable) is checked on the same anchor, and still gets no label from this route at all (it
  keeps the quiet `<missing>` / raw-id fallback). On the target, tenant isolation and field rules still apply (a `sensitive` or access-ruled label field gives
  no label), but the target concept's own `access.read` is deliberately not evaluated: in the packs that rule is where a role is
  kept out of the target, and a label must not need it.
- **What comes back.** `rows` maps each id you sent to the label fields only (never the target's other columns), plus
  `displayField`, `displayFields`, `displayTemplate`, `targetIdField` and `anchorField` so the client builds the label the
  same way a full row would be. The projection is the reference's `displayTemplate` placeholders when it has one, else its
  single `displayField`; a satellite's label (see `labelVia`) arrives as `__viaLabel`. The server decides which fields are
  shown; the client uses the answer's display rules, not its own.
- **What a miss looks like.** An id that is not allowed or not found is absent from `rows` — never an error. The screen then
  shows what it always showed: `<missing: id>` for a 404, the raw id for a 403. 400 means a bad `from` or more than 50 ids;
  403 means no read right on the source, or a built-in target.

## The platform's catalogs — and which ones this endpoint exposes

The generator emits thirteen named catalogs into every app's `compiled-metadata.json`. The bundle
endpoint exposes eight of them as scoped arrays, plus the single matching `concept` object:

| Catalog | In the bundle? | Answers |
|---|---|---|
| `fields` | yes, filtered | What data, of what type, required, unique, referencing what? |
| `layout` | yes, raw | How should it be shown? Widget, label, group, section, order, `visibleWhen`/`enabledWhen`/`readonlyWhen`/`requiredWhen`. |
| `enums` | yes, raw | Allowed values, with label, order, icon and badge hints. |
| `references` | yes, raw | How to render a picker: display field, search fields, preview card, inline-create. A person who may not read the target still gets its display name through the label route above. |
| `actions` | yes, filtered | What a user may do: label, confirmation text, success message, danger level. |
| `transitions` | yes, raw | Legal state changes, with guards and required payload. |
| `validation` | yes, raw | What must hold, and where it is enforced. |
| `invocations` | yes, raw | **How to actually perform each action** — method, path, body, async semantics. |
| `concepts` | as a single object, keyed by `scope.concept` | Entity identity, labels, grouping, lifecycle status field. |
| `panels` | **no** | Declared screens and their data sources — fetch `GET .../ui/panels/{panelName}` directly. |
| `procedures` | **no** | Callable server-side procedures — not yet exposed through this endpoint. |
| `domainTypes` | **no** | Reusable value types with format hints — read `compiled-metadata.json` directly if you need these. |
| `queries` | **no** | The model's named queries — read `compiled-metadata.json` directly, or run one through the query endpoints. |

## Scoping

- `?concept=X` — every array (except `invocations` entries that key on `panel`/`aggregate` instead of
  `concept`) is filtered to that concept; `concept` is the resolved entity object.
- `?panel=Y` — `invocations` is filtered to that panel's `panelAction`/`panelRowAdd`/`panelRowDelete`
  entries by hand (there is no generic "panel" filter key the other catalogs share); `concept` stays
  `null` since a panel is not a concept.
- Neither — every array returns every item, unscoped.
- Both given — `concept` wins; `?concept=X|?panel=Y` reads as one-or-the-other, not a conjunction.

## How to perform an action — read this before writing any code

**There is more than one way to write a record, and they are not equivalent.** A generated app
exposes direct CRUD (`POST /api/concepts/{route}`, keyed by the concept's REST route, its snake_case plural, not its model name) *and*
flow execution (`POST /api/v1/flows/{flowName}/execute`). Using direct CRUD on a concept whose
mutations are flow-backed **silently bypasses that flow's invariants, orchestration and
compensation.**

**Never choose the route yourself. Ask the `invocations` catalog.** Every entry carries:

- `preferred: true` — use this one, or
- `preferred: false` + `prefer: "<other id>"` + `preferReason` — do not use this one, and why.

Correct:

```
POST /api/v1/flows/SubmitExpense/execute
{ "amount": 42.00, "description": "Taxi" }
→ 200 (completed synchronously) or 202 (parked on an awaitEvent) — check execution.statusOnComplete
  / execution.statusOnWaiting rather than assuming either.
```

There is also an untyped admin/direct-execution gateway
(`POST /api/v1/execute/flow`, body `{"tenantId", "flowName", "input"}`) that bypasses the
`{flowName}` path-templated route. **It is real (`DirectExecutionGatewayController`) but is NOT
represented anywhere in the `invocations` catalog** — it requires you to already know the flow name
out-of-band, which defeats the point of a discoverable contract. Use the cataloged
`/api/v1/flows/{flowName}/execute` route instead unless you have a specific reason not to.

### Flow-backed writes can be asynchronous

`202 Accepted` means the flow **started**. It may still be running, and it may park on an event for
days (see `docs/FLOWS.md`). A UI that shows "Saved!" on a 202 is lying. Use
`execution.statusRoute` (`/api/v1/executions/{executionId}/links`) from the invocation entry to
follow the outcome, correlating via `execution.correlationField` (`executionId`). Direct CRUD entries
carry a single `successStatus` (200/201/204) and *are* synchronous — check it per entry rather than
assuming.

### List reads are capped, and say so

`GET /api/{route}` (direct CRUD's plain list endpoint) caps at `ConceptQuery.MAX_LIMIT` (1000 rows)
instead of returning an entire tenant table (RUN-1/R8a). `GET /api/concepts/{route}?page=&size=&filter=`
pages, searches and sorts in the store over every row and counts only the rows the caller may read; it
is cut short only when a concept with a row or field read rule holds more than
`ConceptQuery.MAX_CALLER_SCAN_ROWS` (100,000) matching rows. The plain list endpoint sends these headers
on every response; the paged one and the CSV export send them only when cut (the export sends the first only):

| Header | Meaning |
|---|---|
| `X-List-Truncated` | `"true"` if more rows existed than this response carries; `"false"` if this response is the complete list. |
| `X-List-Limit` | The cap that was applied: `1000` on the plain list, `100000` on the paged one. |

A caller that sees `X-List-Truncated: true` should switch to `GET /api/concepts/{route}?page=&size=`
(pushed-down SQL `LIMIT`/`OFFSET`, no cap on total rows reachable via paging) rather than assume the
list endpoint ever grows past the cap.

### Error codes

| Status | Meaning |
|---|---|
| 400 | Invalid input |
| 403 | Permission denied, or row-scope denied |
| 404 | The requested id/concept/panel does not resolve |
| 422 | Flow-execute invariant/input-validation failure (not 400 — check `execution.statusOnValidationFailure`) |
| 503 | Runtime unavailable (e.g. no schema-realization manifest generated yet) |

## Reactivity is declared, not inferred

`layout` entries carry four predicates — `visibleWhen`, `enabledWhen`, `readonlyWhen`,
`requiredWhen` — as expressions over the current record. Evaluate them; do not reimplement the
rules in JavaScript. They are the same expressions the server enforces, so a UI that ignores them
will disagree with the server.

## Provenance — required if you generate a screen

Any screen built from this contract should ship a provenance manifest recording the `modelHash` it
was built against and which fields/invocations it uses (the format has shipped: `schemas/panel-provenance.schema.json`, ADR-0010, checked by
`scripts/quality/check-panel-provenance-impact.py`). `modelHash` here is `SchemaLifecycleExecutor`'s own schema
fingerprint, reused verbatim — it changes when table/column/type/required/unique shape changes
(e.g. a field rename), but **not** for a panel-action/permission-hint/flow/lifecycle-only edit. A
provenance check against this hash is therefore a precise drift signal for schema-shaped changes and
a silent no-op for the others — a known, accepted boundary.

## Stability

This contract is versioned by `schemaVersion` (currently `npdev-ui-contract.v1`). NPDev is pre-1.0 —
see `BREAKING.md`.

## Shell versioning

The browser shell (`business-ui-index.mustache` + `business-ui-app.mustache` + `business-ui-style.mustache`
+ `shell.js.mustache` + `shell.css.mustache`, about 9,000 lines, plus the verbatim, non-Mustache view
modules carved out of `business-ui-app.mustache` into `npdev-templates/static-assets/`, about 7,000
more, as of 2026-11-08) carries no model data and is emitted byte-identical into every generated app — see Path A finding 1.3(a). `NpdevUiShellVersion`
(`NPDevGenerator/generator/.../emitters/`) is the single source of truth for its version
(`npdev-ui-shell.v1`) and its declared compatibility range against this contract's `schemaVersion`
(currently `npdev-ui-contract.v1`..`npdev-ui-contract.v1`). `BusinessUiEmitter` threads that identity
into the shell templates (a JS constant, an HTML `<meta>` tag, a CSS comment) and into a dedicated
`shell-manifest.json` stamp file alongside `generated-ui-manifest.json`, so a generated app carries a
discoverable version rather than an anonymous copy.

`layout.mustache` is not part of the shipped shell: it is never rendered by `BusinessUiEmitter` or
included by any other template, so it does not carry a version stamp.

## Design tokens — density and theme mode (W1.4)

`shell.css.mustache`'s `:root` block is the single declaration site for every `--np-*` custom
property of the shell and business UI; `business-ui-style.mustache` consumes them (never re-declares its own base colors) via
`var(--np-token, <fallback>)`, so an app-owned `/theme.css` (injected by `shell.js` when present)
restyles both the shell chrome and every generated business-UI screen by overriding one token in one
place. The Aggregate Workbench page (`workbench-page.html.mustache`, emitted to
`static/npdev-workbench/<Panel>.html`) links `/shell.css` first and `/theme.css` last, and its
page-local names are aliases of the shared tokens, so a token override reaches it too (see
"Aggregate Workbench pages" below for the one difference: an explicit app-wide `ui.theme.mode`). This is a public surface: an app author's own theme override should target these tokens, not
guess at the underlying literal colors/spacing they resolve to today.

**Density.** `--np-density-scale` plus a matching set of row/control tokens
(`--np-row-pad-v`, `--np-row-pad-h`, `--np-row-font-size`, `--np-control-h`, `--np-pad`) drive row
height, padding and font-size everywhere a data grid or form control reads them. The baseline values
declared in `:root` are `comfortable`; `body[data-np-density="compact"]` is the only variant rule and
overrides them — so an explicit `data-np-density="comfortable"` attribute is a no-op by design, and
adding a new density tier means adding one more `body[data-np-density="..."]` block, never touching
individual selectors.

**Theme mode.** `light` | `dark` | `system`, applied as `data-np-theme` on both `<html>` and `<body>`
(shell.css declares the dark token values on `:root[data-np-theme="dark"]` ONLY, and the `prefers-color-scheme`
escape hatch targets `<html>` too: a token declared on `<body>` would beat the values the theme engine writes inline
on `<html>`, so a built-in theme's own dark set never reached the page — REG-380). Two
sources feed it, in cascade order:

1. **App-wide default** — the `ui.theme.mode`/`ui.density` settings (`NpdevSettings`, resolved
   through the normal config `defaults`/`overrides` envelope, default `system`/`comfortable`),
   emitted into `generated-ui-manifest.json`'s top-level `theme` block and applied by
   `shell.js`'s `applyAppTheme()` on every boot, before any GuidePage is resolved.
2. **Per-GuidePage override** — a GuidePage's own `theme.mode`/`theme.density` (model-declared,
   `admin.pages[].theme`), applied by `applyGuidePage()` immediately after. Left `null` in the
   manifest when a model-declared GuidePage doesn't declare them, so the app-wide default shows for
   every such page. The three built-in GuidePages (`Default`, `Minimal`, `None`) are the exception: they
   are built with a hard-coded theme (`mode: "light"`, `density: "comfortable"`, `GuidePageDefaults.builtin()`),
   so the manifest carries those values for them and `applyGuidePage()` applies them after the app-wide
   default.

`mode: "system"` is applied as the ABSENCE of the `data-np-theme` attribute (removed, not set to the
literal string `"system"`) — that is what lets the `prefers-color-scheme` media query decide. Both
`applyThemeMode()`/`applyDensity()` in `shell.js.mustache` are the one place this logic lives; extend
them rather than re-deriving the cascade elsewhere.

**Scales and one focus ring** (C3, 2026-12-08). Besides the colours, `:root` declares additive scales that an app
`/theme.css` overrides like any other token: spacing `--np-space-1` to `-6` (4 to 32 px), radius `--np-radius-sm`,
`-md` (the base `--np-radius`), `-lg` and `-pill`, type `--np-text-xs` to `-xl` (11 to 20 px), elevation
`--np-elev-sm|md|lg`, motion `--np-dur-fast`, `--np-dur`, `--np-dur-slow` and `--np-ease`, the aliases `--np-focus`,
`--np-info` and `--np-font-mono`, and the eight-colour chart palette `--np-chart-1` to `-8`. In `business-ui-style` the
fallback of `--np-accent` is the shell's own `#0b5fff` everywhere (it used to be a different blue, `#1769aa`), the page
body and the frameless layout are `100dvh` tall so a phone's address bar does not cover them, and keyboard focus is ONE mechanism: a 2 px outline in
the `--np-focus` colour (default the accent) drawn by `body.npdev-shell-active *:focus-visible`, which survives
overflow clipping and forced-colors modes; a form control adds at most an accent border. The stylesheet is moving its
fixed pixel font sizes to the `--np-text-*` scale; many are still literal.

**Default look: radius, elevation, derived colours** (C4, 2026-12-09). The base `--np-radius` is 8 px; `--np-radius-sm`
(x 0.5) and `--np-radius-lg` (x 1.25 = 10 px, used by cards, panels and dialogs) are DERIVED from it, so a theme's
`shape.radius` (the engine writes `--np-radius`) moves the whole scale (`retro` and `windows` square every corner).
Two elevation levels: `--np-elev-sm` is a resting card (concept panel, gadget, row card), `--np-elev-lg` a floating
surface (dialog, menu, toast); `--np-elev-md` is still the chrome shadow the engine drives. Their dark values are visible
(a dark shadow on a dark page is not), and a theme whose elevation is `flat` or `bevel` switches the resting shadow off
(`flat` also swaps the floating shadow for a border ring) through `:root[data-np-elevation="..."]`. A dialog paints
`--np-surface-raised`. The table head (`--np-grid-head-bg`, `--np-grid-head-text`) and the new `--np-page-head-bg` (the
tinted band behind a concept page's title row: the accent at 6% over the surface) are `color-mix` formulas over the
ACTIVE theme's text/accent and surface, so every theme and both modes follow them;
`scripts/quality/check-themes.py` re-proves their contrast (>= 4.5:1) on every colour set of every built-in theme
whenever a percentage in `shell.css` changes, and `DefaultThemeRefreshTest` pins the values and that
`NPDevContract/themes/npdev-default.json` mirrors the shell token block.
The same pass removed the last hard-coded look: the active sidebar link's label is the accent pulled 20% toward the
text (`color-mix`), because the pure accent over its own tint fell under 4.5:1; the toggle's off track and an empty
rating star use `--np-border-strong` (the old `#c7ccd1` was 1.62:1 on the surface, under the 3:1 non-text floor);
the last extra blue is `--np-accent`; the floating panels that `shell.js` and the collaboration bell draw (quick
access, execution list, mobile drawers, recorder, bell) take `--np-elev-lg` and the radius scale; and the
experience pages' `.card` / `.panel` / `.widget` are cards on the same scale (`--np-radius-lg`, `--np-elev-sm`).

**Themes (THM-6..9).** Beyond light/dark, an app can use any `npdev-theme.v1` theme -- the same data file that
styles the NPDev Manager. A theme is DATA (thirteen hex colours, two font lists from a safe character set, a radius
0..24 and an elevation `flat|soft|bevel|glow`; schema `NPDevContract/themes/theme.schema.json`), never CSS, so a theme
from an AI or a stranger cannot inject styles or fetch anything. Three settings, in the same config envelope as
`ui.theme.mode`:

| Setting | Default | Meaning |
|---|---|---|
| `ui.theme.name` | `npdev-default` | The app's theme: a built-in (`npdev-default` = the default look: 8 px controls, 10 px cards, two elevation levels, `npdev-dark`, `npdev-light`, `retro`, `synth`, `farm`, `warm`, `windows`, `high-contrast`) or one of the app's own `themes/<id>.json` next to its `model.json`. |
| `ui.theme.choices` | empty | Comma-separated ids an END USER may pick in the Display menu, or `*` for every bundled theme. Empty = no theme picker (the author decides the look). |
| `ui.a11y.menu` | `true` | Show the Display menu: Appearance (Auto / Light / Dark), text size, motion, keyboard focus, text spacing, links, colour-blind safe status colours. On by default (owner decision 2026-12-08); `false` turns it off. |

At generation, `ThemeEmitter` validates every theme the app owns (structure and WCAG 2.2 contrast: 4.5:1 text, 3:1
control edges, 7:1 for `high-contrast`) and **fails generation** naming the file and the colour pair, e.g.
`themes/sunny.json: colors: textMuted on bg is 3.10:1, needs 4.5:1`. It then writes `static/themes/<id>.json` for the
app's theme, its choices and every `basedOn` ancestor, `static/themes/index.json`, the engine `static/npdev-theme.js`
(copied from `NPDevContract/themes/theme-engine.js`, the very file the Manager runs), `static/npdev-a11y.css` and
`static/npdev-display.js`. A theme is never fetched from anywhere at runtime: it is copied in here. The manifest's
`theme` block gains `name`, `choices` and `a11yMenu`.

`shell.js` loads `npdev-display.js` only when the app uses another theme, offers a choice, shows the menu, or this
browser already stored a choice -- an app that does none of those loads nothing extra and looks exactly as before.
The user's choice lives in `localStorage["npdev.display"]` (every access wrapped in try/catch) and wins over the app
default; a GuidePage's own `theme.accent` is applied after the theme. The sign-in, reset, invite, change-password and
security pages and the workbench pages load `npdev-display.js` too, and their own colour names read the shared
`--np-*` variables with their previous values as fallbacks. A **Skip to content** link is always the first focusable
element of the shell. `--np-danger` is now `var(--np-negative)` (it was `#d64545`, 4.38:1 on white, below AA for text).

**Aggregate Workbench pages** (`static/npdev-workbench/<Panel>.html`) are standalone pages that do not
load `shell.js`, but they link `/shell.css` (before their inline style) and `/theme.css` (last, harmless
when the app has none), and their page-local names (`--np-ink`, `--np-line`, `--np-danger`, ...) are
aliases of the shared tokens. So an app `/theme.css` and the OS dark mode (`prefers-color-scheme`)
restyle them like every other screen. An explicit app-wide `ui.theme.mode` of `dark` or `light` reaches them
too: `npdev-display.js` applies it on any page without `shell.js` (LOTE 3, 2026-12-08), as it does on the
sign-in pages and the peripheral pages.

**Peripheral pages** (LOTE 3, 2026-12-08): the info page, model surface, model authoring, widget catalogue, the
operator console (`/npdev-ui/`) and the build-time pages (control panel, verification, properties, app tree,
agent prompter) share ONE stylesheet, `/np-page.css` (classes `npp-*`), whose token block is copied from the
`np-tokens:begin` / `np-tokens:end` comments of `shell.css` by `PeripheralPageAssetsEmitter` -- the `:root` of
`shell.css` stays the single declaration site. Each page has a top strip with a "back to app" link to `/` and
follows the visitor's language (`npdev.ui.locale`) through the catalogue (`/np-page-i18n.js` or an inline
`NPDevI18n.use`), the app theme, `/theme.css` and the Display choices. `info.html` carries these assets inline,
because its `starter.html` copy is opened from `file://` with the app off.

**Authentication pages** (C5, 2026-12-08): sign in (`login.html`), reset password, invite user, change password and
security have no CSS of their own beyond what is unique to each: they link `/np-page.css` and carry `<body class="npa">`,
so the shared `.npa` block draws them from the `--np-*` tokens (card, form controls, banners, password show/hide and
Caps Lock hint, links, focus outline). The app theme, `/theme.css`, the visitor's Display choice and -- with Appearance
"Auto" -- the operating system's dark mode therefore reach them like every other screen. Element ids and the `.hidden`
toggle the pages' scripts and the browser routines use are unchanged; a page rule that overrides the shared block starts
with `.npa`; `--npa-card-w` and `--npa-primary-w` are the two tunables.

## Shared global states (W1.5 + S10)

Six states every surface needs -- loading, empty, error, permission-denied, no-results, offline --
are owned in ONE place, `shell.js.mustache`, and exposed on `window.NPDevShell` so any surface
(including an Untrusted Extension page) renders the same visual language instead of hand-rolling
its own placeholder:

- `renderLoading(container, { message })`
- `renderEmpty(container, { filtered, message, action: { label, onClick } })` -- `filtered` says
  whether this is "no data matching the current filter" (offer a clear-filter action) or "no data
  yet" (offer a create action); callers that can tell the difference should pass it.
- `renderError(container, { message, detail, action })` -- `message` is whatever the caller/server composed
  and is rendered through `textContent`, never `innerHTML` string concatenation (a caught error or a
  server-echoed message is not trusted markup); `detail` is the real reason, shown under it when there is one.
- `renderDenied(container, { reason })` -- `reason` is the SERVER's own denial reason; this never
  invents one. Wired to real data today: a concept form/detail field hidden by
  `field.permissionOverlay.visible === false` (the live `ui/bundle` response, not a declared
  `visibleWhen`) renders this instead of vanishing indistinguishably from a plain conditional hide.
  Extending it to a PanelAction's own `available:false` + `denial` object is a known next step, not
  done yet -- the bundle's `actions` catalog is still not consumed anywhere in the shell (see "The
  shell now also consumes this contract's bundle endpoint" below).
- `renderOffline(container, { message, retry: { label, onClick } })` -- S10: the disconnected
  surface. `message` and `retry` are caller-supplied; this only gives the notice a consistent,
  visually-distinct box (dashed border, muted), never guesses the network condition.
- `renderReadFailure(container, { error, message, retry, reason })` -- B12: the ONE answer to "a read failed" for every
  surface, chosen from `error.status` and `error.detail`. 403 is `renderDenied` (the caller's `reason`, else the
  server's own words); 401 offers sign-in; a real network failure is `renderOffline`; anything else is `renderError`
  with a heading and, under it, the real reason, plus Try again. **"You're offline" is said only for a network
  failure**: the browser reports it is offline, the fetch rejected, the status is 0, or the error has no status and no
  explanation of its own (the business UI's "can't reach the server" error). A failure that carries `error.detail`
  -- a gadget the shell refused to run (its required filter is empty: "Set minStock above"), or the `message` of the
  server's JSON error body, which the shell's `fetchJson` keeps -- is an error. Heading: a 4xx or a refusal "This could
  not be loaded." (`shell.state.readRejected`); a fault "Could not load this. Try again in a moment."
  (`shell.state.readFailed`). The generated query endpoint (`GET /api/queries/{name}`) answers each refusal with a
  JSON `message` so the gadget can show it (Spring Boot hides a bare `ResponseStatusException`'s reason by default).

All five render through `stateBox`/`appendStateLine` helpers that only ever set `textContent`, and
are styled purely from the density/theme tokens documented above (`.npdev-shell-state*` in
`shell.css.mustache`) -- a caller passing a server- or user-composed string can't reintroduce an XSS
sink by construction.

### The shell now also consumes this contract's bundle endpoint (Path A P6.2)

`./generated-ui-manifest.json` remains the shell's structural source of truth (routes, panels, nav) —
this contract's bundle endpoint has no equivalent (`panels` is explicitly not exposed here; see "The
platform's catalogs" above), so it cannot replace the manifest, only refine it. At boot,
`business-ui-app.mustache` additionally fetches `GET .../ui/bundle?concept=X` once for every visible
concept (`fetchUiContractBundle`) and overlays the response's permission-filtered `fields` (matched to
the manifest's own fields by `name`/`fieldPath`) onto that concept's manifest fields
(`applyUiContractFieldOverlay`) — `isFieldVisible`/`isFieldReadonlyByCondition` consult the overlay
first, so a field the caller cannot actually read/write is hidden/read-only using the SERVER's real
per-actor answer, not just the declared-presence guess `field.accessWriteScoped` provided before.

Two conditions degrade to the manifest's prior (unfiltered) behavior, never a broken page: a fetch
failure (network error, non-2xx), or a `schemaVersion` outside `NpdevUiShellVersion`'s declared compat
range (compared numerically off the trailing `.vN`). Either logs `console.warn` plus a one-time
"Live permission data unavailable..." toast (`warnUiContractDegraded`) so the degradation is visible,
not silent. The bundle's `actions` catalog (declared PanelActions — label/confirmation/danger-level) is
NOT consumed: the manifest's own concept `actions` are a different, simpler concept (fixed
create/display/update/delete flags), not the same catalog, so overlaying one onto the other would
conflate two unrelated concerns — left as a known, accepted boundary rather than force a shoehorned
merge. Declared Panels/Store/Box View sections are likewise not covered (no concept to scope by).

## Panel slots — hand-authored regions inside a generated panel (`layout.slots`)

A declared panel (a `kind: "custom"` screen's `panel` block) can mount app-owned components around or instead of its generated body:

```json
"layout": { "type": "table", "slots": [
  { "placement": "above", "component": "order-kpi-strip", "label": "Order KPIs" },
  { "placement": "below", "component": "order-timeline" } ] }
```

- `placement` is `above` or `below` the generated body, or `replace` for the body itself (at most one
  `replace` per panel). `component` is a file name: the app's own `web/regions/<component>.js`, loaded on
  demand from `/regions/<component>.js`, which calls `window.npdev.regions.register(name, {mount, update, unmount})`.
  This is the same registry and file convention the Aggregate Workbench uses for `transaction.regions`.
- Slots mount only after the panel's data has loaded. `mount(el, api)` runs once, `update(api)` on every later
  render, so the component keeps its own DOM. `api` is a frozen, narrowed object: `panel` (the panel name),
  `data` (a copy of the panel's data keyed by data source; a concept-bound data source's rows are record
  envelopes `{tenantId, concept, id, data: {...fields}}`, so read fields from `row.data`), `refresh()` (reload the panel) and
  `invoke(actionName, data)` (run one of the panel's own declared actions). A slot never gets the page's
  fetch, state or DOM, so it works through the generated wiring and not around it.
- A component that is missing or fails to load shows a visible "not registered" note, never a blank.
- The live panel response (`GET /api/runtime/metadata/ui/panels/{name}`) echoes `layout.slots` only when
  the panel declares them.

## Console and dashboard layouts — declarative widgets (`layout.widgets`)

A declared panel (a `kind: "custom"` screen's `panel` block) can render as an **operator console** (`layout.type: "console"`) or a
**dashboard** (`"dashboard"`): instead of the generic data-source tables it draws a 4-column grid of
`layout.widgets[]`, all computed in the browser from the panel's own data sources.

```json
"layout": { "type": "dashboard", "widgets": [
  { "kind": "tile",  "title": "Open", "dataSource": "tickets", "filter": { "field": "status", "equals": "OPEN" } },
  { "kind": "tile",  "title": "Average priority", "dataSource": "tickets", "aggregate": "avg", "field": "priority" },
  { "kind": "chart", "title": "By status", "dataSource": "tickets", "chart": "bar", "groupBy": "status" } ] }
```

| `kind` | What it draws | Needs |
|---|---|---|
| `tile` | one aggregate number | `dataSource`; `aggregate` (default `count`; `sum`/`avg`/`min`/`max` need `field`); optional `filter` |
| `chart` | the aggregate per distinct `groupBy` value, as `bar`, `line` or `donut` (inline SVG, no library) | `dataSource`, `chart`, `groupBy`; same `aggregate`/`field`/`filter` as a tile |
| `actions` | the panel's action buttons and their inline inputs | none; at most one per panel |
| `history` | this browser session's action runs, newest first, with status | none; at most one per panel |
| `table` | one data source's rows, with the usual row operations | `dataSource` |

- `title` heads the card; `span` (1-4) is its width in the grid (tiles 1, charts 2, everything else 4 by default).
- A `console` is for flow-driven screens: a few status tiles, the `actions` widget (each action may declare
  `inputFields` for a small inline form) and a `history` of what ran. A `dashboard` is for read-only
  analytics. The two differ only in intent; both accept every widget kind.
- Validation refuses a widget over an undeclared data source, a non-`count` aggregate without `field`, a
  chart without a kind or `groupBy`, a field that is not on the data source's concept, a second `actions` or
  `history` widget, and widgets on a `table`/`grid` layout. A console or dashboard with no widgets is an error.
- Rows are record envelopes (see "Panel slots"); widgets read fields from `row.data`. Aggregation happens
  client-side over the rows the panel response already returned, so it needs no new endpoint and sees only what
  the caller may read. **Known limit:** the panel endpoint returns at most 1000 rows per data source (the
  `PANEL_ROW_CAP`, unless the bound query declares its own `limit`) and, unlike the list API's
  `X-List-Truncated`, does not say when it cut the list. A tile or chart over a table larger than that counts only
  the returned rows, silently. For large tables, bind the data source to a query that already aggregates (a
  `groupBy` query) instead of the raw concept.
- After an action runs the panel reloads and every widget recomputes; the action is added to `history`.
- The live panel response echoes `layout.widgets` only when the panel declares them.

## Aggregate workbench depth — three editable levels

An aggregate's workbench (a `screens[]` entry of `kind: "workbench"` whose `concept` is the aggregate root and whose settings sit under `admin`) renders as a standalone workbench page
(`/npdev-workbench/<Panel>Workbench.html`) over the aggregate's owned-collection tree:

| Level | Descriptor key | What the page draws |
|---|---|---|
| 1 | `sections[]` | a master grid per first-level collection; selecting a row shows its bands |
| 2 | `sections[].bands[]` | one parallel grid per child collection of the selected row; selecting a band row (when it has child collections) shows its sub-bands |
| 3 | `sections[].bands[].bands[]` | one grid per child collection of the selected band row, titled by collection, with add / remove row |

- Every level is editable in the browser, carries the same `columns` / `readOnlyColumns` shape, and is saved
  by the page's single Save, which posts the whole tree to `POST /api/runtime/aggregate/{aggregate}`
  (the server loads and commits the tree recursively, so depth is not a server concern).
- Component regions, band pickers and `visibleWhen` are declared per section and per band (addresses
  `<collection>` and `<collection>.<band>`); a sub-band always renders as the generated grid. Its descriptor
  `address` is `<collection>.<band>.<subBand>`.
- Collections nested **deeper than three levels** are still loaded, kept in the draft and saved unchanged, but
  the page draws no grid for them; validation warns ("nests collections N levels deep").
- Derived `sum(a[].b[].c[].d)` expressions already walk any depth.

## Client-side expressions — live computed columns and derived values

Every generated app serves `/npdev-expr.js`, the browser twin of the server's expression engine
(`ComputedExpression`): the same grammar, coercion and null rules, so an expression that validates on the
server evaluates to the same value in the browser with **no server round trip**. The two are pinned to one
shared fixture (`NPDevContract/dsl/src/test/resources/expr-parity.json`): the Java test and
`scripts/quality/check-client-expr-parity.py` both replay it.

**Language.** Number / string (`'..'` or `".."`, no escapes) / `true` / `false` / `null` literals; field
references, dotted (`customer.tier`) and optionally `$`-prefixed (`$root.discount`); `+ - * / %`; comparison
`== != < <= > >=`; logical `&& || !`; unary `-`; parentheses. Arithmetic treats a missing or non-numeric operand
as 0 and division by zero as 0; `+` concatenates unless both sides are numeric (including numeric strings);
`==` compares numerically when both sides look numeric, otherwise as text, and `null == null` only.
In the browser a function must be supplied by the host page; none are built in, exactly like the server's
computed columns. The one deliberate difference from the JVM: numbers print with JavaScript's formatting
(`1e21`, not `1.0E21`).

**Per-row computed columns** (`transaction.computed[]` with `collection`). On an aggregate-bound workbench,

```json
"transaction": { "computed": [
  { "col": "cost", "expr": "hours * $root.rate", "collection": "phases.tasks.subtasks" } ] }
```

adds a read-only `cost` column to every row of that section (`itens`), band (`itens.posicoes`) or sub-band, recomputed on
every keystroke from the row's own fields plus `$root.<header field>`. Validation refuses a `collection` that is not
a path of the aggregate, a field that is not on that collection's concept (or `$root.` field not on the root), and
`collection` anywhere but an aggregate-bound `transaction`. Without `collection`, `computed[]` keeps its old meaning
(applied by the server when the panel loads).

**Derived values** (`transaction.derivedFields`, client tier). An expression with the legacy `[]` path syntax
(`sum(itens[].qty)`) behaves as before. Any other expression is a full expression of the language above, evaluated
over the draft, with five aggregate functions over a collection path written with dots, flattening nested arrays:
`sum(a.b.c)`, `count(a.b)`, `avg(...)`, `min(...)`, `max(...)`. For example `sum(phases.tasks.subtasks.hours) * rate`
or `count(itens) > 0`. The derived banner recomputes on every keystroke too. A derived expression that does not
parse is a validation error.

## View renderers (`window.NPDevViews`)

New business-UI list views and detail-dialog sections do NOT grow `business-ui-app.mustache`. They
are plain static files under `NPDevGenerator/generator/src/main/resources/npdev-templates/static-assets/business-ui/views/`,
listed in `BusinessUiEmitter.BUSINESS_UI_VIEW_ASSETS`, copied verbatim (`TemplateEngine.raw`, so they
are NOT Mustache and `{{` is safe in them) to `static/npdev-business-ui/views/`, and loaded by one
`<script src="./views/<name>.js">` tag in `business-ui-index.mustache` after `./views/registry.js` and
before `./app.js`. The index carries no model data; whatever a view needs per concept goes in the
concept node of `generated-ui-manifest.json`.

- **List views.** `NPDevViews.register(name, { render(ctx), pageSize, label })`. A concept's manifest
  node carries `views`, always starting with `"table"`; a name is offered in the Table | ... switcher
  only if it is in that list AND its script registered it. With `views: ["table"]` there is no
  switcher and the grid is unchanged. The chosen view is remembered per concept in `localStorage`.
  A view that throws falls back to the table with a toast. `render(ctx)` returns an HTMLElement;
  `ctx` is documented at the top of `views/registry.js`: `concept`, `records`, `totalElements`, and
  `helpers.{openDetails, openForm, setField, reload, notify, listParams, fetchJson, headers, field,
  renderValue, recordTitle}`. Writes go through `helpers.setField`, i.e. `POST {endpointBase}/batch`
  `setField`, so permissions, invariants and audit apply (read `results[0].ok`: the endpoint answers
  200 even when a row fails).
- **Detail sections.** `NPDevViews.registerDetailSection(name, { render(ctx) })`; every registered
  section is rendered by `openDetails` below the field rows, in registration order, and a section that
  throws is logged and skipped. `ctx = { concept, record, helpers: { fetchJson, headers, field,
  renderValue, renderReadFailure, canRestore(field), restoreValue(field, value), setField(fieldName, value),
  notify, close } }`. The built-in section is **History**
  (`views/history.js`): a "Show history" button that loads
  `GET /api/audit?resourceType=<CONCEPT UPPERCASED>&resourceId=<id>&limit=50` on click and lists each
  change (time, actor, Created/Updated/Deleted, and a field / before / after table using the concept's
  field labels). The data is the CRUD audit trail: `GeneratedCrudRuntimeSupport.appendCrudAudit`
  writes `meta.fieldChanges` (a JSON string of `{field, before, after}`, sorted by field name) next to
  the legacy `meta.fieldDiff` string, and `***` replaces both sides of any `sensitive: true` or
  password-widget field. Reading `/api/audit` needs the audit permission (`READ_AUDIT`, ADMIN by
  default): a user without it sees "Change history is visible to users with the audit permission."
  rather than an error. Widening it to every record reader needs its own endpoint that first runs the
  record's read authorization, and is deliberately not done.
  Under a past value, **Restore this value** puts that one field back. It is offered only for an allowed
  update, when the value differs from what the record holds now, and when the edit form would let this
  person change the field (the update permission; not hidden, disabled or read-only on this record; not an
  object, array, file, multiselect or password; not the lifecycle status field, which moves only along
  declared transitions; not a redacted value). It writes through the record's
  ordinary update, `PUT {endpointBase}/{id}` with the record's `version`, so permissions, rules and audit
  apply and a record changed meanwhile is refused. Row-level write rules are not predicted in the browser:
  the server refuses and its message is shown.
- **Comments (`views/comments.js`, PROC-5).** Rendered only for a concept whose manifest node carries
  `collaboration.comments` (model: `"collaboration": { "comments": true, "attachments": true }`). With
  `attachments`, an "Attach file" control uploads into the same thread
  (`POST .../attachments`, multipart; limit `npdev.collab.attachments.max-bytes` 10 MiB, types
  `npdev.collab.attachments.content-types`) and each file downloads from
  `GET .../attachments/{commentId}`, gated by the record's read access (not `/api/files`). The orphan
  sweeper treats live attachment keys as referenced.
  A list (author, time, plain-text body) plus a box to post; `@username` in a comment notifies that
  user when the in-app notification bell is installed. Served by
  `/api/records/{concept}/{id}/comments`, gated by the record's own read access: a caller who cannot
  read the row gets 404, never 403. Bodies are rendered with `textContent` only. The mentioned user is
  not checked for read access to the record in v1 (they get the same 404).
- **Board (`views/board.js`).** Appears (concept `views` gains `"board"`, manifest gains `concept.board`
  from `BoardManifestBuilder`) for any concept with a `lifecycle` whose status field is an enum, or any
  concept whose existing `ui.defaultGroup` names an enum field. No new DSL key. Columns are the
  lifecycle states (declaration order) or the enum values; rows with an empty/unknown value go to a
  trailing "—" column. A card moves by drag-and-drop or its "Move to" select (the touch/keyboard
  path). Illegal drop targets are greyed out from the declared lifecycle transitions, but that is UX
  only: every move is `POST {endpointBase}/batch` `setField`, so the server still enforces
  `status_transition_not_allowed`, `status_transition_requires_field` and
  `status_transition_guard_failed`, and the refusal surfaces as a red toast with the card unmoved. A
  transition that declares `requiredPayload` opens the edit form pre-set to the target instead. The
  board loads at most 100 rows (the CRUD controller's `MAX_PAGE_SIZE`) and shows "Showing N of M" when
  the filter matches more; it does not page inside columns.
- **Status choices.** For a lifecycle status the edit form, the board and "Set field" offer the stored state and
  the states a declared transition reaches from it. A transition whose guard asks only for roles
  (`$user.roles.contains('X')`, joined by `||`) is offered only to who holds one of them; any other guard is
  offered and the server decides. A view that loads its own rows declares `ownWindow: true` and gets no pager.
- **Menu outside the business UI.** A shell page that is not the business UI shows Home and the entries the
  business UI last drew for this account and language (`localStorage` `npdev.offline.v1:nav:<tenant>|<actor>`,
  wiped at sign-out); before that, Home alone.
- **Ready lists (manifest `concept.readyLists`).** Every plain query of a concept that runs with no required
  parameter (not aggregate, not one the shell runs itself) is offered on the concept's list screen as a choice
  beside the search box: `{query, label, rolesNeeded?}`, built by `ReadyLists`. While one is chosen, search, column
  filters, sorting and the other views are off, and rows come from `GET /api/queries/{name}`, which still decides
  every time. A list that filters or sorts on a field whose read rule asks only for roles carries `rolesNeeded`
  (the person must hold one role of every group); a field with any other read rule, or a sensitive field, keeps the
  list out.
- **Write-ruled fields (manifest field `accessWriteRoles`).** When a field's `access.write` asks only for roles,
  the manifest lists them and the screens lock the field for whoever holds none of them; a rule about the record
  itself is left to the server and the field stays open. A field the screen refuses is not sent on save.
  `accessWriteScoped` still says that the field has a write rule.

- **Calendar (`views/calendar.js`).** Appears (concept `views` gains `"calendar"`) for any concept with at
  least one visible `date` or `datetime` field. A Monday-first 6x7 month grid with prev / Today / next;
  each record is a chip on its day (click opens details), three chips per day plus "+N more", and a
  field picker when the concept has several date fields (remembered per concept in `localStorage`; the
  default is the first declared one). No DSL key. The view fetches its own window per visible month:
  the grid's current `filter` / `where` / sort are kept and `<field>:gte:<first grid day>` and
  `<field>:lte:<last grid day>` clauses are appended (`datetime` bounds get `T00:00:00` / `T23:59:59`),
  `size=100` sorted by that field, so a column filter set in Table view still applies. A day is the
  viewer's local day. The list API's `where` DSL (`field:operator:value`, clauses joined by `,` or `;`,
  so never a comma inside a value) accepts `eq`, `ne`, `contains` and, since this view, the range
  operators `gt`, `gte`, `lt`, `lte`: ISO dates and datetimes compare as text, numbers numerically on
  the in-memory (free-text `filter`) path, and a row with no value never matches a range operator.
  More than 100 records in the window shows "Showing N of M in this range".
- **Global features (`views/search.js`).** `NPDevViews.registerGlobal(name, { init(appCtx) })`;
  `bootstrap()` calls every registered global's `init` once, right after `NPDevShell.mount`, with
  `appCtx = { manifest, visibleConcepts(), fetchJson, headers, trackModalRoot(element, open),
  openDetails(conceptName, record) }` (`trackModalRoot` makes the page behind a feature's own dialog
  inert while it is open). The
  built-in global is the **search palette** (Ctrl+K / Cmd+K, `/` outside an input, or the top-bar
  button). It makes one request, `GET /api/search?q=<q>&limit=5` (also `/api/v1/search`), served by
  `GlobalSearchController` and `GlobalSearchService` on the server: the search runs once, server side,
  and goes through the same gateway as a normal list, so read permission, row rules, tenant and field
  visibility apply. A concept the caller may not read is skipped, and a `sensitive` field is never
  searched or returned. Only the concept's `filterable` fields are searched, and a concept with none is
  not searched. The palette is debounced 300 ms and needs at least 2 characters. Apps generated before
  the endpoint existed (404 or 405 from `/api/search`) fall back to the older per-concept fan-out: one
  list call per visible concept with a `filterable` field, at most 6 in flight, so permissions are still
  the grid's. Each concept's free-text match is bounded by `ConceptQuery.MAX_LIMIT` (1000 rows scanned
  per concept), so a hit may be missing in a very large table: refine the query.

## Selection tools on a list grid (`ui.selectionTools`)

The generic record grid (the table of a concept's rows) always has a checkbox per row, a select-all
checkbox in the header, and a bar above the grid once a row is ticked with **Select all**, **Deselect
all**, **Set field…** and **Delete selected**. Three more tools sit in that bar **by default**; a concept
turns them off with `selectionTools: false`:

```json
{ "name": "Invoice", "ui": { "selectionTools": false } }
```

| Button | What it does |
|---|---|
| **Open selected** | Opens the ticked rows together in one dialog, one section per row, instead of one dialog per row. |
| **Copy selected** | Puts the ticked rows on the clipboard as tab-separated cells with a header row, so a paste lands in Excel or Sheets as a grid. |
| **Download selected** | Merges the ticked rows into one `<Concept>-selected.csv`. |

Rules: concept-level only (declaring it on a field is a validation error); on unless the concept declares
it `false`; selection is per page of the grid, so
the tools act on the rows ticked on the page in view; columns are the ones the grid shows; a value that
starts with `=`, `+`, `-` or `@` is prefixed with `'` on copy and download so a spreadsheet cannot run it
as a formula, the same rule Export CSV already applies. The manifest carries `selectionTools: false` on
the concept only when it opts out, so a manifest that predates the option is unchanged.

## List, detail and menu behaviour (UI review, 2026-12-08)

What the generated business UI does by default on its list, detail and menu screens. None of it needs a model key;
where an existing key takes part it is named.

**Columns.** A list opens with the columns `list.defaultColumns` names in the manifest. The key is present only when
it trims something: a concept with more than 7 columns keeps the first 7, and a generated UUID `id` column is always
left out (a string or number key stays). A concept whose declared panel names its own columns is never trimmed. The
**Columns** toggle above the grid is always offered when the list has two or more columns, whether or not the model
declares a `views__<Concept>` property. Each checkbox is remembered in this browser, per concept
(`localStorage["npdev.businessUi.columns.<Concept>"]`), and wins over the default on the next visit; one column always
stays visible, and a stored choice that would hide every column (the model changed under it) is ignored. Where the
model declares `views__<Concept>`, a saved view can still carry its own column set.

**Order and the Id column.** Until the person sorts, a list opens in the first of these orders that applies: the
concept's own `ui.defaultSort` (`"-field"`, `"field desc"`, `"field asc"` or `"field"`, naming a sortable field);
else its date or datetime field, newest first (a name containing "creat" wins, then "updat" or "modif", then the
first declared); else its display-label field A to Z; else the Id. The opening order is derived from the declared
field order only, so the manifest stays byte-stable. The Id column is not among the opening columns for a UUID key
(see Columns; the toggle brings it back), and the detail screen shows it last, muted.

**Dates and long text.** In a list cell AND in the record detail a `date` or `datetime` value is written in the visitor's
language (`08/12/2026` in pt, `12/08/2026` in en; a datetime adds hh:mm; one formatter serves both). A date-only value is
built from its parts, never parsed as UTC midnight, so it cannot slip a day; a value that is not a valid date shows as
stored, and the cell's (or the detail value's) tooltip carries the stored text. A string longer than 60 characters, and a reference cell whose label is longer than
60, is cut to two lines (a CSS line clamp on an inner `.cell-clamp` span; the whole text stays in the DOM, and for a
string also in the tooltip). On a phone-width screen, where each row is a card of "label: value" lines, such a cell
(`td.cell-long`) becomes a plain block, label above and text below, so the clamp still shows its ellipsis instead of
being flattened by the card's flex row. The detail screen keeps the whole text; print and CSV keep the stored values
(dates included).

**Status badges.** An enum option's `badgeHint` folds into one of five tones: `success`, `ok` or `positive` is
positive; `warning` or `warn`, warning; `danger`, `error` or `negative`, negative; `info` or `progress`, info;
`neutral` or `muted`, neutral. An unknown hint reads as neutral; an option with no hint has no tone (plain text in
the grid, the base chip in a role experience). The badge is the tone's theme colour (`--np-positive`, `--np-warning`,
`--np-negative`, `--np-accent`, `--np-text-muted`) at 14% over the surface with the text pulled 30% toward the body
text, which holds 4.5:1 in light, dark and the high-contrast theme. The grid (`.enum-badge--<tone>`) and the role
experiences (`.badge--<tone>`) share the five tones; the two tone tables are twins, kept identical by
`BusinessUiEmitterBadgeToneTest`. The older `.badge-success|info|warning|danger|progress|neutral` class names stay
(the admin panels and the bulk bar use them directly) and take the same tone colours.

**Nothing to open, and choosing.** A signed-in account that is not the super user, may open no concept and sees no
declared panel gets one empty-state card (an inbox icon and "Your account cannot open anything in this app yet. Ask
an administrator for access.", id `app.empty.nothingForYou`, English and Portuguese) instead of a blank page. In a
create or edit form an enum field's select opens on an empty entry labelled "— choose —" (`panels.form.choose`,
"— escolha —" in pt) instead of a blank line; its value is still the empty string until the person picks.

**Detail screen.** Opening one record shows a header: the record's name on the left, **Edit** and **Delete** on
the right. The name is the first non-empty field called `displayName`, `name`, `title`, `label`, `fullName`,
`subject`, `code`, `number` or `reference` (in declared order), else the first non-empty text field, shortened to
60 characters; a record with neither shows the concept's singular name, never its UUID. The two buttons do what the
grid's row buttons do; unlike the grid (which always offers Edit, and Delete unless the server's delete hint refuses
the row), the dialog offers them only when the caller's permission allows `update` or `delete`, hides Delete when the
server's delete hint for that row is false, and closes after Delete only when the row is really gone. The dialog opens
with the focus on Close, so a stray Enter never starts an edit. The Id row sits last, small and muted, label and value
on one line. From 900 px up the dialog widens (to 920 px at most) and lays the field rows out in two columns.
"Open selected" (several records in one dialog) keeps the plain single-column rows, without the header.

**Menu.** The platform's own entries (the admin concepts, Store, Box Inspector, Promotion and Executions for the
super user; Model map for ADMIN or SUPERUSER) sit in ONE sidebar group named **Administration** (id
`shell.nav.administration`), which replaces the always-open "NPDev" header. The group starts shut. Opening it is
remembered in this browser (`localStorage["npdev.shell.openedGroups"]`), and it opens by itself, without being
remembered, when it holds the current page: on the first paint AND after every hash change (a typed or bookmarked
URL, back/forward, a drill-down, the escape hatch below), so the page the person is on is never highlighted inside a
shut group. A drill-down hash (`#concept-X?where=...`) keeps its link highlighted. Entry labels and `href`s are
unchanged. The groups of the app's own
entries (the derived Data and Panels groups and any `appShell.navigation` group) are collapsible too: they start open
and remember being shut (`localStorage["npdev.shell.collapsedGroups"]`). A shut group's links stay in the DOM but are
not displayed, so a browser routine that clicks an entry by its label must open the group first (or navigate by
`href`).

**Escape hatch.** A concept with `ui.frame.mode` `minimal` hides the sidebar and shows a "Back to app" link. It leads to
where the app lands: the model's pinned `appShell.defaultRoute`, else Home (when the account has Home), else the first
full-frame screen. A screen that is itself `minimal` or `none` is passed over (it is no way back); for a super user the
target is never an alphabetically-first platform table.

**Column filters.** The per-column filter row of a list is shut by default: a **Filters** button in the toolbar (a funnel
icon, `app.filter.columnFilters`) opens it and moves the focus into its first box. The row opens by itself, and the
button shows the number of active filters (tooltip `app.filter.columnFiltersActive`), whenever a column filter already
holds a value, so a filtered list never looks unfiltered. The choice is kept per panel while the page stays open. On a
phone-width screen the list is cards and the button is not offered. A `filterable` text or enum column gets a box or a
list; a single reference column gets the form's reference combobox (no Browse) with `=` / `≠`, filters by the picked
record's id, and the summary names the record by its label -- without the manifest's `filterable` flag, which also feeds
the server's free-text and global search where an id does not belong.

**Table or cards.** A list is a table, or cards: each row a card of "label: value" lines, its first field as the bold
title, the Id muted at the bottom, the row actions last. Up to 768 px wide the list is always cards. Above that it is a
table until the person presses **Cards** (a four-squares icon, `app.views.cards`, in the toolbar beside Filters; it is
a toggle button, `aria-pressed`, and is not offered on a phone). Then the cards sit side by side, as many columns as
fit 260 px, and the choice is kept in this browser per concept (`localStorage` key `npdev.businessUi.layout.<Concept>`,
`cards` or `table`; anything else is a table). One CSS rule set draws the cards (`.concept-panel.as-cards`) and the
page script switches the class on, below 769 px and for the stored choice, so a phone and a wide screen cannot drift
apart. The first tab of the view switcher names the layout on screen (**Table** while the list is a table, **Cards**
while it is cards) and follows both the toggle and the breakpoint. Cards sit inside the panel with 16 px of inner
spacing on every side, so the first card never touches the Select all bar, and a card's action buttons use the whole
card width. In cards the column headers and the per-column filter row have no home, so the Filters button is hidden and
a **Sort by** select with a direction button (`app.sort.label`, `app.sort.default`, `app.sort.ascending`,
`app.sort.descending`) stands in for header sorting: it offers the sortable columns, sets the same sort a header click
sets (a new column starts ascending; the button reverses it), and the toolbar search keeps working with it. The toggle
and the sort belong to the list: a board or calendar view shows neither. The toolbar wraps instead of overflowing; above
1100 px the Filter box grows with the screen (up to 560 px), the view tabs start where it starts, and a column filter
wraps its operator and value inside a narrow column. A calendar month on a phone is an agenda: only the days that hold
records, each with its weekday and the full titles, and an empty month says so (`views.calendar.empty`). Inside the
shell the Select all bar sticks to the top of the page while a long list scrolls, because the business UI's workspace
box is not an overflow ancestor there (a standalone page without the shell still scrolls the workspace itself).

**Menu with many packs.** When the app's own entries number more than 15 and come from more than one pack, the derived
Data group is split into one collapsible group per pack, titled with the pack id read as a name (`professional-registry` becomes
"Professional registry"; the manifest concept carries its `origin`); the concepts the app itself declared stay under **Data**. Past 12 links the sidebar shows a **Filter the
menu** box (`shell.nav.filterLabel`) that hides the entries, and the groups with no match, as the person types; while a
filter is typed every group with a match is open. Past 40 own entries the groups after the first start shut.

**Forms.** A form whose model gives no `formColumns` flows its short fields (numbers, dates, choices, yes/no) side by side
as far as the dialog allows (at least 260 px a column) and gives text, reference and file fields the whole row; a model
that sets `formColumns` keeps exactly that grid. In a tab with more than 8 fields and at least 3 optional ones, the
required fields (`required` or `requiredWhen`) come first and the optional ones sit under a **More fields (n)** block
(`app.form.moreFields`) that starts shut. It opens by itself when an edit holds a value in one of them, and when a save
is refused on one (`revealFieldTab` opens the block as it opens the tab). A field whose write access the server
restricts shows a lock next to its label instead of the word "restricted"; the word stays for a screen reader and in the
tooltip.

**Field help.** A field's own text under its input, from what the model already says and no new key: `ui.description`
and nothing else (the field's top-level `description` is a developer note and is never shown to the person filling the
form). It is one short muted line (`.field-help`, `--np-text-muted`, which
holds 4.5:1 in light and dark) in plain text, never markup, and `aria-describedby` on the control a person focuses links
to it: the visible box of a reference picker rather than its hidden id, the checkbox of a yes/no. The link is merged
with what is already there (a file field's status, a refused save's error note), and clearing an error keeps the help.
A field with no text draws nothing and adds no `aria-describedby`; the manifest field carries `description` only when
there is one. The text is the author's own words in the author's language, not a platform catalogue string.

**Placeholder.** `ui.placeholder` is the hint inside an empty text-like input (text, email, tel, url, password, number,
textarea), shown exactly as the model wrote it (model text, not catalogue text). The manifest field carries `placeholder`
only when there is one. A date, datetime-local or colour control, a select and a reference combobox keep their own
wording (the browser draws no placeholder there, or the platform's catalogue text is the hint).

**Datetime fields.** A stored datetime is an instant (UTC, `...Z`). The form's `datetime-local` control shows it in the
person's local time (`yyyy-MM-ddTHH:mm[:ss[.fff]]`; a value ending in `Z` would be refused by the control and show
empty) and saves the control's text back as the UTC instant it names. A control the person did not touch is saved as
the stored text itself, so open and save without a change never rewrites the value.

## Delete, Undo and Trash (`softDelete`)

A concept with `"softDelete": true` gets the Undo, Trash and restore described here when its CRUD goes through
the kernel (the default). Without `softDelete`, a delete is permanent. With `softDelete` and
`crud.kernelControlled=false`, the row is still only marked as deleted, but there is no Trash list and no Undo.

**Screen.** A delete, single or bulk, shows a toast with **Undo** (about 20 seconds). The list toolbar has a
**Trash** button, only for a person who may delete there, listing deleted rows newest first, each with
**Restore**. Row deletes inside declared panels and admin panels offer no Undo, and the workbench page is
unchanged. There is no empty-trash action: the rows and their files stay.

**API.** A UI you write yourself uses the same two calls.

| Call | Needs | Answers |
|---|---|---|
| `GET /api/concepts/{route}/deleted` | list and delete permission; tenant, `access.read`, `access.delete` row rules and field masking apply | `{"content": [...], "truncated": true/false}`, at most the 1000 most recently deleted (the row rules apply after that cap, so fewer can show) |
| `POST /api/concepts/{route}/{id}/restore` | delete permission and the row's delete rule; audited | 204; 404 `not_in_trash`; 409 when a unique value it holds is taken; 422 when a referenced record is gone or an invariant no longer holds |

On H2 and MySQL the unique check of a restore can race a concurrent insert of the same value.

## Users screen (`/users.html`)

In an app with JWT sign-in (`auth.mode: jwt`) and the identity pack, a person with the `ADMIN` role finds **Users**
in the account menu: the people of their own workspace with roles and last sign-in; invite, change roles,
deactivate and reactivate, reset another person's two-step sign-in, end their sessions (API under
`/api/app-users`). The server decides: own workspace only, the caller must hold `ADMIN` in the database,
`SUPERUSER` is never offered or granted, and through this screen nobody deactivates themselves or drops their own
`ADMIN`. Changes and refusals by these rules are audited. A deactivated account is answered 401
`account_disabled` even with a token that is still valid. Ending sessions also disconnects the apps the person
connected through OAuth; API keys are not sessions and are not revoked by it. Do not generate your own
user-management screen.

## Mobile layout (768 px breakpoint)

At 768 px and below the shell injects one responsive block (`injectResponsiveShellStyle` in
`shell.js`): the left nav becomes an off-canvas drawer opened by the top-bar menu button, and, since
UI-7, the right gadget rail (KPIs, charts, tables, recents, fragments) becomes a drawer from the
right, opened by the rail toggle, which stays visible. Only one drawer is open at a time (opening
one closes the other), and the shared backdrop, Escape, or growing the viewport past 768 px closes
them. The desktop collapsed state (and its `localStorage` key) is untouched above the breakpoint. A
page whose GuidePage has no right region still hides both the rail and its toggle.

**Photos and keyboards.** Record forms and role-experience forms behave the same (one helper, `views/mobile.js`).
On a touch device a `file` field that takes only images (`file.contentTypes` all `image/*`, or none declared and a
name containing photo, picture or foto) shows **Take photo**. A jpeg, png, webp, heic or bmp over 2048 px or over
the field's byte limit is redrawn smaller in the browser before upload; if that fails the original is sent. A
`ui.widget` of `email`, `tel` or `url` sets the matching keyboard and autofill; a plain text field whose name says
email, phone or website gets the keyboard hint only, with no new validation.

## Tablet tier (769-1100 px) and dialogs

Between 769 and 1100 px the shell narrows its rails (left nav 200 px, right rail 240 px) and drops the
clock and company name from the top bar; a list screen wraps its toolbar under the title, lets the
filters fill the row, stacks the column filters, breaks grid cells between words, and reflows a
multi-column form into as many 220 px columns as fit (a model's `formColumns` is ignored there). At 1100
px and below, tablet and phone alike, the toolbar keeps New / Refresh / Clear in view and folds the other
actions (exports, import, print, report downloads) into a "More" menu. A dialog (create/edit form, details,
import, bulk set-field, the unsaved-changes prompt) scrolls as one box: its header sticks to the top and, where
it has one, its action row sticks to the bottom, painted with the theme's surface colour and border so
Save and Cancel stay reachable on a long form in light and dark alike; an inline (non-modal) form keeps its action row in
the flow. At 768 px and below the dialog becomes a bottom sheet: full width, anchored to the bottom edge,
rounded top corners, at most 90% of the viewport tall, sliding up on entrance (no motion when the user
prefers reduced motion), with the action row padded by the device's bottom safe-area inset.

## Dashboard filter bar

A GuidePage gadget (`kpi` / `bar` / `line` / `donut` / `table`) bound to a query that declares `parameters`
carries them in its manifest node (`gadgets[].parameters`: `name`, `type`, `required`). When any
gadget on the page has parameters, `shell.js` shows one `.npdev-shell-gadget-filters` bar above the
gadgets with one input per distinct parameter name (date picker for `date`, number for
`integer`/`decimal`, text otherwise). A `date` parameter defaults to the first day of the current
month for names starting with `from` / `start` / `since` and to today otherwise. The value is
remembered in `localStorage` (`npdev.dashboard.<guidePage>.<param>`), sent as an ISO `?name=value`
query string, and changing it re-runs every gadget. A required parameter left empty shows
"Set <name> above" in the gadget instead of the endpoint's 400, as an error state (heading "This could not be
loaded.", that reason, Try again) -- never as "You're offline", which is said only for a network failure
(`renderReadFailure`, see "Shared global states"). A page with no parameterized gadgets
is unchanged.

## Language switch (UI-8)

A model may declare labels per language (`"label": {"default": "Status", "pt-BR": "Situação"}`). The
manifest's top-level `locales` lists every tag used by a concept/field/enum-option label map (plus
`admin.locale`); with two or more, `views/locale.js` adds a language `<select>` (Auto + each tag) to
the top bar. The choice is stored in `localStorage` key `npdev.ui.locale` and sent as `X-Tag-locale` on
every call (`app.js` `headers()`, `shell.js` `authHeaders()`); picking one reloads the page. The server
resolves labels (kernel `LabelResolver`: exact tag, then language, then default) and the UI copies the
already-resolved `label` / `shortLabel` from `GET /api/v1/runtime/metadata/ui/bundle` onto the manifest
fields; the client never interprets a locale map. Every text the platform itself draws (buttons,
headings, placeholders, dialogs, messages; the shell, the list/detail/form screens, the workbench, the
sign-in pages and the experience client) is a catalogue id with an English and a Portuguese text
(REG-349): `NPDevGenerator/generator/src/main/resources/npdev-i18n/<fragment>.<lang>.json` plus the
small contract map `PlatformStrings`. Pages call `NPDevI18n.t(id, englishText, vars)` from the shared
`/npdev-i18n.js`: the chosen language's catalogue (language part of the tag), then the app's own catalogue
(`admin.locale`, with `admin.strings` overrides), then the English text in the call. Not
translated by design: model labels (the model's own label maps), field/concept names, commands, the
documentation, the JavaScript messages of model authoring, the app tree and the operator console (their static
markup IS translated, LOTE 3), widget descriptions, baked JSON data and text the server sends. `scripts/quality/check-ui-i18n.py` keeps both languages in step. "Auto" clears the key, so
`Accept-Language` decides server-side and the app's generation-time catalogue decides the platform text.

## Breadcrumbs and default route (W1.6)

The topbar breadcrumb is a projection of the same nav tree `renderSidebar()` already draws
(`deriveNativeGroups()` in `business-ui-app.mustache`), not a second, hand-maintained hierarchy.
`setContext({ title, path, rows })` accepts an ordered `path` array; `shell.js.mustache` joins it with
`" / "`. On activating a concept or declared Panel, `business-ui-app.mustache` looks up which group
(`admin.navigation`-curated, or the native fallback groups, labelled by the platform strings `shell.navData` /
`shell.navPanels`: "Data"/"Panels", "Dados"/"Paineis" in a `pt` app, overridable in `admin.strings`) contains that target's `hash` and
passes `[groupLabel, title]` — a nested route (e.g. `admin.navigation` placing `WidgetOrder` under
group `"Operations"`) renders `/ Operations / Widget order`. A target with no group (the superuser-only
Store/Box View/Promotion sections, which have no home in that tree) falls back to a flat `/ Title`,
unchanged from before this task. Callers that only pass `title` (none remain in-repo, but an
Untrusted Extension page could) still get the same single-segment breadcrumb they always did.

Cold entry (`bootstrap()`, no URL hash present) already honours `admin.defaultRoute` ahead of the
positional `concepts[0]` fallback — built and validated in W1.1, unchanged here.

Recents stay a per-viewer `localStorage` convenience (capped at 10) — deliberately
NOT promoted to a model-owned concept for this task. With an account signed in they belong to that account (F8):
`npdev.offline.v1:recent:<tenant>|<actor>` for screens and `npdev.offline.v1:recentRecords:<tenant>|<actor>` for the
records opened in the detail view (concept, id, the label shown), both wiped with the offline cache at sign-out and when
another account signs in; only an app with no account keeps the browser-wide `RECENT_ITEMS_KEY`. A model-owned "recent" belongs to the workspace
pack, not the shell, and is out of scope here (see W1.6's own ledger item for the tradeoff).

Home (N2): when the account can open at least two screens, the landing is the Home screen (`views/home.js`, route
`#concept-__home__`, the first link of the menu), in the order URL hash, then `admin.defaultRoute`, then Home, then the
first concept -- so a model that pins `admin.defaultRoute` keeps its first screen exactly as before. Home reads only what
the browser already holds and adds no request except `GET /api/tasks` and, when the model binds the notify capability,
`GET /api/notifications/unread-count` while it is on show: one tile per screen the account
can open with the total of the list `bootstrap()` already fetched (a hidden or platform/admin concept is never a tile, so
its count is never drawn; a row-scoped concept's count is the person's own rows; a filtered list shows a dash), "Needs your
attention" (open human tasks, overdue ones flagged, unread notifications -- a button that opens the top bar's bell -- and
screens that failed to load, with Try again) and "Recent" (the account's list above, restricted to screens this account
can open now, plus "Records you opened": up to 5, dropped when their concept is no longer listable; a click reads the
record again, so the server decides). One screen, or none, keeps today's landing and
the zero-access message has no Home. It is not model-owned and adds no keyword: an author's own dashboard remains
`admin.pages[].gadgets`.
