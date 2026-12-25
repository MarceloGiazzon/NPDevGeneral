package com.npdev.kernel.concepts;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledDomainType;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledSchema;
import com.npdev.dsl.v1.compiled.DomainNormalization;
import com.npdev.dsl.v1.compiled.FieldValueConstraints;
import com.npdev.dsl.v1.compiled.JsonValues;
import com.npdev.dsl.v1.expr.ComputedExpression;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The declared rules of a concept field's VALUE, in one place for every writer: the REST surface
 * ({@code CrudSchemaValidationSupport}) and the gateway and flow write paths (seeds, imports,
 * procedures, flow steps). Type format (enum, date, datetime, nested object/array), then
 * {@link FieldValueConstraints} (maxLength, minLength, pattern, check digits, min, max, precision,
 * scale), plus the domain type's normalization that runs before them.
 *
 * <p>Rules that need a store (reference existence, unique, conflicts) are not here.
 *
 * <p>Each message names the field in single quotes, the convention the runtime's violation mapper
 * reads the failing path from.
 */
public final class ConceptFieldRules {

    /** Significant digits a binary floating point number carries; the rest is representation noise. */
    private static final MathContext FLOAT_DIGITS = new MathContext(15);

    private ConceptFieldRules() {
    }

    /** The rules one non-null value breaks for {@code field}, as the REST surface applies them. */
    public static List<String> valueViolations(String entityName, CompiledField field, Object value) {
        return valueViolations(entityName, field, field.getEnumValues(), value);
    }

    /** Same, for a known record: the marker an anonymised record holds is not refused by a format rule. */
    public static List<String> valueViolations(String entityName, CompiledField field, Object value, Object recordId) {
        return PersonalData.isMarkerOf(field, entityName, recordId == null ? null : String.valueOf(recordId), value)
                ? List.of()
                : valueViolations(entityName, field, value);
    }

    /**
     * Every rule a gateway or flow write breaks, over the fields PRESENT in {@code data} (a partial
     * flow update names only what it changes; presence is the required check's business). Those
     * writers have no typed DTO in front of them, so the field's declared type is checked here too.
     */
    public static List<String> writeViolations(CompiledConcept concept, Map<String, Object> data) {
        return writeViolations(concept, data, null);
    }

    /** Same, for a known record: the marker an anonymised record holds is not refused by a format rule. */
    public static List<String> writeViolations(CompiledConcept concept, Map<String, Object> data, String recordId) {
        List<String> violations = new ArrayList<>();
        if (concept == null || data == null || data.isEmpty()) {
            return violations;
        }
        for (CompiledField field : concept.getFields()) {
            if (field == null || field.getName() == null || field.getName().isBlank() || field.isId()
                    || isDerived(field)) {
                continue;
            }
            String type = typeOf(field.getDslType());
            Object value = JsonValues.toPlain(data.get(keyFor(data, field.getName())));
            if (PersonalData.isMarkerOf(field, concept.getName(), recordId, value)) {
                continue;
            }
            // A blank means "no value", as the required check reads it: always in a non-text field, and in an optional
            // text field too, so a cell the person cleared is not refused by its pattern or minLength.
            if (value == null || "file".equals(type) || (value instanceof CharSequence text && text.toString().isBlank()
                    && (!"string".equals(type) || !field.isRequired()))) {
                continue;
            }
            if ("object".equals(type) || "array".equals(type)) {
                if (field.getSchema() == null) {
                    continue;
                }
                value = JsonValues.parseContainer(value);
            } else {
                String wrongType = typeViolation(concept.getName(), field.getName(), type, value);
                if (wrongType != null) {
                    violations.add(wrongType);
                    continue;
                }
                value = judgedForm(type, value);
            }
            List<String> allowed = allowedValues(field);
            if ("enum".equals(type) && allowed.isEmpty()) {
                continue;
            }
            violations.addAll(valueViolations(concept.getName(), field, allowed, value));
        }
        return violations;
    }

