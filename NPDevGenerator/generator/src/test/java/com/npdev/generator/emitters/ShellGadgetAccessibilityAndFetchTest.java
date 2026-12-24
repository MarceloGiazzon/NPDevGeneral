package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-381 and REG-382, the shell's right-rail gadgets (also drawn in the Home dashboard).
 *
 * <p>REG-381: the donut gadget failed three axe rules, {@code list} (the legend's {@code <li>} items were given
 * {@code role="button"}, so the {@code <ul>} no longer held list items), {@code aria-allowed-role} (a button role on an
 * {@code <li>}) and {@code svg-img-alt} (the ring was {@code role="img"} with no name). The legend stays a plain
 * {@code ul > li}; the drill-down control is an inner element; the ring is named by a catalogue id (English and
 * Portuguese, REG-349).
 *
 * <p>REG-382: one landing on a concept page asked for each gadget's query about ten times (every business-UI render
 * repaints the rail, twice, and every paint fetched). A gadget's query result is now shared per URL (in flight and for a
 * short window afterwards), a burst of repaints is one paint, and a write drops the shared results. Source assertions,
 * like {@link DefaultThemeRefreshTest}, plus ONE behavioural run of the cache in node (skipped when node is absent);
 * the count of real requests is proved in a browser.
 */
class ShellGadgetAccessibilityAndFetchTest {

    private static final TemplateEngine TEMPLATES = new TemplateEngine("npdev-templates/");

    private static String raw(String template) {
        return TEMPLATES.raw(template).replace("\r\n", "\n");
    }

    /** The source of the top-level (two-space indented) function {@code name} in shell.js, up to the next top-level statement. */
    private static String fn(String js, String name) {
        int at = js.indexOf("\n  function " + name + "(");
        assertTrue(at >= 0, "shell.js has no function " + name + "()");
        int end = js.indexOf("\n  }\n", at);
        assertTrue(end > at, "function " + name + "() is not closed at two-space indent");
        return js.substring(at, end + 5);
    }

    private static JsonNode catalogue(String file) throws Exception {
        try (InputStream in = ShellGadgetAccessibilityAndFetchTest.class.getClassLoader().getResourceAsStream("npdev-i18n/" + file)) {
            assertNotNull(in, "missing catalogue " + file);
            return new ObjectMapper().readTree(in);
        }
    }

    // ------------------------------------------------------------------ REG-381

    @Test
    @DisplayName("REG-381: the donut legend is a plain ul > li; no li is made a button (list, aria-allowed-role)")
    void donutLegendItemsAreNotButtons() {
        String donut = fn(raw("shell.js.mustache"), "renderDonutGadget");
        assertTrue(donut.contains("document.createElement(\"ul\")"), "the legend must be a <ul>");
        Matcher li = Pattern.compile("var (\\w+) = document\\.createElement\\(\"li\"\\)").matcher(donut);
        assertTrue(li.find(), "the legend items must be <li> elements");
        String item = li.group(1);
        assertFalse(donut.contains("makeClickableElement(" + item + ","),
                "the <li> must not be made a button: `role=button` on an <li> drops its list-item role (axe `list`) and is not allowed there (`aria-allowed-role`)");
        assertFalse(donut.contains(item + ".setAttribute(\"role\""), "no role on the <li> itself");
        Matcher clickable = Pattern.compile("makeClickableElement\\((\\w+),").matcher(donut);
        assertTrue(clickable.find(), "a drill-down legend entry must stay a keyboard-operable control");
        String control = clickable.group(1);
        assertNotEquals(item, control, "the control is an element INSIDE the <li>");
        assertTrue(donut.contains(item + ".appendChild(" + control + ")"), "the control sits inside the <li>");
    }

    @Test
    @DisplayName("A drill-down KPI, row or legend entry is named by its visible text (label-content-name-mismatch)")
    void htmlDrillDownControlsKeepTheirVisibleTextAsName() {
        String clickable = fn(raw("shell.js.mustache"), "makeClickableElement");
        assertFalse(clickable.contains("setAttribute(\"aria-label\""),
                "aria-label would replace the visible text in the accessible name (WCAG 2.5.3)");
        assertTrue(clickable.contains("node.title = label"), "the 'View ...' text stays as the description");
    }

