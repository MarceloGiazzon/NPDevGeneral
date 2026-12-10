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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UI close-out 2026-12-09, the shell's three small defects found by the beta review triage.
 *
 * <p>C1 (item 6): a dashboard gadget whose query has a REQUIRED parameter nobody supplied said "You're offline", a claim
 * about the network, because the read-failure state treated every error without an HTTP status as a dropped connection.
 * Now offline is said only for a network failure (the fetch rejected, or the browser reports it is offline); any other
 * failure is an error with an i18n'd heading and the real reason under it (the server's own message, or the shell's own
 * "Set {name} above"). The state is run for real in node, with the positive controls beside the defect.
 *
 * <p>C2 (items 1, 2): a hash change onto a link inside the shut "Administration" group highlighted the link but left the
 * group shut, so the active page was invisible; and the minimal-frame escape hatch ("Back to app") landed on the first
 * visible concept (identity--ExternalIdentity for a super user) instead of the app's own landing screen.
 */
class ShellReadFailureAndNavigationTest {

    private static final TemplateEngine TEMPLATES = new TemplateEngine("npdev-templates/");

    private static String raw(String template) {
        return TEMPLATES.raw(template).replace("\r\n", "\n");
    }

    /** The source of the top-level (two-space indented) function {@code name}, up to its closing brace. */
    private static String fn(String js, String name) {
        int at = js.indexOf("\n  function " + name + "(");
        assertTrue(at >= 0, "no function " + name + "()");
        int end = js.indexOf("\n  }\n", at);
        assertTrue(end > at, "function " + name + "() is not closed at two-space indent");
        return js.substring(at, end + 5);
    }

    private static String between(String js, String begin, String end) {
        int b = js.indexOf(begin);
        int e = js.indexOf(end);
        assertTrue(b >= 0 && e > b, "the template must delimit the block with " + begin + " ... " + end);
        return js.substring(b, e);
    }

    private static JsonNode catalogue(String file) throws Exception {
        try (InputStream in = ShellReadFailureAndNavigationTest.class.getClassLoader().getResourceAsStream("npdev-i18n/" + file)) {
            assertNotNull(in, "missing catalogue " + file);
            return new ObjectMapper().readTree(in);
        }
    }

