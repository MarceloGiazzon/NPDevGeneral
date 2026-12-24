package com.finalexec.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.npdev.service.PluginExecutionPolicyEvaluator;
import com.finalexec.npdev.service.RuntimePluginAdapterRegistry;
import com.finalexec.npdev.service.RuntimePluginExecutionSummaryStore;
import com.finalexec.npdev.service.RuntimePluginPackageRealizationService;
import com.finalexec.npdev.service.SandboxedCapabilityAdapter;
import com.finalexec.npdev.service.SandboxedPluginExecutionResult;
import com.finalexec.npdev.service.TimeBoundedPluginExecutionEngine;
import com.npdev.adapters.persistence.inproc.InMemoryPersistenceCapabilityAdapter;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.CapabilityRegistry;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.ExecutionResult;
import com.npdev.kernel.ExecutionStatus;
import com.npdev.kernel.FlowDefinition;
import com.npdev.kernel.FlowStepDefinition;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.RegistryCapabilityDispatcher;
import com.npdev.kernel.concepts.ConceptGatewaySemanticPolicy;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.BulkheadStore;
import com.npdev.kernel.ports.CircuitBreakerStateStore;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.ports.CorrelationOwnershipStore;
import com.npdev.kernel.ports.ExecutionTracer;
import com.npdev.kernel.ports.FlowInstanceStore;
import com.npdev.kernel.ports.IdempotencyStore;
import com.npdev.kernel.ports.JsonCodec;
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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-46: what a flow step reads or writes through the persistence capability belongs to the flow's tenant. Run the way
 * a FinalApp runs it: KernelRunner, the registry dispatcher, the plugin wrapper every persistence adapter sits in, and
 * the adapter the boot wiring realizes. Tenant {@code acme}'s flow knows the id and the email of {@code globex}'s row.
 */
class FlowReadTenantScopeTest {

    private static final String MODEL = """
        {
          "dslVersion": "3.0.0", "namespace": "demo.flowtenant", "version": "1.0",
          "concepts": [
            { "name": "Customer", "fields": [
              { "name": "id", "type": "uuid", "id": true, "required": true },
              { "name": "email", "type": "string" } ] }
          ]
        }
        """;

    private static final String MINE = "mine@acme.example";
    private static final String THEIRS = "theirs@globex.example";

    private final String mineId = UUID.randomUUID().toString();
    private final String theirsId = UUID.randomUUID().toString();
    private ModelHolder modelHolder;
    private TimeBoundedPluginExecutionEngine engine;

    @BeforeEach
    void setUp() throws Exception {
        SqlDialects.setActive(H2Dialect.INSTANCE);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        modelHolder = new ModelHolder(model);
        engine = new TimeBoundedPluginExecutionEngine(
                10_000, new PluginExecutionPolicyEvaluator(null, "dev", "", "", "", ""), new Summaries());
    }

    @AfterEach
    void tearDown() {
        engine.close();
        SqlDialects.resetActiveForTesting();
    }

    // ---- JDBC ----------------------------------------------------------------------------------------------------

    @Test
    void jdbcFindByIdReturnsOnlyTheFlowsTenantsRow() throws Exception {
        Object adapter = jdbcAdapter(database());

        Map<?, ?> own = (Map<?, ?>) run(adapter, "findById", List.of("Customer", "$input.id"), Map.of("id", mineId));
        assertNotNull(own, "control: the flow reads its own row");
        assertFalse(own.containsKey("tenant_id"), "the tenant column is filtered on, not handed to the flow");
        assertNull(run(adapter, "findById", List.of("Customer", "$input.id"), Map.of("id", theirsId)),
                "another tenant's row, by its id");
    }

    @Test
    void jdbcExistsAndUniqueDoNotSeeAnotherTenantsValue() throws Exception {
        Object adapter = jdbcAdapter(database());
        List<String> args = List.of("Customer", "email", "$input.email");

        assertEquals(true, run(adapter, "exists", args, Map.of("email", MINE)), "control");
        assertEquals(false, run(adapter, "unique", args, Map.of("email", MINE)), "control");
        assertEquals(false, run(adapter, "exists", args, Map.of("email", THEIRS)));
        assertEquals(true, run(adapter, "unique", args, Map.of("email", THEIRS)));
    }

    @Test
    void jdbcQueryCannotBeAimedAtAnotherTenantByTheFlowsInput() throws Exception {
        Object adapter = jdbcAdapter(database());
        List<String> args = List.of("Customer", "$input.criteria");

        assertEquals(List.of(MINE), emails(run(adapter, "query", args, Map.of("criteria", Map.of()))));
        // Two spellings of one column: the kernel overwrites "tenantId" in place, a later "tenant_id" used to win.
        Map<String, Object> criteria = new LinkedHashMap<>();
        criteria.put("tenantId", "anything");
        criteria.put("tenant_id", "globex");
        assertEquals(List.of(MINE), emails(run(adapter, "query", args, Map.of("criteria", criteria))));
        assertEquals(List.of(MINE), emails(run(adapter, "query", args, Map.of("criteria", Map.of("TENANT_ID", "globex")))));
    }

