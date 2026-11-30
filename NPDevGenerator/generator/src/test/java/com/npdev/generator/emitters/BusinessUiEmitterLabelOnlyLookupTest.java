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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Label-only reference lookup (owner decision, 2026-11-30). A person who may read the SOURCE record (a Lot) but not the
 * TARGET concept (its Warehouse) used to see {@code <missing: id>} or the raw id, because the browser labelled a
 * reference with a plain GET on the target. The manifest now names the source concept and field of an ordinary
 * concept's reference, and the generated client asks {@code GET /api/concepts/_labels?from=<Source>.<field>&ids=...}
 * when the plain GET answers 403 or 404.
 */
class BusinessUiEmitterLabelOnlyLookupTest {

    private static final String MODEL = """
            {
              "namespace": "label.only.demo",
              "dslVersion": "3.0.0",
              "version": "1.0",
              "concepts": [
                {
                  "name": "Warehouse",
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "name", "type": "string", "required": true }
                  ]
                },
                {
                  "name": "Product",
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "name", "type": "string", "required": true }
                  ]
                },
                {
                  "name": "Lot",
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "warehouseId", "type": "reference", "required": true,
                      "reference": { "target": "Warehouse", "displayField": "name" } }
                  ]
                },
                {
                  "name": "PurchaseOrder",
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "warehouseId", "type": "reference", "required": true,
                      "reference": { "target": "Warehouse", "displayField": "name" } }
                  ],
                  "composition": { "collections": [
                    { "name": "lines", "concept": "PurchaseOrderLine", "childField": "purchaseOrderId", "ownership": "owned" }
                  ] }
                },
                {
                  "name": "PurchaseOrderLine",
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "purchaseOrderId", "type": "uuid" },
                    { "name": "productId", "type": "reference", "required": true,
                      "reference": { "target": "Product", "displayField": "name" } }
                  ]
                }
              ]
            }
            """;

    private static Path emitted;

    private static synchronized Path emit() throws Exception {
        if (emitted == null) {
            Path modelPath = Files.createTempFile("npdev-label-only-", ".json");
            Files.writeString(modelPath, MODEL);
            CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
            Path out = Files.createTempDirectory("npdev-label-only-out-");
            new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                    .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
            emitted = out;
        }
        return emitted;
    }

