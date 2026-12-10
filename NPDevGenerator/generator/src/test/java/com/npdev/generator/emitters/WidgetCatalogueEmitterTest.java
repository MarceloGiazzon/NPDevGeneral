package com.npdev.generator.emitters;

import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.FieldWidgetDefaults;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.parser.ModelSourceResolver;
import com.npdev.dsl.v1.parser.ResolvedModelSource;
import com.npdev.dsl.v1.validation.SemanticValidator;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wave 2.2 + LOTE 3: proves {@link WidgetCatalogueEmitter} writes a page card for every widget the contract knows,
 * that the page wears the shared peripheral-page chrome (one stylesheet, the way back to the app, the page's own
 * texts in the catalogue), and that two emissions of the same model are byte-for-byte identical.
 */
class WidgetCatalogueEmitterTest {
    @TempDir
    Path temp;

    @Test
    void emitsACardPerWidgetInTheSharedPageChrome() throws Exception {
        Path generated = temp.resolve("generated");
        emitInto(generated);

        Path page = generated.resolve("src/main/resources/static/widget-catalog.html");
        assertTrue(Files.exists(page), "Expected widget-catalog.html to be written");
        assertTrue(Files.exists(generated.resolve("src/main/resources/static/widget-catalog.json")),
                "Expected widget-catalog.json to be written beside the page");
        String html = Files.readString(page);

        for (FieldWidgetDefaults.WidgetCatalogueEntry entry : FieldWidgetDefaults.catalogue()) {
            assertTrue(html.contains("data-widget=\"" + entry.name() + "\""),
                    "Expected a demo card for the widget \"" + entry.name() + "\":\n" + html);
        }
        assertTrue(html.contains("widget-catalog.json"), "Expected the link to the raw data:\n" + html);
        assertFalse(html.contains("{{"), "No Mustache tag may survive rendering:\n" + html);

        // LOTE 3: one stylesheet, the way back to the app, and the page's own texts (plus the shared back-link text)
        // carried inline in a script that has an attribute.
        assertTrue(html.contains("href=\"/np-page.css\""), "Expected the shared page stylesheet:\n" + html);
        assertTrue(html.contains("<a class=\"npp-back\" data-np-back href=\"/\""), "Expected the back-to-app link:\n" + html);
        assertTrue(html.contains("<body class=\"npp\""), "Expected the shared page body class:\n" + html);
        assertTrue(html.contains("<script data-np=\"i18n\">NPDevI18n.use("), "Expected the inline text catalogue:\n" + html);
        assertTrue(html.contains("\"widgetcatalog.page.heading\"") && html.contains("\"pages.chrome.backToApp\""),
                "Expected the page's own ids and the shared back-link id in the catalogue:\n" + html);
        assertTrue(html.contains("Catálogo de widgets") && html.contains("Voltar ao app"),
                "Expected the Portuguese catalogue to travel with the page:\n" + html);
        assertFalse(html.contains("\"controlpanel."), "The page must carry only its own fragment, not the whole catalogue");
    }

    @Test
    void widgetDescriptionsStayEnglishData() throws Exception {
        Path generated = temp.resolve("generated-descriptions");
        emitInto(generated);
        String json = Files.readString(generated.resolve("src/main/resources/static/widget-catalog.json"));
        List<FieldWidgetDefaults.WidgetCatalogueEntry> entries = FieldWidgetDefaults.catalogue();
        assertFalse(entries.isEmpty());
        // The raw data is the contract's own text; the page's catalogue never carries it (it is data, not page text).
        assertTrue(json.contains(entries.get(0).name()), "Expected the first widget in the raw data:\n" + json);
        String html = Files.readString(generated.resolve("src/main/resources/static/widget-catalog.html"));
        int catalogueStart = html.indexOf("<script data-np=\"i18n\">");
        int catalogueEnd = html.indexOf("</script>", catalogueStart);
        assertFalse(html.substring(catalogueStart, catalogueEnd).contains(entries.get(0).description()),
                "A widget description is data and must not be part of the text catalogue");
    }

    /**
     * LOTE 3 sweep (2026-12-09): axe found 16 demo controls with no accessible name (rule "label", critical). Every
     * native demo control is now created by one helper that names it from the catalogue, so a control added later
     * cannot forget; a raw createElement of a form control anywhere else in the page script fails here.
     */
    @Test
    void everyDemoControlIsCreatedByTheHelperThatNamesIt() throws Exception {
        Path generated = temp.resolve("generated-demo-names");
        emitInto(generated);
        String html = Files.readString(generated.resolve("src/main/resources/static/widget-catalog.html"));
        int helper = html.indexOf("function demoInput(");
        assertTrue(helper >= 0, "Expected the naming helper demoInput(...) in the page script:\n" + html);
        String helperBody = html.substring(helper, html.indexOf("\n  }", helper));
        assertTrue(helperBody.contains("aria-label") && helperBody.contains("widgetcatalog.demo.inputLabel"),
                "The helper must give every control an aria-label from the catalogue:\n" + helperBody);
        int scriptStart = html.indexOf("function demoOf(");
        assertTrue(scriptStart >= 0, "Expected the demo script:\n" + html);
        String script = html.substring(scriptStart);
        assertFalse(script.contains("createElement(\"input\")") || script.contains("createElement(\"textarea\")"),
                "A demo control must be created through demoInput(), never by a raw createElement (it would have no "
                        + "accessible name):\n" + script);
        int uses = script.split("= demoInput\\(", -1).length - 1;
        assertTrue(uses >= 7, "Expected every native demo control to go through demoInput(), found " + uses + " use(s)");
    }

    @Test
    void emissionIsByteForByteDeterministicAcrossTwoRuns() throws Exception {
        Path outA = temp.resolve("run-a");
        Path outB = temp.resolve("run-b");
        emitInto(outA);
        emitInto(outB);
        for (String file : List.of("widget-catalog.html", "widget-catalog.json")) {
            byte[] a = Files.readAllBytes(outA.resolve("src/main/resources/static/" + file));
            byte[] b = Files.readAllBytes(outB.resolve("src/main/resources/static/" + file));
            assertTrue(java.util.Arrays.equals(a, b),
                    file + " must be byte-for-byte identical across two emissions of the same compiled model "
                            + "(generator determinism is gate-checked, scripts/hygiene/check-deterministic-generation.ps1)");
        }
    }

    private void emitInto(Path generated) throws Exception {
        Path modelPath = temp.resolve("model.json");
        if (!Files.exists(modelPath)) {
            Files.writeString(modelPath, """
                    {
                      "namespace": "wave22.widget.catalogue.test",
                      "dslVersion": "3.0.0",
                      "version": "1.0",
                      "concepts": [
                        {
                          "name": "Widget",
                          "fields": [
                            { "name": "id", "type": "uuid", "id": true, "required": true },
                            { "name": "name", "type": "string", "required": true }
                          ]
                        }
                      ]
                    }
                    """);
        }
        ResolvedModelSource resolvedSource = new ModelSourceResolver().resolve(modelPath);
        ModelAst ast = new JsonModelParser().parse(resolvedSource);
        List<String> errors = new SemanticValidator().validate(ast);
        assertTrue(errors.isEmpty(), "Expected model to validate, got: " + errors);
        CompiledModel compiled = new ModelCompiler().compile(ast);
        new WidgetCatalogueEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(generated, new RegenerationPolicy())).emit(compiled);
    }
}
