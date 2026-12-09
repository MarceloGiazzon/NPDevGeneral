package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledConceptAccess;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledReferenceSemantics;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.concepts.ConceptReadRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConfiguredConceptGatewaySemanticPolicy;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.InvariantEngine;
import jakarta.servlet.http.HttpServletRequest;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-294: the many-to-many member endpoints (POST /{id}/{field}/{target}, PUT /{id}/{field}) authorised
 * the SOURCE row only, and addBondMember/replaceBondMembers inserted the target value with no tenant
 * check -- the junction FK checks existence only. So tenant A could link tenant B's row (and use
 * FK-error vs success as a cross-tenant existence oracle), and listBondMembers listed it back. The
 * caller is tenant-a via request claims, exactly as the generated service resolves it.
 */
class GeneratedCrudRuntimeSupportBondMemberTenantScopeTest {

    private static final String CLAIMS_ATTRIBUTE = "npdev.auth.claims";

    private DataSource dataSource;
    private UUID catalogId;

    @BeforeEach
    void setUp() throws SQLException {
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:reg294_bond_" + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        dataSource = h2;
        catalogId = UUID.randomUUID();
        callAsTenant("tenant-a");
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void addAndReplaceRefuseAnotherTenantsTargetAndLeaveMembersIntact() throws SQLException {
        createBusinessSchema();
        execute("INSERT INTO cat_products (id, sku_id, tenant_id) VALUES ('" + UUID.randomUUID() + "', 'SKU-A', 'tenant-a')");
        execute("INSERT INTO cat_products (id, sku_id, tenant_id) VALUES ('" + UUID.randomUUID() + "', 'SKU-A2', 'tenant-a')");
        execute("INSERT INTO cat_products (id, sku_id, tenant_id) VALUES ('" + UUID.randomUUID() + "', 'SKU-B', 'tenant-b')");
        execute("INSERT INTO catalogs (id, tenant_id) VALUES ('" + catalogId + "', 'tenant-a')");
        GeneratedCrudRuntimeSupport support = new GeneratedCrudRuntimeSupport(
                GeneratedCrudRuntimeSupportBondMemberTenantScopeTest::model, kernelRunner(), null, null, null, dataSource);

        support.addBondMember("Catalog", catalogId, "productSkus", "SKU-A");
        assertEquals(List.of("SKU-A"), support.listBondMembers("Catalog", catalogId, "productSkus"));

        GeneratedCrudRuntimeSupport.InvariantViolationException crossTenantAdd = assertThrows(
                GeneratedCrudRuntimeSupport.InvariantViolationException.class,
                () -> support.addBondMember("Catalog", catalogId, "productSkus", "SKU-B"));
        assertEquals("bond_target_not_found", crossTenantAdd.violations().get(0).code());
        // Worded exactly like a missing target: the refusal never confirms the other tenant's row exists.
        GeneratedCrudRuntimeSupport.InvariantViolationException missingAdd = assertThrows(
                GeneratedCrudRuntimeSupport.InvariantViolationException.class,
                () -> support.addBondMember("Catalog", catalogId, "productSkus", "NO-SUCH-SKU"));
        assertEquals(missingAdd.violations().get(0).code(), crossTenantAdd.violations().get(0).code());
        assertEquals(missingAdd.violations().get(0).message(), crossTenantAdd.violations().get(0).message());

        GeneratedCrudRuntimeSupport.InvariantViolationException crossTenantReplace = assertThrows(
                GeneratedCrudRuntimeSupport.InvariantViolationException.class,
                () -> support.replaceBondMembers("Catalog", catalogId, "productSkus", List.of("SKU-A2", "SKU-B")));
        assertEquals("bond_target_not_found", crossTenantReplace.violations().get(0).code());
        assertEquals(List.of("SKU-A"), support.listBondMembers("Catalog", catalogId, "productSkus"),
                "a refused replace must not delete or insert anything");
        assertEquals(1, junctionRowCount());

        support.replaceBondMembers("Catalog", catalogId, "productSkus", List.of("SKU-A2"));
        assertEquals(List.of("SKU-A2"), support.listBondMembers("Catalog", catalogId, "productSkus"));
    }

    @Test
    void listOmitsAMemberWhoseTargetIsInAnotherTenant() throws SQLException {
        createBusinessSchema();
        execute("INSERT INTO cat_products (id, sku_id, tenant_id) VALUES ('" + UUID.randomUUID() + "', 'SKU-A', 'tenant-a')");
        execute("INSERT INTO cat_products (id, sku_id, tenant_id) VALUES ('" + UUID.randomUUID() + "', 'SKU-B', 'tenant-b')");
        execute("INSERT INTO catalogs (id, tenant_id) VALUES ('" + catalogId + "', 'tenant-a')");
        // a cross-tenant link written before the fix
        execute("INSERT INTO catalogs_product_skus VALUES ('" + catalogId + "', 'SKU-A')");
        execute("INSERT INTO catalogs_product_skus VALUES ('" + catalogId + "', 'SKU-B')");
        GeneratedCrudRuntimeSupport support = new GeneratedCrudRuntimeSupport(
                GeneratedCrudRuntimeSupportBondMemberTenantScopeTest::model, kernelRunner(), null, null, null, dataSource);

        assertEquals(List.of("SKU-A"), support.listBondMembers("Catalog", catalogId, "productSkus"));
    }

    /**
     * In-memory engine: business rows live in the tenant-keyed ConceptStore, so the target check goes
     * through the gateway with the caller's context instead of a SELECT against business tables.
     */
    @Test
    void inMemoryEngineRefusesAnotherTenantsTargetThroughTheGateway() throws SQLException {
        GeneratedCrudRuntimeSupport support = inMemorySupport(dataSource);
        // caller tenant-a comes from the request claims set in setUp(), as the generated service resolves it

        support.addBondMember("Catalog", catalogId, "productSkus", "SKU-A");
        GeneratedCrudRuntimeSupport.InvariantViolationException crossTenantAdd = assertThrows(
                GeneratedCrudRuntimeSupport.InvariantViolationException.class,
                () -> support.addBondMember("Catalog", catalogId, "productSkus", "SKU-B"));
        assertEquals("bond_target_not_found", crossTenantAdd.violations().get(0).code());

        GeneratedCrudRuntimeSupport.InvariantViolationException crossTenantReplace = assertThrows(
                GeneratedCrudRuntimeSupport.InvariantViolationException.class,
                () -> support.replaceBondMembers("Catalog", catalogId, "productSkus", List.of("SKU-A2", "SKU-B")));
        assertEquals("bond_target_not_found", crossTenantReplace.violations().get(0).code());
        assertEquals(List.of("SKU-A"), support.listBondMembers("Catalog", catalogId, "productSkus"),
                "a refused replace must not change the membership");
    }

    /**
     * The defect: an in-memory engine has no junction table (the generator emits only
     * in-memory-logical-stores.json), so add/replace/remove/list used to run SQL against a table that
     * is not there -- {@code Table "catalogs_product_skus" not found} -> HTTP 500 on every Save of a
     * record with a multiple reference. The membership must work with the junction table ABSENT.
     */
    @Test
    void inMemoryEngineKeepsMembershipWithNoJunctionTableInTheDataSource() throws SQLException {
        GeneratedCrudRuntimeSupport support = inMemorySupport(dataSource);
        assertEquals(0, tableCount("catalogs_product_skus"), "premise: the datasource holds no junction table");

        support.replaceBondMembers("Catalog", catalogId, "productSkus", List.of());
        assertEquals(List.of(), support.listBondMembers("Catalog", catalogId, "productSkus"));

        support.replaceBondMembers("Catalog", catalogId, "productSkus", List.of("SKU-A2", "SKU-A"));
        assertEquals(List.of("SKU-A", "SKU-A2"), support.listBondMembers("Catalog", catalogId, "productSkus"));

        support.addBondMember("Catalog", catalogId, "productSkus", "SKU-A");
        support.removeBondMember("Catalog", catalogId, "productSkus", "SKU-A2");
        assertEquals(List.of("SKU-A"), support.listBondMembers("Catalog", catalogId, "productSkus"));

        support.replaceBondMembers("Catalog", catalogId, "productSkus", List.of());
        assertEquals(List.of(), support.listBondMembers("Catalog", catalogId, "productSkus"));
        assertEquals(0, tableCount("catalogs_product_skus"), "the in-memory engine never creates the junction table");
    }

    @Test
    void inMemoryMembershipIsKeyedByTenant() throws SQLException {
        GeneratedCrudRuntimeSupport support = inMemorySupport(dataSource);
        support.replaceBondMembers("Catalog", catalogId, "productSkus", List.of("SKU-A"));
        assertEquals(List.of("SKU-A"), support.listBondMembers("Catalog", catalogId, "productSkus"));

        callAsTenant("tenant-b");
        assertEquals(List.of(), support.listBondMembers("Catalog", catalogId, "productSkus"),
                "another tenant must not read this tenant's membership for the same record id");
    }

    /** A pure in-memory app has no DataSource at all; the old path threw "JDBC DataSource is required". */
    @Test
    void inMemoryEngineWithNoDataSourceStillStoresMembership() {
        GeneratedCrudRuntimeSupport support = inMemorySupport(null);

        support.replaceBondMembers("Catalog", catalogId, "productSkus", List.of("SKU-A", "SKU-A2"));
        assertEquals(List.of("SKU-A", "SKU-A2"), support.listBondMembers("Catalog", catalogId, "productSkus"));
    }

    /**
     * The step0/trial sandbox boots JPA over an empty H2 for an InMemory-engine model, so an
     * EntityManager EXISTS while every row (and every membership) is in memory. "No EntityManager"
     * alone misreports that as a JDBC engine -- the live sample answered HTTP 500 {@code Table
     * "stock_locations_related_entries" not found}. The host's npdev.storage.mode=in-memory flag
     * decides; a real JDBC app (flag off, EntityManager present) keeps the junction-table SQL.
     */
    @Test
    void theHostInMemoryFlagWinsOverAnEntityManagerThatExists() {
        jakarta.persistence.EntityManager entityManager = (jakarta.persistence.EntityManager) Proxy.newProxyInstance(
                jakarta.persistence.EntityManager.class.getClassLoader(),
                new Class<?>[] {jakarta.persistence.EntityManager.class},
                (proxy, method, args) -> {
                    throw new AssertionError("the in-memory membership path must not touch JPA: " + method.getName());
                });
        InMemoryConceptStore store = new InMemoryConceptStore();
        store.save(new ConceptRecord("Catalog", catalogId.toString(), "tenant-a", Map.of("id", catalogId.toString())));
        store.save(new ConceptRecord("cat::Product", "p-a", "tenant-a", Map.of("id", "p-a", "skuId", "SKU-A")));

        GeneratedCrudRuntimeSupport sandbox = new GeneratedCrudRuntimeSupport(
                GeneratedCrudRuntimeSupportBondMemberTenantScopeTest::model, kernelRunner(), entityManager, null, null, dataSource)
                .withConceptGateway(new DefaultConceptGateway(store))
                .withInMemoryStorage(true);
        sandbox.replaceBondMembers("Catalog", catalogId, "productSkus", List.of());
        sandbox.replaceBondMembers("Catalog", catalogId, "productSkus", List.of("SKU-A"));
        assertEquals(List.of("SKU-A"), sandbox.listBondMembers("Catalog", catalogId, "productSkus"));

        GeneratedCrudRuntimeSupport jdbcApp = new GeneratedCrudRuntimeSupport(
                GeneratedCrudRuntimeSupportBondMemberTenantScopeTest::model, kernelRunner(), entityManager, null, null, dataSource)
                .withConceptGateway(new DefaultConceptGateway(store))
                .withInMemoryStorage(false);
        // Positive control: with the flag off the very same call is the junction-table SQL, which this
        // datasource does not have -- proof the first half passed because of the flag, not by accident.
        assertThrows(IllegalStateException.class,
                () -> jdbcApp.replaceBondMembers("Catalog", catalogId, "productSkus", List.of()));
    }

    /**
     * The JDBC junction's source FK ({@code REFERENCES catalogs (id) ON DELETE CASCADE}) refuses a membership for a
     * source row that is not there. The in-memory twin must do the same BEFORE it writes: before this check
     * {@code PUT /api/catalogs/<random uuid>/products} stored the membership, then the trailing list threw not_found
     * (HTTP 500) and the entry stayed in the map for the life of the process. A real uuid-id source and target are
     * used (the only shape the model validator allows for a multiple reference).
     */
    @Test
    void inMemoryMembershipIsRefusedForASourceThatDoesNotExistInTheCallersTenantAndLeavesNothingBehind() {
        UUID catalogA = UUID.randomUUID();
        UUID catalogOfTenantB = UUID.randomUUID();
        UUID productA = UUID.randomUUID();
        UUID unknownCatalog = UUID.randomUUID();
        InMemoryConceptStore store = new InMemoryConceptStore();
        store.save(new ConceptRecord("Catalog", catalogA.toString(), "tenant-a", Map.of("id", catalogA.toString())));
        store.save(new ConceptRecord("Catalog", catalogOfTenantB.toString(), "tenant-b", Map.of("id", catalogOfTenantB.toString())));
        store.save(new ConceptRecord("Product", productA.toString(), "tenant-a",
                Map.of("id", productA.toString(), "name", "Widget")));
        CompiledModel uuidModel = uuidModel(null);
        GeneratedCrudRuntimeSupport support = new GeneratedCrudRuntimeSupport(() -> uuidModel, kernelRunner(), null, null, null, null)
                .withConceptGateway(new DefaultConceptGateway(store));
        ExecutionContext tenantA = new ExecutionContext("tenant-a", "u1", Map.of(), Set.of("EDITOR"));

        // Positive control: the same calls on a source that exists in the caller's tenant work.
        support.addBondMember("Catalog", catalogA, "products", productA, tenantA);
        assertEquals(List.of(productA), support.listBondMembers("Catalog", catalogA, "products", tenantA));
        support.replaceBondMembers("Catalog", catalogA, "products", List.of(), tenantA);
        assertEquals(List.of(), support.listBondMembers("Catalog", catalogA, "products", tenantA));

        // A source that exists nowhere, and one that exists only in ANOTHER tenant, are refused alike, on add and replace.
        for (UUID missingSource : List.of(unknownCatalog, catalogOfTenantB)) {
            GeneratedCrudRuntimeSupport.InvariantViolationException refusedAdd = assertThrows(
                    GeneratedCrudRuntimeSupport.InvariantViolationException.class,
                    () -> support.addBondMember("Catalog", missingSource, "products", productA, tenantA));
            assertEquals("bond_source_not_found", refusedAdd.violations().get(0).code());
            assertEquals(422, refusedAdd.statusCode());
            GeneratedCrudRuntimeSupport.InvariantViolationException refusedReplace = assertThrows(
                    GeneratedCrudRuntimeSupport.InvariantViolationException.class,
                    () -> support.replaceBondMembers("Catalog", missingSource, "products", List.of(productA), tenantA));
            assertEquals("bond_source_not_found", refusedReplace.violations().get(0).code());
            // Nothing is left behind: the list reads the map directly (it does not check the source), and the target
            // exists in tenant-a, so a stored entry under (tenant-a, junction, missingSource) would be listed here.
            assertEquals(List.of(), support.listBondMembers("Catalog", missingSource, "products", tenantA),
                    "a refused membership must not leave an orphan entry in the map");
        }
        // The source being absent is reported before the target is looked at, and the refusal is worded the same
        // for "nowhere" and "other tenant" -- it never confirms the other tenant's row exists.
        assertEquals(
                assertThrows(GeneratedCrudRuntimeSupport.InvariantViolationException.class,
                        () -> support.addBondMember("Catalog", unknownCatalog, "products", productA, tenantA))
                        .violations().get(0).message(),
                assertThrows(GeneratedCrudRuntimeSupport.InvariantViolationException.class,
                        () -> support.addBondMember("Catalog", catalogOfTenantB, "products", productA, tenantA))
                        .violations().get(0).message());
    }

    /**
     * The JDBC engine's membership checks are tenant + existence only ({@code bondTargetExistsForTenant}: SELECT 1 ...
     * WHERE id = ? AND tenant_id = ?, and the list is a tenant-only join), so a writer who may edit the Catalog but whose
     * role the Product's {@code access.read} keeps out links and lists products exactly as an admin does. The in-memory
     * engine used the target's STRICT read (access.read + field visibility), so every add/replace answered
     * bond_target_not_found for that writer and the list hid the member -- and a multiple reference has no
     * {@code linkWithoutRead} opt-out to escape it.
     */
    @Test
    void inMemoryBondBehavesLikeTheJdbcJunctionForAWriterWhoCannotReadTheTarget() {
        UUID catalogId = UUID.randomUUID();
        UUID productA = UUID.randomUUID();
        UUID productA2 = UUID.randomUUID();
        UUID productOfTenantB = UUID.randomUUID();
        InMemoryConceptStore store = new InMemoryConceptStore();
        store.save(new ConceptRecord("Catalog", catalogId.toString(), "tenant-a", Map.of("id", catalogId.toString())));
        store.save(new ConceptRecord("Product", productA.toString(), "tenant-a",
                Map.of("id", productA.toString(), "name", "Widget")));
        store.save(new ConceptRecord("Product", productA2.toString(), "tenant-a",
                Map.of("id", productA2.toString(), "name", "Gadget")));
        store.save(new ConceptRecord("Product", productOfTenantB.toString(), "tenant-b",
                Map.of("id", productOfTenantB.toString(), "name", "Foreign")));
        CompiledModel uuidModel = uuidModel("$user.roles.contains('ADMIN')");
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(store, uuidModel);
        GeneratedCrudRuntimeSupport support = new GeneratedCrudRuntimeSupport(() -> uuidModel, kernelRunner(), null, null, null, null)
                .withConceptGateway(gateway)
                .withFieldDefaults(ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(uuidModel));
        ExecutionContext writer = new ExecutionContext("tenant-a", "w1", Map.of(), Set.of("EDITOR"));
        ExecutionContext admin = new ExecutionContext("tenant-a", "ad1", Map.of(), Set.of("ADMIN"));

        // Premise: the writer really cannot read the Product through the gateway's strict read; the admin can.
        ConceptReadRequest probe = new ConceptReadRequest("Product", productA.toString(), "tenant-a");
        assertTrue(gateway.read(probe, writer).isEmpty(), "premise: the Product's access.read keeps the writer out");
        assertTrue(gateway.read(probe, admin).isPresent(), "premise: the admin passes the same rule");

        // Like JDBC: tenant + existence is all a write needs, so the writer can link, replace and list.
        support.addBondMember("Catalog", catalogId, "products", productA, writer);
        assertEquals(List.of(productA), support.listBondMembers("Catalog", catalogId, "products", writer));
        support.replaceBondMembers("Catalog", catalogId, "products", List.of(productA, productA2), writer);
        assertEquals(Set.of(productA, productA2),
                Set.copyOf(support.listBondMembers("Catalog", catalogId, "products", writer)));
        assertEquals(2, support.listBondMembers("Catalog", catalogId, "products", writer).size());
        assertEquals(Set.of(productA, productA2),
                Set.copyOf(support.listBondMembers("Catalog", catalogId, "products", admin)),
                "the admin sees the very same members");

        // Existence and tenant still hold for that writer: a missing id and another tenant's row are refused alike.
        for (UUID refused : List.of(UUID.randomUUID(), productOfTenantB)) {
            GeneratedCrudRuntimeSupport.InvariantViolationException addRefused = assertThrows(
                    GeneratedCrudRuntimeSupport.InvariantViolationException.class,
                    () -> support.addBondMember("Catalog", catalogId, "products", refused, writer));
            assertEquals("bond_target_not_found", addRefused.violations().get(0).code());
            GeneratedCrudRuntimeSupport.InvariantViolationException replaceRefused = assertThrows(
                    GeneratedCrudRuntimeSupport.InvariantViolationException.class,
                    () -> support.replaceBondMembers("Catalog", catalogId, "products", List.of(productA, refused), writer));
            assertEquals("bond_target_not_found", replaceRefused.violations().get(0).code());
        }
        assertEquals(Set.of(productA, productA2),
                Set.copyOf(support.listBondMembers("Catalog", catalogId, "products", writer)),
                "a refused replace must not change the membership");
    }

    private static CompiledModel uuidModel(String productReadRule) {
        List<CompiledField> productFields = List.of(
                new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                new CompiledField("name", "string", "String", false, false, false));
        CompiledConcept product = productReadRule == null
                ? new CompiledConcept("Product", "Product", "products", productFields)
                : new CompiledConcept("Product", "Product", "products", productFields,
                        List.of(), List.of(), null, null, null, null, List.of(),
                        new CompiledConceptAccess(productReadRule, null), null, null);
        CompiledReferenceSemantics products = new CompiledReferenceSemantics(
                "Product", true, null, List.of(), List.of(), null, null, List.of(), null, null, null, "restrict");
        CompiledConcept catalog = new CompiledConcept("Catalog", "Catalog", "catalogs",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("products", "reference", "java.util.UUID", false, false, false,
                                List.of(), "Product", products, null, null, List.of(), null, null)));
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put(product.getName(), product);
        concepts.put(catalog.getName(), catalog);
        return new CompiledModel("reg294-uuid", "1.0.0", "v1", concepts);
    }

