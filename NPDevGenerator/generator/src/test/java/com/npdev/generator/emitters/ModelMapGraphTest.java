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
