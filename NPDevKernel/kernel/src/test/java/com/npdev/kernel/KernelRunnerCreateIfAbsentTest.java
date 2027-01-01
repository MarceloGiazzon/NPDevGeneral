package com.npdev.kernel;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledConceptAccess;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.BulkheadStore;
import com.npdev.kernel.ports.CircuitBreakerStateStore;
import com.npdev.kernel.ports.CorrelationOwnershipStore;
import com.npdev.kernel.ports.FlowInstanceStore;
import com.npdev.kernel.ports.JsonCodec;
import com.npdev.kernel.ports.PersistenceCapabilityContract;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * {@code createConcept} with {@code ifExists: "skip"} may only add a row: the adapter is told so, and because nobody's
 * row can be written over, an id that is already taken is a skip and not a refusal by the owner's rule.
 */
final class KernelRunnerCreateIfAbsentTest {

    private static final ExecutionContext BOB = ExecutionContext.of("default", "bob");

    private final List<Map<?, ?>> sent = new ArrayList<>();

    private ExecutionResult run(String ifExists, Map<String, Object> input, CapabilityResult answer) {
        CompiledConcept ticket = new CompiledConcept("Ticket", "Ticket", "tickets",
                List.of(new CompiledField("id", "string", "String", true, true, false),
                        new CompiledField("ownerId", "string", "String", false, true, false)),
                List.of(), List.of(), null, null, null, null, List.of(),
                new CompiledConceptAccess(null, "ownerId == $user.id"));
        CompiledModel model = new CompiledModel("test", "1.0.0", "1.0.0", Map.of("Ticket", ticket));
        InMemoryConceptStore store = new InMemoryConceptStore(model);
        store.save(new ConceptRecord("Ticket", "T1", "default", Map.of("id", "T1", "ownerId", "alice")));
        store.save(new ConceptRecord("Ticket", "T3", "default", Map.of("id", "T3", "ownerId", "bob")));

        FlowStepDefinition save = FlowStepDefinition.capabilityCall("save", "persistence", "save", "$input", "$saved")
                .withConceptWrite(new FlowStepDefinition.ConceptWrite(FlowStepDefinition.ConceptWrite.CREATE, List.of(), "Ticket"))
                .withCallOptions(null, ifExists);
        KernelRunner runner = new KernelRunner(
                event -> { },
                (entityName, payload) -> List.of(),
                new InMemoryFlowDefinitionProvider().register(new FlowDefinition("File", "Ticket",
                        List.of(save, FlowStepDefinition.returnValue("return", "$saved")), null, null)),
                (call, state) -> {
                    sent.add((Map<?, ?>) call.args().get(0));
                    return answer;
                },
                com.npdev.kernel.ports.ExecutionTracer.NOOP, null,
                FlowInstanceStore.noop(), CorrelationOwnershipStore.noop(), CircuitBreakerStateStore.noop(),
                BulkheadStore.noop(), com.npdev.kernel.ports.IdempotencyStore.noop(), JsonCodec.noop(),
                (schema, payload) -> List.of()).withConceptGateway(DefaultConceptGateway.governedBy(store, model));
        return runner.execute("File", input, BOB);
    }

    @Test
    void skipTellsTheAdapterToAddOnlyAndSomebodyElsesRowIsASkip() {
        ExecutionResult result = run("skip", Map.of("id", "T1", "ownerId", "bob"), CapabilityResult.failure(
                "ADAPTER", "Unique constraint violated: tickets already has id T1", CapabilityErrorKind.CONTRACT, Map.of()));

        assertEquals(ExecutionStatus.OK, result.getStatus(), String.valueOf(result.getCapabilityError()));
        assertEquals(PersistenceCapabilityContract.WRITE_MODE_INSERT,
                sent.get(0).get(PersistenceCapabilityContract.WRITE_MODE_KEY));
    }

    /**
     * A create step without {@code ifExists} used to write over the row its id names: a person who may write that row
     * (here its owner; in a pack, anyone holding the requester role) turned a create into an unjudged update of it.
     */
    @Test
    void aPlainCreateNeverWritesOverAnExistingRow() {
        ExecutionResult result = run(null, Map.of("id", "T3", "ownerId", "bob"), CapabilityResult.success(Map.of()));

        assertEquals(ExecutionStatus.CAPABILITY_FAILED, result.getStatus(), String.valueOf(result));
        assertEquals("CAPABILITY_CONTRACT_UNIQUE_VIOLATION", result.getCapabilityError().code());
        assertEquals(0, sent.size(), "nothing is written over the row");
    }

    @Test
    void theRowRuleStillJudgesWhatASkipStepWouldAdd() {
        ExecutionResult result = run("skip", Map.of("id", "T9", "ownerId", "alice"), CapabilityResult.success(Map.of()));

        assertEquals(ExecutionStatus.CAPABILITY_FAILED, result.getStatus());
        assertEquals("CAPABILITY_WRITE_SCOPE_DENIED", result.getCapabilityError().code());
        assertEquals(0, sent.size());
    }

    @Test
    void aPlainCreateCannotBeGivenAModeByItsPayload() {
        run(null, Map.of("id", "T2", "ownerId", "bob", PersistenceCapabilityContract.WRITE_MODE_KEY, "update"),
                CapabilityResult.success(Map.of()));

        assertFalse(sent.get(0).containsKey(PersistenceCapabilityContract.WRITE_MODE_KEY));
    }
}
