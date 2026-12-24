#!/usr/bin/env node
/**
 * Accessibility of the two published contributor pages (platform_graphs.html, pipeline_graph.html).
 *
 *     node scripts/quality/check-graph-pages-a11y.mjs [--pages <dir with the rendered pages>]
 *
 * Without --pages it renders them with scripts/docs/generate_platform_graphs.py into a temporary
 * directory. In both themes, at four widths, in every tab and in the states a reader reaches by
 * clicking or typing:
 *   - axe-core (the vendored build), WCAG 2.x A/AA and best-practice: no violation;
 *   - no sideways page scroll, no JavaScript error.
 * And what axe cannot see:
 *   - whatever shows a pointer cursor is reachable by keyboard;
 *   - every Tab stop is visible (nothing focusable inside a collapsed block);
 *   - Enter and Space on a focused control do what a click does.
 * A state matters: opening every tab and panel is what found violations a first-screen scan missed.
 *
 * Needs Playwright, which is NOT a dependency of this repo: $PLAYWRIGHT_MODULE, else the engine root
 * `npdev monitor engine --json` reports. Missing: SKIPPED on a developer machine, FAILED under CI.
 */
import { execFileSync } from "node:child_process";
import { existsSync, mkdirSync, readFileSync } from "node:fs";
import { tmpdir } from "node:os";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const REPO = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
const PYTHON = process.env.PYTHON ?? "python";

function resolvePlaywright() {
  const candidates = [];
  if (process.env.PLAYWRIGHT_MODULE) candidates.push(process.env.PLAYWRIGHT_MODULE);
  try {
    const engine = JSON.parse(execFileSync(PYTHON,
      [path.join(REPO, "NPDevCli", "npdev_cli.py"), "monitor", "engine", "--json"],
      { encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] }));
    if (engine.root) candidates.push(path.join(engine.root, "node_modules", "playwright", "index.mjs"));
  } catch { /* no engine is a normal state */ }
  return candidates.find((c) => existsSync(c)) ?? null;
}

const playwrightModule = resolvePlaywright();
if (!playwrightModule) {
  console.log(`${process.env.CI ? "FAILED" : "SKIPPED"} -- Playwright is not available ($PLAYWRIGHT_MODULE, engine root).`);
  process.exit(process.env.CI ? 1 : 0);
}
const { chromium } = await import(pathToFileURL(playwrightModule).href);
const AXE = readFileSync(path.join(REPO, "NPDevSamples", "scripts", "browser", "vendor", "axe-core", "axe.min.js"), "utf8");

const given = process.argv.indexOf("--pages");
const PAGES = given > -1 ? path.resolve(process.argv[given + 1]) : path.join(tmpdir(), "npdev-graph-pages-a11y");
if (given === -1) {
  mkdirSync(PAGES, { recursive: true });
  execFileSync(PYTHON, [path.join(REPO, "scripts", "docs", "generate_platform_graphs.py"), "--out", PAGES],
    { stdio: "inherit", env: { ...process.env, PYTHONDONTWRITEBYTECODE: "1" } });
}

const WIDTHS = [1280, 900, 600, 390];
const THEMES = ["dark", "light"];
const click = (selector) => (page) => page.locator(selector).first().dispatchEvent("click");
const type = (selector, text) => (page) => page.locator(selector).fill(text);

// Each tab's states are cumulative: a state is applied on top of the one before it.
const SITE = {
  "platform_graphs.html": [
    { tab: "gates", states: { start: null, "path typed": type("#path", "NPDevContract/schemas/model.schema.json"), "area picked": click("#areas button") } },
    { tab: "modules", states: { start: null, filtered: type("#portFilter", "postgres") } },
    { tab: "flows", states: { start: null, "state picked": click("#flowSvg g.node.terminal"), "arrow picked": click("#flowSvg path[data-i]:not(.edge)") } },
  ],
  "pipeline_graph.html": [
    { tab: null, states: { start: null, "all open": click("#expandAll"), filtered: type("#q", "emitter") } },
  ],
};

const findings = new Map(); // message -> set of "width theme" where it was seen
function report(message, where = "") {
  if (!findings.has(message)) findings.set(message, new Set());
  if (where) findings.get(message).add(where);
}

