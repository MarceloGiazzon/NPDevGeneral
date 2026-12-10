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
 * N3 (owner decisions 2026-12-09, no new DSL keyword): the model's own {@code ui.description} -- and ONLY that: the field's
 * top-level {@code description} is a developer note and is never shown -- reaches the browser in the field manifest and is drawn as a help line under the form
 * input, linked with {@code aria-describedby} (merged with any id the control already carries). A field without text adds
 * nothing to the manifest and draws nothing.
 */
class BusinessUiEmitterFieldHelpTextTest {

    private static Path emit() throws Exception {
        Path modelPath = Files.createTempFile("npdev-field-help-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "fieldhelp.demo", "dslVersion": "3.0.0", "version": "1.0",
                  "concepts": [
                    { "name": "Visit", "fields": [
                      { "name": "id", "type": "uuid", "id": true, "required": true },
                      { "name": "fromUi", "type": "string", "ui": { "label": "From ui", "description": "Shown from ui.description." } },
                      { "name": "fromField", "type": "string", "description": "A developer note, never shown." },
                      { "name": "both", "type": "string", "description": "The field text loses.",
                        "ui": { "label": "Both", "description": "The ui text wins." } },
                      { "name": "plain", "type": "string" } ] }
                  ]
                }
                """);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        Path out = Files.createTempDirectory("npdev-field-help-out-");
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
    @DisplayName("the manifest carries ui.description only; a field's own top-level description (a developer note) never reaches the form")
    void theManifestCarriesTheModelsOwnDescription() throws Exception {
        JsonNode manifest = new ObjectMapper().readTree(find(emit(), "generated-ui-manifest.json").toFile());
        Map<String, JsonNode> fields = new HashMap<>();
        for (JsonNode concept : manifest.get("concepts")) {
            if ("Visit".equals(concept.get("conceptName").asText())) {
                for (JsonNode field : concept.get("fields")) {
                    fields.put(field.get("name").asText(), field);
                }
            }
        }
        assertEquals("Shown from ui.description.", fields.get("fromUi").path("description").asText(), "ui.description reaches the browser");
        assertFalse(fields.get("fromField").has("description"), "the field's plain description is a developer note: it is NOT shown as help");
        assertEquals("The ui text wins.", fields.get("both").path("description").asText(), "only ui.description is carried, never the field's description");
        assertFalse(fields.get("plain").has("description"), "a field with no text adds no key (the manifest of an app that never wrote one is unchanged)");
        assertFalse(fields.get("id").has("description"));
    }

    @Test
    @DisplayName("the form draws the text as a help line under the input, linked by a MERGED aria-describedby, in the muted colour")
    void theFormDrawsAHelpLineLinkedByDescribedBy() throws Exception {
        Path out = emit();
        String app = Files.readString(find(out, "app.js")).replace("\r\n", "\n");
        String css = Files.readString(find(out, "style.css")).replace("\r\n", "\n");
        int at = app.indexOf("function appendFieldHelp(wrapper, input, field)");
        assertTrue(at > 0, "expected the help-line builder");
        String fn = app.substring(at, app.indexOf("function clearFieldErrorsIn(scope)", at));
        assertTrue(fn.contains("typeof field.description === \"string\" ? field.description.trim() : \"\"") && fn.contains("if (!description) {\n      return;"),
                "nothing is drawn for a field without text:\n" + fn);
        assertTrue(fn.contains("help.className = \"field-help\";") && fn.contains("help.textContent = description;") && fn.contains("wrapper.appendChild(help);"),
                "expected a plain-text help element in the field wrapper (never innerHTML):\n" + fn);
        assertFalse(fn.contains("innerHTML"), "the author's text is shown as text");
        assertTrue(fn.contains("named._npdevProxy || named") && fn.contains("addDescribedBy(target, help.id);"),
                "expected the link to land on the control a person focuses (a combobox's stand-in included):\n" + fn);
        assertTrue(app.contains("appendFieldHelp(wrapper, input, field);"), "expected every form field to get its help line");
        // the merge: help + file status + error note can all be referenced at once
        int merge = app.indexOf("function addDescribedBy(control, id)");
        String mergeFn = app.substring(merge, app.indexOf("function appendFieldHelp", merge));
        assertTrue(mergeFn.contains("split(/\\s+/)") && mergeFn.contains("ids.push(id)") && mergeFn.contains("ids.join(\" \")"),
                "expected addDescribedBy to merge, not replace:\n" + mergeFn);
        assertTrue(app.contains("addDescribedBy(ariaTarget, note.id);"), "a rejected save's note joins the help instead of replacing it");
        String clear = app.substring(app.indexOf("function clearFieldErrorsIn(scope)"), app.indexOf("function applyFieldErrors(form, errors)"));
        assertTrue(clear.contains("id.indexOf(\"np-field-error-\") !== 0"), "clearing an error must keep the help link:\n" + clear);
        assertFalse(clear.contains("control.removeAttribute(\"aria-describedby\");\n    });"), "the old blanket removal would drop the help link");
        assertTrue(css.contains(".field-help {\n  margin: 2px 0 0;\n  color: var(--np-text-muted);"), "expected the muted help style");
    }
}
