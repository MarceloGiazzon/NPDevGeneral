package com.finalexec.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.live.LiveChange;
import com.finalexec.live.LiveChangeHub;
import com.npdev.adapters.persistence.inproc.InMemoryPersistenceCapabilityAdapter;
import com.npdev.adapters.persistence.postgres.PostgresPersistenceCapabilityAdapter;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.concepts.ConceptGatewaySemanticPolicy;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.ports.PersistenceCapabilityContract;
import com.npdev.kernel.ports.TenantScope;
import com.npdev.kernel.storage.sql.H2Dialect;
import com.npdev.kernel.storage.sql.SqlDialects;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A flow's createConcept / updateConcept / persistence.delete writes through the persistence capability, not through
 * ConceptStore.save: the parent's {@code rollups[]} must follow those writes too, on both engines. Built from the same
 * bean methods a FinalApp boots with, so it fails if the wiring is lost.
 */
class FlowWriteRollupTest {

    private static final String TENANT = "acme";

    private static final String MODEL = """
        {
          "dslVersion": "3.0.0", "namespace": "demo.flowrollup", "version": "1.0",
          "concepts": [
            { "name": "Product", "fields": [
              { "name": "id", "type": "uuid", "id": true, "required": true },
              { "name": "name", "type": "string" },
              { "name": "stockOnHand", "type": "integer" },
              { "name": "noteCount", "type": "integer" } ],
              "rollups": [
                { "field": "stockOnHand", "from": "StockMovement", "via": "product", "fn": "sum", "of": "quantity" },
                { "field": "noteCount", "from": "Note", "via": "product" } ] },
            { "name": "StockMovement", "fields": [
              { "name": "id", "type": "uuid", "id": true, "required": true },
              { "name": "product", "type": "reference", "reference": { "target": "Product" } },
              { "name": "quantity", "type": "integer" } ] },
            { "name": "Note", "softDelete": true, "fields": [
              { "name": "id", "type": "uuid", "id": true, "required": true },
              { "name": "product", "type": "reference", "reference": { "target": "Product" } },
              { "name": "text", "type": "string" } ] }
          ]
        }
        """;

    private final LiveChangeHub hub = new LiveChangeHub(5, 16, 0, Runnable::run);
    private final String mint = UUID.randomUUID().toString();
    private final String sage = UUID.randomUUID().toString();
    private ModelHolder modelHolder;

    @BeforeEach
    void setUp() throws Exception {
        SqlDialects.setActive(H2Dialect.INSTANCE);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        modelHolder = new ModelHolder(model);
    }

    @AfterEach
    void tearDown() {
        SqlDialects.resetActiveForTesting();
        hub.shutdown();
    }

    private DataSource database() throws Exception {
        DataSource dataSource = new DriverManagerDataSource("jdbc:h2:mem:flow-rollup-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "sa", "");
        String platform = "tenant_id VARCHAR(120) NOT NULL, row_version BIGINT DEFAULT 0 NOT NULL, PRIMARY KEY (id))";
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE products (id UUID NOT NULL, name VARCHAR(255), stock_on_hand INTEGER, note_count INTEGER, " + platform);
            statement.execute("CREATE TABLE stock_movements (id UUID NOT NULL, product UUID, quantity INTEGER, " + platform);
            statement.execute("CREATE TABLE notes (id UUID NOT NULL, product UUID, text VARCHAR(255), deleted_at TIMESTAMP WITH TIME ZONE, " + platform);
        }
        return dataSource;
    }

    private PostgresPersistenceCapabilityAdapter jdbcFlowAdapter(DataSource dataSource, ConceptStore store) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("dataSource", dataSource);
        return (PostgresPersistenceCapabilityAdapter) new NpdevPluginConfig()
                .persistencePostgresRuntimePluginRealizationProvider(beans.getBeanProvider(DataSource.class), "jdbc",
                        modelHolder, store, beans.getBeanProvider(ConceptGatewaySemanticPolicy.class))
                .realize();
    }

