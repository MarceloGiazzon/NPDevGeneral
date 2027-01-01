package com.npdev.kernel.concepts;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ports.SequenceAllocator;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Rebuild-on-reload wrapper around the expensive {@link ConfiguredConceptGatewaySemanticPolicy}
 * full-model precomputation: an identity-compare cache against the live {@link CompiledModel}
 * (mirroring the {@code ModelHolder} {@code AtomicReference} idiom) means a request between hot
 * reloads pays one reference comparison, not a full model walk, while a reload is picked up on the
 * next call with no reconstruction of this wrapper itself.
 */
public final class LiveConceptGatewaySemanticPolicy implements ConceptGatewaySemanticPolicy {
    private final Supplier<CompiledModel> modelSupplier;
    private final SequenceAllocator sequenceAllocator;
    private final AtomicReference<CompiledModel> lastSeenModel = new AtomicReference<>();
    private volatile ConceptGatewaySemanticPolicy delegate;
    private final Object rebuildLock = new Object();

    public LiveConceptGatewaySemanticPolicy(Supplier<CompiledModel> modelSupplier, SequenceAllocator sequenceAllocator) {
        this.modelSupplier = Objects.requireNonNull(modelSupplier, "modelSupplier");
        this.sequenceAllocator = Objects.requireNonNull(sequenceAllocator, "sequenceAllocator");
    }

    /**
     * Returns the policy built from the currently-live model, rebuilding it only when the model
     * supplier's result has changed (by identity) since the last call. The fast path below is
     * lock-free; a rebuild is serialized under {@link #rebuildLock} and re-reads the supplier
     * INSIDE the lock so that two reloads racing in quick succession can never publish an older
     * model's policy after a newer one's -- whichever thread rebuilds second always re-fetches the
     * (by then) current model, so the last publish is always for the true latest model.
     */
    private ConceptGatewaySemanticPolicy current() {
        CompiledModel model = modelSupplier.get();
        if (model == lastSeenModel.get()) {
            ConceptGatewaySemanticPolicy cached = delegate;
            if (cached != null) {
                return cached;
            }
        }
        synchronized (rebuildLock) {
            CompiledModel latestModel = modelSupplier.get();
            if (delegate == null || latestModel != lastSeenModel.get()) {
                ConceptGatewaySemanticPolicy rebuilt =
                        ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(latestModel, sequenceAllocator);
                delegate = rebuilt;
                lastSeenModel.set(latestModel);
                return rebuilt;
            }
            return delegate;
        }
    }

    @Override
    public ConceptSemanticDecision normalizeAndValidate(ConceptGatewayRequestContext request) {
        return current().normalizeAndValidate(request);
    }

    @Override
    public ConceptSemanticDecision applyDefaultsAndDerivedValues(ConceptGatewayRequestContext request) {
        return current().applyDefaultsAndDerivedValues(request);
    }

    @Override
    public ConceptSemanticDecision validateLifecycleTransition(ConceptGatewayRequestContext request) {
        return current().validateLifecycleTransition(request);
    }

    @Override
    public ConceptSemanticDecision validateCreateState(ConceptGatewayRequestContext request) {
        return current().validateCreateState(request);
    }

    @Override
    public ConceptSemanticDecision validateFieldRules(ConceptGatewayRequestContext request) {
        return current().validateFieldRules(request);
    }

    @Override
    public ConceptSemanticDecision evaluateRuleProfiles(
            ConceptGatewayRequestContext request,
            List<ConceptRuleProfile> ruleProfiles
    ) {
        return current().evaluateRuleProfiles(request, ruleProfiles);
    }

    @Override
    public ConceptRecord filterVisibleFields(ConceptRecord record, ConceptGatewayRequestContext request) {
        return current().filterVisibleFields(record, request);
    }

    @Override
    public boolean isRowReadable(ConceptRecord record, ConceptGatewayRequestContext request) {
        return current().isRowReadable(record, request);
    }

    @Override
    public boolean isRowReadable(
            ConceptRecord record, ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        return current().isRowReadable(record, request, parents);
    }

    @Override
    public ConceptSemanticDecision applyDefaultsAndDerivedValues(
            ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        return current().applyDefaultsAndDerivedValues(request, parents);
    }

    @Override
    public ConceptSemanticDecision refuseUnreadableReferences(
            ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        return current().refuseUnreadableReferences(request, parents);
    }

    @Override
    public ConceptSemanticDecision evaluateRuleProfiles(
            ConceptGatewayRequestContext request,
            List<ConceptRuleProfile> ruleProfiles,
            ParentRecordLookup parents
    ) {
        return current().evaluateRuleProfiles(request, ruleProfiles, parents);
    }

