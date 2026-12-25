package com.npdev.kernel.concepts;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledInvariant;
import com.npdev.kernel.ports.InvariantEngine;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * REG-397: how a row about to be written is held to its concept's invariants -- the one judge of a flow's
 * createConcept / updateConcept step with {@code input} and of {@link ConceptGateway#save}: the same
 * {@link InvariantEngine} and every declared ref, on the row as it will be stored.
 */
public final class ConceptRowRules {

    private ConceptRowRules() {
    }

    /** Every ref the REST create and update evaluate. {@code required(<id>)} is left out: the write mints the id. */
    public static List<String> invariantRefs(CompiledConcept concept) {
        Set<String> idRefs = new HashSet<>();
        for (CompiledField field : concept.getFields()) {
            if (field.isId()) {
                idRefs.add("required(" + field.getName() + ")");
            }
        }
        List<String> refs = new ArrayList<>();
        for (CompiledInvariant invariant : concept.getInvariants()) {
            String ref = invariant == null || invariant.getRef() == null ? "" : invariant.getRef().trim();
            if (!ref.isEmpty() && !idRefs.contains(ref)) {
                refs.add(ref);
            }
        }
        return List.copyOf(refs);
    }

    /** The rules {@code row} breaks; empty when it keeps them all, or when there are none to keep. */
    public static List<InvariantEngine.Violation> violations(
            InvariantEngine engine,
            String conceptName,
            Object row,
            List<String> refs,
            InvariantEngine.EvaluationMetadata metadata,
            Map<String, Object> state
    ) {
        if (refs == null || refs.isEmpty()) {
            return List.of();
        }
        return engine.evaluate(new InvariantEngine.InvariantEvaluationRequest(conceptName, row, refs, metadata, state))
                .violations();
    }

    public static boolean isUnique(InvariantEngine.Violation violation) {
        return violation.details() != null && "unique".equals(violation.details().get("violationKind"));
    }
}
