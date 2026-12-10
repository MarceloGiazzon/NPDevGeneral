package com.npdev.generator.provenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.generator.api.GeneratorFacade;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * "What a concept becomes": a real generation of two concepts (Order points at Customer) and one query, through the
 * facade, so the trace is built from the provenance index and semantic graph the run actually wrote.
 */
class ConceptTraceEmitterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String MODEL = """
            {
              "namespace": "trace.test",
              "dslVersion": "3.0.0",
              "version": "1.0",
              "concepts": [
                { "name": "Customer", "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true },
                  { "name": "name", "type": "string", "required": true } ] },
                { "name": "Order", "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true },
                  { "name": "code", "type": "string", "required": true },
                  { "name": "customerId", "type": "reference", "reference": { "target": "Customer", "displayField": "name" } } ] }
              ],
              "queries": [ { "name": "OrdersByCode", "concept": "Order", "where": "code == 'A'" } ]
            }
            """;

    private static Path generate() throws Exception {
        Path model = Files.createTempFile("npdev-trace-model-", ".json");
        Files.writeString(model, MODEL, StandardCharsets.UTF_8);
        CompiledModel compiled = new ModelCompiler().compile(new JsonModelParser().parse(model));
        Path out = Files.createTempDirectory("npdev-trace-");
        Path migrations = Files.createTempDirectory("npdev-trace-migrations-");
        new GeneratorFacade(new TemplateEngine("npdev-templates/"), new GeneratedSourceWriter(out, new RegenerationPolicy()))
                .generate(compiled, out, migrations, model);
        return out;
    }

    private static JsonNode concept(JsonNode root, String name) {
        for (JsonNode c : root.path("concepts")) {
            if (name.equals(c.path("name").asText())) {
                return c;
            }
        }
        throw new AssertionError(name + " not in the trace");
    }

    private static List<String> texts(JsonNode array, String field) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.path(field).asText()));
        return out;
    }

    @Test
    void everyConceptGetsItsRoutesFilesAndUsers() throws Exception {
        Path out = generate();
        JsonNode root = MAPPER.readTree(out.resolve(ConceptTraceEmitter.RELATIVE_PATH).toFile());
        assertEquals("npdev-concept-trace.v1", root.path("schemaVersion").asText());
        assertEquals(List.of("Customer", "Order"), texts(root.path("concepts"), "name"), "every concept, sorted");

        JsonNode order = concept(root, "Order");
        List<String> routes = texts(order.path("routes"), "path");
        assertTrue(routes.contains("/api/concepts/orders"), "the generic records API: " + routes);
        assertTrue(routes.stream().anyMatch(r -> r.equals("/api/orders")), "the per-entity API, since a controller was generated: " + routes);

        JsonNode provenance = MAPPER.readTree(out.resolve(ProvenanceIndexEmitter.RELATIVE_PATH).toFile());
        assertEquals(provenance.path("specNodes").path("Order").path("artifacts").size(), order.path("artifacts").size(),
                "every artifact the provenance index lists, no more, no less");
        for (JsonNode artifact : order.path("artifacts")) {
            String path = artifact.path("path").asText();
            assertTrue(Files.isRegularFile(out.resolve(path)), "a listed file exists: " + path);
            assertFalse(artifact.path("madeBy").asText().isEmpty(), "every artifact names the step that wrote it: " + path);
            assertTrue(artifact.path("digest").asText().startsWith("sha256:"), path);
        }

        List<String> customerUsers = new ArrayList<>();
        concept(root, "Customer").path("usedBy").forEach(u -> customerUsers.add(u.path("fromKind").asText() + ":" + u.path("from").asText()));
        assertTrue(customerUsers.contains("concept:Order"), "Order references Customer: " + customerUsers);
        List<String> orderUsers = new ArrayList<>();
        order.path("usedBy").forEach(u -> orderUsers.add(u.path("fromKind").asText() + ":" + u.path("from").asText()));
        assertTrue(orderUsers.contains("query:OrdersByCode"), "the query reads Order: " + orderUsers);
        assertFalse(orderUsers.contains("concept:Order"), "a concept never lists itself as its own user");
    }

    @Test
    void twoGenerationsAreByteIdentical() throws Exception {
        assertArrayEquals(Files.readAllBytes(generate().resolve(ConceptTraceEmitter.RELATIVE_PATH)),
                Files.readAllBytes(generate().resolve(ConceptTraceEmitter.RELATIVE_PATH)));
    }

    @Test
    void madeByNamesTheStepFromThePathAndNeverGuesses() {
        assertEquals("EntityEmitter", ConceptTraceEmitter.madeBy("src/main/java/com/npdev/generated/entities/Order.java"));
        assertEquals("ControllerEmitter", ConceptTraceEmitter.madeBy("src/main/java/com/npdev/generated/controllers/OrderController.java"));
        assertEquals("SchemaRealizationEmitter", ConceptTraceEmitter.madeBy("src/main/resources/db/schema-realization/V1__npdev_schema_realization.sql"));
        assertEquals("BusinessUiEmitter", ConceptTraceEmitter.madeBy("src/main/resources/static/npdev-business-ui/generated-ui-manifest.json"));
        assertEquals("", ConceptTraceEmitter.madeBy("somewhere/else.txt"));
    }
}