    /** The field's domain type's normalization rules (trim, uppercase, ...) applied to a text value. */
    public static Object normalizeDomainValue(
            CompiledField field, Collection<CompiledDomainType> domainTypes, Object value) {
        String domain = field == null ? null : field.getDomainType();
        if (domain == null || domain.isBlank() || domainTypes == null || !(value instanceof CharSequence)
                || PersonalData.looksLikeMarker(field, value)) {
            return value;
        }
        for (CompiledDomainType type : domainTypes) {
            if (type != null && domain.equalsIgnoreCase(type.getName())) {
                return DomainNormalization.apply(type.getNormalizationRules(), value);
            }
        }
        return value;
    }

    /** A copy of {@code data} with each present text value normalized by its field's domain type. */
    public static Map<String, Object> normalizeDomainValues(
            CompiledConcept concept, Collection<CompiledDomainType> domainTypes, Map<String, Object> data) {
        Map<String, Object> out = new LinkedHashMap<>(data == null ? Map.of() : data);
        if (concept == null) {
            return out;
        }
        for (CompiledField field : concept.getFields()) {
            if (field == null || field.getName() == null) {
                continue;
            }
            String key = keyFor(out, field.getName());
            if (out.get(key) instanceof CharSequence text) {
                out.put(key, normalizeDomainValue(field, domainTypes, text));
            }
        }
        return out;
    }

    private static List<String> valueViolations(
            String entityName, CompiledField field, Collection<String> allowed, Object value) {
        List<String> violations = new ArrayList<>();
        String name = field.getName();
        switch (typeOf(field.getDslType())) {
            case "enum" -> checkEnum(entityName, name, allowed, value, violations);
            case "date" -> checkDate(entityName, name, value, violations);
            case "datetime" -> checkDateTime(entityName, name, value, violations);
            case "object", "array" -> {
                if (field.getSchema() == null) {
                    violations.add("Entity " + entityName + ": field '" + name
                            + "' is missing schema metadata for nested validation");
                } else {
                    checkNode(entityName, name, field.getSchema(), value, violations);
                }
            }
            default -> {
                // Text and numbers have no format of their own beyond the declared constraints below.
            }
        }
        // REG-254/255/256: maxLength / min / max / precision / scale, pattern and check digits.
        violations.addAll(FieldValueConstraints.violations(entityName, field, value));
        return violations;
    }

    private static String typeViolation(String entityName, String name, String type, Object value) {
        String where = "Entity " + entityName + ": field '" + name + "'";
        switch (type) {
            case "int", "long", "decimal" -> {
                BigDecimal number = parseNumber(value);
                if (number == null) {
                    return where + " must be a number";
                }
                if ("decimal".equals(type)) {
                    return null;
                }
                if (number.stripTrailingZeros().scale() > 0) {
                    return where + " must be a whole number";
                }
                long lowest = "int".equals(type) ? Integer.MIN_VALUE : Long.MIN_VALUE;
                long highest = "int".equals(type) ? Integer.MAX_VALUE : Long.MAX_VALUE;
                return number.compareTo(BigDecimal.valueOf(lowest)) < 0
                        || number.compareTo(BigDecimal.valueOf(highest)) > 0
                        ? where + " is out of range for " + type
                        : null;
            }
            case "boolean" -> {
                return isBoolean(value) ? null : where + " must be boolean";
            }
            case "string" -> {
                return value instanceof Map<?, ?> || value instanceof Collection<?> ? where + " must be text" : null;
            }
            default -> {
                return null;
            }
        }
    }

    /** The form a well-typed value is judged in; what gets stored is not changed. */
    private static Object judgedForm(String type, Object value) {
        if (("int".equals(type) || "long".equals(type) || "decimal".equals(type))
                && (value instanceof Double || value instanceof Float)) {
            return parseNumber(value);
        }
        if ("string".equals(type) && (value instanceof Number || value instanceof Boolean)) {
            return value instanceof BigDecimal decimal ? decimal.toPlainString() : value.toString();
        }
        return value;
    }

