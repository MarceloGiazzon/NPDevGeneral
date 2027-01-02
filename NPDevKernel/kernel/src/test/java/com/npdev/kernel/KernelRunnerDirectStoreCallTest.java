package com.npdev.kernel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.events.EventEnvelope;
import com.npdev.kernel.execution.FlowInstance;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.EventStore;
import com.npdev.kernel.ports.FlowInstanceStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A flow step that calls the record store itself ({@code persistence.save}, not createConcept / updateConcept) is held to
 * the concept's write rules as the person the flow runs for. The authoring layer refuses such a step (REG-393); this is
 * the kernel's own check for a flow definition that reaches it anyway.
 */
class KernelRunnerDirectStoreCallTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"directstore.test","version":"1.0","concepts":[
              {"name":"Ticket","access":{"write":"ownerId == $user.id"},
               "lifecycle":{"statusField":"status",
                 "states":[{"value":"OPEN","initial":true},{"value":"DONE"},{"value":"CLOSED","terminal":true}],
                 "transitions":[{"from":"OPEN","to":"DONE"},{"from":"DONE","to":"CLOSED"}]},
               "fields":[
                 {"name":"id","type":"string","id":true,"required":true},
                 {"name":"ownerId","type":"string"},
                 {"name":"note","type":"string"},
                 {"name":"status","type":"enum","enumValues":["OPEN","DONE","CLOSED"]}]}]}""";

    private static final String TENANT = "default";
    private static final ExecutionContext ALICE = ExecutionContext.of(TENANT, "alice");
    private static final ExecutionContext BOB = ExecutionContext.of(TENANT, "bob");

    private CompiledModel model;
    private InMemoryConceptStore store;
    private final Stores stores = new Stores();
    private final List<CapabilityCall> dispatched = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        model = new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        store = new InMemoryConceptStore(model);
        seed("mine", "bob", "OPEN");
        seed("hers", "alice", "OPEN");
        seed("finished", "bob", "DONE");
        seed("shut", "bob", "CLOSED");
    }

    private void seed(String id, String owner, String status) {
        store.save(new ConceptRecord("Ticket", id, TENANT, data("id", id, "ownerId", owner, "status", status)));
    }

    private static Map<String, Object> data(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    private static FlowStepDefinition storeCall(String capability, String operation, String... args) {
        return FlowStepDefinition.capabilityCall(
                "raw", capability, "PersistenceCapability", operation, List.of(args), "saved");
    }

    private static FlowStepDefinition rawSave() {
        return storeCall("persistence", "save", "$input");
    }

    private KernelRunner runner(FlowDefinition... flows) {
        InMemoryFlowDefinitionProvider provider = new InMemoryFlowDefinitionProvider();
        for (FlowDefinition flow : flows) {
            provider.register(flow);
        }
        return new KernelRunner(
                stores, (entityName, payload) -> List.of(), provider,
                (call, state) -> {
                    dispatched.add(call);
                    return CapabilityResult.success(Map.of("id", "x"));
                }, stores, stores)
                .withConceptGateway(DefaultConceptGateway.governedBy(store, model));
    }

    private ExecutionResult run(FlowStepDefinition step, Map<String, Object> input, ExecutionContext context) {
        return runner(new FlowDefinition("Write", "Ticket", List.of(step))).execute("Write", input, context);
    }

    private void assertRefused(ExecutionResult result, String code) {
        assertEquals(ExecutionStatus.CAPABILITY_FAILED, result.getStatus(), String.valueOf(result.getError()));
        assertEquals(code, result.getCapabilityError().code());
        assertEquals(CapabilityErrorKind.AUTH, result.getCapabilityError().kind());
        assertEquals(0, dispatched.size(), "the store is never called");
    }

    private void assertSaved(ExecutionResult result) {
        assertEquals(ExecutionStatus.OK, result.getStatus(), String.valueOf(result.getError()));
        assertEquals(1, dispatched.size());
    }

    @Test
    void aNewRowNamingAnotherOwnerIsRefused() {
        assertRefused(run(rawSave(), data("id", "new", "ownerId", "alice"), BOB), "CAPABILITY_WRITE_SCOPE_DENIED");
    }

    @Test
    void aSaveOverSomebodyElsesRowIsRefusedEvenWhenThePayloadClaimsIt() {
        assertRefused(run(rawSave(), data("id", "hers", "ownerId", "bob"), BOB), "CAPABILITY_WRITE_SCOPE_DENIED");
    }

    @Test
    void theCallersOwnRowIsSaved() {
        assertSaved(run(rawSave(), data("id", "mine", "note", "x"), BOB));
    }

    @Test
    void theCallersOwnNewRowIsSaved() {
        assertSaved(run(rawSave(), data("id", "new", "ownerId", "bob"), BOB));
    }

    @Test
    void aClosedRecordIsRefused() {
        ExecutionResult result = run(rawSave(), data("id", "shut", "note", "x"), BOB);
        assertRefused(result, "CAPABILITY_WRITE_SCOPE_DENIED");
        assertEquals("RECORD_CLOSED", result.getCapabilityError().details().get("gatewayCode"));
    }

    @Test
    void aStatusChangeTheModelDoesNotDeclareIsRefused() {
        assertRefused(run(rawSave(), data("id", "finished", "status", "OPEN"), BOB), "CAPABILITY_WRITE_SCOPE_DENIED");
    }

    @Test
    void aNewRowMayNotStartInALaterState() {
        assertRefused(run(rawSave(), data("id", "new", "ownerId", "bob", "status", "DONE"), BOB),
                "CAPABILITY_WRITE_SCOPE_DENIED");
    }

    @Test
    void aRunAsSystemFlowMayStillSave() {
        FlowDefinition platform = new FlowDefinition("Write", "Ticket", List.of(rawSave()), null, null, true);
        assertSaved(runner(platform).execute("Write", data("id", "hers", "note", "x"), BOB));
    }

    @Test
    void thePlatformPrincipalMayStillSave() {
        assertSaved(run(rawSave(), data("id", "hers", "note", "x"), ExecutionContext.system(TENANT)));
    }

    @Test
    void theOtherOperationsOfTheStoreAreForThePlatformOnly() {
        for (String operation : List.of("delete", "findById", "query", "exists", "unique")) {
            assertRefused(run(storeCall("persistence", operation, "$input.concept", "$input.id"),
                    data("concept", "Ticket", "id", "hers"), BOB), "CAPABILITY_DIRECT_STORE_DENIED");
        }
        assertSaved(run(storeCall("persistence", "findById", "$input.concept", "$input.id"),
                data("concept", "Ticket", "id", "hers"), ExecutionContext.system(TENANT)));
    }

    /** A spelling the gateway does not know can still reach the table, so the caller never names the concept. */
    @Test
    void aSaveThatNamesItsOwnConceptIsRefused() {
        assertRefused(run(storeCall("persistence", "save", "$input.concept", "$input.row"),
                data("concept", "tickets", "row", data("id", "hers", "note", "x")), BOB),
                "CAPABILITY_DIRECT_STORE_DENIED");
    }

    @Test
    void theStoreUnderAnotherNameIsHeldToTheSameRules() {
        assertRefused(run(storeCall("pos::repo", "save", "$input"), data("id", "hers", "note", "x"), BOB),
                "CAPABILITY_WRITE_SCOPE_DENIED");
    }

    @Test
    void anotherCapabilityIsUntouched() {
        FlowStepDefinition send = FlowStepDefinition.capabilityCall(
                "send", "mail", "MailCapability", "save", List.of("$input"), "sent");
        assertSaved(run(send, data("id", "hers"), BOB));
    }

    @Test
    void aStepInsideALoopIsJudged() {
        FlowStepDefinition loop = FlowStepDefinition.forEach(
                "each", "$input.rows", "row", List.of(storeCall("persistence", "save", "$row")), 10);
        ExecutionResult result = run(loop, data("rows", List.of(data("id", "hers", "note", "x"))), BOB);
        // A loop reports the failure of its body in its own words, as it does for a createConcept step.
        assertEquals(ExecutionStatus.FAILED, result.getStatus());
        assertTrue(String.valueOf(result.getError()).contains("denied row-level write access"), result.getError());
        assertEquals(0, dispatched.size(), "the store is never called");
    }

    @Test
    void aCalledFlowIsJudgedAsTheSamePerson() {
        KernelRunner runner = runner(
                new FlowDefinition("Parent", "Ticket",
                        List.of(FlowStepDefinition.callFlow("call", "Child", "input", "answer"))),
                new FlowDefinition("Child", "Ticket", List.of(rawSave())));
        ExecutionResult result = runner.execute("Parent", data("id", "hers", "note", "x"), BOB);
        assertEquals(false, result.getStatus() == ExecutionStatus.OK, "the called flow is refused");
        assertEquals(0, dispatched.size());
    }

    /** A resumed flow runs under a trusted ADMIN context; the step is still judged as the person it runs for. */
    @Test
    void aStepAfterAWaitIsJudgedAsTheSamePerson() {
        KernelRunner runner = runner(new FlowDefinition("Write", "Ticket",
                List.of(FlowStepDefinition.awaitEvent("wait", "Approved", "approval"), rawSave())));
        ExecutionContext bob = ExecutionContext.of(TENANT, "bob").withRoles(Set.of("USER"));

        ExecutionResult parked = runner.execute(
                "Write", data("id", "hers", "note", "x", "correlationId", "corr-1"), bob);
        assertEquals(ExecutionStatus.WAITING_EVENT, parked.getStatus(), String.valueOf(parked.getError()));
        stores.append(new EventEnvelope("evt-1", "Approved", System.currentTimeMillis(), Map.of(), "corr-1",
                "test", "Write", 0, TENANT, null));

        assertRefused(runner.resumeExecution(parked.getExecutionId()), "CAPABILITY_WRITE_SCOPE_DENIED");
    }

    private static final class Stores implements EventBus, EventStore, FlowInstanceStore {
        private final List<EventEnvelope> events = new ArrayList<>();
        private final Map<String, FlowInstance> instances = new HashMap<>();

        @Override
        public void publish(EventEnvelope event) {
        }

        @Override
        public void append(EventEnvelope event) {
            events.add(event);
        }

        @Override
        public List<EventEnvelope> readByCorrelation(String correlationId) {
            return events.stream().filter(event -> correlationId.equals(event.correlationId())).toList();
        }

        @Override
        public List<EventEnvelope> readByEventName(String eventName) {
            return events.stream().filter(event -> eventName.equals(event.eventName())).toList();
        }

        @Override
        public void save(FlowInstance instance) {
            instances.put(instance.executionId(), instance);
        }

        @Override
        public void update(FlowInstance instance) {
            instances.put(instance.executionId(), instance);
        }

        @Override
        public Optional<FlowInstance> findByExecutionId(String executionId) {
            return Optional.ofNullable(instances.get(executionId));
        }

        @Override
        public List<FlowInstance> findWaitingByCorrelation(String correlationId) {
            return List.of();
        }

        @Override
        public List<FlowInstance> findWaitingByEvent(String eventName) {
            return List.of();
        }

        @Override
        public List<FlowInstance> findAllWaiting(int limit) {
            return List.of();
        }

        @Override
        public List<FlowInstance> findWaitingEligibleToResume(String tenantId, long nowEpochMs, int limit) {
            return List.of();
        }

        @Override
        public List<FlowInstance> findStaleWaiting(String tenantId, long olderThanEpochMs, int limit, int offset) {
            return List.of();
        }
    }
}
