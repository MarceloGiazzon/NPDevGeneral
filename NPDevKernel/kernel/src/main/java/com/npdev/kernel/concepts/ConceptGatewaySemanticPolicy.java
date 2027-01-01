package com.npdev.kernel.concepts;

import java.util.List;
import java.util.Optional;

public interface ConceptGatewaySemanticPolicy {
    ConceptGatewaySemanticPolicy NOOP = new ConceptGatewaySemanticPolicy() {
    };

    default ConceptSemanticDecision normalizeAndValidate(ConceptGatewayRequestContext request) {
        return ConceptSemanticDecision.allow(request.data());
    }

    default ConceptSemanticDecision applyDefaultsAndDerivedValues(ConceptGatewayRequestContext request) {
        return ConceptSemanticDecision.allow(request.data());
    }

    default ConceptSemanticDecision validateLifecycleTransition(ConceptGatewayRequestContext request) {
        return ConceptSemanticDecision.allow(request.data());
    }

    /**
     * Asked only for a new record whose values a caller typed: the lifecycle status may be the initial state or left out.
     */
    default ConceptSemanticDecision validateCreateState(ConceptGatewayRequestContext request) {
        return ConceptSemanticDecision.allow(request.data());
    }

    /**
     * The declared VALUE rules of the fields present in the write (pattern, lengths, numeric range,
     * precision, check digits, type format), judged after defaults and derived values are in. An
     * allowed decision carries the data to store (domain-type normalization applied). The persistence
     * adapters call this too, because a flow's write step does not go through {@code save}.
     */
    default ConceptSemanticDecision validateFieldRules(ConceptGatewayRequestContext request) {
        return ConceptSemanticDecision.allow(request.data());
    }

    default ConceptSemanticDecision evaluateRuleProfiles(
            ConceptGatewayRequestContext request,
            List<ConceptRuleProfile> ruleProfiles
    ) {
        return ConceptSemanticDecision.allow(request.data()).withRuleProfiles(ruleProfiles);
    }

    default ConceptRecord filterVisibleFields(ConceptRecord record, ConceptGatewayRequestContext request) {
        return record;
    }

    /**
     * LNCH-13: row-level (data-scoped) read authorization -- does the caller's declared
     * {@code access.read} rule (if any) allow this specific record to be visible to them?
     * Called per-record for read/list/query; a {@code false} result means the record is treated
     * as though it doesn't exist (not found for {@code read}, silently omitted for
     * {@code list}/{@code query}) -- worded like "not found" rather than "forbidden" so a denial
     * never confirms a row exists in another user's scope.
     */
    default boolean isRowReadable(ConceptRecord record, ConceptGatewayRequestContext request) {
        return true;
    }

    /**
     * B34: {@link #isRowReadable(ConceptRecord, ConceptGatewayRequestContext)} for a caller that can read the records
     * the row refers to, so {@code access.read} may use {@code parentField('<referenceField>', '<targetField>')}. The
     * two-argument form of a policy that has such a rule must deny it. The default ignores the lookup.
     */
    default boolean isRowReadable(
            ConceptRecord record, ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        return isRowReadable(record, request);
    }

    /** B33: {@link #applyDefaultsAndDerivedValues} able to read referenced records for {@code parentField}. */
    default ConceptSemanticDecision applyDefaultsAndDerivedValues(
            ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        return applyDefaultsAndDerivedValues(request);
    }

    /**
     * B33: a write that newly points a reference an invariant reads through at a record the writer may not read is
     * refused as if the rule had failed, so the outcome says nothing about a hidden record. REG-400: the same for any
     * reference to a concept with {@code access.read}, as the REST create and update do, so flows, procedures and panel
     * actions cannot point at a record and read its label back. {@code linkWithoutRead}, a reference the write leaves
     * unchanged, seeding and the platform's own writes are not asked.
     */
    default ConceptSemanticDecision refuseUnreadableReferences(
            ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        return ConceptSemanticDecision.allow(request.data());
    }

    /** B33: {@link #evaluateRuleProfiles} able to read referenced records, for invariants with {@code parentField}. */
    default ConceptSemanticDecision evaluateRuleProfiles(
            ConceptGatewayRequestContext request,
            List<ConceptRuleProfile> ruleProfiles,
            ParentRecordLookup parents
    ) {
        return evaluateRuleProfiles(request, ruleProfiles);
    }

