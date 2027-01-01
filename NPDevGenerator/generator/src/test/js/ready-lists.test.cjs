// A concept's ready lists (manifest readyLists): who is offered each one, how it pages through GET /api/queries/{name},
// and that an export walks the list on screen. Run in the generator build by BusinessUiScreenScriptsTest:
//   node --test ready-lists.test.cjs
// The app's functions are taken out of business-ui-app.mustache by name (they hold no Mustache tag) and csv-io.js is a
// plain file, so what runs here is shipped text.
"use strict";
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");
const { test } = require("node:test");

const TEMPLATES = path.join(__dirname, "..", "..", "main", "resources", "npdev-templates");
const source = fs.readFileSync(path.join(TEMPLATES, "business-ui-app.mustache"), "utf8");

function appFunction(name) {
  const start = source.indexOf("\n  function " + name + "(");
  assert.ok(start >= 0, "business-ui-app.mustache has no " + name);
  let depth = 0;
  let end = source.indexOf("{", start);
  for (; end < source.length; end += 1) {
    if (source[end] === "{") { depth += 1; }
    if (source[end] === "}" && (depth -= 1) === 0) { break; }
  }
  return source.slice(start, end + 1);
}

const LISTS = [
  { query: "RunningLow", label: "Running Low" },
  { query: "Costly", label: "Costly", rolesNeeded: [["Manager", "Buyer"], ["Buyer"]] },
  { query: "Review", label: "Review", guarded: true },
  { query: "TopStock", label: "Top Stock", limit: 3 }
];

function app(roles, panel) {
  const sandbox = {
    state: { roles },
    panelState: () => panel,
    URLSearchParams,
    baseQueryParams: () => new URLSearchParams({ sort: "name" })
  };
  vm.createContext(sandbox);
  vm.runInContext(["holdsOneOf", "offeredReadyLists", "activeReadyList", "readyListUrl", "readListAnswer", "listUrl",
    "readyPage"].map(appFunction).join("\n"), sandbox);
  return sandbox;
}

const concept = { endpointBase: "/api/concepts/products", readyLists: LISTS };
const newPanel = (over) => Object.assign({ page: 0, size: 20, readyList: "", readyAllowed: {} }, over || {});
const names = (lists) => [...lists].map((list) => list.query);

test("a list is offered to who holds one role of every group, and a guarded one once the server allows it", () => {
  assert.deepEqual(names(app(["Clerk"], newPanel()).offeredReadyLists(concept)), ["RunningLow", "TopStock"]);
  assert.deepEqual(names(app(["manager"], newPanel()).offeredReadyLists(concept)), ["RunningLow", "TopStock"]);
  assert.deepEqual(names(app(["BUYER"], newPanel()).offeredReadyLists(concept)), ["RunningLow", "Costly", "TopStock"]);
  assert.deepEqual(names(app([], newPanel({ readyAllowed: { Review: true } })).offeredReadyLists(concept)),
    ["RunningLow", "Review", "TopStock"]);
  assert.deepEqual(names(app([], newPanel({ readyAllowed: { Review: false } })).offeredReadyLists(concept)),
    ["RunningLow", "TopStock"]);
});

test("All is the grid's own request; a chosen list pages through its query, without the grid's filter or sort", () => {
  assert.equal(app([], newPanel()).listUrl(concept), "/api/concepts/products?sort=name&page=0&size=20");
  assert.equal(app([], newPanel({ readyList: "RunningLow", page: 2 })).listUrl(concept),
    "/api/queries/RunningLow?offset=40&limit=20");
  // a list this person is not offered is not asked for, whatever the panel says
  assert.equal(app([], newPanel({ readyList: "Costly" })).listUrl(concept), "/api/concepts/products?sort=name&page=0&size=20");
});

test("the query's own limit is the most rows the list shows", () => {
  const sandbox = app([], newPanel({ readyList: "TopStock", size: 2, page: 1 }));
  assert.equal(sandbox.listUrl(concept), "/api/queries/TopStock?offset=2&limit=1");
  const answer = sandbox.readListAnswer({ rows: [{ id: 3 }], total: 10 }, LISTS[3]);
  assert.equal(answer.total, 3);
  assert.equal(answer.capped, 3);
  const short = sandbox.readListAnswer({ rows: [{ id: 1 }], total: 1 }, LISTS[3]);
  assert.equal(short.total, 1);
  assert.equal(short.capped, null);
  assert.equal(sandbox.readListAnswer({ content: [{ id: 1 }], totalElements: 7 }, null).total, 7);
});

test("an export walks the open list's own pages, and stops at its limit", async () => {
  const csvIo = fs.readFileSync(path.join(TEMPLATES, "static-assets", "business-ui", "views", "csv-io.js"), "utf8");
  let factory = null;
  const notices = [];
  const page = {
    NPDevI18n: { t: (key, fallback) => key, tag: () => "en-US" },
    NPDevViews: { registerModule: (name, f) => { factory = f; } },
    window: {},
    document: { body: { appendChild() {}, removeChild() {} }, createElement: () => ({ click() {} }) },
    URL: { createObjectURL: () => "blob:test", revokeObjectURL() {} },
    Blob, Intl, setTimeout, URLSearchParams
  };
  vm.createContext(page);
  vm.runInContext(csvIo, page);
  const limit = 150;
  const asked = [];
  const list = { query: "Latest", label: "Latest", limit };
  const sandbox = app([], newPanel({ readyList: "Latest" }));
  const listed = { endpointBase: "/api/concepts/orders", readyLists: [list], displayName: "Orders", conceptName: "Order" };
  const csv = factory({
    panelState: () => ({ page: 0 }),
    visibleFields: () => [{ name: "name", label: "Name", type: "string" }],
    baseQueryParams: () => new URLSearchParams(),
    readyPage: sandbox.readyPage,
    headers: () => ({}),
    setStatus() {},
    notify: (message, error) => notices.push({ message, error }),
    readListTruncation: () => null,
    fetchJson: async (url) => {
      asked.push(url);
      const params = new URL(url, "http://app.test").searchParams;
      const offset = Number(params.get("offset"));
      const count = Math.max(0, Math.min(Number(params.get("limit")), 400 - offset));
      return { rows: Array.from({ length: count }, (ignored, i) => ({ name: "r" + (offset + i) })), total: 400 };
    }
  });
  await csv.exportPanelCsv(listed);
  assert.deepEqual(asked, ["/api/queries/Latest?offset=0&limit=100", "/api/queries/Latest?offset=100&limit=50"]);
  assert.equal(notices.length, 1);
  assert.equal(notices[0].error, false);
});
