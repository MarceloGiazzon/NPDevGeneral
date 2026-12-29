package com.npdev.dsl.v1.validation;

import com.npdev.dsl.v1.ast.ConceptAccessAst;
import com.npdev.dsl.v1.ast.FieldAst;
import com.npdev.dsl.v1.ast.InvariantAst;
import com.npdev.dsl.v1.ast.ReferenceSemanticsAst;

import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SEC-16 / B33 / B34: {@code parentField('<referenceField>', '<targetField>')} reads one field of the record a
 * reference field points at -- {@code participantId.coordinator == $user.id} spelled as
 * {@code parentField('participantId', 'coordinator') == $user.id}. It is offered in a concept's access rules (read,
 * write, delete), in its expression invariants and in a {@code defaultExpression}.
 *
 * <p>The runtime refuses when the record cannot be found, so a mistake here would silently lock everyone out; this
 * refuses the mistakes when the model is validated: the arguments must be two quoted names, spelled as declared, the
 * first a single-valued reference field of this concept that stores the target's id, the second a field of the
 * concept it targets. Not in a derived expression (it would go stale when the referenced record changes) and not in a
 * field-level rule (there is no row-level record to consult there).
 */
final class ParentFieldValidation {

    private static final String CALL = "parentField";
    private static final Pattern ANY_CALL = Pattern.compile("\\bparentField\\s*\\(");
    private static final Pattern WELL_FORMED = Pattern.compile(
            "\\bparentField\\s*\\(\\s*'([^']+)'\\s*,\\s*'([^']+)'\\s*\\)");

    private ParentFieldValidation() {
    }

    /**
     * @param effectiveFieldsOf the effective (inheritance-resolved) fields of a concept by lower-cased name,
     *                          or null when no such concept exists
     */
    static void validate(
            String entityName,
            ConceptAccessAst access,
            List<InvariantAst> invariants,
            List<FieldAst> ownFields,
            Function<String, List<FieldAst>> effectiveFieldsOf,
            List<String> errors
    ) {
        if (access != null) {
            validateRule(entityName, "access.read", access.getRead(), ownFields, effectiveFieldsOf, errors);
            validateRule(entityName, "access.write", access.getWrite(), ownFields, effectiveFieldsOf, errors);
            validateRule(entityName, "access.delete", access.getDelete(), ownFields, effectiveFieldsOf, errors);
        }
        for (InvariantAst invariant : invariants) {
            if ("expression".equalsIgnoreCase(invariant.getType())) {
                String name = invariant.getName() == null || invariant.getName().isBlank()
                        ? "expression" : invariant.getName().trim();
                validateRule(entityName, "invariant " + name, invariant.getExpression(), ownFields, effectiveFieldsOf,
                        errors);
            }
        }
        for (FieldAst field : ownFields) {
            if (field.getSchema() == null) {
                continue;
            }
            validateRule(entityName, "field " + field.getName() + " defaultExpression",
                    field.getSchema().getDefaultExpression(), ownFields, effectiveFieldsOf, errors);
            refuseCopyOfHiddenValue(entityName, field, ownFields, effectiveFieldsOf, errors);
            if (calls(field.getSchema().getDerivedExpression())) {
                errors.add("Entity " + entityName + " field " + field.getName() + " derivedExpression: " + CALL
                        + "(...) is not available here -- the value would stay stale when the referenced record changes"
                        + " -- suggestedFix: use defaultExpression to copy it once, or show it with a panel lookup");
            }
        }
    }

    /** A default copies a value into this record, so it may not copy one the model hides from readers. */
    private static void refuseCopyOfHiddenValue(
            String entityName,
            FieldAst field,
            List<FieldAst> ownFields,
            Function<String, List<FieldAst>> effectiveFieldsOf,
            List<String> errors
    ) {
        String expression = field.getSchema().getDefaultExpression();
        if (!calls(expression)) {
            return;
        }
        Matcher good = WELL_FORMED.matcher(expression);
        while (good.find()) {
            FieldAst reference = find(ownFields, good.group(1));
            List<FieldAst> targetFields = reference == null || reference.getReferenceTarget() == null
                    ? null
                    : effectiveFieldsOf.apply(reference.getReferenceTarget().trim().toLowerCase(Locale.ROOT));
            FieldAst target = targetFields == null ? null : find(targetFields, good.group(2));
            if (target != null && (target.isSensitive()
                    || (target.getAccess() != null && target.getAccess().getRead() != null))) {
                errors.add("Entity " + entityName + " field " + field.getName() + " defaultExpression: " + CALL + "('"
                        + good.group(1) + "', '" + good.group(2) + "') copies a value that is sensitive or has its own "
                        + "access.read on " + reference.getReferenceTarget() + " -- suggestedFix: copy a field every "
                        + "reader of " + entityName + " may see");
            }
        }
    }

