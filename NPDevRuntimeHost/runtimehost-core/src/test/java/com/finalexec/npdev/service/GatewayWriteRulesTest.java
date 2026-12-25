package com.finalexec.npdev.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.acceptance.InProcessAcceptanceRunner;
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
import com.npdev.kernel.concepts.ConceptGatewaySemanticException;
import com.npdev.kernel.concepts.ConceptListRequest;
import com.npdev.kernel.concepts.ConceptReadRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptStoreUniqueViolationException;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-397, the write paths that do not go through REST: {@code ConceptGateway.save} (a flow's {@code set} step, panel
 * rows, aggregate commit, batch update, import, seeds, procedures) and a flow {@code input} update refuse what REST
 * refuses -- conflicts(), scope.exists(), unique(a,b), a transition guard and requiredPayload.
 */
class GatewayWriteRulesTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"gatewayrules.test","version":"1.0",
             "concepts":[
              {"name":"Room","fields":[
                {"name":"id","type":"uuid","id":true,"required":true},
                {"name":"name","type":"string","required":true}]},
              {"name":"Booking","fields":[
                {"name":"id","type":"uuid","id":true,"required":true},
                {"name":"roomId","type":"uuid","required":true},
                {"name":"startsAt","type":"datetime","required":true},
                {"name":"minutes","type":"int","required":true},
                {"name":"weekDay","type":"string","required":true},
                {"name":"slot","type":"string","required":true},
                {"name":"status","type":"enum","enumValues":["OPEN","CONFIRMED","DONE","CANCELLED"]},
                {"name":"reviewMode","type":"string"},
                {"name":"note","type":"string"},
                {"name":"ownerName","type":"string"}],
               "lifecycle":{"statusField":"status",
                 "states":[{"value":"OPEN","initial":true},{"value":"CONFIRMED"},{"value":"DONE","terminal":true},
                           {"value":"CANCELLED","terminal":true}],
                 "transitions":[
                   {"from":"OPEN","to":"CONFIRMED","guard":"reviewMode == 'manual'"},
                   {"from":"CONFIRMED","to":"DONE","requiredPayload":["note"]},
                   {"from":"OPEN","to":"CANCELLED",
                    "guard":"ownerName == $user.id || $user.roles.contains('Dispatcher') || $user.isSystem"}]},
               "invariants":[
                {"name":"NoOverlap","expr":"!conflicts(roomId, startsAt, minutes, id)"},
                {"name":"RoomExists","expr":"scope.exists(\\"Room\\", \\"id\\", roomId)"},
                {"name":"OnePerSlot","type":"unique","fields":["weekDay","slot"]}]}],
             "capabilities":[
              {"name":"persistence","type":"PersistenceCapability","operations":["save"],"adapter":"inmemory"}],
             "flows":[
              {"name":"ConfirmBooking","steps":[
                {"name":"confirm","type":"updateConcept","scope":"Booking","id":"$input.id",
                 "set":{"status":"CONFIRMED"},"output":"$row"},
                {"name":"ret","type":"return","value":"$input"}]},
              {"name":"MoveBooking","steps":[
                {"name":"move","type":"updateConcept","scope":"Booking","id":"$input.id",
                 "set":{"startsAt":"$input.startsAt"},"output":"$row"},
                {"name":"ret","type":"return","value":"$input"}]},
              {"name":"ReviseBooking","input":{"concept":"Booking","mode":"update"},"steps":[
                {"name":"apply","type":"updateConcept","scope":"Booking","input":"$input","output":"$updated"},
                {"name":"ret","type":"return","value":"$updated"}]}]}""";

    private static final String TENANT = "tenant-a";
    private static final ExecutionContext ALICE = ExecutionContext.of(TENANT, "alice");
    private static final ExecutionContext BOB = ExecutionContext.of(TENANT, "bob");

    private static final String ROOM = "11111111-1111-1111-1111-111111111111";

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

    /** The wiring of a generated app: one store, one gateway with its invariant engine, the persistence adapter. */
    private void wire(String storage) {
        LiveConceptGatewaySemanticPolicy policy =
                new LiveConceptGatewaySemanticPolicy(() -> model, SequenceAllocator.inMemory());
        ConceptStore store;
        BiFunction<Object, Object, Object> save;
        if ("sql".equals(storage)) {
            SqlDialects.setActive(H2Dialect.INSTANCE);
            DriverManagerDataSource dataSource = new DriverManagerDataSource("jdbc:h2:mem:gatewayrules"
                    + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            jdbc.execute("CREATE TABLE rooms (id UUID PRIMARY KEY, name VARCHAR(64), "
                    + "tenant_id VARCHAR(64) NOT NULL, row_version BIGINT DEFAULT 0)");
            jdbc.execute("CREATE TABLE bookings (id UUID PRIMARY KEY, room_id UUID, "
                    + "starts_at TIMESTAMP WITH TIME ZONE, minutes INT, week_day VARCHAR(16), slot VARCHAR(16), "
                    + "status VARCHAR(16), review_mode VARCHAR(16), note VARCHAR(64), owner_name VARCHAR(64), "
                    + "tenant_id VARCHAR(64) NOT NULL, row_version BIGINT DEFAULT 0)");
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
        gateway.save(new ConceptWriteRequest("Room", ROOM, TENANT, Map.of("id", ROOM, "name", "Blue")), ALICE);
    }

    private static Map<String, Object> booking(String startsAt, String weekDay, String slot) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", UUID.randomUUID().toString());
        data.put("roomId", ROOM);
        data.put("startsAt", startsAt);
        data.put("minutes", 60);
        data.put("weekDay", weekDay);
        data.put("slot", slot);
        data.put("reviewMode", "auto");
        data.put("ownerName", "alice");
        return data;
    }

    private ConceptRecord save(Map<String, Object> data, ExecutionContext context) {
        return gateway.save(new ConceptWriteRequest("Booking", String.valueOf(data.get("id")), TENANT, data), context);
    }

    /** The stored row with {@code changes} on top, saved as a panel or a procedure saves it. */
    private ConceptRecord change(Object id, Map<String, Object> changes, ExecutionContext context) {
        Map<String, Object> data = new LinkedHashMap<>(row(id).data());
        data.put("id", String.valueOf(id));
        data.putAll(changes);
        return save(data, context);
    }

    private ConceptRecord row(Object id) {
        return gateway.read(new ConceptReadRequest("Booking", String.valueOf(id), TENANT), ALICE).orElseThrow();
    }

    private String status(Object id) {
        return String.valueOf(row(id).data().get("status"));
    }

    private List<ConceptRecord> bookings() {
        return gateway.list(new ConceptListRequest("Booking", TENANT), ALICE);
    }

    private static String refusalCode(Runnable write) {
        return assertThrows(ConceptGatewaySemanticException.class, write::run).code();
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void aGatewaySaveRefusesARuleThatReadsOtherRowsAndStoresNothing(String storage) {
        wire(storage);
        Map<String, Object> first = booking("2030-01-07T10:00:00Z", "mon", "am");
        save(first, ALICE);

        assertEquals("CONCEPT_INVARIANT_REJECTED",
                refusalCode(() -> save(booking("2030-01-07T10:30:00Z", "tue", "am"), ALICE)), "conflicts()");
        Map<String, Object> noRoom = booking("2030-01-08T10:00:00Z", "tue", "pm");
        noRoom.put("roomId", "22222222-2222-2222-2222-222222222222");
        assertEquals("CONCEPT_INVARIANT_REJECTED", refusalCode(() -> save(noRoom, ALICE)), "scope.exists()");
        assertThrows(ConceptStoreUniqueViolationException.class,
                () -> save(booking("2030-01-09T10:00:00Z", "mon", "am"), ALICE), "unique(weekDay, slot)");
        assertEquals(1, bookings().size(), () -> "stored: " + bookings());

        save(booking("2030-01-07T11:00:00Z", "mon", "pm"), ALICE);
        change(first.get("id"), Map.of("note", "window seat"), ALICE); // does not collide with itself
        assertEquals(2, bookings().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void aGatewaySaveKeepsPayloadGuardsAndRequiredPayload(String storage) {
        wire(storage);
        Map<String, Object> first = booking("2030-01-07T10:00:00Z", "mon", "am");
        save(first, ALICE);
        Object id = first.get("id");

        assertEquals("CONCEPT_LIFECYCLE_GUARD_FAILED",
                refusalCode(() -> change(id, Map.of("status", "CONFIRMED"), ALICE)));
        assertEquals("OPEN", status(id));
        change(id, Map.of("status", "CONFIRMED", "reviewMode", "manual"), ALICE);

        assertEquals("CONCEPT_LIFECYCLE_PAYLOAD_REQUIRED",
                refusalCode(() -> change(id, Map.of("status", "DONE"), ALICE)));
        assertEquals("CONFIRMED", status(id));
        change(id, Map.of("status", "DONE", "note", "kept"), ALICE);
        assertEquals("DONE", status(id));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void seedingIsHeldToTheRulesButNotToUserGuards(String storage) {
        wire(storage);
        Map<String, Object> first = booking("2030-01-07T10:00:00Z", "mon", "am");
        save(first, ALICE);
        ExecutionContext seeding = ExecutionContext.seeding(TENANT);

        assertEquals("CONCEPT_INVARIANT_REJECTED",
                refusalCode(() -> save(booking("2030-01-07T10:30:00Z", "tue", "am"), seeding)));
        assertEquals("CONCEPT_LIFECYCLE_GUARD_FAILED",
                refusalCode(() -> change(first.get("id"), Map.of("status", "CONFIRMED"), seeding)),
                "a payload guard is a fact about the row, not about who writes");
        change(first.get("id"), Map.of("status", "CANCELLED", "ownerName", "carol"), seeding);
        assertEquals("CANCELLED", status(first.get("id")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void aFlowSetStepIsRefusedAsTheGatewayRefuses(String storage) {
        wire(storage);
        Map<String, Object> first = booking("2030-01-07T10:00:00Z", "mon", "am");
        save(first, ALICE);
        Map<String, Object> second = booking("2030-01-07T12:00:00Z", "mon", "pm");
        save(second, ALICE);

        ExecutionResult guarded = run("ConfirmBooking", Map.of("id", first.get("id")), ALICE);
        assertTrue(guarded.getStatus() != ExecutionStatus.OK, "a guarded status was set");
        assertEquals("OPEN", status(first.get("id")));

        ExecutionResult overlapping =
                run("MoveBooking", Map.of("id", second.get("id"), "startsAt", "2030-01-07T10:30:00Z"), ALICE);
        assertTrue(overlapping.getStatus() != ExecutionStatus.OK, "an overlapping booking was stored: " + bookings());
        assertTrue(String.valueOf(row(second.get("id")).data().get("startsAt")).startsWith("2030-01-07T12:00"),
                () -> "stored: " + row(second.get("id")).data());

        assertOk(run("MoveBooking", Map.of("id", second.get("id"), "startsAt", "2030-01-07T13:00:00Z"), ALICE));
        change(first.get("id"), Map.of("reviewMode", "manual"), ALICE);
        assertOk(run("ConfirmBooking", Map.of("id", first.get("id")), ALICE));
        assertEquals("CONFIRMED", status(first.get("id")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sql", "memory"})
    void aFlowInputUpdateKeepsTheLifecycleGuards(String storage) {
        wire(storage);
        Map<String, Object> first = booking("2030-01-07T10:00:00Z", "mon", "am");
        save(first, ALICE);
        Object id = first.get("id");

        assertLifecycleRefused(run("ReviseBooking", Map.of("id", id, "status", "CONFIRMED"), ALICE),
                "CONCEPT_LIFECYCLE_GUARD_FAILED");
        assertLifecycleRefused(run("ReviseBooking", Map.of("id", id, "status", "CANCELLED"), BOB),
                "CONCEPT_LIFECYCLE_GUARD_FAILED");
        assertLifecycleRefused(run("ReviseBooking", Map.of("id", id, "status", "DONE"), ALICE),
                "CONCEPT_LIFECYCLE_TRANSITION_INVALID");
        assertEquals("OPEN", status(id));

        assertOk(run("ReviseBooking", Map.of("id", id, "status", "CONFIRMED", "reviewMode", "manual"), ALICE));
        assertLifecycleRefused(run("ReviseBooking", Map.of("id", id, "status", "DONE"), ALICE),
                "CONCEPT_LIFECYCLE_PAYLOAD_REQUIRED");
        assertEquals("CONFIRMED", status(id));
        assertOk(run("ReviseBooking", Map.of("id", id, "status", "DONE", "note", "kept"), ALICE));

        // A guard naming the acting user is judged with that user's roles, as a `set` step judges it.
        Map<String, Object> other = booking("2030-01-08T10:00:00Z", "tue", "am");
        save(other, ALICE);
        assertOk(run("ReviseBooking", Map.of("id", other.get("id"), "status", "CANCELLED"),
                BOB.withRoles(Set.of("Dispatcher"))));
        assertEquals("CANCELLED", status(other.get("id")));
    }

    @Test
    void aModelTestRefusesWhatTheAppRefuses() {
        Map<String, Object> first = booking("2030-01-07T10:00:00Z", "mon", "am");
        Map<String, Object> second = booking("2030-01-07T12:00:00Z", "mon", "pm");
        first.put("status", "OPEN");
        second.put("status", "OPEN");

        Map<String, Object> observed = InProcessAcceptanceRunner.observe(model, Map.of(
                "given", List.of(
                        Map.of("concept", "Room", "rows", List.of(Map.of("id", ROOM, "name", "Blue"))),
                        Map.of("concept", "Booking", "rows", List.of(first, second))),
                "when", Map.of("flow", "MoveBooking", "tenant", TENANT,
                        "input", Map.of("id", second.get("id"), "startsAt", "2030-01-07T10:30:00Z"))));

        assertEquals(Boolean.FALSE, observed.get("ok"), () -> "the model test passed: " + observed);
    }

    private ExecutionResult run(String flow, Map<String, Object> input, ExecutionContext context) {
        return runner.execute(flow, new LinkedHashMap<>(input), context);
    }

    private static void assertLifecycleRefused(ExecutionResult result, String code) {
        assertEquals(ExecutionStatus.INVARIANT_FAILED, result.getStatus(),
                result.getError() + " " + result.getCapabilityError());
        assertEquals(code, result.getInvariantViolations().get(0).code());
    }

    private static void assertOk(ExecutionResult result) {
        assertEquals(ExecutionStatus.OK, result.getStatus(),
                result.getError() + " " + result.getInvariantViolations() + " " + result.getCapabilityError());
    }
}
