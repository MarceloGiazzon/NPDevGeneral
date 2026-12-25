package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Three panel defects found by using a panel with its own guide page: the panel's {@code guidePage} reached the manifest
 * and no client code applied it; a page's width (and accent, logo, mode, density) stayed on every later page; and the
 * action behind the row's Save button was also drawn in the panel header, where it posts an empty body and answers 422.
 * The client code is run for real in node, extracted from the templates that ship it.
 */
class BusinessUiPanelFrameAndRowActionTest {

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
    private static JsonNode runNode(String body, String harness) throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        Path dir = Files.createTempDirectory("npdev-panel-frame-");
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

    @Test
    @DisplayName("a declared panel's section carries its guidePage, which the screen switch applies")
    void thePanelSectionCarriesItsGuidePage() throws Exception {
        JsonNode out = runNode(fn(raw("business-ui-app.mustache"), "panelSectionRef"), """
                const fs = require('fs'), vm = require('vm');
                const ctx = {};
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8') + ';this.ref = panelSectionRef;', ctx);
                console.log(JSON.stringify(ctx.ref({ name: 'Desk', guidePage: 'ShippingDesk' })));
                """);
        assertEquals("ShippingDesk", out.path("guidePage").asText(), out.toString());
    }

    @Test
    @DisplayName("a page's width, accent, logo, mode and density do not stay on the next page")
    void aGuidePageLeavesNothingBehind() throws Exception {
        String js = raw("shell.js.mustache");
        int from = js.indexOf("\n  var pageSet = {};");
        String apply = from >= 0
                ? js.substring(from, js.indexOf("\n  }\n", js.indexOf("\n  function applyGuidePage(", from)) + 5)
                : fn(js, "applyGuidePage");
        String source = fn(js, "findGuidePage") + fn(js, "storedAppearance") + fn(js, "applyThemeMode")
                + fn(js, "applyDensity") + apply;
        JsonNode out = runNode(source, """
                const fs = require('fs'), vm = require('vm');
                const css = {};
                const style = { setProperty(k, v) { css[k] = v; }, removeProperty(k) { delete css[k]; },
                  getPropertyValue(k) { return css[k] || ''; } };
                const node = () => ({ dataset: {}, style, classList: { toggle() {} },
                  removeAttribute(n) { if (n === 'data-np-theme') delete this.dataset.npTheme; } });
                const logo = { innerHTML: 'My App', set textContent(v) { this.innerHTML = v; }, appendChild() {} };
                const ctx = {
                  document: { documentElement: node(), body: node(), title: 'My App' },
                  window: { localStorage: { getItem: () => null } }, localStorage: {}, el: { logo },
                  readJsonStorage: () => null, RIGHTBAR_COLLAPSED_KEY: 'k', renderGadgets() {},
                };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8') + ';this.apply = applyGuidePage;', ctx);
                const manifest = { defaultGuidePage: 'Default', theme: { mode: 'light', density: 'comfortable' }, guidePages: [
                  { name: 'Default', regions: { right: { enabled: true, width: 0 } }, theme: { mode: null, accent: '', density: null } },
                  { name: 'Desk', regions: { right: { enabled: true, width: 420 } },
                    theme: { mode: 'dark', accent: '#ff0000', density: 'compact', logoText: 'Desk' } } ] };
                const root = ctx.document.documentElement;
                const show = () => ({ width: css['--np-rightbar-w'] || '', accent: css['--np-accent'] || '',
                  mode: root.dataset.npTheme || '', density: root.dataset.npDensity || '', logo: logo.innerHTML });
                const out = {};
                ctx.apply(manifest, 'Desk'); out.desk = show();
                ctx.apply(manifest, 'Default'); out.after = show();
                // A theme the person chose had written the accent: leaving the page gives it back.
                css['--np-accent'] = '#123456';
                ctx.apply(manifest, 'Desk'); ctx.apply(manifest, 'Default'); out.chosen = show();
                // The chosen theme arrives while the page is already up, and the page is applied again.
                delete css['--np-accent'];
                ctx.apply(manifest, 'Desk'); css['--np-accent'] = '#00ff00'; ctx.apply(manifest, 'Desk');
                out.deskAgain = show();
                ctx.apply(manifest, 'Default'); out.late = show();
                console.log(JSON.stringify(out));
                """);
        JsonNode desk = out.get("desk");
        assertEquals("420px", desk.get("width").asText(), "positive control: the page applies its width: " + out);
        assertEquals("#ff0000", desk.get("accent").asText(), out.toString());
        JsonNode after = out.get("after");
        assertEquals("", after.get("width").asText(), "the width stays on the next page: " + out);
        assertEquals("", after.get("accent").asText(), out.toString());
        assertEquals("light", after.get("mode").asText(), out.toString());
        assertEquals("comfortable", after.get("density").asText(), out.toString());
        assertEquals("My App", after.get("logo").asText(), out.toString());
        assertEquals("#123456", out.get("chosen").get("accent").asText(), out.toString());
        assertEquals("#ff0000", out.get("deskAgain").get("accent").asText(), out.toString());
        assertEquals("#00ff00", out.get("late").get("accent").asText(), out.toString());
    }

