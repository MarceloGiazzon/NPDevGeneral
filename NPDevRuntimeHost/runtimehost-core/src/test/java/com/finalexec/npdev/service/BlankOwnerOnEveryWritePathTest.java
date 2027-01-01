package com.finalexec.npdev.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.acceptance.InProcessAcceptanceRunner;
import com.finalexec.config.ModelHolder;
import com.finalexec.dataimport.DataImportService;
import com.finalexec.db.JdbcBusinessConceptStore;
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
import com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptWriteRequest;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.concepts.LiveConceptGatewaySemanticPolicy;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.ports.PermissionEvaluator;
import com.npdev.kernel.ports.SequenceAllocator;
import com.npdev.kernel.ports.TenantIsolationPolicy;
import com.npdev.kernel.storage.sql.H2Dialect;
import com.npdev.kernel.storage.sql.SqlDialect;
import com.npdev.kernel.storage.sql.SqlDialects;
import com.npdev.runtime.support.CelInvariantEngine;
import com.npdev.runtime.support.ReloadableInvariantEngine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code access.write: ownerId == $user.id} with {@code defaultExpression: "$user.id"}: a create that leaves the owner
 * blank is the caller's on every write path that is not the generated REST create (gateway save, a flow's
 * createConcept, an aggregate commit, an import), another person's login is refused, and so is an update that blanks
 * the owner. Both stores.
 */
class BlankOwnerOnEveryWritePathTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"blankowner.test","version":"1.0",
             "concepts":[
              {"name":"Claim","access":{"write":"ownerId == $user.id"},"fields":[
                {"name":"id","type":"uuid","id":true,"required":true},
                {"name":"ownerId","type":"string","defaultExpression":"$user.id"},
                {"name":"title","type":"string","required":true}],
               "composition":{"collections":[
                 {"name":"lines","concept":"ClaimLine","childField":"claimId","ownership":"owned"}]}},
              {"name":"ClaimLine","access":{"write":"ownerId == $user.id"},"fields":[
                {"name":"id","type":"uuid","id":true,"required":true},
                {"name":"claimId","type":"uuid"},
                {"name":"ownerId","type":"string","defaultExpression":"$user.id"},
                {"name":"title","type":"string"}]}],
             "capabilities":[
              {"name":"persistence","type":"PersistenceCapability","operations":["save"],"adapter":"inmemory"}],
             "flows":[
              {"name":"FileClaim","steps":[
                {"name":"file","type":"createConcept","scope":"Claim","input":"$input","output":"$row"},
                {"name":"ret","type":"return","value":"$input"}]},
              {"name":"FileClaimOnce","steps":[
                {"name":"file","type":"createConcept","scope":"Claim","input":"$input","ifExists":"skip","output":"$row"},
                {"name":"ret","type":"return","value":"$input"}]}],
             "dataImports":[
              {"name":"Claims","concept":"Claim","source":{"format":"csv"},
               "fields":{"title":"title","ownerId":"owner"}}]}""";

    private static final String TENANT = "tenant-a";
    private static final ExecutionContext ALICE = ExecutionContext.of(TENANT, "alice");
    private static final ExecutionContext BOB = ExecutionContext.of(TENANT, "bob");

    @TempDir
    Path temp;

    private SqlDialect previousDialect;
    private CompiledModel model;
    private ConceptStore store;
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

    /** The wiring of a generated app: one store, one gateway with its invariant engine, the persistence adapter. */
    private void wire(String storage) {
        LiveConceptGatewaySemanticPolicy policy =
                new LiveConceptGatewaySemanticPolicy(() -> model, SequenceAllocator.inMemory());
        BiFunction<Object, Object, Object> save;
        if ("sql".equals(storage)) {
            SqlDialects.setActive(H2Dialect.INSTANCE);
            DriverManagerDataSource dataSource = new DriverManagerDataSource("jdbc:h2:mem:blankowner"
                    + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            jdbc.execute("CREATE TABLE claims (id UUID PRIMARY KEY, owner_id VARCHAR(64), title VARCHAR(64), "
                    + "tenant_id VARCHAR(64) NOT NULL, row_version BIGINT DEFAULT 0)");
            jdbc.execute("CREATE TABLE claim_lines (id UUID PRIMARY KEY, claim_id UUID, owner_id VARCHAR(64), "
                    + "title VARCHAR(64), tenant_id VARCHAR(64) NOT NULL, row_version BIGINT DEFAULT 0)");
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
        ReloadableInvariantEngine invariants = new ReloadableInvariantEngine(model,
                (tenantId, conceptName) -> CelInvariantEngine.Lookups.fromConceptStore(store, tenantId, conceptName));
        gateway = new DefaultConceptGateway(store, PermissionEvaluator.allowAll(),
                TenantIsolationPolicy.STRICT_EQUALS, AuditLogStore.noop(), policy,
                com.npdev.kernel.concepts.ConceptGatewayTraceSink.noop())
                .withInvariantEngine(invariants);
        runner = InProcessAcceptanceRunner.attachKernel(new ProcedureRunner(model, gateway), model, store, gateway,
                (call, state) -> {
                    try {
                        return CapabilityResult.success(save.apply(state.get("_npdevEntityName"), call.args().get(0)));
                    } catch (RuntimeException failed) {
                        return CapabilityResult.failure("CAPABILITY_EXECUTION_FAILED",
                                String.valueOf(failed.getMessage()), CapabilityErrorKind.CONTRACT, Map.of());
                    }
                });
    }

    private static Map<String, Object> data(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    /** {@code title=owner} of every stored row. */
    private Map<String, String> owners(String concept) {
        return store.findAll(TENANT, concept).stream().collect(Collectors.toMap(
                record -> String.valueOf(record.data().get("title")),
                record -> String.valueOf(record.data().getOrDefault("ownerId",
                        record.data().get("owner_id")))));
    }

    private void save(String id, Map<String, Object> data, ExecutionContext context) {
        data.put("id", id);
        gateway.save(new ConceptWriteRequest("Claim", id, TENANT, data), context);
    }

    private static final String ID = "11111111-1111-1111-1111-111111111111";

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void aGatewaySave(String storage) {
        wire(storage);
        save(ID, data("title", "blank"), ALICE);
        save("22222222-2222-2222-2222-222222222222", data("title", "empty", "ownerId", ""), ALICE);
        assertEquals(Map.of("blank", "alice", "empty", "alice"), owners("Claim"));

        assertThrows(ConceptGatewayAccessDeniedException.class, () -> save(
                "33333333-3333-3333-3333-333333333333", data("title", "forged", "ownerId", "bob"), ALICE));
        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> save(ID, data("title", "blank", "ownerId", null), ALICE), "an update that blanks the owner");
        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> save(ID, data("title", "blank", "ownerId", ""), ALICE), "an update that empties the owner");
        assertEquals(Map.of("blank", "alice", "empty", "alice"), owners("Claim"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void aFlowsCreateConcept(String storage) {
        wire(storage);
        for (String flow : List.of("FileClaim", "FileClaimOnce")) {
            assertOk(run(flow, data("title", flow + " blank"), ALICE));
            assertOk(run(flow, data("title", flow + " own", "ownerId", "alice"), ALICE));
            ExecutionResult forged = run(flow, data("title", flow + " forged", "ownerId", "bob"), ALICE);
            assertEquals("CAPABILITY_WRITE_SCOPE_DENIED",
                    forged.getCapabilityError() == null ? String.valueOf(forged.getStatus())
                            : forged.getCapabilityError().code());
        }
        assertEquals(Map.of("FileClaim blank", "alice", "FileClaim own", "alice",
                "FileClaimOnce blank", "alice", "FileClaimOnce own", "alice"), owners("Claim"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void anAggregateCommit(String storage) {
        wire(storage);
        AggregateRuntime aggregates = new AggregateRuntime(model, gateway, null);
        aggregates.commit("Claim", data("id", ID, "title", "root",
                "lines", List.of(data("title", "line"), data("title", "empty", "ownerId", ""))), ALICE);
        assertEquals(Map.of("root", "alice"), owners("Claim"));
        assertEquals(Map.of("line", "alice", "empty", "alice"), owners("ClaimLine"));

        assertThrows(ConceptGatewayAccessDeniedException.class, () -> aggregates.commit(
                "Claim", data("title", "forged", "ownerId", "bob"), ALICE));
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> aggregates.commit(
                "Claim", data("id", ID, "title", "root", "ownerId", null), ALICE), "blanking the stored owner");
        assertEquals(Map.of("root", "alice"), owners("Claim"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void anImport(String storage) throws Exception {
        wire(storage);
        DataImportService imports = new DataImportService(
                new ModelHolder(model), gateway, new ObjectMapper(), temp.toString(), 1_000_000);
        String id = String.valueOf(imports.startFromUpload("Claims", new ByteArrayInputStream(
                "title,owner\nblank,\nown,alice\nforged,bob\n".getBytes(StandardCharsets.UTF_8)),
                "claims.csv", ALICE).get("id"));

        Map<String, Object> done = await(imports, id);

        assertEquals("SUCCEEDED", done.get("status"), String.valueOf(done));
        assertEquals(Map.of("blank", "alice", "own", "alice"), owners("Claim"), String.valueOf(done));
    }

    private static Map<String, Object> await(DataImportService imports, String id) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
        while (Instant.now().isBefore(deadline)) {
            Map<String, Object> run = imports.run(id).orElseThrow();
            String status = String.valueOf(run.get("status"));
            if (!status.equals("QUEUED") && !status.equals("RUNNING")) {
                return run;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("the import did not finish");
    }

    private ExecutionResult run(String flow, Map<String, Object> input, ExecutionContext context) {
        return runner.execute(flow, new LinkedHashMap<>(input), context);
    }

    private static void assertOk(ExecutionResult result) {
        assertEquals(ExecutionStatus.OK, result.getStatus(),
                result.getError() + " " + result.getInvariantViolations() + " " + result.getCapabilityError());
    }
}
