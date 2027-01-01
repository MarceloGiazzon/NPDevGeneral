package com.npdev.kernel;

import com.npdev.kernel.concepts.AuthoredWrites;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptRowRules;
import com.npdev.kernel.concepts.ConceptSemanticDecision;
import com.npdev.kernel.concepts.FlowWritePreview;
import com.npdev.kernel.ports.InvariantEngine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * REG-397: holds what a createConcept / updateConcept step is about to save to the concept's invariants, as the REST
 * create and update do -- the same {@link InvariantEngine}, every declared ref, the row as it will be stored. The
 * persistence adapter behind the step fills defaults and refuses bad values, but it never evaluates an invariant, so the
 * check sits above it and is the same for every adapter.
 */
final class FlowWriteRules {

    /**
     * What the step does next.
     *
     * @param args       the arguments to dispatch (a create's defaults already in them)
     * @param violations non-empty: the step fails as a failed invariantCheck does
     * @param refusal    non-null: the result to treat as the capability's, instead of calling it (a taken unique value,
     *                   which {@code ifExists} and {@code errorTarget} handle as they handle the store's own refusal)
     */
    record Verdict(
            List<Object> args,
            List<InvariantEngine.Violation> violations,
            List<String> refs,
            CapabilityResult refusal
    ) {
        static Verdict proceed(List<Object> args) {
            return new Verdict(args, List.of(), List.of(), null);
        }
    }

    private FlowWriteRules() {
    }

    static Verdict judge(
            KernelRunner runner,
            FlowDefinition flow,
            FlowStepDefinition step,
            List<Object> args,
            Map<String, Object> state,
            Object input,
            ExecutionContext effective,
            int traceStepIndex,
            String correlationId
    ) {
        FlowStepDefinition.ConceptWrite write = step.getConceptWrite();
        if (write == null || args == null || args.isEmpty() || !(args.get(0) instanceof Map<?, ?> payload)) {
            return Verdict.proceed(args);
        }
        String concept = KernelRunner.resolveInvariantConceptName(step, flow);
        Check check = new Check(runner, flow, step, concept, state, traceStepIndex, correlationId);

        ConceptGateway gateway = runner.conceptGateway();
        Optional<FlowWritePreview> preview = Optional.empty();
        if (gateway != null && concept != null && !concept.isBlank()) {
            String tenantId = CapabilityInvoker.flowStateTenantId(state);
            String actorId = CapabilityInvoker.flowStateActorId(state);
            ConceptGateway target = gateway;
            java.util.function.Supplier<Optional<FlowWritePreview>> ask = () -> target.previewFlowWrite(
                    concept, stringKeys(payload), write.isUpdate(), tenantId,
                    actorId == null ? null : ExecutionContext.of(tenantId, actorId),
                    FlowActor.stepContext(state, effective));
            try {
                // A record may start in any declared state when the model decided that state, not the caller.
                preview = write.modelState() != null && write.modelState().decided(payload, input)
                        ? AuthoredWrites.run(ask)
                        : ask.get();
            } catch (RuntimeException failure) {
                // Never dispatch a write that could not be judged.
                return new Verdict(args, List.of(), List.of(), CapabilityResult.failure(
                        "CAPABILITY_CONTRACT_INPUT_INVALID",
                        Objects.toString(failure.getMessage(), failure.getClass().getSimpleName()),
                        CapabilityErrorKind.CONTRACT,
                        Map.of("concept", concept)));
            }
        }
        if (preview.isEmpty()) {
            // No gateway to say what the stored row will be, so only what the payload alone can answer: REG-262's
            // required fields of a create.
            if (!write.isCreate() || write.requiredInvariantRefs().isEmpty()) {
                return Verdict.proceed(args);
            }
            return new Verdict(args, check.violations(args.get(0), write.requiredInvariantRefs()),
                    write.requiredInvariantRefs(), null);
        }

        FlowWritePreview next = preview.get();
        boolean skipsExisting = CapabilityInvoker.onlyAddsARow(step);
        if (next.row() == null || (skipsExisting && next.rowExists())) {
            return Verdict.proceed(args); // nothing will be written; the write says so itself
        }
        // A create never writes over a record: the store would take a taken id as an update of that record. Worded as
        // a duplicate, so ifExists, errorTarget and the REST answer (409) handle it as the store's own refusal.
        if (write.isCreate() && next.rowExists()) {
            return new Verdict(args, List.of(), List.of(), CapabilityResult.failure(
                    "CAPABILITY_CONTRACT_UNIQUE_VIOLATION",
                    "Unique constraint violated: another " + concept + " record already has this id",
                    CapabilityErrorKind.CONTRACT,
                    Map.of("concept", concept, "field", "id")));
        }
        ConceptSemanticDecision transition = next.transitionRefusal();
        if (transition != null) {
            // The status change itself is refused (guard, requiredPayload, undeclared): the flow ends as a failed
            // invariant does, under the gateway's own code and words.
            return new Verdict(args, List.of(new InvariantEngine.Violation(
                    transition.code(), transition.message(), "lifecycle", concept, flow.getName(), step.getName(),
                    traceStepIndex, transition.details())), List.of(), null);
        }
        List<InvariantEngine.Violation> violations = check.violations(next.row(), write.invariantRefs());
        boolean onlyUnique = violations.stream().allMatch(ConceptRowRules::isUnique);
        boolean taken = !next.takenUnique().isEmpty() || violations.stream().anyMatch(ConceptRowRules::isUnique);
        if (taken && (skipsExisting || onlyUnique)) {
            return new Verdict(args, List.of(), List.of(), uniqueRefusal(concept, next, violations));
        }
        if (!violations.isEmpty()) {
            return new Verdict(args, violations, write.invariantRefs(), null);
        }
        List<Object> dispatched = new ArrayList<>(args);
        dispatched.set(0, next.payload());
        return Verdict.proceed(dispatched);
    }

