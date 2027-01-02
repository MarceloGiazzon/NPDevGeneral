package com.npdev.kernel;

import com.npdev.kernel.capabilities.CapabilityExecutionPolicy;
import com.npdev.kernel.events.EventEnvelope;
import com.npdev.kernel.security.PermissionDecision;
import com.npdev.kernel.security.PermissionRequirement;
import com.npdev.kernel.trace.FlowTraceMeta;
import com.npdev.kernel.trace.StepTrace;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * T2.B.5 (pure mechanical extraction, see docs/DSL2_AND_DECOMPOSITION_PLAN.md 2.B.5): the
 * {@code CAPABILITY_CALL} step-kind case body, split out of {@link KernelRunner#executeSteps}'s
 * switch verbatim -- no behavior change. See {@link InvariantCheckStep} for the shared
 * {@code execute} return convention. Stays a flat sibling of {@link KernelRunner} in {@code
 * com.npdev.kernel}, not a subpackage, for the same reason the rest of this split's files do: the
 * collaborators (evaluatePermission, validateInput, resolveEffectiveCapabilityPolicy,
 * invokeCapabilityWithPolicy, traceFailedStep) are package-private.
 */
final class CapabilityCallStep {

    private CapabilityCallStep() {
    }

    static KernelRunner.StepExecutionOutcome execute(KernelRunner runner, StepExecutionRequest req) {
        FlowDefinition flow = req.flow();
        FlowStepDefinition step = req.step();
        Object input = req.input();
        Map<String, Object> state = req.state();
        List<EventEnvelope> emittedEvents = req.emittedEvents();
        FlowTraceMeta traceMeta = req.traceMeta();
        List<StepTrace> stepTraces = req.stepTraces();
        String executionId = req.executionId();
        String defaultCorrelationId = req.defaultCorrelationId();
        int traceStepIndex = req.traceStepIndex();
        long stepStartedAt = req.stepStartedAt();
        Map<String, Object> stateBefore = req.stateBefore();
        Map<String, Object> stepInfo = req.stepInfo();
        ExecutionContext effectiveContext = req.effectiveContext();

        List<Object> args = KernelRunner.resolveArgs(step, state, input);

        PermissionDecision capabilityDecision = runner.evaluatePermission(
                effectiveContext,
                new PermissionRequirement("capability.invoke", "capability", step.getCapability())
        );
        if (!capabilityDecision.allowed()) {
            CapabilityError capabilityError = new CapabilityError(
                    "CAPABILITY_PERMISSION_DENIED",
                    capabilityDecision.message().isBlank()
                            ? "Capability invocation denied"
                            : capabilityDecision.message(),
                    CapabilityErrorKind.AUTH,
                    Map.of(
                            "capability", step.getCapability(),
                            "operation", step.getOperation(),
                            "adapterId", step.getCapabilityAdapterId(),
                            "permissionCode", capabilityDecision.code()
                    )
            );
            runner.traceFailedStep(
                    traceMeta,
                    step,
                    traceStepIndex,
                    stepStartedAt,
                    stateBefore,
                    state,
                    stepInfo,
                    List.of(),
                    capabilityError,
                    stepTraces
            );
            return KernelRunner.StepExecutionOutcome.failed(ExecutionResult.capabilityFailed(
                    flow.getName(),
                    emittedEvents,
                    step.getName(),
                    traceStepIndex,
                    step.getCapability(),
                    step.getOperation(),
                    step.getCapabilityAdapterId(),
                    capabilityError,
                    executionId,
                    Objects.toString(state.get("correlationId"), defaultCorrelationId),
                    executionId
            ));
        }

        // Capability contract validation: input shape must be validated before dispatch.
        List<InputValidationError> capabilityInputErrors = runner.validateInput(step.getCapabilityInputSchema(),
                args == null || args.isEmpty() ? null : args.get(0));
        if (!capabilityInputErrors.isEmpty()) {
            CapabilityError capabilityError = new CapabilityError(
                    "CAPABILITY_CONTRACT_INPUT_INVALID",
                    "Capability input validation failed",
                    CapabilityErrorKind.CONTRACT,
                    Map.of(
                            "capability", step.getCapability(),
                            "operation", step.getOperation(),
                            "adapterId", step.getCapabilityAdapterId(),
                            "validationErrors", capabilityInputErrors
                    )
            );
            runner.traceFailedStep(
                    traceMeta,
                    step,
                    traceStepIndex,
                    stepStartedAt,
                    stateBefore,
                    state,
                    stepInfo,
                    List.of(),
                    capabilityError,
                    stepTraces
            );
            return KernelRunner.StepExecutionOutcome.failed(ExecutionResult.capabilityFailed(
                    flow.getName(),
                    emittedEvents,
                    step.getName(),
                    traceStepIndex,
                    step.getCapability(),
                    step.getOperation(),
                    step.getCapabilityAdapterId(),
                    capabilityError,
                    executionId,
                    Objects.toString(state.get("correlationId"), defaultCorrelationId),
                    executionId
            ));
        }

        // REG-338 / REG-330: a createConcept / updateConcept step must pass the concept's row-level and
        // field-level write rules as the flow's actor, exactly as the REST write does -- the adapter
        // below never consults them. They answer before any invariant does (REG-363), as on the REST write.
        // A call that reaches the record store without being one of those steps is held to the same rules.
        FlowStepDefinition.ConceptWrite conceptWrite = step.getConceptWrite();
        if (runner.conceptGateway() != null) {
            CapabilityError rowScopeDenied = conceptWrite != null
                    ? rowWriteDenial(runner, flow, step, args, state, effectiveContext)
                    : directStoreDenial(runner, step, args, state, effectiveContext);
            if (rowScopeDenied != null) {
                runner.traceFailedStep(
                        traceMeta,
                        step,
                        traceStepIndex,
                        stepStartedAt,
                        stateBefore,
                        state,
                        stepInfo,
                        List.of(),
                        rowScopeDenied,
                        stepTraces
                );
                return KernelRunner.StepExecutionOutcome.failed(ExecutionResult.capabilityFailed(
                        flow.getName(),
                        emittedEvents,
                        step.getName(),
                        traceStepIndex,
                        step.getCapability(),
                        step.getOperation(),
                        step.getCapabilityAdapterId(),
                        rowScopeDenied,
                        executionId,
                        Objects.toString(state.get("correlationId"), defaultCorrelationId),
                        executionId
                ));
            }
        }

        String correlationId = Objects.toString(state.get("correlationId"), null);
        stepInfo.put("capability", step.getCapability());
        stepInfo.put("operation", step.getOperation());
        stepInfo.put("adapterId", step.getCapabilityAdapterId());
        CapabilityExecutionPolicy policy = step.getCapabilityExecutionPolicy() == null
                ? CapabilityExecutionPolicy.defaults()
                : step.getCapabilityExecutionPolicy();
        KernelRunner.EffectiveCapabilityPolicy effectivePolicy = runner.resolveEffectiveCapabilityPolicy(
                step,
                policy,
                KernelRunner.normalizeTenantOrDefault(effectiveContext.tenantId())
        );
        stepInfo.put("retryCount", effectivePolicy.retryMaxAttempts());
        stepInfo.put("retryDelayMs", effectivePolicy.retryBaseDelayMs());
        stepInfo.put("retryMaxDelayMs", effectivePolicy.retryMaxDelayMs());
        stepInfo.put("timeoutMs", effectivePolicy.timeoutMs());
        stepInfo.put("circuitOpenAfterFailures", effectivePolicy.circuitOpenAfterFailures());
        stepInfo.put("circuitOpenMs", effectivePolicy.circuitOpenMs());
        stepInfo.put("bulkheadMaxConcurrent", effectivePolicy.bulkheadMaxConcurrent());
        stepInfo.put("cacheIdempotencyFailures", effectivePolicy.cacheIdempotencyFailures());
        stepInfo.put("failureClassification",
                policy.failureClassification() == null ? null : policy.failureClassification().name());

        String idempotencyKey = KernelRunner.resolveIdempotencyKey(policy, state, input);
        if (idempotencyKey != null) {
            stepInfo.put("idempotencyKey", idempotencyKey);
        }

        // REG-397: a createConcept / updateConcept step must satisfy the concept's invariants exactly as the REST create
        // and update do -- the persistence adapter fills defaults and refuses bad values, it never evaluates an
        // invariant. A failure is the INVARIANT_FAILED outcome an invariantCheck step produces.
        // REG-400: the check and the write it allows are one step for a concept with a conflicts() rule.
        String tenantId = KernelRunner.normalizeTenantOrDefault(effectiveContext.tenantId());
        List<Object> resolvedArgs = args;
        java.util.function.Supplier<Attempt> write = () -> {
            List<Object> dispatched = resolvedArgs;
            if (conceptWrite != null && !runner.answersFromCache(step, idempotencyKey, tenantId)) {
                FlowWriteRules.Verdict verdict = FlowWriteRules.judge(runner, flow, step, dispatched, state,
                        input, effectiveContext, traceStepIndex,
                        Objects.toString(state.get("correlationId"), defaultCorrelationId));
                if (!verdict.violations().isEmpty()) {
                    return new Attempt(verdict.violations(), null);
                }
                if (verdict.refusal() != null) {
                    return new Attempt(List.of(), verdict.refusal());
                }
                dispatched = verdict.args();
            }
            return new Attempt(List.of(), runner.invokeCapabilityWithPolicy(
                    step,
                    dispatched,
                    state,
                    correlationId,
                    idempotencyKey,
                    policy,
                    effectivePolicy,
                    stepInfo,
                    tenantId
            ));
        };
        com.npdev.kernel.concepts.ConceptGateway gateway = runner.conceptGateway();
        String written = conceptWrite == null ? null : KernelRunner.resolveInvariantConceptName(step, flow);
        Attempt attempt = gateway == null || written == null || written.isBlank()
                ? write.get()
                : gateway.runSerialized(written, CapabilityInvoker.flowStateTenantId(state), write);
        if (!attempt.violations().isEmpty()) {
            runner.traceFailedStep(
                    traceMeta,
                    step,
                    traceStepIndex,
                    stepStartedAt,
                    stateBefore,
                    state,
                    stepInfo,
                    attempt.violations(),
                    null,
                    stepTraces
            );
            return KernelRunner.StepExecutionOutcome.failed(ExecutionResult.invariantFailed(
                    flow.getName(),
                    attempt.violations(),
                    emittedEvents,
                    "Invariant check failed at step: " + step.getName(),
                    executionId,
                    Objects.toString(state.get("correlationId"), defaultCorrelationId),
                    executionId
            ));
        }
        CapabilityResult capabilityResult = attempt.result();
        if (!capabilityResult.ok()) {
            CapabilityError capabilityError = capabilityResult.error();
            if (capabilityError == null) {
                capabilityError = new CapabilityError(
                        "CAPABILITY_RESULT_INVALID",
                        "Capability dispatcher returned failed result without error",
                        CapabilityErrorKind.PERMANENT,
                        Map.of(
                                "capability", step.getCapability(),
                                "operation", step.getOperation(),
                                "adapterId", step.getCapabilityAdapterId()
                        )
                );
            } else {
                CapabilityErrorKind overriddenKind = policy.applyFailureClassification(capabilityError.kind());
                if (overriddenKind != capabilityError.kind()) {
                    capabilityError = new CapabilityError(
                            capabilityError.code(),
                            capabilityError.message(),
                            overriddenKind,
                            capabilityError.details()
                    );
                }
            }
            // A database integrity violation (a bond/FK to a missing row, or a unique
            // conflict) is a caller CONTRACT failure, not a system error. The persistence
            // adapter surfaces it with a stable message signature; recover the CONTRACT
            // classification here in case an intermediate sandbox/dispatch wrapper widened
            // it to a generic kind (which would otherwise report system_exception).
            capabilityError = KernelRunner.reclassifyIntegrityViolation(capabilityError);
            // FORM P3-T5c: createConcept ifExists: skip -- an already-existing row is not a failure; the step output is null.
            if ("skip".equals(step.getIfExists()) && CapabilityInvoker.isUniqueViolation(capabilityError)) {
                String skippedOutputRef = KernelRunner.normalizeRef(step.getOutputRef());
                if (!skippedOutputRef.isBlank()) {
                    state.put(skippedOutputRef, null);
                }
                state.put("last", null);
                return null;
            }
            // FORM P3-T5c: capabilityCall errorTarget -- the failure becomes a value the flow can branch on
            // ({code, message, kind, retryable, httpStatus?, details}) and the step succeeds with no output.
            if (step.getErrorTarget() != null) {
                String errorKey = KernelRunner.normalizeRef(step.getErrorTarget());
                state.put(errorKey, com.npdev.kernel.procedures.DefaultProcedureExecutor.errorDescription(
                        capabilityError, capabilityError.code(), capabilityError.message()));
                String failedOutputRef = KernelRunner.normalizeRef(step.getOutputRef());
                if (!failedOutputRef.isBlank()) {
                    state.remove(failedOutputRef);
                }
                state.put("last", null);
                return null;
            }
            runner.traceFailedStep(
                    traceMeta,
                    step,
                    traceStepIndex,
                    stepStartedAt,
                    stateBefore,
                    state,
                    stepInfo,
                    List.of(),
                    capabilityError,
                    stepTraces
            );
            return KernelRunner.StepExecutionOutcome.failed(ExecutionResult.capabilityFailed(
                    flow.getName(),
                    emittedEvents,
                    step.getName(),
                    traceStepIndex,
                    step.getCapability(),
                    step.getOperation(),
                    step.getCapabilityAdapterId(),
                    capabilityError,
                    executionId,
                    Objects.toString(state.get("correlationId"), defaultCorrelationId),
                    executionId
            ));
        }
        Object output = capabilityResult.value();

        // Capability contract validation: output shape must be validated after dispatch.
        List<InputValidationError> capabilityOutputErrors = runner.validateInput(step.getCapabilityOutputSchema(), output);
        if (!capabilityOutputErrors.isEmpty()) {
            CapabilityError capabilityError = new CapabilityError(
                    "CAPABILITY_CONTRACT_OUTPUT_INVALID",
                    "Capability output validation failed",
                    CapabilityErrorKind.CONTRACT,
                    Map.of(
                            "capability", step.getCapability(),
                            "operation", step.getOperation(),
                            "adapterId", step.getCapabilityAdapterId(),
                            "validationErrors", capabilityOutputErrors
                    )
            );
            runner.traceFailedStep(
                    traceMeta,
                    step,
                    traceStepIndex,
                    stepStartedAt,
                    stateBefore,
                    state,
                    stepInfo,
                    List.of(),
                    capabilityError,
                    stepTraces
            );
            return KernelRunner.StepExecutionOutcome.failed(ExecutionResult.capabilityFailed(
                    flow.getName(),
                    emittedEvents,
                    step.getName(),
                    traceStepIndex,
                    step.getCapability(),
                    step.getOperation(),
                    step.getCapabilityAdapterId(),
                    capabilityError,
                    executionId,
                    Objects.toString(state.get("correlationId"), defaultCorrelationId),
                    executionId
            ));
        }


        if (step.getErrorTarget() != null) {
            state.remove(KernelRunner.normalizeRef(step.getErrorTarget()));
        }
        String outputRef = KernelRunner.normalizeRef(step.getOutputRef());
        if (!outputRef.isBlank()) {
            state.put(outputRef, output);
        }
        state.put("last", output);
        return null;
    }

    /**
     * REG-338 / REG-330: runs the concept's row-level and field-level write rules for this createConcept / updateConcept step
     * as the flow's actor (see {@link FlowActor}) and returns the AUTH failure to report, or
     * {@code null} when the write may proceed. The check is skipped where there is no trustworthy
     * actor to evaluate (a platform principal, or an instance that predates the actor snapshot) and
     * when the payload is not an object (nothing to scope-check; the step's own input validation
     * reports it).
     */
    private static CapabilityError rowWriteDenial(
            KernelRunner runner,
            FlowDefinition flow,
            FlowStepDefinition step,
            List<Object> args,
            Map<String, Object> state,
            ExecutionContext effectiveContext
    ) {
        if (args == null || args.isEmpty() || !(args.get(0) instanceof Map<?, ?> payload)) {
            return null;
        }
        ExecutionContext actor = FlowActor.writeCheckContext(state, effectiveContext);
        String conceptName = KernelRunner.resolveInvariantConceptName(step, flow);
        if (actor == null || conceptName == null || conceptName.isBlank()) {
            return null;
        }
        Map<String, Object> data = stringKeys(payload);
        try {
            if (CapabilityInvoker.onlyAddsARow(step)) {
                runner.conceptGateway().authorizeFlowInsert(conceptName, data, actor);
            } else {
                runner.conceptGateway().authorizeFlowWrite(
                        conceptName, null, data, step.getConceptWrite().isUpdate(), actor);
            }
            return null;
        } catch (com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException denied) {
            return writeDenied(step, conceptName, denied.getMessage(), denied.code());
        }
    }

    /**
     * A call to the record store that the model did not write as createConcept / updateConcept. The store applies no
     * access rule, so the authoring layer refuses such a step (REG-393); a flow definition that reaches the kernel with
     * one anyway is held to the rules here. For a flow run for a person, {@code save} into the flow's own concept is
     * judged as createConcept / updateConcept are (row, field and closed-record rules, then the status change). Every
     * other operation reads or removes records past their rules, and a save that names its concept may spell one the
     * rules do not know, so both are refused. The platform (a {@code runAs: "system"} flow) is not limited.
     */
    private static CapabilityError directStoreDenial(
            KernelRunner runner,
            FlowStepDefinition step,
            List<Object> args,
            Map<String, Object> state,
            ExecutionContext effectiveContext
    ) {
        if (!CapabilityInvoker.isPersistenceCall(step)) {
            return null;
        }
        ExecutionContext actor = FlowActor.writeCheckContext(state, effectiveContext);
        if (actor == null) {
            return null;
        }
        String concept = Objects.toString(state.get("_npdevEntityName"), "");
        if (!"save".equalsIgnoreCase(step.getOperation().trim()) || args == null || args.size() != 1
                || !(args.get(0) instanceof Map<?, ?> payload) || concept.isBlank()) {
            return new CapabilityError(
                    "CAPABILITY_DIRECT_STORE_DENIED",
                    "A flow running for a person reaches records only through createConcept, updateConcept, "
                            + "readConcept, listConcepts and deleteConcept",
                    CapabilityErrorKind.AUTH,
                    Map.of("capability", step.getCapability(), "operation", step.getOperation()));
        }
        Map<String, Object> data = stringKeys(payload);
        com.npdev.kernel.concepts.ConceptGateway gateway = runner.conceptGateway();
        try {
            gateway.authorizeFlowWrite(concept, null, data, false, actor);
            com.npdev.kernel.concepts.ConceptSemanticDecision statusChange = gateway
                    .previewFlowWrite(concept, data, false, CapabilityInvoker.flowStateTenantId(state), actor, actor)
                    .map(com.npdev.kernel.concepts.FlowWritePreview::transitionRefusal)
                    .orElse(null);
            return statusChange == null
                    ? null
                    : writeDenied(step, concept, statusChange.message(), statusChange.code());
        } catch (com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException denied) {
            return writeDenied(step, concept, denied.getMessage(), denied.code());
        }
    }

    private static CapabilityError writeDenied(
            FlowStepDefinition step, String conceptName, String message, String gatewayCode) {
        return new CapabilityError(
                "CAPABILITY_WRITE_SCOPE_DENIED",
                message,
                CapabilityErrorKind.AUTH,
                Map.of(
                        "capability", step.getCapability(),
                        "operation", step.getOperation(),
                        "adapterId", step.getCapabilityAdapterId() == null ? "" : step.getCapabilityAdapterId(),
                        "concept", conceptName,
                        "gatewayCode", gatewayCode
                )
        );
    }

    private static Map<String, Object> stringKeys(Map<?, ?> payload) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : payload.entrySet()) {
            out.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return out;
    }

    /** What the check-and-write of one step came to: the invariants it broke, else the capability's answer. */
    private record Attempt(List<com.npdev.kernel.ports.InvariantEngine.Violation> violations, CapabilityResult result) {
    }
}
