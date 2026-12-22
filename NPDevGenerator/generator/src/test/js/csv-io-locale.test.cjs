// CSV export / import in the person's locale (views/csv-io.js). Plain Node, no npm dependencies.
//   CSV_IO_JS=<path to csv-io.js> node --test csv-io-locale.test.cjs
// Run in the generator build by BusinessUiEmitterCsvLocaleTest, which sets CSV_IO_JS to the EMITTED csv-io.js. Without
// CSV_IO_JS it tests the template asset in this repo.
"use strict";
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");
const { test } = require("node:test");

const csvIoPath = process.env.CSV_IO_JS
  || path.join(__dirname, "..", "..", "main", "resources", "npdev-templates", "static-assets", "business-ui", "views", "csv-io.js");
assert.ok(fs.existsSync(csvIoPath), "csv-io.js not found: " + csvIoPath);

// ---- the page the module runs in -------------------------------------------------------------------------------------
let localeTag = "en-US";          // what NPDevI18n.tag() answers; null = tag() missing; "none" = NPDevI18n missing
const i18n = {
  t: (key, fallback, vars) => String(fallback).replace(/\{(\w+)\}/g, (m, n) => (vars && vars[n] != null ? vars[n] : m)),
  tag: () => localeTag
};
function setLocale(tag) {
  localeTag = tag;
  if (tag === "none") { delete globalThis.NPDevI18n; return; }
  globalThis.NPDevI18n = tag === null ? { t: i18n.t } : i18n;
}
setLocale("en-US");

let registered = null;
globalThis.window = {};
globalThis.NPDevViews = { registerModule: (name, factory) => { registered = factory; } };
let lastBlob = null;
let lastFilename = null;
URL.createObjectURL = (blob) => { lastBlob = blob; return "blob:test"; };
URL.revokeObjectURL = () => {};
globalThis.document = {
  body: { appendChild() {}, removeChild() {} },
  createElement: () => ({ click() { lastFilename = this.download; } })
};
vm.runInThisContext(fs.readFileSync(csvIoPath, "utf8"), { filename: csvIoPath });
assert.equal(typeof registered, "function", "csv-io.js registers the csvIo module");

const host = {
  formFields: (concept) => concept.fields,
  text: (value) => (value === null || value === undefined ? "" : String(value)),
  fieldViolations: () => [], headers: () => ({}), notify() {}, setStatus() {}, button() {}, openModal() {}
};
const csv = registered(host);

async function downloadedBytes(csvText) {
  lastBlob = null;
  csv.downloadCsv(csvText, "x.csv");
  assert.ok(lastBlob, "downloadCsv hands a Blob to the browser");
  assert.equal(lastBlob.type, "text/csv;charset=utf-8");
  return Buffer.from(await lastBlob.arrayBuffer());
}

// ---- a concept -------------------------------------------------------------------------------------------------------
const COLUMNS = [
  { name: "id", label: "Id", type: "integer", id: true },
  { name: "name", label: "Name", type: "string" },
  { name: "price", label: "Price", type: "decimal" },
  { name: "qty", label: "Qty", type: "integer" },
  { name: "ratio", label: "Ratio", type: "double" },
  { name: "code", label: "Code", type: "string" },
  { name: "due", label: "Due", type: "date" },
  { name: "paid", label: "Paid", type: "boolean" }
];
const ROW = { id: 1001, name: "Caf\u00e9; \"da casa\", 2\u00aa", price: 1234.5, qty: 7, ratio: "0.25", code: "007.5", due: "2026-12-21", paid: true };
const FIELDS = [
  { name: "name", label: "Name", type: "string", required: true },
  { name: "price", label: "Price", type: "decimal" },
  { name: "qty", label: "Qty", type: "integer" },
  { name: "ratio", label: "Ratio", type: "double" },
  { name: "code", label: "Code", type: "string" },
  { name: "due", label: "Due", type: "date" },
  { name: "paid", label: "Paid", type: "boolean" }
];
const CONCEPT = { fields: FIELDS, displayName: "Item" };

function dataLine(text) { return text.split("\r\n")[1]; }

// ---- export ---------------------------------------------------------------------------------------------------------
test("en-US: comma delimiter, dot decimal, no grouping", () => {
  setLocale("en-US");
  assert.deepEqual(csv.csvFormat(), { decimal: ".", delimiter: "," });
  const text = csv.buildCsv(COLUMNS, [ROW]);
  assert.equal(text.split("\r\n")[0], "Id,Name,Price,Qty,Ratio,Code,Due,Paid");
  // the name holds ";", a quote and a comma: quoted because of the comma and the quote, inner quotes doubled
  assert.equal(dataLine(text), "1001,\"Caf\u00e9; \"\"da casa\"\", 2\u00aa\",1234.5,7,0.25,007.5,2026-12-21,true");
  assert.ok(text.endsWith("\r\n"));
});

