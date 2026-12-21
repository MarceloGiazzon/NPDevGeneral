package com.finalexec.dataimport;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.expr.ComputedExpression;
import com.npdev.dsl.v1.expr.StdlibFunctions;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * DATA-IMPORT: turns one source row into the concept row a recipe describes -- evaluates
 * {@code where}, evaluates each {@code fields} expression with the row's columns as variables, and
 * converts each result to its field's DSL type. A value that does not convert is a row problem
 * (the row is rejected with the field and the reason), never a silent null or a truncation.
 *
 * <p>Conversion is deliberately strict and locale-free: integers and decimals use a dot
 * ({@code replace(x, ',', '.')} in the recipe handles a comma file), dates are ISO
 * ({@code 2026-12-21}), booleans accept true/false, yes/no, sim/não, 1/0. Required-field presence,
 * maxLength, invariants and write rules are NOT re-implemented here -- the gateway enforces them on
 * save, the same way a form's create does, and its message becomes the row's rejection reason.
 */
final class ImportRowMapper {

    /** The outcome for one row: skipped by {@code where}, rejected with problems, or mapped. */
    record Mapped(boolean filtered, Map<String, Object> data, List<String> problems) {
        boolean accepted() {
            return !filtered && problems.isEmpty();
        }
    }

    private final DataImportDefinition definition;
    private final Map<String, CompiledField> fieldsByName = new HashMap<>();
    private final ComputedExpression.FunctionRegistry functions = StdlibFunctions.registry();

    ImportRowMapper(DataImportDefinition definition, CompiledConcept concept) {
        this.definition = definition;
        for (CompiledField field : concept.getFieldsInDeclaredOrder()) {
            fieldsByName.put(field.getName(), field);
        }
    }

    CompiledField field(String name) {
        return fieldsByName.get(name);
    }

    Mapped map(Map<String, Object> sourceValues) {
        Map<String, Object> vars = new HashMap<>(sourceValues);
        if (definition.where() != null) {
            boolean keep;
            try {
                keep = ComputedExpression.evaluateBoolean(definition.where(), vars, functions);
            } catch (RuntimeException exception) {
                return new Mapped(false, Map.of(), List.of("where: " + message(exception)));
            }
            if (!keep) {
                return new Mapped(true, Map.of(), List.of());
            }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, String> entry : definition.fields().entrySet()) {
            String fieldName = entry.getKey();
            Object raw;
            try {
                raw = ComputedExpression.evaluate(entry.getValue(), vars, functions);
            } catch (RuntimeException exception) {
                problems.add(fieldName + ": " + message(exception));
                continue;
            }
            CompiledField field = fieldsByName.get(fieldName);
            boolean lookup = definition.referenceLookups().containsKey(fieldName);
            try {
                data.put(fieldName, lookup ? blankToNull(raw) : convert(raw, field));
            } catch (IllegalArgumentException exception) {
                problems.add(fieldName + ": " + exception.getMessage());
            }
        }
        return new Mapped(false, data, problems);
    }

    /** Converts {@code value} to what the gateway stores for {@code field}'s DSL type; null stays null. */
    static Object convert(Object value, CompiledField field) {
        Object v = blankToNull(value);
        if (v == null || field == null) {
            return v;
        }
        String type = field.getDslType() == null ? "string" : field.getDslType().toLowerCase(Locale.ROOT);
        String text = String.valueOf(v).trim();
        switch (type) {
            case "int", "integer", "long" -> {
                BigDecimal number = number(v, text);
                try {
                    return number.stripTrailingZeros().scale() <= 0 ? number.longValueExact() : fail("'" + text + "' is not a whole number");
                } catch (ArithmeticException exception) {
                    return fail("'" + text + "' is out of range for a whole number");
                }
            }
            case "decimal" -> {
                return number(v, text);
            }
            case "boolean" -> {
                if (v instanceof Boolean b) {
                    return b;
                }
                return switch (text.toLowerCase(Locale.ROOT)) {
                    case "true", "t", "yes", "y", "sim", "s", "1" -> true;
                    case "false", "f", "no", "n", "não", "nao", "0" -> false;
                    default -> fail("'" + text + "' is not true or false");
                };
            }
            case "date" -> {
                try {
                    return LocalDate.parse(text.length() > 10 && text.charAt(10) == 'T' ? text.substring(0, 10) : text).toString();
                } catch (DateTimeParseException exception) {
                    return fail("'" + text + "' is not an ISO date (yyyy-mm-dd)");
                }
            }
            case "datetime" -> {
                return dateTime(text);
            }
            case "enum" -> {
                for (String allowed : field.getEnumValues()) {
                    if (allowed.equalsIgnoreCase(text)) {
                        return allowed;
                    }
                }
                return fail("'" + text + "' is not one of " + field.getEnumValues());
            }
            case "uuid" -> {
                try {
                    return UUID.fromString(text).toString();
                } catch (IllegalArgumentException exception) {
                    return fail("'" + text + "' is not a UUID");
                }
            }
            case "reference" -> {
                return text;
            }
            default -> {
                return v instanceof String s ? s : String.valueOf(v);
            }
        }
    }

    private static BigDecimal number(Object v, String text) {
        if (v instanceof BigDecimal decimal) {
            return decimal;
        }
        if (v instanceof Number number) {
            return new BigDecimal(number.toString());
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("'" + text + "' is not a number");
        }
    }

    private static String dateTime(String text) {
        try {
            return OffsetDateTime.parse(text).toInstant().toString();
        } catch (DateTimeParseException ignored) {
            // fall through
        }
        try {
            return Instant.parse(text).toString();
        } catch (DateTimeParseException ignored) {
            // fall through
        }
        try {
            return LocalDateTime.parse(text.replace(' ', 'T')).toInstant(ZoneOffset.UTC).toString();
        } catch (DateTimeParseException ignored) {
            // fall through
        }
        try {
            return LocalDate.parse(text).atStartOfDay().toInstant(ZoneOffset.UTC).toString();
        } catch (DateTimeParseException exception) {
            throw new IllegalArgumentException("'" + text + "' is not an ISO date-time");
        }
    }

    private static Object blankToNull(Object value) {
        return value instanceof String s && s.isBlank() ? null : value;
    }

    private static Object fail(String message) {
        throw new IllegalArgumentException(message);
    }

    private static String message(RuntimeException exception) {
        return exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
    }
}
