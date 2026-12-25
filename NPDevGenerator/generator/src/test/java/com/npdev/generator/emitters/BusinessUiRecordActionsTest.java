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
 * Two things found by saving records in a starter app. A number input without {@code step} takes step=1, and the browser
 * then refuses to submit a form holding 6.75: it shows a tooltip and sends nothing, so a price with cents could not be
 * saved. The red "N fields need attention" banner of a refused attempt stayed over the record after it was saved. And a
 * record with no text field was asked about by its uuid ("Delete \"4c47c132-...\"?"). A refused status change spoke the
 * server's codes ("Concept lifecycle transition is not allowed: NEW -> SHIPPED").
 * The shipped client code is run in node.
 */
class BusinessUiRecordActionsTest {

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
    @DisplayName("decimal and number inputs accept cents; integers stay whole; money keeps two places")
    void aDecimalInputDoesNotRefuseCents() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        Path dir = Files.createTempDirectory("npdev-number-step-");
        Path src = dir.resolve("form-inputs.js");
        Files.writeString(src, TEMPLATES.raw("static-assets/business-ui/views/form-inputs.js"), StandardCharsets.UTF_8);
        Path script = dir.resolve("harness.js");
        Files.writeString(script, """
                const fs = require('fs'), vm = require('vm');
                let factory;
                const ctx = {
                  document: { createElement: (tag) => ({ tag, children: [], setAttribute() {}, addEventListener() {},
                    appendChild(c) { this.children.push(c); return c; } }) },
                  NPDevViews: { registerModule: (name, build) => { factory = build; } }, window: {} };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8'), ctx);
                const inputs = factory({});
                const step = (field) => {
                  let input = inputs.createInput(field, 6.75);
                  if (!input.type) input = input.children.find((c) => c.type); // money comes wrapped with its symbol
                  return input.type + ':' + (input.step || '');
                };
                console.log(JSON.stringify({
                  decimal: step({ name: 'price', type: 'decimal' }), number: step({ name: 'rate', type: 'number' }),
                  widget: step({ name: 'weight', type: 'decimal', widget: 'number' }),
                  integer: step({ name: 'quantity', type: 'integer' }), money: step({ name: 'total', type: 'decimal', widget: 'currency' }) }));
                """, StandardCharsets.UTF_8);
        Process run = new ProcessBuilder("node", script.toString(), src.toString()).redirectErrorStream(true).start();
        String output = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertTrue(run.waitFor(30, TimeUnit.SECONDS), output);
        assertEquals(0, run.exitValue(), output);
        JsonNode steps = new ObjectMapper().readTree(output.substring(output.lastIndexOf('\n') + 1));
        assertEquals("number:any", steps.get("decimal").asText(), output);
        assertEquals("number:any", steps.get("number").asText(), output);
        assertEquals("number:any", steps.get("widget").asText(), output);
        assertEquals("number:", steps.get("integer").asText(), output);
        assertEquals("number:0.01", steps.get("money").asText(), output);
    }

    @Test
    @DisplayName("a new attempt or leaving the form drops the last refusal's banner and toast, and nothing else")
    void aRefusalDoesNotOutliveTheForm() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        String app = TEMPLATES.raw("business-ui-app.mustache").replace("\r\n", "\n");
        int at = app.indexOf("\n  function clearFormRefusal(");
        assertTrue(at >= 0, "no clearFormRefusal()");
        String body = app.substring(at, app.indexOf("\n  }\n", at) + 5);
        Path dir = Files.createTempDirectory("npdev-form-refusal-");
        Path src = dir.resolve("src.js");
        Files.writeString(src, body, StandardCharsets.UTF_8);
        Path script = dir.resolve("harness.js");
        Files.writeString(script, """
                const fs = require('fs'), vm = require('vm');
                const toast = (text) => ({ text, querySelector: () => ({ textContent: text }) });
                const toasts = [toast('4 fields need attention before saving.'), toast('Could not load Customers.')];
                const dismissed = [], status = [];
                const ctx = { el: { statusText: { textContent: '4 fields need attention before saving.' },
                    toastHost: { querySelectorAll: () => toasts } },
                  dismissToast: (node) => dismissed.push(node.text), setStatus: (message, error) => status.push([message, error]) };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8') + ';this.clear = clearFormRefusal;', ctx);
                ctx.clear();
                ctx.el.statusText.textContent = '';
                ctx.clear();
                console.log(JSON.stringify({ dismissed, status }));
                """, StandardCharsets.UTF_8);
        Process run = new ProcessBuilder("node", script.toString(), src.toString()).redirectErrorStream(true).start();
        String output = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertTrue(run.waitFor(30, TimeUnit.SECONDS), output);
        assertEquals(0, run.exitValue(), output);
        assertEquals("{\"dismissed\":[\"4 fields need attention before saving.\"],\"status\":[[\"\",false]]}",
                output.substring(output.lastIndexOf('\n') + 1));
        // Sent again after passing the checks, or cancelled: the form calls it.
        String submit = app.substring(app.indexOf("async function submitForm("));
        assertTrue(submit.indexOf("clearFormRefusal();") < submit.indexOf("if (blocked.length) {"),
                "submitForm clears before its own checks refuse again, and before sending");
        assertTrue(app.contains("if (ok) { clearFormRefusal(); onDone(); }"), "the form's Cancel clears");
    }

    @Test
    @DisplayName("a refused status change is told with the field and the labels, not the server's codes")
    void aRefusedStatusChangeIsToldInThePersonsWords() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        String app = TEMPLATES.raw("business-ui-app.mustache").replace("\r\n", "\n");
        int at = app.indexOf("\n  function violationText(");
        assertTrue(at >= 0, "no violationText()");
        String body = app.substring(at, app.indexOf("\n  }\n", at) + 5);
        Path dir = Files.createTempDirectory("npdev-transition-");
        Path src = dir.resolve("src.js");
        Files.writeString(src, body, StandardCharsets.UTF_8);
        Path script = dir.resolve("harness.js");
        Files.writeString(script, """
                const fs = require('fs'), vm = require('vm');
                const ctx = { text: (v) => v == null ? '' : String(v), NPDevI18n: { server: (s) => 'server: ' + s },
                  uniqueViolationText: () => 'unique', filterValueLabel: (field, raw) => ({ NEW: 'New', SHIPPED: 'Shipped' })[raw] || raw,
                  singularLabel: () => 'order',
                  platformString: (id, english, vars) => id + ' ' + english.replace(/\\{(\\w+)\\}/g, (m, k) => vars[k]) };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8') + ';this.tell = violationText;', ctx);
                const orders = { conceptName: 'SalesOrder', fields: [ { name: 'status', label: 'Status' },
                  { name: 'totalDue', label: 'Total due' } ] };
                const refused = 'Concept lifecycle transition is not allowed: NEW -> SHIPPED';
                console.log(JSON.stringify([
                  ctx.tell(orders, 'CONCEPT_LIFECYCLE_TRANSITION_INVALID', 'status', refused),
                  ctx.tell(orders, 'invariant', 'total', 'Total must be positive'),
                  ctx.tell(null, 'CONCEPT_LIFECYCLE_TRANSITION_INVALID', 'status', refused),
                  ctx.tell(orders, 'unique_integrity_failed', 'reference', 'ux_index'),
                  ctx.tell(orders, 'invalid', 'totalDue', "Entity SalesOrder: field 'totalDue' is below min 0 (got -1)") ]));
                """, StandardCharsets.UTF_8);
        Process run = new ProcessBuilder("node", script.toString(), src.toString()).redirectErrorStream(true).start();
        String output = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertTrue(run.waitFor(30, TimeUnit.SECONDS), output);
        assertEquals(0, run.exitValue(), output);
        JsonNode told = new ObjectMapper().readTree(output.substring(output.lastIndexOf('\n') + 1));
        assertEquals("app.validation.transition Status cannot change from New to Shipped.", told.get(0).asText(), output);
        assertEquals("server: Total must be positive", told.get(1).asText(), output);
        assertEquals("server: Concept lifecycle transition is not allowed: NEW -> SHIPPED", told.get(2).asText(), output);
        assertEquals("unique", told.get(3).asText(), output);
        assertEquals("server: Entity Order: field 'Total due' is below min 0 (got -1)", told.get(4).asText(), output);
        // Both places that show a refusal go through it: the toast and the note under the field.
        for (String caller : new String[] {"function friendlyServerMessage(", "function fieldViolations("}) {
            int from = app.indexOf("\n  " + caller);
            assertTrue(app.substring(from, app.indexOf("\n  }\n", from)).contains("violationText(concept,"), caller);
        }
    }

    @Test
    @DisplayName("a delete refused because other records use this one says so; the bulk results say the same")
    void aRefusedDeleteSaysTheRecordIsInUse() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        String app = TEMPLATES.raw("business-ui-app.mustache").replace("\r\n", "\n");
        int at = app.indexOf("\n  function errorMessage(");
        String body = app.substring(at, app.indexOf("\n  }\n", at) + 5);
        Path dir = Files.createTempDirectory("npdev-in-use-");
        Path src = dir.resolve("src.js");
        Files.writeString(src, body, StandardCharsets.UTF_8);
        Path script = dir.resolve("harness.js");
        Files.writeString(script, """
                const fs = require('fs'), vm = require('vm');
                const ctx = { console: { warn() {} }, NPDevI18n: { server: (s) => s }, platformString: (id) => id,
                  sessionExpiredMessage: () => 'expired' };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8') + ';this.tell = errorMessage;', ctx);
                const refused = { code: 'reference_integrity_failed',
                  message: 'A referenced record does not exist or is restricted by a bond' };
                console.log(JSON.stringify([ ctx.tell(refused, 422, 'DELETE'), ctx.tell(refused, 422, 'PUT') ]));
                """, StandardCharsets.UTF_8);
        Process run = new ProcessBuilder("node", script.toString(), src.toString()).redirectErrorStream(true).start();
        String output = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertTrue(run.waitFor(30, TimeUnit.SECONDS), output);
        assertEquals(0, run.exitValue(), output);
        assertEquals("[\"app.error.inUse\",\"A referenced record does not exist or is restricted by a bond\"]",
                output.substring(output.lastIndexOf('\n') + 1));
        assertTrue(app.contains("errorMessage(payload, response.status, String((options && options.method) || \"GET\")"),
                "the request seam passes the method");
        assertTrue(TEMPLATES.raw("static-assets/business-ui/views/bulk-actions.js").contains("\"panels.bulk.inUse\""));
    }

    @Test
    @DisplayName("a new record starts with the model's defaults and the lifecycle's initial state")
    void aNewRecordStartsWithTheModelsDefaults() throws Exception {
        Path modelPath = Files.createTempFile("npdev-form-defaults-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "form.defaults.demo", "dslVersion": "3.0.0", "version": "1.0",
                  "concepts": [
                    { "name": "Line", "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "name", "type": "string", "required": true },
                        { "name": "quantity", "type": "integer", "default": 1 },
                        { "name": "urgent", "type": "boolean", "default": false },
                        { "name": "channel", "type": "enum", "enumValues": ["Phone", "Online"], "default": "Online" },
                        { "name": "status", "type": "enum", "enumValues": ["DONE", "NEW"] } ],
                      "lifecycle": { "statusField": "status",
                        "states": [ { "value": "NEW", "initial": true }, { "value": "DONE", "terminal": true } ],
                        "transitions": [ { "from": "NEW", "to": "DONE" } ] } }
                  ]
                }
                """, StandardCharsets.UTF_8);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        Path out = Files.createTempDirectory("npdev-form-defaults-out-");
        new BusinessUiEmitter(TEMPLATES, new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        JsonNode manifest = new ObjectMapper().readTree(Files.readString(
                out.resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json")));
        Map<String, String> starts = new LinkedHashMap<>();
        for (JsonNode concept : manifest.get("concepts")) {
            if ("Line".equals(concept.get("conceptName").asText())) {
                for (JsonNode field : concept.get("fields")) {
                    starts.put(field.get("name").asText(), field.has("default") ? field.get("default").toString() : "-");
                }
            }
        }
        assertEquals("1", starts.get("quantity"), starts.toString());
        assertEquals("false", starts.get("urgent"), starts.toString());
        assertEquals("\"Online\"", starts.get("channel"), starts.toString());
        assertEquals("\"NEW\"", starts.get("status"), starts.toString());
        assertEquals("-", starts.get("name"), starts.toString());
        // The create form puts it in the input; an existing record keeps its own value.
        String app = TEMPLATES.raw("business-ui-app.mustache");
        assertTrue(app.contains("record ? record[field.name] : (field.default === undefined || locked ? \"\" : field.default)"));
    }

    @Test
    @DisplayName("a record with no text field is named by what the list shows of it, not by its uuid")
    void aRecordWithNoTextIsNotNamedByItsId() throws Exception {
        Assumptions.assumeTrue(nodeAvailable(), "node not on PATH");
        String app = TEMPLATES.raw("business-ui-app.mustache").replace("\r\n", "\n");
        int at = app.indexOf("\n  function recordDisplayLabel(");
        String body = app.substring(at, app.indexOf("\n  }\n", at) + 5);
        Path dir = Files.createTempDirectory("npdev-record-label-");
        Path src = dir.resolve("src.js");
        Files.writeString(src, body, StandardCharsets.UTF_8);
        Path script = dir.resolve("harness.js");
        Files.writeString(script, """
                const fs = require('fs'), vm = require('vm');
                const ctx = {
                  state: { referenceLabels: { 'Product:p1': { status: 'resolved', label: 'Peppermint tea' },
                    'Product:p2': { status: 'loading', label: '...' } } },
                  referenceCacheKey: (reference, id) => reference.targetConcept + ':' + id,
                  filterValueLabel: (field, raw) => ({ DELIVERY: 'Delivery' })[raw] || raw,
                  formatValue: (v) => String(v), formatDateValue: () => '' };
                vm.createContext(ctx);
                vm.runInContext(fs.readFileSync(process.argv[2], 'utf8') + ';this.label = recordDisplayLabel;', ctx);
                const movement = { idField: 'id', fields: [ { name: 'id', type: 'uuid' },
                  { name: 'product', type: 'uuid', reference: { targetConcept: 'Product' } },
                  { name: 'quantity', type: 'integer' }, { name: 'reason', type: 'string', enumValues: ['DELIVERY'] } ] };
                const counted = { idField: 'id', fields: [ { name: 'id', type: 'uuid' },
                  { name: 'product', type: 'uuid', reference: { targetConcept: 'Product' } }, { name: 'quantity', type: 'integer' } ] };
                const named = { idField: 'id', fields: [ { name: 'id', type: 'uuid' }, { name: 'quantity', type: 'integer' },
                  { name: 'name', type: 'string' } ] };
                console.log(JSON.stringify([
                  ctx.label(counted, { id: 'u1', product: 'p1', quantity: 5 }),
                  ctx.label(counted, { id: 'u2', product: 'p2', quantity: 3 }),
                  ctx.label(counted, { id: 'u3' }),
                  ctx.label(named, { id: 'u4', quantity: 2, name: 'Earl Grey' }),
                  ctx.label(movement, { id: 'u5', product: 'p1', quantity: -2, reason: '' }) ]));
                """, StandardCharsets.UTF_8);
        Process run = new ProcessBuilder("node", script.toString(), src.toString()).redirectErrorStream(true).start();
        String output = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertTrue(run.waitFor(30, TimeUnit.SECONDS), output);
        assertEquals(0, run.exitValue(), output);
        JsonNode labels = new ObjectMapper().readTree(output.substring(output.lastIndexOf('\n') + 1));
        assertEquals("Peppermint tea \u00b7 5", labels.get(0).asText(), output);
        assertEquals("3", labels.get(1).asText(), "an unresolved reference is left out: " + output);
        assertEquals("u3", labels.get(2).asText(), "with nothing else, the id: " + output);
        assertEquals("Earl Grey", labels.get(3).asText(), "a name field still wins: " + output);
        assertEquals("Peppermint tea \u00b7 -2", labels.get(4).asText(), output);
    }
}
