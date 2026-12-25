package com.npdev.kernel.concepts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.procedures.DefaultProcedureExecutor;
import com.npdev.kernel.procedures.ProcedureDefinition;
import com.npdev.kernel.procedures.ProcedureExecutionResult;
import com.npdev.kernel.procedures.ProcedureStep;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The write rules must judge the row that is written: under whatever spelling the caller names its fields and its id
 * (the record store takes {@code SALARY} and {@code owner_id} for the same columns), and never a row the caller could
 * not know was there (a soft-deleted one with the same id).
 */
class DefaultConceptGatewayWrittenRowIsJudgedTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"judged.test","version":"1.0","concepts":[
              {"name":"Ticket","softDelete":true,"access":{"write":"ownerId == $user.id"},"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"ownerId","type":"string"},
                {"name":"note","type":"string"},
                {"name":"salary","type":"integer","access":{"write":"$user.id == 'manager'"}},
                {"name":"status","type":"string"}],
               "lifecycle":{"statusField":"status",
                "states":[{"value":"NEW","label":"New","initial":true},{"value":"DONE","label":"Done","terminal":true}],
                "transitions":[{"from":"NEW","to":"DONE","event":"finish","actionLabel":"Finish"}]}}]}""";

    private static final ExecutionContext ALICE = ExecutionContext.of("tenant-a", "alice");
    private static final ExecutionContext BOB = ExecutionContext.of("tenant-a", "bob");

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

    private ConceptRecord save(ExecutionContext who, Object... pairs) {
        Map<String, Object> data = data(pairs);
        return gateway.save(new ConceptWriteRequest("Ticket", String.valueOf(data.get("id")), null, data), who);
    }

    private Map<String, Object> stored(String id) {
        return store.findById("tenant-a", "Ticket", id).orElseThrow().data();
    }

    private static String refusal(org.junit.jupiter.api.function.Executable write) {
        return assertThrows(ConceptGatewayAccessDeniedException.class, write).code();
    }

    @Test
    void saveJudgesAProtectedFieldUnderEverySpellingTheStoreTakesForIt() {
        save(ALICE, "id", "T1", "ownerId", "alice", "note", "first");

        // U+00E9 and U+212A: the store drops a non-ASCII letter from a column name, so both name the column "salary".
        for (String spelling : List.of("salary", "SALARY", "Salary", "_salary", "salary\u00e9", "salary\u212a")) {
            assertEquals("FIELD_SCOPE_DENIED",
                    refusal(() -> save(ALICE, "id", "T1", "ownerId", "alice", spelling, 9000)), spelling);
            assertEquals("FIELD_SCOPE_DENIED",
                    refusal(() -> save(ALICE, "id", "T2", "ownerId", "alice", spelling, 9000)), spelling + " on a create");
            assertEquals("FIELD_SCOPE_DENIED", refusal(() -> gateway.authorizeCreate(new ConceptWriteRequest(
                    "Ticket", "T3", null, data("id", "T3", "ownerId", "alice", spelling, 9000)), ALICE)), spelling);
        }
    }

    @Test
    void saveJudgesTheRowRuleUnderAnotherSpellingAndStoresTheDeclaredName() {
        save(ALICE, "id", "T1", "owner_id", "alice", "note", "mine");

        assertEquals("alice", stored("T1").get("ownerId"));
        assertFalse(stored("T1").containsKey("owner_id"), "one field, one key");
        assertEquals("ROW_SCOPE_DENIED", refusal(() -> save(ALICE, "id", "T1", "OWNER_ID", "bob")));
        assertEquals("ROW_SCOPE_DENIED", refusal(() -> save(BOB, "id", "T1", "OWNER_ID", "bob")));
    }

    @Test
    void theLifecycleIsNotSkippedByAnotherSpellingOfTheStatusField() {
        save(ALICE, "id", "T1", "ownerId", "alice", "status", "NEW");

        for (String spelling : List.of("status", "STATUS")) {
            assertEquals("CONCEPT_LIFECYCLE_STATE_INVALID", assertThrows(ConceptGatewaySemanticException.class,
                    () -> save(ALICE, "id", "T1", "ownerId", "alice", spelling, "NOWHERE")).code(), spelling);
        }
    }

    @Test
    void aMergedMapThatStillHoldsTheStoredSpellingIsNotRefused() {
        // The shape an in-process store kept from an older write, then read, patched and saved by a procedure step.
        store.save(new ConceptRecord("Ticket", "T1", "tenant-a",
                data("id", "T1", "ownerId", "alice", "NOTE", "old", "status", "NEW")));

        ProcedureExecutionResult patched = patch(ALICE, "T1", Map.of("note", "new"));

        assertTrue(patched.ok(), patched.failureMessage());
        assertEquals("new", stored("T1").get("note"));
        assertFalse(stored("T1").containsKey("NOTE"));
    }

    @Test
    void aPatchThatSpellsTheFieldAnotherWayIsTheChangeAndIsJudged() {
        save(ALICE, "id", "T1", "ownerId", "alice", "note", "old");

        ProcedureExecutionResult note = patch(ALICE, "T1", Map.of("NOTE", "new"));
        assertTrue(note.ok(), note.failureMessage());
        assertEquals("new", stored("T1").get("note"));

        assertFalse(succeeds(() -> patch(ALICE, "T1", Map.of("owner_id", "bob"))), "she may not give the row away");
        assertEquals("alice", stored("T1").get("ownerId"));
    }

    @Test
    void twoNewValuesForOneFieldAreRefused() {
        save(ALICE, "id", "T1", "ownerId", "alice", "note", "old");

        assertEquals("FIELD_NAMED_TWICE",
                refusal(() -> save(ALICE, "id", "T1", "ownerId", "alice", "note", "a", "NOTE", "b")));
        // The answer to who may not write the row does not depend on whether "a" is the stored value.
        assertEquals("ROW_SCOPE_DENIED",
                refusal(() -> save(BOB, "id", "T1", "ownerId", "alice", "note", "a", "NOTE", "b")));
        assertEquals("ROW_SCOPE_DENIED",
                refusal(() -> save(BOB, "id", "T1", "ownerId", "alice", "note", "old", "NOTE", "b")));
    }

    private ProcedureExecutionResult patch(ExecutionContext who, String id, Map<String, Object> set) {
        return new DefaultProcedureExecutor(gateway).execute(new ProcedureDefinition("Patch",
                List.of(ProcedureStep.patchConcept("patch", "Ticket", "$input.id", set, "patched"))), Map.of("id", id), who);
    }

    private static boolean succeeds(java.util.function.Supplier<ProcedureExecutionResult> patch) {
        try {
            return patch.get().ok();
        } catch (ConceptGatewayAccessDeniedException denied) {
            return false;
        }
    }

    @Test
    void aSoftDeletedRowIsNotOverwrittenBySavingItsId() {
        save(ALICE, "id", "T1", "ownerId", "alice", "note", "hers");
        gateway.delete(new ConceptReadRequest("Ticket", "T1", null), ALICE);

        assertThrows(ConceptStoreUniqueViolationException.class,
                () -> save(BOB, "id", "T1", "ownerId", "bob", "note", "taken"));

        assertTrue(store.findById("tenant-a", "Ticket", "T1").isEmpty(), "it stays deleted");
        assertEquals("hers", store.findDeletedById("tenant-a", "Ticket", "T1").orElseThrow().data().get("note"));
    }

    @Test
    void aCallerWhoMayNotWriteTheRowLearnsNothingAboutADeletedOne() {
        save(ALICE, "id", "T1", "ownerId", "alice");
        gateway.delete(new ConceptReadRequest("Ticket", "T1", null), ALICE);

        assertEquals("ROW_SCOPE_DENIED", refusal(() -> save(BOB, "id", "T1", "ownerId", "alice")));
    }

    @Test
    void seedingAgainAfterARowWasDeletedStillWorks() {
        ExecutionContext seeding = ExecutionContext.seeding("tenant-a");
        save(seeding, "id", "T1", "ownerId", "alice");
        gateway.delete(new ConceptReadRequest("Ticket", "T1", null), ALICE);

        assertDoesNotThrow(() -> save(seeding, "id", "T1", "ownerId", "alice"));
    }

    @Test
    void aFlowWriteIsJudgedOnTheRowTheAdapterWillWrite() {
        save(ALICE, "id", "T1", "ownerId", "alice", "note", "hers");

        // The adapters take the id from "id", else "ticketId". A blank "id" makes them mint a new row, and they know no
        // other spelling of the alias, so each of these is a new row without an owner, not a change of hers.
        for (Map<String, Object> payload : List.of(
                data("id", "", "ticketId", "T1", "note", "x"),
                data("id", "  ", "note", "x"),
                data("ticket_id", "T1", "note", "x"))) {
            assertEquals("ROW_SCOPE_DENIED",
                    refusal(() -> gateway.authorizeFlowWrite("Ticket", null, payload, false, ALICE)), payload.toString());
        }
        assertDoesNotThrow(() -> gateway.authorizeFlowWrite("Ticket", null, data("ticketId", "T1", "note", "x"), false, ALICE));
        assertEquals("ROW_SCOPE_DENIED", refusal(() -> gateway.authorizeFlowWrite(
                "Ticket", null, data("ticketId", "T1", "ownerId", "bob"), false, BOB)));
    }
}
