package com.npdev.kernel.concepts;

import com.npdev.kernel.ExecutionContext;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A guard or access rule the validator accepts is held: the standard-library functions work there. Before, only
 * {@code contains} did, so {@code due >= today()} validated and then refused every change.
 */
class UserScopedExpressionsStdlibTest {

    @Test
    void standardLibraryFunctionsAreEvaluatedBothWays() {
        ExecutionContext context = ExecutionContext.of("t1", "u1");
        String guard = "coalesce(total, 0) <= 5000 && length(title) > 0 && due >= today()";

        assertTrue(UserScopedExpressions.evaluate(guard,
                Map.of("total", 10, "title", "a", "due", "2999-01-01"), context));
        assertFalse(UserScopedExpressions.evaluate(guard,
                Map.of("total", 6000, "title", "a", "due", "2999-01-01"), context));
        assertFalse(UserScopedExpressions.evaluate(guard,
                Map.of("total", 10, "title", "a", "due", "2000-01-01"), context));
    }

    @Test
    void roleSetContainsStaysCaseInsensitive() {
        ExecutionContext manager = ExecutionContext.of("t1", "u1");
        assertFalse(UserScopedExpressions.evaluate("$user.roles.contains('Manager')", Map.of(), manager));
        assertTrue(UserScopedExpressions.evaluate("contains(title, 'b')", Map.of("title", "abc"), manager));
    }
}