test("pt-BR: ';' delimiter, decimal comma without grouping, text with ';' quoted", () => {
  setLocale("pt-BR");
  assert.deepEqual(csv.csvFormat(), { decimal: ",", delimiter: ";" });
  const text = csv.buildCsv(COLUMNS, [ROW]);
  assert.equal(text.split("\r\n")[0], "Id;Name;Price;Qty;Ratio;Code;Due;Paid");
  // 1234.5 -> 1234,5 (not "1.234,5"), "0.25" -> 0,25; the text, id, code, date and boolean are untouched
  assert.equal(dataLine(text), "1001;\"Caf\u00e9; \"\"da casa\"\", 2\u00aa\";1234,5;7;0,25;007.5;2026-12-21;true");
});

test("pt-BR: a number cell is never quoted for its comma, a text cell with a comma is", () => {
  setLocale("pt-BR");
  const text = csv.buildCsv(COLUMNS.slice(1, 3), [{ name: "Silva, Jo\u00e3o", price: "1234.50" }]);
  assert.equal(dataLine(text), "\"Silva, Jo\u00e3o\";1234,50", "string kept as stored, trailing zero of a decimal kept");
});

test("a data value holding ',' or ';' is quoted whichever delimiter the file uses", () => {
  const cols = [{ name: "a", label: "A", type: "string" }, { name: "b", label: "B", type: "string" }, { name: "c", label: "C" }];
  const row = { a: "x,y", b: "x;y", c: "x y" };
  setLocale("en-US");
  assert.equal(dataLine(csv.buildCsv(cols, [row])), "\"x,y\",\"x;y\",x y");
  setLocale("pt-BR");
  assert.equal(dataLine(csv.buildCsv(cols, [row])), "\"x,y\";\"x;y\";x y");
});

test("pt-BR: negatives and plus-signed numbers stay numbers; a formula in a number column is still neutralised", () => {
  setLocale("pt-BR");
  const cols = [{ name: "a", label: "A", type: "decimal" }, { name: "b", label: "B", type: "integer" }, { name: "c", label: "C", type: "decimal" }, { name: "d", label: "D", type: "string" }];
  const text = csv.buildCsv(cols, [{ a: -1234.5, b: -42, c: "=1+1", d: "-1234.5" }]);
  assert.equal(dataLine(text), "-1234,5;-42;'=1+1;-1234.5");
});

test("null, undefined and awkward numbers", () => {
  setLocale("pt-BR");
  const cols = [{ name: "a", label: "A", type: "decimal" }, { name: "b", label: "B", type: "decimal" }, { name: "c", label: "C", type: "decimal" }];
  assert.equal(dataLine(csv.buildCsv(cols, [{ a: null, c: 1e-7 }])), ";;1e-7", "empty stays empty; exponent notation is left as it is");
});

test("header labels with ',' or ';' are quoted in both formats so the import probe is never fooled", () => {
  const cols = [{ name: "a", label: "Qty; units; total" }, { name: "b", label: "Net, gross" }];
  setLocale("en-US");
  assert.equal(csv.buildCsv(cols, []).split("\r\n")[0], "\"Qty; units; total\",\"Net, gross\"");
  setLocale("pt-BR");
  assert.equal(csv.buildCsv(cols, []).split("\r\n")[0], "\"Qty; units; total\";\"Net, gross\"");
});

test("the decimal separator comes from Intl, not from a country list", () => {
  for (const tag of ["pt-BR", "pt-PT", "es-AR", "es-UY", "es-CL", "de-DE", "fr-FR", "it-IT", "nl-NL", "ru-RU", "pt", "de"]) {
    setLocale(tag);
    assert.equal(csv.csvFormat().delimiter, ";", tag);
    assert.equal(csv.csvFormat().decimal, ",", tag);
  }
  for (const tag of ["en-US", "en-GB", "es-MX", "ja-JP", "zh-CN", "de-CH", "en", "ar-EG"]) {
    setLocale(tag);
    assert.equal(csv.csvFormat().delimiter, ",", tag);
    assert.equal(csv.csvFormat().decimal, ".", tag);
  }
});

