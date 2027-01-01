package com.npdev.kernel.concepts;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.FlowStepDefinition;
import com.npdev.kernel.audit.AuditRecord;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.ports.InvariantEngine;
import com.npdev.kernel.ports.PermissionEvaluator;
import com.npdev.kernel.ports.PersistenceCapabilityContract;
import com.npdev.kernel.ports.TenantIsolationPolicy;
import com.npdev.kernel.ports.TransactionRunner;
import com.npdev.kernel.security.PermissionDecision;
import com.npdev.kernel.security.PermissionRequirement;
import com.npdev.kernel.security.PermissionSubject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

public final class DefaultConceptGateway implements ConceptGateway {
    private static final String RESOURCE_TYPE = "CONCEPT";

    private final ConceptStore store;
    private final PermissionEvaluator permissionEvaluator;
    private final TenantIsolationPolicy tenantIsolationPolicy;
    private final AuditLogStore auditLogStore;
    private final ConceptGatewaySemanticPolicy semanticPolicy;
    private final ConceptGatewayTraceSink traceSink;
    private final TransactionRunner transactionRunner;
    /** Judges the concept's invariants in {@link #save}; null when the host wired none. */
    private final InvariantEngine invariantEngine;
    /** The role permission to read a concept, asked before a {@code parentField} default copies from it. */
    private final PermissionEvaluator roleReadPermission;
    /** {@link #serializeOverlapChecks}, for a store no database serializes; one per tenant and concept. */
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.Lock> overlapLocks =
            new java.util.concurrent.ConcurrentHashMap<>();

    public DefaultConceptGateway(ConceptStore store) {
        this(store, PermissionEvaluator.allowAll(), TenantIsolationPolicy.STRICT_EQUALS, AuditLogStore.noop());
    }

    /**
     * Move 6 §7.5 (docs/MOVE6_TYPED_SURFACE_PLAN.md): builds a gateway wired with the REAL
     * governed semantic policy compiled from {@code model} -- the SAME policy every generated app
     * actually runs (see {@link ConfiguredConceptGatewaySemanticPolicy#fromCompiledModel}).
     * <b>Prefer this over {@link #DefaultConceptGateway(ConceptStore)}</b> (which defaults to a
     * noop policy -- no field-required/enum/lifecycle enforcement at all) whenever a test
     * exercises save/patch/delete against a real compiled model: REG-83 shipped broken for nine
     * commits because every existing unit test used a noop-policy gateway, so a real bug in the
     * write path (an auto-generated id never folded back into the write's own data map) had
     * nothing to trip over. "Fix the default test gateway once, rather than remembering per
     * feature."
     */
    public static DefaultConceptGateway governedBy(ConceptStore store, CompiledModel model) {
        return governedBy(store, model, TransactionRunner.none());
    }

    /**
     * B18 (Move 9 A2): same as {@link #governedBy(ConceptStore, CompiledModel)}, with an explicit
     * {@link TransactionRunner} -- for a test proving the row-authz race is closed when a real
     * transaction manager is wired (mirroring {@code AggregateRuntimeCommitTransactionalTest}'s
     * paired RED/GREEN precedent: {@link TransactionRunner#none()} documents today's degraded,
     * non-atomic path; a real one closes it).
     */
    public static DefaultConceptGateway governedBy(ConceptStore store, CompiledModel model, TransactionRunner transactionRunner) {
        return new DefaultConceptGateway(
                store,
                PermissionEvaluator.allowAll(),
                TenantIsolationPolicy.STRICT_EQUALS,
                AuditLogStore.noop(),
                ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(model),
                ConceptGatewayTraceSink.noop(),
                transactionRunner
        );
    }

    public DefaultConceptGateway(
            ConceptStore store,
            PermissionEvaluator permissionEvaluator,
            TenantIsolationPolicy tenantIsolationPolicy,
            AuditLogStore auditLogStore
    ) {
        this(
                store,
                permissionEvaluator,
                tenantIsolationPolicy,
                auditLogStore,
                ConceptGatewaySemanticPolicy.noop(),
                ConceptGatewayTraceSink.noop()
        );
    }

    public DefaultConceptGateway(
            ConceptStore store,
            PermissionEvaluator permissionEvaluator,
            TenantIsolationPolicy tenantIsolationPolicy,
            AuditLogStore auditLogStore,
            ConceptGatewaySemanticPolicy semanticPolicy,
            ConceptGatewayTraceSink traceSink
    ) {
        this(store, permissionEvaluator, tenantIsolationPolicy, auditLogStore, semanticPolicy, traceSink,
                TransactionRunner.none());
    }

    /**
     * B18 (Move 9 A2, {@code docs/ACCEPTED_BOUNDARIES.md}) / REG-210: {@code transactionRunner}
     * wraps {@link #save}/{@link #delete}'s check-then-act critical section (read-for-update through
     * persist) in one transaction when a real one is supplied, closing the race window between
     * evaluating {@code isRowWritable} and persisting a write based on it. {@link TransactionRunner#none()}
     * (what every OTHER constructor above still defaults to) is the degraded mode: no transaction
     * manager, so no lock to hold -- both write paths then compare-and-swap against the row version
     * the read-for-update just returned, turning a lost race into a loud
     * {@link ConceptStoreOptimisticLockException} instead of a silent overwrite.
     */
    public DefaultConceptGateway(
            ConceptStore store,
            PermissionEvaluator permissionEvaluator,
            TenantIsolationPolicy tenantIsolationPolicy,
            AuditLogStore auditLogStore,
            ConceptGatewaySemanticPolicy semanticPolicy,
            ConceptGatewayTraceSink traceSink,
            TransactionRunner transactionRunner
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.permissionEvaluator = Objects.requireNonNull(permissionEvaluator, "permissionEvaluator");
        this.tenantIsolationPolicy = Objects.requireNonNull(tenantIsolationPolicy, "tenantIsolationPolicy");
        this.auditLogStore = Objects.requireNonNull(auditLogStore, "auditLogStore");
        this.semanticPolicy = Objects.requireNonNull(semanticPolicy, "semanticPolicy");
        this.traceSink = Objects.requireNonNull(traceSink, "traceSink");
        this.transactionRunner = Objects.requireNonNull(transactionRunner, "transactionRunner");
        this.invariantEngine = null;
        this.roleReadPermission = PermissionEvaluator.allowAll();
    }

    private DefaultConceptGateway(
            DefaultConceptGateway from, InvariantEngine invariantEngine, PermissionEvaluator roleReadPermission) {
        this.roleReadPermission = roleReadPermission;
        this.store = from.store;
        this.permissionEvaluator = from.permissionEvaluator;
        this.tenantIsolationPolicy = from.tenantIsolationPolicy;
        this.auditLogStore = from.auditLogStore;
        this.semanticPolicy = from.semanticPolicy;
        this.traceSink = from.traceSink;
        this.transactionRunner = from.transactionRunner;
        this.invariantEngine = invariantEngine;
    }

    /**
     * REG-397: this gateway, also refusing in {@link #save} what the concept's invariants refuse -- {@code conflicts()},
     * {@code scope.exists()}, {@code unique(..)} and the rest of what REST evaluates. The engine's lookups must read
     * this gateway's store.
     */
    public DefaultConceptGateway withInvariantEngine(InvariantEngine engine) {
        return new DefaultConceptGateway(this, Objects.requireNonNull(engine, "engine"), roleReadPermission);
    }

    /**
     * B33: this gateway, copying a value of a referenced record into a row (a {@code parentField} default) only for a
     * caller whose roles may read that concept, asked as {@code read:<concept>} the way the generated routes ask it.
     */
    public DefaultConceptGateway withRoleReadPermission(PermissionEvaluator roles) {
        return new DefaultConceptGateway(this, invariantEngine, Objects.requireNonNull(roles, "roles"));
    }

    @Override
    public Optional<ConceptRecord> read(ConceptReadRequest request, ExecutionContext context) {
        return readRecord(request, context, true);
    }

    /** Label-only read: tenant, soft delete and field visibility apply; the concept's own row-level access.read does not. */
    @Override
    public Optional<ConceptRecord> readForLabel(ConceptReadRequest request, ExecutionContext context) {
        return readRecord(request, context, false);
    }

    private Optional<ConceptRecord> readRecord(ConceptReadRequest request, ExecutionContext context, boolean applyRowReadRule) {
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = enforceTenant(request.tenantId(), effectiveContext, "CONCEPT_READ", request.conceptName(), request.id());
        enforcePermission(effectiveContext, "concept.read", request.conceptName(), "CONCEPT_READ", request.id());

        ConceptGatewayRequestContext requestContext = requestContext(
                ConceptGatewayOperation.READ,
                request.conceptName(),
                request.id(),
                tenantId,
                Map.of(),
                effectiveContext,
                Optional.empty()
        );
        ConceptSemanticDecision decision = evaluateRuleProfiles(
                requestContext,
                ruleProfilesForRead(effectiveContext)
        );

        // LNCH-13: row-level read scoping checked BEFORE field-visibility filtering (a hidden
        // field the access rule references, e.g. ownerId, must still be visible to the rule
        // itself) -- a denied row is treated identically to "not found" (see isRowReadable's
        // javadoc: never confirms a row exists outside the caller's scope).
        Optional<ConceptRecord> record = store.findById(tenantId, request.conceptName(), request.id())
                .filter(item -> !applyRowReadRule || semanticPolicy.isRowReadable(item, requestContext, parentReads()))
                .map(item -> semanticPolicy.filterVisibleFields(item, requestContext));
        audit(effectiveContext, applyRowReadRule ? "CONCEPT_READ" : "CONCEPT_READ_LABEL", request.conceptName(), request.id(),
                record.isPresent() ? "SUCCESS" : "NOT_FOUND", record.isPresent() ? "allowed" : "not_found", tenantId);
        trace(requestContext, record.isPresent() ? "SUCCESS" : "NOT_FOUND",
                record.isPresent() ? "allowed" : "not_found", decision);
        return record;
    }

    @Override
    public List<ConceptRecord> list(ConceptListRequest request, ExecutionContext context) {
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = enforceTenant(request.tenantId(), effectiveContext, "CONCEPT_LIST", request.conceptName(), "*");
        enforcePermission(effectiveContext, "concept.list", request.conceptName(), "CONCEPT_LIST", "*");

        ConceptGatewayRequestContext requestContext = requestContext(
                ConceptGatewayOperation.LIST,
                request.conceptName(),
                "*",
                tenantId,
                Map.of(),
                effectiveContext,
                Optional.empty()
        );
        ConceptSemanticDecision decision = evaluateRuleProfiles(
                requestContext,
                ruleProfilesForRead(effectiveContext)
        );

        ConceptGatewaySemanticPolicy.ParentRecordLookup parents = parentReads();
        List<ConceptRecord> all = store.findAll(tenantId, request.conceptName());
        parents.prefetch(tenantId, request.conceptName(), all);
        List<ConceptRecord> records = all.stream()
                .filter(item -> semanticPolicy.isRowReadable(item, requestContext, parents))
                .map(item -> semanticPolicy.filterVisibleFields(item, requestContext))
                .filter(item -> matchesExact(item, request.filterField(), request.filterValue()))
                .toList();
        audit(effectiveContext, "CONCEPT_LIST", request.conceptName(), "*", "SUCCESS", "allowed", tenantId);
        trace(requestContext, "SUCCESS", "allowed", decision);
        return records;
    }

