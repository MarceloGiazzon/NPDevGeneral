package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledConceptAccess;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledReferenceSemantics;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConfiguredConceptGatewaySemanticPolicy;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.InvariantEngine;
import jakarta.persistence.EntityManager;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * REG-336, the write-then-label oracle: a role that may WRITE the source (Lot) but not READ the target (Warehouse,
 * whose {@code access.read} keeps it out) could point {@code Lot.warehouse} at any warehouse id it knew and read that
 * warehouse's label back through {@code GET /api/concepts/_labels}. A CHANGED reference to a target with a
 * concept-level read rule must be strictly readable by the writer, else the refusal is the same
 * {@code bond_target_not_found} a missing row gets; an unchanged one, a target with no read rule, seeding and an
 * admin the rule lets in keep today's behaviour.
 */
class GeneratedCrudRuntimeSupportBondTargetReadScopeTest {

    private static final String TENANT = "tenant-a";
    private final UUID warehouseA = UUID.randomUUID();
    private final UUID warehouseB = UUID.randomUUID();
    private final UUID shelf = UUID.randomUUID();
    private final UUID foreignWarehouse = UUID.randomUUID();
    private GeneratedCrudRuntimeSupport support;

    @BeforeEach
    void setUp() {
        InMemoryConceptStore store = new InMemoryConceptStore();
        store.save(new ConceptRecord("Warehouse", warehouseA.toString(), TENANT,
                Map.of("id", warehouseA.toString(), "code", "WH-A")));
        store.save(new ConceptRecord("Warehouse", warehouseB.toString(), TENANT,
                Map.of("id", warehouseB.toString(), "code", "WH-B")));
        store.save(new ConceptRecord("Shelf", shelf.toString(), TENANT, Map.of("id", shelf.toString())));
        store.save(new ConceptRecord("Warehouse", foreignWarehouse.toString(), "tenant-b",
                Map.of("id", foreignWarehouse.toString(), "code", "WH-X")));
        CompiledModel model = model();
        support = new GeneratedCrudRuntimeSupport(() -> model, kernelRunner(), null, null, null, null)
                .withConceptGateway(DefaultConceptGateway.governedBy(store, model))
                .withFieldDefaults(ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(model));
    }

    private static ExecutionContext lotManager() {
        return new ExecutionContext(TENANT, "lm1", Map.of(), Set.of("LOTMANAGER"));
    }

    private static ExecutionContext admin() {
        return new ExecutionContext(TENANT, "ad1", Map.of(), Set.of("ADMIN"));
    }

    private Executable write(Map<String, Object> payload, ExecutionContext context, Object existing) {
        return () -> support.enforceBondTargetTenant("Lot", payload, context, existing);
    }

    private static void assertNotFound(Executable call) {
        GeneratedCrudRuntimeSupport.InvariantViolationException refused =
                assertThrows(GeneratedCrudRuntimeSupport.InvariantViolationException.class, call);
        assertEquals("bond_target_not_found", refused.violations().get(0).code());
    }

    @Test
    void createPointingAtATargetTheWriterCannotReadIsRefusedLikeAMissingOne() {
        assertNotFound(write(Map.of("warehouse", warehouseA), lotManager(), null));
        // ...and a genuinely missing id answers exactly the same.
        assertNotFound(write(Map.of("warehouse", UUID.randomUUID()), lotManager(), null));
    }

    @Test
    void createIsAllowedForARoleTheTargetsReadRuleLetsIn() {
        assertDoesNotThrow(write(Map.of("warehouse", warehouseA), admin(), null));
        assertNotFound(write(Map.of("warehouse", UUID.randomUUID()), admin(), null));
    }

    @Test
    void updateChangingThePointerToAnotherTargetIsRefused() {
        Map<String, Object> stored = Map.of("id", UUID.randomUUID().toString(), "warehouse", warehouseA.toString(), "quantity", 5);
        assertNotFound(write(Map.of("warehouse", warehouseB, "quantity", 5), lotManager(), stored));
    }

    @Test
    void updateReSendingTheStoredPointerIsAllowed() {
        Map<String, Object> stored = Map.of("id", UUID.randomUUID().toString(), "warehouse", warehouseA.toString(), "quantity", 5);
        assertDoesNotThrow(write(Map.of("warehouse", warehouseA, "quantity", 9), lotManager(), stored));
    }

    @Test
    void adminMayChangeThePointer() {
        Map<String, Object> stored = Map.of("id", UUID.randomUUID().toString(), "warehouse", warehouseA.toString());
        assertDoesNotThrow(write(Map.of("warehouse", warehouseB), admin(), stored));
    }

