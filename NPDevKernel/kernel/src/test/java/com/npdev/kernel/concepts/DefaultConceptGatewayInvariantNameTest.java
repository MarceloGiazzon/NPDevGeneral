package com.npdev.kernel.concepts;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledInvariant;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A refused write names the rule by what the model says: its declared name, or its expression when it has none --
 * never a position such as {@code expressionInvariant1}, which nobody can find in a model.
 */
class DefaultConceptGatewayInvariantNameTest {

    private static final String TENANT = "tenant-a";
    private static final ExecutionContext ALICE = new ExecutionContext(TENANT, "alice", Map.of(), Set.of("USER"));

    /** The shape the compiler emits: each expression rule is in expressionInvariants AND in invariants. */
    private static CompiledModel model() {
        CompiledConcept order = new CompiledConcept("Order", "Order", "orders",
                List.of(new CompiledField("quantity", "int", "Integer", false, false, false),
                        new CompiledField("discount", "int", "Integer", false, false, false)),
                List.of("discount < 50", "quantity > 0"),
                List.of(new CompiledInvariant("DiscountIsModest", "expression", null, "discount < 50"),
                        new CompiledInvariant("quantity > 0", "expression", null, "quantity > 0")));
        return new CompiledModel("test", "1.0.0", "1.0.0", Map.of("Order", order));
    }

    private static DefaultConceptGateway gateway() {
        CompiledModel model = model();
        return DefaultConceptGateway.governedBy(new InMemoryConceptStore(model), model);
    }

    private static ConceptWriteRequest write(int quantity, int discount) {
        return new ConceptWriteRequest("Order", "o1", TENANT, Map.of("quantity", quantity, "discount", discount));
    }

    @Test
    void aRuleWithNoNameIsReportedByItsExpression() {
        ConceptGatewaySemanticException refused =
                assertThrows(ConceptGatewaySemanticException.class, () -> gateway().save(write(0, 10), ALICE));
        assertEquals("quantity > 0", refused.rule().get("invariant"));
        assertEquals("quantity > 0", refused.rule().get("expression"));
    }

    @Test
    void aNamedRuleIsReportedByItsName() {
        ConceptGatewaySemanticException refused =
                assertThrows(ConceptGatewaySemanticException.class, () -> gateway().save(write(1, 90), ALICE));
        assertEquals("DiscountIsModest", refused.rule().get("invariant"));
    }

    @Test
    void aRecordThatSatisfiesBothIsSaved() {
        assertDoesNotThrow(() -> gateway().save(write(1, 10), ALICE));
    }
}
