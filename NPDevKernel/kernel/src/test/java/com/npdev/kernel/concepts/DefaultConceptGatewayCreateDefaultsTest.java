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
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A create is judged by {@code access.write} on the row it will be: the concept's own defaults fill what the caller
 * left blank ({@code $user.id} as the caller), as the generated REST create does. What the caller sent is judged as
 * sent, and an update is judged as before.
 */
class DefaultConceptGatewayCreateDefaultsTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"createdefaults.test","version":"1.0","concepts":[
              {"name":"Claim","access":{"write":"ownerId == $user.id"},"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"ownerId","type":"string","defaultExpression":"$user.id"},
                {"name":"note","type":"string","access":{"write":"ownerId == $user.id"}}]},
              {"name":"Draft","access":{"write":"ownerId == $user.id && status == 'DRAFT' && kind == 'normal'"},
               "lifecycle":{"statusField":"status","states":[{"value":"DRAFT","initial":true},{"value":"SENT","terminal":true}],
                 "transitions":[{"from":"DRAFT","to":"SENT"}]},
               "fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"ownerId","type":"string","defaultExpression":"$user.id"},
                {"name":"kind","type":"string","default":"normal"},
                {"name":"status","type":"enum","enumValues":["DRAFT","SENT"]}]},
              {"name":"Memo","access":{"write":"ownerId == $user.id"},"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"claimId","type":"reference","reference":{"target":"Claim"}},
                {"name":"ownerId","type":"string","defaultExpression":"parentField('claimId','ownerId')"}]},
              {"name":"Note","access":{"write":"visibility != 'public' || $user.roles.contains('ADMIN')"},"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"title","type":"string"},
                {"name":"visibility","type":"string","default":"public"}]},
              {"name":"Item","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"title","type":"string"},
                {"name":"priority","type":"string","default":"normal"}]},
              {"name":"Ticket","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"title","type":"string"},
                {"name":"priority","type":"string","default":"normal",
                 "access":{"write":"$user.roles.contains('ADMIN')"}},
                {"name":"code","type":"string","defaultExpression":"$user.id",
                 "access":{"write":"$user.roles.contains('ADMIN')"}}]},
              {"name":"Tag","access":{"write":"ownerKey == $user.id"},"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"ownerId","type":"string","defaultExpression":"$user.id"},
                {"name":"ownerKey","type":"string","derivedExpression":"ownerId"}]}]}""";

    private static final String TENANT = "tenant-a";
    private static final ExecutionContext ALICE = ExecutionContext.of(TENANT, "alice");
    private static final ExecutionContext BOB = ExecutionContext.of(TENANT, "bob");
    private static final ExecutionContext NOBODY =
            new ExecutionContext(TENANT, "anonymous", Map.of(), Set.of("USER"));

    private InMemoryConceptStore store;
    private DefaultConceptGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        CompiledModel model = new ModelCompiler().compile(
                new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        store = new InMemoryConceptStore(model);
        gateway = DefaultConceptGateway.governedBy(store, model);
    }

    private static Map<String, Object> data(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    private ConceptRecord save(String concept, String id, Map<String, Object> data, ExecutionContext context) {
        data.put("id", id);
        return gateway.save(new ConceptWriteRequest(concept, id, TENANT, data), context);
    }

    private Object stored(String concept, String id, String field) {
        return store.findById(TENANT, concept, id).orElseThrow().data().get(field);
    }

    private static void refused(Runnable write) {
        assertEquals("ROW_SCOPE_DENIED",
                assertThrows(ConceptGatewayAccessDeniedException.class, write::run).code());
    }

    @Test
    void aBlankOwnerIsTheCallerOnEveryCreateCheck() {
        int n = 0;
        for (Map<String, Object> blank : java.util.List.of(
                data(), data("ownerId", null), data("ownerId", ""), data("ownerId", "  "))) {
            String id = "c" + n++;
            save("Claim", id, new LinkedHashMap<>(blank), ALICE);
            assertEquals("alice", stored("Claim", id, "ownerId"), "sent: " + blank);
            assertDoesNotThrow(() -> gateway.authorizeFlowWrite("Claim", null, blank, false, ALICE), "flow " + blank);
            assertDoesNotThrow(() -> gateway.authorizeFlowInsert("Claim", blank, ALICE), "flow skip " + blank);
            Map<String, Object> withId = new LinkedHashMap<>(blank);
            withId.put("id", "x");
            assertDoesNotThrow(() -> gateway.authorizeCreate(
                    new ConceptWriteRequest("Claim", "x", TENANT, withId), ALICE), "validate-only " + blank);
        }
        assertDoesNotThrow(() -> save("Claim", "n1", data("note", "hi"), ALICE),
                "a field rule that reads the owner sees the owner the row will have");
    }

    @Test
    void anotherPersonsLoginIsStillRefused() {
        refused(() -> save("Claim", "c1", data("ownerId", "bob"), ALICE));
        refused(() -> gateway.authorizeFlowWrite("Claim", null, data("ownerId", "bob"), false, ALICE));
        refused(() -> gateway.authorizeFlowInsert("Claim", data("ownerId", "bob"), ALICE));
        refused(() -> gateway.authorizeCreate(
                new ConceptWriteRequest("Claim", "x", TENANT, data("ownerId", "bob")), ALICE));
        assertTrue(store.findAll(TENANT, "Claim").isEmpty());
    }

    @Test
    void nobodySignedInGetsNoOwner() {
        refused(() -> save("Claim", "c1", data(), NOBODY));
        refused(() -> gateway.authorizeFlowWrite("Claim", null, data(), false, NOBODY));
        assertTrue(store.findAll(TENANT, "Claim").isEmpty());
    }

    @Test
    void anUpdateThatBlanksTheOwnerIsStillRefused() {
        save("Claim", "c1", data(), ALICE);

        for (Object blank : new Object[] {null, ""}) {
            refused(() -> save("Claim", "c1", data("ownerId", blank), ALICE));
            refused(() -> save("Claim", "c1", data("ownerId", blank), BOB));
            refused(() -> gateway.authorizeFlowWrite("Claim", "c1", data("ownerId", blank), true, ALICE));
            refused(() -> gateway.authorizeFlowWrite("Claim", "c1", data("ownerId", blank), false, BOB));
        }
        refused(() -> gateway.authorizeFlowWrite("Claim", "c1", data("note", "mine now"), true, BOB));
        assertEquals("alice", stored("Claim", "c1", "ownerId"));

        // a row nobody owns is not handed to whoever saves it next
        store.save(new ConceptRecord("Claim", "c2", TENANT, data("id", "c2")));
        refused(() -> save("Claim", "c2", data(), BOB));
        refused(() -> gateway.authorizeFlowWrite("Claim", "c2", data(), false, BOB));
    }

    @Test
    void literalDefaultsAndTheInitialStateAreThereWhenTheRuleIsAsked() {
        save("Draft", "d1", data(), ALICE);
        assertEquals("normal", stored("Draft", "d1", "kind"));
        assertEquals("DRAFT", stored("Draft", "d1", "status"));
        assertDoesNotThrow(() -> gateway.authorizeFlowWrite("Draft", null, data("status", ""), false, ALICE));

        refused(() -> save("Draft", "d2", data("kind", "other"), ALICE));
        refused(() -> save("Draft", "d3", data("status", "SENT"), ALICE));
        // a blank text is replaced by the default on the way to the store, so the default is what is judged
        save("Draft", "d4", data("kind", ""), ALICE);
        assertEquals("normal", stored("Draft", "d4", "kind"));
    }

    @Test
    void anEmptyTextDoesNotStoreADefaultTheRuleRefuses() {
        for (String blank : new String[] {"", "  "}) {
            refused(() -> save("Note", "x", data("visibility", blank), ALICE));
            refused(() -> gateway.authorizeFlowWrite("Note", null, data("visibility", blank), false, ALICE));
            refused(() -> gateway.authorizeFlowInsert("Note", data("visibility", blank), ALICE));
            refused(() -> gateway.authorizeCreate(
                    new ConceptWriteRequest("Note", "x", TENANT, data("id", "x", "visibility", blank)), ALICE));
        }
        assertTrue(store.findAll(TENANT, "Note").isEmpty());

        save("Note", "a1", data("visibility", ""), new ExecutionContext(TENANT, "carol", Map.of(), Set.of("ADMIN")));
        assertEquals("public", stored("Note", "a1", "visibility"));
        save("Note", "n1", data("visibility", "private"), ALICE);
        assertEquals("private", stored("Note", "n1", "visibility"));
    }

    @Test
    void anUpdateDoesNotStoreADefaultTheRuleRefuses() {
        save("Note", "n1", data("visibility", "private"), ALICE);

        // emptied: the write would put the default "public" in the row
        refused(() -> save("Note", "n1", data("visibility", "", "title", "t"), ALICE));
        refused(() -> gateway.authorizeFlowWrite("Note", "n1", data("visibility", ""), true, ALICE));
        assertEquals("private", stored("Note", "n1", "visibility"));

        save("Note", "n1", data("visibility", "private", "title", "t"), ALICE);
        assertEquals("t", stored("Note", "n1", "title"));
        assertDoesNotThrow(() -> gateway.authorizeFlowWrite("Note", "n1", data("title", "u"), true, ALICE));
    }

    @Test
    void anUpdateThatLeavesADefaultedFieldOutKeepsTheStoredValue() {
        save("Item", "i1", data("priority", "high"), ALICE);
        save("Item", "i1", data("title", "t"), ALICE);
        assertEquals("high", stored("Item", "i1", "priority"));

        // sent empty, it still asks for the default
        save("Item", "i1", data("priority", ""), ALICE);
        assertEquals("normal", stored("Item", "i1", "priority"));

        // nothing stored, nothing to keep: the default fills it
        store.save(new ConceptRecord("Item", "i2", TENANT, data("id", "i2")));
        save("Item", "i2", data("title", "t"), ALICE);
        assertEquals("normal", stored("Item", "i2", "priority"));
    }

    @Test
    void anEmptyTextAlreadyStoredIsNeitherFilledNorJudged() {
        store.save(new ConceptRecord("Ticket", "t1", TENANT, data("id", "t1", "priority", "", "code", "")));

        // somebody who may not write these fields changes another one: the empty values are sent back, or left out
        save("Ticket", "t1", data("title", "a", "priority", "", "code", ""), ALICE);
        save("Ticket", "t1", data("title", "b"), ALICE);
        assertEquals("", stored("Ticket", "t1", "priority"));
        assertEquals("", stored("Ticket", "t1", "code"));
        assertEquals("b", stored("Ticket", "t1", "title"));

        // a flow's update: judged and handed to the write as it is stored
        Map<String, Object> resent = data("id", "t1", "title", "c", "priority", "", "code", "");
        assertDoesNotThrow(() -> gateway.authorizeFlowWrite("Ticket", "t1", resent, true, ALICE));
        FlowWritePreview next =
                gateway.previewFlowWrite("Ticket", resent, true, TENANT, ALICE, ALICE).orElseThrow();
        assertEquals("", next.row().get("priority"));
        assertEquals("", next.payload().get("priority"));
        FlowWritePreview leftOut = gateway.previewFlowWrite(
                "Ticket", data("id", "t1", "title", "d"), true, TENANT, ALICE, ALICE).orElseThrow();
        assertEquals("", leftOut.row().get("priority"));
        assertTrue(!leftOut.payload().containsKey("priority"));
    }

    @Test
    void anEmptyValueSentBackAsNullStaysEmpty() {
        store.save(new ConceptRecord("Ticket", "t1", TENANT, data("id", "t1", "priority", null, "code", null)));

        save("Ticket", "t1", data("title", "a", "priority", null, "code", null), ALICE);

        assertEquals(null, stored("Ticket", "t1", "priority"));
        assertEquals(null, stored("Ticket", "t1", "code"));
    }

    @Test
    void anEmptyTextOverAnotherValueIsTheDefaultAndIsJudged() {
        store.save(new ConceptRecord("Ticket", "t1", TENANT, data("id", "t1", "priority", "high")));

        assertEquals("FIELD_SCOPE_DENIED", assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> save("Ticket", "t1", data("priority", ""), ALICE)).code());
        assertEquals("high", stored("Ticket", "t1", "priority"));
    }

    @Test
    void aParentDefaultIsJudgedOnTheValueItCopies() {
        save("Claim", "mine", data(), ALICE);
        save("Claim", "theirs", data(), BOB);

        save("Memo", "m1", data("claimId", "mine"), ALICE);
        assertEquals("alice", stored("Memo", "m1", "ownerId"));

        refused(() -> save("Memo", "m2", data("claimId", "theirs"), ALICE));
        refused(() -> gateway.authorizeFlowWrite("Memo", null, data("claimId", "theirs"), false, ALICE));
        refused(() -> save("Memo", "m3", data(), ALICE));
    }

    @Test
    void aDerivedValueSentByTheCallerDoesNotAnswerTheRule() {
        save("Tag", "t1", data(), ALICE);
        assertEquals("alice", stored("Tag", "t1", "ownerKey"));

        refused(() -> save("Tag", "t2", data("ownerId", "bob", "ownerKey", "alice"), ALICE));
        refused(() -> gateway.authorizeFlowWrite(
                "Tag", null, data("ownerId", "bob", "ownerKey", "alice"), false, ALICE));
    }
}