    private static boolean isBoolean(Object value) {
        if (value instanceof Boolean) {
            return true;
        }
        if (value instanceof Number number) {
            return number.doubleValue() == 0d || number.doubleValue() == 1d;
        }
        if (value instanceof CharSequence text) {
            String candidate = text.toString().trim();
            return "true".equalsIgnoreCase(candidate) || "false".equalsIgnoreCase(candidate);
        }
        return false;
    }

    /**
     * The number a value spells, or null. A computed {@code double} keeps only the digits it can hold,
     * so {@code 3 * 12.34} is judged as 37.02 and not as 37.019999999999996.
     */
    private static BigDecimal parseNumber(Object value) {
        BigDecimal parsed = null;
        if (value instanceof BigDecimal decimal) {
            parsed = decimal;
        } else if (value instanceof Number || value instanceof CharSequence) {
            try {
                parsed = new BigDecimal(value.toString().trim());
                if (value instanceof Double || value instanceof Float) {
                    parsed = parsed.round(FLOAT_DIGITS).stripTrailingZeros();
                }
            } catch (NumberFormatException notANumber) {
                parsed = null;
            }
        }
        return parsed;
    }

    private static boolean isDerived(CompiledField field) {
        CompiledSchema schema = field.getSchema();
        return schema != null && schema.getDerivedExpression() != null && !schema.getDerivedExpression().isBlank();
    }

    private static List<String> allowedValues(CompiledField field) {
        List<String> allowed = new ArrayList<>(field.getEnumValues());
        if (field.getSchema() != null) {
            for (String value : field.getSchema().getEnumValues()) {
                if (!allowed.contains(value)) {
                    allowed.add(value);
                }
            }
        }
        return allowed;
    }

    private static String typeOf(String dslType) {
        String type = dslType == null ? "" : dslType.trim().toLowerCase(Locale.ROOT);
        return "integer".equals(type) ? "int" : type;
    }

    private static void checkEnum(
            String entityName, String path, Collection<String> allowed, Object value, List<String> violations) {
        String normalized = value.toString().trim();
        if (normalized.isEmpty()) {
            return;
        }
        boolean match = allowed.stream().anyMatch(candidate -> candidate != null && candidate.equals(normalized));
        if (!match) {
            violations.add("Entity " + entityName + ": enum constraint violated for field '" + path
                    + "' (allowed: " + allowed + ")");
        }
    }

    private static void checkDate(String entityName, String path, Object value, List<String> violations) {
        String refusal = "Entity " + entityName + ": date field '" + path + "' must use ISO format YYYY-MM-DD";
        // java.sql.Date is what a JDBC store hands back when a writer re-saves a row it read.
        if (value instanceof LocalDate || value instanceof java.sql.Date) {
            return;
        }
        if (!(value instanceof String raw)) {
            violations.add(refusal);
            return;
        }
        try {
            LocalDate.parse(raw.trim(), DateTimeFormatter.ISO_LOCAL_DATE);
        } catch (DateTimeParseException exception) {
            violations.add(refusal);
        }
    }

    private static void checkDateTime(String entityName, String path, Object value, List<String> violations) {
        String refusal = "Entity " + entityName + ": datetime field '" + path + "' must use ISO datetime format";
        // The temporal types a JDBC store or a computed value produces (java.util.Date covers Timestamp).
        if (value instanceof OffsetDateTime || value instanceof LocalDateTime || value instanceof Instant
                || value instanceof ZonedDateTime || value instanceof java.util.Date
                || "microsoft.sql.DateTimeOffset".equals(value.getClass().getName())) {
            return;
        }
        if (!(value instanceof String raw)) {
            violations.add(refusal);
            return;
        }
        String candidate = raw.trim();
        if (candidate.isEmpty()) {
            return;
        }
        try {
            DateTimeFormatter.ISO_DATE_TIME.parseBest(candidate, OffsetDateTime::from, LocalDateTime::from);
        } catch (DateTimeParseException exception) {
            violations.add(refusal);
        }
    }

