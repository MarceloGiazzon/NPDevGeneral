// Dates and numbers follow the region of the person's locale on the generated screens. Plain Node, no npm dependencies.
//   node --test locale-region.test.cjs
// Run in the generator build by BusinessUiScreenScriptsTest. The functions under test are taken out of the template
// assets by name (they are pure, and hold no Mustache tag), so what runs here is the shipped text.
"use strict";
process.env.TZ = "America/Sao_Paulo"; // west of Greenwich: a date-only value read as UTC would show the day before
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");
const { test } = require("node:test");

const templates = path.join(__dirname, "..", "..", "main", "resources", "npdev-templates");
const views = "static-assets/business-ui/views/";

/** The source of `function name(...) {...}` in a template file (brace matching; these functions hold no brace in a string). */
function functionSource(file, name) {
  const source = fs.readFileSync(path.join(templates, file), "utf8");
  const start = source.indexOf("function " + name + "(");
  assert.ok(start >= 0, file + " has no function " + name);
  let depth = 0;
  for (let i = source.indexOf("{", start); i < source.length; i += 1) {
    if (source[i] === "{") { depth += 1; }
    if (source[i] === "}" && (depth -= 1) === 0) { return source.slice(start, i + 1); }
  }
  throw new Error("unbalanced braces after " + name + " in " + file);
}

/** The named functions of one file, evaluated together for a visitor whose locale tag is `tag`. */
function load(file, names, tag) {
  const i18n = { tag: () => tag || "pt-BR", t: (key, fallback) => fallback };
  const sandbox = { NPDevI18n: i18n, window: { NPDevI18n: i18n }, DATE_ONLY_TEXT: /^(\d{4})-(\d{2})-(\d{2})$/ };
  vm.createContext(sandbox);
  vm.runInContext(names.map((name) => functionSource(file, name)).join("\n")
    + "\nthis.out = {" + names.join(",") + "};", sandbox, { filename: file });
  return sandbox.out;
}

const INSTANT = "2026-12-24T15:30:00Z";

test("business UI: a decimal in a preview or panel cell uses the region's decimal separator", () => {
  const f = load("business-ui-app.mustache", ["formatValue", "formatNumberValue"]);
  assert.equal(f.formatValue(1234.5), "1234,5");
  assert.equal(f.formatValue(12345.25), "12.345,25");
  assert.equal(f.formatValue(2026), "2026", "a whole number is left as it is: it may be a year or a code");
  assert.equal(f.formatValue("1234.5"), "1234.5", "text is never rewritten");
  assert.equal(f.formatValue(null), "-");
});

test("declared panels: a date column follows the region and the tile/chart numbers do too", () => {
  const app = load("business-ui-app.mustache", ["formatValue", "formatNumberValue", "formatDateValue"]);
  const source = functionSource(views + "declared-panels.js", "panelCellText");
  const sandbox = { formatValue: app.formatValue, formatDateValue: app.formatDateValue };
  vm.createContext(sandbox);
  vm.runInContext(source + "\nthis.out = panelCellText;", sandbox);
  assert.equal(sandbox.out({ type: "date" }, "2026-12-24"), "24/12/2026");
  assert.equal(sandbox.out({ type: "decimal" }, 2.5), "2,5");
  assert.equal(sandbox.out(null, "2026-12-24"), "2026-12-24", "a column of unknown type keeps its stored text");

  const widget = load(views + "declared-panels.js", ["formatWidgetNumber"]);
  assert.equal(widget.formatWidgetNumber(2.456), "2,46");
  assert.equal(widget.formatWidgetNumber(12500), "12.500");
  assert.equal(widget.formatWidgetNumber(7), "7");
});

test("home counts, attachment sizes and computed workbench values use the region's separators", () => {
  assert.equal(load(views + "home.js", ["countText"]).countText(12500), "12.500");
  assert.equal(load(views + "home.js", ["countText"]).countText(2026), "2026");
  assert.equal(load(views + "comments.js", ["humanSize"]).humanSize(1572864), "1,5 MB");
  const workbench = load("workbench-page.html.mustache", ["formatComputed", "plainNumber"]);
  assert.equal(workbench.formatComputed(1234.567), "1234,57");
  assert.equal(workbench.formatComputed(12000), "12.000");
  assert.equal(workbench.formatComputed("abc"), "abc");
});

test("timestamps of the promotion history and of earlier import runs are not raw ISO text", () => {
  const promotion = load(views + "admin-panels.js", ["formatTimestampMs"]).formatTimestampMs(Date.parse(INSTANT));
  assert.match(promotion, /^24\/12\/2026,? 12:30/);
  const imports = load(views + "data-imports.js", ["formatRunTime"]);
  assert.match(imports.formatRunTime(INSTANT), /^24\/12\/2026,? 12:30/);
  assert.equal(imports.formatRunTime(""), "");
});

test("the analytics page writes a duration's decimals the region's way", () => {
  const ops = load("static-assets/ops/executions-analytics.js", ["ms", "oneDecimal"]);
  assert.equal(ops.ms(12.34), "12,3 ms");
  assert.equal(ops.ms(1234), "1,2 s");
  assert.equal(ops.ms(61000), "1 min 1 s");
  assert.equal(ops.ms(null), "-");
});

test("the model map says when a shared view was saved in the region's date form", () => {
  const map = load("model-map/model-map.js", ["sharedViewDate"]);
  assert.equal(map.sharedViewDate(INSTANT), "24/12/2026");
  assert.equal(map.sharedViewDate(undefined), "");
});

/** NPDevI18n as a page loads it, with `saved` in localStorage and `browser` as navigator.language. */
function i18nFor(saved, browser) {
  const sandbox = { window: {}, localStorage: { getItem: () => saved }, navigator: { language: browser } };
  vm.createContext(sandbox);
  vm.runInContext(fs.readFileSync(path.join(templates, "npdev-i18n.js.mustache"), "utf8"), sandbox);
  return sandbox.window.NPDevI18n;
}

test("a stored tag that Intl cannot read never reaches the formatters", () => {
  for (const saved of ["1x-BR", "1x", "-BR", "x", "portuguese-BR", "pt BR"]) {
    const tag = i18nFor(saved, "en-US").tag();
    assert.doesNotThrow(() => (1.5).toLocaleString(tag), "stored " + saved + " answered " + tag);
    assert.equal(tag, "en-US", "stored " + saved);
  }
  assert.equal(i18nFor("pt-BR", "en-US").tag(), "pt-BR");
  assert.equal(i18nFor("es_mx", "en-US").tag(), "es-MX");
  assert.equal(i18nFor("zh-Hant-TW", "en-US").tag(), "zh-TW");
  assert.equal(i18nFor("", "de-DE").tag(), "en", "the browser's region counts only for the language in force");
});
