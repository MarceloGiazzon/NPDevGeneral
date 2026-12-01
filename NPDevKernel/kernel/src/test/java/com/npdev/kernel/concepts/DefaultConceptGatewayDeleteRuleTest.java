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
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-364: {@code access.delete} is an optional row rule judged on the STORED row when a delete is attempted.
 * Declared, it alone decides which rows may be deleted (the owner may MOVE a row into POSTED -- a write -- yet
 * not delete it); absent, {@code access.write} governs deletes exactly as before. Seeding bypasses every row rule.
 */
class DefaultConceptGatewayDeleteRuleTest {

    private static final String WRITE_RULE = "ownerId == $user.id";
    private static final String DELETE_RULE = "ownerId == $user.id && status != 'POSTED'";
    private static final String TENANT = "tenant-a";

    private static final ExecutionContext ALICE = new ExecutionContext(TENANT, "alice", Map.of(), Set.of("USER"));
    private static final ExecutionContext BOB = new ExecutionContext(TENANT, "bob", Map.of(), Set.of("USER"));

    private static List<CompiledField> fields(String... extra) {
        java.util.ArrayList<CompiledField> fields = new java.util.ArrayList<>();
        fields.add(new CompiledField("ownerId", "string", "String", false, true, false));
        fields.add(new CompiledField("status", "string", "String", false, true, false));
        for (String name : extra) {
            fields.add(new CompiledField(name, name.endsWith("Id") ? "reference" : "string", "String", false, false, false));
        }
        return fields;
    }

    private static CompiledConcept concept(String name, CompiledConceptAccess access, boolean softDelete) {
        return new CompiledConcept(name, name, name.toLowerCase() + "s", fields(), List.of(), List.of(),
                null, null, null, null, List.of(), access, null, null, null, softDelete);
    }

    private static CompiledModel model() {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put("Entry", concept("Entry", new CompiledConceptAccess(null, WRITE_RULE, DELETE_RULE, null), false));
        concepts.put("Plain", concept("Plain", new CompiledConceptAccess(null, WRITE_RULE), false));
        concepts.put("Soft", concept("Soft", new CompiledConceptAccess(null, WRITE_RULE, DELETE_RULE, null), true));
        concepts.put("DeleteOnly", concept("DeleteOnly", new CompiledConceptAccess(null, null, "ownerId == $user.id", null), false));
        concepts.put("Open", concept("Open", null, false));
        return new CompiledModel("test", "1.0.0", "1.0.0", concepts);
    }

    private static ConceptReadRequest ref(String concept, String id) {
        return new ConceptReadRequest(concept, id, TENANT);
    }

    private static void seed(InMemoryConceptStore store, String concept, String id, String owner, String status) {
        store.save(new ConceptRecord(concept, id, TENANT, Map.of("ownerId", owner, "status", status)));
    }

    @Test
    void aDeleteRuleRefusesADeleteTheWriteRuleWouldAdmit() {
        InMemoryConceptStore store = new InMemoryConceptStore();
        seed(store, "Entry", "e1", "alice", "POSTED");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());

        // positive control: the owner's WRITE on the same row is admitted (the write rule is ownerId only)
        assertDoesNotThrow(() -> gateway.save(
                new ConceptWriteRequest("Entry", "e1", null, Map.of("ownerId", "alice", "status", "POSTED")), ALICE));

