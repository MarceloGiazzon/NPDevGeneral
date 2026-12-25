package com.npdev.runtime.support;

import com.npdev.kernel.ports.InvariantEngine;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * A rule the validator accepts is held, not refused outright: the standard-library functions the concept gateway and
 * the value expressions already run work in an invariant too. Before, {@code coalesce(qty, 0) > 3} validated and then
 * refused every write as "unsupported expression format".
 */
class CelInvariantEngineStdlibFunctionsTest {

    private static List<InvariantEngine.Violation> check(String expression, Map<String, Object> row) {
        CelInvariantEngine engine = new CelInvariantEngine(Map.of(
                "Line", new CelInvariantEngine.EntityRules(Set.of(), Set.of(), List.of(expression))));
        return engine.evaluate(new InvariantEngine.InvariantEvaluationRequest(
                "Line", row, List.of(expression),
                new InvariantEngine.EvaluationMetadata("test", "validate", 0,
                        com.npdev.kernel.FlowStepDefinition.InvariantCheckpoint.PRE, "corr-1"),
                Map.of())).violations();
    }

    @Test
    void aValueFunctionIsEvaluatedBothWays() {
        String expression = "coalesce(qty, 0) > 3";
        assertEquals(List.of(), check(expression, Map.of("qty", 5)));
        assertFalse(check(expression, Map.of("qty", 1)).isEmpty());
    }

    @Test
    void everyFunctionTheValidatorAllowsIsRegistered() {
        var invariants = new CelInvariantEngine(Map.of()).buildFunctionRegistry(Map.of(), Map.of(), null);
        for (String name : com.npdev.dsl.v1.expr.RuleFunctions.INVARIANT) {
            assertNotNull(invariants.lookup(name), "invariant function " + name);
        }
        for (String name : com.npdev.dsl.v1.expr.RuleFunctions.ACTING_USER) {
            assertNotNull(com.npdev.dsl.v1.expr.StdlibFunctions.registry().lookup(name), "guard function " + name);
        }
    }

    @Test
    void textFunctionsAreEvaluated() {
        String expression = "length(code) >= 2 && upper(code) == code && contains(code, 'A')";
        assertEquals(List.of(), check(expression, Map.of("code", "AB")));
        assertFalse(check(expression, Map.of("code", "ab")).isEmpty());
    }
}