    @Test
    void jdbcSaveCannotWriteIntoAnotherTenant() throws Exception {
        DataSource dataSource = database();
        Object adapter = jdbcAdapter(dataSource);
        String newId = UUID.randomUUID().toString();
        Map<String, Object> entity = new LinkedHashMap<>();
        entity.put("id", newId);
        entity.put("email", "planted@acme.example");
        entity.put("tenantId", "anything");
        entity.put("tenant_id", "globex");

        run(adapter, "save", List.of("$input.entity"), Map.of("entity", entity));

        try (Connection connection = dataSource.getConnection();
             PreparedStatement read = connection.prepareStatement("select tenant_id from customers where id = ?")) {
            read.setObject(1, UUID.fromString(newId));
            try (ResultSet row = read.executeQuery()) {
                assertTrue(row.next(), "the row was saved");
                assertEquals("acme", row.getString(1), "a row is written under the flow's tenant, whatever its input says");
            }
        }
    }

    /** A save that names its concept is not stamped by the kernel, so the wrapper has to do it. */
    @Test
    void jdbcSaveWithAConceptCannotOverwriteAnotherTenantsRow() throws Exception {
        DataSource dataSource = database();
        Object adapter = jdbcAdapter(dataSource);

        ExecutionResult result = execute(adapter, "save", List.of("Customer", "$input.entity"),
                Map.of("entity", new LinkedHashMap<>(Map.of("id", theirsId, "email", "taken@acme.example"))));

        assertEquals(ExecutionStatus.CAPABILITY_FAILED, result.getStatus(), "the row is not the flow tenant's to change");
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery("select email from customers where tenant_id = 'globex'")) {
            assertTrue(row.next(), "globex keeps its row");
            assertEquals(THEIRS, row.getString(1), "another tenant's row, unchanged");
        }
    }

    // ---- in memory -----------------------------------------------------------------------------------------------

    /** The boot wiring gives the in-memory adapter the app's ConceptStore, which is where its rows are. */
    @Test
    void inMemoryAsBootedReadsTheFlowsOwnRowsAndNoOtherTenants() {
        ConceptStore store = new InMemoryConceptStore();
        // As the CRUD API writes a row: no tenant entry inside the data.
        store.save(new ConceptRecord("Customer", mineId, "acme",
                new LinkedHashMap<>(Map.of("id", mineId, "email", MINE))));
        store.save(new ConceptRecord("Customer", theirsId, "globex",
                new LinkedHashMap<>(Map.of("id", theirsId, "email", THEIRS, "tenantId", "globex"))));
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        Object adapter = new NpdevPluginConfig()
                .persistenceInMemoryRuntimePluginRealizationProvider(
                        modelHolder, store, beans.getBeanProvider(ConceptGatewaySemanticPolicy.class))
                .realize();
        // And one the flow creates itself.
        String madeId = UUID.randomUUID().toString();
        run(adapter, "save", List.of("$input.entity"),
                Map.of("entity", new LinkedHashMap<>(Map.of("id", madeId, "email", "made@acme.example"))));
        List<String> byId = List.of("Customer", "$input.id");
        List<String> byValue = List.of("Customer", "email", "$input.email");

        for (String own : new String[] {mineId, madeId}) {
            assertNotNull(run(adapter, "findById", byId, Map.of("id", own)), "own row by id");
        }
        assertEquals(true, run(adapter, "exists", byValue, Map.of("email", MINE)));
        assertEquals(false, run(adapter, "unique", byValue, Map.of("email", "made@acme.example")));
        assertEquals(List.of("made@acme.example", MINE),
                emails(run(adapter, "query", List.of("Customer", "$input.criteria"), Map.of("criteria", Map.of())))
                        .stream().map(String::valueOf).sorted().toList());

        assertNull(run(adapter, "findById", byId, Map.of("id", theirsId)));
        assertEquals(false, run(adapter, "exists", byValue, Map.of("email", THEIRS)));
        assertEquals(true, run(adapter, "unique", byValue, Map.of("email", THEIRS)));
        assertEquals(List.of(), run(adapter, "query", List.of("Customer", "$input.criteria"),
                Map.of("criteria", Map.of("email", THEIRS, "tenant_id", "globex"))));
    }

    /** Without a ConceptStore the adapter keeps the rows itself, so its tenant filter is what isolates them. */
    @Test
    void inMemoryOwnRowsAreReadOnlyByTheirTenant() {
        InMemoryPersistenceCapabilityAdapter adapter = new InMemoryPersistenceCapabilityAdapter();
        adapter.save(TenantScope.of("acme"), new LinkedHashMap<>(Map.of("id", mineId, "email", MINE)));
        adapter.save(TenantScope.of("globex"), new LinkedHashMap<>(Map.of("id", theirsId, "email", THEIRS)));
        // The one-argument save above files every row under the "default" concept.
        List<String> byId = List.of("default", "$input.id");
        List<String> byValue = List.of("default", "email", "$input.email");

        assertNotNull(run(adapter, "findById", byId, Map.of("id", mineId)), "control");
        assertNull(run(adapter, "findById", byId, Map.of("id", theirsId)));
        assertEquals(true, run(adapter, "exists", byValue, Map.of("email", MINE)), "control");
        assertEquals(false, run(adapter, "exists", byValue, Map.of("email", THEIRS)));
        assertEquals(true, run(adapter, "unique", byValue, Map.of("email", THEIRS)));
    }

    // ---- fixture -------------------------------------------------------------------------------------------------

    private DataSource database() throws Exception {
        DataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:flow-tenant-" + System.nanoTime()
                        + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE customers (id UUID NOT NULL, email VARCHAR(255), "
                    + "tenant_id VARCHAR(120) NOT NULL, row_version BIGINT DEFAULT 0 NOT NULL, PRIMARY KEY (id))");
            statement.execute("INSERT INTO customers (id, email, tenant_id) VALUES ('" + mineId + "', '" + MINE + "', 'acme')");
            statement.execute("INSERT INTO customers (id, email, tenant_id) VALUES ('" + theirsId + "', '" + THEIRS
                    + "', 'globex')");
        }
        return dataSource;
    }

    private Object jdbcAdapter(DataSource dataSource) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("dataSource", dataSource);
        return new NpdevPluginConfig()
                .persistencePostgresRuntimePluginRealizationProvider(beans.getBeanProvider(DataSource.class), "jdbc",
                        modelHolder, new InMemoryConceptStore(), beans.getBeanProvider(ConceptGatewaySemanticPolicy.class))
                .realize();
    }

    private static List<Object> emails(Object rows) {
        List<Object> out = new ArrayList<>();
        for (Object row : (List<?>) rows) {
            out.add(((Map<?, ?>) row).get("email"));
        }
        return out;
    }

    private Object run(Object adapter, String operation, List<String> args, Map<String, Object> input) {
        ExecutionResult result = execute(adapter, operation, args, input);
        assertEquals(ExecutionStatus.OK, result.getStatus(), () -> operation + ": " + result.getError());
        return result.getOutput();
    }

    /** One flow of tenant acme with one persistence step, through the same wrapper a boot puts around the adapter. */
    private ExecutionResult execute(Object adapter, String operation, List<String> args, Map<String, Object> input) {
        var contribution = new RuntimePluginAdapterRegistry.RegisteredAdapterContribution(
                "persistence-plugin", "1.0.0", "persistence", operation, "postgres", "persistence." + operation,
                "runtimeref", "persistencePostgresCapabilityAdapter");
        var realization = new RuntimePluginPackageRealizationService.RealizationSummaryItem(
                "persistence-plugin", "1.0.0", "persistence", operation, "postgres",
                "persistencePostgresCapabilityAdapter", false, "", "", "", "", "", "runtime-ref-direct",
                "runtime-ref-direct", "runtimeRefDirect");
        CapabilityRegistry registry = new CapabilityRegistry().register("persistence", "PersistenceCapability", "postgres",
                new SandboxedCapabilityAdapter(contribution, realization, adapter, engine));
        FlowDefinition flow = new FlowDefinition("Step", "Customer", List.of(
                FlowStepDefinition.capabilityCall(
                        "step", "persistence", "PersistenceCapability", "postgres", operation, args, "$out"),
                FlowStepDefinition.returnValue("return", "$out")), null, null);
        KernelRunner runner = new KernelRunner(
                event -> { }, (entityName, payload) -> List.of(), name -> Optional.of(flow),
                new RegistryCapabilityDispatcher(registry), ExecutionTracer.NOOP, null, FlowInstanceStore.noop(),
                CorrelationOwnershipStore.noop(), CircuitBreakerStateStore.noop(), BulkheadStore.noop(),
                IdempotencyStore.noop(), JsonCodec.noop(), (schema, payload) -> List.of());

        return runner.executeFlow("Step", input, ExecutionContext.of("acme", "user-a"));
    }

    private static final class Summaries implements RuntimePluginExecutionSummaryStore {
        private final List<SandboxedPluginExecutionResult.Summary> entries = new ArrayList<>();

        @Override
        public void append(SandboxedPluginExecutionResult.Summary summary) {
            entries.add(summary);
        }

        @Override
        public List<SandboxedPluginExecutionResult.Summary> recent(int limit) {
            return List.copyOf(entries.subList(0, Math.min(limit, entries.size())));
        }

        @Override
        public Map<String, Object> diagnostics() {
            return Map.of();
        }
    }
}
