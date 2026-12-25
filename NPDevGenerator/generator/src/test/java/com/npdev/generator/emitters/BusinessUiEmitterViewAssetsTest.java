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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UI-0 / UI-4: the plain (non-Mustache) view assets under
 * {@code static-assets/business-ui/views/} are emitted verbatim next to app.js, loaded before it,
 * and parse as JavaScript. History (UI-4) is a registered detail section.
 */
public class BusinessUiEmitterViewAssetsTest {

    private static final String STATIC = "src/main/resources/static/npdev-business-ui/";

    private static Path emit() throws Exception {
        Path modelPath = Files.createTempFile("npdev-view-assets-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "viewassets.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    {
                      "name": "Customer",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "displayName", "type": "string", "required": true },
                        { "name": "status", "type": "enum", "enumValues": ["Active", "Inactive"] }
                      ]
                    }
                  ]
                }
                """);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        Path out = Files.createTempDirectory("npdev-view-assets-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        return out;
    }

    private static boolean nodeOnPath() {
        try {
            Process process = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    private static int run(Path workDir, String... command) throws Exception {
        Process process = new ProcessBuilder(command).directory(workDir.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "node timed out");
        if (process.exitValue() != 0) {
            System.err.println(output);
        }
        return process.exitValue();
    }

    @Test
    void registryAssetIsEmittedVerbatimAndLoadedBeforeAppJs() throws Exception {
        Path out = emit();
        Path emitted = out.resolve(STATIC + "views/registry.js");
        assertTrue(Files.exists(emitted), "views/registry.js must be emitted");
        assertEquals(new TemplateEngine("npdev-templates/").raw("static-assets/business-ui/views/registry.js"),
                Files.readString(emitted));
        assertTrue(Files.exists(out.resolve(STATIC + "views/views.css")), "views/views.css must be emitted");

        String index = Files.readString(out.resolve(STATIC + "index.html"));
        assertTrue(index.contains("./views/registry.js"));
        assertTrue(index.indexOf("./views/registry.js") < index.indexOf("./app.js"),
                "registry.js must load before app.js");
        assertTrue(index.indexOf("/shell.js") < index.indexOf("./views/registry.js"));
        assertTrue(index.contains("./views/views.css"));
    }

    @Test
    void phoneHelpersAreTheExperienceClientsOwnFileLoadedBeforeTheFormInputs() throws Exception {
        Path out = emit();
        assertEquals(new TemplateEngine("npdev-templates/").raw("experience/mobile.js"),
                Files.readString(out.resolve(STATIC + "views/mobile.js")), "one source for both UIs");
        String index = Files.readString(out.resolve(STATIC + "index.html"));
        assertTrue(index.contains("./views/mobile.js"));
        assertTrue(index.indexOf("./views/mobile.js") < index.indexOf("./views/form-inputs.js"));
        assertTrue(Files.readString(out.resolve("src/main/resources/static/npdev-sw.js"))
                .contains("/npdev-business-ui/views/mobile.js"), "precached for offline use");
    }

    @Test
    void historySectionIsEmittedAndLoadedBeforeAppJs() throws Exception {
        Path out = emit();
        Path history = out.resolve(STATIC + "views/history.js");
        assertTrue(Files.exists(history), "views/history.js must be emitted");
        assertEquals(new TemplateEngine("npdev-templates/").raw("static-assets/business-ui/views/history.js"),
                Files.readString(history));
        String index = Files.readString(out.resolve(STATIC + "index.html"));
        assertTrue(index.indexOf("./views/registry.js") < index.indexOf("./views/history.js"),
                "history.js registers into NPDevViews, so registry.js must come first");
        assertTrue(index.indexOf("./views/history.js") < index.indexOf("./app.js"));
        assertTrue(Files.readString(out.resolve(STATIC + "views/views.css")).contains(".detail-history"));
    }

    @Test
    void historyParsesStructuredChangesAndFallsBackToFieldDiff() throws Exception {
        Assumptions.assumeTrue(nodeOnPath(), "node is not on PATH");
        Path out = emit();
        Path script = out.resolve("history-check.js");
        Files.writeString(script, """
                const vm = require("vm"); const fs = require("fs"); const assert = require("assert");
                globalThis.window = globalThis;
                vm.runInThisContext(fs.readFileSync(process.argv[2], "utf8"));
                vm.runInThisContext(fs.readFileSync(process.argv[3], "utf8"));
                const sections = NPDevViews.detailSections();
                assert.strictEqual(sections.length, 1);
                assert.strictEqual(sections[0].name, "history");
                const parse = sections[0].impl._parseChanges;
                const legacy = parse({ fieldDiff: "status: OPEN -> CLOSED; qty: 1 -> 2" });
                assert.strictEqual(legacy.length, 2);
                assert.deepStrictEqual(legacy[0], { field: "status", before: "OPEN", after: "CLOSED" });
                const structured = parse({
                  fieldDiff: "status: OPEN -> CLOSED; qty: 1 -> 2",
                  fieldChanges: JSON.stringify([{ field: "note", before: "a; b -> c", after: "d" }])
                });
                assert.deepStrictEqual(structured, [{ field: "note", before: "a; b -> c", after: "d" }]);
                assert.deepStrictEqual(parse(null), []);
                """);
        assertEquals(0, run(out, "node", script.toString(),
                out.resolve(STATIC + "views/registry.js").toString(),
                out.resolve(STATIC + "views/history.js").toString()));
    }

    @Test
    void searchPaletteIsEmittedLoadedBeforeAppJsAndInitialisedAfterShellMount() throws Exception {
        Path out = emit();
        Path search = out.resolve(STATIC + "views/search.js");
        assertTrue(Files.exists(search), "views/search.js must be emitted");
        String index = Files.readString(out.resolve(STATIC + "index.html"));
        assertTrue(index.indexOf("./views/registry.js") < index.indexOf("./views/search.js"));
        assertTrue(index.indexOf("./views/search.js") < index.indexOf("./app.js"));
        String appJs = Files.readString(out.resolve(STATIC + "app.js"));
        assertTrue(appJs.indexOf("NPDevShell.mount(") < appJs.indexOf("NPDevViews.globals()"),
                "globals must init after the shell mounted");
        assertTrue(Files.readString(out.resolve(STATIC + "views/views.css")).contains(".global-search-overlay"));
    }

    @Test
    void freeTextSearchRunsInTheStoreOverEveryRowAsTheCallersOwnQuery() throws Exception {
        String controller = Files.readString(emit().resolve(
                "src/main/java/com/npdev/generated/controllers/GeneratedConceptCrudController.java"));
        // The gateway resolves the search (DefaultConceptGatewayCallerSearchTest), over the filterable fields.
        assertTrue(controller.contains(".forCaller(filter, searchableFields(binding.metadata()))"), controller);
        assertTrue(controller.contains("filter(FieldMetadata::filterable)"), controller);
        // No fetch-a-capped-list-then-filter-in-the-JVM path is left.
        assertFalse(controller.contains("listCapped"), controller);
        assertFalse(controller.contains("filterRows"), controller);
    }

    @Test
    void searchHelperSkipsConceptsWithNoFilterableField() throws Exception {
        Assumptions.assumeTrue(nodeOnPath(), "node is not on PATH");
        Path out = emit();
        Path script = out.resolve("search-check.js");
        Files.writeString(script, """
                const vm = require("vm"); const fs = require("fs"); const assert = require("assert");
                globalThis.window = globalThis;
                vm.runInThisContext(fs.readFileSync(process.argv[2], "utf8"));
                vm.runInThisContext(fs.readFileSync(process.argv[3], "utf8"));
                const g = NPDevViews.globals();
                assert.strictEqual(g.length, 1);
                assert.strictEqual(g[0].name, "search");
                const sc = g[0].impl._searchableConcepts;
                assert.strictEqual(sc([{ fields: [{ filterable: false }] }, { fields: [{ filterable: true }] }]).length, 1);
                assert.strictEqual(sc(null).length, 0);
                """);
        assertEquals(0, run(out, "node", script.toString(),
                out.resolve(STATIC + "views/registry.js").toString(),
                out.resolve(STATIC + "views/search.js").toString()));
    }

    @Test
    void searchPaletteUsesTheOneServerEndpointWithTheFanOutAsFallback() throws Exception {
        Assumptions.assumeTrue(nodeOnPath(), "node is not on PATH");
        Path out = emit();
        String source = Files.readString(out.resolve(STATIC + "views/search.js"));
        assertTrue(source.contains("/api/search?"), "VIEW-1: the palette must call the one search endpoint");
        assertTrue(source.contains("error.status !== 404"), "an app without /api/search must fall back to the fan-out");
        assertTrue(source.contains("concept.endpointBase"), "the per-concept fan-out stays as the fallback");
        Path script = out.resolve("search-group-check.js");
        Files.writeString(script, """
                const vm = require("vm"); const fs = require("fs"); const assert = require("assert");
                globalThis.window = globalThis;
                vm.runInThisContext(fs.readFileSync(process.argv[2], "utf8"));
                vm.runInThisContext(fs.readFileSync(process.argv[3], "utf8"));
                const group = NPDevViews.globals()[0].impl._groupServerResults;
                const concepts = [{ conceptName: "Customer" }, { conceptName: "Invoice" }];
                const groups = group([
                  { concept: "Invoice", id: "i1", label: "INV-1", record: { id: "i1" } },
                  { concept: "Customer", id: "c1", label: "Acme", record: { id: "c1" } },
                  { concept: "Hidden", id: "h1", label: "x", record: { id: "h1" } },
                  { concept: "Invoice", id: "i2", label: "INV-2" }], concepts);
                assert.deepStrictEqual(groups.map(g => g.concept.conceptName), ["Invoice", "Customer"]);
                assert.deepStrictEqual(groups[0].labels, ["INV-1", "INV-2"]);
                assert.deepStrictEqual(groups[0].rows[1], { id: "i2" });
                assert.strictEqual(group(null, concepts).length, 0);
                """);
        assertEquals(0, run(out, "node", script.toString(),
                out.resolve(STATIC + "views/registry.js").toString(),
                out.resolve(STATIC + "views/search.js").toString()));
    }

    @Test
    void manifestListsTheTableViewForEveryConcept() throws Exception {
        String manifest = Files.readString(emit().resolve(STATIC + "generated-ui-manifest.json"));
        assertTrue(manifest.contains("\"views\" : [ \"table\" ]"), manifest);
    }

    @Test
    void appJsDispatchesToRegisteredViewsAndDetailSections() throws Exception {
        String appJs = Files.readString(emit().resolve(STATIC + "app.js"));
        assertTrue(appJs.contains("function viewContext(concept, panel)"));
        assertTrue(appJs.contains("NPDevViews.detailSections()"));
        assertTrue(appJs.contains("buildViewSwitcher(concept, section)"), "the switcher takes the panel so its first tab can name the layout on screen");
    }

    @Test
    void emittedScriptsParseAsJavaScript() throws Exception {
        Assumptions.assumeTrue(nodeOnPath(), "node is not on PATH");
        Path out = emit();
        Path views = out.resolve(STATIC + "views");
        try (var files = Files.list(views)) {
            for (Path js : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".js"))::iterator) {
                assertEquals(0, run(out, "node", "--check", js.toString()), "node --check failed for " + js);
            }
        }
        assertEquals(0, run(out, "node", "--check", out.resolve(STATIC + "app.js").toString()),
                "emitted app.js must parse");
    }

    @Test
    void registryRegistersViewsAndDetailSections() throws Exception {
        Assumptions.assumeTrue(nodeOnPath(), "node is not on PATH");
        Path out = emit();
        Path script = out.resolve("registry-check.js");
        Files.writeString(script, """
                const vm = require("vm"); const fs = require("fs"); const assert = require("assert");
                globalThis.window = globalThis;
                vm.runInThisContext(fs.readFileSync(process.argv[2], "utf8"));
                assert.deepStrictEqual(NPDevViews.names(), []);
                NPDevViews.register("board", { render: function () { return null; } });
                assert.deepStrictEqual(NPDevViews.names(), ["board"]);
                assert.ok(NPDevViews.get("board"));
                assert.throws(function () { NPDevViews.register("bad", {}); });
                NPDevViews.registerDetailSection("a", { render: function () { return null; } });
                NPDevViews.registerDetailSection("a", { render: function () { return null; } });
                assert.strictEqual(NPDevViews.detailSections().length, 1);
                """);
        assertEquals(0, run(out, "node", script.toString(), out.resolve(STATIC + "views/registry.js").toString()));
    }

    /** CARVE-1: view code moved verbatim out of app.js lives in modules that app.js builds through NPDevViews.module. */
    private static final String[][] CARVED_MODULES = {
            {"admin-panels.js", "adminPanels"},
            {"declared-panels.js", "declaredPanels"},
            {"csv-io.js", "csvIo"},
            {"data-imports.js", "dataImports"},
            {"form-inputs.js", "formInputs"},
            {"bulk-actions.js", "bulkActions"},
            {"cell-edit.js", "cellEdit"},
            {"home.js", "home"}
    };

    @Test
    void carvedModulesAreEmittedLoadedBeforeAppJsAndBuiltByAppJs() throws Exception {
        Path out = emit();
        String index = Files.readString(out.resolve(STATIC + "index.html"));
        String appJs = Files.readString(out.resolve(STATIC + "app.js"));
        for (String[] module : CARVED_MODULES) {
            Path emitted = out.resolve(STATIC + "views/" + module[0]);
            assertTrue(Files.exists(emitted), "views/" + module[0] + " must be emitted");
            assertEquals(new TemplateEngine("npdev-templates/").raw("static-assets/business-ui/views/" + module[0]),
                    Files.readString(emitted));
            assertTrue(Files.readString(emitted).contains("registerModule(\"" + module[1] + "\""), module[0]);
            assertTrue(index.indexOf("./views/registry.js") < index.indexOf("./views/" + module[0]),
                    module[0] + " registers into NPDevViews, so registry.js must come first");
            assertTrue(index.indexOf("./views/" + module[0]) < index.indexOf("./app.js"),
                    module[0] + " must load before app.js builds it");
            assertTrue(appJs.contains("NPDevViews.module(\"" + module[1] + "\""), "app.js must build " + module[1]);
        }
    }

    @Test
    void registryBuildsAModuleOnceFromItsFactoryAndRejectsAMissingOne() throws Exception {
        Assumptions.assumeTrue(nodeOnPath(), "node is not on PATH");
        Path out = emit();
        Path script = out.resolve("module-check.js");
        Files.writeString(script, """
                const vm = require("vm"); const fs = require("fs"); const assert = require("assert");
                globalThis.window = globalThis;
                vm.runInThisContext(fs.readFileSync(process.argv[2], "utf8"));
                NPDevViews.registerModule("demo", function (host) { return { twice: function (n) { return host.base(n) * 2; } }; });
                assert.strictEqual(NPDevViews.module("demo", { base: function (n) { return n + 1; } }).twice(2), 6);
                assert.throws(function () { NPDevViews.module("absent", {}); }, /not loaded/);
                assert.throws(function () { NPDevViews.registerModule("bad"); });
                """);
        assertEquals(0, run(out, "node", script.toString(), out.resolve(STATIC + "views/registry.js").toString()));
    }

    /**
     * DATA-IMPORT: the Imports button shows only when a recipe targets the concept. The UI's concept object names
     * itself `conceptName` (generated-ui-manifest.json), not `name`; matching on `name` hid the button in every app.
     */
    @Test
    void dataImportsMatchRecipesToTheManifestsConceptName() throws Exception {
        Assumptions.assumeTrue(nodeOnPath(), "node is not on PATH");
        Path out = emit();
        Path script = out.resolve("data-imports-check.js");
        Files.writeString(script, """
                const vm = require("vm"); const fs = require("fs"); const assert = require("assert");
                globalThis.window = globalThis;
                globalThis.NPDevI18n = { t: function (id, text) { return text; } };
                vm.runInThisContext(fs.readFileSync(process.argv[2], "utf8"));
                vm.runInThisContext(fs.readFileSync(process.argv[3], "utf8"));
                let loaded = 0;
                const catalog = { imports: [{ name: "Words", concept: "Word" }], runs: [], inbox: [] };
                const m = NPDevViews.module("dataImports", {
                  button: function () {}, headers: function () { return {}; }, notify: function () {}, openModal: function () {},
                  reloadAfterMutation: function () {}, onCatalogLoaded: function () { loaded++; },
                  fetchJson: function (url) { assert.strictEqual(url, "/api/imports"); return Promise.resolve(catalog); }
                });
                m.loadDataImportCatalog().then(function () {
                  assert.strictEqual(loaded, 1, "the toolbar is re-rendered once the catalog arrives");
                  assert.strictEqual(m.dataImportsFor({ conceptName: "Word", displayName: "Word" }).length, 1);
                  assert.strictEqual(m.dataImportsFor({ conceptName: "Price" }).length, 0);
                }).catch(function (e) { console.error(e); process.exit(1); });
                """);
        assertEquals(0, run(out, "node", script.toString(), out.resolve(STATIC + "views/registry.js").toString(),
                out.resolve(STATIC + "views/data-imports.js").toString()));
    }
}
