package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledAggregate;
import com.npdev.dsl.v1.compiled.CompiledAggregateInvariant;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledInvariant;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.expr.ComputedExpression;
import com.npdev.kernel.concepts.ConceptPage;
import com.npdev.kernel.concepts.ConceptQuery;
import com.npdev.kernel.concepts.UserScopedExpressions;
import com.npdev.kernel.i18n.RuleRefusalText;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.ports.InvariantEngine;
import com.npdev.kernel.ports.RuntimeInvariantEngineFactory;
import com.npdev.runtime.support.crud.valuecoercion.ValueCoercionSupport;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Invariant engine adapter with a model-driven rule set.
 *
 * Supports:
 * - required(field): field must be present and non-blank (for String)
 * - unique(field): delegated to a caller-provided checker
 * - expression: comparisons, regex, uniqueBy, all, exists
 *
 * This remains "CEL adapter" namespace-wise, but provides practical runtime behavior.
 */
public final class CelInvariantEngine implements InvariantEngine {
    private static final String ALREADY_RESERVED = "Resource is already reserved during this time";
    private static final String PATH_TOKEN =
            "([A-Za-z_][A-Za-z0-9_]*(?:\\[\\*\\])?(?:\\.[A-Za-z_][A-Za-z0-9_]*(?:\\[\\*\\])?)*)";
    private static final Pattern PATH_EXACT_PATTERN =
            Pattern.compile("^\\s*" + PATH_TOKEN + "\\s*$");
    private static final Pattern COMPARISON_PATTERN =
            Pattern.compile("^\\s*" + PATH_TOKEN + "\\s*(==|!=|>=|<=|>|<)\\s*(.+)\\s*$");

    @FunctionalInterface
    public interface UniqueValueChecker {
        /**
         * @return true when value already exists and violates uniqueness.
         */
        boolean exists(String entityName, String fieldName, Object value, Object payload);
    }

    /** LIFT-UNIQUE-P3: existence check for a compound (multi-field) unique invariant. */
    @FunctionalInterface
    public interface CompoundUniqueValueChecker {
        /**
         * @return true when a row already matches every (field, value) pair and violates uniqueness.
         */
        boolean exists(String entityName, List<String> fields, List<Object> values, Object payload);
    }

    @FunctionalInterface
    public interface ConflictChecker {
        boolean conflicts(
                String resourceField,
                Object resourceId,
                String startsAtField,
                Object startsAt,
                String durationField,
                Object durationMinutes,
                Object excludeId,
                Object payload
        );
    }

    @FunctionalInterface
    public interface ScopeChecker {
        /**
         * @return true when the requested scope value exists.
         */
        boolean exists(
                String conceptName,
                String fieldPath,
                Object expectedValue,
                Map<String, Object> state,
                Object payload
        );
    }

    /**
     * REG-283: thrown by a lookup that cannot answer -- none is wired, or the one that is has no
     * tenant to search. The engine reports the rule as {@code INVARIANT_UNCHECKABLE} naming the
     * lookup instead of guessing "no duplicate / no conflict / not found".
     */
    public static final class LookupUnavailableException extends RuntimeException {
        private final String lookup;

        public LookupUnavailableException(String lookup, String reason) {
            super(reason);
            this.lookup = lookup;
        }

        public String lookup() {
            return lookup;
        }
    }

    /** REG-283: the four lookups as one value, so a caller can re-bind them per request (see {@link #withLookups}). */
    public record Lookups(
            UniqueValueChecker unique,
            CompoundUniqueValueChecker compoundUnique,
            ConflictChecker conflict,
            ScopeChecker scope,
            RuntimeInvariantEngineFactory.ReferencedRowLookup referenced
    ) {
        /** No referenced record can be read, so a {@code parentField} rule is uncheckable. */
        public Lookups(
                UniqueValueChecker unique,
                CompoundUniqueValueChecker compoundUnique,
                ConflictChecker conflict,
                ScopeChecker scope
        ) {
            this(unique, compoundUnique, conflict, scope, null);
        }

        /**
         * The lookups a flow's invariant check gets (RuntimeHost's invariantEngine bean, the CLI
         * runtime): unique, compound unique and scope.exists all ask {@link ConceptStore#existsUnique}
         * scoped to {@code tenantId} -- the flow's own {@code state.tenantId}, never an ambient context a
         * resumed or background step may not have. scope.exists is that probe with no excluded row, so
         * it matches text case-insensitively like unique does. conflicts()/overlapsProvider() needs the
         * checked concept: without one (this overload) such a rule is INVARIANT_UNCHECKABLE.
         */
        public static Lookups fromConceptStore(ConceptStore conceptStore, String tenantId) {
            Objects.requireNonNull(conceptStore, "conceptStore");
            return new Lookups(
                    (entity, field, value, payload) -> conceptStore.existsUnique(
                            tenantId, entity, List.of(field), List.of(value), payloadId(payload)),
                    (entity, fields, values, payload) -> conceptStore.existsUnique(
                            tenantId, entity, fields, values, payloadId(payload)),
                    (resourceField, resourceId, startsAtField, startsAt, durationField, durationMinutes, excludeId, payload) -> {
                        throw new LookupUnavailableException("conflict", "flow invariant checks have no conflict lookup");
                    },
                    (conceptName, fieldPath, expectedValue, state, payload) -> expectedValue != null
                            && conceptStore.existsUnique(tenantId, conceptName, List.of(fieldPath), List.of(expectedValue), null),
                    (conceptName, id) -> conceptStore.findById(tenantId, conceptName, id)
                            .map(com.npdev.kernel.concepts.ConceptRecord::data)
            );
        }

        /**
         * {@link #fromConceptStore(ConceptStore, String)} for a check of {@code conceptName}'s rows: conflicts() and
         * overlapsProvider() read that concept's live rows of the tenant, the overlap judged as the REST create judges
         * it (REG-397: a flow write is held to every invariant of its concept, this one included).
         */
        public static Lookups fromConceptStore(ConceptStore conceptStore, String tenantId, String conceptName) {
            Lookups lookups = fromConceptStore(conceptStore, tenantId);
            ConflictChecker conflict = (resourceField, resourceId, startsAtField, startsAt, durationField,
                    durationMinutes, excludeId, payload) -> {
                java.time.OffsetDateTime start = ValueCoercionSupport.toOffsetDateTime(startsAt);
                Integer minutes = ValueCoercionSupport.toInteger(durationMinutes);
                if (resourceId == null || start == null || minutes == null || minutes <= 0) {
                    return false;
                }
                String self = excludeId == null || String.valueOf(excludeId).isBlank()
                        ? payloadId(payload) : String.valueOf(excludeId);
                java.time.OffsetDateTime end = start.plusMinutes(minutes);
                // Asked of the store for this resource only: it runs on every save of the concept. EQ_CI finds every row
                // referenceValuesEqual would, and perhaps a few more, which that test then drops.
                List<ConceptQuery.Filter> ofResource = List.of(new ConceptQuery.Filter(
                        resourceField, ConceptQuery.Operator.EQ_CI, String.valueOf(resourceId)));
                for (int offset = 0; ; offset += ConceptQuery.MAX_LIMIT) {
                    ConceptPage page = conceptStore.query(tenantId, conceptName,
                            new ConceptQuery(ofResource, List.of(), offset, ConceptQuery.MAX_LIMIT));
                    boolean overlapping = page.items().stream().anyMatch(row ->
                            !row.id().equalsIgnoreCase(self == null ? "" : self)
                                    && ValueCoercionSupport.referenceValuesEqual(row.data().get(resourceField), resourceId)
                                    && CrudReferenceLookupSupport.overlaps(
                                            start, end, row.data().get(startsAtField), row.data().get(durationField)));
                    if (overlapping || !page.hasMore() || page.items().isEmpty()) {
                        return overlapping;
                    }
                }
            };
            return new Lookups(lookups.unique(), lookups.compoundUnique(), conflict, lookups.scope(), lookups.referenced());
        }

        /** The row being checked, so an update does not collide with itself; null for a create. */
        private static String payloadId(Object payload) {
            Object id = payload instanceof Map<?, ?> map ? map.get("id") : null;
            return id == null || String.valueOf(id).isBlank() ? null : String.valueOf(id);
        }

        /** Every lookup refuses with {@code reason}. */
        public static Lookups unavailable(String reason) {
            return new Lookups(
                    (entity, field, value, payload) -> {
                        throw new LookupUnavailableException("unique", reason);
                    },
                    (entity, fields, values, payload) -> {
                        throw new LookupUnavailableException("compoundUnique", reason);
                    },
                    (resourceField, resourceId, startsAtField, startsAt, durationField, durationMinutes, excludeId, payload) -> {
                        throw new LookupUnavailableException("conflict", reason);
                    },
                    (conceptName, fieldPath, expectedValue, state, payload) -> {
                        throw new LookupUnavailableException("scope", reason);
                    },
                    (conceptName, id) -> {
                        throw new LookupUnavailableException("referencedRecord", reason);
                    }
            );
        }
    }

