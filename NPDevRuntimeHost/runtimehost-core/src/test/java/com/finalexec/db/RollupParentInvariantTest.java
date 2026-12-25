package com.finalexec.db;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.concepts.ConceptGatewaySemanticException;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.ConceptStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A rollup writes the parent without saving it, so the parent's rules have to be checked there: a child write that
 * would break one is refused and nothing of it stays.
 */
class RollupParentInvariantTest {

    static final String MODEL = """
        {
          "dslVersion": "3.0.0", "namespace": "demo.rollup.rules", "version": "1.0",
          "concepts": [
            { "name": "Request", "fields": [
                { "name": "id", "type": "uuid", "id": true, "required": true },
                { "name": "status", "type": "string" },
                { "name": "total", "type": "decimal" },
                { "name": "lineCount", "type": "integer" } ],
              "rollups": [
                { "field": "total", "from": "Line", "via": "requestId", "fn": "sum", "of": "amount" },
                { "field": "lineCount", "from": "Line", "via": "requestId" } ],
              "invariants": [
                { "name": "LargeNeedsDraft", "expr": "status != 'Ordered' || total <= 5000" },
                { "name": "OrderedHasALine", "expr": "status != 'Ordered' || coalesce(lineCount, 0) >= 1" } ] },
            { "name": "Line", "fields": [
                { "name": "id", "type": "uuid", "id": true, "required": true },
                { "name": "requestId", "type": "reference", "reference": { "target": "Request" } },
                { "name": "amount", "type": "decimal" } ] }
          ]
        }
        """;

    private static final String REQUEST = "11111111-1111-1111-1111-111111111111";
    private static final String DRAFT = "22222222-2222-2222-2222-222222222222";
    private static final String FIRST = "33333333-3333-3333-3333-333333333333";
    private static final String BIG = "44444444-4444-4444-4444-444444444444";

    ConceptStore store;

    /** The in-process store; {@code JdbcRollupParentInvariantTest} runs the same cases on a database. */
    ConceptStore newStore(CompiledModel model) throws Exception {
        return new RollupConceptStoreDecorator(new InMemoryConceptStore(model), () -> model);
    }

    @BeforeEach
    void setUp() throws Exception {
        store = newStore(compile());
        save("Request", REQUEST, Map.of("status", "Draft"));
        save("Request", DRAFT, Map.of("status", "Draft"));
        save("Line", FIRST, Map.of("requestId", REQUEST, "amount", 20));
        save("Request", REQUEST, Map.of("status", "Ordered"));
    }

    static CompiledModel compile() throws Exception {
        return new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
    }

    private ConceptRecord save(String concept, String id, Map<String, Object> data) {
        Map<String, Object> withId = new LinkedHashMap<>(data);
        withId.put("id", id);
        return store.save(new ConceptRecord(concept, id, "default", withId));
    }

    private Object request(String field) {
        return store.findById("default", "Request", REQUEST).orElseThrow().data().get(field);
    }

    private boolean stored(String line) {
        return store.findById("default", "Line", line).isPresent();
    }

    private static int number(Object value) {
        return new java.math.BigDecimal(String.valueOf(value)).intValueExact();
    }

    @Test
    void aChildThatWouldBreakAParentRuleIsRefusedAndNothingStays() {
        ConceptGatewaySemanticException refused = assertThrows(ConceptGatewaySemanticException.class,
                () -> save("Line", BIG, Map.of("requestId", REQUEST, "amount", 90000)));

        assertEquals("CONCEPT_INVARIANT_REJECTED", refused.code());
        assertFalse(stored(BIG), "the refused line must not stay");
        assertEquals(20, number(request("total")));
        assertEquals(1, number(request("lineCount")));
    }

    @Test
    void changingAChildSoThatAParentRuleBreaksIsRefused() {
        assertThrows(ConceptGatewaySemanticException.class,
                () -> save("Line", FIRST, Map.of("requestId", REQUEST, "amount", 6000)));

        assertEquals(20, number(store.findById("default", "Line", FIRST).orElseThrow().data().get("amount")));
        assertEquals(20, number(request("total")));
    }

    @Test
    void deletingOrMovingTheLastChildIsRefused() {
        assertThrows(ConceptGatewaySemanticException.class, () -> store.deleteById("default", "Line", FIRST));
        assertTrue(stored(FIRST));
        assertEquals(1, number(request("lineCount")));

        assertThrows(ConceptGatewaySemanticException.class,
                () -> save("Line", FIRST, Map.of("requestId", DRAFT, "amount", 20)));
        assertEquals(REQUEST, String.valueOf(
                store.findById("default", "Line", FIRST).orElseThrow().data().get("requestId")));
        assertEquals(1, number(request("lineCount")));
    }

    @Test
    void aChildThatKeepsTheParentRulesIsAccepted() {
        save("Line", BIG, Map.of("requestId", REQUEST, "amount", 4000));
        assertEquals(4020, number(request("total")));
        store.deleteById("default", "Line", FIRST);
        assertEquals(4000, number(request("total")));

        // The same big amount on a request the rule does not limit.
        save("Line", FIRST, Map.of("requestId", DRAFT, "amount", 90000));
        assertEquals(90000, number(store.findById("default", "Request", DRAFT).orElseThrow().data().get("total")));
    }
}
