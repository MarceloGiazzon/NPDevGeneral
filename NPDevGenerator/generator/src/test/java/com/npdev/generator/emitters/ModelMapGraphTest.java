package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The model-graph projection against a hand-written compiled-model snippet whose expected output was produced by the
 * reference implementation (extract_graph.js): every rule R1-R8 has a case in the snippet (pack "" for an unqualified name,
 * "" and null written as null, missing booleans false, empty step keys omitted, per-language labels, a lifecycle without
 * states written as null, roles sorted with blanks dropped).
 */
class ModelMapGraphTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static String resource(String name) throws IOException {
        try (InputStream in = ModelMapGraphTest.class.getClassLoader().getResourceAsStream("model-map/" + name)) {
            if (in == null) {
                throw new IOException("missing test resource model-map/" + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void projectsTheSnippetExactlyLikeTheReference() throws IOException {
        JsonNode expected = MAPPER.readTree(resource("expected-graph.json"));
        JsonNode actual = MAPPER.readTree(ModelMapGraph.toJson(resource("compiled-snippet.json")));
        assertEquals(expected, actual);
    }

    @Test
    void writesCompactJsonWithOneTrailingNewlineAndIsDeterministic() throws IOException {
        String snippet = resource("compiled-snippet.json");
        String first = ModelMapGraph.toJson(snippet);
        assertEquals(first, ModelMapGraph.toJson(snippet), "two projections of the same model must be byte-identical");
        assertTrue(first.endsWith("}\n") && first.indexOf('\n') == first.length() - 1, "compact, one trailing newline");
        assertEquals(MAPPER.writeValueAsString(MAPPER.readTree(resource("expected-graph.json"))) + "\n", first,
                "same bytes as the reference (same key order)");
    }

    @Test
    void digestChangesWhenAReferenceChangesAndOnlyThen() throws IOException {
        String snippet = resource("compiled-snippet.json");
        String digest = MAPPER.readTree(ModelMapGraph.toJson(snippet)).get("digest").asText();
        assertEquals("50de6c8582492dde", digest);
        String relabelled = snippet.replace("\"Paid\"", "\"Settled\"");
        assertEquals(digest, MAPPER.readTree(ModelMapGraph.toJson(relabelled)).get("digest").asText(), "a label is not part of the digest");
        String rewired = snippet.replace("\"referenceTarget\": \"crm::Customer\"}", "\"referenceTarget\": \"Note\"}");
        assertTrue(!digest.equals(MAPPER.readTree(ModelMapGraph.toJson(rewired)).get("digest").asText()), "a reference is");
    }

    @Test
    void flowTriggersAreProjectedWithNullsAndNothingElse() throws IOException {
        JsonNode graph = MAPPER.readTree(ModelMapGraph.toJson(resource("compiled-snippet.json")));
        java.util.Map<String, JsonNode> flows = new java.util.LinkedHashMap<>();
        graph.get("flows").forEach(f -> flows.put(f.get("name").asText(), f));
        assertEquals(6, flows.size());
        for (JsonNode f : flows.values()) {
            assertTrue(f.has("trigger"), "every flow carries the key, " + f.get("name"));
        }
        JsonNode event = flows.get("shop::Fulfil").get("trigger");
        assertEquals("event", event.get("kind").asText());
        assertEquals("shop::OrderPaid", event.get("event").asText());
        assertEquals("$event.total > 100", event.get("condition").asText(), "the condition verbatim");
        assertTrue(event.get("webhook").isNull());
        JsonNode door = flows.get("shop::OnPayment").get("trigger");
        assertEquals("webhook", door.get("kind").asText());
        assertEquals("payment-processor", door.get("webhook").asText());
        assertTrue(door.get("event").isNull() && door.get("condition").isNull());
        JsonNode schedule = flows.get("shop::Nightly").get("trigger");
        assertEquals("schedule", schedule.get("kind").asText());
        assertTrue(schedule.get("event").isNull() && schedule.get("condition").isNull() && schedule.get("webhook").isNull(),
                "an empty text is null (R3)");
        assertTrue(flows.get("shop::Checkout").get("trigger").isNull(), "no trigger key -> null");
        assertTrue(flows.get("shop::Quiet").get("trigger").isNull(), "trigger null -> null");
        assertTrue(flows.get("shop::Blank").get("trigger").isNull(), "an empty trigger object -> null");
        JsonNode scheduled = flows.get("shop::Fulfil").get("steps").get(0);
        assertEquals("scheduleEvent", scheduled.get("type").asText());
        assertEquals("shop::ReminderDue", scheduled.get("event").asText(), "a scheduled event is an emission like emitEvent");
        assertEquals(3600, scheduled.get("delaySeconds").asInt());
    }

    @Test
    void inboundDoorsCarryOnlyTheSourceAndTheEvent() throws IOException {
        String json = ModelMapGraph.toJson(resource("compiled-snippet.json"));
        JsonNode inbound = MAPPER.readTree(json).get("inbound");
        assertEquals(2, inbound.size());
        assertEquals("payment-processor", inbound.get(0).get("source").asText());
        assertEquals("shop::OrderPaid", inbound.get(0).get("event").asText());
        assertEquals(2, inbound.get(0).size(), "source and event, nothing else");
        assertTrue(inbound.get(1).get("event").isNull(), "an empty event name is null (R3)");
        for (String secret : new String[] {"NPDEV_WEBHOOK_PAYMENT_PROCESSOR_SECRET", "hmac-sha256", "fieldMapping", "$.amt", "idempotency"}) {
            assertTrue(!json.contains(secret), "the graph must not carry " + secret);
        }
    }

    @Test
    void removedOrchestrationRulesAreNotProjected() throws IOException {
        String json = ModelMapGraph.toJson(resource("compiled-snippet.json"));
        assertTrue(!json.contains("OldRule") && !json.contains("reactions") && !json.contains("orchestration"),
                "DSL 3.0 removed orchestration rules; an event-triggered flow replaces them");
    }

    @Test
    void physicalNamesComeFromTheSameCallTheRuntimeMakes() throws IOException {
        // R11: an explicit tableName wins over the derived plural; a name already ending in "s" is not pluralised again;
        // a reference to a concept this model does not declare has a null refTable; a long column name is shortened exactly
        // like SqlIdentifierSupport shortens it (the runtime and the migrations use the same call).
        String longField = "averyLongFieldNameThatGoesOnAndOnPastTheSixtyThreeCharacterIdentifierLimitOfPostgres";
        String model = "{\"namespace\":\"t\",\"concepts\":["
                + "{\"name\":\"shop::Order\",\"tableName\":\"legacy_orders\",\"fields\":["
                + "{\"name\":\"orderTotal\"},{\"name\":\"" + longField + "\"},"
                + "{\"name\":\"customer\",\"referenceTarget\":\"crm::Customer\"},{\"name\":\"ghost\",\"referenceTarget\":\"nowhere::Ghost\"}]},"
                + "{\"name\":\"crm::Customer\",\"tableName\":\"\",\"fields\":[{\"name\":\"id\"}]},"
                + "{\"name\":\"Address\",\"fields\":[]}]}";
        JsonNode concepts = MAPPER.readTree(ModelMapGraph.toJson(model)).get("concepts");
        JsonNode order = concepts.get(0);
        assertEquals("legacy_orders", order.get("table").asText(), "the explicit table name wins");
        assertEquals("crm_customers", concepts.get(1).get("table").asText(), "a blank override falls back to the derived plural");
        assertEquals("address", concepts.get(2).get("table").asText(), "a name that already ends in s is not pluralised again");
        JsonNode fields = order.get("fields");
        assertEquals("order_total", fields.get(0).get("column").asText(), "camel case becomes snake case");
        assertEquals(com.npdev.dsl.v1.compiled.SqlIdentifierSupport.safeSqlIdentifier(longField), fields.get(1).get("column").asText());
        assertTrue(fields.get(1).get("column").asText().length() <= 63, "a column never passes the Postgres identifier limit");
        assertEquals("crm_customers", fields.get(2).get("refTable").asText(), "the table of the referenced concept");
        assertTrue(fields.get(3).get("refTable").isNull(), "a reference to a concept outside this model has no table to point at");
        assertTrue(fields.get(0).get("refTable").isNull(), "a plain field has no refTable");
    }

    @Test
    void aModelWithoutWiringWritesEmptyOnes() throws IOException {
        JsonNode graph = MAPPER.readTree(ModelMapGraph.toJson("{\"namespace\":\"bare\",\"flows\":[{\"name\":\"F\",\"steps\":[]}]}"));
        assertTrue(graph.get("inbound").isArray() && graph.get("inbound").isEmpty(), "inbound is always written");
        assertTrue(graph.get("flows").get(0).has("trigger") && graph.get("flows").get(0).get("trigger").isNull());
        JsonNode nothing = MAPPER.readTree(ModelMapGraph.toJson("{}"));
        assertTrue(nothing.get("inbound").isEmpty() && nothing.get("flows").isEmpty() && nothing.get("events").isEmpty());
    }

    @Test
    void theExpectedGraphAndAFreshProjectionAreValidAgainstTheSchema() throws Exception {
        java.nio.file.Path schemaFile = repoRoot().resolve("NPDevContract/schemas/model-map/npdev-model-graph.v1.schema.json");
        // the schema's $id is a bare name (not an absolute URI, which the validator insists on): give it one in memory only
        com.fasterxml.jackson.databind.node.ObjectNode schemaNode = (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(schemaFile.toFile());
        schemaNode.put("$id", "https://npdev.invalid/schemas/npdev-model-graph.v1");
        com.networknt.schema.JsonSchema schema = com.networknt.schema.JsonSchemaFactory
                .getInstance(com.networknt.schema.SpecVersion.VersionFlag.V202012).getSchema(schemaNode);
        JsonNode graph = MAPPER.readTree(ModelMapGraph.toJson(resource("compiled-snippet.json")));
        assertEquals(java.util.Set.of(), schema.validate(graph).stream().map(Object::toString).collect(java.util.stream.Collectors.toSet()));
        // a graph generated before the event view (no trigger on flows, no inbound) must stay valid
        com.fasterxml.jackson.databind.node.ObjectNode old = ((com.fasterxml.jackson.databind.node.ObjectNode) graph.deepCopy());
        old.remove("inbound");
        old.get("flows").forEach(f -> ((com.fasterxml.jackson.databind.node.ObjectNode) f).remove("trigger"));
        assertEquals(java.util.Set.of(), schema.validate(old).stream().map(Object::toString).collect(java.util.stream.Collectors.toSet()));
        // and the schema rejects a door that smuggles a secret in
        com.fasterxml.jackson.databind.node.ObjectNode bad = ((com.fasterxml.jackson.databind.node.ObjectNode) graph.deepCopy());
        ((com.fasterxml.jackson.databind.node.ObjectNode) bad.get("inbound").get(0)).put("hmacSecretEnvVar", "X");
        assertTrue(!schema.validate(bad).isEmpty());
    }

    /** The repo root, identified by CONTENTS and never by directory name (REG-144). */
    private static java.nio.file.Path repoRoot() {
        java.nio.file.Path candidate = java.nio.file.Path.of("").toAbsolutePath();
        while (candidate != null) {
            if (java.nio.file.Files.isDirectory(candidate.resolve("NPDevContract")) && java.nio.file.Files.isDirectory(candidate.resolve("NPDevGenerator"))
                    && java.nio.file.Files.isDirectory(candidate.resolve("NPDevKernel"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        throw new IllegalStateException("repo root not found from " + java.nio.file.Path.of("").toAbsolutePath());
    }

    @Test
    void perLanguageLabels() {
        ModelMapGraph.Text plain = ModelMapGraph.textOf(MAPPER.getNodeFactory().textNode("Order"), "x");
        assertEquals("Order", plain.label());
        assertEquals(0, plain.labels().size());
        ModelMapGraph.Text noDefault = ModelMapGraph.textOf(MAPPER.createObjectNode().put("pt-BR", "Pedido"), "x");
        assertEquals("Pedido", noDefault.label(), "without 'default' the first language wins");
        assertEquals("x", ModelMapGraph.textOf(null, "x").label());
        assertEquals("x", ModelMapGraph.textOf(MAPPER.getNodeFactory().textNode(""), "x").label());
    }
}