    // REG-283: was four "return false" defaults -- an answer ("no duplicate", "no conflict", "not
    // found") given without looking anything up. A missing lookup is now a refusal.
    private static final Lookups NOT_WIRED = Lookups.unavailable("no lookup of this kind is wired into this invariant engine");
    private static final UniqueValueChecker NO_UNIQUE_CHECKER = NOT_WIRED.unique();
    private static final CompoundUniqueValueChecker NO_COMPOUND_UNIQUE_CHECKER = NOT_WIRED.compoundUnique();
    private static final ConflictChecker NO_CONFLICT_CHECKER = NOT_WIRED.conflict();
    private static final ScopeChecker NO_SCOPE_CHECKER = NOT_WIRED.scope();
    private static final ComputedExpression.FunctionRegistry STDLIB =
            com.npdev.dsl.v1.expr.StdlibFunctions.registry();

    private final Map<String, EntityRules> rulesByEntity;
    private final UniqueValueChecker uniqueValueChecker;
    private final CompoundUniqueValueChecker compoundUniqueValueChecker;
    private final ConflictChecker conflictChecker;
    private final ScopeChecker scopeChecker;
    /** Set by {@link #fromCompiledModel}: the fields' labels, to word a refusal for a person. */
    private CompiledModel wordingModel;
    /** Set by {@link #withLookups}/{@link #withReferencedRows}; null = a {@code parentField} rule is uncheckable. */
    private RuntimeInvariantEngineFactory.ReferencedRowLookup referencedRows;

    public CelInvariantEngine() {
        this(Collections.emptyMap(), NO_UNIQUE_CHECKER, NO_CONFLICT_CHECKER);
    }

    public CelInvariantEngine(Map<String, EntityRules> rulesByEntity) {
        this(rulesByEntity, NO_UNIQUE_CHECKER, NO_CONFLICT_CHECKER);
    }

    public CelInvariantEngine(Map<String, EntityRules> rulesByEntity, UniqueValueChecker uniqueValueChecker) {
        this(rulesByEntity, uniqueValueChecker, NO_CONFLICT_CHECKER);
    }

    public CelInvariantEngine(
            Map<String, EntityRules> rulesByEntity,
            UniqueValueChecker uniqueValueChecker,
            ConflictChecker conflictChecker
    ) {
        this(rulesByEntity, uniqueValueChecker, conflictChecker, NO_SCOPE_CHECKER);
    }

    public CelInvariantEngine(
            Map<String, EntityRules> rulesByEntity,
            UniqueValueChecker uniqueValueChecker,
            ConflictChecker conflictChecker,
            ScopeChecker scopeChecker
    ) {
        this(rulesByEntity, uniqueValueChecker, conflictChecker, scopeChecker, NO_COMPOUND_UNIQUE_CHECKER);
    }

