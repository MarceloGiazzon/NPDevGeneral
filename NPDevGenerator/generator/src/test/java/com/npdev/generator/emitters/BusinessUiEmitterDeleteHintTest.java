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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-366: an {@code access.delete} rule is judged on the stored row, which the browser does not know, so the generated
 * screen asks {@code GET /api/concepts/_can} for the rows it shows and does not offer a Delete the server would refuse.
 * The manifest says which concepts need that question ({@code deleteRuled}, present only when declared, so every other
 * concept's manifest is unchanged); the script that asks it is part of the generated UI.
 */
class BusinessUiEmitterDeleteHintTest {

    private static Path out;
    private static JsonNode manifest;

    @BeforeAll
    static void emit() throws Exception {
        Path modelPath = Files.createTempFile("npdev-deletehint-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "deletehint.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    {
                      "name": "Slot",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "ownerId", "type": "string" },
                        { "name": "status", "type": "string" }
                      ],
                      "access": { "write": "ownerId == $user.id", "delete": "ownerId == $user.id && status != 'POSTED'" }
                    },
                    {
                      "name": "Ticket",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "ownerId", "type": "string" }
                      ],
                      "access": { "write": "ownerId == $user.id" }
                    },
                    {
                      "name": "Note",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "body", "type": "string" }
                      ]
                    }
                  ]
                }
                """);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        out = Files.createTempDirectory("npdev-deletehint-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        manifest = new ObjectMapper().readTree(Files.readString(
                out.resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json")));
    }

    private static JsonNode concept(String name) {
        for (JsonNode concept : manifest.get("concepts")) {
            if (name.equals(concept.get("conceptName").asText())) {
                return concept;
            }
        }
        throw new AssertionError("no concept " + name);
    }

    @Test
    void deleteRuledIsSetOnlyForAConceptThatDeclaresAnAccessDeleteRule() {
        assertTrue(concept("Slot").get("deleteRuled").asBoolean());
        assertFalse(concept("Ticket").has("deleteRuled"), "a write rule alone leaves the manifest as it was");
        assertFalse(concept("Note").has("deleteRuled"), "no rule at all leaves the manifest as it was");
    }

    @Test
    void theGeneratedScriptAsksForTheRowsItShowsAndHidesARefusedDelete() throws Exception {
        String script = null;
        // Only text files, in a fixed order: the output also holds PNG icons, and Files.walk's order is the
        // file system's (hash order on Linux ext4), so reading every file as UTF-8 fails on whichever OS
        // happens to reach a PNG before the script.
        try (Stream<Path> files = Files.walk(out)) {
            for (Path file : (Iterable<Path>) files
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".js") || p.toString().endsWith(".html"))
                    .sorted()::iterator) {
                String text = Files.readString(file);
                if (text.contains("loadDeleteHints")) {
                    script = text;
                    break;
                }
            }
        }
        assertTrue(script != null, "the generated UI must carry the delete-hint script");
        assertTrue(script.contains("/api/concepts/_can?"), "it asks the hint route");
        assertTrue(script.contains("concept.deleteRuled"), "only for a concept the manifest marks");
        assertTrue(script.contains("panel.deleteHints[recordId] === false"),
                "only a definite 'no' removes the Delete button; no answer keeps it");
    }
}
