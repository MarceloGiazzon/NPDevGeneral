package com.npdev.adapters.flowcompiled;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.ExecutionResult;
import com.npdev.kernel.ExecutionStatus;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.BulkheadStore;
import com.npdev.kernel.ports.CircuitBreakerStateStore;
import com.npdev.kernel.ports.CorrelationOwnershipStore;
import com.npdev.kernel.ports.FlowInstanceStore;
import com.npdev.kernel.ports.JsonCodec;
import com.npdev.kernel.procedures.DefaultProcedureExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A flow's create step starts a record in its lifecycle's initial state, as the REST create does, unless the state is one
 * the model itself wrote: a literal or a value the flow computed. A state the caller sent is not the model's, whichever
 * way the flow carries it to the write. An administrator and a {@code runAs: "system"} flow may name any state.
 */
class CompiledFlowCreateStateTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"createstate.test","version":"1.0",
             "concepts":[{"name":"Claim",
               "fields":[
                 {"name":"id","type":"string","id":true,"required":true},
                 {"name":"title","type":"string"},
                 {"name":"status","type":"enum","enumValues":["PENDING","APPROVED","REJECTED"]}],
               "lifecycle":{"statusField":"status",
                 "states":[{"value":"PENDING","initial":true},{"value":"APPROVED"},{"value":"REJECTED"}],
                 "transitions":[{"from":"PENDING","to":"APPROVED"},{"from":"PENDING","to":"REJECTED"}]}}],
             "capabilities":[{"name":"persistence","type":"PersistenceCapability","operations":["save"]}],
             "flows":[
              {"name":"FileAsSent","input":{"concept":"Claim","mode":"create"},"steps":[
                {"name":"save","type":"createConcept","scope":"Claim","input":"$input","output":"$saved"},
                {"name":"done","type":"return","value":"$saved"}]},
              {"name":"FileAsSentBySystem","runAs":"system","input":{"concept":"Claim","mode":"create"},"steps":[
                {"name":"save","type":"createConcept","scope":"Claim","input":"$input","output":"$saved"},
                {"name":"done","type":"return","value":"$saved"}]},
              {"name":"FilePreApproved","input":{"concept":"Claim","mode":"create"},"steps":[
                {"name":"row","type":"map","select":{"title":"$input.title","status":"APPROVED"},"output":"$row"},
                {"name":"save","type":"createConcept","scope":"Claim","input":"$row","output":"$saved"},
                {"name":"done","type":"return","value":"$saved"}]},
              {"name":"FileComputed","input":{"concept":"Claim","mode":"create"},"steps":[
                {"name":"verdict","type":"set","value":"concat('APPRO', 'VED')","output":"$verdict"},
                {"name":"row","type":"map","select":{"title":"$input.title","status":"$verdict"},"output":"$row"},
                {"name":"save","type":"createConcept","scope":"Claim","input":"$row","output":"$saved"},
                {"name":"done","type":"return","value":"$saved"}]},
              {"name":"FileRenamed","input":{"concept":"Claim","mode":"create"},"steps":[
                {"name":"row","type":"map","select":{"title":"$input.title","status":"$input.wanted"},"output":"$row"},
                {"name":"save","type":"createConcept","scope":"Claim","input":"$row","output":"$saved"},
                {"name":"done","type":"return","value":"$saved"}]},
              {"name":"FileCopiedBySet","input":{"concept":"Claim","mode":"create"},"steps":[
                {"name":"wanted","type":"set","value":"$input.wanted","output":"$wanted"},
                {"name":"row","type":"map","select":{"title":"$input.title","status":"$wanted"},"output":"$row"},
                {"name":"save","type":"createConcept","scope":"Claim","input":"$row","output":"$saved"},
                {"name":"done","type":"return","value":"$saved"}]}]}""";

    private static final ExecutionContext MEMBER = ExecutionContext.of("default", "mia");
    private static final ExecutionContext ADMIN =
            new ExecutionContext("default", "ada", Map.of(), Set.of("ADMIN"));

    private final List<Map<?, ?>> written = new ArrayList<>();
    private KernelRunner runner;

    @BeforeEach
    void setUp() throws Exception {
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        DefaultConceptGateway gateway = DefaultConceptGateway.governedBy(new InMemoryConceptStore(model), model);
        runner = new KernelRunner(
                event -> { },
                (entityName, payload) -> List.of(),
                new CompiledModelFlowDefinitionProvider(model),
                (call, state) -> {
                    written.add((Map<?, ?>) call.args().get(0));
                    return CapabilityResult.success(call.args().get(0));
                },
                com.npdev.kernel.ports.ExecutionTracer.NOOP, null,
                FlowInstanceStore.noop(), CorrelationOwnershipStore.noop(), CircuitBreakerStateStore.noop(),
                BulkheadStore.noop(), com.npdev.kernel.ports.IdempotencyStore.noop(), JsonCodec.noop(),
                (schema, payload) -> List.of())
                .withConceptGateway(gateway)
                .withProcedureExecutor(new DefaultProcedureExecutor(gateway));
    }

    private void assertRefused(String flow, Map<String, Object> input) {
        ExecutionResult result = runner.execute(flow, input, MEMBER);

        assertEquals(ExecutionStatus.INVARIANT_FAILED, result.getStatus(), flow + ": " + result);
        assertEquals("CONCEPT_LIFECYCLE_CREATE_STATE_INVALID",
                result.getInvariantViolations().get(0).code(), flow + ": " + result);
        assertEquals(0, written.size(), flow + " must write nothing");
    }

    private Object statusWritten(String flow, Map<String, Object> input, ExecutionContext context) {
        written.clear();
        ExecutionResult result = runner.execute(flow, input, context);

        assertEquals(ExecutionStatus.OK, result.getStatus(), flow + ": " + result.getCapabilityError()
                + " " + result.getInvariantViolations());
        assertEquals(1, written.size(), flow);
        return written.get(0).get("status");
    }

    @Test
    void aStateTheCallerSentIsRefusedHoweverTheFlowCarriesIt() {
        assertRefused("FileAsSent", Map.of("title", "t", "status", "APPROVED"));
        assertRefused("FileRenamed", Map.of("title", "t", "wanted", "APPROVED"));
        assertRefused("FileCopiedBySet", Map.of("title", "t", "wanted", "APPROVED"));
    }

    @Test
    void theInitialStateAndNoStateAreWhatAnyoneMayFile() {
        assertEquals("PENDING", statusWritten("FileAsSent", Map.of("title", "t", "status", "PENDING"), MEMBER));
        assertEquals(ExecutionStatus.OK, runner.execute("FileAsSent", Map.of("title", "t"), MEMBER).getStatus());
    }

    @Test
    void aStateTheModelWritesIsKept() {
        assertEquals("APPROVED", statusWritten("FilePreApproved", Map.of("title", "t"), MEMBER));
        // the literal is the model's even when the caller happens to send the same word
        assertEquals("APPROVED", statusWritten("FilePreApproved", Map.of("title", "APPROVED"), MEMBER));
        assertEquals("APPROVED", statusWritten("FileComputed", Map.of("title", "t"), MEMBER));
    }

    @Test
    void anAdministratorAndASystemFlowMayNameAnyState() {
        assertEquals("APPROVED", statusWritten("FileAsSent", Map.of("title", "t", "status", "APPROVED"), ADMIN));
        assertEquals("APPROVED",
                statusWritten("FileAsSentBySystem", Map.of("title", "t", "status", "APPROVED"), MEMBER));
    }
}
