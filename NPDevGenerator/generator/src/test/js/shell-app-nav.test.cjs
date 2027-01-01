// A standalone page (My tasks, Executions, a hand-made page) showed a menu with none of the app's own screens: no way
// to the data and no way home. The business UI leaves the entries it drew for this account and those pages show them.
// Run in the generator build by BusinessUiScreenScriptsTest:
//   node --test shell-app-nav.test.cjs
// The shell's functions are taken out of shell.js.mustache by name (they hold no Mustache tag).
"use strict";
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");
const { test } = require("node:test");

const TEMPLATES = path.join(__dirname, "..", "..", "main", "resources", "npdev-templates");
const source = fs.readFileSync(path.join(TEMPLATES, "shell.js.mustache"), "utf8");

function shellFunction(name) {
  const start = source.indexOf("function " + name + "(");
  assert.ok(start >= 0, "shell.js.mustache has no " + name);
  let depth = 0;
  let end = source.indexOf("{", start);
  for (; end < source.length; end += 1) {
    if (source[end] === "{") { depth += 1; }
    if (source[end] === "}" && (depth -= 1) === 0) { break; }
  }
  return source.slice(start, end + 1);
}

function shell(state, store, language) {
  const drawn = [];
  const sandbox = {
    state,
    localStorage: {},
    OFFLINE_PREFIX: "npdev.offline.v1:",
    BUSINESS_UI_ROOT: "/npdev-business-ui/index.html",
    window: { NPDevI18n: { language: () => language || "en" } },
    readJsonStorage: (storage, key, fallback) => (key in store ? JSON.parse(store[key]) : fallback),
    writeJsonStorage: (storage, key, value) => { store[key] = JSON.stringify(value); },
    addLeafLink: (container, href, label) => drawn.push(label + " " + href),
    renderNativeGroup: (container, label, items) => items.forEach((i) => drawn.push(label + "/" + i.label + " " + i.href)),
    shellString: (key, fallback) => fallback
  };
  vm.createContext(sandbox);
  vm.runInContext(["nativeNavKey", "navLanguage", "rememberNativeNav", "renderAppNav"].map(shellFunction).join("\n"), sandbox);
  return { sandbox, drawn };
}

const NATIVE = {
  home: { label: "Home", hash: "concept-__home__" },
  groups: [{ label: "Data", items: [
    { label: "Leave request", hash: "concept-leave--LeaveRequest" },
    { label: "Order desk", hash: "concept-__panel-Desk__", href: "/npdev-workbench/Desk.html" }
  ] }]
};
const ME = { actorId: "emp", tenantId: "dev", token: "t" };

test("a standalone page shows the entries the business UI drew for this account", () => {
  const store = {};
  shell(ME, store).sandbox.rememberNativeNav(NATIVE);
  const page = shell(ME, store);
  page.sandbox.renderAppNav({});
  assert.deepEqual(page.drawn, [
    "Home /npdev-business-ui/index.html#concept-__home__",
    "Data/Leave request /npdev-business-ui/index.html#concept-leave--LeaveRequest",
    "Data/Order desk /npdev-workbench/Desk.html"
  ]);
});

test("another account, or another language, gets only the way home", () => {
  const store = {};
  shell(ME, store).sandbox.rememberNativeNav(NATIVE);
  for (const page of [shell({ actorId: "other", tenantId: "dev", token: "t" }, store), shell(ME, store, "pt")]) {
    page.sandbox.renderAppNav({});
    assert.deepEqual(page.drawn, ["Home /npdev-business-ui/index.html"]);
  }
});

test("a visitor who is not signed in gets no entry at all", () => {
  const page = shell({ actorId: "", tenantId: "", token: "" }, {});
  page.sandbox.renderAppNav({});
  page.sandbox.rememberNativeNav(NATIVE);
  assert.deepEqual(page.drawn, []);
});