    @Test
    @DisplayName("REG-381: the donut ring (role=img) carries an accessible name from a catalogue id (svg-img-alt)")
    void donutRingHasAnAccessibleName() {
        String donut = fn(raw("shell.js.mustache"), "renderDonutGadget");
        assertTrue(donut.contains("role: \"img\""), "the ring is an image for assistive technology");
        assertTrue(donut.contains("shellString(\"shell.gadgets.donutName\""),
                "the ring's name is the catalogue id shell.gadgets.donutName (REG-349)");
        assertTrue(donut.contains("\"aria-label\""), "the ring must carry aria-label (svg-img-alt)");
        assertTrue(donut.contains("gadget.title"), "the name must say WHICH gadget the ring belongs to");
    }

    @Test
    @DisplayName("REG-381: shell.gadgets.donutName exists in English and Portuguese with the {title} variable")
    void donutNameIsInBothCatalogues() throws Exception {
        JsonNode en = catalogue("shell.en.json");
        JsonNode pt = catalogue("shell.pt.json");
        String key = "shell.gadgets.donutName";
        assertTrue(en.has(key) && pt.has(key), key + " must be in shell.en.json AND shell.pt.json");
        assertTrue(en.get(key).asText().contains("{title}") && pt.get(key).asText().contains("{title}"),
                "both texts carry the {title} variable (never concatenate translated pieces)");
        assertNotEquals(en.get(key).asText(), pt.get(key).asText(), "the Portuguese text is translated");
    }

    @Test
    @DisplayName("REG-381: the legend's inner control is laid out like the old item (a flex row), so the look is unchanged")
    void legendControlHasItsLayoutRule() {
        String css = TEMPLATES.raw("shell.css.mustache").replace("\r\n", "\n").replaceAll("(?s)/\\*.*?\\*/", "");
        Matcher rule = Pattern.compile("\\.npdev-shell-gadget-legend-link\\s*\\{([^}]*)\\}").matcher(css);
        assertTrue(rule.find(), "shell.css must style .npdev-shell-gadget-legend-link");
        assertTrue(rule.group(1).contains("display: inline-flex"), "the control lays swatch and text out in a row");
    }

    // ------------------------------------------------------------------ REG-382

    @Test
    @DisplayName("REG-382: a gadget's query goes through the shared per-URL cache, never straight to fetchJson")
    void gadgetQueriesAreSharedPerUrl() {
        String js = raw("shell.js.mustache");
        String query = fn(js, "fetchGadgetQuery");
        assertTrue(query.contains("cachedGadgetJson("), "fetchGadgetQuery must read through cachedGadgetJson()");
        assertFalse(query.contains("fetchJson("), "fetchGadgetQuery must not fetch directly: each repaint would send the request again");
        String cache = fn(js, "cachedGadgetJson");
        assertTrue(cache.contains("gadgetQueryCache[url]"), "the cache is keyed by the request URL (query + filter values)");
        assertTrue(cache.contains("delete gadgetQueryCache["), "a FAILED request must not be cached (the retry button must refetch)");
        assertTrue(js.contains("var GADGET_CACHE_MS ="), "a settled result is shared for a short, named window only");
    }

    @Test
    @DisplayName("REG-382: a burst of rail repaints is ONE paint (last call wins)")
    void railRepaintsAreCoalesced() {
        String js = raw("shell.js.mustache");
        String render = fn(js, "renderGadgets");
        assertTrue(render.contains("Promise.resolve().then("), "renderGadgets must defer the paint to a microtask so a synchronous burst collapses");
        assertFalse(render.contains("renderGadgetCards("), "renderGadgets must not paint directly; paintGadgets() does, once");
        assertTrue(fn(js, "paintGadgets").contains("renderGadgetCards("), "paintGadgets() draws the cards");
    }

    @Test
    @DisplayName("REG-382: a write (shell api, business UI), the Refresh button and a new Home visit drop the shared results, so data changes refetch")
    void writesAndHomeVisitsDropTheSharedResults() {
        String js = raw("shell.js.mustache");
        String api = fn(js, "apiRequest");
        assertTrue(api.contains("invalidateGadgetQueries()"), "NPDevShell.api writes must drop the shared gadget results");
        assertTrue(js.contains("invalidateGadgets: invalidateGadgetQueries"), "NPDevShell must expose invalidateGadgets()");
        String app = raw("business-ui-app.mustache");
        int fetchJson = app.indexOf("async function fetchJson(");
        assertTrue(fetchJson >= 0);
        String appFetch = app.substring(fetchJson, app.indexOf("\n  }\n", fetchJson));
        assertTrue(appFetch.contains("NPDevShell.invalidateGadgets()"), "the business UI's one request seam must drop them after a successful write");
        int refresh = app.indexOf("platformString(\"app.toolbar.refresh\"");
        assertTrue(refresh >= 0, "the toolbar has a Refresh button");
        assertTrue(app.substring(refresh, app.indexOf("loadPanel(concept);", refresh)).contains("NPDevShell.invalidateGadgets()"),
                "Refresh means ask the server again: its handler drops the shared gadget results before it reloads the panel");
        String home = raw("static-assets/business-ui/views/home.js");
        int reset = home.indexOf("function resetDashboard()");
        assertTrue(reset >= 0);
        assertTrue(home.substring(reset, home.indexOf("\n    }\n", reset)).contains("invalidateGadgets()"),
                "each Home visit shows fresh numbers (resetDashboard drops the shared results)");
    }

