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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-365: bringing a soft-deleted row back is judged by the SAME rule that judges deleting it -- a declared
 * {@code access.delete}, else {@code access.write} -- on the stored (deleted) row. "Who may remove a row" and "who may
 * bring it back" must not differ silently: a manager who may delete a DRAFT row must not be able to revive a row an
 * admin deleted. Every refusal here is paired with a restore the same rule admits, so a green refusal cannot be a
 * restore that never works.
 */
class DefaultConceptGatewayRestoreRuleTest {

    private static final String WRITE_RULE = "ownerId == $user.id";
    private static final String DELETE_RULE = "ownerId == $user.id && status != 'POSTED'";
    private static final String TENANT = "tenant-a";

    private static final ExecutionContext ALICE = new ExecutionContext(TENANT, "alice", Map.of(), Set.of("USER"));
    private static final ExecutionContext BOB = new ExecutionContext(TENANT, "bob", Map.of(), Set.of("USER"));
    private static final ExecutionContext SEEDING = ExecutionContext.seeding(TENANT);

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
        concepts.put("Soft", concept("Soft", new CompiledConceptAccess(null, WRITE_RULE, DELETE_RULE, null), true));
        concepts.put("SoftWriteOnly", concept("SoftWriteOnly", new CompiledConceptAccess(null, WRITE_RULE), true));
        concepts.put("SoftOpen", concept("SoftOpen", null, true));
        concepts.put("Hard", concept("Hard", new CompiledConceptAccess(null, WRITE_RULE, DELETE_RULE, null), false));
        return new CompiledModel("test", "1.0.0", "1.0.0", concepts);
    }

    private static ConceptReadRequest ref(String concept, String id) {
        return new ConceptReadRequest(concept, id, TENANT);
    }

    private static void seed(InMemoryConceptStore store, String concept, String id, String owner, String status) {
        store.save(new ConceptRecord(concept, id, TENANT, Map.of("ownerId", owner, "status", status)));
    }

    @Test
    void aDeleteRuleRefusesTheRestoreOfARowItWouldNotLetTheCallerDelete() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "Soft", "s1", "alice", "POSTED");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());
        gateway.delete(ref("Soft", "s1"), SEEDING); // an admin-style deletion the rule would refuse alice

        ConceptGatewayAccessDeniedException denied = assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> gateway.restore(ref("Soft", "s1"), ALICE));
        assertEquals("ROW_SCOPE_DENIED", denied.code());
        assertTrue(store.findById(TENANT, "Soft", "s1").isEmpty(), "a refused restore must leave the row deleted");
        assertTrue(store.findDeletedById(TENANT, "Soft", "s1").isPresent());
    }

    @Test
    void theSameCallerMayRestoreARowTheDeleteRuleAdmits() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "Soft", "s2", "alice", "DRAFT");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());
        gateway.delete(ref("Soft", "s2"), ALICE);
        assertTrue(store.findById(TENANT, "Soft", "s2").isEmpty());

        assertTrue(gateway.restore(ref("Soft", "s2"), ALICE));
        assertTrue(store.findById(TENANT, "Soft", "s2").isPresent(), "the admitted restore makes the row live again");
        assertTrue(store.findDeletedById(TENANT, "Soft", "s2").isEmpty());
    }

    @Test
    void aCallerWhoDoesNotOwnTheRowMayNotRestoreIt() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "Soft", "s3", "alice", "DRAFT");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());
        gateway.delete(ref("Soft", "s3"), ALICE);

        assertThrows(ConceptGatewayAccessDeniedException.class, () -> gateway.restore(ref("Soft", "s3"), BOB));
        assertTrue(store.findById(TENANT, "Soft", "s3").isEmpty());
        assertTrue(gateway.restore(ref("Soft", "s3"), ALICE), "control: the owner still can");
    }

    @Test
    void anAbsentDeleteRuleLeavesTheWriteRuleGoverningTheRestore() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "SoftWriteOnly", "w1", "alice", "POSTED");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());
        gateway.delete(ref("SoftWriteOnly", "w1"), ALICE);

        assertThrows(ConceptGatewayAccessDeniedException.class, () -> gateway.restore(ref("SoftWriteOnly", "w1"), BOB));
        assertTrue(gateway.restore(ref("SoftWriteOnly", "w1"), ALICE));
    }

    @Test
    void aConceptWithNoRuleAtAllRestoresForAnyone() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "SoftOpen", "o1", "alice", "POSTED");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());
        gateway.delete(ref("SoftOpen", "o1"), ALICE);

        assertTrue(gateway.restore(ref("SoftOpen", "o1"), BOB));
    }

    @Test
    void seedingBypassesTheRestoreRule() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "Soft", "s4", "alice", "POSTED");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());
        gateway.delete(ref("Soft", "s4"), SEEDING);

        assertDoesNotThrow(() -> gateway.restore(ref("Soft", "s4"), SEEDING));
        assertTrue(store.findById(TENANT, "Soft", "s4").isPresent());
    }

    @Test
    void aLiveRowAMissingIdAndAConceptWithoutSoftDeleteAreNotRestorable() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "Soft", "live", "alice", "DRAFT");
        seed(store, "Hard", "h1", "alice", "DRAFT");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());

        assertFalse(gateway.restore(ref("Soft", "live"), ALICE), "a live row is not 'restored'");
        assertFalse(gateway.restore(ref("Soft", "nope"), ALICE), "a missing id answers false, never an exception");
        assertFalse(gateway.restore(ref("Hard", "h1"), ALICE), "a hard-delete concept has nothing to restore");
        assertTrue(store.findById(TENANT, "Hard", "h1").isPresent());
    }

    @Test
    void theStoreReadsOnlyADeletedRowThroughFindDeletedById() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "Soft", "d1", "alice", "DRAFT");
        assertTrue(store.findDeletedById(TENANT, "Soft", "d1").isEmpty(), "a live row is not a deleted row");
        store.deleteById(TENANT, "Soft", "d1");
        Optional<ConceptRecord> deleted = store.findDeletedById(TENANT, "Soft", "d1");
        assertTrue(deleted.isPresent());
        assertEquals("alice", deleted.get().data().get("ownerId"));
        assertTrue(store.findDeletedById("other-tenant", "Soft", "d1").isEmpty(), "tenant isolation");
    }

    @Test
    void aGatewayThatCannotJudgeARestoreDeniesItInsteadOfAllowingIt() {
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

        ConceptGatewayAccessDeniedException denied = assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> bare.restore(ref("Soft", "x"), ALICE));
        assertEquals("AUTHORIZATION_UNAVAILABLE", denied.code());
    }
}