    private InMemoryPersistenceCapabilityAdapter inMemoryFlowAdapter(ConceptStore store) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        return (InMemoryPersistenceCapabilityAdapter) new NpdevPluginConfig()
                .persistenceInMemoryRuntimePluginRealizationProvider(
                        modelHolder, store, beans.getBeanProvider(ConceptGatewaySemanticPolicy.class))
                .realize();
    }

    private void product(ConceptStore store, String id, String name) {
        store.save(new ConceptRecord("Product", id, TENANT, new LinkedHashMap<>(Map.of("id", id, "name", name))));
    }

    private static long number(ConceptStore store, String productId, String field) {
        Object value = store.findById(TENANT, "Product", productId).orElseThrow().data().get(field);
        return value == null ? -1 : ((Number) value).longValue();
    }

    /** The shape the kernel hands the adapter: the step's concept, and an entity stamped with the flow's tenant. */
    private static Map<String, Object> entity(Object... namesAndValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            out.put((String) namesAndValues[i], namesAndValues[i + 1]);
        }
        out.put("tenantId", TENANT);
        return out;
    }

    @Test
    void jdbcFlowCreateUpdateAndDeleteKeepTheParentRollupAndAnnounceTheRow() throws Exception {
        DataSource dataSource = database();
        ConceptStore store = new NpdevRuntimeModeConfig().jdbcConceptStore(dataSource, modelHolder, hub,
                new StaticListableBeanFactory().getBeanProvider(org.springframework.transaction.PlatformTransactionManager.class));
        PostgresPersistenceCapabilityAdapter flow = jdbcFlowAdapter(dataSource, store);
        product(store, mint, "Mint");
        product(store, sage, "Sage");
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();

        List<String> told = new ArrayList<>();
        hub.subscribe(TENANT, "u", List.of("StockMovement", "Product"), new LiveChangeHub.Sink() {
            @Override
            public void changed(LiveChange change) {
                told.add(change.concept() + " " + change.id());
            }

            @Override
            public void heartbeat() {
            }
        });

        flow.save("StockMovement", entity("id", first, "product", mint, "quantity", 5));
        flow.save("StockMovement", entity("id", second, "product", mint, "quantity", -2));
        assertEquals(3, number(store, mint, "stockOnHand"), "createConcept");
        assertTrue(told.containsAll(List.of("StockMovement " + first, "StockMovement " + second, "Product " + mint)),
                "the flow's rows and the recomputed parent are announced: " + told);

        flow.save("StockMovement", entity("id", first, "quantity", 9, PersistenceCapabilityContract.WRITE_MODE_KEY,
                PersistenceCapabilityContract.WRITE_MODE_UPDATE));
        assertEquals(7, number(store, mint, "stockOnHand"), "updateConcept");

        flow.save("StockMovement", entity("id", first, "product", sage, PersistenceCapabilityContract.WRITE_MODE_KEY,
                PersistenceCapabilityContract.WRITE_MODE_UPDATE));
        assertEquals(-2, number(store, mint, "stockOnHand"), "the parent the row left");
        assertEquals(9, number(store, sage, "stockOnHand"), "the parent the row moved to");

        assertEquals(Boolean.TRUE, flow.delete("StockMovement", first), "delete as the plugin engine calls it");
        assertEquals(0, number(store, sage, "stockOnHand"));
        assertEquals(Boolean.FALSE, flow.delete(TenantScope.of("other"), "StockMovement", second), "another tenant's row");
        assertEquals(-2, number(store, mint, "stockOnHand"));
        assertEquals(Boolean.TRUE, flow.delete(TenantScope.of(TENANT), "StockMovement", second));
        assertEquals(0, number(store, mint, "stockOnHand"));
    }

    @Test
    void jdbcFlowWriteOnTheParentCannotOverwriteItsRollup() throws Exception {
        DataSource dataSource = database();
        ConceptStore store = new NpdevRuntimeModeConfig().jdbcConceptStore(dataSource, modelHolder, hub,
                new StaticListableBeanFactory().getBeanProvider(org.springframework.transaction.PlatformTransactionManager.class));
        PostgresPersistenceCapabilityAdapter flow = jdbcFlowAdapter(dataSource, store);
        product(store, mint, "Mint");
        flow.save("StockMovement", entity("product", mint, "quantity", 4));

        flow.save("Product", entity("id", mint, "stockOnHand", 999, PersistenceCapabilityContract.WRITE_MODE_KEY,
                PersistenceCapabilityContract.WRITE_MODE_UPDATE));

        assertEquals(4, number(store, mint, "stockOnHand"));
    }

    @Test
    void jdbcFlowDeleteOfASoftDeleteRowKeepsTheRow() throws Exception {
        DataSource dataSource = database();
        ConceptStore store = new NpdevRuntimeModeConfig().jdbcConceptStore(dataSource, modelHolder, hub,
                new StaticListableBeanFactory().getBeanProvider(org.springframework.transaction.PlatformTransactionManager.class));
        PostgresPersistenceCapabilityAdapter flow = jdbcFlowAdapter(dataSource, store);
        product(store, mint, "Mint");
        String note = UUID.randomUUID().toString();
        flow.save("Note", entity("id", note, "product", mint, "text", "hello"));
        assertEquals(1, number(store, mint, "noteCount"));

        assertEquals(Boolean.TRUE, flow.delete(TenantScope.of(TENANT), "Note", note));

        assertEquals(0, number(store, mint, "noteCount"));
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM notes WHERE deleted_at IS NOT NULL")) {
            assertTrue(rows.next());
            assertEquals(1, rows.getInt(1), "flagged as deleted, not removed");
        }
    }

    @Test
    void inMemoryFlowWritesAgreeWithJdbc() {
        ConceptStore store = new NpdevRuntimeModeConfig().inMemoryConceptStore(modelHolder, hub);
        InMemoryPersistenceCapabilityAdapter flow = inMemoryFlowAdapter(store);
        product(store, mint, "Mint");
        product(store, sage, "Sage");
        String first = UUID.randomUUID().toString();

        flow.save("StockMovement", entity("id", first, "product", mint, "quantity", 5));
        assertEquals(5, number(store, mint, "stockOnHand"), "createConcept");
        flow.save("StockMovement", entity("id", first, "product", sage, PersistenceCapabilityContract.WRITE_MODE_KEY,
                PersistenceCapabilityContract.WRITE_MODE_UPDATE));
        assertEquals(0, number(store, mint, "stockOnHand"), "updateConcept, the parent the row left");
        assertEquals(5, number(store, sage, "stockOnHand"), "updateConcept, the parent the row moved to");

        assertEquals(Boolean.TRUE, flow.delete(TenantScope.of(TENANT), "StockMovement", first));
        assertEquals(0, number(store, sage, "stockOnHand"));
        assertTrue(store.findById(TENANT, "StockMovement", first).isEmpty());
    }
}