test("no NPDevI18n, no tag(), or a tag Intl rejects: the standard comma file", () => {
  for (const tag of ["none", null, "not a tag"]) {
    setLocale(tag);
    assert.deepEqual(csv.csvFormat(), { decimal: ".", delimiter: "," }, String(tag));
    assert.equal(dataLine(csv.buildCsv(COLUMNS.slice(2, 3), [{ price: 1234.5 }])), "1234.5");
  }
});

test("options override the locale", () => {
  setLocale("pt-BR");
  assert.equal(dataLine(csv.buildCsv(COLUMNS.slice(2, 3), [{ price: 1234.5 }], { decimal: ".", delimiter: "," })), "1234.5");
  setLocale("en-US");
  assert.equal(dataLine(csv.buildCsv(COLUMNS.slice(1, 3), [{ name: "x", price: 1234.5 }], { decimal: ",", delimiter: ";" })), "x;1234,5");
});

test("a column without a type is text: nothing is rewritten", () => {
  setLocale("pt-BR");
  assert.equal(dataLine(csv.buildCsv([{ name: "a", label: "A" }], [{ a: 12.5 }])), "12.5");
});

test("the file starts with a UTF-8 BOM in every locale, once, and accents are UTF-8", async () => {
  for (const tag of ["en-US", "pt-BR", "none"]) {
    setLocale(tag);
    const bytes = await downloadedBytes(csv.buildCsv(COLUMNS, [ROW]));
    assert.deepEqual([...bytes.subarray(0, 3)], [0xEF, 0xBB, 0xBF], tag + ": EF BB BF");
    assert.equal(bytes.subarray(3, 6).toString("latin1"), "Id" + (tag === "pt-BR" ? ";" : ","), tag + ": the text follows the BOM directly");
    assert.ok(bytes.toString("utf8").includes("Caf\u00e9"), tag + ": accents survive as UTF-8");
  }
  setLocale("pt-BR");
  const twice = await downloadedBytes("\uFEFFA;B\r\n");
  assert.deepEqual([...twice.subarray(0, 6)], [0xEF, 0xBB, 0xBF, 0x41, 0x3B, 0x42], "a text that already has the BOM gets no second one");
  assert.equal(lastFilename, "x.csv");
});

test("the template is a header-only file in the person's format", () => {
  setLocale("pt-BR");
  assert.equal(csv.buildCsv(COLUMNS.slice(1, 4), []), "Name;Price;Qty\r\n");
  setLocale("en-US");
  assert.equal(csv.buildCsv(COLUMNS.slice(1, 4), []), "Name,Price,Qty\r\n");
});

// ---- import ---------------------------------------------------------------------------------------------------------
test("delimiter detection: most columns outside quotes, comma wins a tie", () => {
  assert.equal(csv.detectCsvDelimiter("Name,Price,Qty\r\nx,1,2"), ",");
  assert.equal(csv.detectCsvDelimiter("Name;Price;Qty\r\nx;1;2"), ";");
  assert.equal(csv.detectCsvDelimiter("Name;Price,Qty\r\n"), ",", "tie -> comma");
  setLocale("en-US");
  assert.equal(csv.detectCsvDelimiter("Name\r\nx"), ",", "one column -> the locale's own delimiter");
  setLocale("pt-BR");
  assert.equal(csv.detectCsvDelimiter("Name\r\nSilva, Joao"), ";", "one column in a comma-decimal locale");
  setLocale("en-US");
  assert.equal(csv.detectCsvDelimiter(""), ",");
  assert.equal(csv.detectCsvDelimiter("\"Net, gross\";Name\r\n"), ";", "the comma is inside quotes");
  assert.equal(csv.detectCsvDelimiter("\"a;b;c\",Name\r\n"), ",", "the semicolons are inside quotes");
  assert.equal(csv.detectCsvDelimiter("\"say \"\"hi;\"\"\";x;y\r\n1,2,3,4,5"), ";", "doubled quotes stay inside the field; later lines do not count");
  assert.equal(csv.detectCsvDelimiter("\uFEFFName;Price\r\n"), ";", "a BOM is ignored");
  assert.equal(csv.detectCsvDelimiter("\r\n\r\nName;Price\r\n"), ";", "blank lines before the header are skipped");
  assert.equal(csv.detectCsvDelimiter("Name;Price\nx,1,2,3,4"), ";", "only the header line decides");
});

