package com.npdev.kernel;

import com.npdev.kernel.events.EventEnvelope;
import com.npdev.kernel.execution.FlowInstance;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.EventStore;
import com.npdev.kernel.ports.FlowInstanceStore;
import com.npdev.kernel.procedures.ProcedureExecutionResult;
import com.npdev.kernel.procedures.ProcedureStep;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A flow resumes after {@code awaitEvent} under a trusted ADMIN context (REG-56). Its concept steps, and the flows it
 * calls, must still be judged by the row and field rules as the person the flow runs for: a read or delete after the
 * wait must reach what it reached before it, not what an ADMIN reaches.
 */
class KernelRunnerActorAfterResumeTest {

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

    private final List<ExecutionContext> seen = new ArrayList<>();

    private void run(boolean calleeRunsAsSystem) {
        FlowStepDefinition delete = FlowStepDefinition.procedureStep(
                "delete", ProcedureStep.deleteConcept("delete", "Ticket", "input.id"), null);
        Stores stores = new Stores();
        KernelRunner runner = new KernelRunner(
                stores, (entityName, payload) -> List.of(),
                new InMemoryFlowDefinitionProvider()
                        .register(new FlowDefinition("Child", "Ticket", List.of(delete), null, null, calleeRunsAsSystem))
                        .register(new FlowDefinition("Parent", "Ticket", List.of(
                                delete,
                                FlowStepDefinition.awaitEvent("wait", "Approved", "approval"),
                                delete,
                                FlowStepDefinition.callFlow("call", "Child", "input", "answer")))),
                (call, state) -> CapabilityResult.success(null), stores, stores)
                .withProcedureExecutor((definition, input, context) -> {
                    seen.add(context);
                    return ProcedureExecutionResult.success(input, List.of());
                });
        ExecutionContext bob = ExecutionContext.of("default", "bob").withRoles(Set.of("USER"));

        ExecutionResult parked = runner.execute("Parent", Map.of("id", "T1", "correlationId", "corr-1"), bob);
        assertEquals(ExecutionStatus.WAITING_EVENT, parked.getStatus(), String.valueOf(parked.getError()));
        stores.append(new EventEnvelope("evt-1", "Approved", System.currentTimeMillis(), Map.of(), "corr-1",
                "test", "Parent", 0, "default", null));
        ExecutionResult resumed = runner.resumeExecution(parked.getExecutionId());

        assertEquals(ExecutionStatus.OK, resumed.getStatus(), String.valueOf(resumed.getError()));
        assertEquals(3, seen.size(), "before the wait, after it, and in the called flow");
    }

    @Test
    void conceptStepsAndCalledFlowsRunAsTheOriginalActorAfterTheWait() {
        run(false);

        for (ExecutionContext context : seen) {
            assertEquals("bob", context.actorId());
            assertEquals(Set.of("USER"), context.roles());
        }
    }

    @Test
    void aCalledFlowThatRunsAsTheSystemStillDoes() {
        run(true);

        assertEquals(true, ExecutionContext.isSystem(seen.get(2)));
    }
}