    private static boolean nodeAvailable() {
        try {
            Process p = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** Runs {@code harness} in node over the extracted {@code body} and returns the JSON it prints last. */
    private static JsonNode runNode(String prefix, String body, String harness) throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        Path dir = Files.createTempDirectory("npdev-shell-" + prefix + "-");
        Path src = dir.resolve("src.js");
        Files.writeString(src, body, StandardCharsets.UTF_8);
        Path script = dir.resolve("harness.js");
        Files.writeString(script, harness, StandardCharsets.UTF_8);
        Process run = new ProcessBuilder("node", script.toString(), src.toString()).redirectErrorStream(true).start();
        String output = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertTrue(run.waitFor(30, TimeUnit.SECONDS), output);
        assertEquals(0, run.exitValue(), output);
        return new ObjectMapper().readTree(output.substring(output.lastIndexOf('\n') + 1));
    }

    // ------------------------------------------------------------------ C1: the read-failure state

    private static final String READ_FAILURE_HARNESS = """
            const fs = require('fs'), vm = require('vm');
            const src = fs.readFileSync(process.argv[2], 'utf8');
            function mk(tag) {
              return { tag, className: '', children: [], attrs: {}, textContent: '',
                setAttribute(k, v) { this.attrs[k] = v; }, appendChild(c) { this.children.push(c); return c; },
                addEventListener() {}, set innerHTML(v) { this.children = []; }, get innerHTML() { return ''; } };
            }
            const ids = [];
            const ctx = {
              document: { createElement: mk }, navigator: { onLine: true }, window: { location: { reload() {} } },
              localStorage: {}, state: { manifest: {} }, AUTH_CONFIG_KEY: 'k', readJsonStorage: () => null, redirectToLogin() {},
              shellString: (id, en, vars) => { ids.push(id); let t = en; Object.keys(vars || {}).forEach((k) => { t = t.split('{' + k + '}').join(String(vars[k])); }); return t; },
            };
            vm.createContext(ctx);
            vm.runInContext(src + ';this.render = renderReadFailure; this.refusal = gadgetRefusal;', ctx);
            const out = {};
            function run(label, error, o) {
              o = o || {};
              ids.length = 0;
              ctx.navigator.onLine = o.online !== false;
              const container = mk('div');
              ctx.render(container, { error, retry: o.retry === false ? undefined : function () {}, reason: o.reason });
              const box = container.children[0];
              out[label] = { kind: box.className.replace('npdev-shell-state npdev-shell-state-', ''), role: box.attrs.role,
                lines: box.children.map((c) => c.className.replace('npdev-shell-state-', '') + ': ' + c.textContent), ids: ids.slice() };
            }
            const withDetail = (message, props) => Object.assign(new Error(message), props);
            // the defect: the shell's own refusal of a gadget whose required parameter is not set (no HTTP status, never sent)
            run('missingParameter', withDetail('Set minStock above', { detail: 'Set minStock above' }));
            // the same refusal as the shell really builds it (gadgetRefusal), so dropping its .detail is caught by behaviour too
            run('missingParameterReal', ctx.refusal('Set minStock above'));
            // the same refusal, answered by the server as a 400 that carries its reason
            run('server400', withDetail('/api/queries/Q -> HTTP 400', { status: 400, detail: "Query parameter 'minStock' is required" }));
            run('server404', withDetail('/api/queries/Q -> HTTP 404', { status: 404, detail: 'Unknown query: Q' }));
            // positive controls: a failure that carries no reason of its own, and a real server fault
            run('server500', withDetail('/api/queries/Q -> HTTP 500', { status: 500 }));
            run('server500detail', withDetail('/api/queries/Q -> HTTP 500', { status: 500, detail: 'The database is down' }));
            // positive controls: real network failures still say offline
            run('fetchRejected', new TypeError('Failed to fetch'));
            run('businessUiNetworkError', new Error('Cannot reach the server'));   // the business UI's own offline error has no status
            run('statusZero', withDetail('x', { status: 0 }));
            run('browserOffline', withDetail('Set minStock above', { detail: 'Set minStock above' }), { online: false });
            // the other branches keep their meaning
            run('denied', withDetail('x', { status: 403, detail: 'Role Clerk may not run this query' }));
            run('deniedWithReason', withDetail('x', { status: 403, detail: 'server words' }), { reason: 'caller reason' });
            run('expired', withDetail('x', { status: 401 }));
            console.log(JSON.stringify(out));
            """;

    private static JsonNode readFailureCases() throws Exception {
        String js = raw("shell.js.mustache");
        String block = between(js, "// read-failure-states:begin", "// read-failure-states:end");
        return runNode("readfailure", block + fn(js, "gadgetRefusal"), READ_FAILURE_HARNESS);
    }

    private static void assertHasLine(JsonNode c, String line, String why) {
        boolean found = false;
        for (JsonNode l : c.get("lines")) {
            found |= l.asText().equals(line);
        }
        assertTrue(found, why + " -- expected the line [" + line + "] in " + c);
    }

    @Test
    @DisplayName("C1: a gadget whose required parameter is missing is an ERROR with its real reason, not \"You're offline\"")
    void aMissingParameterIsAnErrorNotOffline() throws Exception {
        JsonNode all = readFailureCases();
        JsonNode real = all.get("missingParameterReal");
        assertEquals("error", real.get("kind").asText(), "the refusal the shell really builds (gadgetRefusal) is an error, never offline: " + real);
        assertHasLine(real, "reason: Set minStock above", "and carries its reason");
        JsonNode c = all.get("missingParameter");
        assertEquals("error", c.get("kind").asText(), "a refusal of the request is an error state, never offline: " + c);
        assertEquals("alert", c.get("role").asText(), "an error is announced");
        assertHasLine(c, "message: This could not be loaded.", "the heading is its own catalogue id");
        assertHasLine(c, "reason: Set minStock above", "the shell's own reason is shown under the heading");
        assertHasLine(c, "action: Try again", "retry stays: setting the filter and trying again is the way out");
        assertTrue(c.get("ids").toString().contains("shell.state.readRejected"), "heading is i18n'd: " + c);
        assertFalse(c.get("ids").toString().contains("shell.state.offline"), "the network was never involved: " + c);
    }

    @Test
    @DisplayName("C1: the server's own message (a 400/404/500 body) is shown under the heading")
    void theServersRealMessageIsShown() throws Exception {
        JsonNode cases = readFailureCases();
        JsonNode bad = cases.get("server400");
        assertEquals("error", bad.get("kind").asText());
        assertHasLine(bad, "message: This could not be loaded.", "a 4xx is a refusal of this request");
        assertHasLine(bad, "reason: Query parameter 'minStock' is required", "the server's message, verbatim");
        assertHasLine(cases.get("server404"), "reason: Unknown query: Q", "a 404 says what was not found");
        JsonNode fault = cases.get("server500detail");
        assertHasLine(fault, "message: Could not load this. Try again in a moment.", "a 5xx is a fault, retrying is meaningful");
        assertHasLine(fault, "reason: The database is down", "the server's message, verbatim");
        // positive control: no message from the server, no invented one
        JsonNode silent = cases.get("server500");
        assertEquals("error", silent.get("kind").asText());
        assertEquals(2, silent.get("lines").size(), "heading + retry only, nothing made up: " + silent);
    }

    @Test
    @DisplayName("C1 positive controls: a real network failure (fetch rejected, no status, status 0, browser offline) still says offline")
    void realNetworkFailuresStillSayOffline() throws Exception {
        JsonNode cases = readFailureCases();
        for (String label : new String[] {"fetchRejected", "businessUiNetworkError", "statusZero", "browserOffline"}) {
            JsonNode c = cases.get(label);
            assertEquals("offline", c.get("kind").asText(), label + " is a network failure: " + c);
            assertEquals("status", c.get("role").asText(), label);
            assertHasLine(c, "message: You're offline. Reconnect to continue.", label);
            assertHasLine(c, "action: Try again", label);
        }
    }

    @Test
    @DisplayName("C1: 403 and 401 keep their meaning; a 403 shows the server's reason when the caller gave none")
    void deniedAndExpiredKeepTheirMeaning() throws Exception {
        JsonNode cases = readFailureCases();
        JsonNode denied = cases.get("denied");
        assertEquals("denied", denied.get("kind").asText());
        assertHasLine(denied, "reason: Role Clerk may not run this query", "the server's denial reason");
        assertEquals(2, denied.get("lines").size(), "no retry that would be refused again");
        assertHasLine(cases.get("deniedWithReason"), "reason: caller reason", "an explicit reason from the caller wins");
        JsonNode expired = cases.get("expired");
        assertEquals("error", expired.get("kind").asText());
        assertHasLine(expired, "action: Sign in", "a 401 offers sign-in");
    }

    @Test
    @DisplayName("C1: the shell's own gadget refusals carry their words as .detail; fetchJson keeps the server's message as .detail")
    void refusalsAndServerMessagesTravelAsDetail() {
        String js = raw("shell.js.mustache");
        String query = fn(js, "fetchGadgetQuery");
        int missing = query.indexOf("shell.gadgets.setParam");
        assertTrue(missing >= 0, "the missing-parameter refusal exists");
        assertTrue(query.contains("gadgetRefusal("), "both refusals (no query, missing parameter) are built by gadgetRefusal()");
        assertTrue(fn(js, "gadgetRefusal").contains(".detail ="), "a refusal carries its words as .detail: that is what keeps it out of the offline branch");
        String fetchJson = fn(js, "fetchJson");
        assertTrue(fetchJson.contains("failure.status = res.status;"), "the HTTP status stays");
        assertTrue(fetchJson.contains("failure.detail ="), "the server's own message is kept as .detail");
        assertTrue(fetchJson.contains("res.text()"), "the body is read, not dropped");
        String detail = fn(js, "serverDetail");
        assertTrue(detail.contains("JSON.parse(") && detail.contains(".message"), "only a JSON body's message is the server's own words");
        String failure = fn(js, "renderReadFailure");
        assertTrue(failure.contains("isNetworkFailure("), "offline is decided by isNetworkFailure(), not by a missing status alone");
        assertTrue(fn(js, "isNetworkFailure").contains("navigator.onLine === false"), "the browser saying it is offline counts as a network failure");
    }

    @Test
    @DisplayName("C1: the new heading is in English and Portuguese; a long server message wraps inside the card")
    void headingIsInBothCataloguesAndWraps() throws Exception {
        JsonNode en = catalogue("shell.en.json");
        JsonNode pt = catalogue("shell.pt.json");
        String key = "shell.state.readRejected";
        assertTrue(en.has(key) && pt.has(key), key + " must be in shell.en.json AND shell.pt.json (REG-349)");
        assertNotEquals(en.get(key).asText(), pt.get(key).asText(), "the Portuguese text is translated");
        String css = TEMPLATES.raw("shell.css.mustache").replace("\r\n", "\n");
        int rule = css.indexOf(".npdev-shell-state-reason {");
        assertTrue(rule >= 0, "shell.css styles the reason line");
        assertTrue(css.substring(rule, css.indexOf("}", rule)).contains("overflow-wrap: anywhere"),
                "a long unbroken server message must wrap inside the 260 px right rail instead of overflowing the card");
    }

    @Test
    @DisplayName("C1: the generated query endpoint answers a refusal WITH its reason (Spring hides it by default)")
    void theQueryEndpointReturnsItsReason() {
        String controller = TEMPLATES.render("business-ui-query-controller.mustache",
                java.util.Map.of("controllerPackage", "com.npdev.generated.controllers")).replaceAll("\\s+", "");
        assertTrue(controller.contains("@ExceptionHandler(ResponseStatusException.class)"),
                "the endpoint must turn its own refusals into a body: server.error.include-message=never drops a bare ResponseStatusException's reason");
        assertTrue(controller.contains("body.put(\"message\",refused.getReason()"), "the body carries the reason as \"message\", the shape the shell reads");
        assertTrue(controller.contains("ResponseEntity.status(refused.getStatusCode()).body(body)"), "and keeps the refusal's own HTTP status");
    }

    // ------------------------------------------------------------------ C2a: hash navigation opens the group

    private static final String NAV_HARNESS = """
            const fs = require('fs'), vm = require('vm');
            const src = fs.readFileSync(process.argv[2], 'utf8');
            function link(href) {
              const cls = new Set();
              const attrs = {};
              return { href, getAttribute: (n) => (n === 'href' ? href : (attrs[n] === undefined ? null : attrs[n])),
                setAttribute(n, v) { attrs[n] = v; }, removeAttribute(n) { delete attrs[n]; },
                classList: { toggle(c, on) { if (on) cls.add(c); else cls.delete(c); return on; }, contains: (c) => cls.has(c) },
                active: () => cls.has('active'), current: () => attrs['aria-current'] === 'page' };
            }
            function group(id, collapsed, hrefs) {
              const cl = new Set(collapsed ? ['collapsed'] : []);
              const header = { attrs: {}, setAttribute(k, v) { this.attrs[k] = v; } };
              const links = hrefs.map(link);
              const g = { id, links, header,
                classList: { contains: (c) => cl.has(c), remove: (c) => cl.delete(c), add: (c) => cl.add(c) },
                querySelector: (sel) => (sel === '.npdev-shell-nav-group-header' ? header : null),
                collapsed: () => cl.has('collapsed') };
              g.children = { parentNode: g, querySelector: (sel) => (sel === 'a.active' ? (links.find((l) => l.active()) || null) : null) };
              return g;
            }
            const home = link('#concept-__home__');
            const catalogue = group('native-Catalogue', false, ['#concept-Product', '#concept-Supplier']);
            const ops = group('native-Operations', true, ['#concept-Backorder']);
            const admin = group('npdev-administration', true, ['#concept-identity--ExternalIdentity', '#concept-identity--Role', '#concept-__store__']);
            const groups = [catalogue, ops, admin];
            const sidebar = { querySelectorAll(sel) {
              if (sel === 'a') return [home].concat(...groups.map((g) => g.links));
              if (sel === '.npdev-shell-nav-children') return groups.map((g) => g.children);
              return [];
            } };
            const win = { location: { hash: '' } };
            const ctx = { el: { sidebar }, window: win };
            vm.createContext(ctx);
            vm.runInContext(src + ';this.refresh = refreshActiveLinks;', ctx);
            const out = {};
            function go(label, hash) {
              win.location.hash = hash;
              ctx.refresh();
              out[label] = { adminShut: admin.collapsed(), adminExpanded: admin.header.attrs['aria-expanded'] || null,
                opsShut: ops.collapsed(), catalogueShut: catalogue.collapsed(),
                active: [home].concat(...groups.map((g) => g.links)).filter((l) => l.active()).map((l) => l.href),
                current: [home].concat(...groups.map((g) => g.links)).filter((l) => l.current()).map((l) => l.href) };
            }
            go('adminDeepLink', '#concept-identity--Role');
            go('backToOpenGroup', '#concept-Product');
            go('drillDownSuffix', '#concept-identity--ExternalIdentity?where=status:eq:ACTIVE');
            go('nothingMatches', '#concept-Nowhere');
            // a second world: the admin group is shut, the hash lands on an open group -- the shut group must stay shut
            admin.classList.add('collapsed'); admin.header.attrs['aria-expanded'] = 'false';
            go('openGroupOnly', '#concept-Supplier');
            console.log(JSON.stringify(out));
            """;

    private static JsonNode navCases() throws Exception {
        String js = raw("shell.js.mustache");
        String body = fn(js, "openIfActive") + fn(js, "refreshActiveLinks") + (js.contains("\n  function activeRouteOf(") ? fn(js, "activeRouteOf") : "");
        if (js.contains("\n  function openActiveGroups(")) {
            body += fn(js, "openActiveGroups");
        }
        return runNode("nav", body, NAV_HARNESS);
    }

    @Test
    @DisplayName("C2a: a hash change onto a link inside the shut Administration group opens that group (same as clicking)")
    void hashNavigationOpensTheGroupHoldingTheActiveLink() throws Exception {
        JsonNode cases = navCases();
        JsonNode c = cases.get("adminDeepLink");
        assertFalse(c.get("adminShut").asBoolean(), "the group holding the active link must be open, or the active page is invisible: " + c);
        assertFalse(cases.get("backToOpenGroup").get("adminShut").asBoolean(),
                "a group the person was taken into is not slammed shut again by the next hash change: " + cases.get("backToOpenGroup"));
        assertEquals("true", c.get("adminExpanded").asText(), "aria-expanded follows the open state");
        assertEquals("#concept-identity--Role", c.get("active").get(0).asText());
        assertEquals(1, c.get("active").size(), "exactly one link is active");
        assertEquals(c.get("active").toString(), c.get("current").toString(), "the highlight is also aria-current=page, on the same link only: " + c);
        assertTrue(c.get("opsShut").asBoolean(), "an unrelated shut group stays shut (positive control): " + c);
    }

    @Test
    @DisplayName("C2a positive controls: a link in an open group changes nothing else; no match opens nothing; a shut group is not opened by another group's link")
    void navigationOtherwiseUnchanged() throws Exception {
        JsonNode cases = navCases();
        JsonNode back = cases.get("backToOpenGroup");
        assertEquals("#concept-Product", back.get("active").get(0).asText());
        assertFalse(back.get("catalogueShut").asBoolean());
        JsonNode nothing = cases.get("nothingMatches");
        assertEquals(0, nothing.get("active").size(), "an unknown hash highlights nothing: " + nothing);
        assertEquals(0, nothing.get("current").size(), "and marks nothing aria-current (the old mark is removed): " + nothing);
        assertTrue(nothing.get("opsShut").asBoolean(), "and opens nothing: " + nothing);
        JsonNode only = cases.get("openGroupOnly");
        assertTrue(only.get("adminShut").asBoolean(), "a link in the open Catalogue group must not open the shut Administration group: " + only);
        assertEquals("#concept-Supplier", only.get("active").get(0).asText());
    }

    @Test
    @DisplayName("C2a: a drill-down hash (#concept-X?where=...) still highlights X and opens its group")
    void aDrillDownHashStillMatchesItsLink() throws Exception {
        JsonNode c = navCases().get("drillDownSuffix");
        assertEquals(1, c.get("active").size(), "the route id before the ? is the link: " + c);
        assertEquals("#concept-identity--ExternalIdentity", c.get("active").get(0).asText());
        assertFalse(c.get("adminShut").asBoolean(), "and its group is open: " + c);
    }

    @Test
    @DisplayName("C2a: the first paint agrees: addLeafLink marks the link active by the same route rule")
    void firstPaintUsesTheSameRouteRule() {
        String js = raw("shell.js.mustache");
        String leaf = fn(js, "addLeafLink");
        assertTrue(leaf.contains("activeRouteOf(window.location.hash) === href"), "addLeafLink must compare the route, not the raw hash (a ?where= suffix)");
        assertTrue(fn(js, "refreshActiveLinks").contains("activeRouteOf(window.location.hash)"), "refreshActiveLinks uses the same rule");
        assertTrue(leaf.contains("activeRouteOf(window.location.hash) === href) { a.className = \"active\"; a.setAttribute(\"aria-current\", \"page\"); }"),
                "the first paint of a hash link says the current page to assistive technology too (the path branch below does not cover it)");
        assertTrue(leaf.contains("linkPath === path) { a.className = \"active\"; a.setAttribute(\"aria-current\", \"page\"); }"),
                "and so does the path link");
        assertTrue(js.contains("if (state.hostMode) refreshActiveLinks();"), "the hashchange listener refreshes the nav");
    }

    @Test
    @DisplayName("C2a sweep: the group caret glyph is decorative (aria-hidden), so a group button's name is its label, not \"black down-pointing triangle ...\"")
    void navGroupCaretIsHiddenFromAssistiveTechnology() {
        String js = raw("shell.js.mustache");
        java.util.regex.Matcher builders = java.util.regex.Pattern.compile("caret\\.className = \"npdev-shell-nav-caret\";").matcher(js);
        int count = 0;
        while (builders.find()) {
            count++;
            String after = js.substring(builders.end(), Math.min(js.length(), builders.end() + 160));
            assertTrue(after.contains("caret.textContent = \"▼\";\n    caret.setAttribute(\"aria-hidden\", \"true\");"),
                    "every builder of a nav group header must hide its caret glyph right after setting it: " + after);
        }
        assertEquals(2, count, "two builders make group headers (collapsible section, workspace menu group); a third must be guarded too");
    }

    // ------------------------------------------------------------------ C2b: the escape hatch lands on the landing screen

    private static final String LANDING_HARNESS = """
            const fs = require('fs'), vm = require('vm');
            const src = fs.readFileSync(process.argv[2], 'utf8');
            const HOME = { conceptName: '__home__' };
            function landing(o) {
              const visible = o.visible;
              const ctx = {
                HOME_SECTION: HOME,
                state: { manifest: { appShell: o.pinned ? { defaultRoute: o.pinned } : null } },
                homeEligible: () => !!o.home,
                resolveNavTarget: (n) => visible.find((c) => c.conceptName === n) || null,
                visibleConcepts: () => visible,
              };
              vm.createContext(ctx);
              vm.runInContext(src + ';this.pick = landingTarget;', ctx);
              const t = ctx.pick();
              return t ? t.conceptName : null;
            }
            // the super-user console: identity concepts sort first in the manifest, Note is minimal-frame
            const su = [{ conceptName: 'identity--ExternalIdentity' }, { conceptName: 'identity--Role' }, { conceptName: 'Note', frameMode: 'minimal' }, { conceptName: 'Project' }];
            const out = {
              superUserWithHome: landing({ visible: su, home: true }),
              superUserNoHome: landing({ visible: su, home: false }),
              pinnedRoute: landing({ visible: su, home: true, pinned: 'Project' }),
              pinnedButChromeless: landing({ visible: su, home: true, pinned: 'Note' }),
              pinnedChromelessNoHome: landing({ visible: [{ conceptName: 'Note', frameMode: 'minimal' }, { conceptName: 'Log', frameMode: 'none' }, { conceptName: 'Project' }], home: false, pinned: 'Note' }),
              onlyChromeless: landing({ visible: [{ conceptName: 'Note', frameMode: 'minimal' }], home: false }),
              nothingVisible: landing({ visible: [], home: false }),
            };
            console.log(JSON.stringify(out));
            """;

    private static JsonNode landingCases() throws Exception {
        String app = raw("business-ui-app.mustache");
        return runNode("landing", fn(app, "landingTarget"), LANDING_HARNESS);
    }

    @Test
    @DisplayName("C2b: the escape hatch lands where the app lands: the pinned default route, else Home, else the first full-frame screen")
    void theLandingTargetFollowsTheBootRule() throws Exception {
        JsonNode c = landingCases();
        assertEquals("__home__", c.get("superUserWithHome").asText(), "a super user with a Home screen lands on Home, not on identity--ExternalIdentity: " + c);
        assertEquals("Project", c.get("pinnedRoute").asText(), "appShell.defaultRoute is the landing when the model pins one: " + c);
        assertEquals("identity--ExternalIdentity", c.get("superUserNoHome").asText(), "with no pin and no Home the boot lands on the first visible screen: " + c);
    }

    @Test
    @DisplayName("C2b positive controls: a chromeless pin is skipped (the hatch would lead to another hatch); with nothing else it falls back, never to nothing")
    void chromelessTargetsAreSkipped() throws Exception {
        JsonNode c = landingCases();
        assertEquals("__home__", c.get("pinnedButChromeless").asText(), "a pinned route that is itself minimal-frame is not a way back: " + c);
        assertEquals("Project", c.get("pinnedChromelessNoHome").asText(), "first FULL-FRAME screen when Home is not offered: " + c);
        assertEquals("Note", c.get("onlyChromeless").asText(), "if every screen is chromeless the first one is still better than nothing: " + c);
        assertTrue(c.get("nothingVisible").isNull(), "nothing visible, nothing to land on: " + c);
    }

    @Test
    @DisplayName("C2b: the escape hatch click uses landingTarget() and activateTarget(), not its own first-concept search")
    void theEscapeHatchUsesTheLandingTarget() {
        String app = raw("business-ui-app.mustache");
        int hatch = app.indexOf("escapeHatch.addEventListener(\"click\"");
        assertTrue(hatch >= 0, "the escape hatch exists");
        String handler = app.substring(hatch, app.indexOf("section.appendChild(escapeHatch)", hatch));
        assertTrue(handler.contains("landingTarget()"), "the hatch must ask landingTarget(): " + handler);
        assertTrue(handler.contains("activateTarget("), "Home and declared panels are reached through activateTarget, not showConcept: " + handler);
        assertFalse(handler.contains("visibleConcepts()"), "no private first-visible-concept search that disagrees with the boot rule: " + handler);
        String landing = fn(app, "landingTarget");
        assertTrue(landing.contains("appShell.defaultRoute") && landing.contains("homeEligible()") && landing.contains("HOME_SECTION"),
                "landingTarget follows the boot order: pinned route, Home, first screen");
    }
}