    /**
     * RUN-1 (R8a): pushes the cap down to {@link ConceptStore#findAllCapped} (a real SQL
     * {@code LIMIT} on the JDBC adapter) instead of the interface default's fetch-everything-
     * then-trim. Row-level {@code access.read} scoping and the {@code filterField}/{@code
     * filterValue} match are applied to the already-capped slice, not pushed into the store call --
     * the SAME deliberate v1 boundary {@link #query} documents for its own SQL-windowed page (a
     * denied/filtered-out row can shrink the effective result below {@code maxRows} without that
     * meaning fewer than {@code maxRows} rows existed) -- so {@code truncated} reports what the
     * STORE saw, not what survived filtering.
     */
    @Override
    public ConceptListSlice<ConceptRecord> listCapped(ConceptListRequest request, ExecutionContext context, int maxRows) {
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = enforceTenant(request.tenantId(), effectiveContext, "CONCEPT_LIST", request.conceptName(), "*");
        enforcePermission(effectiveContext, "concept.list", request.conceptName(), "CONCEPT_LIST", "*");

        ConceptGatewayRequestContext requestContext = requestContext(
                ConceptGatewayOperation.LIST,
                request.conceptName(),
                "*",
                tenantId,
                Map.of(),
                effectiveContext,
                Optional.empty()
        );
        ConceptSemanticDecision decision = evaluateRuleProfiles(
                requestContext,
                ruleProfilesForRead(effectiveContext)
        );

        ConceptListSlice<ConceptRecord> slice = store.findAllCapped(tenantId, request.conceptName(), maxRows);
        ConceptGatewaySemanticPolicy.ParentRecordLookup parents = parentReads();
        parents.prefetch(tenantId, request.conceptName(), slice.records());
        List<ConceptRecord> records = slice.records().stream()
                .filter(item -> semanticPolicy.isRowReadable(item, requestContext, parents))
                .map(item -> semanticPolicy.filterVisibleFields(item, requestContext))
                .filter(item -> matchesExact(item, request.filterField(), request.filterValue()))
                .toList();
        audit(effectiveContext, "CONCEPT_LIST", request.conceptName(), "*", "SUCCESS", "allowed", tenantId);
        trace(requestContext, "SUCCESS", "allowed", decision);
        return new ConceptListSlice<>(records, slice.truncated());
    }

    @Override
    public ConceptPage query(ConceptQueryRequest request, ExecutionContext context) {
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = enforceTenant(request.tenantId(), effectiveContext, "CONCEPT_LIST", request.conceptName(), "*");
        enforcePermission(effectiveContext, "concept.list", request.conceptName(), "CONCEPT_LIST", "*");

        ConceptGatewayRequestContext requestContext = requestContext(
                ConceptGatewayOperation.LIST,
                request.conceptName(),
                "*",
                tenantId,
                Map.of(),
                effectiveContext,
                Optional.empty()
        );
        ConceptSemanticDecision decision = evaluateRuleProfiles(
                requestContext,
                ruleProfilesForRead(effectiveContext)
        );

        // Neither the search, the filters nor the sort of a query answers from a value this caller is not shown.
        HiddenValueQuery hiddenValues = hiddenValueQuery(requestContext);
        ConceptQuery asked = request.query();
        List<ConceptQuery.Sort> sorts = hiddenValues == null
                ? asked.sorts() : hiddenValues.shownSorts(request.conceptName(), asked.sorts());

        // A person's own list request (the generated grid, its export, /page): see CallerQueryExecutor.
        if (asked.callerSearch() != null) {
            ConceptPage result = new CallerQueryExecutor(store, semanticPolicy, parentReads())
                    .run(tenantId, request.conceptName(), new ConceptQuery(
                            asked.filters(), sorts, asked.offset(), asked.limit(), asked.callerSearch()), requestContext);
            audit(effectiveContext, "CONCEPT_LIST", request.conceptName(), "*", "SUCCESS", "allowed", tenantId);
            trace(requestContext, "SUCCESS", "allowed", decision);
            return result;
        }

        if (hiddenValues != null && hiddenValues.asksAboutHidden(request.conceptName(), asked.filters())) {
            ConceptPage result = hiddenValues.run(tenantId, request.conceptName(), asked, sorts);
            audit(effectiveContext, "CONCEPT_LIST", request.conceptName(), "*", "SUCCESS", "allowed", tenantId);
            trace(requestContext, "SUCCESS", "allowed", decision);
            return result;
        }

        // Push the filter/sort/page window down to the store (SQL LIMIT/OFFSET on JDBC), then apply
        // per-record field visibility to the returned page only -- never materialize the whole table.
        ConceptPage page = store.query(tenantId, request.conceptName(),
                new ConceptQuery(asked.filters(), sorts, asked.offset(), asked.limit()));
        ConceptGatewaySemanticPolicy.ParentRecordLookup parents = parentReads();
        parents.prefetch(tenantId, request.conceptName(), page.items());
        List<ConceptRecord> visible = new ArrayList<>(page.items().size());
        for (ConceptRecord item : page.items()) {
            // LNCH-13: row-level scoping applied to the already-paginated page, not pushed into
            // the SQL WHERE clause -- a deliberate v1 boundary (see docs/EXPRESSIONS.md /
            // LAUNCH_READINESS_GAPS.md).
            if (semanticPolicy.isRowReadable(item, requestContext, parents)) {
                visible.add(semanticPolicy.filterVisibleFields(item, requestContext));
            }
        }
        long total = page.total();
        boolean hasMore = page.hasMore();
        // REG-42 (LNCH13-F3, REG-16-resid Round 2 follow-up): page.total()/hasMore() above were
        // computed by the store BEFORE row-scope filtering, so trusting them would leak the count
        // of rows outside the caller's access.read scope (an information-disclosure side channel,
        // not just a pagination-accuracy nuisance -- see docs/ROW_LEVEL_AUTHORIZATION.md). Only pay
        // the extra query when the concept actually declares access.read; every other concept's
        // query() is unaffected. Re-runs the SAME filters/sorts unpaged (bounded by
        // ConceptQuery.MAX_LIMIT, the platform's existing single-query ceiling) to count exactly the
        // rows this caller may see.
        if (semanticPolicy.hasRowReadScope(request.conceptName())) {
            ConceptQuery unpaged = new ConceptQuery(asked.filters(), sorts, 0, ConceptQuery.MAX_LIMIT);
            ConceptPage unpagedResult = store.query(tenantId, request.conceptName(), unpaged);
            parents.prefetch(tenantId, request.conceptName(), unpagedResult.items());
            long readableTotal = unpagedResult.items().stream()
                    .filter(item -> semanticPolicy.isRowReadable(item, requestContext, parents))
                    .count();
            total = readableTotal;
            hasMore = (long) request.query().offset() + visible.size() < readableTotal;
        }
        audit(effectiveContext, "CONCEPT_LIST", request.conceptName(), "*", "SUCCESS", "allowed", tenantId);
        trace(requestContext, "SUCCESS", "allowed", decision);
        return new ConceptPage(visible, total, hasMore);
    }

    /**
     * Move 10 B1 (LC-B1, MOVE10_AI_LOWCODE_PLAN Part B): pushes the aggregation down to
     * {@link ConceptStore#aggregate} (real SQL {@code GROUP BY} on a database-backed store) instead
     * of the interface default's in-memory-over-{@code list()} evaluation.
     *
     * <p><b>The hard stop this method exists to enforce:</b> {@link #query} applies its row-level
     * {@code access.read} filter AFTER {@code store.query(...)} returns (see that method's own
     * comments) -- correct there because the filter runs before the caller ever sees a row.
     * A {@code GROUP BY} pushed to SQL has no equivalent moment: the database computes a group's
     * {@code sum}/{@code count}/etc. over EVERY matching row before this method gets anything back,
     * so a caller could read a computed total that reveals information about rows their own
     * {@code access.read} scope says they may not see individually -- the aggregate becomes the
     * leak. The compile-time validator ({@code PackValidation#validateAggregateQuery}) already
     * refuses a model that declares {@code groupBy}/{@code aggregates} on such a concept; this is
     * the SAME refusal at runtime, for any query somehow reaching here without going through that
     * validator (a hand-built {@link ConceptAggregateRequest}, a future caller). Accepted boundary
     * until {@code access.read} gains a SQL translation (tracked in the same ledger item as the
     * compile-time check) -- do not silently aggregate the unscoped rows instead.
     *
     * <p>S4 (roadmap B27, ADR-0011 D1, C3): widens this SAME hard stop to a {@code groupBy} join's
     * WHOLE path, not just the request's own base concept -- a join makes the leak strictly worse,
     * since now any concept reached through the join with {@code access.read} taints the aggregate.
     * {@link ConceptGatewaySemanticPolicy#resolveReferenceTarget} is how this runtime backstop
     * resolves a join's target concept without needing a {@link com.npdev.dsl.v1.compiled.CompiledModel}
     * of its own (the NOOP policy's default empty answer means this loop simply finds nothing to
     * widen the check to, same as before this existed).
     *
     * <p>S8 W1.1 (roadmap deferred item #1): a join may chain up to
     * {@code GroupByJoinGrammar.MAX_JOIN_HOPS} hops -- the inner loop below walks EVERY hop in order
     * (resolving each one's target concept off the PREVIOUS hop's target, not always the request's
     * base concept), checking {@code hasRowReadScope} at each one. It stops early (without erroring)
     * the moment a hop can't be resolved, same as the single-hop version did -- the policy simply has
     * nothing further to widen the check to.
     */
    @Override
    public ConceptAggregateResult aggregate(ConceptAggregateRequest request, ExecutionContext context) {
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = enforceTenant(
                request.tenantId(), effectiveContext, "CONCEPT_AGGREGATE", request.conceptName(), "*");
        enforcePermission(effectiveContext, "concept.list", request.conceptName(), "CONCEPT_AGGREGATE", "*");
        refuseHiddenValues(request, tenantId, effectiveContext);

        // B34: an access.read that reads a referenced record cannot be pushed into SQL. Without a groupBy join the rows
        // are read, judged one by one and aggregated here; with a join it stays refused below.
        if (semanticPolicy.rowReadRule(request.conceptName())
                .map(UserScopedExpressions::namesParentField)
                .orElse(false)
                && request.query().groupBy().stream().noneMatch(field ->
                        com.npdev.dsl.v1.query.GroupByJoinGrammar.parse(field.field())
                                instanceof com.npdev.dsl.v1.query.GroupByJoinGrammar.Target.Join)) {
            return aggregateReadableRows(request, tenantId, effectiveContext);
        }

        // 2026-10-07: a row scope inside AccessReadPredicate's subset is pushed down INTO the
        // aggregate's WHERE for this caller (base concept and every groupBy join hop), so totals
        // only ever cover rows the caller may read; outside the subset the hard stop stands.
        List<String> rowScopes = new ArrayList<>();
        if (semanticPolicy.hasRowReadScope(request.conceptName())) {
            rowScopes.add(translateRowScope(request.conceptName(), "", effectiveContext,
                    "Concept " + request.conceptName() + " declares access.read"));
        }
        for (ConceptAggregateQuery.GroupByField groupByField : request.query().groupBy()) {
            if (!(com.npdev.dsl.v1.query.GroupByJoinGrammar.parse(groupByField.field())
                    instanceof com.npdev.dsl.v1.query.GroupByJoinGrammar.Target.Join join)) {
                continue;
            }
            String currentConcept = request.conceptName();
            List<String> hops = new ArrayList<>();
            for (String referenceField : join.referenceFields()) {
                String targetConcept = semanticPolicy.resolveReferenceTarget(currentConcept, referenceField).orElse(null);
                if (targetConcept == null) {
                    break;
                }
                hops.add(referenceField);
                if (semanticPolicy.hasRowReadScope(targetConcept)) {
                    rowScopes.add(translateRowScope(targetConcept, String.join(".", hops) + ".", effectiveContext,
                            "groupBy join \"" + groupByField.field() + "\" crosses into concept " + targetConcept
                                    + ", which declares access.read"));
                }
                currentConcept = targetConcept;
            }
        }
        if (rowScopes.contains(null)) {
            audit(effectiveContext, "CONCEPT_AGGREGATE", request.conceptName(), "*", "SUCCESS", "row-scope-empty", tenantId);
            return new ConceptAggregateResult(List.of());
        }
        ConceptAggregateQuery effectiveQuery = rowScopes.isEmpty()
                ? request.query()
                : withRowScopes(request.query(), rowScopes);

        ConceptGatewayRequestContext requestContext = requestContext(
                ConceptGatewayOperation.LIST,
                request.conceptName(),
                "*",
                tenantId,
                Map.of(),
                effectiveContext,
                Optional.empty()
        );
        ConceptSemanticDecision decision = evaluateRuleProfiles(requestContext, ruleProfilesForRead(effectiveContext));

        ConceptAggregateResult result = store.aggregate(tenantId, request.conceptName(), effectiveQuery);
        audit(effectiveContext, "CONCEPT_AGGREGATE", request.conceptName(), "*", "SUCCESS", "allowed", tenantId);
        trace(requestContext, "SUCCESS", "allowed", decision);
        return result;
    }

