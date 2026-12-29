package com.npdev.kernel.concepts;

import com.npdev.kernel.ExecutionContext;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface ConceptGateway {
    Optional<ConceptRecord> read(ConceptReadRequest request, ExecutionContext context);

    List<ConceptRecord> list(ConceptListRequest request, ExecutionContext context);

    /**
     * Label-only counterpart of {@link #read}, for {@code GET /api/concepts/_labels}: the SAME tenant isolation, soft-delete
     * exclusion and field visibility ({@code hidden}, {@code sensitive}, field-level {@code access.read}) -- but the concept's
     * OWN row-level {@code access.read} is not evaluated. The authorization for the label comes from the SOURCE record the
     * caller can read and which points at this one (proven by the caller of this method), not from the target's read rule: in
     * the packs that rule is where a role is kept out of the target, which is exactly what a label must not need. The default
     * is the strict {@link #read}, so a gateway that cannot narrow a read never widens it by accident.
     */
    default Optional<ConceptRecord> readForLabel(ConceptReadRequest request, ExecutionContext context) {
        return read(request, context);
    }

    /**
     * LNCH-5: tenant- and permission-enforced paged query (filter/sort/page) returning a
     * {@link ConceptPage}. The default evaluates the query in memory over {@link #list} results, so
     * any gateway gets correct behaviour for free; {@code DefaultConceptGateway} overrides it to push
     * the window down to the {@code ConceptStore} (and thus to SQL) instead of materializing every
     * row. Same isolation and field-visibility guarantees as {@code list}.
     */
    default ConceptPage query(ConceptQueryRequest request, ExecutionContext context) {
        List<ConceptRecord> all = list(
                new ConceptListRequest(request.conceptName(), request.tenantId(), null, null), context);
        return ConceptQueryEngine.apply(all, request.query());
    }

    /**
     * RUN-1 (R8a): capped counterpart of {@link #list} -- applies the SAME tenant/permission/
     * row-level enforcement as {@link #list}, but never returns more than {@code maxRows} records
     * and reports (via {@link ConceptListSlice#truncated()}) whether more existed. The default
     * evaluates {@link #list} in memory and trims -- exactly mirroring {@link #query}'s own default
     * immediately above -- so any gateway gets correct (if not maximally efficient) behaviour for
     * free; {@code DefaultConceptGateway} overrides it to push the cap down to
     * {@link com.npdev.kernel.ports.ConceptStore#findAllCapped} instead of materializing the whole
     * table first.
     */
    default ConceptListSlice<ConceptRecord> listCapped(ConceptListRequest request, ExecutionContext context, int maxRows) {
        List<ConceptRecord> all = list(request, context);
        if (all.size() <= maxRows) {
            return new ConceptListSlice<>(all, false);
        }
        return new ConceptListSlice<>(all.subList(0, maxRows), true);
    }

    /**
     * Move 10 B1 (LC-B1): tenant- and permission-enforced grouped/aggregated query. The default
     * evaluates it in memory over {@link #list} results -- since {@code list} already applies
     * whatever row-level scoping the implementing gateway enforces BEFORE this aggregates over the
     * result, this default is safe even for a concept declaring {@code access.read}.
     * {@code DefaultConceptGateway} overrides this to push the aggregation down to the
     * {@code ConceptStore} (and thus to SQL) for performance -- see ITS OWN javadoc for why that
     * override must refuse an {@code access.read} concept instead of aggregating unscoped rows.
     */
    default ConceptAggregateResult aggregate(ConceptAggregateRequest request, ExecutionContext context) {
        List<ConceptRecord> all = list(
                new ConceptListRequest(request.conceptName(), request.tenantId(), null, null), context);
        return ConceptAggregateEngine.apply(all, request.query());
    }

    ConceptRecord save(ConceptWriteRequest request, ExecutionContext context);

    /**
     * REG-267: runs {@code work} (typically several {@link #save}/delete calls) as one all-or-nothing
     * unit: if it throws, every write this gateway made from the calling thread inside it is undone
     * where the backing store can undo it. The default is a passthrough (no atomicity promise);
     * {@code DefaultConceptGateway} overrides it. Callers that own a real database transaction
     * (the aggregate runtime with a transaction manager) do not need it.
     */
    default <T> T runAtomically(java.util.function.Supplier<T> work) {
        return work.get();
    }

    /**
     * REG-400: runs a check-and-write of {@code conceptName} made outside {@link #save} (a flow's concept step) one at a
     * time when the concept has a {@code conflicts()} rule, so two of them cannot both take the same person or room.
     */
    default <T> T runSerialized(String conceptName, String tenantId, java.util.function.Supplier<T> work) {
        return work.get();
    }

    /**
     * REG-16-resid Round 3 (R3-F2): answer "may this actor write this record?" WITHOUT writing it.
     *
     * <p>Runs exactly the two gates {@link #save} runs — {@code concept.write} permission and the
     * row-level {@code access.write} scope — against the record's CURRENT state, then stops. Throws
     * {@code ConceptGatewayAccessDeniedException} on denial, the same exception {@code save} throws,
     * so callers need no new error handling.</p>
     *
     * <p><b>Why this had to exist.</b> A generated app's many-to-many bond endpoints mutate a junction
     * table, not the concept row, so there is nothing meaningful to {@code save} — yet they must still
     * be gated by the source record's write authorization. Before this, the only way to ask the
     * question was to perform a write, so the endpoints asked nothing at all and shipped with zero
     * authorization. A check that can only be performed by causing the side effect is a check people
     * will skip.</p>
     *
     * <p>The default implementation is deliberately <b>fail-closed</b>: a gateway that has not
     * implemented the check denies rather than silently allowing. That is the opposite of the usual
     * default-method convention, and it is the right way round here — the failure mode of the
     * permissive default is exactly the bug this method was added to fix.</p>
     */
    default void authorizeWrite(ConceptReadRequest request, ExecutionContext context) {
        throw new ConceptGatewayAccessDeniedException(
                "AUTHORIZATION_UNAVAILABLE",
                "This ConceptGateway cannot authorize a write without performing it; denying "
                        + request.conceptName() + " rather than proceeding unchecked.");
    }

    /**
     * REG-120: the CREATE-time counterpart of {@link #authorizeWrite} -- answers "may this actor
     * create this row?" WITHOUT persisting it. Runs the same gates {@link #save} runs for a create
     * (the {@code concept.write} permission, the row-level {@code access.write} scope evaluated
     * against the SUPPLIED payload rather than a previous record, since none exists yet, and the
     * coarse invariant/lifecycle BEFORE_COMMIT rule profiles) and then stops.
     *
     * <p><b>Why this had to exist.</b> A concept whose create is delegated to a declared Flow still
     * needs LNCH-13/REG-16-resid R2's enforcement to run and be able to deny BEFORE the Flow's own
     * side effects run -- but the Flow's own {@code createConcept} step is that row's one
     * authoritative writer. Before this method existed, the only way to run that enforcement was
     * {@link #save}, which ALSO persists -- so a Flow-backed create was persisted once by this call
     * and again by the Flow's own (separate transaction/connection) write, the two racing for the
     * same row (REG-120: reproduced live as an H2 "Concurrent update" error on every such create).
     *
     * <p>The default implementation is deliberately <b>fail-closed</b>, matching
     * {@link #authorizeWrite}'s own convention: a gateway that has not implemented the check denies
     * rather than silently allowing.
     */
    default void authorizeCreate(ConceptWriteRequest request, ExecutionContext context) {
        throw new ConceptGatewayAccessDeniedException(
                "AUTHORIZATION_UNAVAILABLE",
                "This ConceptGateway cannot authorize a create without performing it; denying "
                        + request.conceptName() + " rather than proceeding unchecked.");
    }

    /**
     * REG-338 / REG-330: the {@code access.write} scope checks a flow's {@code createConcept} /
     * {@code updateConcept} step runs as the flow's actor: the ROW rule, then the FIELD rules. A
     * flow's step reaches persistence through the capability adapter, never through {@link #save}, so
     * without this the concept's write rules (e.g. leave's {@code employeeId == $user.id}, or a field
     * only a dispatcher may write) guarded REST and were not consulted for a flow, leaving
     * {@code flow.execute} as the only gate.
     *
     * <p>Deliberately narrower than {@link #authorizeCreate}: no {@code concept.write} permission
     * (a flow may legitimately write rows its caller has no REST write permission on -- that is what
     * the flow's own {@code flow.execute} role gate is for) and no semantic checks (defaults,
     * lifecycle, rule profiles). The row rule runs against the supplied payload for a create, and
     * against the stored row plus the row as it will be written for an update (and for a create whose
     * payload names an existing row, because the store writes over it); the field rules look
     * only at fields whose value the step changes -- exactly the evaluation {@link #save} makes. An
     * update of an id with no stored row checks nothing here; the step's own update path reports it
     * missing. A write that must touch what its caller may not goes through a {@code runAs: "system"}
     * procedure.
     *
     * <p>Fail-closed by default, matching {@link #authorizeWrite}.
     *
     * @param id the row id when the caller knows it; {@code null} to take it from {@code data}, as the save does
     */
    default void authorizeFlowWrite(
            String conceptName,
            String id,
            java.util.Map<String, Object> data,
            boolean update,
            ExecutionContext context
    ) {
        throw new ConceptGatewayAccessDeniedException(
                "AUTHORIZATION_UNAVAILABLE",
                "This ConceptGateway cannot authorize a flow write; denying "
                        + conceptName + " rather than proceeding unchecked.");
    }

    /**
     * {@link #authorizeFlowWrite} for a {@code createConcept} step with {@code ifExists: "skip"}. Its save can only add a
     * row ({@code PersistenceCapabilityContract.WRITE_MODE_INSERT}), so the payload is judged alone: an id somebody else's
     * row has is a skip, not a refusal. By default it is judged as any other create, which refuses more, never less.
     */
    default void authorizeFlowInsert(String conceptName, java.util.Map<String, Object> data, ExecutionContext context) {
        authorizeFlowWrite(conceptName, null, data, false, context);
    }

    /**
     * REG-397: the row a flow's createConcept / updateConcept step with {@code input} is about to write. The step reaches
     * persistence through the capability adapter, never through {@link #save}, so without this the concept's invariants
     * guarded REST and were not consulted for a flow. Nothing is persisted and nothing is authorized here:
     * {@link #authorizeFlowWrite} runs first.
     *
     * @param tenantId   the tenant the flow writes in
     * @param actor      the flow's acting user, for a {@code $user} default; {@code null} when there is none
     * @param guardActor who an update's status-change guard is asked of, with their roles: the context a {@code set}
     *                   step runs under
     * @return empty when this gateway cannot say (the kernel then checks the required fields alone). A gateway that
     *         wraps another one must delegate this, or the wrapped gateway's answer is lost.
     */
    default Optional<FlowWritePreview> previewFlowWrite(
            String conceptName,
            java.util.Map<String, Object> data,
            boolean update,
            String tenantId,
            ExecutionContext actor,
            ExecutionContext guardActor
    ) {
        return Optional.empty();
    }

    void delete(ConceptReadRequest request, ExecutionContext context);

    /**
     * The Trash read behind {@link #restore}: the tenant's SOFT-DELETED rows of one concept, newest deletion first. A
     * deleted row is both something to read and something the caller could bring back, so it takes BOTH the
     * {@code concept.list} and {@code concept.delete} permissions, and per row the read rule ({@code access.read}) and
     * the delete rule ({@code access.delete}, else {@code access.write}) on the stored row; fields are masked exactly as
     * {@link #listCapped} masks them.
     *
     * <p>Fail-closed by default: a gateway that cannot judge the rows does not list them.
     */
    default ConceptListSlice<ConceptRecord> listDeleted(ConceptListRequest request, ExecutionContext context, int maxRows) {
        throw new ConceptGatewayAccessDeniedException(
                "AUTHORIZATION_UNAVAILABLE",
                "This ConceptGateway cannot authorize listing deleted rows; denying " + request.conceptName() + ".");
    }

    /**
     * REG-365: the restore half of a soft delete, judged like the delete it undoes -- the {@code concept.delete}
     * permission, then the row rule ({@code access.delete} when declared, else {@code access.write}) on the STORED,
     * deleted row -- before the store clears the deletion. Refused with {@link ConceptGatewayAccessDeniedException}
     * ({@code ROW_SCOPE_DENIED}) exactly as the delete is; {@code false} when there is nothing to restore (the row is
     * live, missing, in another tenant, or its concept is not soft-delete); {@code true} when the row is live again.
     *
     * <p>Fail-closed by default, matching {@link #authorizeWrite}: a gateway that cannot judge a restore denies it
     * rather than letting the coarse permission alone bring a row back.
     */
    default boolean restore(ConceptReadRequest request, ExecutionContext context) {
        throw new ConceptGatewayAccessDeniedException(
                "AUTHORIZATION_UNAVAILABLE",
                "This ConceptGateway cannot authorize a restore; denying "
                        + request.conceptName() + " rather than proceeding unchecked.");
    }

    /**
     * REG-366: a HINT for a screen, never a decision -- would {@link #delete} of this row, by this caller, be admitted
     * right now? Runs no write, raises nothing and audits nothing: the caller learns only "yes" or "no". A row the caller
     * cannot READ (missing, other tenant, outside {@code access.read}) answers {@code false} exactly like a missing id, so
     * the answer discloses nothing a read would not. The real delete still enforces everything; a screen that gets this
     * wrong only shows or hides a button.
     *
     * <p>The default is {@code true} ("unknown -- let the person try; the delete decides"): the opposite polarity to the
     * fail-closed {@link #authorizeWrite}, because nothing here authorizes anything.
     */
    default boolean canDelete(ConceptReadRequest request, ExecutionContext context) {
        return true;
    }

    /**
     * The update twin of {@link #canDelete}, with the same contract: would a {@link #save} that changes this existing row,
     * by this caller, pass the write permission and the concept's row rule ({@code access.write}) on the row as stored? A
     * hint only -- field rules, the lifecycle and invariants are judged on the values actually sent.
     */
    default boolean canUpdate(ConceptReadRequest request, ExecutionContext context) {
        return true;
    }

    /**
     * Whether {@code context} may read this record, asked without it being a read: nothing is returned or audited. For a
     * live change notice, which must not name a row its subscriber cannot read. The default reads.
     */
    default boolean canRead(ConceptReadRequest request, ExecutionContext context) {
        return read(request, context).isPresent();
    }

    /** What {@link #rowRights} answers for one row. */
    record RowRights(boolean update, boolean delete) {
    }

    /**
     * {@link #canUpdate} and {@link #canDelete} for a screenful of rows at once, keyed by id. A row the gateway cannot
     * judge is absent from the answer: the screen keeps its buttons and the write decides. The default asks row by row;
     * {@code DefaultConceptGateway} reads the rows together.
     */
    default Map<String, RowRights> rowRights(
            String conceptName, List<String> ids, String tenantId, ExecutionContext context) {
        Map<String, RowRights> answers = new LinkedHashMap<>();
        for (String id : ids) {
            ConceptReadRequest row = new ConceptReadRequest(conceptName, id, tenantId);
            try {
                answers.put(id, new RowRights(canUpdate(row, context), canDelete(row, context)));
            } catch (RuntimeException cannotJudge) {
                // no answer for this id
            }
        }
        return answers;
    }

    default List<ConceptGatewayTraceRecord> explain() {
        return List.of();
    }
}
