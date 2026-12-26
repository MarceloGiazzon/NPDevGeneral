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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
    void updateRuledIsSetOnlyForAConceptThatDeclaresAnAccessWriteRule() {
        assertTrue(concept("Slot").get("updateRuled").asBoolean());
        assertTrue(concept("Ticket").get("updateRuled").asBoolean());
        assertFalse(concept("Note").has("updateRuled"), "no rule at all leaves the manifest as it was");
    }

    /** The shipped functions, run in node: a row answered false loses Edit (and Delete); a row with no answer keeps both. */
    @Test
    void aRowTheServerRefusesToUpdateLosesItsPencil() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        String app = new TemplateEngine("npdev-templates/").raw("business-ui-app.mustache").replace("\r\n", "\n");
        StringBuilder body = new StringBuilder();
        for (String head : new String[] {"async function loadDeleteHints(", "function rowMayBeUpdated("}) {
            int at = app.indexOf("\n  " + head);
            assertTrue(at >= 0, "no " + head);
            body.append(app, at, app.indexOf("\n  }\n", at) + 5);
        }
        Path dir = Files.createTempDirectory("npdev-row-rights-");
        Path src = dir.resolve("src.js");
        Files.writeString(src, body.toString());
        Path script = dir.resolve("harness.js");
        Files.writeString(script, """
                const fs = require('fs'), vm = require('vm');
                const panel = { records: [ { id: 'open' }, { id: 'shipped' }, { id: 'unanswered' } ] };
                const asked = [];
                const ctx = { DELETE_HINT_MAX_IDS: 100, URLSearchParams, headers: () => ({}), renderAfterLoad() {},
                  panelState: () => panel,
                  fetchJson: async (url) => { asked.push(url.split('?')[0]);
                    return { update: { open: true, shipped: false }, delete: { open: true, shipped: false } }; } };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8')
                  + ';this.load = loadDeleteHints; this.may = rowMayBeUpdated;', ctx);
                const concept = { conceptName: 'Ticket', idField: 'id', updateRuled: true };
                ctx.load(concept, panel).then(() => console.log(JSON.stringify({ asked,
                  may: panel.records.map((r) => ctx.may(concept, r)), deletes: panel.deleteHints })));
                """);
        Process run = new ProcessBuilder("node", script.toString(), src.toString()).redirectErrorStream(true).start();
        String output = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertTrue(run.waitFor(30, TimeUnit.SECONDS), output);
        assertEquals("{\"asked\":[\"/api/concepts/_can\"],\"may\":[true,false,true],\"deletes\":{\"shipped\":false}}",
                output.substring(output.lastIndexOf('\n') + 1), output);
        // The grid, the record details, the history's restore, the cell editor and the board all ask it.
        assertEquals(3, app.split("conceptAllows\\(concept, \"update\"\\) && rowMayBeUpdated\\(concept, record\\)", -1).length - 1);
        assertTrue(app.contains("return rowMayBeUpdated(concept, record) && canRestoreField(concept, record, field);"));
        assertTrue(new TemplateEngine("npdev-templates/").raw("static-assets/business-ui/views/cell-edit.js")
                .contains("panelState(concept).updateHints"), "no cell editor on a refused row");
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
