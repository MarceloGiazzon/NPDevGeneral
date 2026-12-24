package com.npdev.kernel.concepts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.PermissionEvaluator;
import com.npdev.kernel.ports.TenantIsolationPolicy;
import com.npdev.kernel.security.PermissionDecision;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Trash: listing soft-deleted rows ({@link ConceptGateway#listDeleted}) and the checks a restore now makes beyond
 * authorization (unique value free, referenced row live, concept invariant true). Every refusal is paired with the same
 * call succeeding once the reason is gone, so a green refusal cannot be a restore that never works.
 */
class DefaultConceptGatewayTrashTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"trash.test","version":"1.0",
             "concepts":[
              {"name":"Parent","softDelete":true,"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"name","type":"string"}]},
              {"name":"Item","softDelete":true,
               "invariants":[{"name":"AmountPositive","expr":"amount == null || amount > 0"},
                             {"expr":"region == null || region != 'nowhere'"}],
               "indexes":[{"name":"ux_item_region_slot","fields":["region","slot"],"unique":true}],
               "fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"code","type":"string","unique":true},
                {"name":"region","type":"string"},
                {"name":"slot","type":"string"},
                {"name":"amount","type":"integer"},
                {"name":"parentRef","type":"reference","reference":{"target":"Parent"}}]},
              {"name":"Owned","softDelete":true,
               "access":{"read":"ownerId == $user.id","write":"ownerId == $user.id"},
               "fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"ownerId","type":"string"},
                {"name":"secret","type":"string","sensitive":true}]}
             ]}
            """;

    private static final String TENANT = "tenant-a";
    private static final ExecutionContext ALICE = new ExecutionContext(TENANT, "alice", Map.of(), Set.of("USER"));
    private static final ExecutionContext BOB = new ExecutionContext(TENANT, "bob", Map.of(), Set.of("USER"));
    private static final ExecutionContext CAROL_B = new ExecutionContext("tenant-b", "carol", Map.of(), Set.of("USER"));

    private CompiledModel model;
    private InMemoryConceptStore store;
    private DefaultConceptGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        model = new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        store = new InMemoryConceptStore(model);
        gateway = DefaultConceptGateway.governedBy(store, model);
    }

    private void row(String concept, String tenant, String id, Map<String, Object> data) {
        Map<String, Object> full = new LinkedHashMap<>(data);
        full.put("id", id);
        store.save(new ConceptRecord(concept, id, tenant, full));
    }

    private ConceptReadRequest ref(String concept, String id) {
        return new ConceptReadRequest(concept, id, TENANT);
    }

    private List<String> trashIds(String concept, ExecutionContext who) {
        return gateway.listDeleted(new ConceptListRequest(concept, who.tenantId()), who, 100)
                .records().stream().map(ConceptRecord::id).toList();
    }

    @Test
    void theTrashListsThisTenantsDeletedRowsNewestFirstAndNoLiveRow() {
        row("Parent", TENANT, "p1", Map.of("name", "one"));
        row("Parent", TENANT, "p2", Map.of("name", "two"));
        row("Parent", TENANT, "live", Map.of("name", "live"));
        row("Parent", "tenant-b", "other", Map.of("name", "other"));
        store.deleteById(TENANT, "Parent", "p1");
        store.deleteById(TENANT, "Parent", "p2");
        store.deleteById("tenant-b", "Parent", "other");

        assertEquals(List.of("p2", "p1"), trashIds("Parent", ALICE));
        assertEquals(List.of("other"), trashIds("Parent", CAROL_B), "each tenant sees its own Trash only");
    }

    @Test
    void theTrashOfAnotherTenantIsRefusedAndItsRowsCannotBeRestored() {
        row("Parent", TENANT, "p1", Map.of("name", "one"));
        store.deleteById(TENANT, "Parent", "p1");

        ConceptGatewayAccessDeniedException listed = assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> gateway.listDeleted(new ConceptListRequest("Parent", TENANT), CAROL_B, 100));
        assertEquals("TENANT_SCOPE_DENIED", listed.code());
        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> gateway.restore(ref("Parent", "p1"), CAROL_B));
        // Under its own tenant, the other tenant's id is simply not there.
        assertFalse(gateway.restore(new ConceptReadRequest("Parent", "p1", "tenant-b"), CAROL_B));
        assertTrue(store.findById(TENANT, "Parent", "p1").isEmpty(), "the row stays deleted");
    }

    @Test
    void withoutTheDeletePermissionNeitherTheTrashNorRestoreAnswers() {
        row("Parent", TENANT, "p1", Map.of("name", "one"));
        store.deleteById(TENANT, "Parent", "p1");
        PermissionEvaluator readOnly = (subject, requirement) -> "concept.delete".equals(requirement.permission())
                ? PermissionDecision.deny("NO_DELETE", "no delete permission")
                : PermissionDecision.allow("ok");
        DefaultConceptGateway restricted = new DefaultConceptGateway(
                store, readOnly, TenantIsolationPolicy.STRICT_EQUALS, AuditLogStore.noop(),
                ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(model), ConceptGatewayTraceSink.noop());

        ConceptGatewayAccessDeniedException listed = assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> restricted.listDeleted(new ConceptListRequest("Parent", TENANT), ALICE, 100));
        assertEquals("PERMISSION_DENIED", listed.code());
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> restricted.restore(ref("Parent", "p1"), ALICE));
        assertTrue(store.findById(TENANT, "Parent", "p1").isEmpty());
        assertEquals(List.of("p1"), trashIds("Parent", ALICE), "control: with the permission it is listed");
    }

    @Test
    void theTrashAppliesTheRowRulesAndMasksFields() {
        row("Owned", TENANT, "mine", Map.of("ownerId", "alice", "secret", "s3cret"));
        row("Owned", TENANT, "theirs", Map.of("ownerId", "bob", "secret", "other"));
        store.deleteById(TENANT, "Owned", "mine");
        store.deleteById(TENANT, "Owned", "theirs");

        List<ConceptRecord> alice = gateway.listDeleted(new ConceptListRequest("Owned", TENANT), ALICE, 100).records();
        assertEquals(List.of("mine"), alice.stream().map(ConceptRecord::id).toList());
        assertFalse(alice.get(0).data().containsKey("secret"), "a sensitive field is masked in the Trash too");
        assertEquals(List.of("theirs"), trashIds("Owned", BOB));
    }

    @Test
    void theCapReportsTruncation() {
        for (int i = 0; i < 3; i++) {
            row("Parent", TENANT, "p" + i, Map.of("name", "n" + i));
            store.deleteById(TENANT, "Parent", "p" + i);
        }
        ConceptListSlice<ConceptRecord> slice =
                gateway.listDeleted(new ConceptListRequest("Parent", TENANT), ALICE, 2);
        assertEquals(2, slice.records().size());
        assertTrue(slice.truncated());
    }

    @Test
    void aRestoreThatWouldDuplicateAUniqueValueIsRefusedUntilTheValueIsFree() {
        row("Item", TENANT, "old", Map.of("code", "A1", "amount", 5));
        store.deleteById(TENANT, "Item", "old");
        row("Item", TENANT, "new", Map.of("code", "A1", "amount", 5));

        ConceptGatewaySemanticException refused = assertThrows(ConceptGatewaySemanticException.class,
                () -> gateway.restore(ref("Item", "old"), ALICE));
        assertEquals("CONCEPT_RESTORE_UNIQUE_CONFLICT", refused.code());
        assertEquals("code", refused.field());
        assertTrue(store.findById(TENANT, "Item", "old").isEmpty());

        store.deleteById(TENANT, "Item", "new");
        assertTrue(gateway.restore(ref("Item", "old"), ALICE));
    }

    @Test
    void aCompoundUniqueIndexIsCheckedOnRestore() {
        row("Item", TENANT, "old", Map.of("code", "B1", "region", "north", "slot", "1"));
        store.deleteById(TENANT, "Item", "old");
        row("Item", TENANT, "new", Map.of("code", "B2", "region", "north", "slot", "1"));

        ConceptGatewaySemanticException refused = assertThrows(ConceptGatewaySemanticException.class,
                () -> gateway.restore(ref("Item", "old"), ALICE));
        assertEquals("CONCEPT_RESTORE_UNIQUE_CONFLICT", refused.code());
        assertEquals("region, slot", refused.field());
    }

    @Test
    void aRestoreWhoseReferencedRowIsGoneIsRefused() {
        row("Parent", TENANT, "p1", Map.of("name", "one"));
        row("Item", TENANT, "child", Map.of("code", "C1", "parentRef", "p1"));
        store.deleteById(TENANT, "Item", "child");
        store.deleteById(TENANT, "Parent", "p1");

        ConceptGatewaySemanticException refused = assertThrows(ConceptGatewaySemanticException.class,
                () -> gateway.restore(ref("Item", "child"), ALICE));
        assertEquals("CONCEPT_RESTORE_REFERENCE_MISSING", refused.code());
        assertEquals("parentRef", refused.field());

        assertTrue(gateway.restore(ref("Parent", "p1"), ALICE), "control: bring the parent back first");
        assertTrue(gateway.restore(ref("Item", "child"), ALICE));
    }

    @Test
    void aRestoreThatBreaksAConceptInvariantIsRefused() {
        // Written straight to the store: the shape of a row whose rule was tightened after it was deleted.
        row("Item", TENANT, "bad", Map.of("code", "D1", "amount", -1));
        store.deleteById(TENANT, "Item", "bad");

        ConceptGatewaySemanticException refused = assertThrows(ConceptGatewaySemanticException.class,
                () -> gateway.restore(ref("Item", "bad"), ALICE));
        assertEquals("CONCEPT_RESTORE_INVARIANT_REJECTED", refused.code());
        assertTrue(refused.getMessage().endsWith("no longer satisfies the rule AmountPositive"), refused.getMessage());
        assertTrue(store.findDeletedById(TENANT, "Item", "bad").isPresent());
    }

    @Test
    void aRestoreThatBreaksAnUnnamedRuleSaysWhichFieldsItReads() {
        row("Item", TENANT, "lost", Map.of("code", "D2", "region", "nowhere"));
        store.deleteById(TENANT, "Item", "lost");

        ConceptGatewaySemanticException refused = assertThrows(ConceptGatewaySemanticException.class,
                () -> gateway.restore(ref("Item", "lost"), ALICE));
        assertEquals("CONCEPT_RESTORE_INVARIANT_REJECTED", refused.code());
        assertTrue(refused.getMessage().endsWith("no longer satisfies a rule of this concept (region)"),
                refused.getMessage());
    }

    @Test
    void aGatewayThatCannotJudgeTheTrashDeniesIt() {
        ConceptGateway bare = new ConceptGateway() {
            @Override
            public java.util.Optional<ConceptRecord> read(ConceptReadRequest request, ExecutionContext context) {
                return java.util.Optional.empty();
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
                () -> bare.listDeleted(new ConceptListRequest("Parent", TENANT), ALICE, 10));
        assertEquals("AUTHORIZATION_UNAVAILABLE", denied.code());
    }
}