    private GeneratedCrudRuntimeSupport inMemorySupport(DataSource source) {
        InMemoryConceptStore store = new InMemoryConceptStore();
        // the source row must exist in the caller's tenant: the in-memory twin of the junction's source FK
        store.save(new ConceptRecord("Catalog", catalogId.toString(), "tenant-a", Map.of("id", catalogId.toString())));
        store.save(new ConceptRecord("cat::Product", "p-a", "tenant-a", Map.of("id", "p-a", "skuId", "SKU-A")));
        store.save(new ConceptRecord("cat::Product", "p-a2", "tenant-a", Map.of("id", "p-a2", "skuId", "SKU-A2")));
        store.save(new ConceptRecord("cat::Product", "p-b", "tenant-b", Map.of("id", "p-b", "skuId", "SKU-B")));
        return new GeneratedCrudRuntimeSupport(
                GeneratedCrudRuntimeSupportBondMemberTenantScopeTest::model, kernelRunner(), null, null, null, source)
                .withConceptGateway(new DefaultConceptGateway(store));
    }

    private int tableCount(String table) throws SQLException {
        int count = 0;
        try (Connection connection = dataSource.getConnection();
             var tables = connection.getMetaData().getTables(null, null, "%", new String[] {"TABLE"})) {
            while (tables.next()) {
                if (table.equalsIgnoreCase(tables.getString("TABLE_NAME"))) {
                    count++;
                }
            }
        }
        return count;
    }

