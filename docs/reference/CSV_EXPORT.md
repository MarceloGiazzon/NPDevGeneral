# CSV and Excel export and import

Every generated grid has **Export CSV**, **Export Excel** and **Import CSV** (which also takes an
`.xlsx`) buttons. They work on the rows the grid is showing.

## What the buttons export

Both export buttons are built in the browser (`exportPanelCsv` / `exportPanelXlsx` in the business
UI). They walk the grid's own list endpoint (`GET /api/concepts/{route}`) page by page, 100 rows
per page up to 50,000 rows, with the same free-text search, column filters (`where`) and sort the
grid just used. So the file is exactly the filtered, sorted view on screen; while a filter is active
the grid says so ("Export CSV exports exactly these rows, sorted as shown"). The columns are the
grid's visible columns, headed by their labels.

Cells that start with `=`, `+`, `-`, `@` (or a tab / carriage return) get a leading `'` so a
spreadsheet cannot run them as a formula; a plain number such as `-42` is left alone. The same rule is
applied in the CSV writer, in the Excel writer, and in the server-side `CsvCells` helper.

## CSV

RFC 4180 with the **delimiter and the number format of the person's locale**, so the file opens in
Excel without the "everything in one column" and "ção" problems:

- **Locale.** The UI locale is `NPDevI18n.tag()` (the language in force with its region, for example
  `pt-BR`). When the i18n runtime or `tag()` is missing the standard format below is used.
- **Delimiter.** The decimal separator is read from `new Intl.NumberFormat(tag).formatToParts(1.5)`,
  never from a country list. When it is a comma (pt-BR, es-AR, es-UY, es-CL, de, fr, it, nl, ru ...)
  the delimiter is `;`; otherwise (en-US, en-GB, es-MX, ja, zh, de-CH ...) it stays `,`.
- **BOM.** The file always starts with a UTF-8 BOM (`U+FEFF`), in every locale. Excel needs it to read
  accents as UTF-8; the import ignores it. This holds for **Export CSV**, **Download selected** and the
  import **Download template**.
- **Numbers.** Only when the decimal separator is a comma, number columns (`int`, `integer`, `long`,
  `decimal`, and the legacy `number`/`money`/`double`/`float`/`short`/`byte`; never an `id` field) are
  written with a decimal comma and **no thousands grouping**: `1234.5` becomes `1234,5`. Text, ids,
  codes, booleans and dates are written as stored (dates stay ISO `2026-12-21`). A value that is not a
  plain decimal (for example `1e-7`) is left as it is.
- **Quoting.** A value containing the delimiter, a quote or a newline is quoted (inner quotes doubled);
  `null` becomes an empty field. Header labels containing `,` or `;` are quoted in both formats.
  A number cell is never quoted for its comma.

**Export Excel** (below) is typed and ignores all of this. There is no per-export switch: a person who
needs the comma format regardless of region uses Export Excel, or opens the file with Excel's text
import. (`buildCsv(columns, rows, {delimiter, decimal})` takes an override for code that needs one.)

### Importing CSV

**Import CSV** accepts both formats. The delimiter is detected from the header line, not from the
locale: the candidate (`,` or `;`) that occurs more often **outside quotes** wins, `,` wins a tie. So a
file exported by a pt-BR user imports for a US user, and the reverse.

- A `,` file is imported exactly as before: nothing in it is rewritten.
- In a `;` file a decimal comma in a **number field** of the target concept is read back as a dot before
  the value reaches the preview and the commit: `1234,5` becomes `1234.5`, and `1.234,56` (a sheet that
  showed thousands) becomes `1234.56`. A text field keeps its comma. A number without a comma (`1.234`)
  is left as written. Without this, `parseFloat("1234,5")` would silently give `1234`.
- A file the app exported imports back to the same values. The leading `'` guard on a formula-looking
  cell is removed on the way in, as before.
- Excel's own "CSV (Comma delimited)" save is **not** UTF-8 (it writes the Windows code page), so its
  accents come in garbled; save as **CSV UTF-8** instead.

## Excel (.xlsx)

**Export Excel** writes a real `.xlsx` with one sheet named after the concept: strings as text,
numbers and booleans as numbers/booleans. The file is built by the small `npdev-xlsx.js` helper that
every app serves; there is no library and no server round trip.

**Import** accepts a `.csv` or an `.xlsx`. For an `.xlsx` the first worksheet is read and turned into
the same text the paste box takes, so preview, per-row validation and the import itself are the
ordinary CSV pipeline. The first row must be the header row (the same labels Export writes).

- Excel stores dates as serial numbers. Format date columns as **Text** before saving, or use CSV;
  otherwise date fields fail validation in the preview.
- Only `.xlsx` is read. An old binary `.xls` or a password-protected workbook shows an error in the
  dialog instead of importing.
- Reading needs a current browser (it uses the built-in `DecompressionStream`: Chrome 80+,
  Firefox 113+, Safari 16.4+). Export works everywhere.

## The server endpoint

`GET /api/concepts/{route}/export.csv` (also under `/api/v1/concepts/...`) still exists
(`ConceptQueryController.exportCsv`) and streams a concept's tenant-scoped rows as CSV, but the grid
no longer calls it. It understands `sort`/`direction` and bare `field=value` equality filters only;
`filter` and `where` are reserved and ignored there. Use the grid's buttons, or the list endpoint,
when you need the filtered view. It streams page by page (`ConceptQuery.MAX_LIMIT` rows per page), so
a large concept is never held in memory; a bad request gets a clean 400 before any CSV byte is
written. Column order is `id` first, then the stored columns.

## Verification

- `ConceptQueryControllerTest.csvRowQuotesOnlyValuesThatNeedIt` and
  `ConceptQueryControllerExportCsvVolumeTest` cover the server endpoint (quoting; 100k rows in 100
  bounded queries).
- `NPDevGenerator/generator/src/test/js/csv-io-locale.test.cjs` (run by `BusinessUiEmitterCsvLocaleTest`
  against the emitted `csv-io.js`) covers the locale delimiter and decimal, the BOM, the number rule,
  both-delimiter import and the export-then-import round trip.
- `BusinessUiEmitterXlsxTest` checks the helper is emitted, loaded before `app.js`, wired into the grid,
  and that the writer produces a valid zip with accents intact, formulas neutralised and numbers
  numeric.
