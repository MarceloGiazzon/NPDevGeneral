// A panel's header shows only the buttons the server offers this person. Plain Node, no npm dependencies.
//   node --test panel-actions-offered.test.cjs
// Run in the generator build by BusinessUiScreenScriptsTest.
"use strict";
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const { test } = require("node:test");

const source = fs.readFileSync(path.join(__dirname, "..", "..", "main", "resources", "npdev-templates",
  "static-assets", "business-ui", "views", "declared-panels.js"), "utf8").replace(/\r\n/g, "\n");
const start = source.indexOf("    function notOffered(");
const notOffered = new Function(source.slice(start, source.indexOf("\n    }\n", start) + 6) + "\nreturn notOffered;")();

test("a button the loaded panel left out is not shown", () => {
  const entry = { loaded: true, actions: [{ name: "listOrders" }] };
  assert.equal(notOffered(entry, "listOrders"), false);
  assert.equal(notOffered(entry, "approve"), true);
  assert.equal(notOffered({ loaded: true }, "approve"), true);
});

test("nothing is hidden before the panel has loaded", () => {
  assert.equal(notOffered({ loaded: false, actions: [] }, "approve"), false);
});

test("the header loop asks before it draws a button", () => {
  const loop = source.indexOf("(panelMeta.actions || []).forEach(");
  const asked = source.indexOf("if (notOffered(headerEntry, action.name)) { return; }", loop);
  assert.ok(loop > 0 && asked > loop && asked < source.indexOf("actionHost.appendChild(", loop));
});
