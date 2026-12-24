package com.npdev.generator.emitters;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingScope;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.dsl.v1.settings.SettingTarget;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GuidePage (declared frame/shell definitions) always resolves to at least the three platform
 * built-ins (Default/Minimal/None) even when an app declares none, and an app-declared GuidePage
 * overrides the built-in of the same name. A concept's {@code ui.frame.mode} setting still maps
 * onto a built-in GuidePage name for back-compat, while an explicit {@code ui.guidePage} override
 * naming an unknown GuidePage fails generation instead of silently falling back.
 */
public class BusinessUiEmitterGuidePageManifestTest {

    private static Path writeModel(String json) throws IOException {
        Path modelPath = Files.createTempFile("npdev-guidepage-manifest-", ".json");
        Files.writeString(modelPath, json);
        return modelPath;
    }

    private static CompiledModel compile(String json) throws Exception {
        return new ModelCompiler().compile(new JsonModelParser().parse(writeModel(json)));
    }

    private static String emitAndReadManifest(CompiledModel model, SettingResolver settingResolver) throws Exception {
        Path out = Files.createTempDirectory("npdev-guidepage-manifest-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", settingResolver);
        return Files.readString(out.resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json"));
    }

    @Test
    void builtinGuidePagesAlwaysAppearWhenModelDeclaresNone() throws Exception {
        CompiledModel model = compile("""
                {
                  "namespace": "guidepage.manifest.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    { "name": "Order", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] }
                  ]
                }
                """);

        String manifest = emitAndReadManifest(model, new SettingResolver(SettingStore.empty()));
        assertTrue(manifest.contains("\"name\" : \"Default\""), manifest);
        assertTrue(manifest.contains("\"name\" : \"Minimal\""), manifest);
        assertTrue(manifest.contains("\"name\" : \"None\""), manifest);
        assertTrue(manifest.contains("\"defaultGuidePage\" : \"Default\""), manifest);
        assertTrue(manifest.contains("\"guidePage\" : \"Default\""), manifest);
    }

    @Test
    void builtinGuidePagesDoNotPinThemeSoAppSettingWins() throws Exception {
        CompiledModel model = compile("""
                {
                  "namespace": "guidepage.manifest.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    { "name": "Order", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] }
                  ]
                }
                """);

        SettingResolver resolver = new SettingResolver(SettingStore.builder()
                .layer(SettingScope.APP, SettingTarget.APP_SELECTOR,
                        java.util.Map.of("ui.theme.mode", "dark"), "test")
                .build());
        String manifest = emitAndReadManifest(model, resolver);

        assertTrue(!manifest.contains("\"mode\" : \"light\""), manifest);
        // The three built-in pages carry null mode/density; the app-wide theme block carries the setting.
        assertTrue(manifest.split("\"mode\" : null", -1).length - 1 >= 3, manifest);
        assertTrue(manifest.split("\"density\" : null", -1).length - 1 >= 3, manifest);
        assertTrue(manifest.contains("\"mode\" : \"dark\""), manifest);
    }

    @Test
    void declaredGuidePageOverridesBuiltinDefaultAndAppearsOnConcept() throws Exception {
        CompiledModel model = compile("""
                {
                  "namespace": "guidepage.manifest.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    { "name": "Order", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] }
                  ],
                  "experiences": [ { "name": "admin", "admin": { "pages": [
                    {
                      "name": "Default",
                      "default": true,
                      "theme": { "mode": "light", "accent": "#0b5fff" },
                      "regions": { "top": true, "left": { "enabled": true }, "right": { "enabled": true, "width": 280 } },
                      "gadgets": [ { "name": "recent", "type": "recent-items", "title": "Recentes" } ]
                    }
                  ] } } ]
                }
                """);

        String manifest = emitAndReadManifest(model, new SettingResolver(SettingStore.empty()));
        assertTrue(manifest.contains("\"accent\" : \"#0b5fff\""), manifest);
        assertTrue(manifest.contains("\"type\" : \"recent-items\""), manifest);
        assertTrue(manifest.contains("\"defaultGuidePage\" : \"Default\""), manifest);
    }

    @Test
    void aDeclaredPageKeepsTheSideMenuUnlessItTurnsItOff() throws Exception {
        CompiledModel model = compile("""
                {
                  "namespace": "guidepage.manifest.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    { "name": "Order", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] }
                  ],
                  "experiences": [ { "name": "admin", "admin": { "pages": [
                    { "name": "NoRegions", "default": true,
                      "gadgets": [ { "name": "recent", "type": "recent-items", "title": "Recent" } ] },
                    { "name": "RightOnly", "regions": { "right": { "enabled": true } } },
                    { "name": "NoMenu", "regions": { "left": { "enabled": false } } }
                  ] } } ]
                }
                """);

        String manifest = emitAndReadManifest(model, new SettingResolver(SettingStore.empty()));
        java.util.Map<String, Boolean> left = new java.util.HashMap<>();
        java.util.Map<String, Boolean> right = new java.util.HashMap<>();
        for (var page : new com.fasterxml.jackson.databind.ObjectMapper().readTree(manifest).get("guidePages")) {
            left.put(page.get("name").asText(), page.at("/regions/left/enabled").asBoolean());
            right.put(page.get("name").asText(), page.at("/regions/right/enabled").asBoolean());
        }
        assertTrue(left.get("NoRegions") && left.get("RightOnly") && !left.get("NoMenu"), left.toString());
        assertTrue(!right.get("NoRegions") && right.get("RightOnly") && !right.get("NoMenu"), right.toString());
    }

    @Test
    void pageFragmentGadgetUrlReachesTheManifest() throws Exception {
        CompiledModel model = compile("""
                {
                  "namespace": "guidepage.manifest.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    { "name": "Order", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] }
                  ],
                  "experiences": [ { "name": "admin", "admin": { "pages": [
                    {
                      "name": "Default",
                      "default": true,
                      "regions": { "right": { "enabled": true } },
                      "gadgets": [ { "name": "help", "type": "page-fragment", "title": "Help", "url": "/npdev-help/x.html" } ]
                    }
                  ] } } ]
                }
                """);

        String manifest = emitAndReadManifest(model, new SettingResolver(SettingStore.empty()));
        assertTrue(manifest.contains("\"url\" : \"/npdev-help/x.html\""), manifest);
    }

    @Test
    void gadgetBoundToParameterizedQueryCarriesItsParameters() throws Exception {
        CompiledModel model = compile("""
                {
                  "namespace": "guidepage.manifest.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    { "name": "Order", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "orderDate", "type": "date" },
                        { "name": "amount", "type": "decimal" } ] }
                  ],
                  "queries": [
                    { "name": "SalesByDay", "concept": "Order",
                      "parameters": [ { "name": "from", "type": "date", "required": true },
                                      { "name": "to", "type": "date", "required": true } ],
                      "where": "orderDate >= :from && orderDate <= :to",
                      "groupBy": [ { "field": "orderDate", "bucket": "day" } ],
                      "aggregates": [ { "name": "total", "fn": "sum", "field": "amount" } ] },
                    { "name": "AllOrders", "concept": "Order" }
                  ],
                  "experiences": [ { "name": "admin", "admin": { "pages": [
                    {
                      "name": "Default",
                      "default": true,
                      "regions": { "right": { "enabled": true } },
                      "gadgets": [
                        { "name": "daily", "type": "bar", "query": "SalesByDay", "x": "orderDate", "y": "total" },
                        { "name": "all", "type": "table", "query": "AllOrders" }
                      ]
                    }
                  ] } } ]
                }
                """);

        Path out = Files.createTempDirectory("npdev-guidepage-params-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        String manifest = Files.readString(out.resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json"));
        assertTrue(manifest.contains("\"parameters\" : [ {"), manifest);
        assertTrue(manifest.contains("\"name\" : \"from\""), manifest);
        assertTrue(manifest.contains("\"type\" : \"date\""), manifest);
        // the parameterless query's gadget carries an empty list
        assertTrue(manifest.contains("\"parameters\" : [ ]"), manifest);
        String shell = Files.readString(out.resolve("src/main/resources/static/shell.js"));
        assertTrue(shell.contains("npdev-shell-gadget-filters"));
    }

