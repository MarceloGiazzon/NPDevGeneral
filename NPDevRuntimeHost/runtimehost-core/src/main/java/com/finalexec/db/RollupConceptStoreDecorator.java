package com.finalexec.db;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledInvariant;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledReferenceSemantics;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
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
 *   <li>A hard delete lets the database take rows ({@code ON DELETE CASCADE}) or empty a reference
 *       ({@code SET NULL}). They never come through here, so what they feed is read before the delete
 *       and recomputed after it, in the same transaction.</li>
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
        deleteRow(tenantId, conceptName, id, () -> delegate.deleteById(tenantId, conceptName, id));
    }

    @Override
    public void deleteById(String tenantId, String conceptName, String id, Long expectedRowVersion) {
        if (SoftDeletion.governs(model.get(), conceptName)) {
            SoftDeletion.delete(this, model.get(), tenantId, conceptName, id, expectedRowVersion);
            return;
        }
        deleteRow(tenantId, conceptName, id,
                () -> delegate.deleteById(tenantId, conceptName, id, expectedRowVersion));
    }

    /** One row's delete, and the rollups it changes: its own parents' and those behind the rows it takes with it. */
    private void deleteRow(String tenantId, String conceptName, String id, Runnable delete) {
        Index current = index();
        List<Sourced> sourced = current.bySource(conceptName);
        boolean cascades = current.cascades(conceptName);
        Supplier<Void> work = () -> {
            Map<ParentRow, Set<CompiledRollup>> fed = cascades
                    ? fedByRowsBehind(tenantId, conceptName, id)
                    : new LinkedHashMap<>();
            Optional<ConceptRecord> previous = sourced.isEmpty()
                    ? Optional.empty()
                    : delegate.findById(tenantId, conceptName, id);
            delete.run();
            previous.ifPresent(row -> feeds(fed, sourced, row));
            recomputeAll(tenantId, fed);
            return null;
        };
        if (cascades) {
            runAtomically(work);
        } else {
            heldByParents(sourced, work);
        }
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
        boolean cascades = current.cascades(conceptName);
        Supplier<T> work = () -> {
            // The write may be the flow's own DELETE, so what it would take is read first.
            Map<ParentRow, Set<CompiledRollup>> fed = cascades
                    ? fedByRowsBehind(tenantId, conceptName, id)
                    : new LinkedHashMap<>();
            Optional<ConceptRecord> previous = sourced.isEmpty()
                    ? Optional.empty()
                    : delegate.findById(tenantId, conceptName, id);
            T result = delegate.writeThrough(tenantId, conceptName, id, write);
            if (!fed.isEmpty() && delegate.findById(tenantId, conceptName, id).isEmpty()) {
                previous.ifPresent(row -> feeds(fed, sourced, row));
                recomputeAll(tenantId, fed);
            } else if (!sourced.isEmpty()) {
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
        };
        return cascades ? runAtomically(work) : heldByParents(sourced, work);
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
        recompute(tenantId, entry.parentConcept(), parentId, List.of(entry.rollup()), childWrite);
    }

    /** One parent's rollups together, so its rules judge the final row and not a half recounted one. */
    private void recompute(String tenantId, String parentConcept, String parentId,
                           Collection<CompiledRollup> rollups, boolean childWrite) {
        if (parentId == null) {
            return;
        }
        Optional<ConceptRecord> parent = delegate.findByIdForUpdate(tenantId, parentConcept, parentId);
        if (parent.isEmpty()) {
            return;
        }
        Map<String, Object> values = new LinkedHashMap<>();
        for (CompiledRollup rollup : rollups) {
            Object value = compute(tenantId, parentId, rollup);
            if (!numericallyEqual(valueOf(parent.get().data(), rollup.field()), value)) {
                values.put(rollup.field(), value);
            }
        }
        if (values.isEmpty()) {
            return;
        }
        // REG-331: a derivedExpression that reads the rollup is re-evaluated here, in the same
        // narrow write, because the gateway only derives when the parent itself is saved.
        Map<String, Object> data = new LinkedHashMap<>(parent.get().data());
        data.putAll(values);
        values.putAll(rederive(parentConcept, data, new LinkedHashSet<>(values.keySet())));
        if (childWrite) {
            requireParentRules(tenantId, parentConcept, parent.get(), values);
        }
        delegate.writeMaintainedFields(tenantId, parentConcept, parent.get().id(), values);
    }

    private void recomputeAll(String tenantId, Map<ParentRow, Set<CompiledRollup>> fed) {
        fed.forEach((parent, rollups) -> recompute(tenantId, parent.concept(), parent.id(), rollups, true));
    }

    private static void feeds(Map<ParentRow, Set<CompiledRollup>> fed, List<Sourced> sourced, ConceptRecord child) {
        for (Sourced entry : sourced) {
            String parentId = parentId(child, entry.rollup().via());
            if (parentId != null) {
                fed.computeIfAbsent(new ParentRow(entry.parentConcept(), parentId), ignored -> new LinkedHashSet<>())
                        .add(entry.rollup());
            }
        }
    }

    /** The parents fed by the rows a hard delete of {@code id} takes or empties, read while they still point there. */
    private Map<ParentRow, Set<CompiledRollup>> fedByRowsBehind(String tenantId, String conceptName, String id) {
        Map<ParentRow, Set<CompiledRollup>> fed = new LinkedHashMap<>();
        Index current = index();
        Deque<ConceptRecord> gone = new ArrayDeque<>();
        // Locked, so no row can be added under it between this read and the delete.
        delegate.findByIdForUpdate(tenantId, conceptName, id).ifPresent(gone::add);
        Set<String> seen = new HashSet<>();
        while (!gone.isEmpty()) {
            ConceptRecord parent = gone.poll();
            for (Bond bond : current.bondsTo(parent.conceptName())) {
                Object anchor = bond.via() == null ? parent.id() : valueOf(parent.data(), bond.via());
                if (anchor == null) {
                    continue;
                }
                for (ConceptRecord row : rowsWhere(tenantId, bond.child(), bond.field(), anchor)) {
                    feeds(fed, current.bySource(bond.child()), row);
                    if (bond.cascade() && seen.add(Index.key(bond.child()) + "|" + row.id())) {
                        gone.add(row);
                    }
                }
            }
        }
        return fed;
    }

    private List<ConceptRecord> rowsWhere(String tenantId, String conceptName, String field, Object value) {
        List<ConceptRecord> rows = new ArrayList<>();
        ConceptPage page;
        do {
            page = delegate.query(tenantId, conceptName, new ConceptQuery(
                    List.of(ConceptQuery.Filter.eq(field, value)), List.of(), rows.size(), ConceptQuery.MAX_LIMIT));
            rows.addAll(page.items());
        } while (page.hasMore() && !page.items().isEmpty());
        return rows;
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

    private record ParentRow(String concept, String id) {
    }

    /** {@code child.field} points at a row ({@code via}: by that field, else by id) and the database acts on its delete. */
    private record Bond(String child, String field, boolean cascade, String via) {
    }

    /** {@code ruled}: the parents that have expression rules, with the engine (null when none) that holds them. */
    private record Index(CompiledModel model, Map<String, List<Sourced>> sources,
                         Map<String, List<CompiledRollup>> parents, Map<String, CompiledConcept> ruled,
                         CelInvariantEngine engine, Map<String, List<Bond>> bonds, Set<String> hardParents) {
        static final Index EMPTY = new Index(null, Map.of(), Map.of(), Map.of(), null, Map.of(), Set.of());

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
            Map<String, List<Bond>> bonds = recountingBonds(model, sources);
            Set<String> hardParents = new HashSet<>();
            for (CompiledConcept concept : model.getConcepts()) {
                // A softDelete row is only marked: no foreign key fires for it.
                if (!concept.isSoftDelete() && bonds.containsKey(key(concept.getName()))) {
                    hardParents.add(key(concept.getName()));
                }
            }
            return new Index(model, Map.copyOf(sources), Map.copyOf(parents), Map.copyOf(ruled),
                    ruled.isEmpty() ? null : CelInvariantEngine.fromCompiledModel(model), bonds,
                    Set.copyOf(hardParents));
        }

        /**
         * By target concept, the cascade and nullify references whose rows can leave a rollup to recount: the row feeds
         * a parent through another field, or (cascade) rows behind it do. A plain parent-to-lines bond is not one.
         */
        private static Map<String, List<Bond>> recountingBonds(CompiledModel model, Map<String, List<Sourced>> sources) {
            Map<String, List<Bond>> all = new LinkedHashMap<>();
            for (CompiledConcept child : model.getConcepts()) {
                for (CompiledField field : child.getFields()) {
                    CompiledReferenceSemantics semantics = field.getReferenceSemantics();
                    if (semantics == null || semantics.isMultiple() || semantics.getOnDelete() == null) {
                        continue;
                    }
                    String onDelete = semantics.getOnDelete().trim().toLowerCase(Locale.ROOT);
                    String target = semantics.getTarget() == null || semantics.getTarget().isBlank()
                            ? field.getReferenceTarget()
                            : semantics.getTarget();
                    if (target == null || !(onDelete.equals("cascade") || onDelete.equals("nullify"))) {
                        continue;
                    }
                    all.computeIfAbsent(key(target), ignored -> new ArrayList<>()).add(new Bond(child.getName(),
                            field.getName(), onDelete.equals("cascade"), naturalKey(model, target, semantics.getVia())));
                }
            }
            Set<Bond> useful = new HashSet<>();
            boolean grew = true;
            while (grew) {
                grew = false;
                for (List<Bond> list : all.values()) {
                    for (Bond bond : list) {
                        boolean feedsElsewhere = sources.getOrDefault(key(bond.child()), List.of()).stream()
                                .anyMatch(entry -> !entry.rollup().via().equalsIgnoreCase(bond.field()));
                        boolean leadsOn = bond.cascade()
                                && all.getOrDefault(key(bond.child()), List.of()).stream().anyMatch(useful::contains);
                        if ((feedsElsewhere || leadsOn) && useful.add(bond)) {
                            grew = true;
                        }
                    }
                }
            }
            Map<String, List<Bond>> out = new LinkedHashMap<>();
            all.forEach((target, list) -> {
                List<Bond> kept = list.stream().filter(useful::contains).toList();
                if (!kept.isEmpty()) {
                    out.put(target, kept);
                }
            });
            return Map.copyOf(out);
        }

        /** The target's field a reference holds instead of the id, or null when it holds the id. */
        private static String naturalKey(CompiledModel model, String target, String via) {
            if (via == null || via.isBlank()) {
                return null;
            }
            return model.getConcepts().stream()
                    .filter(concept -> concept.getName().equalsIgnoreCase(target.trim()))
                    .flatMap(concept -> concept.getFields().stream())
                    .filter(field -> field.getName().equalsIgnoreCase(via.trim()) && !field.isId())
                    .map(CompiledField::getName)
                    .findFirst()
                    .orElse(null);
        }

        boolean cascades(String conceptName) {
            return hardParents.contains(key(conceptName));
        }

        List<Bond> bondsTo(String conceptName) {
            return bonds.getOrDefault(key(conceptName), List.of());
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
