// Screenshot capture for `npdev pack workshop test --screens`: one pass per identity, driven by the app's own
// side navigation (so it names no concept: it shows what each role can reach, which is the point).
// Uses the Playwright that ships inside the ScrapForAI engine.
//   node pack_screens_shoot.cjs <scrapforai-root> <base-url> <out-dir> <users.json>
// users.json: [{"name": "...", "role": "...", "key": "..."}]   (the key goes to the page's storage, never to a file)
// Writes <out-dir>/*.png and <out-dir>/manifest.json; prints one summary line.
const path = require("path");
const fs = require("fs");
const [scrapRoot, base, outDir, usersFile] = process.argv.slice(2);
const { chromium } = require(path.join(scrapRoot, "node_modules", "playwright"));

const users = JSON.parse(fs.readFileSync(usersFile, "utf8"));
const KEYS = ["npdev.shell.token", "npdev.businessUi.apiKey"];
const MAX_SECTIONS = Number(process.env.NPDEV_SCREENS_MAX_SECTIONS || 12);   // per identity: a pack screen set, not a crawl
// optional: concept names (PascalCase, comma separated) to photograph instead of the first MAX_SECTIONS sections of the menu --
// a composed sample app has 100+ sections and its walkthrough names the few that matter
const ONLY = (process.env.NPDEV_SCREENS_ONLY || "").split(",").map((s) => s.trim()).filter(Boolean);
// optional: the pack under test. Its own sections are photographed before its dependencies' (the menu lists packs by name, so a
// pack that builds on others otherwise fills the MAX_SECTIONS with THEIR screens: rentals@1.2.0 showed none of its own three)
const OWN = process.env.NPDEV_SCREENS_OWN_PACK || "";
const isOwn = (link) => Boolean(OWN) && link.href.includes("#concept-" + OWN + "--");
const BENIGN = [/theme\.css/i, /\b401\b/, /\b403\b/, /Failed to load resource/i];

const VIEW = { width: 1400, height: 900 };

const slug = (s) => String(s).replace(/[^a-zA-Z0-9_-]+/g, "-").replace(/^-+|-+$/g, "").slice(0, 60);

(async () => {
  fs.mkdirSync(outDir, { recursive: true });
  const manifest = [];
  const browser = await chromium.launch({ headless: true });
  let n = 0;
  const shot = async (page, user, screen, extra) => {
    const file = String(n++).padStart(2, "0") + "-" + slug(user.name) + "-" + slug(screen) + ".png";
    // the app is as high as the window, so a full-page picture of a long list is its first 900 pixels over an empty area:
    // make the window as high as the page first (bounded), then put it back
    const wanted = await page.evaluate(() => document.documentElement.scrollHeight).catch(() => 0);
    const tall = wanted > VIEW.height;
    if (tall) { await page.setViewportSize({ ...VIEW, height: Math.min(wanted, 3000) }); await page.waitForTimeout(300); }
    await page.screenshot({ path: path.join(outDir, file), fullPage: true });
    if (tall) await page.setViewportSize(VIEW);
    manifest.push({ user: user.name, role: user.role, screen, file, ...extra });
  };

  for (const user of users) {
    const ctx = await browser.newContext({ viewport: VIEW });
    // a user with a bearer `token` (a real password login) is signed in the way a person is: token only, no API key;
    // otherwise the static probe key goes into both slots, as before
    await ctx.addInitScript((pairs) => { for (const [k, v] of pairs) localStorage.setItem(k, v); },
      user.token ? [["npdev.shell.token", user.token]] : KEYS.map((k) => [k, user.key]));
    const page = await ctx.newPage();
    const errors = [];
    page.on("console", (m) => {
      if (m.type() !== "error") return;
      const text = m.text().slice(0, 200);
      if (!BENIGN.some((re) => re.test(text))) errors.push(text);
    });
    await page.goto(base + "/npdev-business-ui/", { waitUntil: "networkidle", timeout: 30000 }).catch(() => {});
    await page.waitForSelector("#sideNav", { timeout: 15000 }).catch(() => {});
    await page.waitForTimeout(1200);
    await shot(page, user, "home", {});

    const links = (await page.$$eval('#sideNav a[href*="#concept-"]', (as) => as.map((a) => ({
      href: a.getAttribute("href"), label: (a.textContent || "").trim().slice(0, 60) })))
      .catch(() => [])).filter((link) => !link.href.endsWith("#concept-__home__"));   // the home page was photographed just above
    links.sort((a, b) => Number(isOwn(b)) - Number(isOwn(a)));   // stable: the menu's own order otherwise
    const seen = new Set();
    for (const link of links) {
      const hash = link.href.slice(link.href.indexOf("#"));
      if (ONLY.length && !ONLY.some((c) => hash.endsWith("--" + c))) continue;
      if (seen.has(hash) || seen.size >= MAX_SECTIONS) continue;
      seen.add(hash);
      await page.goto(base + "/npdev-business-ui/" + hash, { waitUntil: "networkidle", timeout: 20000 }).catch(() => {});
      const id = hash.slice(1);
      let visible = await page.waitForSelector("#" + id, { state: "visible", timeout: 8000 }).then(() => true).catch(() => false);
      await page.waitForTimeout(1200);
      // a big composed app can answer its first requests slowly; the UI then claims "You are offline" over an empty table although the
      // server is fine (event-and-tour-platform, 2026-11-30: 10 of 15 admin screens). Reload up to twice before photographing, and say so.
      const isOffline = () => page.evaluate(() => /You are offline/i.test(document.body.innerText)).catch(() => false);
      let retries = 0;
      while (retries < 2 && await isOffline()) {
        retries += 1;
        await page.waitForTimeout(3000);
        await page.reload({ waitUntil: "networkidle", timeout: 20000 }).catch(() => {});
        visible = await page.waitForSelector("#" + id, { state: "visible", timeout: 8000 }).then(() => true).catch(() => false);
        await page.waitForTimeout(1500);
      }
      const stillOffline = retries > 0 ? await isOffline() : false;
      let rows = null;
      // data rows have several cells; the "No X yet." empty state is one row with a single cell and is not a record
      if (visible) rows = await page.$$eval("#" + id + " table tbody tr", (t) => t.filter((tr) => tr.children.length > 1).length).catch(() => null);
      await shot(page, user, link.label || id, { section: id, panelVisible: visible, rows, ...(retries ? { offlineRetries: retries, stillOffline } : {}) });
    }
    manifest.push({ user: user.name, role: user.role, navLinks: links.length, consoleErrors: errors.slice(0, 10) });
    await ctx.close();
  }
  await browser.close();
  fs.writeFileSync(path.join(outDir, "manifest.json"), JSON.stringify(manifest, null, 2));
  console.log("shots:", manifest.filter((m) => m.file).length, "identities:", users.length);
})().catch((e) => { console.error(String(e && e.stack || e).slice(0, 600)); process.exit(1); });
