package com.npdev.dsl.v1.validation;

import com.npdev.dsl.v1.ast.ConceptAst;
import com.npdev.dsl.v1.ast.DomainTypeAst;
import com.npdev.dsl.v1.ast.FieldAst;
import com.npdev.dsl.v1.ast.IndexAst;
import com.npdev.dsl.v1.ast.InvariantAst;
import com.npdev.dsl.v1.ast.ModelAst;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Where {@code personal: true} may stand. Anonymising a person overwrites every personal value, so a field is refused when
 * that overwrite would break something: a key other records point at, a state that drives the lifecycle, a value the
 * platform computes back from other fields, or a value that has no harmless replacement.
 */
final class PersonalDataValidation {

    /** Shortest replacement that stays different from record to record (8 hex characters). */
    private static final int MARKER_MIN_LENGTH = 8;

    private static final Set<String> ALLOWED_TYPES =
            Set.of("string", "date", "datetime", "file", "reference", "enum");

    private PersonalDataValidation() {
    }

    static void validate(ModelAst model, Map<String, DomainTypeAst> domainTypesByLower, List<String> errors) {
        for (ConceptAst concept : model.getConcepts()) {
            Set<String> uniqueFields = uniqueFields(concept);
            String statusField = concept.getLifecycle() == null ? "" : lower(concept.getLifecycle().getStatusField());
            List<String> personalReferences = new ArrayList<>();
            for (FieldAst field : concept.getFields()) {
                if (!field.isPersonal()) {
                    continue;
                }
                String here = "Entity " + concept.getName() + " field " + field.getName() + ": personal ";
                DomainTypeAst domainType = domainTypesByLower.get(lower(field.getDomainType()));
                String type = lower(domainType == null ? field.getType() : domainType.getBaseType());
                boolean reference = "reference".equals(type) || !lower(field.getReferenceTarget()).isEmpty();
                if (reference) {
                    type = "reference";
                    personalReferences.add(field.getName());
                }
                if (!ALLOWED_TYPES.contains(type)) {
                    errors.add(here + "is only for string, date, datetime, file, enum or reference fields, not " + type
                            + " (numbers and booleans keep totals right)"
                            + " -- suggestedFix: remove personal from this field");
                    continue;
                }
                if (field.isId()) {
                    errors.add(here + "cannot mark the id field: other records and links point at it");
                }
                if ("anchor".equals(lower(field.getConnectable()))) {
                    errors.add(here + "cannot mark a connectable anchor: references point at its value");
                }
                if (!statusField.isEmpty() && statusField.equals(lower(field.getName()))) {
                    errors.add(here + "cannot mark the lifecycle status field");
                }
                if (field.getSchema() != null && !lower(field.getSchema().getDerivedExpression()).isEmpty()) {
                    errors.add(here + "cannot mark a derived field (it is computed again from its sources):"
                            + " mark the source fields instead");
                }
                if (reference) {
                    if (field.getReferenceSemantics() != null && field.getReferenceSemantics().isMultiple()) {
                        errors.add(here + "cannot mark a many-to-many reference");
                    }
                    continue;
                }
                boolean unique = field.isUnique() || uniqueFields.contains(lower(field.getName()));
                if (("enum".equals(type) || "file".equals(type)) && field.isRequired()) {
                    errors.add(here + "needs an optional " + type + " field: there is no value to put in its place"
                            + " -- suggestedFix: set required to false on this field, or remove personal");
                }
                if (unique && !"string".equals(type)) {
                    errors.add(here + "cannot mark a unique " + type + " field: two anonymised records would collide");
                }
                if ("string".equals(type) && (unique || field.isRequired())) {
                    Integer maxLength = maxLength(field, domainType);
                    if (maxLength != null && maxLength < MARKER_MIN_LENGTH) {
                        errors.add(here + "needs maxLength of at least " + MARKER_MIN_LENGTH
                                + " on a required or unique string, found " + maxLength
                                + " -- suggestedFix: raise maxLength to " + MARKER_MIN_LENGTH + " or more");
                    }
                }
            }
            if (personalReferences.size() > 1) {
                errors.add("Entity " + concept.getName() + ": at most one reference may be personal (whose record is it?), found "
                        + String.join(", ", personalReferences));
            }
        }
    }

    private static Integer maxLength(FieldAst field, DomainTypeAst domainType) {
        if (field.getSchema() != null && field.getSchema().getMaxLength() != null) {
            return field.getSchema().getMaxLength();
        }
        return domainType == null || domainType.getValidationSchema() == null
                ? null
                : domainType.getValidationSchema().getMaxLength();
    }

    private static Set<String> uniqueFields(ConceptAst concept) {
        Set<String> unique = new HashSet<>();
        for (InvariantAst invariant : concept.getInvariants()) {
            if ("unique".equalsIgnoreCase(invariant.getType()) && invariant.getFields() != null) {
                invariant.getFields().forEach(name -> unique.add(lower(name)));
            }
        }
        for (IndexAst index : concept.getIndexes()) {
            if (index.isUnique()) {
                index.getFields().forEach(name -> unique.add(lower(name)));
            }
        }
        return unique;
    }

    private static String lower(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