test("a ';' file: the decimal comma of a number field is read back as a dot, a text field is not", () => {
  const file = "Name;Price;Qty;Ratio;Code\r\nWidget;1234,5;7;0,25;1234,5\r\n";
  const preview = csv.buildImportPreview(CONCEPT, file);
  assert.equal(preview.error, null);
  assert.equal(preview.delimiter, ";");
  const values = preview.rows[0].values;
  assert.equal(values.name, "Widget");
  assert.equal(values.price, "1234.5");
  assert.equal(values.ratio, "0.25");
  assert.equal(values.qty, "7");
  assert.equal(values.code, "1234,5", "a text field keeps its comma");
  assert.equal(preview.rows[0].status, "pending");
  const payloadRatio = csv.importCellToPayloadValue(FIELDS[3], values.ratio);
  assert.strictEqual(payloadRatio, 0.25, "a double field reaches the create endpoint as a number");
  assert.strictEqual(csv.importCellToPayloadValue(FIELDS[1], values.price), "1234.5", "a decimal field is sent exact, as a string");
});

test("a ';' file: thousands dots with a decimal comma, negatives, and a dot decimal that is already a dot", () => {
  const file = "Name;Price;Qty;Ratio\r\na;1.234,56;1.234;-1.234,5\r\nb;-12,5;+3;1.5\r\nc;;;\r\n";
  const rows = csv.buildImportPreview(CONCEPT, file).rows;
  assert.equal(rows[0].values.price, "1234.56");
  assert.equal(rows[0].values.qty, "1234", "a whole number: the dot is the thousands separator, parseInt would read 1");
  assert.equal(rows[0].values.ratio, "-1234.5");
  assert.equal(rows[1].values.price, "-12.5");
  assert.equal(rows[1].values.qty, "+3");
  assert.equal(rows[1].values.ratio, "1.5");
  assert.equal(rows[2].values.price, "");
});

test("a ';' file: a whole number written with a decimal comma keeps its value", () => {
  const rows = csv.buildImportPreview(CONCEPT, "Name;Qty\r\na;1,000\r\nb;12,000\r\nc;1.234,00\r\n").rows;
  assert.equal(csv.importCellToPayloadValue(FIELDS[2], rows[0].values.qty), 1, "1,000 is one, not a thousand");
  assert.equal(csv.importCellToPayloadValue(FIELDS[2], rows[1].values.qty), 12);
  assert.equal(csv.importCellToPayloadValue(FIELDS[2], rows[2].values.qty), 1234);
  assert.deepEqual(rows.map((r) => r.values.qty), ["1", "12", "1234"], "the preview shows what is saved");
});

test("a one-column file keeps the whole line, whatever punctuation it holds", () => {
  for (const tag of ["pt-BR", "en-US"]) {
    setLocale(tag);
    const sep = csv.csvFormat().delimiter;
    const rows = csv.buildImportPreview(CONCEPT, "Name\r\nSilva" + sep + " Joao\r\n").rows;
    assert.equal(rows[0].values.name, "Silva" + sep + " Joao", tag);
  }
});

test("a ';' file: quoted cells with ';', quotes and line breaks parse; accents come through", () => {
  const file = "\uFEFFName;Price\r\n\"Caf\u00e9; \"\"da casa\"\"\nlinha 2\";\"10,5\"\r\n";
  const preview = csv.buildImportPreview(CONCEPT, file);
  assert.equal(preview.rows.length, 1);
  assert.equal(preview.rows[0].values.name, "Caf\u00e9; \"da casa\"\nlinha 2");
  assert.equal(preview.rows[0].values.price, "10.5");
});

test("a comma file imports exactly as before: nothing is rewritten", () => {
  const file = "Name,Price,Qty,Ratio,Code\r\nWidget,\"1234,5\",7,0.25,1234.5\r\nGadget,99.9,1,2,x\r\n";
  const preview = csv.buildImportPreview(CONCEPT, file);
  assert.equal(preview.delimiter, ",");
  assert.equal(preview.rows[0].values.price, "1234,5", "a comma file's cell is left for the server, as it always was");
  assert.equal(preview.rows[0].values.ratio, "0.25");
  assert.equal(preview.rows[0].values.code, "1234.5");
  assert.equal(preview.rows[1].values.price, "99.9");
  assert.equal(preview.rows.length, 2);
});

test("a comma file with a BOM, bare LF and no trailing newline still imports", () => {
  const preview = csv.buildImportPreview(CONCEPT, "\uFEFFName,Price\nA,1.5\nB,2");
  assert.equal(preview.error, null);
  assert.deepEqual(preview.rows.map((r) => r.values.name), ["A", "B"]);
});

