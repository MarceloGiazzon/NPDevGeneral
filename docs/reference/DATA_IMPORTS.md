# Data imports

A **data import** is a recipe in the model (`dataImports[]`) for loading a file into one concept on
the server: a word-frequency list, a supplier list exported from an old system, a provider's price
feed. Unlike the grid's **Import CSV** button (parsed in the browser, one request per row, fine for a
few hundred rows), a data import streams the file to disk and works through it in batches, so a file
of a million lines costs the browser nothing.

Every row is saved through the same `ConceptGateway.save` a form uses, so validation, invariants,
row-level write rules and audit all apply. A row that fails is rejected and recorded; it never stops
the run.

## Running one (app admins)

On the grid of a concept that has a recipe, an ADMIN or the Super User sees **Imports**. The dialog
shows what the recipe expects (format, columns, key, licence), then:

1. **Drop a file** (or choose one). Any size; `.gz` is detected by itself.
2. **Preview** reads the first rows and shows what each would do (create, update, unchanged,
   filtered, reject, with the reason). Nothing is written.
3. **Start import.** The run continues on the server; the dialog follows its counts and can
   **Cancel** it.
4. When it ends: **Rejected rows (CSV)** downloads every rejected line with its reason and source
   values. If the recipe declares a `runField`, **Undo** deletes the rows that run created (rows it
   updated keep their new values).

The Super User may also start a run from a file already on the server, in
`App/data/imports/inbox/`, or fetch the recipe's declared `https` address. Run records live in
`App/data/imports/runs/` and survive regeneration.

## Declaring one (model authors)

```json
"dataImports": [{
  "name": "FrequencyWordsPt",
  "concept": "Word",
  "label": "FrequencyWords pt_br",
  "source": { "format": "csv", "delimiter": " ", "header": false, "columns": ["word", "count"] },
  "fields": { "language": "'pt'", "text": "lower(trim(word))", "occurrences": "count" },
  "where": "length(trim(word)) > 0",
  "key": ["language", "text"],
  "mode": "upsert",
  "updateFields": ["occurrences"],
  "runField": "importRun",
  "provenance": { "source": "FrequencyWords (OpenSubtitles 2018)", "license": "CC-BY-SA-4.0" }
}]
```

| Key | Meaning |
|---|---|
| `source.format` | `csv` (RFC 4180, quoted values may span lines), `tsv` or `jsonl` (one JSON object per line; nested values read as `product.sku`). |
| `source.delimiter`, `header`, `columns` | CSV only. Default `,` and a header line. With `header: false`, `columns` names the columns in order. |
| `source.encoding` | `UTF-8` (default), `ISO-8859-1` or `windows-1252`. A UTF-8 byte-order mark wins over the declared encoding. |
| `source.skipLines`, `source.url` | Lines to skip before the data; an `https` address the Super User may fetch. |
| `fields` | Concept field → expression over the source columns (the [expression language](../EXPRESSIONS.md) and its functions, including `unaccent`, `replace`, `sortChars`). A column named `Visto em` or `Gíria` can also be written `Visto_em` / `Giria`. |
| `where` | A boolean expression; rows where it is false are counted as filtered. |
| `key`, `mode` | `insert` (default, no key): every row is created. `upsert`: a row whose key exists is updated, else created. `update`: rows with no match are counted as not found. |
| `updateFields` | Which mapped fields an update writes (default: every mapped field). Lets two sources fill different columns of the same row. |
| `references` | `{"catalogEntryId": {"by": "sku"}}`: the mapped value is the target's `sku`, and the row stores that target's id. No match, or more than one, rejects the row. |
| `runField` | A string field (not mapped) that receives the run id on every created row; enables Undo. |
| `batchSize` | Rows per step, 1–5000 (default 500). |
| `provenance` | `source`, `url`, `license`, `attribution`, shown in the dialog. |

Values are converted strictly: integers must be whole, dates ISO (`2024-01-31`), booleans
`true/false/yes/no/sim/não/1/0`, enums matched case-insensitively. A blank value becomes null. A
pack may declare an import only for a concept it owns (the seeds rule). The validator rejects an
unknown field, a mapped `id`, an `update` without a key, and a `runField` that is also mapped.

## HTTP (scripts and agents)

All endpoints are under `/api/imports` and need ADMIN or the Super User. An ADMIN sees only their
own tenant's runs. The file is the raw request body (`application/octet-stream`), never multipart.

| Call | Does |
|---|---|
| `GET /api/imports` | Recipes, recent runs, and the inbox (for the Super User). |
| `POST /api/imports/{name}/preview?rows=20` | Dry run over the body's first rows (at most 200). |
| `POST /api/imports/{name}/runs?fileName=x.csv` | Starts a run over the body; answers `202` with the run. |
| `POST /api/imports/{name}/runs/inbox?file=x.csv` | Super User: run over an inbox file. |
| `POST /api/imports/{name}/runs/url` | Super User: fetch the recipe's `source.url` and run. |
| `GET /api/imports/runs/{id}` | The run: `status` (`QUEUED`, `RUNNING`, `SUCCEEDED`, `FAILED`, `CANCELLED`, `UNDONE`), `counts`, up to 20 rejected samples, file size and sha256. |
| `GET /api/imports/runs/{id}/rejected.csv` | Every rejected row. |
| `POST /api/imports/runs/{id}/cancel`, `/undo` | Stop a running run; delete what a finished run created. |

```bash
curl -X POST -H "X-Api-Key: $KEY" -H "Content-Type: application/octet-stream" \
  --data-binary @pt_br_50k.txt "http://localhost:8131/api/imports/FrequencyWordsPt/runs?fileName=pt_br_50k.txt"
```

Runs execute one at a time per app. The upload limit is `npdev.imports.max-bytes` (default 2 GiB);
the directory is `npdev.imports.dir` (default `data/imports`).

Expect hundreds of rows per second, not tens of thousands: every row goes through the governed save,
with its audit record. On H2 the 50,000-line FrequencyWords list takes about 5 minutes to create and
2–3 minutes to re-run.
