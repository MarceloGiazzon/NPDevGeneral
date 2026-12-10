package com.npdev.generator.emitters;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * N2: the Home screen of the generated back office (views/home.js). The asset ships and loads before app.js, the landing
 * rule is "hash, then admin.defaultRoute, then Home, then the first concept", every text it draws is a catalogue id in
 * English and Portuguese (with accents), and the PURE buildHomeModel keeps a hidden concept's count (and name) off the page.
 */
public class BusinessUiHomeViewTest {

    private static final String STATIC = "src/main/resources/static/npdev-business-ui/";

    private static final String MODEL = """
            {
              "namespace": "home.demo", "dslVersion": "3.0.0", "version": "1.0",
              "concepts": [
                { "name": "Customer",
                  "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true },
                              { "name": "title", "type": "string", "required": true } ] },
                { "name": "Note",
                  "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true },
                              { "name": "body", "type": "string" } ] }
              ]
            }
            """;

    private static Path emit() throws Exception {
        Path modelPath = Files.createTempFile("npdev-home-", ".json");
        Files.writeString(modelPath, MODEL);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        Path out = Files.createTempDirectory("npdev-home-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        return out;
    }

    @Test
    void homeAssetIsEmittedLoadedBeforeAppJsAndBuiltByIt() throws Exception {
        Path out = emit();
        Path emitted = out.resolve(STATIC + "views/home.js");
        assertTrue(Files.exists(emitted), "views/home.js must be emitted");
        assertEquals(new TemplateEngine("npdev-templates/").raw("static-assets/business-ui/views/home.js"), Files.readString(emitted));
        String home = Files.readString(emitted);
        assertTrue(home.contains("registerModule(\"home\""));
        String index = Files.readString(out.resolve(STATIC + "index.html"));
        assertTrue(index.indexOf("./views/registry.js") < index.indexOf("./views/home.js"), "home.js registers into NPDevViews");
        assertTrue(index.indexOf("./views/home.js") < index.indexOf("./app.js"), "home.js must load before app.js builds it");
        String appJs = Files.readString(out.resolve(STATIC + "app.js"));
        assertTrue(appJs.contains("NPDevViews.module(\"home\""), "app.js must build the home module");
        String css = Files.readString(out.resolve(STATIC + "views/views.css"));
        assertTrue(css.contains("/* N2 home */") && css.contains("/* /N2 home */"), "the Home rules live in ONE marked section of views.css");
        assertTrue(css.contains(".np-home-body"));
    }

    @Test
    void landingRuleIsHashThenDefaultRouteThenHomeThenFirstConcept() throws Exception {
        String appJs = Files.readString(emit().resolve(STATIC + "app.js"));
        int hash = appJs.indexOf("const hashTarget = resolveHashTarget(window.location.hash);");
        // searched from the landing block: an earlier pinned-route helper also names defaultRoute
        int route = appJs.indexOf("resolveNavTarget(appShell.defaultRoute)", Math.max(hash, 0));
        int homeLanding = appJs.indexOf("} else if (homeEligible()) {");
        int firstConcept = appJs.indexOf("state.activeConcept = visibleConcepts()[0] || null;");
        assertTrue(hash > 0 && hash < route, "hash first");
        assertTrue(route < homeLanding, "an explicit admin.defaultRoute wins over Home");
        assertTrue(homeLanding < firstConcept, "Home wins over the first concept");
        assertTrue(appJs.contains("if (id === sectionId(HOME_SECTION)) return homeEligible() ? HOME_SECTION : null;"),
                "#concept-__home__ resolves only when Home is offered");
        assertTrue(appJs.contains("if (target === HOME_SECTION) { showHome(); return; }"));
        assertTrue(appJs.contains("return { groups: groups, home: homeEntry(groups) };"), "the sidebar learns about Home from the nav groups");
        assertTrue(appJs.contains("panel.countKnown = true;"), "Home draws a count only after a list really loaded");
    }

    @Test
    void shellListsHomeFirstAndExposesTheRecentItemsHomeReads() throws Exception {
        String shell = Files.readString(emit().resolve("src/main/resources/static/shell.js"));
        assertTrue(shell.contains("(state.deriveNativeGroups() || {}).home"), "renderSidebar reads the Home entry");
        assertTrue(shell.contains("addLeafLink(el.sidebar, \"#\" + homeNav.hash, homeNav.label, null);"));
        assertTrue(shell.indexOf("addLeafLink(el.sidebar, \"#\" + homeNav.hash") < shell.indexOf("renderSystemSection(el.sidebar,"),
                "Home is the first link of the menu");
        assertTrue(shell.contains("if (h === \"#concept-__home__\") return \"home\";"));
        assertTrue(shell.contains("recentItems: recentItems,"), "NPDevShell.recentItems feeds Home's Recent block");
    }

    @Test
    void homeDashboardDrawsTheDeclaredGadgetsThroughTheShellAndTheLogoLeadsHome() throws Exception {
        Path out = emit();
        String shell = Files.readString(out.resolve("src/main/resources/static/shell.js"));
        assertTrue(shell.contains("function renderGadgetsInto(target, gadgets, pageName) {"), "the cards can be drawn into any element");
        assertTrue(shell.contains("renderGadgetsInto: renderGadgetsInto,") && shell.contains("suppressRail: function (on) { railSuppressed = Boolean(on); },"));
        assertTrue(shell.contains("renderGadgetCards(el.rightbar, gadgets, pageName, null);"), "the rail is still painted by the same card builder");
        assertTrue(shell.contains("if (railSuppressed || !gadgets || !gadgets.length) {"), "every re-application of a guide page honours the switched-off rail");
        assertTrue(shell.contains("if (repaint) { repaint(); } else { renderGadgets(gadgets, pageName); }"), "a filter change repaints where the gadgets were drawn");
        assertTrue(shell.contains("var logo = document.createElement(\"a\");"), "the logo is an anchor");
        assertTrue(shell.contains("el.logo.setAttribute(\"href\", \"#\" + homeNav.hash);") && shell.contains("el.logo.removeAttribute(\"href\");"),
                "the logo links to Home only while Home is offered");
        String appJs = Files.readString(out.resolve(STATIC + "app.js"));
        assertTrue(appJs.contains("window.NPDevShell.suppressRail(concept === HOME_SECTION && homeHasDashboard());"),
                "the rail goes off only for Home with a dashboard, and comes back for every other section");
        assertTrue(appJs.contains("resetDashboard();\n    refreshHome();") || appJs.contains("resetDashboard();\r\n    refreshHome();"),
                "each visit to Home repaints fresh dashboard numbers");
        String css = Files.readString(out.resolve(STATIC + "views/views.css"));
        assertTrue(css.contains(".np-home-gadgets") && css.contains("a.npdev-shell-logo"));
    }

    private static final Pattern CALL = Pattern.compile("NPDevI18n\\.t\\(\\s*\"([A-Za-z0-9.]+)\"\\s*,\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern ENTRY = Pattern.compile("^\\s*\"([^\"]+)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"\\s*,?\\s*$", Pattern.MULTILINE);

    private static Map<String, String> catalogue(String fragment, String lang) throws IOException {
        Map<String, String> entries = new HashMap<>();
        try (InputStream in = BusinessUiHomeViewTest.class.getClassLoader().getResourceAsStream("npdev-i18n/" + fragment + "." + lang + ".json")) {
            assertTrue(in != null, "catalogue " + fragment + "." + lang);
            Matcher m = ENTRY.matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            while (m.find()) {
                entries.put(m.group(1), m.group(2));
            }
        }
        return entries;
    }

    @Test
    void everyTextHomeDrawsIsACatalogueIdInEnglishAndPortugueseWithAccents() throws Exception {
        String home = new TemplateEngine("npdev-templates/").raw("static-assets/business-ui/views/home.js");
        Map<String, String> en = new HashMap<>();
        Map<String, String> pt = new HashMap<>();
        for (String fragment : new String[] {"app", "views"}) {
            en.putAll(catalogue(fragment, "en"));
            pt.putAll(catalogue(fragment, "pt"));
        }
        Set<String> ids = new LinkedHashSet<>();
        Matcher m = CALL.matcher(home);
        while (m.find()) {
            ids.add(m.group(1));
            assertEquals(en.get(m.group(1)), m.group(2), "the English fallback of " + m.group(1) + " must equal the catalogue");
        }
        assertTrue(ids.contains("app.nav.home") && ids.contains("views.home.attentionTitle") && ids.contains("views.home.recentNone"), ids.toString());
        for (String id : ids) {
            assertTrue(en.containsKey(id) && pt.containsKey(id), id + " must exist in en and pt");
            if (id.startsWith("views.home.") || id.equals("app.nav.home")) {
                assertNotEquals(en.get(id), pt.get(id), id + " must be translated");
            }
        }
        assertEquals("Início", pt.get("app.nav.home"), "pt label of the sidebar entry");
        assertTrue(pt.get("views.home.attentionTitle").contains("atenção"), "pt carries its accents");
        assertTrue(pt.get("views.home.attentionLoadFailed").contains("Não"), "pt carries its accents");
    }

    private static boolean nodeOnPath() {
        try {
            Process p = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    void buildHomeModelKeepsHiddenConceptsOffThePageAndSurfacesWhatNeedsAttention() throws Exception {
        Assumptions.assumeTrue(nodeOnPath(), "node not on PATH");
        Path views = emit().resolve(STATIC + "views");
        Path script = Files.createTempFile("home-check-", ".js");
        Files.writeString(script, """
                const fs = require("fs"), vm = require("vm"), assert = require("assert");
                globalThis.window = globalThis;
                globalThis.NPDevI18n = { t: function (id, english) { return english; } };
                vm.runInThisContext(fs.readFileSync(process.argv[2] + "/registry.js", "utf8"));
                vm.runInThisContext(fs.readFileSync(process.argv[2] + "/home.js", "utf8"));
                const HOME = { conceptName: "__home__" };
                function host(state) {
                  return { HOME_SECTION: HOME, state: state || {}, sectionId: function (c) { return "concept-" + c.conceptName; },
                           deriveNativeGroups: function () { return { groups: [] }; }, fetchJson: function () {}, findConcept: function () {},
                           headers: function () { return {}; }, loadPanel: function () {}, panelSectionRef: function () {}, refreshHome: function () {} };
                }
                const home = NPDevViews.module("home", host());
                const build = home.buildHomeModel;
                function names(list) { return list.map(function (t) { return t.conceptName || t.key; }); }
                function mk(name, extra) { return Object.assign({ conceptName: name }, extra || {}); }
                function nav(name) { return { label: name, hash: "concept-" + name }; }
                function input(over) {
                  const concepts = ["Customer", "Order", "Invoice"].map(function (n) { return mk(n); });
                  const byHash = {}; concepts.forEach(function (c) { byHash["concept-" + c.conceptName] = c; });
                  return Object.assign({ title: "Home", groups: [{ label: "Data", items: concepts.map(function (c) { return nav(c.conceptName); }) }],
                    conceptByHash: byHash, permissions: null, panelStates: {}, tasks: null, recents: [], expanded: false }, over || {});
                }

                // (viii) zero access: no screens, nothing on the page
                const none = build(input({ groups: [] }));
                assert.deepStrictEqual([none.total, none.tiles.length, none.attention.length, none.recents.length, none.emptyAll, none.firstTile], [0, 0, 0, 0, false, null]);

                // (i) a concept the permissions refuse is not a tile, and its name never reaches the model
                const hiddenIn = input({ permissions: { concepts: { Order: { list: false }, Customer: { list: true } } } });
                const hidden = build(hiddenIn);
                assert.deepStrictEqual(names(hidden.tiles), ["Customer", "Invoice"]);
                assert.ok(JSON.stringify(hidden).indexOf("Order") < 0, "a hidden concept leaks nowhere in the model");
                // unknown permissions (null) never hide on a guess
                assert.strictEqual(build(input({ permissions: null })).total, 3);

                // (ii) an admin/platform concept is never a tile, even when the caller listed it
                const adminIn = input();
                adminIn.conceptByHash["concept-Customer"].admin = true;
                assert.deepStrictEqual(names(build(adminIn).tiles), ["Order", "Invoice"]);

                // (iii) a row-scoped concept is flagged, and the count comes only from a list that really loaded
                const scopedIn = input({ panelStates: { Customer: { countKnown: true, totalElements: 7 }, Order: { totalElements: 0 }, Invoice: { countKnown: true, totalElements: 4, columnFilters: { status: { operator: "eq", value: "Open" } } } } });
                scopedIn.conceptByHash["concept-Customer"].rowScoped = true;
                const scoped = build(scopedIn);
                const byName = {}; scoped.tiles.forEach(function (t) { byName[t.conceptName] = t; });
                assert.deepStrictEqual([byName.Customer.rowScoped, byName.Customer.state, byName.Customer.count], [true, "ready", 7]);
                assert.deepStrictEqual([byName.Order.state, byName.Order.count], ["loading", null]);
                assert.deepStrictEqual([byName.Invoice.state, byName.Invoice.count], ["unknown", null], "a filtered list is not the total");

                // (iv) a failed load is an attention line, never a number
                const failed = build(input({ panelStates: { Order: { loadError: "boom", countKnown: true, totalElements: 9 } } }));
                assert.deepStrictEqual(failed.attention.map(function (a) { return [a.kind, a.conceptName, a.name]; }), [["loadFailed", "Order", "Order"]]);
                assert.deepStrictEqual(failed.tiles.filter(function (t) { return t.conceptName === "Order"; }).map(function (t) { return [t.state, t.count]; }), [["failed", null]]);

                // (v) at most 8 tiles, "Show all N" for the rest
                const many = ["A","B","C","D","E","F","G","H","I","J","K"].map(function (n) { return mk(n); });
                const manyHash = {}; many.forEach(function (c) { manyHash["concept-" + c.conceptName] = c; });
                const manyIn = input({ groups: [{ label: "Data", items: many.map(function (c) { return nav(c.conceptName); }) }], conceptByHash: manyHash });
                const capped = build(manyIn);
                assert.deepStrictEqual([capped.tiles.length, capped.overflow, capped.total, capped.expanded], [8, 3, 11, false]);
                const open = build(Object.assign(manyIn, { expanded: true }));
                assert.deepStrictEqual([open.tiles.length, open.overflow, open.total, open.expanded], [11, 3, 11, true]);

                // (vi) recents: only screens this account can open, no duplicates, nothing without a screen
                const recentsIn = input({ permissions: { concepts: { Order: { list: false } } }, recents: [
                  { label: "Customer", href: "/npdev-business-ui/index.html#concept-Customer" },
                  { label: "Order", href: "/npdev-business-ui/index.html#concept-Order" },
                  { label: "Gone", href: "/npdev-business-ui/index.html#concept-Gone" },
                  { label: "My tasks", href: "/npdev-business-ui/collab/tasks.html" },
                  { label: "Customer again", href: "/npdev-business-ui/index.html#concept-Customer?where=a:eq:b" },
                  { label: "Invoice", href: "/npdev-business-ui/index.html#concept-Invoice" } ] });
                assert.deepStrictEqual(build(recentsIn).recents.map(function (r) { return r.label; }), ["Customer", "Invoice"]);

                // (vii) tasks and how many are overdue; nothing when none are waiting or none were loaded
                const withTasks = build(input({ tasks: { count: 3, overdue: 1 } })).attention;
                assert.deepStrictEqual(withTasks.map(function (a) { return [a.kind, a.count, a.overdue]; }), [["tasks", 3, 1]]);
                assert.strictEqual(build(input({ tasks: { count: 0, overdue: 0 } })).attention.length, 0);
                assert.strictEqual(build(input({ tasks: null })).attention.length, 0);

                // (viii) F9: unread notifications are an attention line after the tasks; nothing at 0 or when not loaded
                const withNotices = build(input({ tasks: { count: 2, overdue: 0 }, notifications: { unread: 4 } })).attention;
                assert.deepStrictEqual(withNotices.map(function (a) { return [a.kind, a.count]; }), [["tasks", 2], ["notifications", 4]]);
                assert.strictEqual(build(input({ notifications: { unread: 0 } })).attention.length, 0);
                assert.strictEqual(build(input({ notifications: null })).attention.length, 0);

                // (ix) F10: opened records are listed by their stored label, at most 5, and dropped when their concept is
                // unknown, an admin concept or no longer listable by this account
                const recIn = input({
                  recentRecords: [{ concept: "Order", id: "o1", label: "Order 1" }, { concept: "Ghost", id: "g1", label: "x" },
                    { concept: "Order", id: "o2", label: "Order 2" }],
                  conceptByName: { Order: mk("Order") }
                });
                assert.deepStrictEqual(build(recIn).recentRecords.map(function (r) { return [r.conceptName, r.id, r.label]; }),
                  [["Order", "o1", "Order 1"], ["Order", "o2", "Order 2"]]);
                const refused = Object.assign({}, recIn, { permissions: { concepts: { Order: { list: false } } } });
                assert.strictEqual(build(refused).recentRecords.length, 0);
                const adminOnly = Object.assign({}, recIn, { conceptByName: { Order: Object.assign(mk("Order"), { admin: true }) } });
                assert.strictEqual(build(adminOnly).recentRecords.length, 0);
                const manyRecs = input({ conceptByName: { Order: mk("Order") }, recentRecords: [1, 2, 3, 4, 5, 6, 7].map(function (n) {
                  return { concept: "Order", id: "o" + n, label: "O" + n }; }) });
                assert.strictEqual(build(manyRecs).recentRecords.length, 5);

                // an aggregate's Workbench entry counts its root concept and keeps its own href; a panel is a tile without a count
                const wb = input();
                wb.groups = [{ label: "Data", items: [{ label: "Orders", hash: "concept-__panel-OrderWorkbench__", href: "/npdev-workbench/OrderWorkbench.html" }, { label: "Dashboard", hash: "concept-__panel-Dash__" }] }];
                wb.conceptByHash["concept-__panel-OrderWorkbench__"] = mk("Order");
                wb.panelStates = { Order: { countKnown: true, totalElements: 12 } };
                wb.recents = [{ label: "Orders", href: "/npdev-workbench/OrderWorkbench.html" }];
                const wbModel = build(wb);
                assert.deepStrictEqual(wbModel.tiles.map(function (t) { return [t.kind, t.href, t.count]; }),
                  [["concept", "/npdev-workbench/OrderWorkbench.html", 12], ["panel", "#concept-__panel-Dash__", null]]);
                assert.deepStrictEqual(wbModel.recents.map(function (r) { return r.href; }), ["/npdev-workbench/OrderWorkbench.html"]);

                // an app with no rows anywhere says so (and names where to start); one still loading does not
                const empty = build(input({ panelStates: { Customer: { countKnown: true, totalElements: 0 }, Order: { countKnown: true, totalElements: 0 }, Invoice: { countKnown: true, totalElements: 0 } } }));
                assert.deepStrictEqual([empty.emptyAll, empty.firstTile.label], [true, "Customer"]);
                assert.strictEqual(build(input({ panelStates: { Customer: { countKnown: true, totalElements: 0 } } })).emptyAll, false);

                // homeEntry: offered only for a signed-in account with at least two screens
                const groups2 = [{ label: "Data", items: [nav("Customer"), nav("Order")] }];
                const state2 = { manifest: { concepts: [mk("Customer"), mk("Order")], panels: [] }, permissions: null, panels: {}, signIn: null };
                const h2 = NPDevViews.module("home", host(state2));
                assert.deepStrictEqual(h2.homeEntry(groups2), { label: "Home", hash: "concept-__home__" });
                assert.strictEqual(h2.homeEntry([{ label: "Data", items: [nav("Customer")] }]), null, "one screen is the landing itself");
                assert.strictEqual(h2.homeEntry([]), null, "zero access keeps the access message, no Home");
                state2.signIn = { reason: "missing" };
                assert.strictEqual(h2.homeEntry(groups2), null, "no Home before sign-in");

                // the dashboard: only the default guide page's number/chart/table gadgets count; no shell support, no dashboard
                const state3 = { manifest: { defaultGuidePage: "Dash", guidePages: [{ name: "Other", gadgets: [{ type: "kpi", name: "x" }] },
                  { name: "Dash", gadgets: [{ type: "recent-items", name: "r" }, { type: "context-info", name: "c" }] }] }, panels: {} };
                const h3 = NPDevViews.module("home", host(state3));
                window.NPDevShell = { renderGadgetsInto: function () {} };
                assert.strictEqual(h3.homeHasDashboard(), false, "recent items and context info are not dashboard gadgets");
                state3.manifest.guidePages[1].gadgets.push({ type: "donut", name: "d" });
                assert.strictEqual(h3.homeHasDashboard(), true);
                delete window.NPDevShell;
                assert.strictEqual(h3.homeHasDashboard(), false, "without the shell's renderGadgetsInto the rail stays on");
                console.log("ok");
                """, StandardCharsets.UTF_8);
        Process p = new ProcessBuilder("node", script.toString(), views.toString()).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), output);
        assertFalse(output.contains("AssertionError"), output);
    }
}