        ConceptGatewayAccessDeniedException denied = assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> gateway.delete(ref("Entry", "e1"), ALICE));
        assertEquals("ROW_SCOPE_DENIED", denied.code());
        assertTrue(store.findById(TENANT, "Entry", "e1").isPresent(), "a refused delete must leave the row");
    }

    @Test
    void theSameCallerMayDeleteARowTheDeleteRuleAdmits() {
        InMemoryConceptStore store = new InMemoryConceptStore();
        seed(store, "Entry", "e2", "alice", "DRAFT");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());

        assertDoesNotThrow(() -> gateway.delete(ref("Entry", "e2"), ALICE));
        assertTrue(store.findById(TENANT, "Entry", "e2").isEmpty());
    }

    @Test
    void theDeleteRuleIsJudgedOnTheStoredRowNotOnWhoOwnsIt() {
        InMemoryConceptStore store = new InMemoryConceptStore();
        seed(store, "Entry", "e3", "alice", "DRAFT");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());

        assertThrows(ConceptGatewayAccessDeniedException.class, () -> gateway.delete(ref("Entry", "e3"), BOB));
        assertTrue(store.findById(TENANT, "Entry", "e3").isPresent());
    }

    @Test
    void anAbsentDeleteRuleLeavesTheWriteRuleGoverningDeletesExactlyAsBefore() {
        InMemoryConceptStore store = new InMemoryConceptStore();
        seed(store, "Plain", "p1", "alice", "POSTED");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());

        assertThrows(ConceptGatewayAccessDeniedException.class, () -> gateway.delete(ref("Plain", "p1"), BOB),
                "write rule refuses a non-owner's delete");
        assertDoesNotThrow(() -> gateway.delete(ref("Plain", "p1"), ALICE), "write rule admits the owner's delete");
        assertTrue(store.findById(TENANT, "Plain", "p1").isEmpty());
    }

    @Test
    void aConceptWithNoRuleAtAllIsStillUnrestricted() {
        InMemoryConceptStore store = new InMemoryConceptStore();
        seed(store, "Open", "o1", "alice", "POSTED");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());

        assertDoesNotThrow(() -> gateway.delete(ref("Open", "o1"), BOB));
    }

    @Test
    void aDeleteRuleWithoutAWriteRuleRestrictsOnlyDeletes() {
        InMemoryConceptStore store = new InMemoryConceptStore();
        seed(store, "DeleteOnly", "d1", "alice", "DRAFT");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());

        assertDoesNotThrow(() -> gateway.save(
                new ConceptWriteRequest("DeleteOnly", "d1", null, Map.of("ownerId", "alice", "status", "X")), BOB),
                "no write rule: anyone may write at row level");
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> gateway.delete(ref("DeleteOnly", "d1"), BOB));
        assertDoesNotThrow(() -> gateway.delete(ref("DeleteOnly", "d1"), ALICE));
    }

    @Test
    void aSoftDeleteConceptObeysTheDeleteRule() {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        seed(store, "Soft", "s1", "alice", "POSTED");
        seed(store, "Soft", "s2", "alice", "DRAFT");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());

        assertThrows(ConceptGatewayAccessDeniedException.class, () -> gateway.delete(ref("Soft", "s1"), ALICE));
        assertTrue(store.findById(TENANT, "Soft", "s1").isPresent(), "the refused soft delete hides nothing");
        assertDoesNotThrow(() -> gateway.delete(ref("Soft", "s2"), ALICE));
        assertTrue(store.findById(TENANT, "Soft", "s2").isEmpty(), "the admitted soft delete hides the row");
    }

    @Test
    void seedingBypassesTheDeleteRule() {
        InMemoryConceptStore store = new InMemoryConceptStore();
        seed(store, "Entry", "e4", "alice", "POSTED");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, model());

        assertDoesNotThrow(() -> gateway.delete(ref("Entry", "e4"), ExecutionContext.seeding(TENANT)));
        assertTrue(store.findById(TENANT, "Entry", "e4").isEmpty());
    }

    @Test
    void parentFieldIsAvailableToTheDeleteRule() {
        ConfiguredConceptGatewaySemanticPolicy policy = new ConfiguredConceptGatewaySemanticPolicy(List.of(
                new ConfiguredConceptGatewaySemanticPolicy.ConceptDefinition(
                        "Entry",
                        Map.of("status", plainField("status", null)),
                        List.of(), null, Set.of(), null),
                new ConfiguredConceptGatewaySemanticPolicy.ConceptDefinition(
                        "Line",
                        Map.of("entryId", plainField("entryId", "Entry"), "note", plainField("note", null)),
                        List.of(), null, Set.of(),
                        new ConfiguredConceptGatewaySemanticPolicy.AccessRules(
                                null, null, "parentField('entryId', 'status') == 'DRAFT'"))));
        ConceptGateway gateway = ConceptGateways.inMemory(policy);
        ExecutionContext admin = new ExecutionContext(TENANT, "admin", Map.of(), Set.of("ADMIN"));
        gateway.save(new ConceptWriteRequest("Entry", "draft", null, Map.of("status", "DRAFT")), admin);
        gateway.save(new ConceptWriteRequest("Entry", "posted", null, Map.of("status", "POSTED")), admin);
        gateway.save(new ConceptWriteRequest("Line", "l-draft", null, Map.of("entryId", "draft")), admin);
        gateway.save(new ConceptWriteRequest("Line", "l-posted", null, Map.of("entryId", "posted")), admin);

        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> gateway.delete(ref("Line", "l-posted"), ALICE), "the parent is POSTED");
        assertTrue(gateway.read(ref("Line", "l-posted"), ALICE).isPresent());
        assertDoesNotThrow(() -> gateway.delete(ref("Line", "l-draft"), ALICE), "the parent is DRAFT");
        assertTrue(gateway.read(ref("Line", "l-draft"), ALICE).isEmpty());
    }

    private static ConfiguredConceptGatewaySemanticPolicy.FieldDefinition plainField(String name, String referenceTarget) {
        return new ConfiguredConceptGatewaySemanticPolicy.FieldDefinition(
                name, false, List.of(), null, null, null, false, referenceTarget, null);
    }
}
