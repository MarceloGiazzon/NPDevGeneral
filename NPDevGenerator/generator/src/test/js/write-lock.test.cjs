// A field with a write rule is locked only for someone the rule refuses, as far as the screen can know: the manifest's
// accessWriteRoles are the roles the rule cannot be true without. Run in the generator build by
// BusinessUiScreenScriptsTest:
//   node --test write-lock.test.cjs
// The app's functions are taken out of business-ui-app.mustache by name (they hold no Mustache tag), so what runs here
// is shipped text.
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

function app(roles) {
  const sandbox = { state: { roles }, evaluateWhen: (when) => when === "always" };
  vm.createContext(sandbox);
  // writeRefused is optional here, so the behaviour checks also run (and fail) against the app before it existed.
  const names = ["holdsOneOf", "writeRefused", "isFieldReadonlyByCondition"].filter((n) => source.includes("\n  function " + n + "("));
  vm.runInContext(names.map(appFunction).join("\n"), sandbox);
  return sandbox;
}

const byRole = { name: "level", accessWriteScoped: true, accessWriteRoles: ["Manager", "HrAdmin"] };
const byRecord = { name: "remark", accessWriteScoped: true };

test("a person holding one of the rule's roles may type in the field, whatever the case of the name", () => {
  assert.equal(app(["MANAGER"]).isFieldReadonlyByCondition(byRole, {}), false);
  assert.equal(app(["hradmin", "Clerk"]).isFieldReadonlyByCondition(byRole, {}), false);
});

test("a person holding none of them is shown it locked", () => {
  assert.equal(app(["Clerk"]).isFieldReadonlyByCondition(byRole, {}), true);
  assert.equal(app([]).isFieldReadonlyByCondition(byRole, {}), true);
});

test("a rule that depends on the record is left to the server", () => {
  assert.equal(app(["Clerk"]).isFieldReadonlyByCondition(byRecord, {}), false);
});

test("the live per-person answer and readonlyWhen still lock", () => {
  assert.equal(app(["Manager"]).isFieldReadonlyByCondition(
    Object.assign({ permissionOverlay: { editable: false } }, byRole), {}), true);
  assert.equal(app(["Manager"]).isFieldReadonlyByCondition(Object.assign({ readonlyWhen: "always" }, byRole), {}), true);
});
