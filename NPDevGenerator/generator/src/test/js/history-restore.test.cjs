// "Restore this value" in a record's history: offered only for a field this person may edit, and written through the
// record's ordinary update. Plain Node, no npm dependencies.
//   node --test history-restore.test.cjs
// Run in the generator build by BusinessUiScreenScriptsTest. views/history.js is a verbatim asset; the two functions of
// business-ui-app.mustache are taken out by name (they hold no Mustache tag), so what runs here is the shipped text.
"use strict";
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");
const { test } = require("node:test");

const templates = path.join(__dirname, "..", "..", "main", "resources", "npdev-templates");

const i18n = {
  t: (key, fallback, vars) => String(fallback).replace(/\{(\w+)\}/g, (m, n) => (vars && vars[n] != null ? vars[n] : m)),
  tag: () => "en-US"
};

// ---- the history section ----------------------------------------------------------------------------------------------
class El {
  constructor(tag) { this.tag = tag; this.children = []; this.attrs = {}; this.on = {}; this.className = ""; this.own = ""; this.disabled = false; }
  appendChild(child) { this.children.push(child); return child; }
  set innerHTML(value) { assert.equal(value, ""); this.children = []; this.own = ""; }
  set textContent(value) { this.children = []; this.own = String(value); }
  get textContent() { return this.own + this.children.map((c) => c.textContent).join(""); }
  setAttribute(name, value) { this.attrs[name] = String(value); }
  addEventListener(type, listener) { this.on[type] = listener; }
  click() { return this.on.click({ preventDefault() {} }); }
}
const all = (node, out = []) => { out.push(node); node.children.forEach((c) => all(c, out)); return out; };

let history = null;
const sandbox = {
  NPDevI18n: i18n,
  window: { NPDevViews: { registerDetailSection: (name, impl) => { history = impl; } } },
  document: { createElement: (tag) => new El(tag) },
  URLSearchParams
};
vm.createContext(sandbox);
vm.runInContext(fs.readFileSync(path.join(templates, "static-assets", "business-ui", "views", "history.js"), "utf8"), sandbox);

const FIELDS = [
  { name: "name", label: "Name", type: "string", required: true },
  { name: "price", label: "Price", type: "decimal" },
  { name: "qty", label: "Qty", type: "integer" },
  { name: "paid", label: "Paid", type: "boolean" },
  { name: "note", label: "Note", type: "string" },
  { name: "secret", label: "Secret", type: "string" },
  { name: "extra", label: "Extra", type: "object" },
  { name: "locked", label: "Locked", type: "string" }
];
const RECORD = { id: "r1", name: "New name", price: 12.5, qty: 3, paid: true, note: "kept", secret: "x", extra: {}, locked: "b" };

function row(action, outcome, changes) {
  return { timestampMs: 0, actorId: "ana", action, outcome, meta: { fieldChanges: JSON.stringify(changes) } };
}
const change = (field, before, after) => ({ field, before, after });

/** Renders the section over `rows`, opens it, and answers the restore buttons by the field each one names. */
async function open(rows, helpers) {
  const restored = [];
  const ctx = {
    concept: { conceptName: "Item", idField: "id", fields: FIELDS },
    record: RECORD,
    helpers: Object.assign({
      fetchJson: async () => rows,
      headers: () => ({}),
      field: (name) => FIELDS.find((f) => f.name === name) || null,
      renderValue: (target, f, value) => { target.textContent = "typed:" + value; },
      canRestore: (f) => f.name !== "locked",
      restoreValue: async (f, value) => { restored.push([f.name, value]); }
    }, helpers || {})
  };
  const section = history.render(ctx);
  await all(section).find((n) => n.tag === "button").click();
  const buttons = new Map();
  all(section).filter((n) => n.tag === "button" && n.className === "history-restore")
    .forEach((b) => buttons.set(b.attrs["aria-label"].replace("Restore this value of ", ""), b));
  return { section, buttons, restored };
}

const UPDATE = row("CRUD_UPDATE", "ALLOW", [
  change("name", "Old name", "New name"),
  change("price", "10.20", "12.50"),
  change("qty", "2", "3"),
  change("paid", "false", "true"),
  change("note", "null", "kept"),
  change("secret", "***", "***"),
  change("extra", "{a=1}", "{}"),
  change("locked", "a", "b")
]);

test("a past value can be put back, typed as the update route takes it", async () => {
  const { buttons, restored } = await open([UPDATE]);
  assert.deepEqual([...buttons.keys()], ["Name", "Price", "Qty", "Paid", "Note"],
    "not a redacted value, not a structure, not a field this person may not edit");
  for (const button of buttons.values()) {
    assert.equal(button.textContent, "Restore this value");
    await button.click();
  }
  assert.deepEqual(restored, [["name", "Old name"], ["price", "10.20"], ["qty", 2], ["paid", false], ["note", null]]);
});

test("nothing is offered to a person who may not edit", async () => {
  assert.equal((await open([UPDATE], { canRestore: () => false })).buttons.size, 0);
  assert.equal((await open([UPDATE], { canRestore: undefined })).buttons.size, 0);
});

test("nothing is offered for the value the record already holds, a refused change or a creation", async () => {
  const same = row("CRUD_UPDATE", "ALLOW", [change("name", "New name", "Other"), change("price", "12.50", "1")]);
  const denied = row("CRUD_UPDATE", "DENY", [change("name", "Never", "Was")]);
  const created = row("CRUD_CREATE", "ALLOW", [change("name", "null", "First")]);
  assert.equal((await open([same, denied, created])).buttons.size, 0);
});