    @Test
    @DisplayName("REG-382: the cache, run for real: concurrent and repeated reads share ONE request; invalidate, expiry and failure refetch")
    void cacheBehaviourInNode() throws Exception {
        String js = raw("shell.js.mustache");
        int begin = js.indexOf("// gadget-query-cache:begin");
        int end = js.indexOf("// gadget-query-cache:end");
        assertTrue(begin >= 0 && end > begin, "shell.js must delimit the cache with gadget-query-cache:begin/end markers");
        String body = js.substring(begin, end);
        Path dir = Files.createTempDirectory("npdev-gadget-cache-");
        Path cacheJs = dir.resolve("cache.js");
        Files.writeString(cacheJs, body, StandardCharsets.UTF_8);
        Path harness = dir.resolve("harness.js");
        Files.writeString(harness, """
                const fs = require('fs'), vm = require('vm');
                const src = fs.readFileSync(process.argv[2], 'utf8');
                let calls = 0, fail = false, clock = 1000;
                const ctx = {
                  Promise, state: { token: 't' }, Date: { now: () => clock },
                  fetchJson: (url) => { calls++; return fail ? Promise.reject(new Error('boom')) : new Promise((r) => setTimeout(() => r({ url, n: calls }), 15)); }
                };
                vm.createContext(ctx);
                vm.runInContext(src + ';this.get = cachedGadgetJson; this.drop = invalidateGadgetQueries; this.ttl = GADGET_CACHE_MS;', ctx);
                (async () => {
                  const out = {};
                  await Promise.all([ctx.get('/q/A'), ctx.get('/q/A'), ctx.get('/q/A'), ctx.get('/q/B')]);
                  out.concurrent = calls;                                 // A once + B once = 2
                  await ctx.get('/q/A'); clock += 100;
                  await ctx.get('/q/A');
                  out.repeatWithinWindow = calls;                         // still 2
                  ctx.drop(); await ctx.get('/q/A');
                  out.afterInvalidate = calls;                            // 3
                  clock += ctx.ttl + 1; await ctx.get('/q/A');
                  out.afterExpiry = calls;                                // 4
                  ctx.drop(); fail = true;
                  let failed = 0;
                  for (let i = 0; i < 2; i++) { try { await ctx.get('/q/C'); } catch (e) { failed++; } }
                  out.failedNotCached = calls - 4;                        // 2 failed reads = 2 requests
                  out.failedCount = failed;
                  console.log(JSON.stringify(out));
                })();
                """, StandardCharsets.UTF_8);
        boolean node;
        try {
            Process p = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            node = p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            node = false;
        }
        Assumptions.assumeTrue(node, "node not on PATH");
        Process run = new ProcessBuilder("node", harness.toString(), cacheJs.toString()).redirectErrorStream(true).start();
        String output = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertTrue(run.waitFor(30, TimeUnit.SECONDS), output);
        assertEquals(0, run.exitValue(), output);
        JsonNode result = new ObjectMapper().readTree(output.substring(output.lastIndexOf('{')));
        assertEquals(2, result.get("concurrent").asInt(), "three concurrent reads of one URL + one of another = two requests: " + output);
        assertEquals(2, result.get("repeatWithinWindow").asInt(), "a repeat inside the window sends nothing: " + output);
        assertEquals(3, result.get("afterInvalidate").asInt(), "a write (invalidate) makes the next read refetch: " + output);
        assertEquals(4, result.get("afterExpiry").asInt(), "past the window the next read refetches: " + output);
        assertEquals(2, result.get("failedNotCached").asInt(), "a failed read is not cached, the retry asks again: " + output);
        assertEquals(2, result.get("failedCount").asInt(), output);
    }
}
