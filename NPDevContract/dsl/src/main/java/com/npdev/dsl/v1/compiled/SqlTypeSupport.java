package com.npdev.dsl.v1.compiled;

import java.util.Collection;
import java.util.Locale;

/**
 * Shared SQL type mapping for compiled DSL fields.
 * Generator DDL, bond DDL, and database-definition fingerprints use this class.
 */
public final class SqlTypeSupport {
    private SqlTypeSupport() {
    }

    /**
     * The DSL type of the value this field's column holds. A reference holds the value of the field it
     * points at: the target's id, or the {@code via} field for a natural key. A reference whose target is
     * not in {@code concepts} answers {@code reference}, the type of an implicit id.
     */
    public static String storedDslType(CompiledField field, Collection<CompiledConcept> concepts) {
        if (field == null) {
            return null;
        }
        String dslType = field.getDslType();
        if (dslType == null || !"reference".equalsIgnoreCase(dslType.trim()) || concepts == null) {
            return dslType;
        }
        CompiledReferenceSemantics semantics = field.getReferenceSemantics();
        String target = semantics == null || semantics.getTarget() == null || semantics.getTarget().isBlank()
                ? field.getReferenceTarget() : semantics.getTarget();
        String via = semantics == null ? null : semantics.getVia();
        for (CompiledConcept concept : concepts) {
            if (target == null || !target.trim().equalsIgnoreCase(concept.getName())) {
                continue;
            }
            for (CompiledField candidate : concept.getFields()) {
                boolean anchor = via == null || via.isBlank()
                        ? candidate.isId() : via.equalsIgnoreCase(candidate.getName());
                if (anchor && candidate.getDslType() != null && !candidate.getDslType().isBlank()) {
                    return candidate.getDslType();
                }
            }
        }
        return dslType;
    }

    /** Whether a column of this stored type (see {@link #storedDslType}) is a UUID column. */
    public static boolean holdsUuid(String storedDslType) {
        return storedDslType != null
                && ("uuid".equalsIgnoreCase(storedDslType.trim()) || "reference".equalsIgnoreCase(storedDslType.trim()));
    }

    public static String sqlType(CompiledField field) {
        String dslType = field == null ? null : field.getDslType();
        if (dslType != null && !dslType.isBlank()) {
            return switch (dslType.trim().toLowerCase(Locale.ROOT)) {
                case "reference", "uuid" -> "UUID";
                case "int", "integer" -> "INTEGER";
                case "long" -> "BIGINT";
                case "decimal" -> decimalType(field);
                case "boolean" -> "BOOLEAN";
                case "date" -> "DATE";
                case "datetime" -> "TIMESTAMP WITH TIME ZONE";
                case "object", "array" -> "JSONB";
                // LIFT-UPLOAD-P2: a file field stores a FileHandle (or list, if multiple) as JSON --
                // bytes never go in the primary DB row, only the handle that locates them in a
                // FileStoreContract adapter.
                case "file" -> "JSONB";
                case "enum", "string" -> varcharType(field);
                default -> varcharType(field);
            };
        }

        String javaType = field == null ? null : field.getJavaType();
        if (javaType == null || javaType.isBlank()) {
            return varcharType(field);
        }
        String lower = javaType.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("uuid")) return "UUID";
        if (lower.contains("string")) return varcharType(field);
        if (lower.equals("int") || lower.contains("integer")) return "INTEGER";
        if (lower.equals("long") || lower.contains("long")) return "BIGINT";
        if (lower.contains("boolean")) return "BOOLEAN";
        if (lower.contains("bigdecimal")) return decimalType(field);
        if (lower.contains("localdate")) return "DATE";
        if (lower.contains("instant") || lower.contains("offsetdatetime")) return "TIMESTAMP WITH TIME ZONE";
        return varcharType(field);
    }

    /**
     * REG-53: a declared {@code maxLength} (`CompiledSchema.getMaxLength()`, the same JSON-Schema-
     * shaped constraint the input-validation layer already enforces at {@code DefaultSchemaValidator})
     * previously never reached this method at all -- every string/enum field got a hardcoded
     * {@code VARCHAR(255)} regardless, so a model author's declared length was validated on the way
     * in but never actually reflected in the physical column, and the schema diff had no way to see a
     * narrowing or widening since the "desired" type string never varied.
     * {@code SqlTypeNormalization}/{@code TypeChangeMatrix} already compare a VARCHAR's parenthesized
     * length numerically once given two different type strings -- this is the one place that needed
     * to actually produce one. 255 stays the default when no maxLength is declared, so every existing
     * model's generated DDL and fingerprint are unchanged.
     */
    private static String varcharType(CompiledField field) {
        Integer maxLength = field == null || field.getSchema() == null ? null : field.getSchema().getMaxLength();
        int length = maxLength != null && maxLength > 0 ? maxLength : 255;
        return "VARCHAR(" + length + ")";
    }

    /**
     * R5 owner decision D1: precision/scale default to 19,4 when a decimal field doesn't declare
     * them explicitly -- the default is applied here, at the point of consumption, rather than
     * baked into the parsed/compiled schema, so a domain-type-declared precision/scale still wins
     * through {@code ModelCompiler.mergeSchemas}' null-coalescing merge.
     */
    private static String decimalType(CompiledField field) {
        Integer precision = field == null || field.getSchema() == null ? null : field.getSchema().getPrecision();
        int p = precision != null && precision > 0 ? precision : 19;
        return "NUMERIC(" + p + "," + decimalScale(field) + ")";
    }

    /**
     * The scale a decimal field's column REALLY has -- its declared scale, else D1's default 4.
     * Public so any consumer that must agree with the stored digits (the GPU check manifest packs
     * decimals as scaled integers) reads the same rule instead of assuming 0 for an undeclared one.
     */
    public static int decimalScale(CompiledField field) {
        Integer scale = field == null || field.getSchema() == null ? null : field.getSchema().getScale();
        return scale != null && scale >= 0 ? scale : 4;
    }
}
