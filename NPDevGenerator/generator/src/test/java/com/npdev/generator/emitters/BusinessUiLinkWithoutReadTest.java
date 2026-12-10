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
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F11 (frontend close-out 2026-12-09, REG-372 in the UI): a reference declared {@code linkWithoutRead} carries the flag
 * into the generated UI manifest -- and ONLY that reference, so every other manifest stays byte-identical -- and the form
 * replaces the list with a "paste the id" box only when the account is positively refused the target's list.
 */
class BusinessUiLinkWithoutReadTest {

    private static final String STATIC = "src/main/resources/static/npdev-business-ui/";

    private static final String MODEL = """
            {
              "namespace": "link.without.read.demo",
              "dslVersion": "3.0.0",
              "version": "1.0",
              "concepts": [
                {
                  "name": "Vault",
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "label", "type": "string", "required": true }
                  ]
                },
                {
                  "name": "Slip",
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "blindVaultId", "type": "reference",
                      "reference": { "target": "Vault", "displayField": "label", "linkWithoutRead": true } },
                    { "name": "seenVaultId", "type": "reference",
                      "reference": { "target": "Vault", "displayField": "label" } }
                  ]
                }
              ]
            }
            """;

    private static Path emitted;

    private static synchronized Path emit() throws Exception {
        if (emitted == null) {
            Path modelPath = Files.createTempFile("npdev-link-without-read-", ".json");
            Files.writeString(modelPath, MODEL);
            CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
            Path out = Files.createTempDirectory("npdev-link-without-read-out-");
            new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                    .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
            emitted = out;
        }
        return emitted;
    }

    private static JsonNode field(JsonNode manifest, String concept, String field) {
        for (JsonNode c : manifest.path("concepts")) {
            if (concept.equals(c.path("conceptName").asText())) {
                for (JsonNode f : c.path("fields")) {
                    if (field.equals(f.path("name").asText())) {
                        return f;
                    }
                }
            }
        }
        throw new AssertionError(concept + "." + field + " not in the manifest");
    }

    @Test
    void theFlagReachesTheManifestOnlyForTheReferenceThatDeclaresIt() throws Exception {
        JsonNode manifest = new ObjectMapper().readTree(
                Files.readString(emit().resolve(STATIC + "generated-ui-manifest.json")));
        assertTrue(field(manifest, "Slip", "blindVaultId").path("reference").path("linkWithoutRead").asBoolean(false));
        assertFalse(field(manifest, "Slip", "seenVaultId").path("reference").has("linkWithoutRead"),
                "a reference without the flag must not gain the key (byte-identical manifests)");
    }

    @Test
    void theFormSwapsTheListForAPasteTheIdBoxOnlyOnAPositiveRefusal() throws Exception {
        String js = Files.readString(emit().resolve(STATIC + "views/form-inputs.js")).replace("\r\n", "\n");
        int dispatch = js.indexOf("const linkMode = linksWithoutRead(field);");
        assertTrue(dispatch > 0 && dispatch < js.indexOf("if (field.widget === \"lookup\" && field.reference) {"),
                "the check runs before every reference widget");
        int start = js.indexOf("function linksWithoutRead(field) {");
        String rule = js.substring(start, js.indexOf("function withPasteIdOption(", start));
        assertTrue(rule.contains("!reference.linkWithoutRead || reference.multiple"), "single references with the flag only");
        assertTrue(rule.contains("return known && known.list === false ? \"refused\" : \"offer\";"),
                "a refused list is the id box; otherwise the picker stays and the box is offered (row-level read rules)");
        String offer = js.substring(js.indexOf("function withPasteIdOption("), js.indexOf("function createLinkByIdInput("));
        assertTrue(offer.contains("{ linkWithoutRead: false }"), "the inner control is the plain picker, not a recursion");
        assertTrue(offer.contains("wrapper.replaceChild(box, control);"), "the toggle swaps the picker for the box");
        String box = js.substring(js.indexOf("function createLinkByIdInput("));
        assertTrue(box.contains("input.name = field.name;"), "the pasted id is what the form submits");
        assertTrue(box.contains("\"aria-describedby\""), "the hint is announced with the box");
    }
}