    /**
     * What guards a query against values its caller is not shown, or null when nothing does: the platform, and a query
     * the application's own logic asks ({@link AuthoredWrites}: a procedure, an import, a public page), read them all.
     */
    private HiddenValueQuery hiddenValueQuery(ConceptGatewayRequestContext requestContext) {
        return AuthoredWrites.active() || ExecutionContext.isSystem(requestContext.executionContext())
                ? null
                : new HiddenValueQuery(store, semanticPolicy, parentReads(), requestContext);
    }

    /** A total or group answers from records the caller never sees one by one: it takes only values shown on all. */
    private void refuseHiddenValues(ConceptAggregateRequest request, String tenantId, ExecutionContext context) {
        HiddenValueQuery hiddenValues = hiddenValueQuery(requestContext(
                ConceptGatewayOperation.LIST, request.conceptName(), "*", tenantId, Map.of(), context,
                Optional.empty()));
        if (hiddenValues == null) {
            return;
        }
        ConceptAggregateQuery query = request.query();
        List<String> paths = new ArrayList<>(HiddenValueQuery.fieldsOf(query.filters()));
        query.groupBy().forEach(group -> paths.add(group.field()));
        query.aggregates().forEach(function -> {
            if (function.field() != null && !function.field().isBlank()) {
                paths.add(function.field());
            }
        });
        for (String path : paths) {
            hiddenValues.hiddenAlong(request.conceptName(), path).ifPresent(hidden -> {
                audit(context, "CONCEPT_AGGREGATE", request.conceptName(), "*", "DENIED", "field-read", tenantId);
                throw new ConceptGatewayAccessDeniedException("FIELD_READ_DENIED",
                        semanticPolicy.hiddenFieldRefusal(hidden.concept(), hidden.field(), context.locale()));
            });
        }
    }

    /**
     * The aggregate of the rows the caller may read, each judged by the same rule a read uses. Bounded like a person's
     * list request: past {@link ConceptQuery#MAX_CALLER_SCAN_ROWS} rows it refuses, because a total over part of the
     * rows would be a wrong number.
     */
    private ConceptAggregateResult aggregateReadableRows(
            ConceptAggregateRequest request, String tenantId, ExecutionContext context) {
        ConceptGatewayRequestContext requestContext = requestContext(
                ConceptGatewayOperation.LIST, request.conceptName(), "*", tenantId, Map.of(), context,
                Optional.empty());
        ConceptSemanticDecision decision = evaluateRuleProfiles(requestContext, ruleProfilesForRead(context));
        ConceptGatewaySemanticPolicy.ParentRecordLookup parents = parentReads();
        ConceptAggregateQuery query = request.query();
        List<ConceptRecord> readable = new ArrayList<>();
        for (int offset = 0; ; offset += ConceptQuery.MAX_LIMIT) {
            ConceptPage page = store.query(tenantId, request.conceptName(),
                    new ConceptQuery(query.filters(), List.of(), offset, ConceptQuery.MAX_LIMIT));
            parents.prefetch(tenantId, request.conceptName(), page.items());
            for (ConceptRecord item : page.items()) {
                if (semanticPolicy.isRowReadable(item, requestContext, parents)) {
                    readable.add(item);
                }
            }
            if (!page.hasMore() || page.items().isEmpty()) {
                break;
            }
            if (offset + ConceptQuery.MAX_LIMIT >= ConceptQuery.MAX_CALLER_SCAN_ROWS) {
                throw new ConceptGatewayAccessDeniedException(
                        "AGGREGATE_ACCESS_READ_UNSUPPORTED",
                        "Concept " + request.conceptName() + " has too many rows to total through its access.read; "
                                + "narrow the query");
            }
        }
        audit(context, "CONCEPT_AGGREGATE", request.conceptName(), "*", "SUCCESS", "allowed", tenantId);
        trace(requestContext, "SUCCESS", "allowed", decision);
        return ConceptAggregateEngine.apply(readable, new ConceptAggregateQuery(
                List.of(), query.groupBy(), query.aggregates(), query.having(), query.sorts(), query.limit()));
    }

    /**
     * @return the caller-specific WHERE text for {@code conceptName}'s access.read ({@code ""} when
     *         the caller is unrestricted, {@code null} when no row is visible to them)
     * @throws ConceptGatewayAccessDeniedException when the rule is outside AccessReadPredicate's subset
     */
    private String translateRowScope(String conceptName, String pathPrefix, ExecutionContext context, String what) {
        String rule = semanticPolicy.rowReadRule(conceptName).orElse(null);
        java.util.Set<String> roles = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        roles.addAll(context.roles());
        Optional<com.npdev.dsl.v1.query.AccessReadPredicate.Translation> translation = rule == null
                ? Optional.empty()
                : com.npdev.dsl.v1.query.AccessReadPredicate.translate(
                        rule, pathPrefix, context.actorId(), context.tenantId(), roles::contains);
        if (translation.isEmpty()) {
            throw new ConceptGatewayAccessDeniedException(
                    "AGGREGATE_ACCESS_READ_UNSUPPORTED",
                    what + " outside the SQL-translatable subset; groupBy/aggregate queries over it are "
                            + "refused (a pushed-down GROUP BY would compute totals over rows access.read "
                            + "exists to hide).");
        }
        return switch (translation.get().kind()) {
            case ALL -> "";
            case NONE -> null;
            case WHERE -> translation.get().where();
        };
    }

    /** ANDs each row-scope predicate into the query's own where, as OR-of-AND groups (DNF product). */
    private static ConceptAggregateQuery withRowScopes(ConceptAggregateQuery query, List<String> rowScopes) {
        List<List<ConceptQuery.Filter>> groups = toGroups(query.filters());
        for (String scope : rowScopes) {
            if (scope.isEmpty()) {
                continue;
            }
            List<List<ConceptQuery.Filter>> scopeGroups =
                    toGroups(ConceptQueryPredicateCompiler.compileToConceptQueryFilters(scope));
            List<List<ConceptQuery.Filter>> product = new ArrayList<>();
            for (List<ConceptQuery.Filter> left : groups) {
                for (List<ConceptQuery.Filter> right : scopeGroups) {
                    List<ConceptQuery.Filter> combined = new ArrayList<>(left);
                    combined.addAll(right);
                    product.add(combined);
                }
            }
            groups = product;
        }
        List<ConceptQuery.Filter> filters = groups.size() == 1
                ? groups.get(0)
                : List.of(ConceptQuery.Filter.orGroups(groups));
        return new ConceptAggregateQuery(filters, query.groupBy(), query.aggregates(), query.having(),
                query.sorts(), query.limit());
    }

    @SuppressWarnings("unchecked")
    private static List<List<ConceptQuery.Filter>> toGroups(List<ConceptQuery.Filter> filters) {
        if (filters.size() == 1 && filters.get(0).operator() == ConceptQuery.Operator.OR_GROUPS) {
            return new ArrayList<>((List<List<ConceptQuery.Filter>>) filters.get(0).value());
        }
        List<List<ConceptQuery.Filter>> single = new ArrayList<>();
        single.add(new ArrayList<>(filters));
        return single;
    }

    private static boolean matchesExact(ConceptRecord record, String field, String value) {
        if (field == null) {
            return true;
        }
        Object actual = record.data().get(field);
        return Objects.equals(actual == null ? null : String.valueOf(actual), value);
    }

    /**
     * REG-267: with a real transaction manager wired in, the host's transaction is the unit of work. The store's own
     * undo journal runs inside it too (REG-400): an in-process store beside a DataSource has nothing that transaction can
     * roll back. A database store's journal is a no-op.
     */
    @Override
    public <T> T runAtomically(java.util.function.Supplier<T> work) {
        if (transactionRunner.isTransactional()) {
            return transactionRunner.runInTransaction(() -> store.runAtomically(work));
        }
        return store.runAtomically(work);
    }

    /**
     * REG-400: a flow checks a write and then hands it to the persistence capability, outside {@link #save}. For a concept
     * with a {@code conflicts()} rule both happen under the same hold the gateway's own writes take. The in-process lock is
     * asked for first, briefly, so flows wait here and not while holding a database connection each; correctness does
     * not depend on getting it, so a caller that already holds the database row cannot deadlock on it.
     */
    @Override
    public <T> T runSerialized(String conceptName, String tenantId, java.util.function.Supplier<T> work) {
        if (!semanticPolicy.writesAreSerial(conceptName)) {
            return work.get();
        }
        java.util.concurrent.locks.Lock queue = overlapLock(conceptName, tenantId);
        boolean queued = tryLock(queue);
        try {
            return transactionRunner.runInTransaction(() -> {
                Runnable release = serializeOverlapChecks(conceptName, tenantId);
                try {
                    return work.get();
                } finally {
                    release.run();
                }
            });
        } finally {
            if (queued) {
                queue.unlock();
            }
        }
    }