    private void createBusinessSchema() throws SQLException {
        execute("CREATE TABLE cat_products (id UUID PRIMARY KEY, sku_id VARCHAR(255) NOT NULL UNIQUE, "
                + "tenant_id VARCHAR(120) NOT NULL DEFAULT 'default')");
        execute("CREATE TABLE catalogs (id UUID PRIMARY KEY, tenant_id VARCHAR(120) NOT NULL DEFAULT 'default')");
        execute("""
                CREATE TABLE catalogs_product_skus (
                  source_id UUID NOT NULL,
                  target_sku_id VARCHAR(255) NOT NULL,
                  PRIMARY KEY (source_id, target_sku_id),
                  CONSTRAINT fk_catalog_product_source
                    FOREIGN KEY (source_id) REFERENCES catalogs (id) ON DELETE CASCADE,
                  CONSTRAINT fk_catalog_product_target
                    FOREIGN KEY (target_sku_id) REFERENCES cat_products (sku_id)
                )
                """);
    }

    private int junctionRowCount() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT COUNT(*) FROM catalogs_product_skus")) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static CompiledModel model() {
        CompiledField skuAnchor = new CompiledField(
                "skuId", "string", "String", false, true, true,
                List.of(), null, null, null, null, List.of(), null, "anchor");
        CompiledConcept product = new CompiledConcept(
                "cat::Product", "CatProduct", "cat_products",
                List.of(new CompiledField("id", "uuid", "java.util.UUID", true, true, false), skuAnchor));
        CompiledReferenceSemantics productSkus = new CompiledReferenceSemantics(
                "cat::Product", true, null, List.of(), List.of(), null, null, List.of(), null, null,
                "skuId", "cascade");
        CompiledConcept catalog = new CompiledConcept(
                "Catalog", "Catalog", "catalogs",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("productSkus", "reference", "String", false, false, false,
                                List.of(), "cat::Product", productSkus, null, null, List.of(), null, null)));
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put(product.getName(), product);
        concepts.put(catalog.getName(), catalog);
        return new CompiledModel("reg294", "1.0.0", "v1", concepts);
    }

    private static KernelRunner kernelRunner() {
        return new KernelRunner((EventBus) event -> {
        }, new InvariantEngine() {
            @Override
            public List<String> evaluate(String entityName, Object payload) {
                return List.of();
            }
        });
    }

    private static void callAsTenant(String tenantId) {
        Map<String, Object> claims = Map.of("tenant_id", tenantId);
        HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAttribute" -> CLAIMS_ATTRIBUTE.equals(args[0]) ? claims : null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }
}
