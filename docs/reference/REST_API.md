# REST API for integrators

Every generated app serves a REST API for its own model, and a machine-readable description of it,
built from the live model (so it is always current and follows a `/model-reload`).

| URL | What |
|---|---|
| `/v3/api-docs` | OpenAPI 3.0.3 JSON: every concept, query, flow and aggregate, with JSON schemas. Import it into Postman, Insomnia or a client generator. |
| `/swagger-ui/index.html` | Interactive page over the same document. Paste an API key in the box at the top; "Try it out" sends it as `X-Api-Key`. The key stays in your browser only. |

`/v3/api-docs` names every concept, field and write role, so it answers only an **ADMIN** credential: send
`X-Api-Key: <an ADMIN key>` (the Swagger page's key box does this); without a key it answers `401`, with another
role `403`. An app started with authentication switched off is the developer context, which is ADMIN. To serve it
to anyone, start the app with `NPDEV_API_DOCS_PUBLIC=true` (property `npdev.api.docs.public`). The Swagger page is a
static shell with no model data and stays open. To switch both off in production, start the app with
`NPDEV_API_DOCS_ENABLED=false` (property `npdev.api.docs.enabled`): both then answer 404.

## Authenticating

Send `X-Api-Key: <key>` (issue one under `/api/admin/credentials`, see
[INTEGRATION_KEYS.md](INTEGRATION_KEYS.md)) or `Authorization: Bearer <jwt>` in a JWT-mode app.

## Route families

| Route | Notes |
|---|---|
| `GET /api/concepts/{route}` | List. Returns `{content, page, size, totalElements, sort, direction, filter, where, asOf}`. |
| `POST /api/concepts/{route}` | Create; body is the concept's fields. |
| `GET/PUT/DELETE /api/concepts/{route}/{id}` | Read, update, delete one record (id is a uuid). Delete answers 204. |
| `POST /api/concepts/{route}/batch` | `{"operation":"delete"\|"setField","ids":[...],"field":"...","value":...}` (at most 500 ids); per-id outcomes in `results`. |
| `GET /api/queries/{Query}` | Declared query. Declared parameters are required query-string values. Returns `{query, aggregate, rows, total, offset, limit}` (aggregate queries return `rows`, `concept`, `groupBy`; a `groupBy` on a `reference` field keeps the id as its key and adds `<field>Display` beside it, the target's display field, null when the caller may not read that row). |
| `POST /api/v1/flows/{Flow}/execute` | Run a flow (one with `expose: api`, the default; a `ui` or `internal` flow answers 404) with the input schema shown in the spec. 200 done, 202 waiting for an event, 422 failed. |
| `GET /api/v1/runtime/aggregate/{Aggregate}/{rootId}`, `POST .../{Aggregate}` | Load / commit an aggregate tree. |
| `GET /api/public/concepts/{Concept}` and `/{id}` | Anonymous read of concepts that declare `access.public`; only the allow-listed fields. Takes the concept's model name. |

**`{route}` is the concept's REST collection name, not its model name:** the snake_case plural, for
example `Order` is `orders`, `TicketCategory` is `ticket_categories` and `Box` is `boxes`. The model
name (`/api/concepts/Order`) answers `400 unknown_concept`. `/v3/api-docs` lists the exact path of
every concept, so copy it from there rather than deriving it. The anonymous `/api/public/concepts/`
surface is the one exception: it takes the model name.

### List parameters

`page` (zero-based, default 0), `size` (1 to 100, default 20), `sort` (a field), `direction`
(`asc`/`desc`), `filter` (free-text substring search across fields), `asOf` (`yyyy-MM-dd`, only for
`temporal` concepts), and `where`: clauses separated by `;` or `,`, each `field:op:value` with `op`
one of `eq`, `ne`, `contains`, `gt`, `gte`, `lt`, `lte` (`field=value` means `eq`), for example
`where=status:eq:OPEN;total:gte:100`.

Errors from the concept routes are `{ "code": "...", "message": "..." }`.