    private record Check(
            KernelRunner runner,
            FlowDefinition flow,
            FlowStepDefinition step,
            String concept,
            Map<String, Object> state,
            int traceStepIndex,
            String correlationId
    ) {
        List<InvariantEngine.Violation> violations(Object row, List<String> refs) {
            if (refs.isEmpty()) {
                return List.of();
            }
            return KernelRunner.enrichInvariantViolations(
                    ConceptRowRules.violations(
                            runner.invariantEngine,
                            concept,
                            row,
                            refs,
                            new InvariantEngine.EvaluationMetadata(
                                    flow.getName(),
                                    step.getName(),
                                    traceStepIndex,
                                    FlowStepDefinition.InvariantCheckpoint.PRE,
                                    correlationId
                            ),
                            state),
                    concept, flow.getName(), step.getName(), traceStepIndex, refs);
        }
    }

    /** Worded as the store words it, so a duplicate reads the same on every engine ({@code isUniqueViolation}). */
    private static CapabilityResult uniqueRefusal(
            String concept, FlowWritePreview preview, List<InvariantEngine.Violation> violations) {
        String fields = !preview.takenUnique().isEmpty()
                ? String.join(", ", preview.takenUnique())
                : violations.stream()
                        .filter(ConceptRowRules::isUnique)
                        .map(InvariantEngine.Violation::invariantRef)
                        .findFirst().orElse("");
        return CapabilityResult.failure(
                "CAPABILITY_CONTRACT_UNIQUE_VIOLATION",
                "Unique constraint violated: another " + concept + " record already has this " + fields,
                CapabilityErrorKind.CONTRACT,
                Map.of("concept", concept, "field", fields));
    }

    private static Map<String, Object> stringKeys(Map<?, ?> payload) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : payload.entrySet()) {
            out.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return out;
    }
}
