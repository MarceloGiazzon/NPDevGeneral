// After an anonymisation, the record view that asked for it: the dialog closes, every list is read again, and the
// keyboard is left on the list on screen (the row that opened the record is redrawn). Plain Node, no npm dependencies.
//   node --test anonymise-done.test.cjs
// Run in the generator build by BusinessUiScreenScriptsTest. openAnonymise and sectionId are taken out of
// business-ui-app.mustache by name (they hold no Mustache tag), so what runs here is the shipped text.
"use strict";
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");
const { test } = require("node:test");

const app = fs.readFileSync(
  path.join(__dirname, "..", "..", "main", "resources", "npdev-templates", "business-ui-app.mustache"), "utf8");

function functionSource(name) {
  const at = app.indexOf("function " + name + "(");
  assert.ok(at >= 0, "business-ui-app.mustache has no function " + name);
  let depth = 0;
  for (let i = app.indexOf("{", app.indexOf(")", at)); i < app.length; i += 1) {
    if (app[i] === "{") { depth += 1; }
    if (app[i] === "}" && (depth -= 1) === 0) { return app.slice(at, i + 1); }
  }
  throw new Error("unbalanced braces after " + name);
}

/**
 * Runs a finished anonymisation of a "clinic::Patient" record; {@code shown} is whether that kind's list is on screen,
 * {@code movedTo} a control the person goes to while the lists are being read. As in the app, a read rebuilds the page
 * when it starts and again when it ends: the list is then a new node, and a keyboard left on the old one is on <body>.
 */
async function finish(shown, movedTo) {
  const events = [];
  const body = { name: "body" };
  const document = { body, activeElement: body };
  const node = (name, display) => ({ name, style: { display: display || "" }, focus() { document.activeElement = this; } });
  let section = node("section", shown ? "" : "none");
  const main = node("main");
  document.getElementById = (id) => (id === "concept-clinic--Patient" ? section : null);
  const rebuild = () => {
    if (document.activeElement === section) { document.activeElement = body; }
    section = node("section", shown ? "" : "none");
  };
  const concept = { conceptName: "clinic::Patient", idField: "id" };
  let dialog = null;
  const context = {
    window: { NPDevPrivacy: { open: (options) => { dialog = options; } } },
    document,
    el: { app: main },
    state: { manifest: {}, referenceLabels: { stale: true } },
    headers: () => ({}),
    runtimeAuthMode: () => "none",
    recordDisplayLabel: () => "Ana",
    closeModal: () => events.push("close"),
    visibleConcepts: () => [concept],
    loadPanel: async (one) => {
      events.push("load " + one.conceptName);
      rebuild();
      await new Promise((resolve) => setImmediate(resolve));
      if (movedTo) { document.activeElement = movedTo; }
      rebuild();
    }
  };
  vm.createContext(context);
  vm.runInContext(functionSource("sectionId") + "\n" + functionSource("openAnonymise")
    + "\nthis.out = openAnonymise;", context);
  context.out(concept, { id: "p-1" });
  dialog.onDone({});
  // Each read ends on the next turn of the loop; two turns are past them and past whatever waited for them. No timer:
  // on a busy machine a short one can fire first.
  for (let turn = 0; turn < 2; turn += 1) { await new Promise((resolve) => setImmediate(resolve)); }
  return { events, context, document, section, main };
}

test("the keyboard ends on the list that is on screen, after the reads have rebuilt it", async () => {
  const { events, context, document, section, main } = await finish(true);
  assert.deepEqual(events, ["close", "load clinic::Patient"]);
  assert.equal(document.activeElement, section);
  assert.equal(section.tabIndex, -1);
  assert.equal(main.tabIndex, undefined);
  assert.equal(Object.keys(context.state.referenceLabels).length, 0);
});

test("a record opened from another screen leaves the keyboard on the main area", async () => {
  const { document, main } = await finish(false);
  assert.equal(document.activeElement, main);
  assert.equal(main.tabIndex, -1);
});

test("a person who went on to another control during the reads keeps it", async () => {
  const search = { name: "search" };
  const { document } = await finish(true, search);
  assert.equal(document.activeElement, search);
});
