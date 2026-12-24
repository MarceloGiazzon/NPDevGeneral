// The shell's Administration group: each platform surface is listed for the callers its API admits, and the Executions
// page opened at its Analytics tab does not run into the other tab's refusal.
//   node --test shell-admin-links.test.cjs
// Run in the generator build by BusinessUiScreenScriptsTest. The shell's functions are taken out of shell.js.mustache by
// name (they hold no Mustache tag) and the two operator-page scripts are plain files, so what runs here is shipped text.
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

// Store and Box Inspector check the app's superUserRole, Promotion's read checks ADMIN, the executions recovery list
// checks SUPERUSER, the analytics of the caller's own tenant take an ADMIN, the model map takes either of the two.
const STORE_AND_BOX = ["#__store__", "#__boxview__"];
const PROMOTION = "#__promotion__";
const EXECUTIONS = "/npdev-business-ui/ops/executions.html";
const ANALYTICS = EXECUTIONS + "#analytics";
const MODEL_MAP = "/model-map.html";

/** The hrefs the section draws for this visitor. */
function links(state, concepts) {
  const drawn = [];
  const sandbox = {
    state,
    addCollapsibleSection: () => ({}),
    addLeafLink: (container, href) => drawn.push(href),
    businessHref: (name) => "#" + name,
    currentPath: () => "/",
    shellString: (key, fallback) => fallback,
    openIfActive: () => {}
  };
  vm.createContext(sandbox);
  vm.runInContext(shellFunction("renderNpdevSection") + "\nrenderNpdevSection({}, " + JSON.stringify({ concepts }) + ");", sandbox);
  return drawn;
}

const BUSINESS = [{ conceptName: "Tenant", displayName: "Tenants" }];
const PACKED = BUSINESS.concat([{ conceptName: "identity::User", displayName: "Users", admin: true }]);

test("a super user sees the fixed surfaces in an app with no admin concept", () => {
  assert.deepEqual(links({ isSuperUser: true, roles: ["ADMIN"] }, BUSINESS),
    STORE_AND_BOX.concat([PROMOTION, ANALYTICS, MODEL_MAP]));
});

test("the SUPERUSER role gets Executions, once, not the Analytics shortcut beside it", () => {
  assert.deepEqual(links({ isSuperUser: true, roles: ["ADMIN", "SUPERUSER"] }, BUSINESS),
    STORE_AND_BOX.concat([PROMOTION, EXECUTIONS, MODEL_MAP]));
  // the platform's super user need not hold the app's own superUserRole
  assert.deepEqual(links({ isSuperUser: false, roles: ["SUPERUSER"] }, PACKED), [EXECUTIONS, MODEL_MAP]);
});

test("a super user under another role name is offered neither Promotion nor the executions page", () => {
  assert.deepEqual(links({ isSuperUser: true, roles: ["OWNER"] }, BUSINESS), STORE_AND_BOX);
});

test("admin concepts stay listed before the surfaces", () => {
  assert.deepEqual(links({ isSuperUser: true, roles: ["OWNER"] }, PACKED), ["#identity::User"].concat(STORE_AND_BOX));
});

test("an ADMIN who is not the super user gets Analytics and the model map, and nobody else gets the group", () => {
  assert.deepEqual(links({ isSuperUser: false, roles: ["ADMIN"] }, PACKED), [ANALYTICS, MODEL_MAP]);
  assert.deepEqual(links({ isSuperUser: false, roles: ["USER"] }, PACKED), []);
});

test("a link with a fragment is marked current on its own page, and the app's section links are not", () => {
  function classOf(href, currentPage) {
    const made = [];
    const element = () => {
      const node = { className: "", appendChild() {}, setAttribute() {}, addEventListener() {} };
      made.push(node);
      return node;
    };
    const sandbox = {
      document: { createElement: element }, window: { location: { hash: "" } }, buildNavIcon: () => ({}), navIconKind: () => "run",
      activeRouteOf: (hash) => hash, container: { appendChild() {} }
    };
    vm.createContext(sandbox);
    vm.runInContext(shellFunction("addLeafLink") + "\naddLeafLink(container, " + JSON.stringify(href) + ", \"x\", "
      + JSON.stringify(currentPage) + ");", sandbox);
    return made[0].className;
  }
  assert.equal(classOf(ANALYTICS, "executions.html"), "active");
  assert.equal(classOf(EXECUTIONS, "executions.html"), "active");
  assert.equal(classOf("/npdev-business-ui/#concept-Tenant", ""), "");
});

// ---- the operator page the two links open ----

function fakeElement() {
  let handlers = [];
  return {
    value: "", textContent: "", innerHTML: "", hidden: false, style: {},
    setAttribute() {}, appendChild() {},
    addEventListener(type, fn, options) { handlers.push({ type, fn, once: Boolean(options && options.once) }); },
    fire(type) {
      const now = handlers.filter((h) => h.type === type);
      handlers = handlers.filter((h) => !(h.type === type && h.once));
      now.forEach((h) => h.fn({ key: "" }));
    }
  };
}

/** The page's two scripts in one window, on a browser that remembers a tenant from an earlier visit. */
function operatorPage(hash) {
  const elements = {};
  const requests = [];
  const onWindow = [];
  const location = { hash, pathname: EXECUTIONS, search: "" };
  const window = {
    location,
    history: { replaceState: (data, title, url) => { location.hash = url.includes("#") ? url.slice(url.indexOf("#")) : ""; } },
    localStorage: { getItem: () => "acme", setItem() {} },
    addEventListener: (type, fn) => onWindow.push({ type, fn }),
    NPDevShell: { api: { ready: () => Promise.resolve(), get: (url) => { requests.push(url); return new Promise(() => {}); } } }
  };
  const sandbox = {
    window,
    document: { getElementById: (id) => elements[id] || (elements[id] = fakeElement()), createElement: fakeElement },
    NPDevI18n: { t: (key, fallback) => fallback }
  };
  vm.createContext(sandbox);
  for (const script of ["executions.js", "executions-analytics.js"]) {
    vm.runInContext(fs.readFileSync(path.join(TEMPLATES, "static-assets", "ops", script), "utf8"), sandbox);
  }
  return {
    location,
    click: (id) => elements[id].fire("click"),
    go(next) { location.hash = next; onWindow.filter((h) => h.type === "hashchange").forEach((h) => h.fn({})); },
    async asked() { await new Promise((resolve) => setImmediate(resolve)); return requests.splice(0); }
  };
}

test("opened at Analytics, the page asks only for analytics until the other tab is chosen", async () => {
  const page = operatorPage("#analytics");
  assert.deepEqual(await page.asked(), ["/api/executions/analytics"]);
  page.click("tabAttention");
  assert.deepEqual(await page.asked(), ["/api/executions/attention?tenant=acme"]);
  page.click("tabAttention");
  assert.deepEqual(await page.asked(), []);
});

test("opened plain, the page still loads the recovery list at once", async () => {
  assert.deepEqual(await operatorPage("").asked(), ["/api/executions/attention?tenant=acme"]);
});

test("the menu's Analytics link works on the page itself, also after the other tab was chosen", async () => {
  const page = operatorPage("");
  await page.asked();
  page.go("#analytics");
  assert.deepEqual(await page.asked(), ["/api/executions/analytics"]);
  page.click("tabAttention");
  assert.equal(page.location.hash, "", "the address no longer claims the Analytics tab");
});
