// Stored rich text is hostile input: whatever was written through the API is rebuilt from an allow-list before it reaches
// the page. Run in the generator build by BusinessUiScreenScriptsTest:
//   node --test richtext-sanitize.test.cjs
// views/form-inputs.js is a plain file, so what runs here is shipped text. There is no HTML parser without a package, so
// each case hands the sanitizer the tree a browser builds from the markup in its comment; DOMParser and document are
// small fakes. Any innerHTML assignment throws.
"use strict";
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");
const { test } = require("node:test");

const VIEW = path.join(__dirname, "..", "..", "main", "resources", "npdev-templates", "static-assets", "business-ui",
  "views", "form-inputs.js");

const ELEMENT = 1;
const TEXT = 3;
const COMMENT = 8;

// A node of the parsed (input) tree; tagName as the browser reports it (upper case for HTML, as written for SVG).
function h(tagName, attributes, ...children) {
  return {
    nodeType: ELEMENT,
    tagName,
    childNodes: children.map((c) => (typeof c === "string" ? { nodeType: TEXT, nodeValue: c } : c)),
    getAttribute: (name) => (Object.prototype.hasOwnProperty.call(attributes, name) ? attributes[name] : null)
  };
}

const escapeHtml = (s) => s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");

function serialise(node) {
  if (node.text !== undefined) { return escapeHtml(node.text); }
  const attributes = node.attributes.map(([n, v]) => " " + n + "=\"" + escapeHtml(v) + "\"").join("");
  const open = "<" + node.tag + attributes + ">";
  return node.tag === "br" ? open : open + node.children.map(serialise).join("") + "</" + node.tag + ">";
}

function harness() {
  const seen = { parsed: [], created: new Set(), body: null };
  const element = (tag) => ({
    tag,
    attributes: [],
    children: [],
    setAttribute(name, value) { this.attributes.push([name, value]); },
    appendChild(child) { this.children.push(child); },
    get innerHTML() { return this.children.map(serialise).join(""); },
    set innerHTML(value) { throw new Error("the sanitizer assigned innerHTML: " + value); }
  });
  let factory = null;
  const sandbox = {
    NPDevViews: { registerModule: (name, f) => { factory = f; } },
    Node: { ELEMENT_NODE: ELEMENT, TEXT_NODE: TEXT },
    document: {
      createElement: (tag) => { seen.created.add(tag); return element(tag); },
      createTextNode: (text) => ({ text })
    },
    DOMParser: class {
      parseFromString(source, type) {
        seen.parsed.push([source, type]);
        return { body: seen.body };
      }
    }
  };
  vm.createContext(sandbox);
  vm.runInContext(fs.readFileSync(VIEW, "utf8"), sandbox);
  const { sanitizeRichText } = factory({});
  seen.sanitize = (...nodes) => {
    seen.body = h("BODY", {}, ...nodes);
    return sanitizeRichText("raw");
  };
  seen.sanitizeRichText = sanitizeRichText;
  return seen;
}

const link = (href, extra) => h("A", Object.assign({ href }, extra), "t");

test("the raw string goes to an inert parser as HTML and nowhere else", () => {
  const ui = harness();
  ui.body = h("BODY", {});
  assert.equal(ui.sanitizeRichText("<img src=x onerror=alert(1)>"), "");
  assert.deepEqual(ui.parsed, [["<img src=x onerror=alert(1)>", "text/html"]]);
  ui.sanitizeRichText(null);
  assert.equal(ui.parsed[1][0], "");
});

test("an image or svg handler inside a wrapper that is unwrapped does not survive", () => {
  const ui = harness();
  // <div><img src=x onerror="..."></div>
  assert.equal(ui.sanitize(h("DIV", {}, h("IMG", { src: "x", onerror: "window.__xss=1" }))), "");
  // <svg><svg onload="..."></svg></svg>
  assert.equal(ui.sanitize(h("svg", {}, h("svg", { onload: "window.__xss=2" }))), "");
  // <div><div><b onclick="..." style="...">bold</b></div></div>
  assert.equal(ui.sanitize(h("DIV", {}, h("DIV", {}, h("B", { onclick: "x()", style: "color:red" }, "bold")))),
    "<b>bold</b>");
});