    private static boolean tryLock(java.util.concurrent.locks.Lock lock) {
        try {
            return lock.tryLock(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private java.util.concurrent.locks.Lock overlapLock(String conceptName, String tenantId) {
        return overlapLocks.computeIfAbsent(
                tenantId + "|" + conceptName.toLowerCase(java.util.Locale.ROOT),
                key -> new java.util.concurrent.locks.ReentrantLock());
    }

    @Override
    public ConceptRecord save(ConceptWriteRequest request, ExecutionContext context) {
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = enforceTenant(request.tenantId(), effectiveContext, "CONCEPT_WRITE", request.conceptName(), request.id());
        return transactionRunner.runInTransaction(() -> saveWithinTransaction(request, effectiveContext, tenantId));
    }

    /**
     * B18 (Move 9 A2, {@code docs/ACCEPTED_BOUNDARIES.md}): the whole check-then-act body -- reading
     * the row {@code isRowWritable} evaluates through to persisting the write based on that decision
     * -- runs inside {@link #transactionRunner}'s transaction (a no-op wrapper by default; a real one
     * when the host wires it). {@link ConceptStore#findByIdForUpdate} (not {@link ConceptStore#findById})
     * locks the row for the remainder of the transaction on a store that supports it, so a concurrent
     * writer's own {@code findByIdForUpdate} against the same row blocks until this transaction
     * commits or rolls back -- closing the race window a plain {@code findById} left open.
     */
    private ConceptRecord saveWithinTransaction(ConceptWriteRequest request, ExecutionContext effectiveContext, String tenantId) {
        // The conflicts() lock before anything that holds a row (the row itself, a nextNumber() counter): every save
        // takes them in this order, or two of them wait on each other and the database ends one with a deadlock.
        Runnable release = serializeOverlapChecks(request.conceptName(), tenantId);
        try {
            return saveSerialized(request, effectiveContext, tenantId);
        } finally {
            release.run();
        }
    }

    private ConceptRecord saveSerialized(ConceptWriteRequest request, ExecutionContext effectiveContext, String tenantId) {
        Optional<ConceptRecord> stored = store.findByIdForUpdate(tenantId, request.conceptName(), request.id());
        Optional<ConceptRecord> previous = stored.map(this::withDeclaredFieldNames);
        ConceptGatewayRequestContext requestContext = requestContext(
                ConceptGatewayOperation.SAVE,
                request.conceptName(),
                request.id(),
                tenantId,
                previous.map(ConceptRecord::data).orElse(Map.of()),
                effectiveContext,
                Optional.empty()
        ).withPreviousRecord(previous);

        // REG-41 (LNCH13-F2, REG-16-resid Round 2): authorization must run BEFORE any semantic
        // validation that touches the previous record's data (normalizeAndValidate /
        // applyDefaultsAndDerivedValues / validateLifecycleTransition / BEFORE_COMMIT rule
        // profiles, bundled in runWriteSemantics below) -- otherwise a caller with no write
        // permission or no row-scope access can learn the row's current state (e.g. its
        // lifecycle-status value, via a CONCEPT_LIFECYCLE_TRANSITION_INVALID error's "from" detail)
        // from a validation failure thrown before authorization ever ran. The previous-record
        // FETCH above stays where it is -- enforceRowWritable needs it for update/delete -- it is
        // the semantic-validation USE of that data that must wait until authorization passes.
        enforcePermission(effectiveContext, "concept.write", request.conceptName(), "CONCEPT_WRITE", request.id());
        // The store takes other spellings of a field ("SALARY") for the same column, so the rules below judge, and the
        // store gets, the declared names. Callers here pass a body whose keys the user chose, often merged over the row.
        try {
            requestContext = requestContext.withData(semanticPolicy.withDeclaredFieldNames(
                    request.conceptName(), request.data(), stored.map(ConceptRecord::data).orElse(Map.of())));
        } catch (ConceptGatewayAccessDeniedException namedTwice) {
            // Whether a field is named twice depends on the stored value: only who may write the row is told.
            if (previous.isPresent()) {
                enforceRowWritable(requestContext, "CONCEPT_WRITE");
            }
            throw namedTwice;
        }
        enforceWriteRules(requestContext, "CONCEPT_WRITE");
        if (previous.isEmpty() && !ExecutionContext.isSeeding(effectiveContext)
                && store.findDeletedById(tenantId, request.conceptName(), request.id()).isPresent()) {
            // The rules saw no row, but the store would write over the soft-deleted one. The answer is the one an id
            // taken in another tenant gets. A seed file names its ids, and seeding twice stays harmless.
            audit(effectiveContext, "CONCEPT_WRITE", request.conceptName(), request.id(), "DENIED", "id_of_deleted_record", tenantId);
            throw new ConceptStoreUniqueViolationException(request.conceptName(), null, List.of("id"));
        }
        if (previous.isEmpty()) {
            enforceCreateState(requestContext, effectiveContext);
        }

        ConceptSemanticDecision decision = runWriteSemantics(
                requestContext,
                ruleProfilesForWriteBeforeCommit(effectiveContext)
        );
        if (previous.isPresent()) {
            enforceFilledDefaults(requestContext, decision);
            enforceRowAsStored(requestContext, decision.data());
        }

        // LNCH-16: expectedRowVersion is a compare-and-swap request; force explicitly opts out of
        // it even when a version was supplied (a flow declaring last-write-wins intent). Anything
        // else -- no expectedRowVersion, the common case for every caller that predates this
        // feature -- is an unconditional write, unchanged from today.
        Long rowVersion = request.force() ? null : request.expectedRowVersion();
        if (rowVersion == null && !request.force()
                && !transactionRunner.isTransactional()
                && previous.isPresent() && previous.get().rowVersion() != null) {
            // REG-210: degraded mode has no lock to take, so compare against the version we just read.
            rowVersion = previous.get().rowVersion();
        }
        ConceptRecord saved;
        try {
            enforceStoredRowRules(requestContext, decision.data());
            saved = store.save(new ConceptRecord(request.conceptName(), request.id(), tenantId,
                    withNextRecordVersion(request.conceptName(), previous, decision.data()), rowVersion));
        } catch (ConceptStoreOptimisticLockException exception) {
            audit(effectiveContext, "CONCEPT_WRITE", request.conceptName(), request.id(), "CONFLICT", "optimistic_lock", tenantId);
            throw new ConceptGatewayOptimisticLockException(
                    exception.conceptName(), exception.id(), exception.tenantId(), exception.currentRecord());
        }
        // B33: a database answers with the columns that were written, so a rule that reads the referenced record is
        // shown the row as it now stands.
        Map<String, Object> afterWrite = new LinkedHashMap<>(previous.map(ConceptRecord::data).orElse(Map.of()));
        afterWrite.putAll(saved.data());
        ConceptSemanticDecision afterCommit = evaluateRuleProfiles(
                requestContext.withData(saved.data()).withPreviousRecord(Optional.of(new ConceptRecord(
                        saved.conceptName(), saved.id(), saved.tenantId(), afterWrite, saved.rowVersion()))),
                ruleProfilesForAfterCommit(effectiveContext)
        );
        decision = decision.merge(afterCommit);
        audit(effectiveContext, "CONCEPT_WRITE", request.conceptName(), request.id(), "SUCCESS", "allowed", tenantId);
        trace(requestContext.withData(saved.data()), "SUCCESS", "allowed", decision);
        return saved;
    }

    /** The platform's column a person's open form is checked against; a model cannot declare a field of this name. */
    private static final String RECORD_VERSION = "version";

    /**
     * A write over a stored row moves its {@code version}, whatever the write said. The generated update refuses a form
     * whose version is not the stored one; while only the REST update moved it, a form opened before a screen, a bulk
     * change, a procedure or an import saved the old values back without a word.
     */
    private Map<String, Object> withNextRecordVersion(
            String conceptName, Optional<ConceptRecord> previous, Map<String, Object> written) {
        Object stored = previous.map(record -> record.data().get(RECORD_VERSION)).orElse(null);
        if (!(stored instanceof Number version) || !semanticPolicy.keepsRecordVersion(conceptName)) {
            return written;
        }
        Map<String, Object> next = new LinkedHashMap<>(written);
        next.put(RECORD_VERSION, version.longValue() + 1);
        return next;
    }

    /**
     * For a concept whose rule looks for overlapping rows ({@code conflicts()}): one check-and-write at a time per
     * tenant, so two writes cannot both take the same person or room. The database holds it until commit where there is
     * one; otherwise this process does, around the check and the write. Returns what releases it.
     */
    private Runnable serializeOverlapChecks(String conceptName, String tenantId) {
        if (!semanticPolicy.writesAreSerial(conceptName) || semanticPolicy.holdWritesUntilCommit(conceptName, tenantId)) {
            return () -> { };
        }
        java.util.concurrent.locks.Lock lock = overlapLock(conceptName, tenantId);
        lock.lock();
        return lock::unlock;
    }

    /**
     * REG-397: the rules that read other rows -- unique values and the concept's invariants -- on the row as it will be
     * stored: {@code written} laid over the stored row. A REST write was judged by them already and is judged again.
     * A check, then a write; {@link #serializeOverlapChecks} is the only lock between them.
     */
    private void enforceStoredRowRules(ConceptGatewayRequestContext request, Map<String, Object> written) {
        Map<String, Object> write = new LinkedHashMap<>(written);
        Map<String, Object> row = new LinkedHashMap<>();
        request.previousRecord().ifPresent(previous -> {
            row.putAll(previous.data());
            semanticPolicy.platformKeptFields(request.conceptName()).forEach(write::remove);
        });
        row.putAll(write);
        row.put("id", request.id());

        String concept = request.conceptName();
        List<String> taken = semanticPolicy.takenUniqueFields(
                request.withData(row),
                (name, fields, values, excludeId) ->
                        store.existsUnique(request.tenantId(), name, fields, values, excludeId));
        if (!taken.isEmpty()) {
            refuseTakenValue(request, taken);
        }
        if (invariantEngine == null) {
            return;
        }
        List<InvariantEngine.Violation> violations = ConceptRowRules.violations(
                invariantEngine,
                concept,
                row,
                semanticPolicy.invariantRefs(concept),
                new InvariantEngine.EvaluationMetadata(
                        "concept-gateway", "save", 0, FlowStepDefinition.InvariantCheckpoint.PRE, null),
                Map.of("tenantId", request.tenantId()));
        if (violations.isEmpty()) {
            return;
        }
        if (violations.stream().allMatch(ConceptRowRules::isUnique)) {
            InvariantEngine.Violation first = violations.get(0);
            refuseTakenValue(request, List.of(String.valueOf(
                    first.details().getOrDefault("fieldPath", first.invariantRef()))));
        }
        InvariantEngine.Violation broken = violations.stream()
                .filter(violation -> !ConceptRowRules.isUnique(violation))
                .findFirst()
                .orElseThrow();
        enforceSemanticDecision(request.withData(row), ConceptSemanticDecision.deny(
                "CONCEPT_INVARIANT_REJECTED",
                broken.message(),
                Map.of("concept", concept, "invariant", broken.invariantRef(), "operation", request.operation().name())));
    }

    private void refuseTakenValue(ConceptGatewayRequestContext request, List<String> fields) {
        audit(request.executionContext(), "CONCEPT_WRITE", request.conceptName(), request.id(), "CONFLICT",
                "unique_value", request.tenantId());
        throw new ConceptStoreUniqueViolationException(request.conceptName(), null, fields);
    }

    @Override
    public void delete(ConceptReadRequest request, ExecutionContext context) {
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = enforceTenant(request.tenantId(), effectiveContext, "CONCEPT_DELETE", request.conceptName(), request.id());
        transactionRunner.runInTransaction(() -> {
            deleteWithinTransaction(request, effectiveContext, tenantId);
            return null;
        });
    }

    /**
     * REG-210 (boundary B18, half (a)): the whole check-then-act body -- reading the row through
     * {@link ConceptStore#findByIdForUpdate} (a real {@code SELECT ... FOR UPDATE} on a JDBC
     * store, inside a real transaction when the host wired one), evaluating {@code isRowWritable},
     * then persisting the delete -- inside {@link #transactionRunner}, exactly matching save's
     * shape, so a concurrent writer against the same row blocks the way save already blocks. Half
     * (b): in degraded mode ({@code TransactionRunner.none()}), the lock cannot hold anything, so
     * the row version this read returns is passed back to the store as a compare-and-swap instead
     * (see {@link ConceptStore#deleteById(String, String, String, Long)}) -- a lost race becomes a
     * loud {@link ConceptStoreOptimisticLockException}, never a silent overwrite.
     */
    private void deleteWithinTransaction(ConceptReadRequest request, ExecutionContext effectiveContext, String tenantId) {
        Optional<ConceptRecord> previous = store.findByIdForUpdate(tenantId, request.conceptName(), request.id());
        ConceptGatewayRequestContext requestContext = requestContext(
                ConceptGatewayOperation.DELETE,
                request.conceptName(),
                request.id(),
                tenantId,
                previous.map(ConceptRecord::data).orElseGet(Map::of),
                effectiveContext,
                previous
        );

        // REG-48 (delete-side twin of REG-41/LNCH13-F2): authorization must run BEFORE any semantic
        // evaluation that touches the previous record's data (evaluateRuleProfiles's concept
        // invariants, here) -- otherwise a caller with no delete permission or no row-scope access
        // can learn something true about the row's current state from an invariant-rejection detail
        // thrown before authorization ever ran. The previous-record FETCH above stays (enforceRowWritable
        // needs it); only the semantic-validation USE of that data must wait until authorization passes.
        enforcePermission(effectiveContext, "concept.delete", request.conceptName(), "CONCEPT_DELETE", request.id());
        // REG-364: a declared access.delete judges the stored row; without one this is the write rule, as before.
        enforceRowDeletable(requestContext, "CONCEPT_DELETE");

        ConceptSemanticDecision decision = evaluateRuleProfiles(
                requestContext,
                ruleProfilesForWriteBeforeCommit(effectiveContext)
        );

        // REG-210: same four guard conditions as save's degraded-mode CAS -- degraded mode, a real
        // row with a version. (There is no force()/expectedRowVersion on a delete request; those
        // two conditions collapse.) Under a real transaction manager the lock holds instead and the
        // plain 3-arg delete is used, exactly as before.
        Long expectedRowVersion = (!transactionRunner.isTransactional()
                && previous.isPresent() && previous.get().rowVersion() != null)
                ? previous.get().rowVersion() : null;
        if (expectedRowVersion != null) {
            store.deleteById(tenantId, request.conceptName(), request.id(), expectedRowVersion);
        } else {
            store.deleteById(tenantId, request.conceptName(), request.id());
        }
        audit(effectiveContext, "CONCEPT_DELETE", request.conceptName(), request.id(), "SUCCESS", "allowed", tenantId);
        trace(requestContext, "SUCCESS", "allowed", decision);
    }

    /**
     * REG-365: restore is judged like the delete it undoes. {@code concept.delete} first (before the deleted row is read, so
     * a caller without it learns nothing about deleted rows), then the delete rule -- {@code access.delete}, else
     * {@code access.write} -- on the STORED, deleted row, then the store clears the deletion. {@code false} when there is
     * nothing to restore (live, missing, other tenant, not a soft-delete concept): the same quiet answer the store gave
     * before this gate existed, and the one a row outside the caller's {@code access.read} gets (REG-400: restoring it
     * would show it to nobody who could check what came back). Seeding bypasses the row rules, as it does for a delete.
     */
    @Override
    public boolean restore(ConceptReadRequest request, ExecutionContext context) {
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = enforceTenant(request.tenantId(), effectiveContext, "CONCEPT_RESTORE", request.conceptName(), request.id());
        return transactionRunner.runInTransaction(() -> restoreWithinTransaction(request, effectiveContext, tenantId));
    }

    private boolean restoreWithinTransaction(ConceptReadRequest request, ExecutionContext effectiveContext, String tenantId) {
        enforcePermission(effectiveContext, "concept.delete", request.conceptName(), "CONCEPT_RESTORE", request.id());
        Optional<ConceptRecord> deleted = store.findDeletedById(tenantId, request.conceptName(), request.id());
        if (deleted.isEmpty() || (!ExecutionContext.isSystem(effectiveContext) && !readableByHint(
                deleted.get(), request.conceptName(), request.id(), tenantId, effectiveContext, parentReads()))) {
            return false;
        }
        ConceptGatewayRequestContext requestContext = requestContext(
                ConceptGatewayOperation.DELETE,
                request.conceptName(),
                request.id(),
                tenantId,
                deleted.get().data(),
                effectiveContext,
                deleted
        );
        enforceRowDeletable(requestContext, "CONCEPT_RESTORE");
        enforceRestorable(requestContext, effectiveContext, tenantId, deleted.get());
        boolean restored = store.restore(tenantId, request.conceptName(), request.id());
        audit(effectiveContext, "CONCEPT_RESTORE", request.conceptName(), request.id(),
                restored ? "SUCCESS" : "NOOP", restored ? "allowed" : "nothing_to_restore", tenantId);
        trace(requestContext, "SUCCESS", "allowed", ConceptSemanticDecision.allow(deleted.get().data()));
        return restored;
    }

    /**
     * The gate after authorization: the stored row must still be valid to make live (unique values free, references
     * live, concept invariants true). Refused with a {@link ConceptGatewaySemanticException} carrying a
     * {@code CONCEPT_RESTORE_*} code, after being traced and audited as DENIED.
     */
    private void enforceRestorable(
            ConceptGatewayRequestContext deleteContext,
            ExecutionContext context,
            String tenantId,
            ConceptRecord deleted
    ) {
        ConceptGatewayRequestContext writeContext = requestContext(
                ConceptGatewayOperation.SAVE,
                deleteContext.conceptName(),
                deleteContext.id(),
                tenantId,
                deleted.data(),
                context,
                Optional.of(deleted)
        );
        ConceptSemanticDecision decision = semanticPolicy.validateRestore(writeContext, new ConceptGatewaySemanticPolicy.RestoreLookup() {
            @Override
            public boolean liveRowExists(String conceptName, String id) {
                return store.findById(tenantId, conceptName, id).isPresent();
            }

            @Override
            public boolean liveValuesExist(String conceptName, List<String> fields, List<Object> values, String excludeId) {
                return store.existsUnique(tenantId, conceptName, fields, values, excludeId);
            }

            @Override
            public Optional<ConceptRecord> liveRow(String conceptName, String id) {
                return store.findById(tenantId, conceptName, id);
            }
        });
        if (decision.allowed()) {
            return;
        }
        trace(writeContext, "DENIED", decision.code(), decision);
        audit(context, "CONCEPT_RESTORE", deleteContext.conceptName(), deleteContext.id(), "DENIED", decision.code(), tenantId);
        Object field = decision.details().get("field");
        throw new ConceptGatewaySemanticException(
                decision.code(), decision.message(), field == null ? null : String.valueOf(field));
    }

    @Override
    public ConceptListSlice<ConceptRecord> listDeleted(ConceptListRequest request, ExecutionContext context, int maxRows) {
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = enforceTenant(
                request.tenantId(), effectiveContext, "CONCEPT_LIST_DELETED", request.conceptName(), "*");
        enforcePermission(effectiveContext, "concept.list", request.conceptName(), "CONCEPT_LIST_DELETED", "*");
        enforcePermission(effectiveContext, "concept.delete", request.conceptName(), "CONCEPT_LIST_DELETED", "*");

        ConceptGatewayRequestContext requestContext = requestContext(
                ConceptGatewayOperation.LIST, request.conceptName(), "*", tenantId, Map.of(),
                effectiveContext, Optional.empty());
        ConceptSemanticDecision decision = evaluateRuleProfiles(requestContext, ruleProfilesForRead(effectiveContext));

        ConceptListSlice<ConceptRecord> slice = store.findDeletedCapped(tenantId, request.conceptName(), maxRows);
        ConceptGatewaySemanticPolicy.ParentRecordLookup parents = parentReads();
        parents.prefetch(tenantId, request.conceptName(), slice.records());
        List<ConceptRecord> records = slice.records().stream()
                .filter(item -> semanticPolicy.isRowReadable(item, requestContext, parents))
                .filter(item -> semanticPolicy.isRowDeletable(requestContext(
                        ConceptGatewayOperation.DELETE, request.conceptName(), item.id(), tenantId, item.data(),
                        effectiveContext, Optional.of(item)), parents))
                .map(item -> semanticPolicy.filterVisibleFields(item, requestContext))
                .filter(item -> matchesExact(item, request.filterField(), request.filterValue()))
                .toList();
        audit(effectiveContext, "CONCEPT_LIST_DELETED", request.conceptName(), "*", "SUCCESS", "allowed", tenantId);
        trace(requestContext, "SUCCESS", "allowed", decision);
        return new ConceptListSlice<>(records, slice.truncated());
    }

    @Override
    public boolean canRead(ConceptReadRequest request, ExecutionContext context) {
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = normalizeTenant(request.tenantId(), effectiveContext.tenantId());
        if (!tenantIsolationPolicy.sameTenant(effectiveContext.tenantId(), tenantId)
                || !isPermitted(effectiveContext, "concept.read", request.conceptName())) {
            return false;
        }
        return store.findById(tenantId, request.conceptName(), request.id())
                .filter(row -> readableByHint(
                        row, request.conceptName(), request.id(), tenantId, effectiveContext, parentReads()))
                .isPresent();
    }

    /**
     * REG-366: the dry run of {@link #delete}'s two gates, for a screen that wants to hide a button the server would refuse.
     * Same decision as the real delete -- {@code concept.delete}, then the row rule ({@code access.delete}, else
     * {@code access.write}) on the stored row -- but nothing is written, audited or traced, and a row the caller cannot read
     * (missing, other tenant, outside {@code access.read}) answers {@code false} like any missing id, so this reveals nothing a
     * read would not. Invariants and rule profiles are NOT evaluated: this is a hint, the delete still decides.
     */
    @Override
    public boolean canDelete(ConceptReadRequest request, ExecutionContext context) {
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = normalizeTenant(request.tenantId(), effectiveContext.tenantId());
        if (!tenantIsolationPolicy.sameTenant(effectiveContext.tenantId(), tenantId)
                || !isPermitted(effectiveContext, "concept.read", request.conceptName())
                || !isPermitted(effectiveContext, "concept.delete", request.conceptName())) {
            return false;
        }
        Optional<ConceptRecord> stored = store.findById(tenantId, request.conceptName(), request.id());
        if (stored.isEmpty() || !readableByHint(stored.get(), request.conceptName(), request.id(), tenantId,
                effectiveContext, parentReads())) {
            return false;
        }
        return rowAdmitsDelete(stored.get(), request.conceptName(), request.id(), tenantId, effectiveContext, store::findById);
    }

    /**
     * The dry run of {@link #save}'s authorization on an existing row, on the same terms as {@link #canDelete}:
     * {@code concept.write}, then the row rule ({@code access.write}) on the stored row; nothing written, audited or
     * traced, and {@code false} for a row the caller cannot read.
     */
    @Override
    public boolean canUpdate(ConceptReadRequest request, ExecutionContext context) {
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = normalizeTenant(request.tenantId(), effectiveContext.tenantId());
        if (!tenantIsolationPolicy.sameTenant(effectiveContext.tenantId(), tenantId)
                || !isPermitted(effectiveContext, "concept.read", request.conceptName())
                || !isPermitted(effectiveContext, "concept.write", request.conceptName())) {
            return false;
        }
        Optional<ConceptRecord> stored = store.findById(tenantId, request.conceptName(), request.id());
        if (stored.isEmpty() || !readableByHint(stored.get(), request.conceptName(), request.id(), tenantId,
                effectiveContext, parentReads())) {
            return false;
        }
        return rowAdmitsUpdate(stored.get(), request.conceptName(), request.id(), tenantId, effectiveContext, store::findById);
    }

    /**
     * {@link #canUpdate} and {@link #canDelete} for a screenful of rows: the permissions are asked once, the rows are read
     * together, and a parent row that a {@code parentField()} rule needs is read once however many rows share it.
     */
    @Override
    public Map<String, RowRights> rowRights(
            String conceptName, List<String> ids, String requestedTenantId, ExecutionContext context) {
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = normalizeTenant(requestedTenantId, effectiveContext.tenantId());
        boolean mayRead = tenantIsolationPolicy.sameTenant(effectiveContext.tenantId(), tenantId)
                && isPermitted(effectiveContext, "concept.read", conceptName);
        boolean mayWrite = mayRead && isPermitted(effectiveContext, "concept.write", conceptName);
        boolean mayDelete = mayRead && isPermitted(effectiveContext, "concept.delete", conceptName);
        Map<String, ConceptRecord> rows = mayWrite || mayDelete
                ? store.findByIds(tenantId, conceptName, ids) : Map.of();

        ConceptGatewaySemanticPolicy.ParentRecordLookup lookup = parentReads();
        lookup.prefetch(tenantId, conceptName, rows.values());

        Map<String, RowRights> answers = new LinkedHashMap<>();
        for (String id : ids) {
            ConceptRecord row = rows.get(id);
            try {
                // A missing row and a row outside the caller's read scope get the same answer.
                boolean visible = row != null && readableByHint(row, conceptName, id, tenantId, effectiveContext, lookup);
                answers.put(id, new RowRights(
                        visible && mayWrite && rowAdmitsUpdate(row, conceptName, id, tenantId, effectiveContext, lookup),
                        visible && mayDelete && rowAdmitsDelete(row, conceptName, id, tenantId, effectiveContext, lookup)));
            } catch (RuntimeException cannotJudge) {
                // no answer for this id
            }
        }
        return answers;
    }

    private boolean readableByHint(
            ConceptRecord row, String conceptName, String id, String tenantId, ExecutionContext context,
            ConceptGatewaySemanticPolicy.ParentRecordLookup parents) {
        return semanticPolicy.isRowReadable(row, requestContext(
                ConceptGatewayOperation.READ, conceptName, id, tenantId, Map.of(), context, Optional.empty()), parents);
    }

    private ConceptGatewaySemanticPolicy.ParentRecordLookup parentReads() {
        return new ParentReads(null);
    }

    /**
     * B33/B34: the tenant-scoped reads of live rows that a rule's {@code parentField(...)} needs, each row read once
     * for one operation and a page's worth at a time. No row scope and no field masking here: a rule only learns
     * whether it holds. A default that copies a value adds both ({@code evaluateParentDefault}).
     */
    private final class ParentReads implements ConceptGatewaySemanticPolicy.ParentRecordLookup {
        private final Map<String, Optional<ConceptRecord>> seen = new HashMap<>();
        /** Who a copied value is read as, when that is not the writer the policy names (a flow write). */
        private final ExecutionContext copyAs;

        private ParentReads(ExecutionContext copyAs) {
            this.copyAs = copyAs;
        }

        @Override
        public Optional<ConceptRecord> find(String tenant, String concept, String id) {
            return seen.computeIfAbsent(key(tenant, concept, id), key -> store.findById(tenant, concept, id));
        }

        @Override
        public List<ConceptRecord> findByValue(String tenant, String concept, String field, String value) {
            return store.findAll(tenant, concept).stream()
                    .filter(row -> matchesExact(row, field, value))
                    .toList();
        }

        @Override
        public ExecutionContext copyReader(ExecutionContext writer) {
            return copyAs == null ? writer : copyAs;
        }

        @Override
        public boolean rolePermitsRead(String concept, ExecutionContext reader) {
            return isPermitted(reader, "concept.read", concept) && roleReadPermission.evaluate(
                    subject(reader),
                    new PermissionRequirement("read:" + concept.toLowerCase(Locale.ROOT), concept, concept)).allowed();
        }

        @Override
        public void prefetch(String tenant, String concept, Collection<ConceptRecord> rows) {
            semanticPolicy.rowRuleReferences(concept).forEach((referenceField, target) -> {
                Set<String> wanted = new LinkedHashSet<>();
                for (ConceptRecord row : rows) {
                    Object id = row.data().get(referenceField);
                    if (id != null && !String.valueOf(id).isBlank()
                            && !seen.containsKey(key(tenant, target, String.valueOf(id)))) {
                        wanted.add(String.valueOf(id));
                    }
                }
                if (!wanted.isEmpty()) {
                    Map<String, ConceptRecord> found = store.findByIds(tenant, target, wanted);
                    wanted.forEach(id -> seen.put(key(tenant, target, id), Optional.ofNullable(found.get(id))));
                }
            });
        }

        private String key(String tenant, String concept, String id) {
            return tenant + '\n' + concept + '\n' + id;
        }
    }

    /** What {@link #saveWithinTransaction} asks first: the row rule on the stored row, under its declared field names. */
    private boolean rowAdmitsUpdate(
            ConceptRecord row, String conceptName, String id, String tenantId, ExecutionContext context,
            ConceptGatewaySemanticPolicy.ParentRecordLookup parents) {
        Optional<ConceptRecord> previous = Optional.of(withDeclaredFieldNames(row));
        return semanticPolicy.isRowWritable(requestContext(
                ConceptGatewayOperation.SAVE, conceptName, id, tenantId, Map.of(), context, Optional.empty())
                .withPreviousRecord(previous), parents);
    }

    /** What {@link #deleteWithinTransaction} asks: the delete rule on the stored row. */
    private boolean rowAdmitsDelete(
            ConceptRecord row, String conceptName, String id, String tenantId, ExecutionContext context,
            ConceptGatewaySemanticPolicy.ParentRecordLookup parents) {
        return semanticPolicy.isRowDeletable(requestContext(
                ConceptGatewayOperation.DELETE, conceptName, id, tenantId, row.data(), context, Optional.of(row)), parents);
    }

    private boolean isPermitted(ExecutionContext context, String permission, String conceptName) {
        return permissionEvaluator.evaluate(
                subject(context), new PermissionRequirement(permission, "concept", conceptName)).allowed();
    }

    @Override
    public List<ConceptGatewayTraceRecord> explain() {
        return traceSink.records();
    }

    private ConceptSemanticDecision runWriteSemantics(
            ConceptGatewayRequestContext request,
            List<ConceptRuleProfile> ruleProfiles
    ) {
        ConceptSemanticDecision decision = ConceptSemanticDecision.allow(request.data());

        decision = decision.merge(enforceSemanticDecision(request, semanticPolicy.normalizeAndValidate(request)));
        request = request.withData(decision.data());

        decision = decision.merge(enforceSemanticDecision(
                request, semanticPolicy.applyDefaultsAndDerivedValues(request, parentReads())));
        request = request.withData(decision.data());

        decision = decision.merge(enforceSemanticDecision(request, semanticPolicy.validateLifecycleTransition(request)));
        request = request.withData(decision.data());

        // The same value rules the REST API applies; seeds, imports and procedures arrive only here.
        decision = decision.merge(enforceSemanticDecision(request, semanticPolicy.validateFieldRules(request)));
        request = request.withData(decision.data());

        enforceSemanticDecision(request, semanticPolicy.refuseUnreadableReferences(request, parentReads()));
        decision = decision.merge(evaluateRuleProfiles(request, ruleProfiles));
        return decision;
    }

    private ConceptSemanticDecision evaluateRuleProfiles(
            ConceptGatewayRequestContext request,
            List<ConceptRuleProfile> profiles
    ) {
        ConceptSemanticDecision decision = semanticPolicy.evaluateRuleProfiles(request, profiles, parentReads());
        ConceptSemanticDecision safeDecision = decision == null
                ? ConceptSemanticDecision.allow(request.data())
                : decision;
        return enforceSemanticDecision(request, safeDecision.withRuleProfiles(profiles));
    }

    private ConceptSemanticDecision enforceSemanticDecision(
            ConceptGatewayRequestContext request,
            ConceptSemanticDecision decision
    ) {
        ConceptSemanticDecision safeDecision = decision == null
                ? ConceptSemanticDecision.allow(request.data())
                : decision;
        if (safeDecision.allowed()) {
            return safeDecision;
        }
        trace(request, "DENIED", safeDecision.code(), safeDecision);
        audit(
                request.executionContext(),
                actionName(request.operation()),
                request.conceptName(),
                request.id() == null ? "*" : request.id(),
                "DENIED",
                safeDecision.code(),
                request.tenantId()
        );
        throw new ConceptGatewaySemanticException(
                safeDecision.code(), safeDecision.message(), null, safeDecision.details());
    }

    private String enforceTenant(
            String requestedTenantId,
            ExecutionContext context,
            String action,
            String conceptName,
            String id
    ) {
        String effectiveTenant = normalizeTenant(requestedTenantId, context.tenantId());
        if (!tenantIsolationPolicy.sameTenant(context.tenantId(), effectiveTenant)) {
            audit(context, action, conceptName, id, "DENIED", "tenant_scope_denied", effectiveTenant);
            trace(
                    requestContext(
                            actionOperation(action),
                            conceptName,
                            id,
                            effectiveTenant,
                            Map.of(),
                            context,
                            Optional.empty()
                    ),
                    "DENIED",
                    "tenant_scope_denied",
                    ConceptSemanticDecision.deny(
                            "tenant_scope_denied",
                            "Concept Gateway denied cross-tenant access for concept " + conceptName
                    )
            );
            throw new ConceptGatewayAccessDeniedException(
                    "TENANT_SCOPE_DENIED",
                    "Concept Gateway denied cross-tenant access for concept " + conceptName
            );
        }
        return effectiveTenant;
    }

    private void enforcePermission(
            ExecutionContext context,
            String permission,
            String conceptName,
            String action,
            String id
    ) {
        PermissionDecision decision = permissionEvaluator.evaluate(
                subject(context),
                new PermissionRequirement(permission, "concept", conceptName)
        );
        if (!decision.allowed()) {
            audit(context, action, conceptName, id, "DENIED", decision.code(), context.tenantId());
            trace(
                    requestContext(
                            actionOperation(action),
                            conceptName,
                            id,
                            context.tenantId(),
                            Map.of(),
                            context,
                            Optional.empty()
                    ),
                    "DENIED",
                    decision.code(),
                    ConceptSemanticDecision.deny(
                            decision.code(),
                            decision.message().isBlank() ? "Concept Gateway permission denied." : decision.message()
                    )
            );
            throw new ConceptGatewayAccessDeniedException(
                    "PERMISSION_DENIED",
                    decision.message().isBlank() ? "Concept Gateway permission denied." : decision.message()
            );
        }
    }

    /**
     * REG-16-resid Round 3 (R3-F2): the same two gates {@link #save} applies -- {@code concept.write}
     * permission, then row-level {@code access.write} scope against the record's CURRENT state --
     * with nothing persisted afterwards.
     *
     * <p>The order matches {@code save}'s deliberately, including REG-41's constraint that
     * authorization precede anything that reads the previous record's data. Nothing here touches
     * that data: the previous record is fetched only so {@code enforceRowWritable} can evaluate the
     * scope rule against it, which is the same use {@code save} makes of it.</p>
     */
    @Override
    public void authorizeWrite(ConceptReadRequest request, ExecutionContext context) {
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = enforceTenant(
                request.tenantId(), effectiveContext, "CONCEPT_WRITE", request.conceptName(), request.id());

        ConceptGatewayRequestContext requestContext = requestContext(
                ConceptGatewayOperation.SAVE,
                request.conceptName(),
                request.id(),
                tenantId,
                Map.of(),
                effectiveContext,
                Optional.empty()
        ).withPreviousRecord(store.findById(tenantId, request.conceptName(), request.id()));

        enforcePermission(effectiveContext, "concept.write", request.conceptName(), "CONCEPT_WRITE", request.id());
        enforceRowWritable(requestContext, "CONCEPT_WRITE");
    }

    /**
     * REG-120: {@link ConceptGateway#authorizeCreate}'s implementation -- the same permission +
     * row-level + BEFORE_COMMIT rule-profile enforcement {@link #saveWithinTransaction} runs, minus
     * the {@code store.save(...)} call and the AFTER_COMMIT profile evaluation (which needs an
     * actually-persisted record to run against, and there is deliberately none here). There is no
     * previous record for a create, so {@code previousRecord} is always {@link Optional#empty()} --
     * exactly what {@code store.findByIdForUpdate} already returns for a not-yet-existing id in
     * {@link #saveWithinTransaction}, so this matches how a genuine create looks to the rest of this
     * pipeline today.
     */
    @Override
    public void authorizeCreate(ConceptWriteRequest request, ExecutionContext context) {
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = enforceTenant(
                request.tenantId(), effectiveContext, "CONCEPT_WRITE", request.conceptName(), request.id());
        ConceptGatewayRequestContext requestContext = requestContext(
                ConceptGatewayOperation.SAVE,
                request.conceptName(),
                request.id(),
                tenantId,
                semanticPolicy.withDeclaredFieldNames(request.conceptName(), request.data()),
                effectiveContext,
                Optional.empty()
        );
        enforcePermission(effectiveContext, "concept.write", request.conceptName(), "CONCEPT_WRITE", request.id());
        enforceWriteRules(requestContext, "CONCEPT_WRITE");
        enforceCreateState(requestContext, effectiveContext);
        ConceptSemanticDecision decision = runWriteSemantics(
                requestContext,
                ruleProfilesForWriteBeforeCommit(effectiveContext)
        );
        audit(effectiveContext, "CONCEPT_WRITE", request.conceptName(), request.id(), "SUCCESS", "authorized_no_persist", tenantId);
        trace(requestContext, "SUCCESS", "authorized_no_persist", decision);
    }

    /**
     * REG-338 / REG-330: {@link ConceptGateway#authorizeFlowWrite}'s implementation -- the two
     * {@code access.write} gates of {@link #saveWithinTransaction} (row scope, then field scope) for
     * a flow's createConcept / updateConcept step, with no permission check, no semantics and nothing
     * persisted. The same {@link #enforceRowWritable} and {@link #enforceFieldWriteAccess}, so a
     * refusal audits and traces exactly like a REST refusal. Field scope looks only at fields whose
     * value the step CHANGES (a payload that resends the stored value of a protected field is fine).
     */
    @Override
    public void authorizeFlowWrite(
            String conceptName,
            String id,
            Map<String, Object> data,
            boolean update,
            ExecutionContext context
    ) {
        Map<String, Object> written = semanticPolicy.withDeclaredFieldNames(conceptName, data == null ? Map.of() : data);
        Object named = id == null ? PersistenceCapabilityContract.writtenRowId(conceptName, written) : id;
        String rowId = named == null ? null : String.valueOf(named);
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = enforceTenant(null, effectiveContext, "CONCEPT_WRITE", conceptName, rowId == null ? "*" : rowId);
        // The store writes over the row an id names, for a create too: a create that names somebody else's row is judged
        // as the update it would be.
        Optional<ConceptRecord> previous = rowId == null
                ? Optional.empty()
                : store.findById(tenantId, conceptName, rowId).map(this::withDeclaredFieldNames);
        if (update && previous.isEmpty()) {
            return;
        }
        if (previous.isEmpty()) {
            judgeFlowWrite(conceptName, rowId, tenantId, written, previous, effectiveContext);
            return;
        }
        judgeFlowWrite(conceptName, rowId, tenantId,
                withCompletedBlanks(conceptName, written, previous.get()), previous, effectiveContext);
        // Then the row the step will leave, completed the way previewFlowWrite completes it: a derived value computed
        // again, a blank fixed default filled.
        Map<String, Object> sent = new LinkedHashMap<>(written);
        semanticPolicy.platformKeptFields(conceptName).forEach(sent::remove);
        enforceRowAsStored(
                requestContext(ConceptGatewayOperation.SAVE, conceptName, rowId, tenantId, sent, effectiveContext,
                        Optional.empty()).withPreviousRecord(previous),
                semanticPolicy.completeStoredRow(conceptName, previous.get().data(), sent));
    }

    /** The two write gates of {@link #authorizeFlowWrite} on the payload alone: this step can only add a row. */
    @Override
    public void authorizeFlowInsert(String conceptName, Map<String, Object> data, ExecutionContext context) {
        Map<String, Object> written = semanticPolicy.withDeclaredFieldNames(conceptName, data == null ? Map.of() : data);
        Object named = PersistenceCapabilityContract.writtenRowId(conceptName, written);
        String rowId = named == null ? null : String.valueOf(named);
        ExecutionContext effectiveContext = normalizeContext(context);
        String tenantId = enforceTenant(null, effectiveContext, "CONCEPT_WRITE", conceptName, rowId == null ? "*" : rowId);
        judgeFlowWrite(conceptName, rowId, tenantId, written, Optional.empty(), effectiveContext);
    }

    /**
     * REG-397: {@link ConceptGateway#previewFlowWrite}'s implementation. It builds the row the persistence adapter will
     * leave: for an id that names no row, the same defaulting a create runs (run here ONCE, its result handed to the
     * write); otherwise the payload laid over the stored row, which is how the adapter merges it.
     */
    @Override
    public Optional<FlowWritePreview> previewFlowWrite(
            String conceptName,
            Map<String, Object> data,
            boolean update,
            String tenantId,
            ExecutionContext actor,
            ExecutionContext guardActor
    ) {
        Map<String, Object> written = new LinkedHashMap<>(
                semanticPolicy.withDeclaredFieldNames(conceptName, data == null ? Map.of() : data));
        Object named = PersistenceCapabilityContract.writtenRowId(conceptName, written);
        String rowId = named == null ? null : String.valueOf(named);
        Optional<ConceptRecord> previous = rowId == null
                ? Optional.empty()
                : store.findById(tenantId, conceptName, rowId).map(this::withDeclaredFieldNames);
        if (previous.isEmpty() && update) {
            return Optional.of(FlowWritePreview.nothingToJudge());
        }
        // As the REST create and update: a rollup is the platform's to keep, so the rules see its stored value.
        semanticPolicy.platformKeptFields(conceptName).forEach(written::remove);
        ConceptGatewayRequestContext context = new ConceptGatewayRequestContext(
                ConceptGatewayOperation.SAVE, conceptName, rowId, tenantId, written, actor, previous);
        Map<String, Object> row;
        if (previous.isEmpty()) {
            // What a default copies is read as the person the flow runs for (guardActor carries their roles).
            ConceptSemanticDecision defaults = semanticPolicy.applyDefaultsAndDerivedValues(
                    context, new ParentReads(guardActor));
            if (defaults.allowed()) {
                written = new LinkedHashMap<>(defaults.data());
                ConceptSemanticDecision initial = semanticPolicy.validateLifecycleTransition(context.withData(written));
                if (initial.allowed()) {
                    written = new LinkedHashMap<>(initial.data());
                }
            }
            row = new LinkedHashMap<>(written);
        } else {
            Map<String, Object> merged = new LinkedHashMap<>(previous.get().data());
            merged.putAll(written);
            row = new LinkedHashMap<>(semanticPolicy.completeStoredRow(conceptName, previous.get().data(), written));
            // The write carries what completing added (a derived value computed again), so what is judged is stored.
            for (Map.Entry<String, Object> entry : row.entrySet()) {
                if (!Objects.equals(entry.getValue(), merged.get(entry.getKey()))) {
                    written.put(entry.getKey(), entry.getValue());
                }
            }
        }
        // The values as they are stored (a domain type's normalization). A value rule that refuses is the write's to
        // report, in its own words.
        ConceptSemanticDecision normalized = semanticPolicy.validateFieldRules(context.withData(row));
        if (normalized.allowed()) {
            row = new LinkedHashMap<>(normalized.data());
        }
        if (rowId != null) {
            row.put("id", rowId);
        }
        List<String> takenUnique = semanticPolicy.takenUniqueFields(
                context.withData(row),
                (concept, fields, values, excludeId) -> store.existsUnique(tenantId, concept, fields, values, excludeId));
        // An update is held to the transition's guard and requiredPayload, asked of the person the flow runs for. A
        // create has no transition: it starts in the initial state, unless the writer may name any (see
        // enforceCreateState).
        ConceptSemanticDecision transition;
        if (previous.isPresent()) {
            transition = semanticPolicy.validateLifecycleTransition(new ConceptGatewayRequestContext(
                    ConceptGatewayOperation.SAVE, conceptName, rowId, tenantId, row, guardActor, previous));
        } else if (mayNameAnyState(guardActor)) {
            transition = null;
        } else {
            transition = semanticPolicy.validateCreateState(new ConceptGatewayRequestContext(
                    ConceptGatewayOperation.SAVE, conceptName, rowId, tenantId, row,
                    guardActor == null ? ExecutionContext.anonymous() : guardActor, previous));
        }
        if (transition == null || transition.allowed()) {
            // B33: the same refusal the gateway's own writes give for a new reference to a record this person can't read.
            transition = semanticPolicy.refuseUnreadableReferences(new ConceptGatewayRequestContext(
                    ConceptGatewayOperation.SAVE, conceptName, rowId, tenantId, row, guardActor, previous),
                    parentReads());
        }
        return Optional.of(new FlowWritePreview(row, written, previous.isPresent(), takenUnique,
                transition.allowed() ? null : transition));
    }

    private void judgeFlowWrite(
            String conceptName,
            String rowId,
            String tenantId,
            Map<String, Object> written,
            Optional<ConceptRecord> previous,
            ExecutionContext effectiveContext
    ) {
        ConceptGatewayRequestContext requestContext = requestContext(
                ConceptGatewayOperation.SAVE,
                conceptName,
                rowId,
                tenantId,
                written,
                effectiveContext,
                Optional.empty()
        ).withPreviousRecord(previous);
        enforceWriteRules(requestContext, "CONCEPT_WRITE");
    }

    /** The key a file descriptor names (a map, or its JSON), or null when the value is not one. */
    private static String fileKey(Object value) {
        return FileDescriptorKey.of(value);
    }

    /**
     * A file belongs to the records that hold it. Putting it into a record serves it to that record's readers, so it
     * takes someone who reads a record that already holds it; a key no record holds is a new upload.
     */
    private void enforceFileValues(ConceptGatewayRequestContext requestContext, String action) {
        ExecutionContext context = requestContext.executionContext();
        if (context == null || AuthoredWrites.active() || ExecutionContext.isSystem(context)) {
            return;
        }
        Map<String, List<String>> fileFields = semanticPolicy.fileFields();
        Map<String, Object> stored = requestContext.previousRecord().map(ConceptRecord::data).orElse(Map.of());
        for (Map.Entry<String, List<String>> entry : fileFields.entrySet()) {
            if (!entry.getKey().equalsIgnoreCase(requestContext.conceptName())) {
                continue;
            }
            for (String field : entry.getValue()) {
                Object value = requestContext.data().get(field);
                if (value == null || String.valueOf(value).isBlank() || "null".equals(String.valueOf(value))
                        || Objects.equals(value, stored.get(field))) {
                    continue;
                }
                String key = fileKey(value);
                if (key != null && (key.equals(fileKey(stored.get(field)))
                        || mayAttach(key, fileFields, requestContext))) {
                    continue;
                }
                audit(context, action, requestContext.conceptName(), requestContext.id(), "DENIED", "file_refused",
                        requestContext.tenantId());
                throw new ConceptGatewayAccessDeniedException("FILE_NOT_ATTACHABLE",
                        semanticPolicy.fileRefusal(requestContext.conceptName(), field, context.locale()));
            }
        }
    }

    private boolean mayAttach(
            String key, Map<String, List<String>> fileFields, ConceptGatewayRequestContext requestContext) {
        ExecutionContext context = requestContext.executionContext();
        String tenantId = requestContext.tenantId();
        boolean held = false;
        for (Map.Entry<String, List<String>> entry : fileFields.entrySet()) {
            for (String field : entry.getValue()) {
                ConceptPage holders = store.query(tenantId, entry.getKey(), new ConceptQuery(
                        List.of(new ConceptQuery.Filter(field, ConceptQuery.Operator.CONTAINS, key)),
                        List.of(), 0, ConceptQuery.MAX_LIMIT));
                for (ConceptRecord holder : holders.items()) {
                    if (!key.equals(fileKey(holder.data().get(field)))) {
                        continue;
                    }
                    held = true;
                    ConceptGatewayRequestContext read = requestContext(ConceptGatewayOperation.LIST,
                            entry.getKey(), holder.id(), tenantId, Map.of(), context, Optional.empty());
                    if (isPermitted(context, "concept.read", entry.getKey())
                            && semanticPolicy.isRowReadable(holder, read, parentReads())
                            && semanticPolicy.filterVisibleFields(holder, read).data().get(field) != null) {
                        return true;
                    }
                }
            }
        }
        return !held;
    }

    /**
     * What a write is asked of the {@code access.write} rules: row scope, then field scope. A create is asked about the
     * row as its own defaults will leave it ({@link ConceptGatewaySemanticPolicy#rowForCreateRules}), so an owner left
     * out is the caller on every write path, as on the REST create; a value that was sent is judged as sent, and an
     * empty text is no value. An update is asked about what it sends, then about the defaults it fills
     * ({@link #enforceFilledDefaults}, {@link #withCompletedBlanks}).
     */
    private void enforceWriteRules(ConceptGatewayRequestContext requestContext, String action) {
        if (requestContext.previousRecord().isPresent()) {
            enforceRowWritable(requestContext, action);
            enforceFieldWriteAccess(requestContext, action);
            enforceFileValues(requestContext, action);
            return;
        }
        Map<String, Object> createRow = semanticPolicy.rowForCreateRules(requestContext, parentReads());
        if (!semanticPolicy.isRowWritable(requestContext.withData(createRow), store::findById)) {
            denyRowScope(requestContext, action);
        }
        denyFields(requestContext, action, semanticPolicy.deniedWriteFields(requestContext, createRow));
        enforceFileValues(requestContext, action);
    }

    /**
     * The default pass of a save puts a field's default where the update left it blank or out. The rules asked before it
     * did not see that value, so they are asked again with it.
     */
    private void enforceFilledDefaults(ConceptGatewayRequestContext requestContext, ConceptSemanticDecision decision) {
        if (decision.defaultsApplied().isEmpty()) {
            return;
        }
        Map<String, Object> written = new LinkedHashMap<>(requestContext.data());
        decision.defaultsApplied().forEach(field -> written.put(field, decision.data().get(field)));
        enforceWriteRules(requestContext.withData(written), "CONCEPT_WRITE");
    }

    /**
     * The row rule, asked once more about an update's row as it will be stored. The asks above lay what was sent over the
     * stored row, so a derived value there is the old one, or one the caller chose. A rollup is the platform's to keep:
     * the rule reads its stored value, whatever was sent.
     */
    private void enforceRowAsStored(ConceptGatewayRequestContext requestContext, Map<String, Object> written) {
        Map<String, Object> row = new LinkedHashMap<>(written);
        semanticPolicy.platformKeptFields(requestContext.conceptName()).forEach(row::remove);
        enforceRowWritable(requestContext.withData(row), "CONCEPT_WRITE");
    }

    /**
     * A flow update's payload with each empty value replaced by what {@link ConceptGatewaySemanticPolicy#completeStoredRow}
     * will put there on the way to the store ({@link #previewFlowWrite}).
     */
    private Map<String, Object> withCompletedBlanks(
            String conceptName, Map<String, Object> written, ConceptRecord previous) {
        Map<String, Object> completed = semanticPolicy.completeStoredRow(conceptName, previous.data(), written);
        Map<String, Object> judged = new LinkedHashMap<>(written);
        written.forEach((field, value) -> {
            if (value == null || value instanceof CharSequence text && text.toString().isBlank()) {
                judged.put(field, completed.get(field));
            }
        });
        return judged;
    }

    /** The stored row under the declared field names, for one an in-process store kept as an older write spelled it. */
    private ConceptRecord withDeclaredFieldNames(ConceptRecord record) {
        Map<String, Object> data = semanticPolicy.withDeclaredFieldNames(record.conceptName(), record.data(), record.data());
        return data == record.data() ? record : new ConceptRecord(
                record.conceptName(), record.id(), record.tenantId(), data, record.rowVersion());
    }

    /**
     * The values a caller typed may create a record only in the lifecycle's initial state. An administrator, the
     * platform (seeding, the scheduler) and the application's own logic ({@link AuthoredWrites}) may name any declared
     * one. A flow's write never reaches here: {@link #previewFlowWrite} asks the same of it.
     */
    private void enforceCreateState(ConceptGatewayRequestContext requestContext, ExecutionContext context) {
        if (mayNameAnyState(context)) {
            return;
        }
        enforceSemanticDecision(requestContext, semanticPolicy.validateCreateState(requestContext));
    }

    private static boolean mayNameAnyState(ExecutionContext context) {
        return AuthoredWrites.active() || ExecutionContext.isSystem(context)
                || context != null && (context.hasRole("ADMIN") || context.hasRole("SUPERUSER"));
    }

    /**
     * LNCH-13: row-level write scoping -- {@link ConceptGatewaySemanticPolicy#isRowWritable}
     * against the previous record (update/delete) or incoming data (create). Unlike the read
     * path (which fails closed to "not found" per-record), a denied write throws immediately:
     * there's no silent-omission equivalent for "this save/delete may not proceed."
     */
    private void enforceRowWritable(ConceptGatewayRequestContext requestContext, String action) {
        if (semanticPolicy.isRowWritable(requestContext, store::findById)) {
            return;
        }
        denyRowScope(requestContext, action);
    }

    /** REG-364: the delete twin of {@link #enforceRowWritable}: same refusal, code, audit and trace. */
    private void enforceRowDeletable(ConceptGatewayRequestContext requestContext, String action) {
        if (semanticPolicy.isRowDeletable(requestContext, store::findById)) {
            return;
        }
        denyRowScope(requestContext, action);
    }

    private void denyRowScope(ConceptGatewayRequestContext requestContext, String action) {
        ExecutionContext context = requestContext.executionContext();
        Optional<String> closed = semanticPolicy.closedRecordRefusal(requestContext, store::findById);
        String code = closed.isPresent() ? "RECORD_CLOSED" : "ROW_SCOPE_DENIED";
        String reason = code.toLowerCase(java.util.Locale.ROOT);
        String message = closed.orElse(
                "Concept Gateway denied row-level write access for concept " + requestContext.conceptName());
        audit(context, action, requestContext.conceptName(), requestContext.id(), "DENIED", reason, requestContext.tenantId());
        trace(requestContext, "DENIED", reason, ConceptSemanticDecision.deny(code, message));
        throw new ConceptGatewayAccessDeniedException(code, message);
    }

    /**
     * R5.5: field-level write scoping -- {@link ConceptGatewaySemanticPolicy#deniedWriteFields}
     * against the request's incoming data, evaluated right alongside {@link #enforceRowWritable}
     * (same position: an authorization gate, run before any semantic validation touches the
     * previous record's data, per REG-41). A denial rejects the WHOLE write -- there is no
     * per-field "drop the denied field and keep going" path, matching {@code
     * ConceptGatewaySemanticPolicy#deniedWriteFields}'s own javadoc: silently dropping a field
     * would let the caller believe their write fully succeeded when it didn't. The thrown message
     * names the denied field(s) -- safe to disclose since the caller supplied that field name
     * themselves in the request body; it never includes the field's previous or attempted value.
     */
    private void enforceFieldWriteAccess(ConceptGatewayRequestContext requestContext, String action) {
        denyFields(requestContext, action, semanticPolicy.deniedWriteFields(requestContext));
    }

    private void denyFields(ConceptGatewayRequestContext requestContext, String action, List<String> deniedFields) {
        if (deniedFields.isEmpty()) {
            return;
        }
        ExecutionContext context = requestContext.executionContext();
        String message = "Concept Gateway denied field-level write access for concept "
                + requestContext.conceptName() + ", field(s): " + String.join(", ", deniedFields);
        audit(context, action, requestContext.conceptName(), requestContext.id(), "DENIED", "field_scope_denied", requestContext.tenantId());
        trace(
                requestContext,
                "DENIED",
                "field_scope_denied",
                ConceptSemanticDecision.deny("FIELD_SCOPE_DENIED", message)
        );
        throw new ConceptGatewayAccessDeniedException("FIELD_SCOPE_DENIED", message);
    }

    private void audit(
            ExecutionContext context,
            String action,
            String conceptName,
            String id,
            String outcome,
            String reasonCode,
            String requestedTenantId
    ) {
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("conceptName", conceptName);
        meta.put("recordId", id);
        meta.put("requestedTenantId", requestedTenantId);
        String onBehalfOf = com.npdev.kernel.procedures.ProcedureElevation.onBehalfOf();
        if (onBehalfOf != null) {
            meta.put("onBehalfOf", onBehalfOf);
        }
        auditLogStore.append(AuditRecord.create(
                context.tenantId(),
                context.actorId(),
                context.roles(),
                action,
                RESOURCE_TYPE,
                conceptName + ":" + id,
                outcome,
                reasonCode,
                context.tags(),
                meta
        ));
    }

    private void trace(
            ConceptGatewayRequestContext request,
            String outcome,
            String reasonCode,
            ConceptSemanticDecision decision
    ) {
        traceSink.append(ConceptGatewayTraceRecord.fromDecision(request, outcome, reasonCode, decision));
    }

    private static ConceptGatewayRequestContext requestContext(
            ConceptGatewayOperation operation,
            String conceptName,
            String id,
            String tenantId,
            Map<String, Object> data,
            ExecutionContext context,
            Optional<ConceptRecord> previousRecord
    ) {
        return new ConceptGatewayRequestContext(
                operation,
                conceptName,
                id,
                tenantId,
                data,
                context,
                previousRecord
        );
    }

    private static List<ConceptRuleProfile> ruleProfilesForRead(ExecutionContext context) {
        List<ConceptRuleProfile> profiles = new ArrayList<>();
        profiles.add(ConceptRuleProfile.ALWAYS);
        profiles.add(modeProfile(context));
        profiles.add(ConceptRuleProfile.QUERY);
        return List.copyOf(profiles);
    }

    private static List<ConceptRuleProfile> ruleProfilesForWriteBeforeCommit(ExecutionContext context) {
        List<ConceptRuleProfile> profiles = new ArrayList<>();
        profiles.add(ConceptRuleProfile.ALWAYS);
        profiles.add(modeProfile(context));
        profiles.add(ConceptRuleProfile.BEFORE_COMMIT);
        return List.copyOf(profiles);
    }

    private static List<ConceptRuleProfile> ruleProfilesForAfterCommit(ExecutionContext context) {
        List<ConceptRuleProfile> profiles = new ArrayList<>();
        profiles.add(ConceptRuleProfile.AFTER_COMMIT);
        profiles.add(modeProfile(context));
        return List.copyOf(profiles);
    }

    private static ConceptRuleProfile modeProfile(ExecutionContext context) {
        String mode = context == null ? null : context.tags().get("executionMode");
        if (mode == null || mode.isBlank()) {
            mode = context == null ? null : context.tags().get("npdev.executionMode");
        }
        if (mode != null && mode.trim().toLowerCase(Locale.ROOT).contains("interactive")) {
            return ConceptRuleProfile.INTERACTIVE;
        }
        return ConceptRuleProfile.HEADLESS;
    }

    private static String actionName(ConceptGatewayOperation operation) {
        if (operation == null) {
            return "CONCEPT_UNKNOWN";
        }
        return switch (operation) {
            case READ -> "CONCEPT_READ";
            case LIST -> "CONCEPT_LIST";
            case SAVE -> "CONCEPT_WRITE";
            case DELETE -> "CONCEPT_DELETE";
        };
    }

    private static ConceptGatewayOperation actionOperation(String action) {
        if (action == null) {
            return ConceptGatewayOperation.SAVE;
        }
        return switch (action) {
            case "CONCEPT_READ" -> ConceptGatewayOperation.READ;
            case "CONCEPT_LIST", "CONCEPT_LIST_DELETED" -> ConceptGatewayOperation.LIST;
            case "CONCEPT_DELETE", "CONCEPT_RESTORE" -> ConceptGatewayOperation.DELETE;
            default -> ConceptGatewayOperation.SAVE;
        };
    }

    private static PermissionSubject subject(ExecutionContext context) {
        return new PermissionSubject(
                context.actorId(),
                context.tenantId(),
                new ArrayList<>(context.roles()),
                List.of()
        );
    }

    private static ExecutionContext normalizeContext(ExecutionContext context) {
        return context == null ? ExecutionContext.anonymous() : context;
    }

    private static String normalizeTenant(String requestedTenantId, String fallbackTenantId) {
        if (requestedTenantId == null || requestedTenantId.isBlank()) {
            return fallbackTenantId;
        }
        return requestedTenantId.trim();
    }
}