    /** One node of an object/array schema: a property or an array item, at {@code path}. */
    private static void checkNode(
            String entityName, String path, CompiledSchema schema, Object value, List<String> violations) {
        if (schema == null) {
            return;
        }
        String type = typeOf(schema.getType());
        if (type.isBlank() || value == null) {
            return;
        }
        switch (type) {
            case "object" -> checkObject(entityName, path, schema, value, violations);
            case "array" -> checkArray(entityName, path, schema, value, violations);
            case "enum" -> {
                if (schema.getEnumValues() != null && !schema.getEnumValues().isEmpty()) {
                    checkEnum(entityName, path, schema.getEnumValues(), value, violations);
                }
            }
            case "date" -> checkDate(entityName, path, value, violations);
            case "datetime" -> checkDateTime(entityName, path, value, violations);
            case "reference", "uuid" -> {
                if (!isUuid(value)) {
                    violations.add("Entity " + entityName + ": field '" + path + "' must be a UUID");
                }
            }
            case "boolean" -> {
                if (!(value instanceof Boolean)) {
                    violations.add("Entity " + entityName + ": field '" + path + "' must be boolean");
                }
            }
            default -> checkScalar(entityName, path, schema, type, value, violations);
        }
    }

    /**
     * A scalar inside a nested object property or an array item (REG-273): no {@link CompiledField},
     * so a numeric type must hold a number, then the declared constraints apply.
     */
    private static void checkScalar(String entityName, String path, CompiledSchema schema, String type,
            Object value, List<String> violations) {
        if (FieldValueConstraints.isNumericType(type)) {
            BigDecimal number = parseNumber(value);
            if (number == null) {
                violations.add("Entity " + entityName + ": field '" + path + "' must be a number");
                return;
            }
            if (FieldValueConstraints.isIntegralType(type) && number.stripTrailingZeros().scale() > 0) {
                violations.add("Entity " + entityName + ": field '" + path + "' must be a whole number");
                return;
            }
        }
        // A computed double is judged on the digits it can hold, as a top-level field is.
        Object judged = value instanceof Double || value instanceof Float ? parseNumber(value) : value;
        violations.addAll(FieldValueConstraints.violations(entityName, path, type, schema, judged));
    }

    private static void checkObject(
            String entityName, String path, CompiledSchema schema, Object value, List<String> violations) {
        if (!(value instanceof Map<?, ?> rawMap)) {
            violations.add("Entity " + entityName + ": field '" + path + "' must be an object");
            return;
        }
        Map<String, Object> map = stringKeys(rawMap);

        for (String requiredField : schema.getRequired()) {
            if (requiredField == null || requiredField.isBlank()) {
                continue;
            }
            boolean present = map.containsKey(keyFor(map, requiredField));
            if (!present) {
                CompiledSchema requiredSchema = schema.getProperties().get(requiredField);
                if (requiredSchema != null
                        && (requiredSchema.getDefaultValue() != null
                        || (requiredSchema.getDefaultExpression() != null && !requiredSchema.getDefaultExpression().isBlank())
                        || (requiredSchema.getDerivedExpression() != null && !requiredSchema.getDerivedExpression().isBlank()))) {
                    present = true;
                }
            }
            if (!present) {
                violations.add("Entity " + entityName + ": required nested field '" + path + "."
                        + requiredField + "' is missing");
            }
        }

        for (Map.Entry<String, CompiledSchema> property : schema.getProperties().entrySet()) {
            String propertyName = property.getKey();
            Object propertyValue = map.get(keyFor(map, propertyName));
            if (propertyValue == null && property.getValue() != null) {
                if (property.getValue().getDefaultValue() != null) {
                    propertyValue = property.getValue().getDefaultValue();
                } else if (property.getValue().getDefaultExpression() != null
                        && !property.getValue().getDefaultExpression().isBlank()) {
                    propertyValue = evaluate(property.getValue().getDefaultExpression(), map);
                } else if (property.getValue().getDerivedExpression() != null
                        && !property.getValue().getDerivedExpression().isBlank()) {
                    propertyValue = evaluate(property.getValue().getDerivedExpression(), map);
                }
            }
            if (propertyValue == null) {
                continue;
            }
            checkNode(entityName, path + "." + propertyName, property.getValue(), propertyValue, violations);
        }
    }