    private static JsonNode reference(String conceptName, String fieldName) throws Exception {
        String manifest = Files.readString(emit().resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json"));
        for (JsonNode concept : new ObjectMapper().readTree(manifest).get("concepts")) {
            if (!conceptName.equals(concept.get("conceptName").asText())) {
                continue;
            }
            for (JsonNode field : concept.get("fields")) {
                if (fieldName.equals(field.get("name").asText())) {
                    return field.get("reference");
                }
            }
        }
        throw new AssertionError(conceptName + "." + fieldName + " not found in generated-ui-manifest.json");
    }

    @Test
    void aReferenceOnAnOrdinaryConceptNamesItsSourceConceptAndField() throws Exception {
        JsonNode reference = reference("Lot", "warehouseId");
        assertNotNull(reference, "Lot.warehouseId is a reference");
        assertEquals("Lot", reference.get("sourceConcept").asText());
        assertEquals("warehouseId", reference.get("sourceField").asText());
        assertEquals("Warehouse", reference.get("targetConcept").asText(), "the existing keys are untouched");
    }

    @Test
    void anAggregateRootIsAnOrdinaryConceptAndKeepsItsSource() throws Exception {
        JsonNode reference = reference("PurchaseOrder", "warehouseId");
        assertEquals("PurchaseOrder", reference.get("sourceConcept").asText());
        assertEquals("warehouseId", reference.get("sourceField").asText());
    }

    @Test
    void aReferenceInsideAnAggregatePartCarriesNoSourceSoItsFallbackStaysOff() throws Exception {
        JsonNode reference = reference("PurchaseOrderLine", "productId");
        assertNotNull(reference, "the part's field is still a reference");
        assertNull(reference.get("sourceConcept"));
        assertNull(reference.get("sourceField"));
        assertEquals("Product", reference.get("targetConcept").asText());
    }

    private static String appJs() throws Exception {
        return CarvedUiModules.appJsWithModules(emit());
    }

    @Test
    void theClientAsksTheLabelRouteWhenTheTargetGetIsRefusedOrFindsNothing() throws Exception {
        String js = appJs();
        assertTrue(js.contains("\"/api/concepts/_labels?\""), "the label route is called");
        assertTrue(js.contains("new URLSearchParams({ from: from, ids: chunk.join(\",\") })"),
                "from=<Source>.<field>&ids=a,b,...");
        assertTrue(js.contains("error.status === 403 || error.status === 404"),
                "only a refused or empty target GET falls back");
        assertTrue(js.contains("!reference.sourceConcept || !reference.sourceField"),
                "a reference with no published source (aggregate part) never asks");
        assertTrue(js.contains("return labelOnlyLookup(reference, rawId).then(function (hit) {"));
    }

    @Test
    void lookupsOfOneSourceFieldAreCoalescedInChunksOfFifty() throws Exception {
        String js = appJs();
        assertTrue(js.contains("const LABEL_ONLY_MAX_IDS = 50;"));
        assertTrue(js.contains("const labelOnlyBatches = {};"));
        assertTrue(js.contains("let batch = labelOnlyBatches[from];"), "one batch per Source.field");
        assertTrue(js.contains("for (let start = 0; start < ids.length; start += LABEL_ONLY_MAX_IDS) {"));
    }

    @Test
    void theDisplayRulesComeFromTheAnswerNotFromTheReference() throws Exception {
        String js = appJs();
        assertTrue(js.contains("displayField: hit.payload.displayField || reference.displayField,"));
        assertTrue(js.contains("displayFields: Array.isArray(hit.payload.displayFields) ? hit.payload.displayFields : [],"));
        assertTrue(js.contains("displayTemplate: hit.payload.displayTemplate || \"\","));
        assertTrue(js.contains("state.referenceLabels[key] = { status: \"resolved\", label: label || rawId, row: hit.row };"));
    }

    @Test
    void anIdTheRouteLeavesOutKeepsTodaysQuietOutcomeBecauseTheOriginalErrorIsRethrown() throws Exception {
        String js = appJs();
        // no label for the id (left out of rows, or the call failed): the ORIGINAL error reaches the classification
        assertTrue(js.contains("if (!hit) {"));
        assertTrue(js.contains("throw error;"));
        // ... which is the unchanged classify-by-HTTP-status catch (BusinessUiEmitterListUxTest pins its text)
        assertTrue(js.contains("const missing = error.status === 404 || (!error.status && /not found|404/i.test(error.message || \"\"));"));
        assertTrue(js.contains("if (!missing && !forbidden) {"), "only a real failure raises the banner");
        // a failed label call (400 / 403 / anything) resolves every waiting id to "no label", never to a banner of its own
        assertTrue(js.contains("chunk.forEach(function (id) { batch.waiting[id].resolve(null); });"));
        assertFalse(js.contains("setStatus(platformString(\"app.reference.labelOnly"), "the label route adds no new user-visible text");
    }

    @Test
    void aRowThatAlreadyCarriesItsViaLabelCostsNoSecondGet() throws Exception {
        String js = appJs();
        assertTrue(js.contains("return Promise.resolve(text(row.__viaLabel)); // the label route already named it"));
    }

    @Test
    void twoFieldsOnOneTargetDoNotShareACachedLabelWhenTheyShowItDifferently() throws Exception {
        String js = appJs();
        assertTrue(js.contains("      text(shown)"), "the display rules are part of the label cache key");
        assertTrue(js.contains("const prefix = text(conceptName) + \"|\";"), "the key still starts with the target concept");
    }

    @Test
    void theWorkbenchListAsksTheSameRoute() throws Exception {
        // the aggregate workbench is a separate page with its own small client for a selection list's reference cells
        String template;
        try (java.io.InputStream in = BusinessUiEmitterLabelOnlyLookupTest.class.getResourceAsStream("/npdev-templates/workbench-page.html.mustache")) {
            assertNotNull(in, "workbench-page.html.mustache is on the classpath");
            template = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        assertTrue(template.contains("fetch(\"/api/concepts/_labels?\" + q.toString()"));
        assertTrue(template.contains("r.status === 403 || r.status === 404 ? labelOnlyRow(ref, id) : null"));
        assertTrue(template.contains("if (row && row.__viaLabel) return text(row.__viaLabel);"));
    }
}
