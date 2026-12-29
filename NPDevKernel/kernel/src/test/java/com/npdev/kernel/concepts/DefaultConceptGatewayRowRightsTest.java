package com.npdev.kernel.concepts;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledConceptAccess;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.ports.PermissionEvaluator;
import com.npdev.kernel.ports.TenantIsolationPolicy;
import com.npdev.kernel.security.PermissionDecision;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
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
 * {@link ConceptGateway#canUpdate} and {@link ConceptGateway#rowRights}: what a screen is told about a row must be what
 * the write does to it -- allowed rows, refused rows, rows the caller cannot see -- and a screenful of rows is one read.
 */
class DefaultConceptGatewayRowRightsTest {

    private static final String WRITE_RULE = "ownerId == $user.id && status != 'LOCKED'";
    private static final String DELETE_RULE = "ownerId == $user.id && status == 'DRAFT'";
    private static final String TENANT = "tenant-a";

    private static final ExecutionContext ALICE = new ExecutionContext(TENANT, "alice", Map.of(), Set.of("USER"));
    private static final ExecutionContext BOB = new ExecutionContext(TENANT, "bob", Map.of(), Set.of("USER"));
    private static final ExecutionContext ELSEWHERE = new ExecutionContext("tenant-b", "alice", Map.of(), Set.of("USER"));

    private static CompiledConcept concept(String name, CompiledConceptAccess access) {
        List<CompiledField> fields = List.of(
                new CompiledField("ownerId", "string", "String", false, true, false),
                new CompiledField("status", "string", "String", false, true, false),
                new CompiledField("note", "string", "String", false, false, false));
        return new CompiledConcept(name, name, name.toLowerCase() + "s", fields, List.of(), List.of(),
                null, null, null, null, List.of(), access, null, null, null, false);
    }

    private static CompiledModel model() {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put("Entry", concept("Entry", new CompiledConceptAccess(null, WRITE_RULE, DELETE_RULE, null)));
        concepts.put("Scoped", concept("Scoped", new CompiledConceptAccess("ownerId == $user.id", WRITE_RULE)));
        concepts.put("Open", concept("Open", null));
        return new CompiledModel("test", "1.0.0", "1.0.0", concepts);
    }

    private static void seed(ConceptStore store, String concept, String id, String owner, String status) {
        store.save(new ConceptRecord(concept, id, TENANT, Map.of("ownerId", owner, "status", status, "note", "n")));
    }

    /** True when a real update of this row (the note changes) by this caller is admitted. */
    private static boolean updateIsAdmitted(String concept, String owner, String status, ExecutionContext caller) {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, concept, "probe", owner, status);
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());
        try {
            gateway.save(new ConceptWriteRequest(concept, "probe", TENANT,
                    Map.of("ownerId", owner, "status", status, "note", "changed")), caller);
            return true;
        } catch (ConceptGatewayAccessDeniedException refused) {
            return false;
        }
    }

    @Test
    void theHintSaysWhatTheUpdateDoesForEveryCallerAndRow() {
        int allowed = 0;
        int refused = 0;
        for (String concept : List.of("Entry", "Scoped", "Open")) {
            for (String owner : List.of("alice", "bob")) {
                for (String status : List.of("DRAFT", "LOCKED")) {
                    for (ExecutionContext caller : List.of(ALICE, BOB)) {
                        InMemoryConceptStore store = new InMemoryConceptStore(model());
                        seed(store, concept, "r", owner, status);
                        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());
                        String where = concept + " owned by " + owner + " (" + status + ") asked by " + caller.actorId();
                        boolean admitted = updateIsAdmitted(concept, owner, status, caller);
                        // A row the caller cannot read is never offered, whatever the write rule would say.
                        boolean readable = !"Scoped".equals(concept) || owner.equals(caller.actorId());

                        assertEquals(readable && admitted, gateway.canUpdate(row(concept, "r"), caller), where);
                        assertEquals(readable && admitted,
                                gateway.rowRights(concept, List.of("r"), TENANT, caller).get("r").update(), where);
                        allowed += admitted ? 1 : 0;
                        refused += admitted ? 0 : 1;
                    }
                }
            }
        }
        assertTrue(allowed > 0 && refused > 0, "the matrix must exercise both answers: " + allowed + "/" + refused);
    }

    @Test
    void anAllowedRowARefusedRowAndTheDeleteRuleInOneAnswer() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "Entry", "draft", "alice", "DRAFT");
        seed(store, "Entry", "sent", "alice", "SENT");
        seed(store, "Entry", "locked", "alice", "LOCKED");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());

        Map<String, ConceptGateway.RowRights> rights =
                gateway.rowRights("Entry", List.of("draft", "sent", "locked", "nope"), TENANT, ALICE);

        assertEquals(new ConceptGateway.RowRights(true, true), rights.get("draft"));
        assertEquals(new ConceptGateway.RowRights(true, false), rights.get("sent"), "access.delete is stricter");
        assertEquals(new ConceptGateway.RowRights(false, false), rights.get("locked"));
        assertEquals(new ConceptGateway.RowRights(false, false), rights.get("nope"), "missing id");
        // Negative control: the refused row is really refused, the allowed one really written.
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> gateway.save(new ConceptWriteRequest(
                "Entry", "locked", TENANT, Map.of("note", "x")), ALICE));
        assertDoesNotThrow(() -> gateway.save(new ConceptWriteRequest(
                "Entry", "draft", TENANT, Map.of("ownerId", "alice", "status", "DRAFT", "note", "x")), ALICE));
    }

    @Test
    void aRowTheCallerCannotReadAnswersExactlyLikeAMissingOneAndAnotherTenantGetsNothing() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "Scoped", "bobs", "bob", "DRAFT");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());

        Map<String, ConceptGateway.RowRights> alice = gateway.rowRights("Scoped", List.of("bobs", "nope"), TENANT, ALICE);
        assertEquals(alice.get("nope"), alice.get("bobs"));
        assertEquals(new ConceptGateway.RowRights(false, false), alice.get("bobs"));
        assertTrue(gateway.rowRights("Scoped", List.of("bobs"), TENANT, BOB).get("bobs").update(), "control: the owner");
        assertEquals(new ConceptGateway.RowRights(false, false),
                gateway.rowRights("Scoped", List.of("bobs"), TENANT, ELSEWHERE).get("bobs"));
    }

    @Test
    void aRoleWithoutTheWritePermissionIsOfferedNoUpdate() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "Open", "o1", "alice", "DRAFT");
        PermissionEvaluator readOnly = (subject, requirement) -> "concept.write".equals(requirement.permission())
                ? PermissionDecision.deny("denied", "no write")
                : PermissionDecision.allow("ok");
        DefaultConceptGateway gateway = new DefaultConceptGateway(store, readOnly, TenantIsolationPolicy.STRICT_EQUALS,
                AuditLogStore.noop());

        assertFalse(gateway.canUpdate(row("Open", "o1"), ALICE));
        assertFalse(gateway.rowRights("Open", List.of("o1"), TENANT, ALICE).get("o1").update());
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> gateway.save(new ConceptWriteRequest(
                "Open", "o1", TENANT, Map.of("note", "x")), ALICE));
    }

    @Test
    void askingWritesNothingAndLeavesNoTrace() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "Entry", "d1", "alice", "DRAFT");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());
        ConceptRecord before = store.findById(TENANT, "Entry", "d1").orElseThrow();
        int traces = gateway.explain().size();

        gateway.rowRights("Entry", List.of("d1"), TENANT, ALICE);
        gateway.rowRights("Entry", List.of("d1"), TENANT, BOB);

        assertEquals(before, store.findById(TENANT, "Entry", "d1").orElseThrow());
        assertEquals(traces, gateway.explain().size());
    }

    @Test
    void aScreenfulOfRowsIsOneReadAndASharedParentIsReadOnce() {
        ConfiguredConceptGatewaySemanticPolicy policy = new ConfiguredConceptGatewaySemanticPolicy(List.of(
                new ConfiguredConceptGatewaySemanticPolicy.ConceptDefinition(
                        "Entry", Map.of("status", field("status", null)), List.of(), null, Set.of(), null),
                new ConfiguredConceptGatewaySemanticPolicy.ConceptDefinition(
                        "Line", Map.of("entryId", field("entryId", "Entry")), List.of(), null, Set.of(),
                        new ConfiguredConceptGatewaySemanticPolicy.AccessRules(
                                null, "parentField('entryId', 'status') == 'DRAFT'"))));
        CountingStore store = new CountingStore();
        store.save(new ConceptRecord("Entry", "e1", TENANT, Map.of("status", "DRAFT")));
        store.save(new ConceptRecord("Entry", "e2", TENANT, Map.of("status", "POSTED")));
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            ids.add("l" + i);
            store.save(new ConceptRecord("Line", "l" + i, TENANT, Map.of("entryId", i % 2 == 0 ? "e1" : "e2")));
        }
        DefaultConceptGateway gateway = new DefaultConceptGateway(store, PermissionEvaluator.allowAll(),
                TenantIsolationPolicy.STRICT_EQUALS, AuditLogStore.noop(), policy, ConceptGatewayTraceSink.noop());

        Map<String, ConceptGateway.RowRights> rights = gateway.rowRights("Line", ids, TENANT, ALICE);

        assertTrue(rights.get("l0").update(), "a line of the DRAFT entry");
        assertFalse(rights.get("l1").update(), "a line of the POSTED entry");
        assertEquals(2, store.batchReads, "the rows are read together, then their two parents together");
        assertEquals(0, store.singleReads, "no line and no parent is read on its own");
    }

    private static ConceptReadRequest row(String concept, String id) {
        return new ConceptReadRequest(concept, id, TENANT);
    }

    private static ConfiguredConceptGatewaySemanticPolicy.FieldDefinition field(String name, String referenceTarget) {
        return new ConfiguredConceptGatewaySemanticPolicy.FieldDefinition(
                name, false, List.of(), null, null, null, false, referenceTarget, null);
    }

    /** Counts the reads the gateway makes; {@code findByIds} stands for a database store's single statement. */
    private static final class CountingStore implements ConceptStore {
        private final InMemoryConceptStore rows = new InMemoryConceptStore();
        private int singleReads;
        private int batchReads;

        @Override
        public Optional<ConceptRecord> findById(String tenantId, String conceptName, String id) {
            singleReads++;
            return rows.findById(tenantId, conceptName, id);
        }

        @Override
        public Map<String, ConceptRecord> findByIds(String tenantId, String conceptName, Collection<String> ids) {
            batchReads++;
            return rows.findByIds(tenantId, conceptName, ids);
        }

        @Override
        public List<ConceptRecord> findAll(String tenantId, String conceptName) {
            return rows.findAll(tenantId, conceptName);
        }

        @Override
        public ConceptRecord save(ConceptRecord record) {
            return rows.save(record);
        }

        @Override
        public void deleteById(String tenantId, String conceptName, String id) {
            rows.deleteById(tenantId, conceptName, id);
        }
    }
}