    private static void checkArray(
            String entityName, String path, CompiledSchema schema, Object value, List<String> violations) {
        if (!(value instanceof Collection<?> values)) {
            violations.add("Entity " + entityName + ": field '" + path + "' must be an array");
            return;
        }
        checkArrayLimits(entityName, path, schema, values, violations);
        if (schema.getItems() == null) {
            return;
        }
        int index = 0;
        for (Object item : values) {
            checkNode(entityName, path + "[" + index + "]", schema.getItems(), item, violations);
            index++;
        }
    }

    /** minItems / maxItems / uniqueItems and the itemIdentityField + duplicationPolicy "deny" pair (REG-273). */
    private static void checkArrayLimits(String entityName, String path, CompiledSchema schema,
            Collection<?> values, List<String> violations) {
        String where = "Entity " + entityName + ": field '" + path + "'";
        if (schema.getMinItems() != null && values.size() < schema.getMinItems()) {
            violations.add(where + " must contain at least " + schema.getMinItems() + " item(s) (got " + values.size() + ")");
        }
        if (schema.getMaxItems() != null && values.size() > schema.getMaxItems()) {
            violations.add(where + " must contain at most " + schema.getMaxItems() + " item(s) (got " + values.size() + ")");
        }
        if (Boolean.TRUE.equals(schema.getUniqueItems())) {
            Set<Object> seen = new HashSet<>();
            for (Object item : values) {
                if (!seen.add(item instanceof CharSequence text ? text.toString().trim() : item)) {
                    violations.add(where + " must not contain duplicate items (" + item + ")");
                    break;
                }
            }
        }
        if ("deny".equalsIgnoreCase(schema.getDuplicationPolicy())) {
            String identityField = schema.getItemIdentityField();
            boolean whole = identityField == null || identityField.isBlank();
            Set<Object> seen = new HashSet<>();
            for (Object item : values) {
                Object identity = item;
                if (!whole) {
                    identity = null;
                    if (item instanceof Map<?, ?> raw) {
                        Map<String, Object> entry = stringKeys(raw);
                        identity = entry.get(keyFor(entry, identityField));
                    }
                }
                if (identity == null) {
                    continue;
                }
                if (!seen.add(identity instanceof CharSequence text ? text.toString().trim() : identity)) {
                    violations.add(where + " must not contain duplicate items" + (whole ? "" : " by " + identityField)
                            + " (" + identity + ")");
                    break;
                }
            }
        }
    }

    private static Object evaluate(String expression, Map<String, Object> values) {
        // REG-284: an expression the grammar cannot evaluate is an error, never a silent null.
        return ComputedExpression.evaluate(expression.trim(), values, ValueExpressionFunctions.base());
    }

    private static boolean isUuid(Object value) {
        if (value instanceof UUID) {
            return true;
        }
        boolean parsed = false;
        if (value instanceof String raw) {
            try {
                UUID.fromString(raw.trim());
                parsed = true;
            } catch (IllegalArgumentException notAUuid) {
                parsed = false;
            }
        }
        return parsed;
    }

    /** The key in {@code data} that names {@code field}: exact first, then ignoring case. */
    private static String keyFor(Map<String, Object> data, String field) {
        if (data.containsKey(field)) {
            return field;
        }
        for (String key : data.keySet()) {
            if (key != null && key.trim().equalsIgnoreCase(field.trim())) {
                return key;
            }
        }
        return field;
    }

    private static Map<String, Object> stringKeys(Map<?, ?> raw) {
        Map<String, Object> out = new HashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() instanceof String key) {
                out.put(key, entry.getValue());
            }
        }
        return out;
    }
}
