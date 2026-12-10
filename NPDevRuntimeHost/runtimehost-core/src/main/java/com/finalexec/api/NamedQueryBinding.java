package com.finalexec.api;

import com.npdev.dsl.v1.compiled.CompiledQueryParameter;
import com.npdev.dsl.v1.expr.ComputedExpression;
import com.npdev.kernel.concepts.ValueExpressionEvaluator;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Binds a named query's declared {@code parameters[]} from request query-string values.
 *
 * <p>REP-1: extracted verbatim from the generated {@code GeneratedQueryController}
 * ({@code GET /api/queries/{name}}, WMS-12) so a {@code kind: list} report document binds its named
 * query's parameters EXACTLY the way the REST endpoint does -- one rule, one place. Free of any
 * servlet dependency (the caller passes a plain lookup function), so it is unit-testable in the
 * hermetic gate.</p>
 *
 * <p>Per X0 an unbound declared parameter is REFUSED rather than defaulted to null or dropped from
 * the filter -- an unfiltered result is never served for a query that declares a bound placeholder.
 * The one way a parameter may be absent is an AUTHORED {@code defaultExpression} (REG-313 b).
 * Values are coerced by shape (boolean / integer / decimal / string) so the compiled filter literal
 * matches the stored column type.</p>
 */
public final class NamedQueryBinding {

    private NamedQueryBinding() {
    }

    /**
     * @param lookup returns the raw request value for a parameter name, or {@code null} when absent
     * @throws IllegalArgumentException when a declared parameter has no value (callers map this to 400)
     */
    public static Map<String, Object> bind(
            Function<String, String> lookup, List<CompiledQueryParameter> parameters) {
        Map<String, Object> bound = new LinkedHashMap<>();
        for (CompiledQueryParameter parameter : parameters) {
            String raw = lookup.apply(parameter.name());
            bound.put(parameter.name(), raw == null ? defaultValue(parameter) : checkedAgainstType(parameter, coerceLiteral(raw)));
        }
        return bound;
    }

    /**
     * F5d (UI close-out leftover 1): coercion is by shape, so "abc" for an integer parameter stayed a string and only
     * failed later, in the store, as a 500 the gadget could not explain. A value that does not fit the parameter's
     * declared numeric or boolean type is refused here, as the 400 every caller already maps IllegalArgumentException to.
     * Other declared types (string, date, uuid, ...) keep the shape rule unchanged.
     */
    private static Object checkedAgainstType(CompiledQueryParameter parameter, Object value) {
        String type = parameter.type() == null ? "" : parameter.type().trim().toLowerCase(java.util.Locale.ROOT);
        boolean fits = switch (type) {
            case "integer", "int", "long" -> value instanceof Long;
            case "decimal", "number", "double", "float" -> value instanceof Long || value instanceof Double;
            case "boolean" -> value instanceof Boolean;
            default -> true;
        };
        if (!fits) {
            String expected = switch (type) {
                case "integer", "int", "long" -> "a whole number";
                case "boolean" -> "true or false";
                default -> "a number";
            };
            throw new IllegalArgumentException("Query parameter '" + parameter.name() + "' must be " + expected + ".");
        }
        return value;
    }

    /**
     * REG-313 (b): the value an unsupplied parameter takes -- its {@code defaultExpression} evaluated with
     * no record in scope (model validation allows only literals and the registered value functions, e.g.
     * {@code addDays(today(), -7)}). With no default, X0 still applies: refused, never silently unfiltered.
     */
    private static Object defaultValue(CompiledQueryParameter parameter) {
        String expression = parameter.defaultExpression();
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("Query parameter '" + parameter.name()
                    + "' is required (declared in this query's parameters[] but not supplied).");
        }
        Object value;
        try {
            value = ValueExpressionEvaluator.evaluate(expression, Map.of());
        } catch (ComputedExpression.ExpressionException unevaluable) {
            // validation refuses this model, so reaching here is a server fault, not a bad request
            throw new IllegalStateException("Query parameter '" + parameter.name() + "' defaultExpression ("
                    + expression + ") cannot be evaluated: " + unevaluable.getMessage(), unevaluable);
        }
        if (value == null) {
            throw new IllegalArgumentException("Query parameter '" + parameter.name()
                    + "' was not supplied and its defaultExpression (" + expression + ") evaluated to no value.");
        }
        return value;
    }

    public static Object coerceLiteral(String raw) {
        String trimmed = raw.trim();
        if ("true".equalsIgnoreCase(trimmed)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(trimmed)) {
            return Boolean.FALSE;
        }
        try {
            return Long.parseLong(trimmed);
        } catch (NumberFormatException ignored) {
            // not an integer -- fall through
        }
        try {
            return Double.parseDouble(trimmed);
        } catch (NumberFormatException ignored) {
            // not a number -- keep the raw string
        }
        return raw;
    }
}