    @Test
    @DisplayName("a guide page asked for before the shell has its manifest is painted when the manifest arrives")
    void anEarlyGuidePageRequestIsNotLost() throws Exception {
        String js = raw("shell.js.mustache");
        int at = js.indexOf("\n    applyGuidePage: function (name) {");
        assertTrue(at >= 0, "no public applyGuidePage");
        String member = js.substring(at, js.indexOf("\n    },", at));
        String source = fn(js, "applyData") + "\nvar api = {" + member + "\n    } };";
        JsonNode out = runNode(source, """
                const fs = require('fs'), vm = require('vm');
                const painted = [];
                const nothing = () => {};
                const ctx = {
                  state: { manifest: null }, window: { location: { pathname: '/x' } }, document: { title: 'x' },
                  applyStaticTranslations: nothing, maybeRedirectToLogin: () => false, resolveReady: nothing, currentUser: nothing,
                  applyChromeStrings: nothing, applyIdentity: nothing, applyCompanyName: nothing, renderSidebar: nothing,
                  loadCollabScript: nothing, applyAppTheme: nothing, isPublicPage: () => false, currentGuidePageName: () => '',
                  recordRecentItem: nothing, recorderOptedIn: () => false, maybeInitRecorderUi: nothing,
                  applyGuidePage: (manifest, name) => painted.push(name),
                };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8') + ';this.api = api; this.data = applyData;', ctx);
                const data = () => ctx.data({ roles: [] }, [], {}, 'token');
                data();
                ctx.state.manifest = null;
                ctx.api.applyGuidePage('Desk');
                data();
                console.log(JSON.stringify(painted));
                """);
        assertEquals("[\"\",\"Desk\"]", out.toString(), "without a request the page's own default, with one the requested page");
    }

    @Test
    @DisplayName("the row's Save action draws no header button; create, row actions and actions with inputs keep theirs")
    void theHeaderDrawsNoButtonForAnActionThatNeedsARecord() throws Exception {
        JsonNode panel = panelFromManifest();
        List<String> marked = new ArrayList<>();
        for (JsonNode action : panel.get("actions")) {
            if (action.path("needsRecord").asBoolean()) {
                marked.add(action.get("name").asText());
            }
        }
        // The manifest lists actions by name.
        assertEquals(List.of("dropLine", "plainSave", "saveLine"), marked.stream().sorted().toList(), panel.toString());

        JsonNode labels = runNode(raw("static-assets/business-ui/views/declared-panels.js"), """
                const fs = require('fs'), vm = require('vm');
                function mk(tag) {
                  return { tag, className: '', textContent: '', children: [], childNodes: [], dataset: {}, style: {},
                    appendChild(c) { this.children.push(c); this.childNodes.push(c); return c; },
                    addEventListener() {}, setAttribute() {} };
                }
                let factory;
                const ctx = { document: { createElement: mk }, window: {}, NPDevI18n: { t: (key, english) => english },
                  NPDevViews: { registerModule: (name, build) => { factory = build; } } };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8'), ctx);
                const labels = [];
                const views = factory({
                  button: (label) => { labels.push(label); return mk('button'); },
                  state: { declaredPanels: {}, manifest: { concepts: [] } }, evaluateWhen: () => true,
                  panelContextValues: () => ({}), panelSectionRef: (p) => p, sectionId: () => 'concept-panel' });
                views.renderDeclaredPanel(%s);
                console.log(JSON.stringify(labels));
                """.formatted(panel.toString()));
        assertEquals("[\"Refresh\",\"New line\",\"Rename\"]", labels.toString());
    }

    private static JsonNode panelFromManifest() throws Exception {
        Path modelPath = Files.createTempFile("npdev-panel-row-action-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "panel.row.action.demo", "dslVersion": "3.0.0", "version": "1.0",
                  "concepts": [
                    { "name": "Line", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "name", "type": "string", "required": true },
                        { "name": "quantity", "type": "integer" } ] }
                  ],
                  "screens": [
                    { "name": "LineDesk", "kind": "custom", "panel": {
                        "route": "line-desk", "title": "Line desk",
                        "dataSources": [ { "name": "lines", "concept": "Line" } ],
                        "fieldBindings": [ { "field": "quantity", "source": "lines.quantity", "editable": true } ],
                        "actions": [
                          { "name": "saveLine", "label": "Save line", "binding": "conceptMutation", "concept": "Line", "operation": "update" },
                          { "name": "dropLine", "label": "Drop line", "binding": "conceptMutation", "concept": "Line", "operation": "delete" },
                          { "name": "plainSave", "label": "Plain save", "binding": "conceptMutation", "concept": "Line" },
                          { "name": "newLine", "label": "New line", "binding": "conceptMutation", "concept": "Line", "operation": "create" },
                          { "name": "cancelLine", "label": "Cancel line", "binding": "conceptMutation", "concept": "Line",
                            "operation": "update", "scope": "row", "dataSource": "lines" },
                          { "name": "rename", "label": "Rename", "binding": "conceptMutation", "concept": "Line",
                            "operation": "update", "inputFields": [ "id", "name" ] }
                        ] } }
                  ]
                }
                """);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        Path out = Files.createTempDirectory("npdev-panel-row-action-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        JsonNode manifest = new ObjectMapper().readTree(Files.readString(
                out.resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json")));
        for (JsonNode panel : manifest.get("panels")) {
            if ("LineDesk".equals(panel.get("name").asText())) {
                return panel;
            }
        }
        throw new AssertionError("LineDesk is not in the manifest: " + manifest.get("panels"));
    }
}
