package com.finalexec.npdev.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.db.JdbcBusinessConceptStore;
import com.npdev.adapters.flowcompiled.ModelBackedKernelRuntimeFactory;
import com.npdev.adapters.persistence.inproc.InMemoryPersistenceCapabilityAdapter;
import com.npdev.adapters.persistence.postgres.PostgresPersistenceCapabilityAdapter;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.CapabilityErrorKind;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.ExecutionResult;
import com.npdev.kernel.ExecutionStatus;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptListRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.concepts.LiveConceptGatewaySemanticPolicy;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.ports.SequenceAllocator;
import com.npdev.kernel.storage.sql.H2Dialect;
import com.npdev.kernel.storage.sql.SqlDialect;
import com.npdev.kernel.storage.sql.SqlDialects;
import com.npdev.runtime.support.CelInvariantEngine;
import com.npdev.runtime.support.ReloadableInvariantEngine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-397: a flow's createConcept / updateConcept step refuses what the REST create and update refuse -- a broken
 * expression invariant and a value another record already holds -- on the SQL store and on the in-memory one.
 */
class FlowConceptWriteInvariantTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"flowinvariants.test","version":"1.0",
             "concepts":[
              {"name":"Expense","fields":[
                {"name":"id","type":"uuid","id":true,"required":true},
                {"name":"title","type":"string","required":true},
                {"name":"amount","type":"int","required":true},
                {"name":"approved","type":"boolean","default":false},
                {"name":"doubled","type":"int","derivedExpression":"amount * 2"},
                {"name":"receipt","type":"string"}],
               "invariants":[
                {"name":"LargeNeedsApproval","expr":"amount <= 1000 || approved == true"},
                {"name":"DoubledCapped","expr":"doubled == null || doubled <= 10000"},
                {"name":"ReceiptOnce","type":"unique","fields":["receipt"]}]}],
             "capabilities":[
              {"name":"persistence","type":"PersistenceCapability","operations":["save"],"adapter":"inmemory"}],
             "flows":[
              {"name":"SubmitExpense","input":{"concept":"Expense","mode":"create"},"steps":[
                {"name":"save","type":"createConcept","scope":"Expense","input":"$input","output":"$saved"},
                {"name":"ret","type":"return","value":"$saved"}]},
              {"name":"SubmitExpenseOnce","input":{"concept":"Expense","mode":"create"},"steps":[
                {"name":"save","type":"createConcept","scope":"Expense","input":"$input","ifExists":"skip",
                 "output":"$saved"},
                {"name":"ret","type":"return","value":"$saved"}]},
              {"name":"ReviseExpense","input":{"concept":"Expense","mode":"update"},"steps":[
                {"name":"apply","type":"updateConcept","scope":"Expense","input":"$input","output":"$updated"},
                {"name":"ret","type":"return","value":"$updated"}]}]}""";

    private static final ExecutionContext ALICE = ExecutionContext.of("tenant-a", "alice");

    private SqlDialect previousDialect;
    private CompiledModel model;
    private ConceptGateway gateway;
    private KernelRunner runner;

    @BeforeEach
    void setUp() throws Exception {
        previousDialect = SqlDialects.active();
        model = new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
    }

    @AfterEach
    void tearDown() {
        SqlDialects.setActive(previousDialect);
    }

    /** The wiring of a generated app: one concept store, its persistence adapter, the model's flows and invariants. */
    private void wire(String storage) {
        LiveConceptGatewaySemanticPolicy policy =
                new LiveConceptGatewaySemanticPolicy(() -> model, SequenceAllocator.inMemory());
        ConceptStore store;
        BiFunction<Object, Object, Object> save;
        if ("sql".equals(storage)) {
            SqlDialects.setActive(H2Dialect.INSTANCE);
            DriverManagerDataSource dataSource = new DriverManagerDataSource("jdbc:h2:mem:flowinvariants"
                    + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
            new JdbcTemplate(dataSource).execute("CREATE TABLE expenses (id UUID PRIMARY KEY, title VARCHAR(64), "
                    + "amount INT, approved BOOLEAN, doubled INT, receipt VARCHAR(64), tenant_id VARCHAR(64) NOT NULL, "
                    + "row_version BIGINT DEFAULT 0)");
            store = new JdbcBusinessConceptStore(dataSource, model);
            PostgresPersistenceCapabilityAdapter adapter =
                    new PostgresPersistenceCapabilityAdapter(dataSource, model, H2Dialect.INSTANCE);
            adapter.setSemanticPolicy(policy);
            adapter.setConceptStore(store);
            save = adapter::save;
        } else {
            store = new InMemoryConceptStore(model);
            InMemoryPersistenceCapabilityAdapter adapter = new InMemoryPersistenceCapabilityAdapter(model, store);
            adapter.setSemanticPolicy(policy);
            save = adapter::save;
        }
        gateway = DefaultConceptGateway.governedBy(store, model);
        ReloadableInvariantEngine invariants = new ReloadableInvariantEngine(model,
                (tenantId, conceptName) -> CelInvariantEngine.Lookups.fromConceptStore(store, tenantId, conceptName));
        runner = ModelBackedKernelRuntimeFactory.createKernelRunner(model, event -> { }, invariants, (call, state) -> {
            try {
                // As the app's dispatchers do for a save that names no concept: the step's concept is in the state.
                return CapabilityResult.success(save.apply(state.get("_npdevEntityName"), call.args().get(0)));
            } catch (RuntimeException failed) {
                return CapabilityResult.failure("CAPABILITY_EXECUTION_FAILED", String.valueOf(failed.getMessage()),
                        CapabilityErrorKind.CONTRACT, Map.of());
            }
        }).withConceptGateway(gateway);
    }

    private ExecutionResult run(String flow, Map<String, Object> input) {
        return runner.execute(flow, new java.util.LinkedHashMap<>(input), ALICE);
    }

    private List<ConceptRecord> rows() {
        return gateway.list(new ConceptListRequest("Expense", "tenant-a"), ALICE);
    }

    private static void assertOk(ExecutionResult result) {
        assertEquals(ExecutionStatus.OK, result.getStatus(),
                result.getError() + " " + result.getInvariantViolations() + " " + result.getCapabilityError());
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void aFlowCreateRefusesABrokenInvariantAndStoresNothing(String storage) {
        wire(storage);

        ExecutionResult refused = run("SubmitExpense", Map.of("title", "laptop", "amount", 5000));

        assertEquals(ExecutionStatus.INVARIANT_FAILED, refused.getStatus(), String.valueOf(refused.getCapabilityError()));
        assertTrue(rows().isEmpty(), () -> "stored: " + rows());

        assertOk(run("SubmitExpense", Map.of("title", "pen", "amount", 5)));
        assertEquals(1, rows().size());
        assertEquals(Boolean.FALSE, rows().get(0).data().get("approved"), "the default is stored");
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void aFlowUpdateRefusesABrokenInvariantAndLeavesTheRow(String storage) {
        wire(storage);
        assertOk(run("SubmitExpense", Map.of("title", "desk", "amount", 500)));
        String id = rows().get(0).id();

        ExecutionResult refused = run("ReviseExpense", Map.of("id", id, "amount", 5000));

        assertEquals(ExecutionStatus.INVARIANT_FAILED, refused.getStatus(), String.valueOf(refused.getCapabilityError()));
        assertEquals(500, ((Number) rows().get(0).data().get("amount")).intValue());

        assertOk(run("ReviseExpense", Map.of("id", id, "amount", 5000, "approved", true)));
        assertEquals(5000, ((Number) rows().get(0).data().get("amount")).intValue());
        // The stored approval is what a later change of the amount alone is judged with, and the derived value is
        // computed again, stored, and judged -- as a REST update does.
        assertOk(run("ReviseExpense", Map.of("id", id, "amount", 4000)));
        assertEquals(8000, ((Number) rows().get(0).data().get("doubled")).intValue());

        ExecutionResult overCap = run("ReviseExpense", Map.of("id", id, "amount", 6000));

        assertEquals(ExecutionStatus.INVARIANT_FAILED, overCap.getStatus(), String.valueOf(overCap.getCapabilityError()));
        assertEquals(4000, ((Number) rows().get(0).data().get("amount")).intValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void aFlowWriteRefusesAUniqueValueAnotherRecordHoldsAndSkipStillSkips(String storage) {
        wire(storage);
        assertOk(run("SubmitExpense", Map.of("title", "taxi", "amount", 40, "receipt", "R-1")));
        assertOk(run("SubmitExpense", Map.of("title", "bus", "amount", 4, "receipt", "R-2")));

        ExecutionResult second = run("SubmitExpense", Map.of("title", "taxi again", "amount", 40, "receipt", "R-1"));
        assertTrue(second.getStatus() != ExecutionStatus.OK, "a taken receipt was stored: " + rows());
        assertEquals(2, rows().size());

        assertOk(run("SubmitExpenseOnce", Map.of("title", "taxi again", "amount", 40, "receipt", "R-1")));
        assertEquals(2, rows().size());

        String busId = rows().stream().filter(row -> "bus".equals(row.data().get("title"))).findFirst()
                .orElseThrow().id();
        ExecutionResult taken = run("ReviseExpense", Map.of("id", busId, "receipt", "R-1"));
        assertTrue(taken.getStatus() != ExecutionStatus.OK, "a taken receipt was written over: " + rows());
        assertOk(run("ReviseExpense", Map.of("id", busId, "receipt", "R-2", "title", "bus ticket")));
    }
}