async function open(page, file, tab) {
  await page.goto(pathToFileURL(path.join(PAGES, file)).href);
  // a transition caught half way reads as a contrast failure; none of them is under test
  await page.addStyleTag({ content: "*{transition:none!important;animation:none!important}" });
  if (tab) await page.click(`nav button[data-tab="${tab}"]`);
}

async function scan(page, label, where) {
  if (!(await page.evaluate(() => Boolean(window.axe)))) await page.addScriptTag({ content: AXE });
  const violations = await page.evaluate(async () => (await window.axe.run(document, {
    runOnly: { type: "tag", values: ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "best-practice"] },
  })).violations.map((v) => ({ id: v.id, impact: v.impact, count: v.nodes.length, example: v.nodes[0].target.join(" ") })));
  for (const v of violations) report(`${label}: axe ${v.id} (${v.impact}), ${v.count} element(s), e.g. ${v.example.slice(0, 80)}`, where);
  // Linux fonts are wider than Windows ones: a page that only just fits here scrolls on CI. The narrow widths are
  // measured a second time with slightly spaced letters, so the margin is checked on every machine.
  for (const spacing of page.viewportSize().width <= 600 ? ["", "1px"] : [""]) {
    const culprit = await sideways(page, spacing);
    if (culprit) report(`${label}: the page scrolls sideways${spacing ? " with slightly wider text" : ""}, ${culprit}`, where);
  }
}

/** "" when the page fits; otherwise names the text that reaches furthest past the right edge. */
function sideways(page, spacing) {
  return page.evaluate((spacing) => {
    document.body.style.letterSpacing = spacing;
    const width = document.documentElement.clientWidth;
    let found = "";
    if (document.documentElement.scrollWidth - width > 1) {
      let right = width;
      found = "no text reaches past the edge";
      const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
      for (let node; (node = walker.nextNode()); ) {
        if (node.parentElement.closest("svg")) continue;
        const range = document.createRange();
        range.selectNodeContents(node);
        const end = range.getBoundingClientRect().right;
        if (end > right) {
          right = end;
          found = `at <${node.parentElement.tagName.toLowerCase()}> "${node.textContent.trim().slice(0, 50)}"`;
        }
      }
    }
    document.body.style.letterSpacing = "";
    return found;
  }, spacing);
}

async function mouseOnly(page, label) {
  const found = await page.evaluate(() => {
    const reachable = "a[href],button,input,select,textarea,summary,label,[tabindex]:not([tabindex='-1'])";
    const out = {};
    for (const el of document.querySelectorAll("body *")) {
      if (!el.getClientRects().length || getComputedStyle(el).cursor !== "pointer" || el.closest(reachable)) continue;
      if (el.parentElement && getComputedStyle(el.parentElement).cursor === "pointer") continue;
      const name = el.tagName.toLowerCase() + (el.getAttribute("class") ? "." + el.getAttribute("class").split(" ")[0] : "");
      out[name] = (out[name] ?? 0) + 1;
    }
    return out;
  });
  for (const [name, count] of Object.entries(found)) report(`${label}: ${count} <${name}> can be clicked but not reached by keyboard`);
}

async function tabWalk(page, label) {
  await page.evaluate(() => { document.activeElement?.blur(); window.__seen = new Set(); });
  for (let step = 0; step < 800; step += 1) {
    await page.keyboard.press("Tab");
    const stop = await page.evaluate(() => {
      const el = document.activeElement;
      if (!el || el === document.body) return null;
      if (window.__seen.has(el)) return { again: true };
      window.__seen.add(el);
      const box = el.getBoundingClientRect();
      let hidden = box.width === 0 && box.height === 0;
      for (let n = el; n; n = n.parentElement) {
        const s = getComputedStyle(n);
        if (s.visibility === "hidden" || s.opacity === "0") hidden = true;
        if (n !== el && n instanceof HTMLElement && s.overflow !== "visible" && n.clientHeight === 0) hidden = true;
      }
      return { hidden, name: el.tagName.toLowerCase() + "." + (el.getAttribute("class") ?? "") };
    });
    if (stop?.again) return;
    if (stop?.hidden) report(`${label}: Tab stops on an invisible ${stop.name}`);
  }
}