    @Override
    public Object evaluateParentDefault(
            String conceptName,
            String expression,
            java.util.Map<String, Object> data,
            String tenantId,
            com.npdev.kernel.ExecutionContext context,
            ParentRecordLookup parents) {
        return current().evaluateParentDefault(conceptName, expression, data, tenantId, context, parents);
    }

    @Override
    public boolean isRowWritable(ConceptGatewayRequestContext request) {
        return current().isRowWritable(request);
    }

    @Override
    public boolean isRowWritable(ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        return current().isRowWritable(request, parents);
    }

    @Override
    public boolean isRowDeletable(ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        return current().isRowDeletable(request, parents);
    }

    @Override
    public ConceptSemanticDecision validateRestore(ConceptGatewayRequestContext request, RestoreLookup lookup) {
        return current().validateRestore(request, lookup);
    }

    @Override
    public java.util.List<String> takenUniqueFields(ConceptGatewayRequestContext request, UniqueLookup lookup) {
        return current().takenUniqueFields(request, lookup);
    }

    @Override
    public java.util.List<String> invariantRefs(String conceptName) {
        return current().invariantRefs(conceptName);
    }

    @Override
    public boolean writesAreSerial(String conceptName) {
        return current().writesAreSerial(conceptName);
    }

    @Override
    public boolean holdWritesUntilCommit(String conceptName, String tenantId) {
        return current().holdWritesUntilCommit(conceptName, tenantId);
    }

    @Override
    public boolean keepsRecordVersion(String conceptName) {
        return current().keepsRecordVersion(conceptName);
    }

    @Override
    public java.util.Set<String> platformKeptFields(String conceptName) {
        return current().platformKeptFields(conceptName);
    }

    @Override
    public java.util.Map<String, Object> completeStoredRow(
            String conceptName, java.util.Map<String, Object> stored, java.util.Map<String, Object> written) {
        return current().completeStoredRow(conceptName, stored, written);
    }

    @Override
    public boolean hasRowReadScope(String conceptName) {
        return current().hasRowReadScope(conceptName);
    }

    @Override
    public java.util.Map<String, String> rowRuleReferences(String conceptName) {
        return current().rowRuleReferences(conceptName);
    }

    @Override
    public java.util.Map<String, java.util.List<String>> fileFields() {
        return current().fileFields();
    }

    @Override
    public String fileRefusal(String conceptName, String field, String locale) {
        return current().fileRefusal(conceptName, field, locale);
    }

    @Override
    public java.util.Set<String> neverReadableFields(String conceptName) {
        return current().neverReadableFields(conceptName);
    }

    @Override
    public java.util.Optional<String> closedRecordRefusal(
            ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        return current().closedRecordRefusal(request, parents);
    }

    @Override
    public java.util.Set<String> fieldsNotShownOnEveryRecord(
            String conceptName, com.npdev.kernel.ExecutionContext context) {
        return current().fieldsNotShownOnEveryRecord(conceptName, context);
    }

    @Override
    public String hiddenFieldRefusal(String conceptName, String field, String locale) {
        return current().hiddenFieldRefusal(conceptName, field, locale);
    }

    @Override
    public java.util.Set<String> recordDependentReadFields(String conceptName) {
        return current().recordDependentReadFields(conceptName);
    }

    @Override
    public Optional<String> rowReadRule(String conceptName) {
        return current().rowReadRule(conceptName);
    }

    @Override
    public Object evaluateFieldDefault(String expression, java.util.Map<String, Object> data, String tenantId) {
        return current().evaluateFieldDefault(expression, data, tenantId);
    }

    @Override
    public Optional<String> resolveReferenceTarget(String conceptName, String fieldName) {
        return current().resolveReferenceTarget(conceptName, fieldName);
    }

    @Override
    public java.util.Map<String, Object> withDeclaredFieldNames(
            String conceptName, java.util.Map<String, Object> data, java.util.Map<String, Object> stored) {
        return current().withDeclaredFieldNames(conceptName, data, stored);
    }

    @Override
    public java.util.Map<String, Object> withDeclaredFieldNames(String conceptName, java.util.Map<String, Object> data) {
        return current().withDeclaredFieldNames(conceptName, data);
    }

    @Override
    public List<String> deniedWriteFields(ConceptGatewayRequestContext request) {
        return current().deniedWriteFields(request);
    }

    @Override
    public java.util.Map<String, Object> rowForCreateRules(
            ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        return current().rowForCreateRules(request, parents);
    }

    @Override
    public List<String> deniedWriteFields(
            ConceptGatewayRequestContext request, java.util.Map<String, Object> createRow) {
        return current().deniedWriteFields(request, createRow);
    }
}