    private static void validateRule(
            String entityName,
            String site,
            String rule,
            List<FieldAst> ownFields,
            Function<String, List<FieldAst>> effectiveFieldsOf,
            List<String> errors
    ) {
        if (!calls(rule)) {
            return;
        }
        Matcher any = ANY_CALL.matcher(rule);
        int calls = 0;
        while (any.find()) {
            calls++;
        }
        Matcher good = WELL_FORMED.matcher(rule);
        int wellFormed = 0;
        while (good.find()) {
            wellFormed++;
            checkCall(entityName, site, good.group(1), good.group(2), ownFields, effectiveFieldsOf, errors);
        }
        if (wellFormed != calls) {
            errors.add("Entity " + entityName + " " + site + ": " + CALL + " takes exactly two quoted field names, "
                    + CALL + "('referenceField', 'targetField') -- suggestedFix: e.g. "
                    + CALL + "('participantId', 'coordinator') == $user.id");
        }
    }

    /** A field-level rule has no parent row to consult. */
    static void refuseInFieldRule(String fieldLabel, String read, String write, List<String> errors) {
        if (calls(read) || calls(write)) {
            errors.add("Entity " + fieldLabel + " access: " + CALL + "(...) is only supported in a concept's "
                    + "access rules, invariants and defaults, not in a field-level rule -- suggestedFix: move the rule "
                    + "to the concept's access or invariants");
        }
    }

    private static void checkCall(
            String entityName,
            String site,
            String referenceField,
            String targetField,
            List<FieldAst> ownFields,
            Function<String, List<FieldAst>> effectiveFieldsOf,
            List<String> errors
    ) {
        String where = "Entity " + entityName + " " + site + ": " + CALL + "('" + referenceField + "', '"
                + targetField + "')";
        FieldAst reference = find(ownFields, referenceField);
        if (reference == null) {
            errors.add(where + " names unknown field '" + referenceField + "' on " + entityName
                    + " -- suggestedFix: use the name of a reference field declared on " + entityName);
            return;
        }
        String target = reference.getReferenceTarget();
        if (!"reference".equalsIgnoreCase(String.valueOf(reference.getType())) || target == null || target.isBlank()) {
            errors.add(where + ": '" + referenceField + "' is not a reference field, so it has no parent -- "
                    + "suggestedFix: name a field declared with type reference");
            return;
        }
        ReferenceSemanticsAst semantics = reference.getReferenceSemantics();
        if (semantics != null && semantics.isMultiple()) {
            errors.add(where + ": '" + referenceField + "' holds several references, so there is no single record to "
                    + "read -- suggestedFix: name a single-valued reference field");
            return;
        }
        if (!reference.getName().equals(referenceField)) {
            errors.add(where + ": the field is spelled '" + reference.getName() + "' on " + entityName
                    + " -- suggestedFix: use the exact name");
            return;
        }
        List<FieldAst> targetFields = effectiveFieldsOf.apply(target.trim().toLowerCase(Locale.ROOT));
        if (targetFields == null) {
            errors.add(where + ": reference target " + target + " is not a declared concept "
                    + "-- suggestedFix: point the reference at an existing concept");
            return;
        }
        if (semantics != null && semantics.getVia() != null && !semantics.getVia().isBlank()
                && !isId(targetFields, semantics.getVia())) {
            errors.add(where + ": '" + referenceField + "' stores " + target + "." + semantics.getVia()
                    + " instead of the record id, and " + CALL + " finds the record by id -- suggestedFix: use a "
                    + "reference that stores the id");
            return;
        }
        FieldAst found = find(targetFields, targetField);
        if (found == null) {
            errors.add(where + ": " + target + " has no field '" + targetField + "' -- suggestedFix: name a field declared on "
                    + target);
        } else if (!found.getName().equals(targetField)) {
            errors.add(where + ": the field is spelled '" + found.getName() + "' on " + target
                    + " -- suggestedFix: use the exact name");
        }
    }

    private static boolean isId(List<FieldAst> targetFields, String via) {
        FieldAst anchor = find(targetFields, via.trim());
        return anchor != null ? anchor.isId() : "id".equalsIgnoreCase(via.trim());
    }

    private static FieldAst find(List<FieldAst> fields, String name) {
        for (FieldAst field : fields) {
            if (field.getName() != null && field.getName().equalsIgnoreCase(name)) {
                return field;
            }
        }
        return null;
    }

    /** True when the rule reads a referenced record, so no SQL predicate can express it. */
    static boolean calls(String expression) {
        return expression != null && ANY_CALL.matcher(expression).find();
    }
}
