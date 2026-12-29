package com.npdev.kernel.concepts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.ports.TransactionRunner;
import com.npdev.kernel.security.PermissionDecision;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B33 / B34: {@code parentField} in an invariant, a default and {@code access.read}. A rule reads the referenced
 * record of the caller's tenant; a record that is missing, deleted or another tenant's refuses.
 */
class DefaultConceptGatewayReferencedRecordTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"referenced.test","version":"1.0","concepts":[
              {"name":"Person","softDelete":true,"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"jobRole","type":"string"}]},
              {"name":"VisitType","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"needsPharmacist","type":"boolean"}]},
              {"name":"Visit","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"visitTypeId","type":"reference","reference":{"target":"VisitType"}},
                {"name":"assigneeId","type":"reference","reference":{"target":"Person"}},
                {"name":"pharmacistId","type":"string"}],
               "invariants":[
                {"name":"NurseOnly","expr":"assigneeId == null || parentField('assigneeId','jobRole') == 'nurse'"},
                {"name":"Pharmacist",
                 "expr":"parentField('visitTypeId','needsPharmacist') == false || pharmacistId != null"}]},
              {"name":"Dossier","access":{"read":"owner == $user.id"},"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"owner","type":"string"},
                {"name":"state","type":"string"}]},
              {"name":"Claim","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"dossierId","type":"reference","reference":{"target":"Dossier"}},
                {"name":"note","type":"string"}],
               "invariants":[{"name":"OpenOnly","expr":"parentField('dossierId','state') == 'open'"}]},
              {"name":"Order","softDelete":true,"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"ownerUsername","type":"string"}]},
              {"name":"Item","access":{"read":"parentField('orderId','ownerUsername') == $user.id"},"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"orderId","type":"reference","reference":{"target":"Order"}},
                {"name":"kind","type":"string"},
                {"name":"qty","type":"integer"},
                {"name":"placedBy","type":"string","defaultExpression":"parentField('orderId','ownerUsername')"}]},
              {"name":"Line","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"orderId","type":"reference","reference":{"target":"Order"}},
                {"name":"owner","type":"string","required":true,
                 "defaultExpression":"parentField('orderId','ownerUsername')"}]},
              {"name":"Employee","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"salary","type":"integer"}]},
              {"name":"Note","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"employeeId","type":"reference","reference":{"target":"Employee"}},
                {"name":"salaryCopy","type":"integer","defaultExpression":"parentField('employeeId','salary')"}]},
              {"name":"Room","access":{"read":"$user.roles.contains('ADMIN')"},"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"open","type":"boolean"}]},
              {"name":"Booking","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"roomId","type":"reference","reference":{"target":"Room","linkWithoutRead":true}}],
               "invariants":[{"name":"OpenRoom","expr":"parentField('roomId','open') == true"}]},
              {"name":"Secret","softDelete":true,"access":{"read":"owner == $user.id"},"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"owner","type":"string"},
                {"name":"code","type":"string","unique":true}]},
              {"name":"Memo","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"secretId","type":"reference","reference":{"target":"Secret"}},
                {"name":"openSecretId","type":"reference","reference":{"target":"Secret","linkWithoutRead":true}},
                {"name":"secretCode","type":"reference","reference":{"target":"Secret","via":"code"}},
                {"name":"note","type":"string"}]},
              {"name":"Shift","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"nurse","type":"string"},
                {"name":"startsAt","type":"datetime"},
                {"name":"minutes","type":"integer"}],
               "invariants":[{"name":"NoClash","expr":"!conflicts(nurse, startsAt, minutes, id)"}]}]}""";

    private static final ExecutionContext ALICE = ExecutionContext.of("tenant-a", "alice");
    private static final ExecutionContext BOB = ExecutionContext.of("tenant-a", "bob");
    private static final ExecutionContext OTHER_TENANT_ALICE = ExecutionContext.of("tenant-b", "alice");

    private CompiledModel model;
    private InMemoryConceptStore store;
    private DefaultConceptGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        model = new ModelCompiler().compile(
                new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        store = new InMemoryConceptStore(model);
        gateway = DefaultConceptGateway.governedBy(store, model);

        put("Person", "tenant-a", "nina", "jobRole", "nurse");
        put("Person", "tenant-a", "cleo", "jobRole", "clerk");
        put("Person", "tenant-b", "tara", "jobRole", "nurse");
        put("VisitType", "tenant-a", "plain", "needsPharmacist", false);
        put("VisitType", "tenant-a", "drug", "needsPharmacist", true);
        put("Order", "tenant-a", "o-alice", "ownerUsername", "alice");
        put("Order", "tenant-a", "o-bob", "ownerUsername", "bob");
        put("Order", "tenant-b", "o-other", "ownerUsername", "alice");
        put("Item", "tenant-a", "i1", "orderId", "o-alice", "kind", "box", "qty", 2);
        put("Item", "tenant-a", "i2", "orderId", "o-bob", "kind", "box", "qty", 40);
        put("Item", "tenant-a", "i3", "orderId", "o-alice", "kind", "bag", "qty", 3);
        // Rows that name no order, a missing one, and one of another tenant.
        put("Item", "tenant-a", "i4", "kind", "box", "qty", 500);
        put("Item", "tenant-a", "i5", "orderId", "gone", "kind", "box", "qty", 500);
        put("Item", "tenant-a", "i6", "orderId", "o-other", "kind", "box", "qty", 500);
    }

    private static Map<String, Object> data(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    private void put(String concept, String tenant, String id, Object... pairs) {
        Map<String, Object> data = data(pairs);
        data.put("id", id);
        store.save(new ConceptRecord(concept, id, tenant, data));
    }

    private ConceptRecord save(String concept, ExecutionContext who, String id, Object... pairs) {
        Map<String, Object> data = data(pairs);
        data.put("id", id);
        return gateway.save(new ConceptWriteRequest(concept, id, null, data), who);
    }

    private String invariantRefusal(String id, Object... pairs) {
        ConceptGatewaySemanticException refused = assertThrows(ConceptGatewaySemanticException.class,
                () -> save("Visit", ALICE, id, pairs));
        assertTrue(store.findById("tenant-a", "Visit", id).isEmpty(), "a refused write stores nothing");
        return refused.getMessage();
    }

    @Test
    void onlySomeoneWithTheRightJobIsAssigned() {
        assertDoesNotThrow(() -> save("Visit", ALICE, "v1", "visitTypeId", "plain", "assigneeId", "nina"));
        invariantRefusal("v2", "visitTypeId", "plain", "assigneeId", "cleo");
    }

    @Test
    void thisVisitTypeNeedsAPharmacist() {
        invariantRefusal("v3", "visitTypeId", "drug", "assigneeId", "nina");
        assertDoesNotThrow(() -> save("Visit", ALICE, "v4", "visitTypeId", "drug", "assigneeId", "nina",
                "pharmacistId", "p-1"));
    }

    @Test
    void anUpdateIsHeldToTheSameRule() {
        save("Visit", ALICE, "v5", "visitTypeId", "plain", "assigneeId", "nina");

        assertThrows(ConceptGatewaySemanticException.class,
                () -> save("Visit", ALICE, "v5", "visitTypeId", "plain", "assigneeId", "cleo"));
        assertEquals("nina", store.findById("tenant-a", "Visit", "v5").orElseThrow().data().get("assigneeId"));
    }

    /** A patch that names only what it changes is judged on the row it leaves. */
    @Test
    void aPartialWriteKeepsTheReferencesItDoesNotName() {
        save("Visit", ALICE, "v11", "visitTypeId", "drug", "assigneeId", "nina", "pharmacistId", "p-1");

        assertDoesNotThrow(() -> save("Visit", ALICE, "v11", "pharmacistId", "p-2"));
        assertThrows(ConceptGatewaySemanticException.class, () -> save("Visit", ALICE, "v11", "assigneeId", "cleo"));
    }

    @Test
    void aMissingDeletedOrForeignRecordRefusesTheWrite() {
        invariantRefusal("v6", "visitTypeId", "plain", "assigneeId", "nobody");
        invariantRefusal("v7", "visitTypeId", "plain", "assigneeId", "tara");
        store.deleteById("tenant-a", "Person", "nina");
        invariantRefusal("v8", "visitTypeId", "plain", "assigneeId", "nina");
        invariantRefusal("v9", "visitTypeId", "unknown", "pharmacistId", "p-1");
    }

    /** A delete writes nothing, so a referenced record that has since changed or gone must not pin the row. */
    @Test
    void aRowWhoseReferencedRecordNoLongerPassesCanStillBeDeleted() {
        save("Visit", ALICE, "v10", "visitTypeId", "plain", "assigneeId", "nina");
        put("Person", "tenant-a", "nina", "jobRole", "clerk");
        put("Visit", "tenant-a", "v12", "visitTypeId", "plain", "assigneeId", "ghost");

        for (String id : List.of("v10", "v12")) {
            assertDoesNotThrow(() -> gateway.delete(new ConceptReadRequest("Visit", id, null), ALICE), id);
            assertTrue(store.findById("tenant-a", "Visit", id).isEmpty(), id);
        }
    }

    /** An invariant must not tell a writer anything about a record their access.read hides. */
    @Test
    void aNewReferenceToAHiddenRecordIsRefusedLikeAMissingOne() {
        // Dossier: only its owner reads it. Claim's rule passes when the dossier is open.
        put("Dossier", "tenant-a", "d-bob", "owner", "bob", "state", "open");

        String hidden = assertThrows(ConceptGatewaySemanticException.class,
                () -> save("Claim", ALICE, "c1", "dossierId", "d-bob")).getMessage();
        String missing = assertThrows(ConceptGatewaySemanticException.class,
                () -> save("Claim", ALICE, "c2", "dossierId", "nowhere")).getMessage();
        assertEquals(missing, hidden);

        assertDoesNotThrow(() -> save("Claim", BOB, "c3", "dossierId", "d-bob"));
        // A reference someone else set is not re-checked against the next writer's read rule.
        assertDoesNotThrow(() -> save("Claim", ALICE, "c3", "dossierId", "d-bob", "note", "seen"));
    }

    @Test
    void aReadRuleThroughTheParentScopesGetListAndTotals() {
        assertTrue(gateway.read(new ConceptReadRequest("Item", "i1", null), ALICE).isPresent());
        for (String hidden : List.of("i2", "i4", "i5", "i6")) {
            assertTrue(gateway.read(new ConceptReadRequest("Item", hidden, null), ALICE).isEmpty(), hidden);
            assertFalse(gateway.canRead(new ConceptReadRequest("Item", hidden, null), ALICE), hidden);
        }
        assertTrue(gateway.canRead(new ConceptReadRequest("Item", "i1", null), ALICE));
        assertEquals(List.of("i1", "i3"), ids(gateway.list(new ConceptListRequest("Item", null), ALICE)));

        ConceptPage page = gateway.query(new ConceptQueryRequest("Item", null,
                new ConceptQuery(List.of(), List.of(), 0, 50)), ALICE);
        assertEquals(List.of("i1", "i3"), ids(page.items()));
        assertEquals(2, page.total());
        assertFalse(page.hasMore());
    }

    @Test
    void aTotalCoversOnlyTheRowsTheCallerMayRead() {
        ConceptAggregateResult result = gateway.aggregate(new ConceptAggregateRequest("Item", null,
                new ConceptAggregateQuery(List.of(), List.of(),
                        List.of(new ConceptAggregateQuery.AggregateFunction("total", "sum", "qty")),
                        List.of(), List.of(), null)), ALICE);

        assertEquals(1, result.rows().size());
        assertEquals(5, ((Number) result.rows().get(0).get("total")).intValue());
    }

    @Test
    void theOtherPersonAndTheOtherTenantSeeTheirOwn() {
        assertEquals(List.of("i2"), ids(gateway.list(new ConceptListRequest("Item", null), BOB)));
        assertTrue(gateway.list(new ConceptListRequest("Item", null), OTHER_TENANT_ALICE).isEmpty());
    }

    /** A live row that still names a soft deleted order (an import, say) is nobody's. */
    @Test
    void aSoftDeletedParentMatchesNothing() {
        put("Order", "tenant-a", "o-old", "ownerUsername", "alice");
        store.deleteById("tenant-a", "Order", "o-old");
        put("Item", "tenant-a", "i10", "orderId", "o-old", "kind", "box", "qty", 500);

        assertTrue(gateway.read(new ConceptReadRequest("Item", "i10", null), ALICE).isEmpty());
        assertEquals(List.of("i1", "i3"), ids(gateway.list(new ConceptListRequest("Item", null), ALICE)));
    }

    @Test
    void aDefaultCopiesTheValueOfTheReferencedRecord() {
        save("Item", ALICE, "i7", "orderId", "o-alice", "kind", "box");

        assertEquals("alice", store.findById("tenant-a", "Item", "i7").orElseThrow().data().get("placedBy"));
    }

    @Test
    void aDefaultNeverCopiesFromARecordTheCallerCannotSeeOrThatIsNotThere() {
        save("Item", BOB, "i8", "orderId", "o-other", "kind", "box");
        save("Item", BOB, "i9", "orderId", "gone", "kind", "box");

        assertEquals(null, store.findById("tenant-a", "Item", "i8").orElseThrow().data().get("placedBy"));
        assertEquals(null, store.findById("tenant-a", "Item", "i9").orElseThrow().data().get("placedBy"));
    }

    @Test
    void aRequiredDefaultThatFindsNothingRefusesTheCreate() {
        assertDoesNotThrow(() -> save("Line", ALICE, "l1", "orderId", "o-alice"));

        ConceptGatewaySemanticException refused = assertThrows(ConceptGatewaySemanticException.class,
                () -> save("Line", ALICE, "l2", "orderId", "gone"));
        assertEquals("CONCEPT_FIELD_REQUIRED", refused.code());
        assertTrue(store.findById("tenant-a", "Line", "l2").isEmpty());
    }

    /** A default hands the value over, so it needs what reading the record needs: the role, as on GET. */
    @Test
    void aDefaultCopiesOnlyFromAConceptTheCallersRolesMayRead() {
        DefaultConceptGateway roles = gateway.withRoleReadPermission((subject, requirement) ->
                requirement.permission().equals("read:employee") && !subject.roles().contains("hr")
                        ? PermissionDecision.deny("forbidden", "forbidden")
                        : PermissionDecision.allow("permitted"));
        put("Employee", "tenant-a", "e1", "salary", 900);
        ExecutionContext hr = ALICE.withRoles(Set.of("HR"));

        roles.save(new ConceptWriteRequest("Note", "n1", null, data("id", "n1", "employeeId", "e1")), ALICE);
        roles.save(new ConceptWriteRequest("Note", "n2", null, data("id", "n2", "employeeId", "e1")), hr);
        roles.save(new ConceptWriteRequest("Note", "n3", null, data("id", "n3", "employeeId", "e1")),
                ExecutionContext.system("tenant-a"));

        assertNull(store.findById("tenant-a", "Note", "n1").orElseThrow().data().get("salaryCopy"));
        assertEquals(900, store.findById("tenant-a", "Note", "n2").orElseThrow().data().get("salaryCopy"));
        assertEquals(900, store.findById("tenant-a", "Note", "n3").orElseThrow().data().get("salaryCopy"));
        // A flow write is read as the person the flow runs for (the second context), not the bare actor.
        assertNull(flowRow(roles, "n4", hr, ALICE).get("salaryCopy"));
        assertEquals(900, flowRow(roles, "n5", ALICE, hr).get("salaryCopy"));
    }

    private static Map<String, Object> flowRow(
            DefaultConceptGateway roles, String id, ExecutionContext actor, ExecutionContext flowPerson) {
        return roles.previewFlowWrite("Note", data("id", id, "employeeId", "e1"), false, "tenant-a", actor, flowPerson)
                .orElseThrow().row();
    }

    /** A page's referenced records are read together, not one by one. */
    @Test
    void aListReadsTheReferencedRecordsInOneStatement() {
        List<String> calls = new ArrayList<>();
        ConceptStore counting = (ConceptStore) Proxy.newProxyInstance(
                ConceptStore.class.getClassLoader(), new Class<?>[] {ConceptStore.class}, (proxy, method, args) -> {
                    if (method.getName().startsWith("findById") && "Order".equals(args[1])) {
                        calls.add(method.getName());
                    }
                    try {
                        return method.invoke(store, args);
                    } catch (InvocationTargetException failed) {
                        throw failed.getCause();
                    }
                });
        DefaultConceptGateway counted = DefaultConceptGateway.governedBy(counting, model);

        assertEquals(List.of("i1", "i3"), ids(counted.list(new ConceptListRequest("Item", null), ALICE)));
        assertEquals(List.of("findByIds"), calls);

        ConceptQuery page = new ConceptQuery(List.of(), List.of(), 0, 50);
        for (ConceptQuery query : List.of(page, page.forCaller("", List.of()))) {
            calls.clear();
            assertEquals(List.of("i1", "i3"),
                    ids(counted.query(new ConceptQueryRequest("Item", null, query), ALICE).items()));
            assertEquals(List.of("findByIds"), calls);
        }
        calls.clear();
        counted.aggregate(new ConceptAggregateRequest("Item", null, new ConceptAggregateQuery(List.of(), List.of(),
                List.of(new ConceptAggregateQuery.AggregateFunction("total", "sum", "qty")),
                List.of(), List.of(), null)), ALICE);
        assertEquals(List.of("findByIds"), calls);
    }

    /** reference.linkWithoutRead lets the writer point at a row it cannot read; the rule still judges that row. */
    @Test
    void linkWithoutReadIsNotRefusedAsAHiddenRecord() {
        put("Room", "tenant-a", "r-open", "open", true);
        put("Room", "tenant-a", "r-shut", "open", false);

        assertDoesNotThrow(() -> save("Booking", ALICE, "b1", "roomId", "r-open"));
        assertThrows(ConceptGatewaySemanticException.class, () -> save("Booking", ALICE, "b2", "roomId", "r-shut"));
    }

    /** REG-400: a reference no invariant reads through is held to the same rule, however the write arrives. */
    @Test
    void aReferenceToAHiddenRecordIsRefusedWithoutAnyInvariant() {
        put("Secret", "tenant-a", "s-bob", "owner", "bob", "code", "B-1");

        assertThrows(ConceptGatewaySemanticException.class, () -> save("Memo", ALICE, "m1", "secretId", "s-bob"));
        assertThrows(ConceptGatewaySemanticException.class, () -> save("Memo", ALICE, "m2", "secretCode", "B-1"));
        assertTrue(gateway.previewFlowWrite("Memo", data("id", "m3", "secretId", "s-bob"), false, "tenant-a", ALICE, ALICE)
                .orElseThrow().transitionRefusal() != null, "a flow write is refused too");

        assertDoesNotThrow(() -> save("Memo", BOB, "m4", "secretId", "s-bob", "secretCode", "B-1"));
        assertDoesNotThrow(() -> save("Memo", ALICE, "m4", "note", "kept as it was"));
        assertDoesNotThrow(() -> save("Memo", ALICE, "m5", "openSecretId", "s-bob"));
        assertDoesNotThrow(() -> save("Memo", ALICE, "m6", "secretId", "nowhere"));
        assertDoesNotThrow(() -> save("Memo", ExecutionContext.system("tenant-a"), "m7", "secretId", "s-bob"));
    }

    /** REG-400: restoring needs to be able to read what comes back, also when the concept declares no write rule. */
    @Test
    void aDeletedRecordTheCallerCannotReadIsNotRestored() {
        put("Secret", "tenant-a", "s-bob", "owner", "bob", "code", "B-1");
        store.deleteById("tenant-a", "Secret", "s-bob");
        ConceptReadRequest request = new ConceptReadRequest("Secret", "s-bob", null);

        assertFalse(gateway.restore(request, ALICE));
        assertTrue(store.findById("tenant-a", "Secret", "s-bob").isEmpty());
        assertTrue(gateway.restore(request, BOB));
    }

    /** REG-400: an in-process store beside a transaction manager still undoes a refused unit. */
    @Test
    void aRefusedRestoreIsUndoneAlsoWhenATransactionManagerIsPresent() {
        put("Secret", "tenant-a", "s-bob", "owner", "bob", "code", "B-1");
        store.deleteById("tenant-a", "Secret", "s-bob");
        DefaultConceptGateway transactional = DefaultConceptGateway.governedBy(store, model, new TransactionRunner() {
            @Override
            public <T> T runInTransaction(Supplier<T> action) {
                return action.get();
            }
        });

        assertThrows(IllegalStateException.class, () -> transactional.runAtomically(() -> {
            assertTrue(transactional.restore(new ConceptReadRequest("Secret", "s-bob", null), BOB));
            throw new IllegalStateException("a later rule refuses it");
        }));
        assertTrue(store.findById("tenant-a", "Secret", "s-bob").isEmpty(), "still deleted");
    }

    /** REG-400: a flow's check-and-write of a concept with a conflict rule excludes every other write to it. */
    @Test
    void aSerializedUnitHoldsOffTheNextOne() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean secondRan = new AtomicBoolean();
        Thread first = new Thread(() -> gateway.runSerialized("Shift", "tenant-a", () -> {
            inside.countDown();
            await(release);
            return null;
        }));
        first.start();
        await(inside);
        Thread second = new Thread(() -> gateway.runSerialized("Shift", "tenant-a", () -> {
            secondRan.set(true);
            return null;
        }));
        second.start();
        second.join(300);

        assertFalse(secondRan.get(), "the second unit waits for the first");
        release.countDown();
        second.join(5000);
        first.join(5000);
        assertTrue(secondRan.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        }
    }

    private static List<String> ids(List<ConceptRecord> records) {
        return records.stream().map(ConceptRecord::id).sorted().toList();
    }
}