test("iframe, style, script and template go with their content; comments are dropped", () => {
  const ui = harness();
  // <p>a<iframe srcdoc="...">inner</iframe><style>*{x}</style><script>alert(1)</script><!-- c -->b</p>
  assert.equal(ui.sanitize(h("P", {}, "a", h("IFRAME", { srcdoc: "<script>x</script>", src: "data:text/html,x" }, "inner"),
    h("STYLE", {}, "*{x}"), h("SCRIPT", {}, "alert(1)"), h("TEMPLATE", {}), { nodeType: COMMENT, nodeValue: "c" }, "b")),
  "<p>ab</p>");
});

test("a script address is not a link, however it is spelt", () => {
  const ui = harness();
  const hostile = [
    "javascript:alert(1)",
    "JaVaScRiPt:alert(1)",
    "java\tscript:alert(1)",      // also what java&#9;script: and java&Tab;script: parse to
    "java\nscr\ript:alert(1)",    // java&NewLine;scr&#13;ipt:
    " \t\n javascript:alert(1)",
    "\u0001javascript:alert(1)",
    "\u00a0javascript:alert(1)",
    "javascript&colon;alert(1)",
    "vbscript:x",
    "data:text/html;base64,PHNjcmlwdD4=",
    "DATA:image/svg+xml,<svg onload=alert(1)>",
    "file:///etc/passwd",
    "//evil.example/x",
    "/api/auth/logout",
    "https:relative",
    "ht tp://evil.example",
    "x\" onmouseover=\"alert(1)",
    "",
    undefined
  ];
  for (const href of hostile) {
    assert.equal(ui.sanitize(link(href)), "t", "kept as a link: " + JSON.stringify(href));
  }
  // an SVG <a> reports a lower-case tagName and may carry xlink:href
  assert.equal(ui.sanitize(h("a", { "xlink:href": "javascript:alert(1)" }, "t")), "t");
});

test("no link survives, not even an http, https or mailto one: its text stays", () => {
  const ui = harness();
  for (const href of ["https://example.com/a?b=1&c=2", "HTTP://example.com", "mailto:a@example.com"]) {
    assert.equal(ui.sanitize(link(href, { onclick: "x()", target: "_top" })), "t", "kept as a link: " + href);
  }
  assert.ok(!ui.created.has("a"), "an <a> was created");
});

test("bold, italic, paragraphs, line breaks and lists survive, without attributes", () => {
  const ui = harness();
  assert.equal(ui.sanitize(
    h("P", { class: "c" }, h("B", {}, "b"), h("STRONG", {}, "s"), h("I", {}, "i"), h("EM", {}, "e"), h("BR", {})),
    h("UL", { onclick: "x()" }, h("LI", {}, "one"), h("LI", {}, h("I", {}, "two"))),
    h("OL", {}, h("LI", {}, "three"))),
  "<p><b>b</b><strong>s</strong><i>i</i><em>e</em><br></p><ul><li>one</li><li><i>two</i></li></ul><ol><li>three</li></ol>");
});

test("nested and mis-nested forbidden tags are all unwrapped, and text stays text", () => {
  const ui = harness();
  // <span><table><a href=javascript:x><i style=y>t</i></a></table><b><div><video onplay=z>&lt;img&gt;</div></b></span>
  const out = ui.sanitize(h("SPAN", {},
    h("TABLE", {}, h("A", { href: "javascript:x" }, h("I", { style: "y" }, "t"))),
    h("B", {}, h("DIV", {}, h("VIDEO", { onplay: "z" }, "<img src=x onerror=1>")))));
  assert.equal(out, "<i>t</i><b>&lt;img src=x onerror=1&gt;</b>");
  assert.deepEqual([...ui.created].sort(), ["b", "div", "i"], "only allow-listed elements are ever created");
});

test("a form that shadows its own tagName and childNodes does not break the walk", () => {
  const ui = harness();
  // <form><input name=tagName><input name=childNodes></form>after
  const clobbered = { nodeType: ELEMENT, tagName: {}, childNodes: {}, getAttribute: {} };
  assert.equal(ui.sanitize(clobbered, "after"), "after");
});