    @Test
    void donutGadgetReachesTheManifestAndShellRegistersItsRenderer() throws Exception {
        // VIEW-2: a share-of-total chart; one word for one chart, same name as the panel widget's donut.
        CompiledModel model = compile("""
                {
                  "namespace": "guidepage.donut.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    { "name": "Order", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "status", "type": "string" },
                        { "name": "amount", "type": "decimal" } ] }
                  ],
                  "queries": [
                    { "name": "OrdersByStatus", "concept": "Order",
                      "groupBy": [ "status" ],
                      "aggregates": [ { "name": "count", "fn": "count" } ] }
                  ],
                  "experiences": [ { "name": "admin", "admin": { "pages": [
                    { "name": "Default", "default": true, "regions": { "right": { "enabled": true } },
                      "gadgets": [
                        { "name": "share", "type": "donut", "title": "Orders by status",
                          "query": "OrdersByStatus", "x": "status", "y": "count" } ] }
                  ] } } ]
                }
                """);

        Path out = Files.createTempDirectory("npdev-guidepage-donut-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        String manifest = Files.readString(out.resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json"));
        assertTrue(manifest.contains("\"type\" : \"donut\""), manifest);
        String shell = Files.readString(out.resolve("src/main/resources/static/shell.js"));
        assertTrue(shell.contains("gadgetRenderers[\"donut\"]"), "shell.js must register the donut renderer");
        assertTrue(shell.contains("function renderDonutGadget("), "shell.js must define the donut renderer");
        assertTrue(shell.contains("data-chart"), "the donut draws an SVG ring");
    }

    @Test
    void frameModeMinimalMapsToBuiltinMinimalGuidePage() throws Exception {
        CompiledModel model = compile("""
                {
                  "namespace": "guidepage.manifest.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    { "name": "Order", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] }
                  ]
                }
                """);

        SettingResolver resolver = new SettingResolver(SettingStore.builder()
                .layer(SettingScope.CONCEPT, "concept:Order", java.util.Map.of("ui.frame.mode", "minimal"), "test")
                .build());
        String manifest = emitAndReadManifest(model, resolver);
        assertTrue(manifest.contains("\"frameMode\" : \"minimal\""), manifest);
        assertTrue(manifest.contains("\"guidePage\" : \"Minimal\""), manifest);
    }

    @Test
    void unknownExplicitGuidePageOverrideFailsGeneration() throws Exception {
        CompiledModel model = compile("""
                {
                  "namespace": "guidepage.manifest.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    { "name": "Order", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] }
                  ]
                }
                """);

        SettingResolver resolver = new SettingResolver(SettingStore.builder()
                .layer(SettingScope.CONCEPT, "concept:Order", java.util.Map.of("ui.guidePage", "NoSuchGuidePage"), "test")
                .build());
        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> {
                    try {
                        emitAndReadManifest(model, resolver);
                    } catch (Exception wrapped) {
                        throw (IllegalStateException) wrapped;
                    }
                });
        assertTrue(exception.getMessage().contains("guidePage not found"), exception.getMessage());
    }
}