    /**
     * LNCH-13: row-level (data-scoped) write authorization -- does the caller's declared
     * {@code access.write} rule (if any) allow this save/delete to proceed? Evaluated against
     * the record being affected -- for an update/delete the previous record (so a caller can't
     * modify/delete a row outside their own scope) and, for an update, also the row as it will be
     * written (the previous record overlaid with the incoming data), so a caller can't hand a row
     * to someone else either (SEC-16); for a create the incoming data (so a caller can't create a
     * row claiming ownership outside their own scope).
     */
    default boolean isRowWritable(ConceptGatewayRequestContext request) {
        return true;
    }

    /**
     * SEC-16 (parent-scope half): the same decision as {@link #isRowWritable(ConceptGatewayRequestContext)},
     * for a caller that can also read other concepts' rows, so an {@code access.write} rule may consult
     * the PARENT of the row being written with {@code parentField('<referenceField>', '<targetField>')}.
     * The default ignores the lookup, which is right for any policy whose rules never name a parent.
     */
    default boolean isRowWritable(ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        return isRowWritable(request);
    }

    /**
     * REG-364: may the caller delete the row {@code request} names? Judged on the STORED row only (the incoming
     * data is irrelevant on a delete). A declared {@code access.delete} decides alone; without one the decision
     * is {@link #isRowWritable(ConceptGatewayRequestContext, ParentRecordLookup)}, exactly as before. The default
     * keeps every other policy implementation on that fallback.
     */
    default boolean isRowDeletable(ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        return isRowWritable(request, parents);
    }

    /**
     * A restore brings a soft-deleted row back exactly as it was, so the world may have moved on: judge whether it is
     * still allowed -- its unique values not taken by another live row, the rows it references still live, its concept
     * invariants still true. {@code request} is the SAVE-shaped request carrying the STORED row. A denial's
     * {@code details} may name the field(s) under {@code "field"}. The default allows: a policy with no model has
     * nothing to judge.
     */
    default ConceptSemanticDecision validateRestore(ConceptGatewayRequestContext request, RestoreLookup lookup) {
        return ConceptSemanticDecision.allow(request.data());
    }

    /**
     * REG-397: the fields of one of the concept's unique values (a {@code unique} field or a unique index) that another
     * live row already holds, or an empty list when all are free. {@code request.id()} names the row being written, which
     * does not collide with itself. The default finds none: a policy with no model declares nothing unique.
     */
    default List<String> takenUniqueFields(ConceptGatewayRequestContext request, UniqueLookup lookup) {
        return List.of();
    }

    /**
     * REG-397: the invariant refs a written row of the concept is held to ({@link ConceptRowRules#invariantRefs}).
     * The default finds none: a policy with no model declares no invariant.
     */
    default List<String> invariantRefs(String conceptName) {
        return List.of();
    }

    /**
     * Whether two writes of this concept must not be checked side by side: a rule of it reads other rows
     * ({@code conflicts()}), so two writes that each pass alone may break it together.
     */
    default boolean writesAreSerial(String conceptName) {
        return false;
    }

    /** Makes this tenant's other writers of the concept wait until the ambient transaction ends; false if it cannot. */
    default boolean holdWritesUntilCommit(String conceptName, String tenantId) {
        return false;
    }

    /**
     * Whether the {@code version} in this concept's stored rows is the platform's, moved on every write over the row.
     * False where nothing says so: a {@code version} nobody declared may then be a value of the writer's own.
     */
    default boolean keepsRecordVersion(String conceptName) {
        return false;
    }

    /** The fields the platform computes and keeps itself (rollup targets): a writer's value for one is not the value. */
    default java.util.Set<String> platformKeptFields(String conceptName) {
        return java.util.Set.of();
    }

    /**
     * A stored row with a write merged in, completed before its rules run: blank fields take their fixed default (a
     * blank that the write leaves as it is stays), a blank status the initial state, and derived values are computed
     * again. Takes no counter: a {@code nextNumber()} default belongs to a create.
     */
    default java.util.Map<String, Object> completeStoredRow(
            String conceptName, java.util.Map<String, Object> stored, java.util.Map<String, Object> written) {
        java.util.Map<String, Object> merged = new java.util.LinkedHashMap<>(stored);
        merged.putAll(written);
        return merged;
    }

    /** The tenant-scoped read {@link #takenUniqueFields} needs. */
    @FunctionalInterface
    interface UniqueLookup {
        /** True when a live row other than {@code excludeId} has all of these values. */
        boolean liveValuesExist(String conceptName, List<String> fields, List<Object> values, String excludeId);
    }

    /** The tenant-scoped reads of LIVE rows that {@link #validateRestore} needs. */
    interface RestoreLookup {
        boolean liveRowExists(String conceptName, String id);

        /** True when a live row other than {@code excludeId} has all of these values. */
        boolean liveValuesExist(String conceptName, List<String> fields, List<Object> values, String excludeId);

