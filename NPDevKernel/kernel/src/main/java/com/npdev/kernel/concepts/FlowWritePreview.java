package com.npdev.kernel.concepts;

import java.util.List;
import java.util.Map;

/**
 * REG-397: what a flow's createConcept / updateConcept step with {@code input} is about to leave in the store, so the
 * kernel can judge the concept's invariants on it before the persistence capability writes it. See
 * {@link ConceptGateway#previewFlowWrite}.
 *
 * @param row          the whole row as it will be stored: a create with its defaults, an update laid over the stored row;
 *                     {@code null} when there is nothing to judge (an update of a row that is not there)
 * @param payload      what the write must be handed: a create's defaults are already in it, so that a
 *                     {@code nextNumber()} default is allocated once; an update's recomputed derived values too; a
 *                     rollup is in neither. The value judged is the value stored
 * @param rowExists    the write's id names a row that is there
 * @param takenUnique  the fields whose unique values another live row already holds; empty when free
 * @param transitionRefusal why the update's status change may not happen (its guard, requiredPayload or a change the
 *                     lifecycle does not declare); {@code null} when it may, and for a create
 */
public record FlowWritePreview(
        Map<String, Object> row,
        Map<String, Object> payload,
        boolean rowExists,
        List<String> takenUnique,
        ConceptSemanticDecision transitionRefusal
) {
    public FlowWritePreview {
        takenUnique = takenUnique == null ? List.of() : List.copyOf(takenUnique);
    }

    /** An update of a row that is not there: the write itself reports it missing. */
    public static FlowWritePreview nothingToJudge() {
        return new FlowWritePreview(null, null, false, List.of(), null);
    }
}