test("a missing required column and an empty file are still reported", () => {
  assert.ok(csv.buildImportPreview(CONCEPT, "Price;Qty\r\n1;2\r\n").error, "Name is required");
  assert.ok(csv.buildImportPreview(CONCEPT, "").error, "no rows");
});

test("a formula guard written by the export is removed on import in a ';' file too", () => {
  const preview = csv.buildImportPreview(CONCEPT, "Name;Price\r\n'=SUM(A1);10,5\r\n");
  assert.equal(preview.rows[0].values.name, "=SUM(A1)");
  assert.equal(preview.rows[0].values.price, "10.5");
});

// ---- the round trip: what the app exports, the app imports back unchanged ------------------------------------------
const ROUND_ROWS = [
  { id: 1, name: "Caf\u00e9; \"da casa\", 2\u00aa", price: 1234.5, qty: 7, ratio: "0.25", code: "007.5", due: "2026-12-21", paid: true },
  { id: 2, name: "Linha 1\nLinha 2", price: "10000000.07", qty: -3, ratio: -0.5, code: "a,b;c", due: "2026-01-02", paid: false },
  { id: 3, name: "=cmd|' /C calc'!A0", price: "1234.50", qty: 0, ratio: "3", code: "1234,5", due: "", paid: true },
  { id: 4, name: "Jo\u00e3o", price: null, qty: null, ratio: null, code: "", due: null, paid: false }
];
const ROUND_COLUMNS = COLUMNS.filter((c) => c.name !== "id").concat([]);

for (const tag of ["en-US", "pt-BR", "de-DE", "none"]) {
  test("round trip in " + tag + ": export, then import, gives the same values", async () => {
    setLocale(tag);
    const bytes = await downloadedBytes(csv.buildCsv(ROUND_COLUMNS, ROUND_ROWS));
    const fileText = bytes.toString("utf8"); // keeps the BOM, like a file read straight off the disk
    assert.equal(fileText.charCodeAt(0), 0xFEFF);
    const preview = csv.buildImportPreview(CONCEPT, fileText);
    assert.equal(preview.error, null);
    assert.equal(preview.delimiter, tag === "pt-BR" || tag === "de-DE" ? ";" : ",");
    assert.equal(preview.rows.length, ROUND_ROWS.length);
    ROUND_ROWS.forEach((source, index) => {
      const got = preview.rows[index].values;
      FIELDS.forEach((field) => {
        let expected = source[field.name];
        expected = expected === null || expected === undefined ? "" : String(expected);
        assert.equal(got[field.name], expected, tag + " row " + (index + 1) + " field " + field.name);
      });
    });
  });
}

test("a ';' export read by a comma-locale app (and the reverse) imports the same: the file decides, not the UI locale", () => {
  setLocale("pt-BR");
  const semicolonFile = csv.buildCsv(ROUND_COLUMNS, ROUND_ROWS.slice(0, 1));
  setLocale("en-US");
  const commaFile = csv.buildCsv(ROUND_COLUMNS, ROUND_ROWS.slice(0, 1));
  const a = csv.buildImportPreview(CONCEPT, semicolonFile).rows[0].values;
  const b = csv.buildImportPreview(CONCEPT, commaFile).rows[0].values;
  assert.deepEqual(a, b);
});

// ---- the file's encoding: Excel's plain "CSV" is Windows-1252, "CSV UTF-8" and our export are UTF-8 -------------------
const PT_TEXT = "Name;Price\r\nS\u00e3o Jo\u00e3o a\u00e7\u00facar;10,5\r\nAndr\u00e9;2\r\n";

test("a UTF-8 file decodes as UTF-8, with or without a BOM, and is not reported as a fallback", () => {
  for (const bytes of [Buffer.from(PT_TEXT, "utf8"), Buffer.from("\uFEFF" + PT_TEXT, "utf8"), Buffer.from("Name\r\nplain\r\n"), Buffer.alloc(0)]) {
    const decoded = csv.decodeCsvBytes(bytes);
    assert.equal(decoded.fallback, false);
    assert.equal(decoded.text, bytes.toString("utf8").replace(/^\uFEFF/, ""));
  }
});

test("a Windows-1252 file (Excel's plain CSV) keeps its accents, the euro sign and the curly quotes", () => {
  const decoded = csv.decodeCsvBytes(Buffer.from(PT_TEXT, "latin1"));
  assert.deepEqual(decoded, { text: PT_TEXT, fallback: true });
  // 0x80 = euro, 0x93 / 0x94 = curly quotes, 0x96 = en dash: the bytes where Windows-1252 differs from Latin-1.
  assert.equal(csv.decodeCsvBytes(new Uint8Array([0x80, 0x93, 0x61, 0x94, 0x96])).text, "\u20ac\u201ca\u201d\u2013");
});