        /** A live row of the tenant, for a {@code parentField} in an invariant; empty = the rule refuses. */
        default Optional<ConceptRecord> liveRow(String conceptName, String id) {
            return Optional.empty();
        }
    }

    /**
     * Reads one row of another concept for a rule's {@code parentField(...)}: tenant-scoped,
     * no row scope of its own (the rule only learns whether it holds, never the parent's data).
     */
    @FunctionalInterface
    interface ParentRecordLookup {
        /** A lookup that finds nothing, so every {@code parentField(...)} fails closed. */
        ParentRecordLookup NONE = (tenantId, conceptName, id) -> Optional.empty();

        Optional<ConceptRecord> find(String tenantId, String conceptName, String id);

        /** The live rows whose {@code field} holds {@code value}: what a reference by business key ({@code via}) names. */
        default List<ConceptRecord> findByValue(String tenantId, String conceptName, String field, String value) {
            return List.of();
        }

        /** Who a value COPIED into a row is read as: the writer, unless whoever runs the policy knows better. */
        default com.npdev.kernel.ExecutionContext copyReader(com.npdev.kernel.ExecutionContext writer) {
            return writer;
        }

        /** Whether the roles of {@code reader} may read {@code conceptName} at all, as its read route decides. */
        default boolean rolePermitsRead(String conceptName, com.npdev.kernel.ExecutionContext reader) {
            return true;
        }

        /** The rows about to be judged, so what their rules reference can be read in one go. */
        default void prefetch(String tenantId, String conceptName, java.util.Collection<ConceptRecord> rows) {
        }
    }

    /**
     * B34: the reference fields this concept's row rules read through {@code parentField}, each with the concept it
     * points at.
     */
    default java.util.Map<String, String> rowRuleReferences(String conceptName) {
        return java.util.Map.of();
    }

    /**
     * REG-42 (LNCH13-F3, REG-16-resid Round 2 follow-up): does this concept declare an
     * {@code access.read} row-level rule at all? {@link DefaultConceptGateway#query} uses this to
     * decide whether {@code total}/{@code hasMore} need recomputing against the row-scoped result
     * set (an extra query cost) instead of trusting the store's pre-row-scope count -- a caller
     * whose {@code access.read} excludes most of a tenant's rows must not learn the tenant's full
     * row count via pagination metadata. {@code false} (the default) means no extra cost for a
     * concept that declares no read scope at all.
     */
    default boolean hasRowReadScope(String conceptName) {
        return false;
    }

    /**
     * Lower-cased names of the fields {@link #filterVisibleFields} omits for EVERY caller. A caller's query
     * ({@link ConceptQuery.CallerSearch}) never searches, filters or sorts on one.
     */
    default java.util.Set<String> neverReadableFields(String conceptName) {
        return java.util.Set.of();
    }

    /**
     * Lower-cased names of the fields {@link #filterVisibleFields} omits or keeps depending on the record and the
     * caller. A caller's query matching on one is judged row by row.
     */
    default java.util.Set<String> recordDependentReadFields(String conceptName) {
        return java.util.Set.of();
    }

    /**
     * The sentence for a change or delete refused only because the stored record is closed (its lifecycle state is
     * {@code terminal}); empty when that is not why.
     */
    default java.util.Optional<String> closedRecordRefusal(
            ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        return java.util.Optional.empty();
    }

    /**
     * Lower-cased names of the fields this caller is not shown on every record: a {@code sensitive} one, and one whose
     * {@code access.read} does not admit them whatever the record holds. An answer built from many records (a total, a
     * group, a filter, a sort) must not work on them.
     */
    default java.util.Set<String> fieldsNotShownOnEveryRecord(
            String conceptName, com.npdev.kernel.ExecutionContext context) {
        return java.util.Set.of();
    }

    /** The sentence a person reads when a total or group asks about one of those fields. */
    default String hiddenFieldRefusal(String conceptName, String field, String locale) {
        return field + " is not shown to you on every record, so it cannot be used to total or group records.";
    }

    /** The {@code file} fields of each concept that has one. */
    default java.util.Map<String, java.util.List<String>> fileFields() {
        return java.util.Map.of();
    }

    /** The sentence for a write that puts into a file field what the caller may not. */
    default String fileRefusal(String conceptName, String field, String locale) {
        return field + " does not take this file.";
    }

    /** The concept's raw {@code access.read} text, when it declares one -- what
     *  {@link DefaultConceptGateway#aggregate} pushes down via {@code AccessReadPredicate}. */
    default Optional<String> rowReadRule(String conceptName) {
        return Optional.empty();
    }

