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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * A query the person asked for ("running low", "my visits") was only an address: no screen showed it. Each plain query
 * that runs without input is now named on its concept in the manifest, and a list that filters or sorts by a field with
 * a read rule is kept to who may read it.
 */
class BusinessUiReadyListsTest {

    private static final String MODEL = """
            {
              "namespace": "ready.lists.demo", "dslVersion": "3.0.0", "version": "1.0",
              "roles": [ { "name": "Manager", "concepts": { "Product": ["read", "create", "update", "delete"] } } ],
              "concepts": [
                { "name": "Supplier", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "name", "type": "string" },
                    { "name": "rating", "type": "integer", "access": { "read": "$user.roles.contains('Buyer')" } } ] },
                { "name": "Product", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "name", "type": "string" },
                    { "name": "stock", "type": "integer" },
                    { "name": "cost", "type": "decimal",
                      "access": { "read": "$user.roles.contains('Manager') || $user.roles.contains('Buyer')" } },
                    { "name": "note", "type": "string", "access": { "read": "name == $user.id" } },
                    { "name": "secretCode", "type": "string", "sensitive": true },
                    { "name": "supplier", "type": "reference", "reference": { "target": "Supplier" } } ] }
              ],
              "queries": [
                { "name": "RunningLow", "concept": "Product", "where": "stock < 5", "orderBy": ["stock"] },
                { "name": "TopStock", "concept": "Product", "orderBy": ["stock desc"], "limit": 3,
                  "metadata": { "label": "Most in stock" }, "permissionRequirements": ["Manager"] },
                { "name": "CostlyOnes", "concept": "Product", "where": "cost > 100 && name != 'cost'" },
                { "name": "ByRating", "concept": "Product", "where": "supplier.rating > 3", "orderBy": ["cost desc"] },
                { "name": "ByNote", "concept": "Product", "where": "note == 'x'" },
                { "name": "BySecret", "concept": "Product", "orderBy": ["secretCode"] },
                { "name": "CheaperThan", "concept": "Product", "where": "stock < $params.max",
                  "parameters": [ { "name": "max", "type": "integer", "required": true } ] },
                { "name": "ByName", "concept": "Product", "where": "name == $params.name",
                  "parameters": [ { "name": "name", "type": "string", "required": false, "defaultExpression": "'x'" } ] },
                { "name": "ShellCompanyName", "concept": "Product" },
                { "name": "StockByName", "concept": "Product", "groupBy": ["name"],
                  "aggregates": [ { "name": "total", "fn": "sum", "field": "stock" } ] }
              ]
            }
            """;

    @Test
    @DisplayName("a concept lists its plain queries that run without input, and no other")
    void plainQueriesBecomeReadyLists() throws Exception {
        Map<String, JsonNode> lists = readyLists("Product");

        // the compiled model keeps queries by name, and so do the lists
        assertEquals(List.of("ByName", "ByRating", "CostlyOnes", "RunningLow", "TopStock"),
                new ArrayList<>(lists.keySet()));
        assertEquals("Running Low", lists.get("RunningLow").get("label").asText());
        assertEquals("Most in stock", lists.get("TopStock").get("label").asText());
        assertEquals(3, lists.get("TopStock").get("limit").asInt());
        assertEquals(true, lists.get("TopStock").get("guarded").asBoolean());
        assertFalse(lists.get("RunningLow").has("guarded"));
        assertFalse(lists.get("RunningLow").has("limit"));
        assertFalse(lists.get("RunningLow").has("rolesNeeded"));
    }

    @Test
    @DisplayName("filtering or sorting by a field with a read rule keeps the list to who may read it")
    void restrictedFieldsNarrowWhoIsOffered() throws Exception {
        Map<String, JsonNode> lists = readyLists("Product");

        assertEquals("[[\"Manager\",\"Buyer\"]]", lists.get("CostlyOnes").get("rolesNeeded").toString());
        // one group per restricted field, the one reached through the reference included
        assertEquals("[[\"Buyer\"],[\"Manager\",\"Buyer\"]]", lists.get("ByRating").get("rolesNeeded").toString());
        // a rule that reads the record, and a field nobody is ever shown, cannot be judged: never offered
        assertFalse(lists.containsKey("ByNote"));
        assertFalse(lists.containsKey("BySecret"));
    }

    @Test
    @DisplayName("a concept with no such query has no key, so its manifest node is unchanged")
    void noQueriesNoKey() throws Exception {
        assertFalse(concept("Supplier").has("readyLists"));
    }

    private static Map<String, JsonNode> readyLists(String conceptName) throws Exception {
        Map<String, JsonNode> byQuery = new LinkedHashMap<>();
        concept(conceptName).get("readyLists").forEach(list -> byQuery.put(list.get("query").asText(), list));
        return byQuery;
    }

    private static JsonNode concept(String conceptName) throws Exception {
        Path modelPath = Files.createTempFile("npdev-ready-lists-", ".json");
        Files.writeString(modelPath, MODEL, StandardCharsets.UTF_8);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
        Path out = Files.createTempDirectory("npdev-ready-lists-out-");
        new BusinessUiEmitter(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .emit(model, "ADMIN", new SettingResolver(SettingStore.empty()));
        JsonNode concepts = new ObjectMapper().readTree(Files.readString(
                out.resolve("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json"))).get("concepts");
        for (JsonNode concept : concepts) {
            if (conceptName.equals(concept.get("conceptName").asText())) {
                return concept;
            }
        }
        throw new AssertionError("no concept " + conceptName);
    }
}