test("a value that anonymising replaced is not offered back", async () => {
  const anonymised = row("CRUD_UPDATE", "ALLOW", [
    change("name", "[removed]", "Old name"),
    change("note", "Call about [removed]", "other")
  ]);
  assert.equal((await open([anonymised])).buttons.size, 0);
});

test("a required field is not offered an empty value", async () => {
  const emptied = row("CRUD_UPDATE", "ALLOW", [change("name", "null", "New name")]);
  assert.equal((await open([emptied])).buttons.size, 0);
});

test("a reference is put back by the id the history recorded", async () => {
  const owner = { name: "owner", label: "Owner", type: "string", reference: { targetConcept: "User" } };
  const before = "7b2f0c1e-0000-4000-8000-000000000001";
  const { buttons, restored } = await open(
    [row("CRUD_UPDATE", "ALLOW", [change("owner", before, "7b2f0c1e-0000-4000-8000-000000000002")])],
    { field: () => owner });
  await buttons.get("Owner").click();
  assert.deepEqual(restored, [["owner", before]]);
});

test("past numbers and dates are drawn like the record's own values", async () => {
  const { section } = await open([row("CRUD_UPDATE", "ALLOW", [change("price", "10.20", "12.50")])]);
  const cells = all(section).filter((n) => n.tag === "td").map((n) => n.textContent);
  assert.deepEqual(cells, ["typed:10.20Restore this value", "typed:12.50"]);
});

// ---- the app's side: who may, and the write itself ---------------------------------------------------------------------
const app = fs.readFileSync(path.join(templates, "business-ui-app.mustache"), "utf8");

function functionSource(name) {
  const at = app.indexOf("function " + name + "(");
  assert.ok(at >= 0, "business-ui-app.mustache has no function " + name);
  const start = app.slice(at - 6, at) === "async " ? at - 6 : at;
  let depth = 0;
  for (let i = app.indexOf("{", app.indexOf(")", at)); i < app.length; i += 1) {
    if (app[i] === "{") { depth += 1; }
    if (app[i] === "}" && (depth -= 1) === 0) { return app.slice(start, i + 1); }
  }
  throw new Error("unbalanced braces after " + name);
}

function appSide(extra) {
  const names = ["canRestoreField", "restoreFieldValue", "formFields", "conceptAllows", "isFieldVisible", "isFieldEnabled",
    "isFieldReadonlyByCondition", "writeRefused", "holdsOneOf"];
  const context = Object.assign({
    state: { permissions: null, roles: [] },
    // visibleWhen / enabledWhen / readonlyWhen here are the words "true" and "false"; an absent one means "true" for the
    // first two, and the app never asks it for an absent readonlyWhen
    evaluateWhen: (expr) => (expr ? expr === "true" : true),
    platformString: i18n.t,
    headers: () => ({ "X-Api-Key": "k" })
  }, extra || {});
  vm.createContext(context);
  vm.runInContext(names.map(functionSource).join("\n") + "\nthis.out = {" + names.join(",") + "};", context);
  return context.out;
}

test("canRestoreField: only what the edit form would let this person change", () => {
  const fields = [
    { name: "name", type: "string" },
    { name: "kept", type: "string", readOnly: true },
    { name: "scoped", type: "string", accessWriteScoped: true, accessWriteRoles: ["Manager"] },
    { name: "denied", type: "string", permissionOverlay: { visible: true, editable: false } },
    { name: "hidden", type: "string", showInDefaultWebUi: false },
    { name: "off", type: "string", enabledWhen: "false" },
    { name: "frozen", type: "string", readonlyWhen: "true" },
    { name: "pin", type: "string", widget: "password" },
    { name: "blob", type: "file" },
    { name: "stage", type: "string", lifecycleStatus: true }
  ];
  const concept = { conceptName: "Item", fields };
  const allowed = (side) => fields.filter((f) => side.canRestoreField(concept, {}, f)).map((f) => f.name);
  assert.deepEqual(allowed(appSide()), ["name"]);
  assert.deepEqual(allowed(appSide({ state: { permissions: { concepts: { Item: { update: false } } } } })), []);
});

test("restoreFieldValue: one field through the record's ordinary update, with the version the person saw", async () => {
  const calls = [];
  const seen = [];
  const side = appSide({
    fetchJson: async (url, options) => { calls.push({ url, method: options.method, body: JSON.parse(options.body) }); },
    closeModal: () => seen.push("close"),
    notify: (message, error) => seen.push([message, error]),
    reloadAfterMutation: async () => seen.push("reload"),
    openRecordById: async (name, id) => seen.push("open " + name + " " + id),
    friendlyServerMessage: (payload, message) => message
  });
  const concept = { conceptName: "Item", idField: "id", endpointBase: "/api/concepts/items" };
  await side.restoreFieldValue(concept, { id: "a b", version: 4 }, { name: "price", label: "Price" }, "10.20");
  assert.deepEqual(calls, [{ url: "/api/concepts/items/a%20b", method: "PUT", body: { price: "10.20", version: 4 } }]);
  assert.deepEqual(seen, ["close", ["Price was put back to its earlier value.", false], "reload", "open Item a b"]);
});

test("restoreFieldValue: a refused write is said in the server's words and leaves the record open", async () => {
  const seen = [];
  const side = appSide({
    fetchJson: async () => { const e = new Error("You may not change this record."); e.status = 403; throw e; },
    closeModal: () => seen.push("close"),
    notify: (message, error) => seen.push([message, error]),
    friendlyServerMessage: (payload, message) => message
  });
  await side.restoreFieldValue({ conceptName: "Item", idField: "id", endpointBase: "/x" }, { id: "1" }, { name: "n" }, "v");
  assert.deepEqual(seen, [["You may not change this record.", true]]);
});
