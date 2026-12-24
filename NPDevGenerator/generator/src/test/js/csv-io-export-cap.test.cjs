// A cut export says so, and says why (views/csv-io.js). Plain Node, no npm dependencies.
//   CSV_IO_JS=<path to csv-io.js> node --test csv-io-export-cap.test.cjs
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
globalThis.NPDevI18n = {
  // the message id travels in front of the text, so a test can say WHICH sentence the person was shown
  t: (key, fallback, vars) => key + "|" + String(fallback).replace(/\{(\w+)\}/g, (m, n) => (vars && vars[n] != null ? vars[n] : m)),
  tag: () => "en-US"
};
let registered = null;
globalThis.window = {
  NpdevXlsx: { writeXlsx: () => new Blob(["x"]) }
};
globalThis.NPDevViews = { registerModule: (name, factory) => { registered = factory; } };
URL.createObjectURL = () => "blob:test";
URL.revokeObjectURL = () => {};
globalThis.document = {
  body: { appendChild() {}, removeChild() {} },
  createElement: () => ({ click() {} })
};
vm.runInThisContext(fs.readFileSync(csvIoPath, "utf8"), { filename: csvIoPath });
assert.equal(typeof registered, "function", "csv-io.js registers the csvIo module");

/** A list endpoint over `total` matching rows; `searchCapped` = the free-text search looked at its capped list only. */
async function runExport(method, total, searchCapped) {
  const notices = [];
  const host = {
    panelState: () => ({ page: 0 }),
    visibleFields: () => [{ name: "name", label: "Name", type: "string" }],
    baseQueryParams: () => new URLSearchParams(),
    headers: () => ({}),
    setStatus() {},
    notify: (message, error) => notices.push({ message, error }),
    readListTruncation: () => (searchCapped ? { limit: 1000 } : null),
    fetchJson: async (url, options) => {
      const params = new URL(url, "http://app.test").searchParams;
      const page = Number(params.get("page"));
      const size = Number(params.get("size"));
      if (options.onResponse) { options.onResponse({}); }
      const count = Math.max(0, Math.min(size, total - page * size));
      return { content: Array.from({ length: count }, (ignored, i) => ({ name: "r" + (page * size + i) })), totalElements: total };
    }
  };
  const csv = registered(host);
  await csv[method]({ displayName: "Orders", conceptName: "Order", endpointBase: "/api/concepts/orders" });
  assert.equal(notices.length, 1, "one notice per export: " + JSON.stringify(notices));
  return notices[0];
}

for (const method of ["exportPanelCsv", "exportPanelXlsx"]) {
  test(method + ": a file cut at the row limit says it is incomplete and names the limit, not a search", async () => {
    const notice = await runExport(method, 50001, false);
    assert.match(notice.message, /^panels\.csv\.exportIncompleteRowLimit\|/);
    assert.match(notice.message, /incomplete/);
    assert.match(notice.message, /50,000/);
    assert.doesNotMatch(notice.message, /search/i);
    assert.equal(notice.error, true, "the warning stays on screen until it is dismissed");
  });

  test(method + ": exactly the limit is a complete file", async () => {
    const notice = await runExport(method, 50000, false);
    assert.doesNotMatch(notice.message, /incomplete/i);
    assert.match(notice.message, /50000 row/);
    assert.equal(notice.error, false);
  });

  test(method + ": a capped search says the search is why", async () => {
    const notice = await runExport(method, 12, true);
    assert.match(notice.message, /^panels\.csv\.exportIncompleteSearch\|/);
    assert.match(notice.message, /incomplete/);
    assert.match(notice.message, /search/i);
    assert.equal(notice.error, true);
  });
}