    public CelInvariantEngine(
            Map<String, EntityRules> rulesByEntity,
            UniqueValueChecker uniqueValueChecker,
            ConflictChecker conflictChecker,
            ScopeChecker scopeChecker,
            CompoundUniqueValueChecker compoundUniqueValueChecker
    ) {
        Objects.requireNonNull(rulesByEntity, "rulesByEntity");
        this.uniqueValueChecker = uniqueValueChecker == null ? NO_UNIQUE_CHECKER : uniqueValueChecker;
        this.conflictChecker = conflictChecker == null ? NO_CONFLICT_CHECKER : conflictChecker;
        this.scopeChecker = scopeChecker == null ? NO_SCOPE_CHECKER : scopeChecker;
        this.compoundUniqueValueChecker = compoundUniqueValueChecker == null ? NO_COMPOUND_UNIQUE_CHECKER : compoundUniqueValueChecker;

        Map<String, EntityRules> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, EntityRules> e : rulesByEntity.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            normalized.put(normalize(e.getKey()), e.getValue());
        }
        this.rulesByEntity = Collections.unmodifiableMap(normalized);
    }

    public static CelInvariantEngine fromCompiledModel(CompiledModel model) {
        return fromCompiledModel(model, NO_UNIQUE_CHECKER, NO_CONFLICT_CHECKER);
    }

    public static CelInvariantEngine fromCompiledModel(CompiledModel model, UniqueValueChecker uniqueValueChecker) {
        return fromCompiledModel(model, uniqueValueChecker, NO_CONFLICT_CHECKER);
    }

    public static CelInvariantEngine fromCompiledModel(
            CompiledModel model,
            UniqueValueChecker uniqueValueChecker,
            ConflictChecker conflictChecker
    ) {
        return fromCompiledModel(model, uniqueValueChecker, conflictChecker, NO_SCOPE_CHECKER);
    }

    public static CelInvariantEngine fromCompiledModel(
            CompiledModel model,
            UniqueValueChecker uniqueValueChecker,
            ConflictChecker conflictChecker,
            ScopeChecker scopeChecker
    ) {
        return fromCompiledModel(model, uniqueValueChecker, conflictChecker, scopeChecker, NO_COMPOUND_UNIQUE_CHECKER);
    }

    public static CelInvariantEngine fromCompiledModel(
            CompiledModel model,
            UniqueValueChecker uniqueValueChecker,
            ConflictChecker conflictChecker,
            ScopeChecker scopeChecker,
            CompoundUniqueValueChecker compoundUniqueValueChecker
    ) {
        Objects.requireNonNull(model, "model");

        Map<String, EntityRules> rules = new LinkedHashMap<>();
        for (CompiledConcept entity : model.getConcepts()) {
            rules.put(entity.getName(), EntityRules.fromCompiledConcept(entity));
        }

        CelInvariantEngine engine =
                new CelInvariantEngine(rules, uniqueValueChecker, conflictChecker, scopeChecker, compoundUniqueValueChecker);
        engine.wordingModel = model;
        return engine;
    }

    /**
     * REG-283: the same rules bound to other lookups -- no rule rebuild, so a caller that only learns
     * the tenant at evaluation time (the flow engine) can bind per request. A null component means
     * "not wired", which the engine reports as uncheckable.
     */
    public CelInvariantEngine withLookups(Lookups lookups) {
        Objects.requireNonNull(lookups, "lookups");
        CelInvariantEngine bound = new CelInvariantEngine(
                rulesByEntity, lookups.unique(), lookups.conflict(), lookups.scope(), lookups.compoundUnique());
        bound.wordingModel = wordingModel;
        bound.referencedRows = lookups.referenced();
        return bound;
    }

    /** B33: the same engine, reading the record a reference field names for {@code parentField} with {@code rows}. */
    public CelInvariantEngine withReferencedRows(RuntimeInvariantEngineFactory.ReferencedRowLookup rows) {
        CelInvariantEngine bound = new CelInvariantEngine(
                rulesByEntity, uniqueValueChecker, conflictChecker, scopeChecker, compoundUniqueValueChecker);
        bound.wordingModel = wordingModel;
        bound.referencedRows = rows;
        return bound;
    }

    private UserScopedExpressions.ParentFields referencedFields(String entityName) {
        return UserScopedExpressions.referencedFields(
                entityName,
                referenceField -> referenceTarget(entityName, referenceField),
                (target, id) -> {
                    if (referencedRows == null) {
                        throw new LookupUnavailableException(
                                "referencedRecord", "no lookup of referenced records is wired into this invariant engine");
                    }
                    return referencedRows.find(target, id);
                });
    }

    private Optional<String> referenceTarget(String entityName, String referenceField) {
        CompiledModel model = wordingModel;
        if (model == null) {
            throw new LookupUnavailableException(
                    "referencedRecord", "this invariant engine has no model to resolve references with");
        }
        for (CompiledConcept concept : model.getConcepts()) {
            if (!normalize(concept.getName()).equals(normalize(entityName))) {
                continue;
            }
            for (CompiledField field : concept.getFields()) {
                if (field.getName().equalsIgnoreCase(referenceField)) {
                    var semantics = field.getReferenceSemantics();
                    String target = semantics != null && semantics.getTarget() != null && !semantics.getTarget().isBlank()
                            ? semantics.getTarget() : field.getReferenceTarget();
                    return Optional.ofNullable(target).filter(name -> !name.isBlank());
                }
            }
        }
        return Optional.empty();
    }

    @Override
    public List<String> evaluate(String entityName, Object payload) {
        if (entityName == null || entityName.isBlank()) {
            return List.of("Invariant evaluation requires a non-blank entity name");
        }

        EntityRules rules = rulesByEntity.get(normalize(entityName));
        if (rules == null) {
            // REG-283 (c): same answer the request overload gives, not "no violations".
            return List.of("Unknown concept for invariant evaluation: " + entityName);
        }

        if (payload == null) {
            return List.of("Entity " + entityName + ": payload is null");
        }

        List<String> violations = new ArrayList<>();

        for (String invariantRef : rules.orderedRefs()) {
            RuleEvaluationResult ruleResult = evaluateRule(entityName, payload, invariantRef, rules, Map.of());
            if (!ruleResult.ok()) {
                violations.add(ruleResult.message());
            }
        }

        return violations;
    }

    @Override
    public List<Violation> evaluate(List<String> invariants, EvaluationContext context) {
        InvariantEvaluationResult result = evaluate(new InvariantEvaluationRequest(
                context.entityName(),
                context.payload(),
                invariants,
                new EvaluationMetadata(
                        context.flowName(),
                        "<batch-step>",
                        0,
                        context.checkpoint(),
                        null
                ),
                context.state()
        ));
        return result.violations();
    }

    @Override
    public InvariantEvaluationResult evaluate(InvariantEvaluationRequest request) {
        EntityRules rules = rulesByEntity.get(normalize(request.conceptName()));
        if (rules == null) {
            List<Violation> violations = request.invariantRefs().stream()
                    .map(invariantRef -> new Violation(
                            "INVARIANT_REF_UNKNOWN",
                            "Unknown concept for invariant evaluation: " + request.conceptName(),
                            invariantRef,
                            request.conceptName(),
                            request.metadata().flowName(),
                            request.metadata().stepName(),
                            request.metadata().stepIndex(),
                            Map.of("knownConcepts", rulesByEntity.keySet())
                    ))
                    .toList();
            return new InvariantEvaluationResult(violations);
        }

        List<Violation> violations = new ArrayList<>();
        for (String invariantRef : request.invariantRefs()) {
            RuleEvaluationResult ruleResult = evaluateRule(
                    request.conceptName(),
                    request.payload(),
                    invariantRef,
                    rules,
                    request.state()
            );
            if (!ruleResult.ok()) {
                violations.add(new Violation(
                        ruleResult.code(),
                        ruleResult.message(),
                        invariantRef,
                        request.conceptName(),
                        request.metadata().flowName(),
                        request.metadata().stepName(),
                        request.metadata().stepIndex(),
                        ruleResult.details()
                ));
            }
        }
        return new InvariantEvaluationResult(violations);
    }

    /**
     * R4.4 (Roadmap Wave 1 2026-08-19): evaluates a declared aggregate's {@code invariants[]}
     * against its draft tree -- root fields bound directly by name, plus each declared collection
     * bound by name to its list of row maps, exactly the shape {@code AggregateRuntime}'s
     * {@code rootDraft}/reloaded tree already uses for {@code onValidate}/{@code onCommit}. Reuses
     * the same {@link ComputedExpression} grammar and function registry (all/exists/uniqueBy/
     * matches, plus {@code sum} above) concept-level invariant expressions already get -- no
     * separate evaluator. Returns one {@link InvariantEngine.Violation} per failed invariant, in
     * declaration order, with {@code invariantRef} set to the invariant's own {@code name} so a
     * caller can name the failing rule; an empty result means every invariant passed.
     *
     * @throws NullPointerException if {@code aggregate} is null
     */
    /**
     * R4.4: the port-shaped entry point {@code AggregateRuntime} actually calls. Same evaluation as
     * the {@link CompiledAggregate} overload below -- that one is the convenience for a caller that
     * already holds the compiled type; this one keeps DSL types out of the kernel port.
     */
    @Override
    public List<InvariantEngine.Violation> evaluateAggregateInvariants(
            String aggregateName,
            String rootConcept,
            List<InvariantEngine.AggregateInvariantSpec> invariants,
            Map<String, Object> draftTree
    ) {
        if (invariants == null || invariants.isEmpty()) {
            return List.of();
        }
        Map<String, Object> tree = draftTree == null ? Map.of() : draftTree;
        List<InvariantEngine.Violation> violations = new ArrayList<>();
        for (InvariantEngine.AggregateInvariantSpec invariant : invariants) {
            ExpressionResult result;
            try {
                result = evaluateExpression(tree, invariant.expression(), Map.of());
            } catch (LookupUnavailableException unavailable) {
                violations.add(new InvariantEngine.Violation(
                        "INVARIANT_UNCHECKABLE",
                        "Aggregate " + aggregateName + " invariant '" + invariant.name() + "' cannot be checked -- its "
                                + unavailable.lookup() + " lookup is unavailable: " + unavailable.getMessage(),
                        invariant.name(),
                        rootConcept,
                        null,
                        null,
                        null,
                        Map.of("missingLookup", unavailable.lookup())
                ));
                continue;
            }
            if (result.ok()) {
                continue;
            }
            String detail = result.details();
            String message = invariant.message() != null
                    ? invariant.message()
                    : "Aggregate " + aggregateName + " invariant '" + invariant.name() + "' violated"
                            + (detail == null || detail.isBlank() ? "" : ": " + detail);
            violations.add(new InvariantEngine.Violation(
                    "AGGREGATE_INVARIANT_FAIL",
                    message,
                    invariant.name(),
                    rootConcept,
                    null,
                    null,
                    null,
                    result.fieldPath() == null ? Map.of() : Map.of("fieldPath", result.fieldPath())
            ));
        }
        return List.copyOf(violations);
    }

    public List<InvariantEngine.Violation> evaluateAggregateInvariants(
            CompiledAggregate aggregate, Map<String, Object> draftTree) {
        Objects.requireNonNull(aggregate, "aggregate");
        Map<String, Object> tree = draftTree == null ? Map.of() : draftTree;
        List<InvariantEngine.Violation> violations = new ArrayList<>();
        for (CompiledAggregateInvariant invariant : aggregate.invariants()) {
            if (invariant.expression() == null) {
                // Compile-time validation (AggregateValidation) requires a non-blank expression;
                // this branch is a defensive no-op for a hand-built CompiledAggregate that skipped it.
                continue;
            }
            String ruleName = invariant.name() == null ? "<unnamed>" : invariant.name();
            ExpressionResult result;
            try {
                result = evaluateExpression(tree, invariant.expression(), Map.of());
            } catch (LookupUnavailableException unavailable) {
                violations.add(new InvariantEngine.Violation(
                        "INVARIANT_UNCHECKABLE",
                        "Aggregate " + aggregate.name() + " invariant '" + ruleName + "' cannot be checked -- its "
                                + unavailable.lookup() + " lookup is unavailable: " + unavailable.getMessage(),
                        ruleName,
                        aggregate.root(),
                        null,
                        null,
                        null,
                        Map.of("missingLookup", unavailable.lookup())
                ));
                continue;
            }
            if (result.ok()) {
                continue;
            }
            String detail = result.details();
            String message = invariant.message() != null
                    ? invariant.message()
                    : "Aggregate " + aggregate.name() + " invariant '" + ruleName + "' violated"
                            + (detail == null || detail.isBlank() ? "" : ": " + detail);
            violations.add(new InvariantEngine.Violation(
                    "AGGREGATE_INVARIANT_FAIL",
                    message,
                    ruleName,
                    aggregate.root(),
                    null,
                    null,
                    null,
                    result.fieldPath() == null ? Map.of() : Map.of("fieldPath", result.fieldPath())
            ));
        }
        return List.copyOf(violations);
    }

    /**
     * R4.4: the one-call convenience the aggregate commit's pre-commit slot needs --
     * {@code AggregateRuntime.commitInternal} already runs a declared {@code onValidate} procedure
     * here, BEFORE the root upsert (and every recursive child upsert), throwing
     * {@code IllegalStateException} naming what failed on a non-ok result; {@code
     * AggregateApiController} already catches that exact exception type and surfaces its message
     * as the commit API's error response. This method throws the SAME exception type/shape (naming
     * every failing invariant, not just the first) so wiring it into that slot is a one-line
     * addition beside the existing onValidate call, reusing the atomicity {@code AggregateRuntime}'s
     * own {@code TransactionTemplate} already provides for that slot (throwing before any write is
     * attempted means there is nothing to roll back). Returns normally when every invariant passes.
     *
     * @throws IllegalStateException naming every failing rule, if any invariant is violated
     */
    public void assertAggregateInvariants(CompiledAggregate aggregate, Map<String, Object> draftTree) {
        List<InvariantEngine.Violation> violations = evaluateAggregateInvariants(aggregate, draftTree);
        if (violations.isEmpty()) {
            return;
        }
        StringBuilder names = new StringBuilder();
        StringBuilder details = new StringBuilder();
        for (InvariantEngine.Violation violation : violations) {
            if (names.length() > 0) {
                names.append(", ");
                details.append("; ");
            }
            names.append(violation.invariantRef());
            details.append(violation.message());
        }
        throw new IllegalStateException(
                "Aggregate " + aggregate.name() + " invariant(s) violated: " + names + " -- " + details);
    }

    public record EntityRules(
            Set<String> requiredFields,
            Set<String> uniqueFields,
            List<String> expressions,
            Map<String, InvariantRule> rulesByRef,
            List<String> orderedRefs
    ) {
        public EntityRules(Set<String> requiredFields, Set<String> uniqueFields) {
            this(requiredFields, uniqueFields, List.of());
        }

        public EntityRules(Set<String> requiredFields, Set<String> uniqueFields, List<String> expressions) {
            this(
                    requiredFields,
                    uniqueFields,
                    expressions,
                    buildRulesByRef(requiredFields, uniqueFields, expressions),
                    buildOrderedRefs(requiredFields, uniqueFields, expressions)
            );
        }

        public EntityRules {
            requiredFields = immutableCopy(requiredFields);
            uniqueFields = immutableCopy(uniqueFields);
            expressions = immutableExpressionCopy(expressions);
            rulesByRef = immutableRulesMap(rulesByRef);
            orderedRefs = orderedRefs == null ? List.copyOf(rulesByRef.keySet()) : List.copyOf(orderedRefs);
        }

        public static EntityRules fromCompiledConcept(CompiledConcept entity) {
            Map<String, InvariantRule> compiledRules = new LinkedHashMap<>();
            List<String> orderedRefs = new ArrayList<>();
            Set<String> requiredFields = new LinkedHashSet<>();
            Set<String> uniqueFields = new LinkedHashSet<>();
            List<String> expressions = new ArrayList<>();

            if (entity.getInvariants() != null && !entity.getInvariants().isEmpty()) {
                for (CompiledInvariant invariant : entity.getInvariants()) {
                    if (invariant == null || invariant.getRef() == null || invariant.getRef().isBlank()) {
                        continue;
                    }
                    String type = invariant.getType() == null ? "" : invariant.getType().trim().toLowerCase(Locale.ROOT);
                    String normalizedRef = normalize(invariant.getRef());
                    compiledRules.put(normalizedRef,
                            new InvariantRule(type, invariant.getField(), invariant.getExpression(), invariant.getFields()));
                    orderedRefs.add(invariant.getRef());

                    if ("required".equals(type) && invariant.getField() != null && !invariant.getField().isBlank()) {
                        requiredFields.add(invariant.getField());
                    } else if ("unique".equals(type)
                            && invariant.getFields() != null
                            && invariant.getFields().size() == 1) {
                        // LIFT-UNIQUE-P3: compound (2+ field) unique invariants stay out of this
                        // single-field set and are enforced via evaluateCompoundUniqueRule instead.
                        uniqueFields.add(invariant.getFields().get(0));
                    } else if ("expression".equals(type)
                            && invariant.getExpression() != null
                            && !invariant.getExpression().isBlank()) {
                        expressions.add(invariant.getExpression().trim());
                    }
                }
            }

            if (compiledRules.isEmpty()) {
                for (CompiledField field : entity.getFields()) {
                    if (field.isRequired()) requiredFields.add(field.getName());
                    if (field.isUnique()) uniqueFields.add(field.getName());
                }
                expressions.addAll(entity.getExpressionInvariants());
                return new EntityRules(requiredFields, uniqueFields, expressions);
            }
            return new EntityRules(requiredFields, uniqueFields, expressions, compiledRules, orderedRefs);
        }

        private static Set<String> immutableCopy(Collection<String> values) {
            if (values == null || values.isEmpty()) {
                return Collections.emptySet();
            }

            Set<String> copy = new LinkedHashSet<>();
            for (String value : values) {
                if (value != null && !value.isBlank()) {
                    copy.add(value);
                }
            }
            return Collections.unmodifiableSet(copy);
        }

        private static List<String> immutableExpressionCopy(Collection<String> values) {
            if (values == null || values.isEmpty()) {
                return List.of();
            }
            List<String> out = new ArrayList<>();
            for (String value : values) {
                if (value != null && !value.isBlank()) {
                    out.add(value.trim());
                }
            }
            return Collections.unmodifiableList(out);
        }

        private static Map<String, InvariantRule> immutableRulesMap(Map<String, InvariantRule> values) {
            if (values == null || values.isEmpty()) {
                return Map.of();
            }
            return Collections.unmodifiableMap(new LinkedHashMap<>(values));
        }

        private static Map<String, InvariantRule> buildRulesByRef(
                Set<String> requiredFields,
                Set<String> uniqueFields,
                List<String> expressions
        ) {
            Map<String, InvariantRule> rules = new LinkedHashMap<>();
            for (String field : requiredFields) {
                rules.put(normalize("required(" + field + ")"), new InvariantRule("required", field, null));
            }
            for (String field : uniqueFields) {
                rules.put(normalize("unique(" + field + ")"), new InvariantRule("unique", field, null));
            }
            for (String expression : expressions) {
                rules.put(normalize(expression), new InvariantRule("expression", null, expression));
            }
            return rules;
        }

        private static List<String> buildOrderedRefs(
                Set<String> requiredFields,
                Set<String> uniqueFields,
                List<String> expressions
        ) {
            List<String> refs = new ArrayList<>();
            for (String field : requiredFields) {
                refs.add("required(" + field + ")");
            }
            for (String field : uniqueFields) {
                refs.add("unique(" + field + ")");
            }
            refs.addAll(expressions);
            return Collections.unmodifiableList(refs);
        }
    }

    private static String normalize(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).trim();
    }

    private RuleEvaluationResult evaluateRule(
            String entityName,
            Object payload,
            String invariantRef,
            EntityRules rules,
            Map<String, Object> state
    ) {
        if (payload == null) {
            return RuleEvaluationResult.fail(
                    "INVARIANT_FAIL",
                    "Entity " + entityName + ": payload is null",
                    Map.of()
            );
        }

        InvariantRule rule = rules.rulesByRef().get(normalize(invariantRef));
        if (rule == null) {
            return RuleEvaluationResult.fail(
                    "INVARIANT_UNKNOWN_REF",
                    "Entity " + entityName + ": unknown invariant ref '" + invariantRef + "'",
                    Map.of("knownInvariantRefs", rules.orderedRefs())
            );
        }

        try {
            return switch (rule.type()) {
                case "required" -> evaluateRequiredRule(entityName, payload, invariantRef, rule.field());
                case "unique" -> rule.fields().size() > 1
                        ? evaluateCompoundUniqueRule(entityName, payload, invariantRef, rule.fields())
                        : evaluateUniqueRule(entityName, payload, invariantRef, rule.field());
                case "expression" -> evaluateExpressionRule(entityName, payload, invariantRef, rule.expression(), state);
                default -> RuleEvaluationResult.fail(
                        "INVARIANT_UNKNOWN_REF",
                        "Entity " + entityName + ": unsupported invariant type '" + rule.type()
                                + "' for ref '" + invariantRef + "'",
                        Map.of()
                );
            };
        } catch (LookupUnavailableException unavailable) {
            return RuleEvaluationResult.fail(
                    "INVARIANT_UNCHECKABLE",
                    "Entity " + entityName + ": invariant '" + invariantRef + "' cannot be checked -- its "
                            + unavailable.lookup() + " lookup is unavailable: " + unavailable.getMessage(),
                    Map.of(
                            "invariantRef", invariantRef,
                            "missingLookup", unavailable.lookup(),
                            "violationKind", "uncheckable"
                    )
            );
        }
    }

    private RuleEvaluationResult evaluateRequiredRule(
            String entityName,
            Object payload,
            String invariantRef,
            String field
    ) {
        Object value = readFieldValue(payload, field);
        if (!isMissing(value)) {
            return RuleEvaluationResult.success();
        }
        return RuleEvaluationResult.fail(
                "INVARIANT_FAIL",
                "Entity " + entityName + ": required field '" + field
                        + "' is missing (ref=" + invariantRef + ")",
                Map.of(
                        "field", field,
                        "fieldPath", field,
                        "invariantRef", invariantRef,
                        "violationKind", "required"
                )
        );
    }

    private RuleEvaluationResult evaluateUniqueRule(
            String entityName,
            Object payload,
            String invariantRef,
            String field
    ) {
        Object value = readFieldValue(payload, field);
        if (isMissing(value)) {
            return RuleEvaluationResult.success();
        }
        if (!uniqueValueChecker.exists(entityName, field, value, payload)) {
            return RuleEvaluationResult.success();
        }
        return RuleEvaluationResult.fail(
                "INVARIANT_FAIL",
                "Entity " + entityName + ": unique constraint violated for field '" + field
                        + "' (ref=" + invariantRef + ")",
                Map.of(
                        "field", field,
                        "fieldPath", field,
                        "value", value,
                        "invariantRef", invariantRef,
                        "violationKind", "unique"
                )
        );
    }

    /** LIFT-UNIQUE-P3: compound (2+ field) unique invariant. Mirrors evaluateUniqueRule's
     * "missing value -> success" leniency: if any field in the group is absent, the group can't
     * collide yet, so the check is skipped (consistent with the single-field behavior above). */
    private RuleEvaluationResult evaluateCompoundUniqueRule(
            String entityName,
            Object payload,
            String invariantRef,
            List<String> fields
    ) {
        List<Object> values = new ArrayList<>(fields.size());
        for (String field : fields) {
            Object value = readFieldValue(payload, field);
            if (isMissing(value)) {
                return RuleEvaluationResult.success();
            }
            values.add(value);
        }
        if (!compoundUniqueValueChecker.exists(entityName, fields, values, payload)) {
            return RuleEvaluationResult.success();
        }
        String fieldList = String.join(", ", fields);
        return RuleEvaluationResult.fail(
                "INVARIANT_FAIL",
                "Entity " + entityName + ": unique constraint violated for fields (" + fieldList
                        + ") (ref=" + invariantRef + ")",
                Map.of(
                        "fields", fields,
                        "fieldPath", fieldList,
                        "values", values,
                        "invariantRef", invariantRef,
                        "violationKind", "unique"
                )
        );
    }

    private RuleEvaluationResult evaluateExpressionRule(
            String entityName,
            Object payload,
            String invariantRef,
            String expression,
            Map<String, Object> state
    ) {
        ExpressionResult expressionResult = evaluateExpression(entityName, payload, expression, state);
        if (expressionResult.ok()) {
            return RuleEvaluationResult.success();
        }

        String details = expressionResult.details();
        ScopeExistsInvocation scopeInvocation = parseScopeExistsInvocation(expression);
        String message;
        if (ALREADY_RESERVED.equals(details)) {
            message = reservedSentence(entityName, expressionResult.fieldPath());
        } else {
            message = plainSentence(entityName, expression, scopeInvocation);
            if (message == null) {
                message = "Entity " + entityName + ": expression invariant failed: " + expression
                        + " (ref=" + invariantRef + ")";
                if (details != null && !details.isBlank()) {
                    message += " (" + details + ")";
                }
            }
        }

        Map<String, Object> detailMap = new LinkedHashMap<>();
        detailMap.put("expression", expression);
        if (details != null && !details.isBlank()) {
            detailMap.put("reason", details);
        }
        detailMap.put("invariantRef", invariantRef);
        detailMap.put("violationKind", "expression");
        if (expressionResult.fieldPath() != null && !expressionResult.fieldPath().isBlank()) {
            detailMap.put("fieldPath", expressionResult.fieldPath());
        }
        if (scopeInvocation != null) {
            detailMap.put("scopeConcept", scopeInvocation.conceptName());
            detailMap.put("scopeFieldPath", scopeInvocation.fieldPath());
            if (scopeInvocation.valuePath() != null && !scopeInvocation.valuePath().isBlank()) {
                detailMap.put("scopeValuePath", scopeInvocation.valuePath());
            }
        }

        return RuleEvaluationResult.fail("INVARIANT_FAIL", message, detailMap);
    }

    /** The {@code conflicts()} refusal in the person's words; English without a model or a field to name. */
    private String reservedSentence(String entityName, String fieldPath) {
        CompiledModel model = wordingModel;
        if (model != null && fieldPath != null) {
            for (CompiledConcept concept : model.getConcepts()) {
                if (normalize(concept.getName()).equals(normalize(entityName))) {
                    return RuleRefusalText.alreadyReserved(model.getSettings(), concept, List.of(fieldPath),
                            RequestLocale.chosen(model.getSettings()));
                }
            }
        }
        return ALREADY_RESERVED;
    }

    /** The refusal in the person's words; null when this engine has no model to take the labels from. */
    private String plainSentence(String entityName, String expression, ScopeExistsInvocation scope) {
        CompiledModel model = wordingModel;
        if (model == null) {
            return null;
        }
        for (CompiledConcept concept : model.getConcepts()) {
            if (normalize(concept.getName()).equals(normalize(entityName))) {
                // scope.exists(Other, field, mine): only "mine" is a field of this record.
                String read = scope != null && scope.valuePath() != null && !scope.valuePath().isBlank()
                        ? scope.valuePath()
                        : expression;
                return RuleRefusalText.refused(model.getSettings(), concept,
                        RuleRefusalText.fieldsNamedBy(concept, read), RequestLocale.chosen(model.getSettings()));
            }
        }
        return null;
    }

    private static boolean isMissing(Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof String s) {
            return s.isBlank();
        }
        return false;
    }

    private static Object readFieldValue(Object payload, String fieldPath) {
        if (payload == null || fieldPath == null || fieldPath.isBlank()) {
            return null;
        }

        List<Object> resolved = resolvePathValues(payload, fieldPath.trim());
        if (!resolved.isEmpty()) {
            return resolved.get(0);
        }
        return null;
    }

    private static List<Object> resolvePathValues(Object payload, String fieldPath) {
        if (payload == null || fieldPath == null || fieldPath.isBlank()) {
            return List.of();
        }

        List<String> segments = splitPath(fieldPath.trim());
        if (segments.isEmpty()) {
            return List.of();
        }

        List<Object> current = new ArrayList<>();
        current.add(payload);

        for (String rawSegment : segments) {
            if (current.isEmpty()) {
                return List.of();
            }

            boolean wildcard = rawSegment.endsWith("[*]");
            String segment = wildcard
                    ? rawSegment.substring(0, rawSegment.length() - 3)
                    : rawSegment;

            List<Object> next = new ArrayList<>();
            for (Object candidate : current) {
                Object resolved = readSimpleFieldValue(candidate, segment);
                if (wildcard) {
                    Iterable<?> iterable = toIterable(resolved);
                    if (iterable == null) {
                        continue;
                    }
                    for (Object item : iterable) {
                        next.add(item);
                    }
                } else if (resolved != null) {
                    next.add(resolved);
                }
            }
            current = next;
        }

        return current;
    }

    private static List<String> splitPath(String path) {
        if (path == null || path.isBlank()) {
            return List.of();
        }
        String[] tokens = path.split("\\.");
        List<String> out = new ArrayList<>(tokens.length);
        for (String token : tokens) {
            if (token != null && !token.isBlank()) {
                out.add(token.trim());
            }
        }
        return out;
    }

    private static Object readSimpleFieldValue(Object payload, String fieldName) {
        if (payload == null || fieldName == null || fieldName.isBlank()) {
            return null;
        }

        if (payload instanceof Map<?, ?> map) {
            Object direct = map.get(fieldName);
            if (direct != null || map.containsKey(fieldName)) {
                return direct;
            }

            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (e.getKey() instanceof String key && key.equalsIgnoreCase(fieldName)) {
                    return e.getValue();
                }
            }
            return null;
        }

        ValueResult getterValue = readByGetter(payload, fieldName);
        if (getterValue.found()) {
            return getterValue.value();
        }

        ValueResult fieldValue = readByField(payload, fieldName);
        if (fieldValue.found()) {
            return fieldValue.value();
        }

        return null;
    }

    private static ValueResult readByGetter(Object payload, String fieldName) {
        if (payload == null || fieldName == null || fieldName.isBlank()) {
            return ValueResult.notFound();
        }
        String suffix = Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
        String[] candidates = new String[] { "get" + suffix, "is" + suffix };

        for (String methodName : candidates) {
            try {
                Method m = payload.getClass().getMethod(methodName);
                return new ValueResult(true, m.invoke(payload));
            } catch (ReflectiveOperationException ignored) {
                // Try next candidate.
            }
        }
        return ValueResult.notFound();
    }

    private static ValueResult readByField(Object payload, String fieldName) {
        if (payload == null || fieldName == null || fieldName.isBlank()) {
            return ValueResult.notFound();
        }
        Class<?> type = payload.getClass();
        while (type != null && type != Object.class) {
            for (Field f : type.getDeclaredFields()) {
                if (f.getName().equalsIgnoreCase(fieldName)) {
                    try {
                        f.setAccessible(true);
                        return new ValueResult(true, f.get(payload));
                    } catch (ReflectiveOperationException ignored) {
                        return ValueResult.notFound();
                    }
                }
            }
            type = type.getSuperclass();
        }
        return ValueResult.notFound();
    }

    private record ValueResult(boolean found, Object value) {
        static ValueResult notFound() {
            return new ValueResult(false, null);
        }
    }

    /**
     * Adapts an arbitrary payload (Map or POJO) to the {@code Map<String,Object>} scope
     * {@link ComputedExpression} expects, resolving every lookup through {@link #readFieldValue}
     * so dotted/case-insensitive/reflection field resolution stays identical to the legacy
     * matcher's behavior. Only {@code get}/{@code containsKey} are exercised by ComputedExpression.
     */
    private static final class FieldPathScope extends AbstractMap<String, Object> {
        private final Object payload;

        FieldPathScope(Object payload) {
            this.payload = payload;
        }

        @Override
        public Object get(Object key) {
            return key instanceof String fieldPath ? readFieldValue(payload, fieldPath) : null;
        }

        @Override
        public boolean containsKey(Object key) {
            return true;
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            return Collections.emptySet();
        }
    }

    /** LNCH-15: a function's own natural failure detail, recorded so it survives being wrapped
     * by {@code !}/{@code &&}/{@code ||} on the way back up to {@link #evaluateExpression} --
     * see {@link #buildFunctionRegistry}. */
    private record FailureHint(String details, String fieldPath) {
    }

    /**
     * LNCH-15: the {@code matches}/{@code uniqueBy}/{@code all}/{@code exists}/{@code conflicts}/
     * {@code overlapsProvider}/{@code scope.exists} forms as {@link ComputedExpression.ExprFunction}s,
     * reusing this class's existing field-resolution/collection helpers so evaluation semantics
     * (dotted paths, case-insensitive/reflection field lookup, {@code [*]}-style fieldPath
     * reporting) stay identical to the legacy regex matcher they replace. Each function returns
     * its ordinary boolean result (so {@code !}/{@code &&}/{@code ||} compose correctly) and,
     * only on the branch where IT would explain an overall {@code false}, records a
     * {@link FailureHint} into {@code hintRef} -- {@link #evaluateExpression} consults it after
     * a false top-level result instead of falling back to the generic message.
     */
    ComputedExpression.FunctionRegistry buildFunctionRegistry(
            Object payload,
            Map<String, Object> state,
            java.util.concurrent.atomic.AtomicReference<FailureHint> hintRef
    ) {
        Map<String, ComputedExpression.ExprFunction> functions = new LinkedHashMap<>();

        functions.put("matches", (args, vars) -> {
            String fieldPath = args.get(0).describeFieldPath();
            Object value = args.get(0).eval(vars);
            String regex = String.valueOf(args.get(1).eval(vars));
            if (!(value instanceof String strVal)) {
                hintRef.set(new FailureHint("field '" + fieldPath + "' is not a string", fieldPath));
                return false;
            }
            if (regex == null || regex.isBlank()) {
                hintRef.set(new FailureHint("regex is blank", fieldPath));
                return false;
            }
            boolean ok = strVal.matches(regex);
            if (!ok) {
                hintRef.set(new FailureHint("regex mismatch on field '" + fieldPath + "'", fieldPath));
            }
            return ok;
        });

        functions.put("uniqueBy", (args, vars) -> {
            String collectionFieldPath = args.get(0).describeFieldPath();
            Object collectionValue = args.get(0).eval(vars);
            if (collectionValue == null) {
                return true;
            }
            String keyFieldName = args.get(1).describeFieldPath();
            if (keyFieldName == null) {
                keyFieldName = String.valueOf(args.get(1).eval(vars));
            }
            Iterable<?> iterable = toIterable(collectionValue);
            if (iterable == null) {
                hintRef.set(new FailureHint(
                        "field '" + collectionFieldPath + "' is not an array/collection", collectionFieldPath));
                return false;
            }
            Set<String> seen = new LinkedHashSet<>();
            for (Object item : iterable) {
                Object rawKey = readFieldValue(item, keyFieldName);
                if (rawKey == null) {
                    continue;
                }
                String normalizedKey = String.valueOf(rawKey).trim().toLowerCase(Locale.ROOT);
                if (normalizedKey.isBlank()) {
                    continue;
                }
                if (!seen.add(normalizedKey)) {
                    hintRef.set(new FailureHint(
                            "duplicate '" + keyFieldName + "' value '" + rawKey + "'",
                            collectionItemPath(collectionFieldPath, keyFieldName)));
                    return false;
                }
            }
            return true;
        });

        functions.put("all", (args, vars) -> evaluateQuantifier(args, vars, hintRef, true));
        functions.put("exists", (args, vars) -> evaluateQuantifier(args, vars, hintRef, false));

        // R4.4 (Roadmap Wave 1 2026-08-19): collection.sum(field) -- the aggregation an aggregate
        // invariant needs to express e.g. "lines.sum(qty) <= totalQty". Not boolean-shaped itself
        // (its result composes into a Binary comparison, e.g. <=, at the call site), so unlike
        // all/exists/uniqueBy it never sets a FailureHint on its own -- a false top-level result
        // built from it falls through to evaluateExpression's generic "expression evaluated to
        // false" message with the simple-comparison fieldPath heuristic. A null/missing collection
        // sums to zero (BigDecimal.ZERO), matching all()'s vacuous-true-on-empty convention rather
        // than throwing, so a not-yet-populated collection never crashes an otherwise-valid draft.
        functions.put("sum", (args, vars) -> {
            Object collectionValue = args.get(0).eval(vars);
            String fieldName = args.get(1).describeFieldPath();
            if (fieldName == null) {
                fieldName = String.valueOf(args.get(1).eval(vars));
            }
            Iterable<?> iterable = toIterable(collectionValue);
            if (iterable == null) {
                return BigDecimal.ZERO;
            }
            BigDecimal total = BigDecimal.ZERO;
            for (Object item : iterable) {
                Object value = readFieldValue(item, fieldName);
                total = total.add(toSummableDecimal(value));
            }
            return total;
        });

        ComputedExpression.ExprFunction conflictsFn = (args, vars) -> {
            // One resource field, or several ([nurseId, pharmacistId]): a value this row has in any of them must not
            // appear in any of them on an overlapping row, so each (field, value) pair is asked. Empty values ask nothing.
            List<ComputedExpression.Node> resources = args.get(0).listItems() == null
                    ? List.of(args.get(0))
                    : args.get(0).listItems();
            Map<String, Map.Entry<String, Object>> held = new LinkedHashMap<>();
            for (ComputedExpression.Node resource : resources) {
                Object value = resource.eval(vars);
                if (!isMissing(value)) {
                    held.putIfAbsent(String.valueOf(value).toLowerCase(Locale.ROOT),
                            Map.entry(String.valueOf(resource.describeFieldPath()), value));
                }
            }
            Object scheduledAt = args.get(1).eval(vars);
            Object durationMinutes = args.get(2).eval(vars);
            Object excludeId = args.size() > 3 ? args.get(3).eval(vars) : null;
            for (Map.Entry<String, Object> mine : held.values()) {
                for (ComputedExpression.Node theirs : resources) {
                    if (conflictChecker.conflicts(
                            theirs.describeFieldPath(), mine.getValue(),
                            args.get(1).describeFieldPath(), scheduledAt,
                            args.get(2).describeFieldPath(), durationMinutes,
                            excludeId, payload)) {
                        // The field of THIS row holding the taken value is the one the person has to change.
                        hintRef.set(new FailureHint(ALREADY_RESERVED, mine.getKey()));
                        return true;
                    }
                }
            }
            return false;
        };
        functions.put("conflicts", conflictsFn);
        functions.put("overlapsProvider", conflictsFn);

        functions.put("scope.exists", (args, vars) -> {
            String conceptName = String.valueOf(args.get(0).eval(vars));
            String fieldPath = String.valueOf(args.get(1).eval(vars));
            String valuePath = args.get(2).describeFieldPath();
            Object expectedValue = args.get(2).eval(vars);
            boolean exists = scopeChecker.exists(
                    conceptName, fieldPath, expectedValue, state == null ? Map.of() : state, payload);
            if (!exists) {
                String hintFieldPath = valuePath == null || valuePath.isBlank() ? fieldPath : valuePath;
                hintRef.set(new FailureHint("scope.exists did not find a matching entity", hintFieldPath));
            }
            return exists;
        });

        // REG-313 (b): today()/addDays/daysBetween -- the one shared implementation, no FailureHint (a
        // comparison around them carries its own generic message).
        for (String name : com.npdev.dsl.v1.expr.DateFunctions.NAMES) {
            functions.put(name, (args, vars) -> com.npdev.dsl.v1.expr.DateFunctions.apply(
                    name, args.stream().map(arg -> arg.eval(vars)).toList()));
        }

        // A rule the validator accepts is held: the standard library stands beside the forms above, which win.
        ComputedExpression.FunctionRegistry own = ComputedExpression.FunctionRegistry.of(functions);
        return name -> {
            ComputedExpression.ExprFunction function = own.lookup(name);
            return function != null ? function : STDLIB.lookup(name);
        };
    }

    /**
     * {@code collection.all(alias => predicate)} / {@code collection.exists(alias => predicate)}.
     * {@code all} over a null/missing collection is vacuously true (matches the legacy matcher);
     * {@code exists} requires a non-empty collection to ever succeed.
     */
    private static Object evaluateQuantifier(
            List<ComputedExpression.Node> args,
            Map<String, Object> vars,
            java.util.concurrent.atomic.AtomicReference<FailureHint> hintRef,
            boolean isAll
    ) {
        String collectionFieldPath = args.get(0).describeFieldPath();
        Object collectionValue = args.get(0).eval(vars);
        ComputedExpression.Node lambda = args.get(1);
        if (collectionValue == null) {
            if (isAll) {
                return true;
            }
            hintRef.set(new FailureHint(
                    "exists predicate requires a non-empty collection", collectionItemPath(collectionFieldPath, null)));
            return false;
        }
        Iterable<?> iterable = toIterable(collectionValue);
        if (iterable == null) {
            hintRef.set(new FailureHint(
                    "field '" + collectionFieldPath + "' is not an array/collection", collectionFieldPath));
            return false;
        }
        int count = 0;
        for (Object item : iterable) {
            count++;
            boolean itemPasses = Boolean.TRUE.equals(lambda.invokeLambda(item, vars));
            if (isAll && !itemPasses) {
                hintRef.set(new FailureHint(
                        "predicate failed for a collection item", collectionItemPath(collectionFieldPath, null)));
                return false;
            }
            if (!isAll && itemPasses) {
                return true;
            }
        }
        if (isAll) {
            return true;
        }
        String message = count == 0
                ? "exists predicate requires a non-empty collection"
                : "no collection item satisfied predicate";
        hintRef.set(new FailureHint(message, collectionItemPath(collectionFieldPath, null)));
        return false;
    }

    private ExpressionResult evaluateExpression(Object payload, String expression, Map<String, Object> state) {
        return evaluateExpression(null, payload, expression, state);
    }

    /** {@code entityName} = the concept whose row {@code payload} is; null (an aggregate draft) offers no parentField. */
    private ExpressionResult evaluateExpression(
            String entityName, Object payload, String expression, Map<String, Object> state) {
        if (expression == null || expression.isBlank()) {
            return ExpressionResult.failure("blank expression");
        }

        // LIFT-EXPR-P2/LNCH-15: try the unified ComputedExpression grammar (now extended with
        // function-call/lambda syntax, see buildFunctionRegistry) first. Only genuinely
        // unrecognized syntax falls through to the legacy matcher below, which stays in place as
        // a defensive safety net rather than being deleted outright.
        java.util.concurrent.atomic.AtomicReference<FailureHint> hintRef = new java.util.concurrent.atomic.AtomicReference<>();
        boolean readsReferenced = entityName != null && UserScopedExpressions.namesParentField(expression);
        try {
            ComputedExpression.FunctionRegistry functions = buildFunctionRegistry(payload, state, hintRef);
            if (readsReferenced) {
                ComputedExpression.FunctionRegistry base = functions;
                ComputedExpression.ExprFunction parentField =
                        UserScopedExpressions.parentFieldFunction(referencedFields(entityName));
                functions = name -> "parentField".equals(name) ? parentField : base.lookup(name);
            }
            boolean ok = ComputedExpression.evaluateBoolean(expression, new FieldPathScope(payload), functions);
            if (ok) {
                return ExpressionResult.success();
            }
            FailureHint hint = hintRef.get();
            if (hint != null) {
                return ExpressionResult.failure(hint.details(), hint.fieldPath());
            }
            // Best-effort fieldPath so simple "field op value" failures still attribute to a
            // field for UI highlighting, matching the legacy matcher's behavior for that shape.
            // Compound (&&/||/paren/!) expressions are new capability with no prior fieldPath
            // to preserve, so they report the expression with no single fieldPath.
            Matcher simpleComparison = COMPARISON_PATTERN.matcher(expression);
            String fieldPath = simpleComparison.matches() ? simpleComparison.group(1) : null;
            return ExpressionResult.failure("expression evaluated to false", fieldPath);
        } catch (ComputedExpression.ExpressionException legacySyntax) {
            // A referenced record that is not there fails the rule like any other false condition: the refusal does not
            // tell the two apart.
            return ExpressionResult.failure(
                    readsReferenced ? "expression evaluated to false" : "unsupported expression format");
        }
    }

    private static ScopeExistsInvocation parseScopeExistsInvocation(String expression) {
        if (expression == null) {
            return null;
        }
        String trimmed = expression.trim();
        boolean negated = false;
        if (trimmed.startsWith("!")) {
            negated = true;
            trimmed = trimmed.substring(1).trim();
        }

        String prefix = "scope.exists(";
        if (!trimmed.startsWith(prefix) || !trimmed.endsWith(")")) {
            return null;
        }
        String argsSection = trimmed.substring(prefix.length(), trimmed.length() - 1).trim();
        List<String> args = splitFunctionArguments(argsSection);
        if (args.size() != 3) {
            return null;
        }

        String conceptToken = args.get(0);
        String fieldToken = args.get(1);
        String valueToken = args.get(2);
        if (!isQuoted(conceptToken) || !isQuoted(fieldToken)) {
            return null;
        }

        String conceptName = unquote(conceptToken);
        String fieldPath = unquote(fieldToken);
        if (conceptName == null || conceptName.isBlank() || fieldPath == null || fieldPath.isBlank()) {
            return null;
        }

        String valuePath = null;
        Object literalValue = null;
        if (isScopeValuePathToken(valueToken)) {
            valuePath = valueToken.trim();
        } else {
            literalValue = parseLiteral(valueToken);
        }
        return new ScopeExistsInvocation(negated, conceptName.trim(), fieldPath.trim(), valuePath, literalValue);
    }

    private static List<String> splitFunctionArguments(String argsSection) {
        if (argsSection == null || argsSection.isBlank()) {
            return List.of();
        }
        List<String> args = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int idx = 0; idx < argsSection.length(); idx++) {
            char ch = argsSection.charAt(idx);
            if (quote == 0 && (ch == '"' || ch == '\'')) {
                quote = ch;
                current.append(ch);
                continue;
            }
            if (quote != 0 && ch == quote) {
                quote = 0;
                current.append(ch);
                continue;
            }
            if (quote == 0 && ch == ',') {
                String value = current.toString().trim();
                if (!value.isEmpty()) {
                    args.add(value);
                }
                current.setLength(0);
                continue;
            }
            current.append(ch);
        }

        String trailing = current.toString().trim();
        if (!trailing.isEmpty()) {
            args.add(trailing);
        }
        return args;
    }

    private static boolean isScopeValuePathToken(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String trimmed = value.trim();
        if (!isPathToken(trimmed) || isQuoted(trimmed)) {
            return false;
        }
        return !"true".equalsIgnoreCase(trimmed)
                && !"false".equalsIgnoreCase(trimmed)
                && !"null".equalsIgnoreCase(trimmed);
    }

    private static boolean isPathToken(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        return PATH_EXACT_PATTERN.matcher(value).matches();
    }

    private static String collectionItemPath(String collectionField, String itemField) {
        String base = collectionField == null ? "" : collectionField.trim();
        if (base.isBlank()) {
            return itemField == null ? null : itemField.trim();
        }
        if (!base.endsWith("[*]")) {
            base = base + "[*]";
        }
        if (itemField == null || itemField.isBlank()) {
            return base;
        }
        String suffix = itemField.trim();
        if (suffix.startsWith(".")) {
            suffix = suffix.substring(1);
        }
        return base + "." + suffix;
    }

    private static Iterable<?> toIterable(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Iterable<?> iterable) {
            return iterable;
        }
        if (value.getClass().isArray()) {
            List<Object> out = new ArrayList<>();
            int length = java.lang.reflect.Array.getLength(value);
            for (int idx = 0; idx < length; idx++) {
                out.add(java.lang.reflect.Array.get(value, idx));
            }
            return out;
        }
        return null;
    }

    /** R4.4: {@code sum()}'s per-item field coercion -- a null/blank/non-numeric item field
     *  contributes zero rather than throwing, so one malformed row doesn't crash the whole
     *  aggregate-invariant evaluation (the caller's other checks, e.g. an {@code all(...)} clause
     *  on the same collection, are what should flag a malformed row). */
    private static BigDecimal toSummableDecimal(Object value) {
        if (value instanceof BigDecimal bd) {
            return bd;
        }
        if (value instanceof Number n) {
            return new BigDecimal(n.toString());
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return new BigDecimal(s.trim());
            } catch (NumberFormatException ignored) {
                return BigDecimal.ZERO;
            }
        }
        return BigDecimal.ZERO;
    }

    private static Object parseLiteral(String literal) {
        if (literal == null) return null;
        String trimmed = literal.trim();
        if (trimmed.isEmpty()) return "";
        if ("null".equalsIgnoreCase(trimmed)) {
            return null;
        }
        if (isQuoted(trimmed)) {
            return unquote(trimmed);
        }
        if ("true".equalsIgnoreCase(trimmed) || "false".equalsIgnoreCase(trimmed)) {
            return Boolean.parseBoolean(trimmed);
        }
        try {
            return new BigDecimal(trimmed);
        } catch (NumberFormatException ignored) {
            return trimmed;
        }
    }

    private static boolean isQuoted(String value) {
        return (value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'"));
    }

    private static String unquote(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        if (trimmed.length() >= 2 && isQuoted(trimmed)) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    private record ExpressionResult(boolean ok, String details, String fieldPath) {
        static ExpressionResult success() {
            return new ExpressionResult(true, null, null);
        }

        static ExpressionResult failure(String details) {
            return new ExpressionResult(false, details, null);
        }

        static ExpressionResult failure(String details, String fieldPath) {
            return new ExpressionResult(false, details, fieldPath);
        }
    }

    private record RuleEvaluationResult(boolean ok, String code, String message, Map<String, Object> details) {
        private static RuleEvaluationResult success() {
            return new RuleEvaluationResult(true, null, null, Map.of());
        }

        private static RuleEvaluationResult fail(String code, String message, Map<String, Object> details) {
            return new RuleEvaluationResult(
                    false,
                    code == null || code.isBlank() ? "INVARIANT_FAIL" : code,
                    message,
                    details == null ? Map.of() : Map.copyOf(details)
            );
        }
    }

    private record ScopeExistsInvocation(
            boolean negated,
            String conceptName,
            String fieldPath,
            String valuePath,
            Object literalValue
    ) {
    }

    private record InvariantRule(String type, String field, String expression, List<String> fields) {
        private InvariantRule {
            fields = (fields == null || fields.isEmpty())
                    ? (field == null ? List.of() : List.of(field))
                    : List.copyOf(fields);
        }

        InvariantRule(String type, String field, String expression) {
            this(type, field, expression, null);
        }
    }
}
