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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The server lets only an ADMIN or SUPERUSER create a record in a state other than the lifecycle's initial one, but the
 * create form offered every state to everybody: a plain user picked one and got a refusal. The shipped client code is
 * run in node.
 */
class BusinessUiCreateStateTest {

    private static final TemplateEngine TEMPLATES = new TemplateEngine("npdev-templates/");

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
    @DisplayName("the manifest names the initial state on each lifecycle's status field and nowhere else")
    void theManifestNamesTheInitialState() throws Exception {
        Path modelPath = Files.createTempFile("npdev-create-state-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "create.state.demo", "dslVersion": "3.0.0", "version": "1.0",
                  "concepts": [
                    { "name": "Order", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "kind", "type": "enum", "enumValues": ["A", "B"] },
                        { "name": "status", "type": "enum", "enumValues": ["DONE", "NEW"] } ],
                      "lifecycle": { "statusField": "status",
                        "states": [ { "value": "NEW", "initial": true }, { "value": "DONE", "terminal": true } ],
                        "transitions": [ { "from": "NEW", "to": "DONE" } ] } },
                    { "name": "Ticket", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "stage", "type": "enum", "enumValues": ["OPEN", "CLOSED"] } ],
                      "lifecycle": { "statusField": "stage",
                        "states": [ { "value": "OPEN", "initial": true }, { "value": "CLOSED" } ],
                        "transitions": [ { "from": "OPEN", "to": "CLOSED" } ] } }
                  ]
                }
                """, StandardCharsets.UTF_8);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        Path out = Files.createTempDirectory("npdev-create-state-out-");
        new BusinessUiEmitter(TEMPLATES, new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        JsonNode manifest = new ObjectMapper().readTree(Files.readString(
                out.resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json")));

        Map<String, String> initial = new LinkedHashMap<>();
        manifest.get("concepts").forEach(concept -> concept.get("fields").forEach(field -> {
            if (field.has("initialState")) {
                initial.put(concept.get("conceptName").asText() + "." + field.get("name").asText(),
                        field.get("initialState").asText());
            }
        }));
        assertEquals(Map.of("Order.status", "NEW", "Ticket.stage", "OPEN"), initial);
    }

    @Test
    @DisplayName("a new record offers a plain user the initial state only; an administrator keeps every state")
    void thePlainUsersCreateFormOffersTheInitialStateOnly() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        String app = TEMPLATES.raw("business-ui-app.mustache").replace("\r\n", "\n");
        StringBuilder body = new StringBuilder();
        for (String name : new String[] {"mayStartInAnyState", "onlyInitialState"}) {
            int at = app.indexOf("\n  function " + name + "(");
            assertTrue(at >= 0, "no " + name + "()");
            body.append(app, at, app.indexOf("\n  }\n", at) + 5);
        }
        Path dir = Files.createTempDirectory("npdev-create-state-node-");
        Path src = dir.resolve("src.js");
        Files.writeString(src, body.toString(), StandardCharsets.UTF_8);
        Path script = dir.resolve("harness.js");
        Files.writeString(script, """
                const fs = require('fs'), vm = require('vm');
                const ctx = { state: { roles: [] } };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8')
                  + ';this.any = mayStartInAnyState; this.only = onlyInitialState;', ctx);
                const roles = (list) => { ctx.state.roles = list; return ctx.any(); };
                const field = { name: 'status', initialState: 'NEW', enumValues: ['DONE', 'NEW'],
                  enumOptions: [ { value: 'DONE', label: 'Done' }, { value: 'NEW', label: 'New' } ] };
                const narrowed = ctx.only(field);
                console.log(JSON.stringify({
                  may: [roles([]), roles(['USER']), roles(['ADMIN']), roles(['SUPERUSER'])],
                  values: narrowed.enumValues, options: narrowed.enumOptions.map((o) => o.label),
                  declared: field.enumValues.length }));
                """, StandardCharsets.UTF_8);
        Process run = new ProcessBuilder("node", script.toString(), src.toString()).redirectErrorStream(true).start();
        String output = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertTrue(run.waitFor(30, TimeUnit.SECONDS), output);
        assertEquals(0, run.exitValue(), output);
        assertEquals("{\"may\":[false,false,true,true],\"values\":[\"NEW\"],\"options\":[\"New\"],\"declared\":2}",
                output.substring(output.lastIndexOf('\n') + 1));
        // The form uses them for a new record only: an existing one keeps every state to move to.
        assertTrue(app.contains("mode === \"create\" && Boolean(field.initialState) && !mayStartInAnyState()"), "create only");
        assertTrue(app.contains("createInput(firstStateOnly ? onlyInitialState(field) : offered, startsWith"), "used by the form");
    }
}