    /**
     * A field's {@code defaultExpression}, evaluated the way the gateway itself does --
     * {@code nextNumber('seq')} allocates from the app's sequences. The generated CRUD path calls
     * this too (2026-10-07: REST-created mosaics got code=null while seeded ones got PTM-2026-0001).
     * {@code null} = no value (the default policy knows no sequences).
     */
    default Object evaluateFieldDefault(String expression, java.util.Map<String, Object> data, String tenantId) {
        return null;
    }

    /**
     * B33: a {@code defaultExpression} of {@code conceptName} that names {@code parentField}. A value is copied only
     * from a referenced record {@code context} may read; otherwise there is no value. {@code null} = no value (the
     * default policy has no model to resolve the reference with).
     */
    default Object evaluateParentDefault(
            String conceptName,
            String expression,
            java.util.Map<String, Object> data,
            String tenantId,
            com.npdev.kernel.ExecutionContext context,
            ParentRecordLookup parents) {
        return null;
    }

    /**
     * S4 (roadmap B27, ADR-0011 D1): resolves a declared {@code reference} field's join TARGET
     * concept name -- empty when {@code conceptName} is unknown or {@code fieldName} isn't a
     * reference field. Lets {@link DefaultConceptGateway#aggregate} widen its {@link
     * #hasRowReadScope} hard stop to a {@code groupBy} join's WHOLE path (C3): a group total
     * computed by joining through a field is exactly as much of an access.read leak as one computed
     * directly on a restricted concept. The default (empty) preserves today's behavior for a policy
     * with no model to resolve against (the NOOP policy) -- it simply finds nothing to widen the
     * check to, same as before this method existed.
     */
    default Optional<String> resolveReferenceTarget(String conceptName, String fieldName) {
        return Optional.empty();
    }

    /**
     * The row a CREATE's {@code access.write} rules are asked about: the data as sent, with the concept's own defaults
     * put where a field was left blank, so an owner field that defaults to {@code $user.id} is the caller on every
     * write path. A value that was sent is never replaced, and nothing is allocated or written here. The default
     * returns the data as sent.
     */
    default java.util.Map<String, Object> rowForCreateRules(
            ConceptGatewayRequestContext request, ParentRecordLookup parents) {
        return request.data();
    }

    /**
     * {@link #deniedWriteFields(ConceptGatewayRequestContext)} for a create whose rules read {@code createRow}
     * ({@link #rowForCreateRules}). The fields judged are still only those the request sent.
     */
    default List<String> deniedWriteFields(
            ConceptGatewayRequestContext request, java.util.Map<String, Object> createRow) {
        return deniedWriteFields(request);
    }

    /**
     * R5.5: field-level (not row-level) write authorization -- the names of this request's
     * CHANGED fields (relative to the previous record for an update/delete, or every non-blank
     * field for a create -- the same "previous record if present, else incoming data" subject
     * {@link #isRowWritable} already uses) that are denied by a declared {@code field.access.write}
     * rule. A field the caller did not submit, or submitted with the SAME value it already had, is
     * never included -- only a genuinely attempted change can be denied, so a client that resends
     * an unchanged read-only field (the common shape of a PUT that round-trips the whole record)
     * is never rejected for a field it never actually tried to change. Empty means every changed
     * field passes (or no field on this concept declares a field-level write rule at all) -- the
     * default here preserves today's behavior for the NOOP policy and any policy that predates
     * field-level access.
     */
    default List<String> deniedWriteFields(ConceptGatewayRequestContext request) {
        return List.of();
    }

    /**
     * The same data with every key that is another spelling of a declared field ({@code SALARY}, {@code owner_id})
     * renamed to that field, because the record store accepts those spellings and the row and field rules look only at
     * the declared name. When two spellings of one field carry different values, one that only repeats what {@code stored}
     * holds under that same key gives way (a caller that read the row, put its change on top and saves the whole map);
     * two new values are refused with {@code FIELD_NAMED_TWICE}. The default changes nothing.
     *
     * @param stored the row's data as the store holds it; empty when there is none or the write is not a merged map
     */
    default java.util.Map<String, Object> withDeclaredFieldNames(
            String conceptName, java.util.Map<String, Object> data, java.util.Map<String, Object> stored) {
        return data;
    }

    /** {@link #withDeclaredFieldNames(String, java.util.Map, java.util.Map)} for data that was not merged with a stored row. */
    default java.util.Map<String, Object> withDeclaredFieldNames(String conceptName, java.util.Map<String, Object> data) {
        return withDeclaredFieldNames(conceptName, data, java.util.Map.of());
    }

    static ConceptGatewaySemanticPolicy noop() {
        return NOOP;
    }
}
