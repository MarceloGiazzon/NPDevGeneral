package com.npdev.kernel;

import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.InvariantEngine;
import com.npdev.kernel.ports.MailMessage;
import com.npdev.kernel.ports.MailPayload;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A field nobody filled in is a null. Flow state and mail variables carry it, so neither may refuse it. */
class NullValueInFlowDataTest {

    /** A step that found nothing leaves a null under its output name; the rule check after it must still run. */
    @Test
    void anInvariantStepRunsWhenAnEarlierStepLeftANullInTheState() {
        EventBus eventBus = event -> {
        };
        InvariantEngine engine = (entityName, payload) -> List.of();
        InMemoryFlowDefinitionProvider flows = new InMemoryFlowDefinitionProvider()
                .register(new FlowDefinition(
                        "CheckAfterLookup",
                        "User",
                        List.of(
                                FlowStepDefinition.capabilityCall(
                                        "find-user",
                                        "persistence",
                                        "PersistenceCapability",
                                        "inmemory",
                                        "findById",
                                        List.of("$input"),
                                        "$found"
                                ),
                                FlowStepDefinition.invariant(
                                        "check-user",
                                        "User",
                                        FlowStepDefinition.InvariantCheckpoint.PRE,
                                        List.of("EmailRequired")
                                )
                        )
                ));
        KernelRunner runner = new KernelRunner(
                eventBus, engine, flows, (call, state) -> CapabilityResult.success(null));

        ExecutionResult result = runner.execute("CheckAfterLookup", Map.of("name", "Ana"));

        assertEquals(ExecutionStatus.OK, result.getStatus(), result.getError());
    }

    @Test
    void aMailTemplateVariableNobodyFilledInRendersAsEmptyText() {
        Map<String, Object> variables = new LinkedHashMap<>();
        variables.put("name", "Ana");
        variables.put("nickname", null);

        MailMessage message = MailPayload.parse(Map.of(
                "to", "ana@example.test",
                "subject", "Hello ${name}",
                "body", "[${nickname}]",
                "templateVars", variables
        ));

        MailMessage rendered = message.withRenderedTemplate();
        assertEquals("Hello Ana", rendered.subject());
        assertEquals("[]", rendered.body());
        assertTrue(rendered.templateVars().containsKey("nickname"));
    }
}
