// A lifecycle's status field offers only the moves this person may make out of the state the record is in; the server
// still decides. Run in the generator build by BusinessUiScreenScriptsTest:
//   node --test status-choices.test.cjs
// The app's functions are taken out of business-ui-app.mustache by name (they hold no Mustache tag) and board.js is a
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

function app(roles) {
  const sandbox = { state: { roles } };
  vm.createContext(sandbox);
  vm.runInContext(["holdsOneOf", "mayTakeTransition", "withStatesOnly", "onlyReachableStates", "onlyTargetStates"].map(appFunction).join("\n"), sandbox);
  return sandbox;
}

// The shape BusinessUiEmitter writes for the leave pack's request.
const DECIDERS = ["ADMIN", "LEAVE_APPROVER"];
const FIELD = {
  name: "status",
  enumValues: ["PENDING", "APPROVED", "REJECTED", "CANCELLED"],
  enumOptions: ["PENDING", "APPROVED", "REJECTED", "CANCELLED"].map((v) => ({ value: v, label: v })),
  lifecycleMoves: [
    { from: "PENDING", to: "APPROVED", anyRole: DECIDERS },
    { from: "PENDING", to: "REJECTED", anyRole: DECIDERS },
    { from: "PENDING", to: "CANCELLED" },
    { from: "APPROVED", to: "CANCELLED" }
  ]
};
const values = (field) => [...field.enumValues];

test("an employee is offered the state the record is in and the moves no role guards", () => {
  const sandbox = app(["EMPLOYEE"]);
  assert.deepEqual(values(sandbox.onlyReachableStates(FIELD, "PENDING", "PENDING")), ["PENDING", "CANCELLED"]);
  assert.deepEqual([...sandbox.onlyReachableStates(FIELD, "PENDING", "PENDING").enumOptions].map((o) => o.value), ["PENDING", "CANCELLED"]);
});

test("a person holding one of the guard's roles, in any case, is offered the decision", () => {
  assert.deepEqual(values(app(["leave_approver"]).onlyReachableStates(FIELD, "PENDING", "PENDING")),
    ["PENDING", "APPROVED", "REJECTED", "CANCELLED"]);
});

test("a move out of another state is never offered, and a final state offers only itself", () => {
  const admin = app(["ADMIN"]);
  assert.deepEqual(values(admin.onlyReachableStates(FIELD, "APPROVED", "APPROVED")), ["APPROVED", "CANCELLED"]);
  assert.deepEqual(values(admin.onlyReachableStates(FIELD, "REJECTED", "REJECTED")), ["REJECTED"]);
});

test("the value the form is opened with stays selectable; a record with no status keeps every choice", () => {
  const sandbox = app(["EMPLOYEE"]);
  assert.deepEqual(values(sandbox.onlyReachableStates(FIELD, "PENDING", "APPROVED")), ["PENDING", "APPROVED", "CANCELLED"]);
  assert.equal(sandbox.onlyReachableStates(FIELD, "", ""), FIELD);
  assert.equal(sandbox.onlyReachableStates(FIELD, undefined, undefined), FIELD);
  assert.equal(FIELD.enumValues.length, 4, "the manifest's field is not narrowed in place");
});

test("a change to several records offers every state some permitted move ends in", () => {
  assert.deepEqual(values(app(["EMPLOYEE"]).onlyTargetStates(FIELD)), ["CANCELLED"]);
  assert.deepEqual(values(app(["ADMIN"]).onlyTargetStates(FIELD)), ["APPROVED", "REJECTED", "CANCELLED"]);
  const plain = { name: "kind", enumValues: ["A"] };
  assert.equal(app([]).onlyTargetStates(plain), plain, "a field with no lifecycle is left alone");
});

test("the board offers a card the same moves as the form", () => {
  const views = {};
  const sandbox = { window: { NPDevViews: { register: (name, view) => { views[name] = view; } } } };
  vm.createContext(sandbox);
  vm.runInContext(fs.readFileSync(path.join(TEMPLATES, "static-assets", "business-ui", "views", "board.js"), "utf8"), sandbox);
  const board = { restricted: true, columns: [], transitions: FIELD.lifecycleMoves };
  const may = app(["EMPLOYEE"]).mayTakeTransition;
  assert.deepEqual([...views.board._allowedTargets(board, "PENDING", may)].map((t) => t.to), ["CANCELLED"]);
  assert.equal(views.board._allowedTargets(board, "PENDING").length, 3, "with no role check every declared move");
});
