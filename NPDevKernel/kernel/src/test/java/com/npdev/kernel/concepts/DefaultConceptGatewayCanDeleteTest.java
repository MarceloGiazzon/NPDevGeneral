package com.npdev.kernel.concepts;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledConceptAccess;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-366: {@link ConceptGateway#canDelete} is the dry run of the delete gates, for a screen that wants to hide a Delete
 * button the server would refuse. The property that matters is agreement: for a row the caller can read, the hint says
 * "yes" exactly when the real delete is admitted -- and it writes nothing, audits nothing, and says "no" for a row the
 * caller cannot read, as for a missing id.
 */
class DefaultConceptGatewayCanDeleteTest {

    private static final String WRITE_RULE = "ownerId == $user.id";
    private static final String DELETE_RULE = "ownerId == $user.id && status != 'POSTED'";
    private static final String TENANT = "tenant-a";

    private static final ExecutionContext ALICE = new ExecutionContext(TENANT, "alice", Map.of(), Set.of("USER"));
    private static final ExecutionContext BOB = new ExecutionContext(TENANT, "bob", Map.of(), Set.of("USER"));
    private static final ExecutionContext ELSEWHERE = new ExecutionContext("tenant-b", "alice", Map.of(), Set.of("USER"));

    private static List<CompiledField> fields() {
        return List.of(
                new CompiledField("ownerId", "string", "String", false, true, false),
                new CompiledField("status", "string", "String", false, true, false));
    }

    private static CompiledConcept concept(String name, CompiledConceptAccess access, boolean softDelete) {
        return new CompiledConcept(name, name, name.toLowerCase() + "s", fields(), List.of(), List.of(),
                null, null, null, null, List.of(), access, null, null, null, softDelete);
    }

    private static CompiledModel model() {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put("Entry", concept("Entry", new CompiledConceptAccess(null, WRITE_RULE, DELETE_RULE, null), false));
        concepts.put("WriteOnly", concept("WriteOnly", new CompiledConceptAccess(null, WRITE_RULE), false));
        concepts.put("Open", concept("Open", null, false));
        concepts.put("Soft", concept("Soft", new CompiledConceptAccess(null, WRITE_RULE, DELETE_RULE, null), true));
        concepts.put("Scoped", concept("Scoped",
                new CompiledConceptAccess("ownerId == $user.id", null, "true", null), false));
        return new CompiledModel("test", "1.0.0", "1.0.0", concepts);
    }

    private static ConceptReadRequest ref(String concept, String id) {
        return new ConceptReadRequest(concept, id, TENANT);
    }

    private static void seed(InMemoryConceptStore store, String concept, String id, String owner, String status) {
        store.save(new ConceptRecord(concept, id, TENANT, Map.of("ownerId", owner, "status", status)));
    }

    /** True when the real delete of this row by this caller is admitted, on a store that does not matter afterwards. */
    private static boolean deleteIsAdmitted(String concept, String owner, String status, ExecutionContext caller) {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, concept, "probe", owner, status);
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());
        try {
            gateway.delete(ref(concept, "probe"), caller);
            return true;
        } catch (ConceptGatewayAccessDeniedException refused) {
            return false;
        }
    }

    @Test
    void theHintAgreesWithTheRealDeleteForEveryCallerAndRow() {
        for (String concept : List.of("Entry", "WriteOnly", "Open")) {
            for (String owner : List.of("alice", "bob")) {
                for (String status : List.of("DRAFT", "POSTED")) {
                    for (ExecutionContext caller : List.of(ALICE, BOB)) {
                        InMemoryConceptStore store = new InMemoryConceptStore(model());
                        seed(store, concept, "r", owner, status);
                        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());
                        String where = concept + " owned by " + owner + " (" + status + ") asked by " + caller.actorId();

                        assertEquals(deleteIsAdmitted(concept, owner, status, caller), gateway.canDelete(ref(concept, "r"), caller),
                                "the hint must match the delete for " + where);
                    }
                }
            }
        }
    }

    @Test
    void theHintSaysNoForAPostedRowAndYesForADraftOneOfTheSameOwner() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "Entry", "posted", "alice", "POSTED");
        seed(store, "Entry", "draft", "alice", "DRAFT");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());

        assertFalse(gateway.canDelete(ref("Entry", "posted"), ALICE), "access.delete refuses a POSTED row");
        assertTrue(gateway.canDelete(ref("Entry", "draft"), ALICE), "control: the same owner may delete a DRAFT row");
        assertFalse(gateway.canDelete(ref("Entry", "draft"), BOB), "a non-owner may not");
    }

    @Test
    void theHintWritesNothingAndLeavesNoAuditOrTrace() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "Entry", "d1", "alice", "DRAFT");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());
        int tracesBefore = gateway.explain().size();

        assertTrue(gateway.canDelete(ref("Entry", "d1"), ALICE));
        assertFalse(gateway.canDelete(ref("Entry", "d1"), BOB));

        assertTrue(store.findById(TENANT, "Entry", "d1").isPresent(), "asking never deletes");
        assertEquals(tracesBefore, gateway.explain().size(), "asking leaves no trace record");
    }

    @Test
    void aMissingRowADeletedRowAndAnotherTenantAllAnswerNo() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "Soft", "s1", "alice", "DRAFT");
        seed(store, "Entry", "e1", "alice", "DRAFT");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());
        gateway.delete(ref("Soft", "s1"), ALICE);

        assertFalse(gateway.canDelete(ref("Entry", "nope"), ALICE), "missing id");
        assertFalse(gateway.canDelete(ref("Soft", "s1"), ALICE), "a soft-deleted row is not there to delete");
        assertFalse(gateway.canDelete(new ConceptReadRequest("Entry", "e1", TENANT), ELSEWHERE), "another tenant's caller");
    }

    @Test
    void aRowTheCallerCannotReadAnswersNoEvenWhenTheDeleteRuleWouldAdmitIt() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "Scoped", "c1", "alice", "DRAFT");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());

        assertTrue(gateway.canDelete(ref("Scoped", "c1"), ALICE), "control: the owner reads and may delete");
        assertFalse(gateway.canDelete(ref("Scoped", "c1"), BOB),
                "bob cannot read alice's row, so the hint is 'no' -- the same answer as for a missing id");
        assertEquals(gateway.canDelete(ref("Scoped", "nope"), BOB), gateway.canDelete(ref("Scoped", "c1"), BOB),
                "a row outside the caller's read scope and a missing id are indistinguishable");
    }

    @Test
    void seedingMayDeleteAnyRow() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "Entry", "p1", "alice", "POSTED");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());

        assertTrue(gateway.canDelete(ref("Entry", "p1"), ExecutionContext.seeding(TENANT)));
    }

    @Test
    void aGatewayThatCannotJudgeLeavesTheButtonToTheRealDelete() {
        ConceptGateway bare = new ConceptGateway() {
            @Override
            public Optional<ConceptRecord> read(ConceptReadRequest request, ExecutionContext context) {
                return Optional.empty();
            }

            @Override
            public List<ConceptRecord> list(ConceptListRequest request, ExecutionContext context) {
                return List.of();
            }

            @Override
            public ConceptRecord save(ConceptWriteRequest request, ExecutionContext context) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void delete(ConceptReadRequest request, ExecutionContext context) {
            }
        };

        assertTrue(bare.canDelete(ref("Entry", "x"), ALICE), "unknown means 'let the person try': the delete decides");
    }
}
