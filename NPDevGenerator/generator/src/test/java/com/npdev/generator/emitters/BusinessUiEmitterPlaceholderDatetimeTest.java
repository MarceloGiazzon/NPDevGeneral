package com.npdev.generator.emitters;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Owner decisions 2026-12-09 (grid close-out): (1) {@code ui.placeholder} is the hint inside an empty text-like input, shown
 * as the model wrote it; (2) the edit form's datetime-local control shows a stored datetime (an instant ending in "Z", which
 * the control refuses) as local wall-clock text and saves it back as the same instant -- an untouched control saves the
 * stored text itself.
 */
class BusinessUiEmitterPlaceholderDatetimeTest {

    private static Path emit() throws Exception {
        Path modelPath = Files.createTempFile("npdev-placeholder-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "placeholder.demo", "dslVersion": "3.0.0", "version": "1.0",
                  "concepts": [
                    { "name": "Visit", "fields": [
                      { "name": "id", "type": "uuid", "id": true, "required": true },
                      { "name": "title", "type": "string", "ui": { "label": "Title", "placeholder": "e.g. Annual check-up" } },
                      { "name": "notes", "type": "string", "ui": { "label": "Notes", "widget": "textarea", "placeholder": "Anything the nurse should know" } },
                      { "name": "startsAt", "type": "datetime", "ui": { "label": "Starts at" } },
                      { "name": "plain", "type": "string" } ] }
                  ]
                }
                """);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        Path out = Files.createTempDirectory("npdev-placeholder-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        return out;
    }

    private static Path find(Path root, String fileName) throws Exception {
        try (var walk = Files.walk(root)) {
            return walk.filter(path -> path.getFileName().toString().equals(fileName)).findFirst().orElseThrow();
        }
    }

    @Test
    @DisplayName("the manifest carries ui.placeholder exactly as written, and nothing for a field that has none")
    void theManifestCarriesThePlaceholder() throws Exception {
        JsonNode manifest = new ObjectMapper().readTree(find(emit(), "generated-ui-manifest.json").toFile());
        Map<String, JsonNode> fields = new HashMap<>();
        for (JsonNode concept : manifest.get("concepts")) {
            if ("Visit".equals(concept.get("conceptName").asText())) {
                for (JsonNode field : concept.get("fields")) {
                    fields.put(field.get("name").asText(), field);
                }
            }
        }
        assertEquals("e.g. Annual check-up", fields.get("title").path("placeholder").asText());
        assertEquals("Anything the nurse should know", fields.get("notes").path("placeholder").asText());
        assertFalse(fields.get("plain").has("placeholder"), "a field with no placeholder adds no key");
        assertFalse(fields.get("id").has("placeholder"));
    }

    @Test
    @DisplayName("createInput applies field.placeholder to the text-like controls only, as text (never markup)")
    void theInputAppliesThePlaceholder() throws Exception {
        String js = Files.readString(find(emit(), "form-inputs.js")).replace("\r\n", "\n");
        int at = js.indexOf("function applyFieldPlaceholder(control, field)");
        assertTrue(at > 0, "expected the placeholder helper");
        String fn = js.substring(at, js.indexOf("}\n", js.indexOf("control.placeholder = hint;", at)) + 2);
        assertTrue(fn.contains("typeof field.placeholder === \"string\" ? field.placeholder.trim() : \"\"")
                && fn.contains("PLACEHOLDER_TYPES.indexOf(control.type) !== -1") && fn.contains("control.placeholder = hint;"), fn);
        assertFalse(fn.contains("innerHTML"));
        assertTrue(js.contains("const PLACEHOLDER_TYPES = [\"text\", \"email\", \"tel\", \"url\", \"password\", \"number\", \"textarea\"];"));
        assertFalse(js.contains("PLACEHOLDER_TYPES = [\"text\", \"email\", \"tel\", \"url\", \"password\", \"number\", \"textarea\", \"datetime-local\""),
                "a datetime-local control draws no placeholder");
        assertTrue(js.contains("applyFieldPlaceholder(textarea, field);"), "the textarea gets its placeholder");
        assertTrue(js.contains("applyFieldPlaceholder(input, field);"), "the generic input gets its placeholder");
        String css = Files.readString(find(emit(), "style.css")).replace("\r\n", "\n");
        assertTrue(css.contains("input::placeholder,\ntextarea::placeholder {\n  color: var(--np-text-muted);\n  opacity: 1;\n}"),
                "the placeholder takes the muted theme colour (the browser's own grey is not tied to the theme)");
    }

    @Test
    @DisplayName("a stored datetime is shown as local wall-clock text (the control refuses a trailing Z) and saved back as the same instant")
    void aStoredDatetimeRoundTrips() throws Exception {
        Path out = emit();
        String js = Files.readString(find(out, "form-inputs.js")).replace("\r\n", "\n");
        int at = js.indexOf("function datetimeLocalValue(value)");
        assertTrue(at > 0, "expected the datetime formatter");
        String show = js.substring(at, js.indexOf("function datetimeLocalToInstant(control)", at));
        assertTrue(show.contains("/^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}(:\\d{2}(\\.\\d+)?)?$/.test(raw)") && show.contains("new Date(raw)"), show);
        assertTrue(show.contains("when.getFullYear()") && show.contains("when.getHours()") && show.contains("when.getMonth() + 1"),
                "the instant is shown in the person's LOCAL time:\n" + show);
        assertEquals(1, show.split("return raw;", -1).length - 1,
                "only a text the control already accepts is passed through; a stored instant (trailing Z / offset) must be converted:\n" + show);
        assertFalse(show.contains("toISOString") || show.contains("getUTC"), "the shown text must not be UTC (it would not match what the save reads back as local)");
        assertTrue(show.contains("isNaN(when.getTime())) { return \"\"; }"), "an unparseable stored text shows empty rather than throwing");

        int save = js.indexOf("function datetimeLocalToInstant(control)");
        String saveFn = js.substring(save, js.indexOf("\n    }\n", save));
        assertTrue(saveFn.contains("shown === control.dataset.npdevShown") && saveFn.contains("return control.dataset.npdevStored;"),
                "an untouched control must save the stored text itself:\n" + saveFn);
        assertTrue(saveFn.contains("new Date(shown)") && saveFn.contains("when.toISOString()"),
                "an edited control is saved as the UTC instant it names:\n" + saveFn);
        assertTrue(js.contains("input.dataset.npdevStored = ") && js.contains("input.dataset.npdevShown = input.value;"));
        assertTrue(js.contains("datetimeLocalValue, datetimeLocalToInstant,"), "app.js needs the save-side helper");

        String app = Files.readString(find(out, "app.js")).replace("\r\n", "\n");
        assertTrue(app.contains("const { createInput, createReferenceCombobox, sanitizeRichText, datetimeLocalToInstant } = NPDevViews.module(\"formInputs\""));
        assertTrue(app.contains("control.type === \"datetime-local\" ? text(datetimeLocalToInstant(control)).trim()"),
                "submitForm must read a datetime-local control through the converter, not control.value");
    }
}
