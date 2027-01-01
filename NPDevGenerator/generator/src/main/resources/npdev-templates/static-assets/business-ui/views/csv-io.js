/* NPDev business UI -- CSV/XLSX export and CSV import dialog (CARVE-1).
 * Repo: NPDevGenerator/generator/src/main/resources/npdev-templates/static-assets/business-ui/views/csv-io.js
 * App:  static/npdev-business-ui/views/csv-io.js  (verbatim copy; NOT Mustache)
 *
 * Moved verbatim out of business-ui-app.mustache. It runs inside a factory registered with
 * NPDevViews.registerModule (registry.js); app.js calls NPDevViews.module("csvIo", host) once,
 * where host carries the app.js helpers/state this code uses, and destructures the returned exports.
 */
(function () {
  "use strict";
  NPDevViews.registerModule("csvIo", function (host) {
    const {
      baseQueryParams, button, fetchJson, fieldViolations, formFields, headerRow, headers, notify, openModal, panelState, readListTruncation, reloadAfterMutation, setStatus, text, visibleFields
    } = host;

    // R7.3 (REG-12 LNCH-10 follow-up): Export CSV used to hit a SEPARATE server endpoint
    // (/api/concepts/{concept}/export.csv, ConceptQueryController) whose query parser ignores both
    // `filter` and `where` outright -- so a filtered grid silently exported the whole table. That
    // endpoint isn't ours to change (RuntimeHost is out of scope for this template), so instead this
    // walks the SAME list endpoint (concept.endpointBase) the grid itself already uses, one page at a
    // time, with the SAME filter/sort params loadPanel sends -- "export matches the on-screen rows" by
    // construction, not by keeping two query builders in sync. EXPORT_PAGE_SIZE mirrors the CRUD
    // controller's own MAX_PAGE_SIZE (business-concept-crud-controller.mustache); EXPORT_ROW_CAP is a
    // client-side safety bound so a runaway loop can't hang the tab on an unexpectedly huge result.
    const EXPORT_PAGE_SIZE = 100;

    const EXPORT_ROW_CAP = 50000;


    // INT-9: the page walk shared by Export CSV and Export Excel -> {columns, rows, searchCapped, rowCapped}.
    // Either flag means the file does not hold everything, and each has its own sentence (incompleteExportText):
    // `searchCapped` when the list endpoint said (X-List-Truncated, read by host.readListTruncation) that the
    // free-text search behind these rows only looked at its capped list; `rowCapped` when the walk stopped at
    // EXPORT_ROW_CAP while the list still had more rows.
    async function collectExportRows(concept) {
      const panel = panelState(concept);
      const fields = visibleFields(concept, panel);
      // type + id travel with the column so buildCsv can write a number as a number (decimal comma) and nothing else.
      const columns = fields.map(function (field) { return { name: field.name, label: field.label || field.name, type: field.type, id: field.id }; });
      const rows = [];
      let searchCapped = false;
      let total = null;
      let page = 0;
      setStatus(NPDevI18n.t("panels.csv.preparingExport", "Preparing {concept} export…", { concept: concept.displayName }), false);
      while (rows.length < EXPORT_ROW_CAP) {
        // A ready list on screen is what is exported: its own pages, in its own order.
        const ready = host.readyPage ? host.readyPage(concept, page, EXPORT_PAGE_SIZE) : null;
        let content;
        if (ready) {
          const answer = ready.read(await fetchJson(ready.url, { method: "GET", headers: headers() }));
          content = answer.records;
          total = answer.total;
        } else {
          const params = baseQueryParams(concept, panel);
          params.set("page", String(page));
          params.set("size", String(EXPORT_PAGE_SIZE));
          const payload = await fetchJson(concept.endpointBase + "?" + params.toString(), {
            method: "GET",
            headers: headers(),
            onResponse: function (response) { if (readListTruncation(response)) { searchCapped = true; } }
          });
          content = Array.isArray(payload.content) ? payload.content : [];
          total = payload.totalElements;
        }
        rows.push.apply(rows, content);
        // (a query with a limit must not be asked past it)
        if (content.length < EXPORT_PAGE_SIZE || (ready && rows.length >= total)) {
          break;
        }
        page += 1;
      }
      // Exactly EXPORT_ROW_CAP matching rows is a whole file; an unknown total is not assumed to be.
      const rowCapped = rows.length >= EXPORT_ROW_CAP && !(typeof total === "number" && total <= rows.length);
      return { columns: columns, rows: rows, searchCapped: searchCapped, rowCapped: rowCapped };
    }


    // The sentence for a file that does not hold everything (and why), or null when it does.
    function incompleteExportText(concept, collected) {
      if (collected.rowCapped) {
        return NPDevI18n.t("panels.csv.exportIncompleteRowLimit", "{concept} export is incomplete: one export stops at {limit} rows, and the list has more than that. Use filters to split the list and export each part.",
          { concept: concept.displayName, limit: EXPORT_ROW_CAP.toLocaleString(csvLocaleTag() || undefined) });
      }
      if (collected.searchCapped) {
        return NPDevI18n.t("panels.csv.exportIncompleteSearch", "{concept} export is incomplete: the search did not look at every record, so matches further down are missing. The file holds {count} row(s). Clear the search and use a filter to export the rest.",
          { concept: concept.displayName, count: collected.rows.length });
      }
      return null;
    }


    async function exportPanelCsv(concept) {
      try {
        const collected = await collectExportRows(concept);
        downloadCsv(buildCsv(collected.columns, collected.rows), csvFilenameFor(concept));
        // An incomplete file is not a success: that warning stays on screen until the person dismisses it.
        const incomplete = incompleteExportText(concept, collected);
        notify(incomplete
          || NPDevI18n.t("panels.csv.exportReady", "{concept} export ready: {count} row(s).", { concept: concept.displayName, count: collected.rows.length }), incomplete !== null);
      } catch (error) {
        notify(error.message, true);
      }
    }


    // INT-9: same rows as Export CSV, written as a real .xlsx by npdev-xlsx.js (no library; formula-lead
    // cells are neutralised there exactly like csvCell above).
    async function exportPanelXlsx(concept) {
      try {
        if (!window.NpdevXlsx) {
          throw new Error(NPDevI18n.t("panels.csv.xlsxUnavailable", "Excel export is unavailable (npdev-xlsx.js did not load)."));
        }
        const collected = await collectExportRows(concept);
        const blob = window.NpdevXlsx.writeXlsx(collected.columns, collected.rows, concept.displayName);
        downloadBlob(blob, csvFilenameFor(concept).replace(/\.csv$/, ".xlsx"));
        const incomplete = incompleteExportText(concept, collected);
        notify(incomplete
          || NPDevI18n.t("panels.csv.excelExportReady", "{concept} Excel export ready: {count} row(s).", { concept: concept.displayName, count: collected.rows.length }), incomplete !== null);
      } catch (error) {
        notify(error.message, true);
      }
    }


    // Excel opens a CSV with the LIST SEPARATOR of the person's region: ";" wherever the decimal separator is a comma
    // (pt-BR, es-AR, es-UY, es-CL, de, fr, it ...), "," elsewhere. A comma file opened there lands in ONE column, a
    // number such as 1234.5 is read as text, and a file with no UTF-8 BOM shows "ção" as mojibake. So the export follows
    // the UI locale (NPDevI18n.tag(), e.g. pt-BR): the decimal separator comes from Intl -- never from a country list --
    // and a decimal comma means ";" between the columns and "1234,5" in number columns. The BOM is added by
    // downloadCsv for every locale. Excel export (.xlsx) is typed and is not touched by any of this.
    const CSV_NUMERIC_TYPES = ["int", "integer", "long", "decimal", "number", "money", "double", "float", "short", "byte"];

    // A plain decimal as the app stores it: optional sign, digits, optional dot fraction. Anything else (1e-7, text,
    // a formula) is not rewritten.
    const PLAIN_DECIMAL_TEXT = /^[+-]?\d+(\.\d+)?$/;


    // The UI locale tag with its region, or "" when the i18n runtime (or its tag()) is not there.
    function csvLocaleTag() {
      try {
        if (typeof NPDevI18n !== "undefined" && NPDevI18n && typeof NPDevI18n.tag === "function") {
          return String(NPDevI18n.tag() || "");
        }
      } catch (ignored) {
        // fall through to the standard format
      }
      return "";
    }


    // The decimal separator the tag's own number format uses ("," for pt-BR, "." for en-US); "." when it cannot be read.
    function decimalSeparatorFor(tag) {
      if (!tag) {
        return ".";
      }
      try {
        const part = new Intl.NumberFormat(tag).formatToParts(1.5).filter(function (p) { return p.type === "decimal"; })[0];
        return part && part.value ? part.value : ".";
      } catch (ignored) {
        return ".";
      }
    }


    // {delimiter, decimal} for a file. `options` ({delimiter, decimal}) overrides the locale default.
    function csvFormat(options) {
      const given = options || {};
      // Only a decimal COMMA changes the file; any other separator (a dot, Arabic U+066B ...) keeps the standard format.
      const decimal = (given.decimal || decimalSeparatorFor(csvLocaleTag())) === "," ? "," : ".";
      return { decimal: decimal, delimiter: given.delimiter || (decimal === "," ? ";" : ",") };
    }


    // A number column: a numeric field that is not the id (an identifier is a label, never a quantity).
    function isNumericCsvColumn(column) {
      return !!column && column.id !== true && CSV_NUMERIC_TYPES.indexOf(column.type) !== -1;
    }


    // columns: [{name, label, type?, id?}]. Text, ids, codes, dates and booleans are written exactly as stored; only a
    // number column's plain decimal changes, and only when the decimal separator is a comma (1234.5 -> 1234,5, never
    // grouped). A number is no formula, so it skips neutralisation (1234,5 would otherwise look like text to it).
    function buildCsv(columns, rows, options) {
      const format = csvFormat(options);
      const lines = [columns.map(function (column) { return csvCell(column.label, format.delimiter); }).join(format.delimiter)];
      rows.forEach(function (row) {
        lines.push(columns.map(function (column) {
          const value = row[column.name];
          if (format.decimal === "," && isNumericCsvColumn(column) && value !== null && value !== undefined
              && PLAIN_DECIMAL_TEXT.test(String(value))) {
            return quoteCsvCell(String(value).replace(".", ","), format.delimiter, false);
          }
          return csvCell(value, format.delimiter);
        }).join(format.delimiter));
      });
      return lines.join("\r\n") + "\r\n";
    }


    // Client-side mirror of CsvCells (NPDevRuntimeHost com.finalexec.api) so a value that started a
    // formula (=, +, -, @, tab, CR) can't execute in a spreadsheet, while a plain negative number like
    // -42 still exports as a number rather than a neutralized string -- same rule, same reasoning, kept
    // in lockstep on purpose because this now IS the export path (the server's own CSV writer is no
    // longer in this UI's request path).
    // Text (a label or a data value) holding "," or ";" is quoted whichever delimiter the file uses: a reader that
    // splits on the other one keeps the value whole, and the import's header probe can never mistake a label's
    // punctuation for the file's delimiter. A decimal-comma NUMBER does not come through here and stays unquoted.
    function csvCell(value, delimiter) {
      const raw = value === null || value === undefined ? "" : String(value);
      return quoteCsvCell(neutralizeCsvFormula(raw), delimiter, true);
    }


    // RFC 4180 quoting: a cell holding the delimiter, a quote or a line break is wrapped, inner quotes doubled.
    function quoteCsvCell(cell, delimiter, alsoQuoteBoth) {
      const sep = delimiter || ",";
      const needsQuotes = cell.indexOf(sep) >= 0 || cell.indexOf("\"") >= 0 || cell.indexOf("\n") >= 0 || cell.indexOf("\r") >= 0
          || (alsoQuoteBoth === true && (cell.indexOf(",") >= 0 || cell.indexOf(";") >= 0));
      return needsQuotes ? "\"" + cell.replace(/"/g, "\"\"") + "\"" : cell;
    }


    function neutralizeCsvFormula(value) {
      if (!value) {
        return value;
      }
      const first = value.charAt(0);
      const formulaLead = first === "=" || first === "+" || first === "-" || first === "@"
          || first === "\t" || first === "\r";
      if (!formulaLead || isPlainCsvNumber(value)) {
        return value;
      }
      return "'" + value;
    }


    function isPlainCsvNumber(value) {
      if (value.length < 2) {
        return false;
      }
      let digitSeen = false;
      let dotSeen = false;
      for (let index = 1; index < value.length; index += 1) {
        const ch = value.charAt(index);
        if (ch >= "0" && ch <= "9") {
          digitSeen = true;
        } else if (ch === "." && !dotSeen) {
          dotSeen = true;
        } else {
          return false;
        }
      }
      return digitSeen;
    }


    function csvFilenameFor(concept) {
      const safe = String(concept.conceptName || "export").replace(/[^A-Za-z0-9_-]/g, "_");
      return (safe || "export") + ".csv";
    }


    // Every CSV the app hands out starts with a UTF-8 BOM (U+FEFF): Excel needs it, in every locale, to read accents as
    // UTF-8, and the import below ignores it. buildCsv stays plain text; the BOM is a property of the FILE.
    function downloadCsv(csvText, filename) {
      const body = String(csvText).charAt(0) === "\uFEFF" ? String(csvText) : "\uFEFF" + csvText;
      downloadBlob(new Blob([body], { type: "text/csv;charset=utf-8" }), filename);
    }


    function downloadBlob(blob, filename) {
      const url = URL.createObjectURL(blob);
      const link = document.createElement("a");
      link.href = url;
      link.download = filename;
      document.body.appendChild(link);
      link.click();
      document.body.removeChild(link);
      setTimeout(function () { URL.revokeObjectURL(url); }, 1000);
    }


    // R7.6 -- Generic CSV import, generalizing the propose -> review -> commit triad three
    // hand-authored WmsOffice wizards already proved at the AGGREGATE level (DocumentoFiscalAggregate/
    // RomaneioAggregate/InventarioArquivoAggregate: a procedure parses raw input into a draft, the
    // Workbench renders an editable review grid, and commit is one atomic N+1-row write). A plain
    // concept grid has no aggregate/draft/procedure machinery to reuse, so this generalizes the SHAPE
    // of that pattern with different mechanics: "propose" is a client-side CSV parse (below), "review"
    // is a per-row-validated preview table (reusing fieldViolations, the same per-field error parser
    // R7.1/EDIT-5 built for the create/edit form), and "commit" is a sequence of independently atomic
    // single-row POSTs against the SAME concept.endpointBase the New/Edit form already uses -- each
    // accepted row's write is all-or-nothing (it is exactly the one request submitForm already makes),
    // never a giant multi-row transaction, so a mid-file failure can only ever leave the rows already
    // POSTed committed and the remaining rows simply not attempted -- never a half-written ROW. Rows
    // that fail CLIENT-side validation (required/enum) are never sent at all, so "commit only accepted
    // rows" is enforced before a single request goes out, not after a partial server-side failure.
    //
    // Deliberately NOT an aggregate-style multi-row transaction: importing 500 rows is 500 independent
    // creates, so a row 400 rejection does not roll back rows 1-399. That is the DESIGN (matching the
    // roadmap's explicit "commit only ACCEPTED rows" wording, not "all or nothing"), not a limitation
    // discovered late -- H2/MySQL's implicit commit-on-DDL quirk (CLAUDE.md) does not apply here since
    // Import performs no DDL, only the same DML the create endpoint always performed.
    //
    // The `id` column (present in Export CSV, since a concept's id is shown-in-UI by default) is never
    // part of the create payload -- importableFields is formFields(concept, "create"), which already
    // excludes every readOnly field including id, so a re-import always asks the server to mint a fresh
    // id rather than attempting to reuse the exported one (which would collide on a populated grid).

    function importableFields(concept) {
      return formFields(concept, "create").filter(function (field) {
        if (field.type === "array" || field.type === "object" || field.type === "file") {
          return false;
        }
        // A many-to-many bond field has no flat scalar to put in one CSV cell.
        return field.widget !== "multiselect";
      });
    }


    const IMPORT_NUMERIC_TYPES = ["int", "integer", "long", "double", "float", "short", "byte", "number"];


    // Inverse of csvCell/neutralizeCsvFormula: a value this app's OWN Export CSV wrote with a leading
    // "'" guard (because it started with =, +, -, @, tab or CR and was not a plain negative number) has
    // that guard stripped so the round-tripped value matches exactly. A genuine leading apostrophe that
    // was never neutralized (not followed by one of those trigger characters) is left alone.
    function unneutralizeCsvFormula(value) {
      if (value.length >= 2 && value.charAt(0) === "'") {
        const second = value.charAt(1);
        if (second === "=" || second === "+" || second === "-" || second === "@" || second === "\t" || second === "\r") {
          return value.slice(1);
        }
      }
      return value;
    }


    // The text of a chosen CSV file. "CSV UTF-8" and this app's own export are UTF-8; Excel's plain "CSV" is written in
    // the Windows code page, which for Portuguese, Spanish, English and the other western European languages is
    // Windows-1252. A byte-order mark names the encoding (UTF-8, UTF-16). Without one the bytes are read as STRICT UTF-8,
    // and a file that is not valid UTF-8 is read as Windows-1252: an accented letter there is a single byte, which next to
    // ordinary text is never valid UTF-8. -> {text, fallback}; fallback = true says Windows-1252 was assumed (a guess:
    // the dialog tells the person to check the accents). Nothing else about the file changes.
    function decodeCsvBytes(buffer) {
      const bytes = new Uint8Array(buffer);
      const marked = bytes[0] === 0xEF && bytes[1] === 0xBB && bytes[2] === 0xBF ? "utf-8"
          : bytes[0] === 0xFF && bytes[1] === 0xFE ? "utf-16le"
          : bytes[0] === 0xFE && bytes[1] === 0xFF ? "utf-16be"
          : "";
      if (marked) {
        return { text: new TextDecoder(marked).decode(bytes), fallback: false };
      }
      try {
        return { text: new TextDecoder("utf-8", { fatal: true }).decode(bytes), fallback: false };
      } catch (notUtf8) {
        return { text: new TextDecoder("windows-1252").decode(bytes), fallback: true };
      }
    }


    // Which delimiter a file uses, read from its header line (the first non-blank line): "," or ";", whichever occurs
    // more often OUTSIDE quotes -- the one that gives the most columns -- and "," on a tie (so a one-column file and every
    // file the import accepted before stay comma files). Quotes are tracked exactly as parseCsvText does.
    function detectCsvDelimiter(rawText) {
      const source = String(rawText || "").replace(/^\uFEFF/, "");
      let inQuotes = false;
      let sawContent = false;
      let commas = 0;
      let semicolons = 0;
      for (let i = 0; i < source.length; i += 1) {
        const ch = source.charAt(i);
        if (inQuotes) {
          if (ch === "\"") {
            if (source.charAt(i + 1) === "\"") { i += 1; } else { inQuotes = false; }
          }
          continue;
        }
        if (ch === "\r" || ch === "\n") {
          if (sawContent) { break; }
          continue;
        }
        sawContent = true;
        if (ch === "\"") { inQuotes = true; } else if (ch === ",") { commas += 1; } else if (ch === ";") { semicolons += 1; }
      }
      // A one-column header has no delimiter to see: the file is read in the person's own format, so a "12,5" or a
      // "Silva, Joao" this app exported is not cut at its comma.
      if (!commas && !semicolons) { return csvFormat().delimiter; }
      return semicolons > commas ? ";" : ",";
    }


    // A small RFC4180-shaped parser: quoted fields may contain delimiters/newlines/doubled-quote escapes,
    // matching exactly what buildCsv/csvCell (this same file's Export CSV) can produce, so Export's own
    // output always parses back losslessly. \r\n, bare \n and bare \r line endings are all accepted
    // (a pasted file may arrive with any of the three depending on the user's OS/editor). `delimiter` is "," (the
    // default) or ";" (detectCsvDelimiter); a leading UTF-8 BOM is ignored.
    function parseCsvText(rawText, delimiter) {
      const sep = delimiter || ",";
      const source = String(rawText);
      const rows = [];
      let row = [];
      let field = "";
      let inQuotes = false;
      let i = source.charAt(0) === "\uFEFF" ? 1 : 0;
      const len = source.length;
      while (i < len) {
        const ch = source.charAt(i);
        if (inQuotes) {
          if (ch === "\"") {
            if (source.charAt(i + 1) === "\"") { field += "\""; i += 2; continue; }
            inQuotes = false; i += 1; continue;
          }
          field += ch; i += 1; continue;
        }
        if (ch === "\"") { inQuotes = true; i += 1; continue; }
        if (ch === sep) { row.push(field); field = ""; i += 1; continue; }
        if (ch === "\r" || ch === "\n") {
          row.push(field);
          field = "";
          rows.push(row);
          row = [];
          i += (ch === "\r" && source.charAt(i + 1) === "\n") ? 2 : 1;
          continue;
        }
        field += ch;
        i += 1;
      }
      if (field.length > 0 || row.length > 0) {
        row.push(field);
        rows.push(row);
      }
      // Drop a wholly-blank trailing line (the common case: the file/paste ends with a newline).
      return rows.filter(function (r) { return !(r.length === 1 && r[0] === ""); });
    }


    function importColumnLabel(field) {
      return text(field.label || field.name);
    }


    function matchImportField(fields, headerCell) {
      const needle = text(headerCell).trim().toLowerCase();
      if (!needle) {
        return null;
      }
      const byLabel = fields.find(function (field) {
        return importColumnLabel(field).trim().toLowerCase() === needle;
      });
      if (byLabel) {
        return byLabel;
      }
      return fields.find(function (field) { return field.name.toLowerCase() === needle; }) || null;
    }


    // Mirrors submitForm's own type coercion (same numeric-type list, same "decimal" exclusion to avoid
    // a lossy float round-trip -- see submitForm's comment) so an imported row is converted exactly the
    // way a hand-typed form value would be.
    function importCellToPayloadValue(field, rawCell) {
      const value = unneutralizeCsvFormula(text(rawCell));
      if (field.type === "boolean") {
        return value.trim().toLowerCase() === "true";
      }
      if (value === "") {
        return "";
      }
      if (IMPORT_NUMERIC_TYPES.indexOf(field.type) !== -1) {
        const n = (field.type === "int" || field.type === "integer" || field.type === "long"
            || field.type === "short" || field.type === "byte")
          ? parseInt(value, 10)
          : parseFloat(value);
        return isNaN(n) ? value : n;
      }
      return value;
    }


    // The client-side half of "per-row-validated preview": required + enum membership, the two checks
    // that need no round trip to the server. Everything else (uniqueness, reference existence, other
    // invariants) is left to the server's own create endpoint and surfaced via fieldViolations at
    // commit time -- exactly the same split submitForm already uses (isFieldRequiredNow pre-submit,
    // fieldViolations on a rejected save).
    function validateImportRow(fields, values) {
      const errors = [];
      fields.forEach(function (field) {
        const raw = text(values[field.name]).trim();
        if (field.required && raw === "") {
          errors.push({ field: field.name, message: NPDevI18n.t("panels.csv.fieldRequired", "{field} is required.", { field: field.label || field.name }) });
          return;
        }
        if (raw !== "" && field.enumValues && field.enumValues.length && field.enumValues.indexOf(raw) === -1) {
          errors.push({
            field: field.name,
            message: NPDevI18n.t("panels.csv.notOneOf", "{field}: \"{value}\" is not one of {allowed}.", { field: field.label || field.name, value: raw, allowed: field.enumValues.join(", ") })
          });
        }
      });
      return errors;
    }


    // A ";" file is the Excel-in-a-comma-locale file: its numbers read 1234,5 (or 1.234,5 when the sheet showed
    // thousands). Read back to the dot decimal the create endpoint and importCellToPayloadValue understand, BEFORE the
    // value reaches the preview and the commit -- parseFloat("1234,5") would silently give 1234. Only a number with a
    // comma fraction is rewritten; "1.234" (no comma) is already a dot decimal and stays as it is.
    function decimalCommaToDot(value) {
      const trimmed = value.trim();
      if (/^[+-]?\d{1,3}(\.\d{3})+,\d+$/.test(trimmed)) {
        return trimmed.replace(/\./g, "").replace(",", ".");
      }
      if (/^[+-]?\d+,\d+$/.test(trimmed)) {
        return trimmed.replace(",", ".");
      }
      return value;
    }


    // The same file shows a whole number with thousands dots ("1.234"), which parseInt would read as 1.
    const CSV_INTEGER_TYPES = ["int", "integer", "long", "short", "byte"];
    function ungroupedInteger(value) {
      const trimmed = value.trim();
      return /^[+-]?\d{1,3}(\.\d{3})+$/.test(trimmed) ? trimmed.replace(/\./g, "") : value;
    }


    function buildImportPreview(concept, csvText) {
      const fields = importableFields(concept);
      const delimiter = detectCsvDelimiter(csvText);
      const table = parseCsvText(csvText, delimiter);
      if (!table.length) {
        return { error: NPDevI18n.t("panels.csv.noRows", "No rows found — upload a CSV file or paste CSV text first."), fields: fields, rows: [] };
      }
      const headerRow = table[0];
      const columnFields = headerRow.map(function (cell) { return matchImportField(fields, cell); });
      const missingRequired = fields.filter(function (field) {
        return field.required && columnFields.indexOf(field) === -1;
      });
      if (missingRequired.length) {
        return {
          error: NPDevI18n.t("panels.csv.missingColumns", "Missing required column(s): {columns}.", { columns: missingRequired.map(function (field) { return field.label || field.name; }).join(", ") }),
          fields: fields,
          rows: []
        };
      }
      const rows = table.slice(1).map(function (cells, index) {
        const values = {};
        columnFields.forEach(function (field, colIndex) {
          if (field) {
            // One column has nothing to separate: an unquoted "Silva; Joao" is one value, not its first half.
            const rawCell = headerRow.length === 1 && !isNumericCsvColumn(field) ? cells.join(delimiter) : cells[colIndex];
            const cellValue = unneutralizeCsvFormula(text(rawCell));
            if (delimiter !== ";" || !isNumericCsvColumn(field)) {
              values[field.name] = cellValue;
            } else {
              // A cell with a decimal comma is done: its new dot is a decimal point ("1,000" is 1, not 1000).
              // An all-zero fraction is dropped, so the preview shows the number that is saved ("1,000" shows 1).
              const dotted = decimalCommaToDot(cellValue);
              const whole = CSV_INTEGER_TYPES.indexOf(field.type) !== -1;
              values[field.name] = !whole ? dotted
                  : dotted === cellValue ? ungroupedInteger(cellValue) : dotted.replace(/\.0+$/, "");
            }
          }
        });
        const errors = validateImportRow(fields, values);
        return { index: index, values: values, errors: errors, status: errors.length ? "invalid" : "pending" };
      });
      return { error: null, fields: fields, rows: rows, delimiter: delimiter };
    }


    // Commits only rows with zero client-side errors, one atomic single-row POST at a time (never
    // batched), in file order. onRowUpdate is called after every row so the preview table can render
    // progress live rather than freezing until the whole file finishes.
    async function commitImportRows(concept, preview, onRowUpdate) {
      let created = 0;
      let skipped = 0;
      let rejected = 0;
      for (const row of preview.rows) {
        if (row.errors.length) {
          row.status = "skipped";
          skipped += 1;
          onRowUpdate(row);
          continue;
        }
        const payload = {};
        preview.fields.forEach(function (field) {
          if (row.values[field.name] === undefined) {
            return;
          }
          const converted = importCellToPayloadValue(field, row.values[field.name]);
          if (converted !== "" || field.required) {
            payload[field.name] = converted;
          }
        });
        try {
          await fetchJson(concept.endpointBase, { method: "POST", headers: headers(), body: JSON.stringify(payload) });
          row.status = "created";
          created += 1;
        } catch (error) {
          row.status = "rejected";
          row.serverErrors = fieldViolations(error.payload, error.message, concept);
          row.serverMessage = error.message;
          rejected += 1;
        }
        onRowUpdate(row);
      }
      return { created: created, skipped: skipped, rejected: rejected };
    }


    function importRowStatusLabel(status) {
      switch (status) {
        case "invalid": return NPDevI18n.t("panels.csv.statusInvalid", "Error");
        case "pending": return NPDevI18n.t("panels.csv.statusPending", "Ready");
        case "skipped": return NPDevI18n.t("panels.csv.statusSkipped", "Skipped");
        case "created": return NPDevI18n.t("panels.csv.statusCreated", "Created");
        case "rejected": return NPDevI18n.t("panels.csv.statusRejected", "Rejected");
        default: return status;
      }
    }


    // The dialog itself: file-picker OR paste both feed the SAME textarea (one code path parses
    // whichever text ends up there), matching "upload via the existing files endpoint or paste" --
    // the picker reads the local file with FileReader entirely client-side (consistent with the rest
    // of this template's principle of not adding a new server endpoint for a feature that does not
    // need one; the file's bytes never have to leave the browser before the user has even previewed
    // them). Uses the SAME openModal/closeModal (-> openModalInto/closeModalIn) every other dialog in
    // this template uses, so Escape-to-close, the Tab focus trap and restore-focus-on-close (R7.9/
    // EDIT-10) apply here for free -- nothing about dialog behavior is reimplemented.
    let importDropSeq = 0;

    function openImportDialog(concept) {
      const fields = importableFields(concept);
      const body = document.createElement("div");
      body.className = "import-modal-body";

      const intro = document.createElement("p");
      intro.className = "import-intro";
      const requiredLabels = fields.filter(function (field) { return field.required; })
          .map(function (field) { return field.label || field.name; });
      intro.textContent = NPDevI18n.t("panels.csv.introBase", "Upload CSV or Excel (.xlsx, first sheet), or paste CSV, whose header row matches {concept}'s Export CSV / Export Excel.", { concept: concept.displayName })
          + (requiredLabels.length ? " " + NPDevI18n.t("panels.csv.introRequired", "Required columns: {columns}.", { columns: requiredLabels.join(", ") }) : "");
      body.appendChild(intro);

      // B14: a drop zone instead of a bare native file input (whose "Choose File / No file chosen" text is
      // in the BROWSER's language). The native input stays, transparent, over the whole zone: a click opens
      // the chooser and a native drop onto it selects the file and fires the one existing `change`
      // handler below -- no parsing code is duplicated. The zone's own listeners only paint its state.
      importDropSeq += 1;
      const dropzone = document.createElement("div");
      dropzone.className = "import-dropzone";
      dropzone.dataset.state = "idle";
      const fileInput = document.createElement("input");
      fileInput.type = "file";
      fileInput.className = "import-dropzone-input";
      fileInput.accept = ".csv,text/csv,.xlsx";
      fileInput.setAttribute("aria-label", NPDevI18n.t("panels.csv.fileLabel", "CSV or Excel file"));
      const dropTitle = document.createElement("span");
      dropTitle.className = "import-dropzone-title";
      const dropHint = document.createElement("span");
      dropHint.className = "import-dropzone-hint";
      dropHint.id = "import-drop-hint-" + importDropSeq;
      fileInput.setAttribute("aria-describedby", dropHint.id);
      let chosenName = "";
      function paintDropzone(state) {
        dropzone.dataset.state = state;
        if (state === "dragover") {
          dropTitle.textContent = NPDevI18n.t("panels.csv.dropRelease", "Release to load the file");
        } else if (chosenName) {
          dropTitle.textContent = chosenName;
          dropHint.textContent = NPDevI18n.t("panels.csv.dropReplace", "Drop or choose another file to replace this one");
        } else {
          dropTitle.textContent = NPDevI18n.t("panels.csv.dropTitle", "Drop a CSV or Excel file here");
          dropHint.textContent = NPDevI18n.t("panels.csv.dropHint", "or choose a file (.csv, .xlsx)");
        }
      }
      paintDropzone("idle");
      ["dragenter", "dragover"].forEach(function (type) {
        dropzone.addEventListener(type, function () { paintDropzone("dragover"); });
      });
      ["dragleave", "drop"].forEach(function (type) {
        dropzone.addEventListener(type, function () { paintDropzone(chosenName ? "ready" : "idle"); });
      });
      dropzone.appendChild(fileInput);
      dropzone.appendChild(dropTitle);
      dropzone.appendChild(dropHint);
      body.appendChild(dropzone);

      // Shown only when the chosen file was not UTF-8 and was read as Windows-1252 (decodeCsvBytes).
      const encodingNote = document.createElement("div");
      encodingNote.className = "import-dropzone-hint import-encoding-note";
      encodingNote.setAttribute("role", "status");
      encodingNote.hidden = true;
      body.appendChild(encodingNote);

      // A header-only CSV built from the SAME columns the import matches on (importableFields /
      // importColumnLabel), so a person can fill it in and drop it straight back.
      const templateLink = document.createElement("button");
      templateLink.type = "button";
      templateLink.className = "import-template-link";
      templateLink.textContent = NPDevI18n.t("panels.csv.templateLink", "Download template");
      templateLink.addEventListener("click", function () {
        const columns = fields.map(function (field) { return { name: field.name, label: importColumnLabel(field) }; });
        downloadCsv(buildCsv(columns, []), csvFilenameFor(concept).replace(/\.csv$/, "-template.csv"));
        summary.textContent = NPDevI18n.t("panels.csv.templateReady", "Template for {concept} downloaded: {count} column(s).", { concept: concept.displayName, count: columns.length });
      });
      body.appendChild(templateLink);

      const pasteLabel = document.createElement("label");
      pasteLabel.className = "import-paste-label";
      const pasteLabelText = document.createElement("span");
      pasteLabelText.textContent = NPDevI18n.t("panels.csv.pasteLabel", "…or paste CSV text");
      pasteLabel.appendChild(pasteLabelText);
      const textarea = document.createElement("textarea");
      textarea.className = "import-paste-area";
      textarea.rows = 8;
      textarea.placeholder = fields.map(importColumnLabel).join(csvFormat().delimiter);
      pasteLabel.appendChild(textarea);
      body.appendChild(pasteLabel);

      fileInput.addEventListener("change", function () {
        const chosen = fileInput.files && fileInput.files[0];
        if (!chosen) {
          return;
        }
        chosenName = chosen.name;
        paintDropzone("ready");
        encodingNote.hidden = true;
        if (/\.xlsx$/i.test(chosen.name)) {
          // INT-9: the first worksheet becomes CSV text in the same textarea, so validation, mapping and
          // upload stay the single existing pipeline. Dates arrive as Excel serial numbers: format date
          // columns as Text in Excel (or use CSV).
          if (!window.NpdevXlsx) {
            summary.textContent = NPDevI18n.t("panels.csv.xlsxImportUnavailable", "Excel import is unavailable (npdev-xlsx.js did not load).");
            return;
          }
          window.NpdevXlsx.readFirstSheet(chosen).then(function (sheetRows) {
            textarea.value = sheetRows.map(function (row) {
              return row.map(function (cell) { return "\"" + String(cell).replace(/"/g, "\"\"") + "\""; }).join(",");
            }).join("\n");
            summary.textContent = "";
          }).catch(function (error) {
            textarea.value = "";
            summary.textContent = NPDevI18n.t("panels.csv.readFailed", "Could not read {name}: {reason}", { name: chosen.name, reason: error && error.message ? error.message : error });
          });
          return;
        }
        const reader = new FileReader();
        reader.onload = function () {
          const decoded = decodeCsvBytes(reader.result);
          textarea.value = decoded.text;
          encodingNote.textContent = decoded.fallback
              ? NPDevI18n.t("panels.csv.readAsWindows1252", "This file is not UTF-8, so it was read as Windows-1252 (Excel's plain \"CSV\"). Check the accented letters in the preview before importing.")
              : "";
          encodingNote.hidden = !decoded.fallback;
        };
        reader.readAsArrayBuffer(chosen);
      });
      // Text typed or pasted over the file is no longer the file: the note about its encoding goes.
      textarea.addEventListener("input", function () { encodingNote.hidden = true; });

      const previewWrap = document.createElement("div");
      previewWrap.className = "import-preview-wrap";
      previewWrap.setAttribute("tabindex", "0");
      previewWrap.setAttribute("role", "region");
      previewWrap.setAttribute("aria-label", NPDevI18n.t("panels.csv.previewRegion", "Import preview table"));
      body.appendChild(previewWrap);

      const summary = document.createElement("div");
      summary.className = "import-summary";
      body.appendChild(summary);

      let preview = null;

      const actions = document.createElement("div");
      actions.className = "modal-actions form-actions";
      const commitButton = button(NPDevI18n.t("panels.csv.importAccepted", "Import accepted rows"), "primary", async function () {
        if (!preview || preview.error || !preview.rows.length) {
          return;
        }
        commitButton.disabled = true;
        const result = await commitImportRows(concept, preview, renderImportPreview);
        commitButton.disabled = false;
        summary.textContent = NPDevI18n.t("panels.csv.importComplete", "Import complete: {created} created, {skipped} skipped (failed validation, never sent), {rejected} rejected by the server.", { created: result.created, skipped: result.skipped, rejected: result.rejected });
        notify(summary.textContent, result.rejected > 0);
        if (result.created > 0) {
          await reloadAfterMutation(concept);
        }
      });
      commitButton.disabled = true;
      const previewButton = button(NPDevI18n.t("panels.csv.preview", "Preview"), "", function () {
        preview = buildImportPreview(concept, textarea.value);
        renderImportPreview();
      });
      actions.appendChild(previewButton);
      actions.appendChild(commitButton);
      // No separate Close button here -- openModalInto's own header Close button (plus Escape) already
      // closes every dialog in this app; a second one would just duplicate it.
      body.appendChild(actions);

      function renderImportPreview() {
        previewWrap.innerHTML = "";
        if (!preview) {
          return;
        }
        if (preview.error) {
          const err = document.createElement("div");
          err.className = "import-error";
          err.textContent = preview.error;
          previewWrap.appendChild(err);
          commitButton.disabled = true;
          return;
        }
        const acceptedCount = preview.rows.filter(function (row) { return row.status !== "invalid"; }).length;
        summary.textContent = NPDevI18n.t("panels.csv.previewSummary", "{count} row(s) parsed — {accepted} will be committed, {invalid} have validation errors and will be skipped.", { count: preview.rows.length, accepted: acceptedCount, invalid: preview.rows.length - acceptedCount });
        commitButton.disabled = acceptedCount === 0;
        const table = document.createElement("table");
        table.className = "import-preview-table";
        const thead = document.createElement("thead");
        const headRow = document.createElement("tr");
        const rowTh = document.createElement("th");
        rowTh.textContent = NPDevI18n.t("panels.csv.headerRow", "Row");
        headRow.appendChild(rowTh);
        preview.fields.forEach(function (field) {
          const th = document.createElement("th");
          th.textContent = field.label || field.name;
          headRow.appendChild(th);
        });
        thead.appendChild(headRow);
        table.appendChild(thead);
        const tbody = document.createElement("tbody");
        preview.rows.forEach(function (row) {
          const tr = document.createElement("tr");
          tr.className = "import-row-" + row.status;
          tr.dataset.importRow = String(row.index);
          tr.dataset.importStatus = row.status;
          const rowTd = document.createElement("td");
          rowTd.textContent = NPDevI18n.t("panels.csv.rowStatus", "{number} ({status})", { number: row.index + 1, status: importRowStatusLabel(row.status) });
          tr.appendChild(rowTd);
          preview.fields.forEach(function (field) {
            const td = document.createElement("td");
            td.textContent = text(row.values[field.name]);
            tr.appendChild(td);
          });
          tbody.appendChild(tr);
          const noteMessages = row.errors.length
              ? row.errors.map(function (e) { return e.message; })
              : (row.serverErrors && row.serverErrors.length
                  ? row.serverErrors.map(function (e) { return e.message; })
                  : (row.serverMessage ? [row.serverMessage] : []));
          if (noteMessages.length) {
            const noteTr = document.createElement("tr");
            noteTr.className = "import-row-note";
            const noteTd = document.createElement("td");
            noteTd.colSpan = preview.fields.length + 1;
            noteTd.textContent = noteMessages.filter(Boolean).join(" ");
            noteTr.appendChild(noteTd);
            tbody.appendChild(noteTr);
          }
        });
        table.appendChild(tbody);
        previewWrap.appendChild(table);
      }

      openModal(NPDevI18n.t("panels.csv.importTitle", "Import {concept}", { concept: concept.displayName }), body);
    }
    return { exportPanelCsv, exportPanelXlsx, importCellToPayloadValue, openImportDialog, buildCsv, csvFilenameFor, downloadCsv, neutralizeCsvFormula, buildImportPreview, detectCsvDelimiter, parseCsvText, csvFormat, decodeCsvBytes };
  });
})();
