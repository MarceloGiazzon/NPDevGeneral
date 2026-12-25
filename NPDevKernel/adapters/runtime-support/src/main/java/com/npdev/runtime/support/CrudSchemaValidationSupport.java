package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.runtime.support.GeneratedCrudRuntimeSupport.InvariantViolationDetail;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.kernel.concepts.ConceptFieldRules;
import com.npdev.kernel.ports.InvariantEngine;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import static com.npdev.runtime.support.crud.uniqueness.InvariantMessageSupport.extractFieldPath;
import static com.npdev.runtime.support.crud.uniqueness.InvariantMessageSupport.extractPathFromMessage;
import static com.npdev.runtime.support.crud.uniqueness.InvariantMessageSupport.inferInvariantFromMessage;
import static com.npdev.runtime.support.crud.valuecoercion.DslTypeCoercionSupport.normalizeByDslType;
import static com.npdev.runtime.support.crud.valuecoercion.ValueCoercionSupport.normalizeType;
import static com.npdev.runtime.support.crud.valuecoercion.ValueCoercionSupport.readPayloadValue;
import static com.npdev.runtime.support.GeneratedCrudRuntimeSupport.normalize;

/**
 * CARVE-3: the REST surface's field validation and the violation-detail mappers, moved out of
 * GeneratedCrudRuntimeSupport. The value rules themselves are the kernel's {@link ConceptFieldRules};
 * what stays here is what needs the store (reference existence).
 */
final class CrudSchemaValidationSupport {
    private final GeneratedCrudRuntimeSupport owner;

    CrudSchemaValidationSupport(GeneratedCrudRuntimeSupport owner) {
        this.owner = owner;
    }

    private Optional<CompiledConcept> findEntity(String name) {
        return owner.findEntity(name);
    }

    private Optional<CompiledField> resolveReferenceAnchor(CompiledField referenceField, CompiledConcept targetEntity) {
        return owner.resolveReferenceAnchor(referenceField, targetEntity);
    }

    private boolean existsByAnchor(CompiledConcept entity, CompiledField anchor, Object value, boolean existenceOnly) {
        return owner.existsByAnchor(entity, anchor, value, existenceOnly);
    }

    List<String> validateFieldTypesAndReferences(CompiledConcept entity, Map<String, Object> payload) {
        if (entity == null || entity.getName() == null || entity.getName().isBlank()) {
            return List.of("Entity metadata is required for runtime field validation");
        }
        List<String> violations = new ArrayList<>();
        for (CompiledField field : entity.getFields()) {
            if (field == null || field.getName() == null || field.getName().isBlank()) {
                continue;
            }
            if (field.isId()) {
                continue;
            }

            Object value = readPayloadValue(payload, field.getName());
            if (value == null) {
                continue;
            }

            // Reference existence needs the store, so it stays here; required/unique/expression invariants
            // belong to the invariant engine.
            if ("reference".equals(normalizeType(field.getDslType()))) {
                validateReferenceField(entity.getName(), field, value, violations);
            }
            // Every other value rule (enum/date/datetime/nested schema, maxLength/min/max/precision/scale,
            // pattern, check digits) is ConceptFieldRules, shared with the gateway and flow write paths.
            violations.addAll(ConceptFieldRules.valueViolations(
                    entity.getName(), field, value, readPayloadValue(payload, "id")));
        }
        return violations;
    }

    private void validateReferenceField(
            String entityName,
            CompiledField field,
            Object value,
            List<String> violations
    ) {
        String targetEntityName = field.getReferenceTarget();
        if (targetEntityName == null || targetEntityName.isBlank()) {
            violations.add("Entity " + entityName + ": reference field '" + field.getName()
                    + "' has no target entity");
            return;
        }

        Optional<CompiledConcept> targetEntityOpt = findEntity(targetEntityName);
        if (targetEntityOpt.isEmpty()) {
            violations.add("Entity " + entityName + ": reference target '" + targetEntityName
                    + "' not found in compiled model");
            return;
        }

        CompiledConcept targetEntity = targetEntityOpt.get();
        CompiledField anchor = resolveReferenceAnchor(field, targetEntity).orElse(null);
        if (anchor == null) {
            violations.add("Entity " + entityName + ": reference field '" + field.getName()
                    + "' has no resolvable target anchor");
            return;
        }

        Object anchorValue = normalizeByDslType(anchor.getDslType(), value);
        if (anchorValue == null) {
            violations.add("Entity " + entityName + ": reference field '" + field.getName()
                    + "' must match anchor " + targetEntityName + "." + anchor.getName());
            return;
        }

        // The question here is tenant + existence ONLY, in both engines (the JDBC SELECT always was). Who may POINT at a
        // target the writer cannot read is enforceBondTargetTenant's separate check (REG-336 strict read of a CHANGED
        // pointer, REG-372 linkWithoutRead), and the service runs it BEFORE this validation -- so a changed pointer to an
        // unreadable row is already refused there, with the same bond_target_not_found a missing row gets. An update
        // re-sends the whole merged record, so an UNCHANGED pointer reaches this point for a role that cannot read its
        // target; asking the in-memory engine for the writer's strict read here refused it as "points to non-existent"
        // while JDBC accepted it (proved by GeneratedCrudRuntimeSupportUnchangedPointerSchemaValidationTest).
        if (!existsByAnchor(targetEntity, anchor, anchorValue, true)) {
            violations.add("Entity " + entityName + ": reference '" + field.getName()
                    + "' points to non-existent " + targetEntityName + "." + anchor.getName()
                    + " " + anchorValue);
        }
    }

    InvariantViolationDetail toTypedViolation(String concept, String message) {
        String path = extractPathFromMessage(message);
        String invariant = inferInvariantFromMessage(path, message);
        return new InvariantViolationDetail(
                "invariant_failed",
                concept,
                invariant,
                path,
                message,
                false
        );
    }

    InvariantViolationDetail toInvariantViolation(
            String concept,
            InvariantEngine.Violation violation,
            Set<String> uniqueInvariantRefs
    ) {
        String invariant = violation == null || violation.invariantRef() == null || violation.invariantRef().isBlank()
                ? "unknown_invariant"
                : violation.invariantRef();
        String message = violation == null || violation.message() == null || violation.message().isBlank()
                ? "Invariant validation failed"
                : violation.message();
        String path = extractFieldPath(violation);
        boolean unique = uniqueInvariantRefs.contains(normalize(invariant))
                || message.toLowerCase(Locale.ROOT).contains("unique constraint violated");
        Object expression = violation == null || violation.details() == null
                ? null
                : violation.details().get("expression");

        return new InvariantViolationDetail(
                "invariant_failed",
                concept,
                invariant,
                path,
                message,
                unique,
                expression == null ? null : String.valueOf(expression)
        );
    }
}