    @Test
    void aTargetWithNoReadRuleKeepsTheExistenceCheckOnly() {
        assertDoesNotThrow(write(Map.of("shelf", shelf), lotManager(), null));
        assertNotFound(write(Map.of("shelf", UUID.randomUUID()), lotManager(), null));
    }

    @Test
    void seedingIsNotHeldToTheWritersReadScope() {
        assertDoesNotThrow(write(Map.of("warehouse", warehouseA), ExecutionContext.seeding(TENANT), null));
    }

    @Test
    void anInProcessCallerWithNoActorAndNoRequestKeepsTodaysCheck() {
        // anonymous() outside any HTTP request is what the CRUD context resolver answers to in-process code.
        UUID defaultTenantWarehouse = UUID.randomUUID();
        InMemoryConceptStore store = new InMemoryConceptStore();
        store.save(new ConceptRecord("Warehouse", defaultTenantWarehouse.toString(), "default",
                Map.of("id", defaultTenantWarehouse.toString(), "code", "WH-D")));
        CompiledModel model = model();
        GeneratedCrudRuntimeSupport inProcess = new GeneratedCrudRuntimeSupport(() -> model, kernelRunner(), null, null, null, null)
                .withConceptGateway(DefaultConceptGateway.governedBy(store, model))
                .withFieldDefaults(ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(model));
        assertDoesNotThrow(() -> inProcess.enforceBondTargetTenant(
                "Lot", Map.of("warehouse", defaultTenantWarehouse), ExecutionContext.anonymous(), null));
    }

    @Test
    void aViaAnchoredReferenceUsesTheSameAnchorForTheStrictRead() {
        assertNotFound(write(Map.of("warehouseCode", "WH-A"), lotManager(), null));
        assertDoesNotThrow(write(Map.of("warehouseCode", "WH-A"), admin(), null));
        assertNotFound(write(Map.of("warehouseCode", "WH-NOPE"), admin(), null));
        Map<String, Object> stored = Map.of("id", UUID.randomUUID().toString(), "warehouseCode", "WH-A");
        assertNotFound(write(Map.of("warehouseCode", "WH-B"), lotManager(), stored));
        assertDoesNotThrow(write(Map.of("warehouseCode", "WH-B"), admin(), stored));
    }

