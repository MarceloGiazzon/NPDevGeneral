package com.npdev.kernel.concepts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An owned composition child with no rule of its own follows its parent's: who may not read the parent row does not read
 * its lines, and who may not write it neither writes, moves nor removes them. A rule the child declares is its own, and a
 * referenced collection is not part of the parent.
 */
class DefaultConceptGatewayOwnedChildPrivacyTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"ownedchild.test","version":"1.0","concepts":[
              {"name":"Basket","access":{"read":"ownerId == $user.id || $user.roles.contains('ADMIN')",
                                          "write":"ownerId == $user.id || $user.roles.contains('ADMIN')"},
               "composition":{"collections":[
                  {"name":"lines","concept":"BasketLine","childField":"basketId","ownership":"owned",
                   "collections":[{"name":"notes","concept":"LineNote","childField":"lineId","ownership":"owned"}]},
                  {"name":"tags","concept":"BasketTag","childField":"basketId","ownership":"owned"},
                  {"name":"suggestions","concept":"Suggestion","childField":"basketId","ownership":"referenced"}]},
               "fields":[
                 {"name":"id","type":"string","id":true,"required":true},
                 {"name":"ownerId","type":"string"}]},
              {"name":"BasketLine","fields":[
                 {"name":"id","type":"string","id":true,"required":true},
                 {"name":"basketId","type":"reference","reference":{"target":"Basket"}},
                 {"name":"what","type":"string"}]},
              {"name":"LineNote","fields":[
                 {"name":"id","type":"string","id":true,"required":true},
                 {"name":"lineId","type":"reference","reference":{"target":"BasketLine"}},
                 {"name":"what","type":"string"}]},
              {"name":"BasketTag","access":{"read":"true"},"fields":[
                 {"name":"id","type":"string","id":true,"required":true},
                 {"name":"basketId","type":"reference","reference":{"target":"Basket"}},
                 {"name":"what","type":"string"}]},
              {"name":"Suggestion","fields":[
                 {"name":"id","type":"string","id":true,"required":true},
                 {"name":"basketId","type":"reference","reference":{"target":"Basket"}},
                 {"name":"what","type":"string"}]}]}""";

    private static final String TENANT = "tenant-a";
    private static final ExecutionContext ALICE = ExecutionContext.of(TENANT, "alice");
    private static final ExecutionContext BOB = ExecutionContext.of(TENANT, "bob");
    private static final ExecutionContext ADMIN = new ExecutionContext(TENANT, "ada", Map.of(), Set.of("ADMIN"));

    private DefaultConceptGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        CompiledModel model = new ModelCompiler().compile(
                new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        InMemoryConceptStore store = new InMemoryConceptStore(model);
        gateway = DefaultConceptGateway.governedBy(store, model);
        seed(store, "Basket", "a", "ownerId", "alice");
        seed(store, "Basket", "b", "ownerId", "bob");
        seed(store, "BasketLine", "la", "basketId", "a");
        seed(store, "BasketLine", "lb", "basketId", "b");
        seed(store, "LineNote", "na", "lineId", "la");
        seed(store, "BasketTag", "ta", "basketId", "a");
        seed(store, "Suggestion", "sa", "basketId", "a");
    }

    private static void seed(InMemoryConceptStore store, String concept, String id, String field, String value) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put(field, value);
        store.save(new ConceptRecord(concept, id, TENANT, data));
    }

    private List<String> ids(String concept, ExecutionContext context) {
        return gateway.query(new ConceptQueryRequest(concept, TENANT, new ConceptQuery(List.of(), List.of(), 0, 50)),
                context).items().stream().map(ConceptRecord::id).sorted().toList();
    }

    private void write(String concept, String id, ExecutionContext context, String field, String value) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put(field, value);
        gateway.save(new ConceptWriteRequest(concept, id, TENANT, data), context);
    }

    @Test
    void anotherPersonDoesNotReadTheLinesOrTheLinesLines() {
        assertEquals(List.of("lb"), ids("BasketLine", BOB));
        assertEquals(List.of("la"), ids("BasketLine", ALICE));
        assertEquals(List.of("la", "lb"), ids("BasketLine", ADMIN));
        assertEquals(List.of(), ids("LineNote", BOB));
        assertEquals(List.of("na"), ids("LineNote", ALICE));
        assertEquals(java.util.Optional.empty(),
                gateway.read(new ConceptReadRequest("BasketLine", "la", TENANT), BOB));
    }

    @Test
    void anotherPersonDoesNotWriteMoveOrRemoveThem() {
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> write("BasketLine", "la", BOB, "what", "mine"));
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> write("BasketLine", "la", BOB, "basketId", "b"));
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> write("BasketLine", "new", BOB, "basketId", "a"));
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> write("LineNote", "na", BOB, "what", "mine"));
        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> gateway.delete(new ConceptReadRequest("BasketLine", "la", TENANT), BOB));
        assertEquals(List.of("la"), ids("BasketLine", ALICE));
    }

    @Test
    void theOwnerAndTheAdministratorDo() {
        assertDoesNotThrow(() -> write("BasketLine", "la", ALICE, "what", "bread"));
        assertDoesNotThrow(() -> write("BasketLine", "new", ALICE, "basketId", "a"));
        assertDoesNotThrow(() -> write("BasketLine", "la", ADMIN, "basketId", "b"));
        assertDoesNotThrow(() -> gateway.delete(new ConceptReadRequest("BasketLine", "new", TENANT), ALICE));
    }

    @Test
    void aMemberCountsOnlyTheLinesTheyMayRead() {
        ConceptAggregateResult count = gateway.aggregate(new ConceptAggregateRequest("BasketLine", TENANT,
                new ConceptAggregateQuery(List.of(), List.of(),
                        List.of(new ConceptAggregateQuery.AggregateFunction("total", "count", null)),
                        List.of(), List.of(), null)), BOB);
        assertEquals("1", String.valueOf(count.rows().get(0).get("total")));
    }

    @Test
    void theChildsOwnRuleAndAReferencedCollectionStayAsDeclared() {
        assertEquals(List.of("ta"), ids("BasketTag", BOB));
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> write("BasketTag", "ta", BOB, "what", "mine"));
        assertEquals(List.of("sa"), ids("Suggestion", BOB));
        assertDoesNotThrow(() -> write("Suggestion", "sa", BOB, "what", "milk"));
    }
}