test("a FileReader gives an ArrayBuffer, and a single accented byte at the very end still falls back", () => {
  const bytes = Buffer.from("Name\r\nMacei\u00f3", "latin1");
  const arrayBuffer = bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.length);
  assert.deepEqual(csv.decodeCsvBytes(arrayBuffer), { text: "Name\r\nMacei\u00f3", fallback: true });
});

test("a byte-order mark names the encoding: UTF-16 both ways, and UTF-8 even with a damaged byte", () => {
  const le = Buffer.from("\uFEFF" + PT_TEXT, "utf16le");
  assert.deepEqual(csv.decodeCsvBytes(le), { text: PT_TEXT, fallback: false });
  assert.deepEqual(csv.decodeCsvBytes(Buffer.from(le).swap16()), { text: PT_TEXT, fallback: false });
  const damaged = Buffer.concat([Buffer.from("\uFEFFName\r\nS\u00e3o ", "utf8"), Buffer.from([0xE3])]);
  assert.deepEqual(csv.decodeCsvBytes(damaged), { text: "Name\r\nS\u00e3o \ufffd", fallback: false });
});

test("a Windows-1252 ';' file imports with its accents", () => {
  setLocale("pt-BR");
  const preview = csv.buildImportPreview(CONCEPT, csv.decodeCsvBytes(Buffer.from(PT_TEXT, "latin1")).text);
  assert.equal(preview.error, null);
  assert.deepEqual(preview.rows.map((r) => r.values.name), ["S\u00e3o Jo\u00e3o a\u00e7\u00facar", "Andr\u00e9"]);
  assert.equal(preview.rows[0].values.price, "10.5");
});

// The dialog itself, on a minimal fake page: what the file chooser puts in the text box, and when the note shows.
function fakeElement(tag) {
  return {
    tag: tag, className: "", textContent: "", value: "", hidden: false, dataset: {}, children: [], listeners: {},
    appendChild(child) { this.children.push(child); return child; },
    setAttribute() {},
    addEventListener(type, handler) { (this.listeners[type] = this.listeners[type] || []).push(handler); },
    fire(type) { (this.listeners[type] || []).forEach((handler) => handler()); }
  };
}
function findByClass(element, name) {
  if (String(element.className).split(" ").indexOf(name) !== -1) { return element; }
  for (const child of element.children || []) {
    const found = findByClass(child, name);
    if (found) { return found; }
  }
  return null;
}

test("the import dialog reads a chosen file by its bytes and says when Windows-1252 was assumed", () => {
  setLocale("en-US");
  const previousCreate = globalThis.document.createElement;
  const previousReader = globalThis.FileReader;
  globalThis.document.createElement = fakeElement;
  globalThis.FileReader = class {
    readAsArrayBuffer(file) {
      this.result = file.bytes.buffer.slice(file.bytes.byteOffset, file.bytes.byteOffset + file.bytes.length);
      this.onload();
    }
  };
  try {
    let body = null;
    const dialog = registered(Object.assign({}, host, {
      button: () => fakeElement("button"),
      openModal: (title, content) => { body = content; }
    }));
    dialog.openImportDialog(CONCEPT);
    const input = findByClass(body, "import-dropzone-input");
    const textarea = findByClass(body, "import-paste-area");
    const note = findByClass(body, "import-encoding-note");
    assert.equal(note.hidden, true, "no note before a file is chosen");
    const choose = (bytes) => { input.files = [{ name: "clientes.csv", bytes: bytes }]; input.fire("change"); };

    choose(Buffer.from(PT_TEXT, "latin1"));
    assert.equal(textarea.value, PT_TEXT);
    assert.equal(note.hidden, false);
    assert.match(note.textContent, /Windows-1252/);

    choose(Buffer.from("\uFEFF" + PT_TEXT, "utf8"));
    assert.equal(textarea.value, PT_TEXT);
    assert.equal(note.hidden, true, "a UTF-8 file takes the note away");

    choose(Buffer.from(PT_TEXT, "latin1"));
    textarea.fire("input");
    assert.equal(note.hidden, true, "typed or pasted text is not the file any more");
  } finally {
    globalThis.document.createElement = previousCreate;
    globalThis.FileReader = previousReader;
  }
});