    /**
     * The JDBC engine (an EntityManager is present): the unchanged / no-read-rule path stays the tenant + existence
     * SELECT on the target table, the changed one goes through the gateway's strict read.
     */
    @Test
    void jdbcEngineKeepsTheSqlExistenceCheckForAnUnchangedPointerAndReadsStrictlyForAChangedOne() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:bond_target_read_scope_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE warehouses (id UUID PRIMARY KEY, code VARCHAR(40), tenant_id VARCHAR(120) NOT NULL)");
            statement.executeUpdate("INSERT INTO warehouses VALUES ('" + warehouseA + "', 'WH-A', '" + TENANT + "')");
            statement.executeUpdate("INSERT INTO warehouses VALUES ('" + warehouseB + "', 'WH-B', '" + TENANT + "')");
        }
        InMemoryConceptStore store = new InMemoryConceptStore();
        store.save(new ConceptRecord("Warehouse", warehouseA.toString(), TENANT, Map.of("id", warehouseA.toString(), "code", "WH-A")));
        store.save(new ConceptRecord("Warehouse", warehouseB.toString(), TENANT, Map.of("id", warehouseB.toString(), "code", "WH-B")));
        EntityManager entityManager = (EntityManager) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{EntityManager.class}, (proxy, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                });
        CompiledModel model = model();
        GeneratedCrudRuntimeSupport jdbc = new GeneratedCrudRuntimeSupport(() -> model, kernelRunner(), entityManager, null, null, dataSource)
                .withConceptGateway(DefaultConceptGateway.governedBy(store, model))
                .withFieldDefaults(ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(model));
        Map<String, Object> stored = Map.of("id", UUID.randomUUID().toString(), "warehouse", warehouseA.toString());

        assertDoesNotThrow(() -> jdbc.enforceBondTargetTenant("Lot", Map.of("warehouse", warehouseA, "quantity", 3), lotManager(), stored));
        assertNotFound(() -> jdbc.enforceBondTargetTenant("Lot", Map.of("warehouse", warehouseB), lotManager(), stored));
        assertNotFound(() -> jdbc.enforceBondTargetTenant("Lot", Map.of("warehouse", warehouseB), lotManager(), null));
        assertDoesNotThrow(() -> jdbc.enforceBondTargetTenant("Lot", Map.of("warehouse", warehouseB), admin(), stored));
        // the three-argument form (every create) is the no-stored-record case
        assertNotFound(() -> jdbc.enforceBondTargetTenant("Lot", Map.of("warehouse", warehouseA), lotManager()));
    }

    @Test
    void withoutTheSemanticPolicyTheModelsReadRuleDecides() {
        CompiledModel model = model();
        InMemoryConceptStore store = new InMemoryConceptStore();
        store.save(new ConceptRecord("Warehouse", warehouseA.toString(), TENANT,
                Map.of("id", warehouseA.toString(), "code", "WH-A")));
        GeneratedCrudRuntimeSupport noPolicy = new GeneratedCrudRuntimeSupport(() -> model, kernelRunner(), null, null, null, null)
                .withConceptGateway(DefaultConceptGateway.governedBy(store, model));
        assertNotFound(() -> noPolicy.enforceBondTargetTenant("Lot", Map.of("warehouse", warehouseA), lotManager(), null));
        assertDoesNotThrow(() -> noPolicy.enforceBondTargetTenant("Lot", Map.of("warehouse", warehouseA), admin(), null));
    }

    /**
     * REG-372: a field declared {@code linkWithoutRead} lets its writer point at a target it cannot read -- but only
     * that field (a sibling reference to the same target stays strict), and tenant + existence still hold.
     */
    @Test
    void aLinkWithoutReadFieldAcceptsATargetTheWriterCannotReadButOnlyInItsOwnTenantAndOnlyForThatField() {
        assertDoesNotThrow(write(Map.of("blindWarehouse", warehouseA), lotManager(), null));
        assertNotFound(write(Map.of("blindWarehouse", UUID.randomUUID()), lotManager(), null));
        assertNotFound(write(Map.of("blindWarehouse", foreignWarehouse), lotManager(), null));
        // the strict sibling of the same payload is still refused
        assertNotFound(write(Map.of("blindWarehouse", warehouseA, "warehouse", warehouseA), lotManager(), null));
        // a changed pointer on update is accepted too
        Map<String, Object> stored = Map.of("id", UUID.randomUUID().toString(), "blindWarehouse", warehouseA.toString());
        assertDoesNotThrow(write(Map.of("blindWarehouse", warehouseB), lotManager(), stored));
    }

    private static CompiledModel model() {
        CompiledConcept warehouse = new CompiledConcept("Warehouse", "Warehouse", "warehouses",
                List.of(new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("code", "string", "String", false, false, false)),
                List.of(), List.of(), null, null, null, null, List.of(),
                new CompiledConceptAccess("$user.roles.contains('ADMIN')", null), null, null);
        CompiledConcept shelfConcept = new CompiledConcept("Shelf", "Shelf", "shelves",
                List.of(new CompiledField("id", "uuid", "java.util.UUID", true, true, false)));
        CompiledReferenceSemantics toWarehouse = new CompiledReferenceSemantics(
                "Warehouse", false, null, List.of(), List.of(), null, null, List.of(), null, null, null, "restrict");
        CompiledReferenceSemantics toWarehouseByCode = new CompiledReferenceSemantics(
                "Warehouse", false, null, List.of(), List.of(), null, null, List.of(), null, null, "code", "restrict");
        CompiledReferenceSemantics toShelf = new CompiledReferenceSemantics(
                "Shelf", false, null, List.of(), List.of(), null, null, List.of(), null, null, null, "restrict");
        CompiledReferenceSemantics toWarehouseBlind = new CompiledReferenceSemantics(
                "Warehouse", false, null, List.of(), List.of(), null, null, List.of(), null, null, null, "restrict", true);
        CompiledConcept lot = new CompiledConcept("Lot", "Lot", "lots",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("warehouse", "reference", "java.util.UUID", false, false, false,
                                List.of(), "Warehouse", toWarehouse, null, null, List.of(), null, null),
                        new CompiledField("warehouseCode", "reference", "String", false, false, false,
                                List.of(), "Warehouse", toWarehouseByCode, null, null, List.of(), null, null),
                        new CompiledField("shelf", "reference", "java.util.UUID", false, false, false,
                                List.of(), "Shelf", toShelf, null, null, List.of(), null, null),
                        new CompiledField("blindWarehouse", "reference", "java.util.UUID", false, false, false,
                                List.of(), "Warehouse", toWarehouseBlind, null, null, List.of(), null, null),
                        new CompiledField("quantity", "integer", "Integer", false, false, false)
                ));
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put(warehouse.getName(), warehouse);
        concepts.put(shelfConcept.getName(), shelfConcept);
        concepts.put(lot.getName(), lot);
        return new CompiledModel("demo", "1.0.0", "v1", concepts);
    }

    private static KernelRunner kernelRunner() {
        return new KernelRunner(
                (EventBus) event -> {
                },
                new InvariantEngine() {
                    @Override
                    public List<String> evaluate(String entityName, Object payload) {
                        return List.of();
                    }
                }
        );
    }
}
