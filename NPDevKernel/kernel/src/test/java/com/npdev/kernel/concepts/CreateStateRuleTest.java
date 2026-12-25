package com.npdev.kernel.concepts;

import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.procedures.DefaultProcedureExecutor;
import com.npdev.kernel.procedures.ProcedureDefinition;
import com.npdev.kernel.procedures.ProcedureExecutionResult;
import com.npdev.kernel.procedures.ProcedureStep;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A lifecycle says how a record moves; a create that could name any state skipped all of it (no transition, no guard,
 * no required values). The values a person typed may name only the initial state, or none.
 */
class CreateStateRuleTest {

    private static final ExecutionContext CLERK = new ExecutionContext("t1", "clerk", Map.of(), Set.of("USER"));

    private static ConfiguredConceptGatewaySemanticPolicy policy() {
        return new ConfiguredConceptGatewaySemanticPolicy(List.of(
                ConfiguredConceptGatewaySemanticPolicy.ConceptDefinition.of(
                        "Order",
                        List.of(
                                new ConfiguredConceptGatewaySemanticPolicy.FieldDefinition(
                                        "id", true, List.of(), null, null, null),
                                new ConfiguredConceptGatewaySemanticPolicy.FieldDefinition(
                                        "status", false, List.of("Draft", "Approved"), null, null, null)),
                        List.of(),
                        ConfiguredConceptGatewaySemanticPolicy.LifecycleDefinition.of(
                                "status",
                                "Draft",
                                List.of("Draft", "Approved"),
                                List.of(new ConfiguredConceptGatewaySemanticPolicy.StateTransition("Draft", "Approved")),
                                Map.of(),
                                Map.of()))));
    }

    private static ConceptWriteRequest order(String id, String status) {
        return new ConceptWriteRequest("Order", id, null,
                status == null ? Map.of("id", id) : Map.of("id", id, "status", status));
    }

    @Test
    void aCallerCannotCreateARecordInALaterState() {
        ConceptGateway gateway = ConceptGateways.inMemory(policy());

        ConceptGatewaySemanticException refused = assertThrows(ConceptGatewaySemanticException.class,
                () -> gateway.save(order("o-1", "Approved"), CLERK));

        assertEquals("CONCEPT_LIFECYCLE_CREATE_STATE_INVALID", refused.code());
        assertTrue(refused.getMessage().contains("Draft") && refused.getMessage().contains("Approved"),
                refused.getMessage());
        assertTrue(gateway.read(new ConceptReadRequest("Order", "o-1", null), CLERK).isEmpty());
    }

    @Test
    void aCreateThatOnlyAuthorizesRefusesItToo() {
        ConceptGateway gateway = ConceptGateways.inMemory(policy());

        ConceptGatewaySemanticException refused = assertThrows(ConceptGatewaySemanticException.class,
                () -> gateway.authorizeCreate(order("o-1", "Approved"), CLERK));

        assertEquals("CONCEPT_LIFECYCLE_CREATE_STATE_INVALID", refused.code());
    }

    @Test
    void theInitialStateOrNoneIsAccepted() {
        ConceptGateway gateway = ConceptGateways.inMemory(policy());

        assertEquals("Draft", gateway.save(order("o-1", "Draft"), CLERK).data().get("status"));
        assertEquals("Draft", gateway.save(order("o-2", null), CLERK).data().get("status"));
        // and the record still moves along its transition afterwards
        assertEquals("Approved", gateway.save(order("o-2", "Approved"), CLERK).data().get("status"));
    }

    @Test
    void administratorsAndThePlatformMayCreateInAnyDeclaredState() {
        ConceptGateway gateway = ConceptGateways.inMemory(policy());

        assertEquals("Approved", gateway.save(order("o-1", "Approved"),
                new ExecutionContext("t1", "a", Map.of(), Set.of("ADMIN"))).data().get("status"));
        assertEquals("Approved", gateway.save(order("o-2", "Approved"),
                new ExecutionContext("t1", "s", Map.of(), Set.of("SUPERUSER"))).data().get("status"));
        assertEquals("Approved", gateway.save(order("o-3", "Approved"),
                ExecutionContext.seeding("t1")).data().get("status"));
    }

    @Test
    void aProcedureMayCreateInAnyDeclaredStateAndLeavesNoMarkBehind() {
        ConceptGateway gateway = ConceptGateways.inMemory(policy());

        ProcedureExecutionResult result = new DefaultProcedureExecutor(gateway).execute(
                new ProcedureDefinition("RecordApprovedOrder", List.of(ProcedureStep.patchConcept(
                        "create", "Order", "$none", Map.of("status", "Approved"), "made", true))),
                Map.of(), CLERK);

        assertTrue(result.ok(), result.failureMessage());
        assertEquals("Approved", ((ConceptRecord) result.state().get("made")).data().get("status"));
        assertThrows(ConceptGatewaySemanticException.class, () -> gateway.save(order("o-9", "Approved"), CLERK));
    }

    @Test
    void anUndeclaredStateIsAlwaysRefused() {
        ConceptGateway gateway = ConceptGateways.inMemory(policy());
        ExecutionContext admin = new ExecutionContext("t1", "a", Map.of(), Set.of("ADMIN"));

        for (ExecutionContext context : List.of(CLERK, admin, ExecutionContext.seeding("t1"))) {
            assertThrows(ConceptGatewaySemanticException.class,
                    () -> gateway.save(order("o-1", "Invented"), context), context.actorId());
        }
    }
}
