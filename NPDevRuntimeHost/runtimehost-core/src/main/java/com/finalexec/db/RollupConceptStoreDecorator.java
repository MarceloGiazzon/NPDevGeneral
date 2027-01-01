package com.finalexec.db;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledInvariant;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledRollup;
import com.npdev.kernel.FlowStepDefinition;
import com.npdev.kernel.concepts.ConceptAggregateQuery;
import com.npdev.kernel.concepts.ConceptAggregateResult;
import com.npdev.kernel.concepts.ConceptGatewaySemanticException;
import com.npdev.kernel.concepts.ConceptListSlice;
import com.npdev.kernel.concepts.ConceptPage;
import com.npdev.kernel.concepts.ConceptQuery;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptRowRules;
import com.npdev.kernel.concepts.SoftDeletion;
import com.npdev.kernel.concepts.ValueExpressionEvaluator;
import com.npdev.kernel.i18n.RuleRefusalText;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.ports.InvariantEngine;
import com.npdev.kernel.ports.TransactionRunner;
import com.npdev.runtime.support.CelInvariantEngine;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * P8 prelude: keeps every concept's declared {@code rollups[]} (e.g. {@code Mosaic.likeCount =
 * count(Like via mosaicId)}) equal to the aggregate it names. Wraps the application's ONE
 * {@link ConceptStore} bean, the funnel generated CRUD, flow {@code createConcept} steps, aggregate
 * commits and agent writes all end in -- so no write path can skip it.
 *
 * <ul>
 *   <li>A child save/delete/restore recomputes the parent it points at (and, on a save that moved
 *       the child, the parent it used to point at) in the same thread/transaction. The parent row
 *       is locked with {@link ConceptStore#findByIdForUpdate} first, so two concurrent likes
 *       serialize on it and the second count sees the first.</li>
 *   <li>The value is written with {@link ConceptStore#writeMaintainedFields} -- never a versioned
 *       save -- so a like does not turn the owner's open edit into an optimistic-lock conflict.</li>
 *   <li>A save of the parent itself overwrites the rollup fields with freshly computed values, so a
 *       client cannot write them and a stale form cannot roll them back.</li>
 *   <li>The parent's own rules hold here too: a child write that would turn a rule that holds into one
 *       that does not is refused, and the child's write is undone with it.</li>
 * </ul>
 *
 * <p>Concepts with no rollups in either direction pay one map lookup per write.</p>
 */
public final class RollupConceptStoreDecorator implements ConceptStore {
    private static final String VALUE_KEY = "value";

    private final ConceptStore delegate;
    private final Supplier<CompiledModel> model;
    private final TransactionRunner transactions;
    private volatile Index index = Index.EMPTY;

    public RollupConceptStoreDecorator(ConceptStore delegate, Supplier<CompiledModel> model) {
        this(delegate, model, TransactionRunner.none());
    }

    /** {@code transactions} is needed by a store whose own {@code runAtomically} rolls nothing back (JDBC). */
    public RollupConceptStoreDecorator(ConceptStore delegate, Supplier<CompiledModel> model,
                                       TransactionRunner transactions) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.model = Objects.requireNonNull(model, "model");
        this.transactions = Objects.requireNonNull(transactions, "transactions");
    }

    @Override
    public ConceptRecord save(ConceptRecord record) {
        if (record == null) {
            return delegate.save(null);
        }
        Index current = index();
        List<Sourced> sourced = current.bySource(record.conceptName());
        List<CompiledRollup> own = current.byParent(record.conceptName());
        if (sourced.isEmpty() && own.isEmpty()) {
            return delegate.save(record);
        }
        return heldByParents(sourced, () -> saveAndRecompute(record, sourced, own));
    }

    private ConceptRecord saveAndRecompute(ConceptRecord record, List<Sourced> sourced, List<CompiledRollup> own) {
        ConceptRecord toSave = record;
        if (!own.isEmpty()) {
            Map<String, Object> data = new LinkedHashMap<>(record.data());
            Set<String> changed = new LinkedHashSet<>();
            for (CompiledRollup rollup : own) {
                data.put(rollup.field(), compute(record.tenantId(), record.id(), rollup));
                changed.add(rollup.field());
            }
            // REG-331: the gateway derived these from the submitted (possibly stale) rollup values.
            data.putAll(rederive(record.conceptName(), data, changed));
            toSave = new ConceptRecord(record.conceptName(), record.id(), record.tenantId(), data, record.rowVersion());
        }
        Optional<ConceptRecord> previous = sourced.isEmpty()
                ? Optional.empty()
                : delegate.findById(record.tenantId(), record.conceptName(), record.id());
        ConceptRecord saved = delegate.save(toSave);
        for (Sourced entry : sourced) {
            String before = previous.map(p -> parentId(p, entry.rollup().via())).orElse(null);
            String after = parentId(saved, entry.rollup().via());
            recomputeForChild(record.tenantId(), entry, after);
            if (before != null && !before.equalsIgnoreCase(after == null ? "" : after)) {
                recomputeForChild(record.tenantId(), entry, before);
            }
        }
        return saved;
    }

    /**
     * This is the outermost store of the app, so a soft delete's {@code onDelete} rules run here: the rows a cascade or
     * a nullify touches go through the same rollup and live-change upkeep as any other write.
     */
    @Override
    public void deleteById(String tenantId, String conceptName, String id) {
        if (SoftDeletion.governs(model.get(), conceptName)) {
            SoftDeletion.delete(this, model.get(), tenantId, conceptName, id, null);
            return;
        }
        List<Sourced> sourced = index().bySource(conceptName);
        heldByParents(sourced, () -> {
            Optional<ConceptRecord> previous = sourced.isEmpty()
                    ? Optional.empty()
                    : delegate.findById(tenantId, conceptName, id);
            delegate.deleteById(tenantId, conceptName, id);
            recomputeParentsOf(tenantId, sourced, previous);
            return null;
        });
    }

    @Override
    public void deleteById(String tenantId, String conceptName, String id, Long expectedRowVersion) {
        if (SoftDeletion.governs(model.get(), conceptName)) {
            SoftDeletion.delete(this, model.get(), tenantId, conceptName, id, expectedRowVersion);
            return;
        }
        List<Sourced> sourced = index().bySource(conceptName);
        heldByParents(sourced, () -> {
            Optional<ConceptRecord> previous = sourced.isEmpty()
                    ? Optional.empty()
                    : delegate.findById(tenantId, conceptName, id);
            delegate.deleteById(tenantId, conceptName, id, expectedRowVersion);
            recomputeParentsOf(tenantId, sourced, previous);
            return null;
        });
    }

    @Override
    public <T> T runAtomically(Supplier<T> work) {
        return transactions.isTransactional() ? transactions.runInTransaction(work) : delegate.runAtomically(work);
    }

    /** {@code work} as one unit when a parent it feeds has rules: a refusal leaves nothing of it behind. */
    private <T> T heldByParents(List<Sourced> sourced, Supplier<T> work) {
        Index current = index();
        for (Sourced entry : sourced) {
            if (current.ruled(entry.parentConcept()) != null) {
                return runAtomically(work);
            }
        }
        return work.get();
    }

    /** A flow's JDBC write: the same upkeep as {@link #save} and {@link #deleteById}, around someone else's SQL. */
    @Override
    public <T> T writeThrough(String tenantId, String conceptName, String id, Supplier<T> write) {
        Index current = index();
        List<Sourced> sourced = current.bySource(conceptName);
        List<CompiledRollup> own = current.byParent(conceptName);
        return heldByParents(sourced, () -> {
            Optional<ConceptRecord> previous = sourced.isEmpty()
                    ? Optional.empty()
                    : delegate.findById(tenantId, conceptName, id);
            T result = delegate.writeThrough(tenantId, conceptName, id, write);
            if (!sourced.isEmpty()) {
                Optional<ConceptRecord> stored = delegate.findById(tenantId, conceptName, id);
                for (Sourced entry : sourced) {
                    String before = previous.map(p -> parentId(p, entry.rollup().via())).orElse(null);
                    String after = stored.map(p -> parentId(p, entry.rollup().via())).orElse(null);
                    recomputeForChild(tenantId, entry, after);
                    if (before != null && !before.equalsIgnoreCase(after == null ? "" : after)) {
                        recomputeForChild(tenantId, entry, before);
                    }
                }
            }
            // The write may have carried its own value for a rollup field of this very row.
            for (CompiledRollup rollup : own) {
                recompute(tenantId, new Sourced(conceptName, rollup), id, false);
            }
            return result;
        });
    }

    @Override
    public boolean restore(String tenantId, String conceptName, String id) {
        if (SoftDeletion.governs(model.get(), conceptName)) {
            return SoftDeletion.restore(this, model.get(), tenantId, conceptName, id);
        }
        List<Sourced> sourced = index().bySource(conceptName);
        return heldByParents(sourced, () -> {
            boolean restored = delegate.restore(tenantId, conceptName, id);
            if (restored) {
                if (!sourced.isEmpty()) {
                    recomputeParentsOf(tenantId, sourced, delegate.findById(tenantId, conceptName, id));
                }
                // A deleted parent misses its children's later writes, so its own rollups are stale when it comes back.
                for (CompiledRollup own : index().byParent(conceptName)) {
                    recompute(tenantId, new Sourced(conceptName, own), id, false);
                }
            }
            return restored;
        });
    }

    /** REG-365 (npdev-store-finddeleted): forwards the read of a soft-deleted row (the one {@link #restore} brings back); the default is empty. */
    @Override
    public Optional<ConceptRecord> findDeletedById(String tenantId, String conceptName, String id) {
        return delegate.findDeletedById(tenantId, conceptName, id);
    }

    @Override
    public List<ConceptRecord> findDeletedWith(String tenantId, String parentConceptName, String parentId,
            String conceptName, String fieldName, Object value) {
        return delegate.findDeletedWith(tenantId, parentConceptName, parentId, conceptName, fieldName, value);
    }

    /** npdev-store-listdeleted: forwards the Trash read (the default is empty). */
    @Override
    public ConceptListSlice<ConceptRecord> findDeletedCapped(String tenantId, String conceptName, int maxRows) {
        return delegate.findDeletedCapped(tenantId, conceptName, maxRows);
    }

    @Override
    public Optional<ConceptRecord> findById(String tenantId, String conceptName, String id) {
        return delegate.findById(tenantId, conceptName, id);
    }

    @Override
    public Optional<ConceptRecord> findByIdForUpdate(String tenantId, String conceptName, String id) {
        return delegate.findByIdForUpdate(tenantId, conceptName, id);
    }

    @Override
    public Map<String, ConceptRecord> findByIds(String tenantId, String conceptName, java.util.Collection<String> ids) {
        return delegate.findByIds(tenantId, conceptName, ids);
    }

    @Override
    public List<ConceptRecord> findAll(String tenantId, String conceptName) {
        return delegate.findAll(tenantId, conceptName);
    }

    @Override
    public ConceptListSlice<ConceptRecord> findAllCapped(String tenantId, String conceptName, int maxRows) {
        return delegate.findAllCapped(tenantId, conceptName, maxRows);
    }

    @Override
    public ConceptPage query(String tenantId, String conceptName, ConceptQuery query) {
        return delegate.query(tenantId, conceptName, query);
    }

    @Override
    public ConceptAggregateResult aggregate(String tenantId, String conceptName, ConceptAggregateQuery query) {
        return delegate.aggregate(tenantId, conceptName, query);
    }

    @Override
    public boolean existsUnique(String tenantId, String conceptName, List<String> fieldNames, List<Object> values, String excludeId) {
        return delegate.existsUnique(tenantId, conceptName, fieldNames, values, excludeId);
    }

    @Override
    public void writeMaintainedFields(String tenantId, String conceptName, String id, Map<String, Object> values) {
        delegate.writeMaintainedFields(tenantId, conceptName, id, values);
    }

    /** Anonymise overwrites text, dates and files only: no number a rollup sums changes, so nothing is recomputed. */
    @Override
    public void overwriteFields(String tenantId, String conceptName, String id, Map<String, Object> values) {
        delegate.overwriteFields(tenantId, conceptName, id, values);
    }

    /**
     * Boot-time backfill: a parent whose rollup field is still NULL -- it predates the rollup, or the
     * column was just added -- is recomputed once, so a {@code likeCount} reads 0 (or the real count)
     * before any Like ever touches it. Ids are collected before anything is written, so an
     * empty-set min/max/avg that legitimately stays NULL cannot keep a page from advancing.
     *
     * @return how many parent rows were examined
     */
    public int backfill(String tenantId) {
        int examined = 0;
        for (List<Sourced> entries : index().sources().values()) {
            for (Sourced entry : entries) {
                List<String> ids = new ArrayList<>();
                ConceptQuery.Filter isNull = ConceptQuery.Filter.isNull(entry.rollup().field());
                for (int offset = 0; ; offset += ConceptQuery.MAX_LIMIT) {
                    ConceptPage page = delegate.query(tenantId, entry.parentConcept(),
                            new ConceptQuery(List.of(isNull), List.of(), offset, ConceptQuery.MAX_LIMIT));
                    page.items().forEach(parent -> ids.add(parent.id()));
                    if (!page.hasMore() || page.items().isEmpty()) {
                        break;
                    }
                }
                for (String id : ids) {
                    recompute(tenantId, entry, id, false);
                }
                examined += ids.size();
            }
        }
        return examined;
    }

    private void recomputeParentsOf(String tenantId, List<Sourced> sourced, Optional<ConceptRecord> child) {
        if (child.isEmpty()) {
            return;
        }
        for (Sourced entry : sourced) {
            recomputeForChild(tenantId, entry, parentId(child.get(), entry.rollup().via()));
        }
    }

    private void recomputeForChild(String tenantId, Sourced entry, String parentId) {
        recompute(tenantId, entry, parentId, true);
    }

    /** {@code childWrite}: a child caused this, so the parent's rules decide whether it may happen. */
    private void recompute(String tenantId, Sourced entry, String parentId, boolean childWrite) {
        if (parentId == null) {
            return;
        }
        Optional<ConceptRecord> parent = delegate.findByIdForUpdate(tenantId, entry.parentConcept(), parentId);
        if (parent.isEmpty()) {
            return;
        }
        Object value = compute(tenantId, parentId, entry.rollup());
        Object stored = valueOf(parent.get().data(), entry.rollup().field());
        if (!numericallyEqual(stored, value)) {
            Map<String, Object> values = new LinkedHashMap<>();
            values.put(entry.rollup().field(), value);
            // REG-331: a derivedExpression that reads the rollup is re-evaluated here, in the same
            // narrow write, because the gateway only derives when the parent itself is saved.
            Map<String, Object> data = new LinkedHashMap<>(parent.get().data());
            data.put(entry.rollup().field(), value);
            values.putAll(rederive(entry.parentConcept(), data, new LinkedHashSet<>(List.of(entry.rollup().field()))));
            if (childWrite) {
                requireParentRules(tenantId, entry.parentConcept(), parent.get(), values);
            }
            delegate.writeMaintainedFields(tenantId, entry.parentConcept(), parent.get().id(), values);
        }
    }

    /**
     * Refuses the write when a rule of the parent that held before it would not hold after it. A rule that was
     * already broken does not block: the child write may be how it gets repaired.
     */
    private void requireParentRules(String tenantId, String conceptName, ConceptRecord parent,
                                    Map<String, Object> changed) {
        Index current = index();
        CompiledConcept concept = current.ruled(conceptName);
        if (concept == null) {
            return;
        }
        Map<String, CompiledInvariant> touched = new LinkedHashMap<>();
        for (CompiledInvariant invariant : concept.getInvariants()) {
            if (expression(invariant) && mentionsAny(invariant.getExpression(), changed.keySet())) {
                touched.put(invariant.getRef(), invariant);
            }
        }
        if (touched.isEmpty()) {
            return;
        }
        InvariantEngine engine = current.engine().withLookups(
                CelInvariantEngine.Lookups.fromConceptStore(delegate, tenantId, concept.getName()));
        Map<String, Object> before = new LinkedHashMap<>(parent.data());
        before.putIfAbsent("id", parent.id());
        Map<String, Object> after = new LinkedHashMap<>(before);
        after.putAll(changed);
        Set<String> broken = broken(engine, concept, after, touched.keySet(), tenantId);
        if (!broken.isEmpty()) {
            broken.removeAll(broken(engine, concept, before, touched.keySet(), tenantId));
        }
        if (broken.isEmpty()) {
            return;
        }
        String ref = broken.iterator().next();
        CompiledInvariant rule = touched.get(ref);
        throw new ConceptGatewaySemanticException("CONCEPT_INVARIANT_REJECTED", RuleRefusalText.parentRefused(
                current.model().getSettings(), concept,
                RuleRefusalText.fieldsNamedBy(concept, rule == null ? null : rule.getExpression()), requestLocale()));
    }

    private static Set<String> broken(InvariantEngine engine, CompiledConcept concept, Map<String, Object> row,
                                      Set<String> refs, String tenantId) {
        Set<String> broken = new LinkedHashSet<>();
        for (InvariantEngine.Violation violation : ConceptRowRules.violations(engine, concept.getName(), row,
                List.copyOf(refs),
                new InvariantEngine.EvaluationMetadata("rollup", "parent-rules", 0,
                        FlowStepDefinition.InvariantCheckpoint.PRE, "rollup"),
                Map.of("tenantId", tenantId))) {
            broken.add(violation.invariantRef());
        }
        return broken;
    }

    private static boolean expression(CompiledInvariant invariant) {
        return invariant != null && invariant.getRef() != null
                && "expression".equalsIgnoreCase(invariant.getType()) && invariant.getExpression() != null;
    }

    /** The language the person asked in, as the generated UI sends it; null = the app's own. */
    private static String requestLocale() {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) {
            return null;
        }
        String tag = attributes.getRequest().getHeader("X-Tag-locale");
        if (tag != null && !tag.isBlank()) {
            return tag.trim();
        }
        String accepted = attributes.getRequest().getHeader("Accept-Language");
        return accepted == null || accepted.isBlank() ? null : accepted.split("[,;]")[0].trim();
    }

    /**
     * Re-evaluates every {@code derivedExpression} of {@code conceptName} that names a field in
     * {@code changed} (a rollup, or a field derived again here) against {@code data}, until nothing
     * moves: a field may be declared before the one it reads. Returns only the derived values that now
     * differ. A value that cannot be evaluated is left alone: a child write must never fail because the
     * parent's formula does.
     */
    private Map<String, Object> rederive(String conceptName, Map<String, Object> data, Set<String> changed) {
        Map<String, Object> out = new LinkedHashMap<>();
        CompiledModel current = model.get();
        if (current == null) {
            return out;
        }
        for (CompiledConcept concept : current.getConcepts()) {
            if (!concept.getName().equalsIgnoreCase(conceptName)) {
                continue;
            }
            Map<String, Object> scope = new LinkedHashMap<>(data);
            List<CompiledField> fields = concept.getFieldsInDeclaredOrder();
            boolean moved = true;
            for (int pass = 0; moved && pass < fields.size(); pass++) {
                moved = false;
                for (CompiledField field : fields) {
                    String expression = field.getSchema() == null ? null : field.getSchema().getDerivedExpression();
                    if (expression == null || expression.isBlank() || !mentionsAny(expression, changed)) {
                        continue;
                    }
                    Object value;
                    try {
                        value = ValueExpressionEvaluator.evaluate(expression, scope);
                    } catch (RuntimeException unevaluable) {
                        continue;
                    }
                    if (value != null && !numericallyEqual(valueOf(scope, field.getName()), value)) {
                        out.put(field.getName(), value);
                        scope.put(field.getName(), value);
                        changed.add(field.getName());
                        moved = true;
                    }
                }
            }
        }
        return out;
    }

    private static boolean mentionsAny(String expression, Set<String> names) {
        for (String name : names) {
            if (java.util.regex.Pattern.compile("(?<![A-Za-z0-9_])" + java.util.regex.Pattern.quote(name)
                    + "(?![A-Za-z0-9_])").matcher(expression).find()) {
                return true;
            }
        }
        return false;
    }

    /** count and sum of no rows are 0 (a counter is never null); min/max/avg of no rows are null. */
    private Object compute(String tenantId, String parentId, CompiledRollup rollup) {
        String fn = rollup.fn().toLowerCase(Locale.ROOT);
        ConceptAggregateQuery query = new ConceptAggregateQuery(
                List.of(ConceptQuery.Filter.eq(rollup.via(), parentId)),
                List.of(),
                List.of(new ConceptAggregateQuery.AggregateFunction(VALUE_KEY, fn, "count".equals(fn) ? null : rollup.of())),
                List.of(),
                List.of(),
                null
        );
        List<Map<String, Object>> rows = delegate.aggregate(tenantId, rollup.from(), query).rows();
        Object value = rows.isEmpty() ? null : rows.get(0).get(VALUE_KEY);
        if (value == null && ("count".equals(fn) || "sum".equals(fn))) {
            return 0L;
        }
        return value;
    }

    private static String parentId(ConceptRecord record, String via) {
        Object value = valueOf(record.data(), via);
        if (value instanceof Map<?, ?> embedded) {
            value = embedded.get("id");
        }
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static Object valueOf(Map<String, Object> data, String field) {
        if (data.containsKey(field)) {
            return data.get(field);
        }
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(field)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static boolean numericallyEqual(Object left, Object right) {
        if (left == null || right == null) {
            return left == right;
        }
        try {
            return new BigDecimal(String.valueOf(left)).compareTo(new BigDecimal(String.valueOf(right))) == 0;
        } catch (NumberFormatException notNumeric) {
            return String.valueOf(left).equals(String.valueOf(right));
        }
    }

    private Index index() {
        CompiledModel current = model.get();
        Index cached = index;
        if (cached.model() == current) {
            return cached;
        }
        Index rebuilt = Index.of(current);
        index = rebuilt;
        return rebuilt;
    }

    private record Sourced(String parentConcept, CompiledRollup rollup) {
    }

    /** {@code ruled}: the parents that have expression rules, with the engine (null when none) that holds them. */
    private record Index(CompiledModel model, Map<String, List<Sourced>> sources,
                         Map<String, List<CompiledRollup>> parents, Map<String, CompiledConcept> ruled,
                         CelInvariantEngine engine) {
        static final Index EMPTY = new Index(null, Map.of(), Map.of(), Map.of(), null);

        static Index of(CompiledModel model) {
            if (model == null) {
                return EMPTY;
            }
            Map<String, List<Sourced>> sources = new LinkedHashMap<>();
            Map<String, List<CompiledRollup>> parents = new LinkedHashMap<>();
            Map<String, CompiledConcept> ruled = new LinkedHashMap<>();
            for (CompiledConcept concept : model.getConcepts()) {
                for (CompiledRollup rollup : concept.getRollups()) {
                    sources.computeIfAbsent(key(rollup.from()), ignored -> new ArrayList<>())
                            .add(new Sourced(concept.getName(), rollup));
                    parents.computeIfAbsent(key(concept.getName()), ignored -> new ArrayList<>()).add(rollup);
                    if (concept.getInvariants().stream().anyMatch(RollupConceptStoreDecorator::expression)) {
                        ruled.put(key(concept.getName()), concept);
                    }
                }
            }
            return new Index(model, Map.copyOf(sources), Map.copyOf(parents), Map.copyOf(ruled),
                    ruled.isEmpty() ? null : CelInvariantEngine.fromCompiledModel(model));
        }

        CompiledConcept ruled(String conceptName) {
            return ruled.get(key(conceptName));
        }

        List<Sourced> bySource(String conceptName) {
            return sources.getOrDefault(key(conceptName), List.of());
        }

        List<CompiledRollup> byParent(String conceptName) {
            return parents.getOrDefault(key(conceptName), List.of());
        }

        private static String key(String conceptName) {
            return conceptName == null ? "" : conceptName.trim().toLowerCase(Locale.ROOT);
        }
    }
}