async function press(page, selector, key) {
  const target = page.locator(selector).first();
  if (!(await target.count())) return false;
  await target.evaluate((el) => el.focus());
  if (!(await target.evaluate((el) => document.activeElement === el))) return false;
  await page.keyboard.press(key);
  return true;
}

async function keyboardDoesWhatAClickDoes(page) {
  const expect = (ok, what) => { if (!ok) report(`keyboard: ${what}`); };
  const info = () => page.locator("#flowInfo").innerText();
  await open(page, "platform_graphs.html", "flows");
  for (const key of ["Enter", "Space"]) {
    await open(page, "platform_graphs.html", "flows");
    const idle = await info();
    expect(await press(page, "#flowSvg g.node.terminal", key) && (await info()) !== idle, `${key} on a flow state does nothing`);
  }
  expect(await press(page, "#flowSvg path[data-i]:not(.edge)", "Enter") && (await info()).includes("→"), "Enter on a flow arrow does nothing");
  await open(page, "platform_graphs.html", "gates");
  const header = page.locator('#checks th[data-k="label"]');
  expect(await press(page, '#checks th[data-k="label"] button', "Enter") && (await header.getAttribute("aria-sort")) === "ascending",
    "the check table cannot be sorted, or does not say how it is sorted (aria-sort)");

  await open(page, "pipeline_graph.html", null);
  const stage = page.locator(".stage").first();
  const head = ".stage .stage-head";
  const openNow = () => stage.evaluate((el) => el.classList.contains("open"));
  const announced = () => page.locator(head).first().getAttribute("aria-expanded");
  expect(await press(page, head, "Enter") && (await openNow()) && (await announced()) === "true", "Enter does not open a pipeline stage (or aria-expanded is wrong)");
  expect(await press(page, head, "Space") && !(await openNow()) && (await announced()) === "false", "Space does not close a pipeline stage (or aria-expanded is wrong)");
}

const browser = await chromium.launch();
let scans = 0;
for (const [file, tabs] of Object.entries(SITE)) {
  if (!existsSync(path.join(PAGES, file))) { report(`${file} was not rendered into ${PAGES}`); continue; }
  for (const width of WIDTHS) for (const theme of THEMES) {
    const context = await browser.newContext({ viewport: { width, height: 800 } });
    const page = await context.newPage();
    page.on("pageerror", (e) => report(`${file}: JavaScript error: ${e.message}`, `${width} ${theme}`));
    for (const { tab, states } of tabs) {
      await open(page, file, tab);
      await page.evaluate((t) => { document.documentElement.dataset.theme = t; }, theme);
      for (const [state, act] of Object.entries(states)) {
        const label = [file.replace(".html", ""), tab, state].filter(Boolean).join(" / ");
        if (act) await act(page);
        await scan(page, label, `${width} ${theme}`);
        scans += 1;
        if (width === WIDTHS[0] && theme === THEMES[0]) await mouseOnly(page, label);
      }
    }
    await context.close();
  }
}
const context = await browser.newContext({ viewport: { width: 1280, height: 800 } });
const page = await context.newPage();
for (const [file, tabs] of Object.entries(SITE)) {
  if (!existsSync(path.join(PAGES, file))) continue;
  for (const { tab } of tabs) {
    await open(page, file, tab);
    await tabWalk(page, [file.replace(".html", ""), tab].filter(Boolean).join(" / "));
  }
}
if (Object.keys(SITE).every((f) => existsSync(path.join(PAGES, f)))) await keyboardDoesWhatAClickDoes(page);
await browser.close();

if (!findings.size) {
  console.log(`check-graph-pages-a11y: OK (${scans} page states scanned, keyboard checked)`);
  process.exit(0);
}
for (const [message, where] of findings) {
  const seen = [...where];
  console.log(`FINDING: ${message}${seen.length ? `  [${seen.slice(0, 3).join(", ")}${seen.length > 3 ? `, +${seen.length - 3}` : ""}]` : ""}`);
}
console.log(`check-graph-pages-a11y: ${findings.size} problem(s); fix them in scripts/docs/generate_platform_graphs.py`);
process.exit(1);
