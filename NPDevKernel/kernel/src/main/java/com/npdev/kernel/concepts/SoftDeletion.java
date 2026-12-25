package com.npdev.kernel.concepts;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledReferenceSemantics;
import com.npdev.kernel.ports.ConceptStore;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * {@code onDelete} for a {@code softDelete} concept. A soft delete only marks the row, so no foreign key fires and the
 * references have to be honoured here, over the {@link ConceptStore} port. Only live rows count:
 *
 * <ul>
 *   <li>{@code restrict} refuses, as the database does;</li>
 *   <li>{@code cascade} soft deletes the referencing rows with the same mark, and a restore brings back exactly the rows
 *       that carry it. Into a concept without {@code softDelete} it refuses: a delete the person can undo must not
 *       destroy rows that the undo cannot return;</li>
 *   <li>{@code nullify} empties the field. A restore does not link them again.</li>
 * </ul>
 *
 * <p>Many-to-many memberships are not rows of the store; the generated service handles them.</p>
 */
public final class SoftDeletion {

    private static final ThreadLocal<Instant> RUNNING = new ThreadLocal<>();
    private static final AtomicReference<Instant> LAST = new AtomicReference<>(Instant.EPOCH);

    private SoftDeletion() {
    }

    /** The mark a store puts on the row it soft deletes now: the one of the operation running, else a new one. */
    public static Instant mark() {
        Instant running = RUNNING.get();
        return running != null ? running : next();
    }

    /** True inside a delete or restore this class is running: its references are already taken care of. */
    public static boolean running() {
        return RUNNING.get() != null;
    }

    /** True when the store must hand this delete or restore to this class. */
    public static boolean governs(CompiledModel model, String conceptName) {
        if (RUNNING.get() != null) {
            return false;
        }
        CompiledConcept concept = concept(model, conceptName);
        return concept != null && concept.isSoftDelete();
    }

    /**
     * Soft deletes one record and applies every {@code onDelete} pointing at it. Everything that can refuse is read
     * first, so a refusal changes nothing.
     *
     * @throws ReferentialIntegrityException when a live record holds it
     */
    public static void delete(ConceptStore store, CompiledModel model, String tenantId, String conceptName, String id,
            Long expectedRowVersion) {
        CompiledConcept concept = concept(model, conceptName);
        Optional<ConceptRecord> root = store.findById(tenantId, conceptName, id);
        Plan plan = root.isPresent() && concept != null
                ? plan(store, model, tenantId, new Row(concept, root.get()))
                : new Plan(List.of(), List.of());
        store.runAtomically(() -> run(() -> {
            // The record first: its row-version check decides whether anything else happens.
            if (expectedRowVersion != null) {
                store.deleteById(tenantId, conceptName, id, expectedRowVersion);
            } else {
                store.deleteById(tenantId, conceptName, id);
            }
            for (Row row : plan.deletions()) {
                store.deleteById(tenantId, row.concept().getName(), row.record().id());
            }
            for (Emptied emptied : plan.emptied()) {
                Map<String, Object> data = new LinkedHashMap<>(emptied.record().data());
                emptied.fields().forEach(field -> data.put(field, null));
                store.save(new ConceptRecord(emptied.record().conceptName(), emptied.record().id(),
                        emptied.record().tenantId(), data));
            }
            return null;
        }));
    }

    /**
     * Restores one record and the rows its delete took with it.
     *
     * @throws ReferentialIntegrityException when one of those rows points at a record that is deleted
     */
    public static boolean restore(ConceptStore store, CompiledModel model, String tenantId, String conceptName, String id) {
        CompiledConcept concept = concept(model, conceptName);
        Optional<ConceptRecord> root = store.findDeletedById(tenantId, conceptName, id);
        // Read while the record is still deleted: its mark tells its rows from the ones deleted before.
        List<Row> together = root.isPresent() && concept != null
                ? deletedTogether(store, model, tenantId, new Row(concept, root.get()))
                : List.of();
        requireLiveReferences(store, model, tenantId, together);
        return store.runAtomically(() -> run(() -> {
            if (!store.restore(tenantId, conceptName, id)) {
                return false;
            }
            together.subList(Math.min(1, together.size()), together.size())
                    .forEach(row -> store.restore(tenantId, row.concept().getName(), row.record().id()));
            return true;
        }));
    }

    private static Plan plan(ConceptStore store, CompiledModel model, String tenantId, Row root) {
        Map<String, Row> taken = new LinkedHashMap<>();
        Map<String, Emptied> emptied = new LinkedHashMap<>();
        List<Holder> holders = new ArrayList<>();
        Set<String> gone = new LinkedHashSet<>(List.of(key(root.concept(), root.record())));
        Deque<Row> queue = new ArrayDeque<>(List.of(root));
        while (!queue.isEmpty()) {
            Row parent = queue.poll();
            for (CompiledConcept child : model.getConcepts()) {
                for (CompiledField field : child.getFields()) {
                    Object anchor = anchor(field, parent);
                    if (anchor == null) {
                        continue;
                    }
                    String onDelete = onDelete(field);
                    for (ConceptRecord record : liveRows(store, tenantId, child.getName(), field.getName(), anchor)) {
                        String key = key(child, record);
                        if ("cascade".equals(onDelete) && child.isSoftDelete()) {
                            if (gone.add(key)) {
                                Row row = new Row(child, record);
                                taken.put(key, row);
                                queue.add(row);
                            }
                        } else if ("nullify".equals(onDelete)) {
                            emptied.computeIfAbsent(key, ignored -> new Emptied(record, new LinkedHashSet<>()))
                                    .fields().add(field.getName());
                        } else {
                            holders.add(new Holder(key, parent, child, field.getName(), onDelete));
                        }
                    }
                }
            }
        }
        // A row this delete takes does not hold it back, and keeps its links for the restore.
        holders.removeIf(holder -> gone.contains(holder.key()));
        if (!holders.isEmpty()) {
            throw refused(holders);
        }
        emptied.keySet().removeIf(gone::contains);
        return new Plan(List.copyOf(taken.values()), List.copyOf(emptied.values()));
    }

    private static ReferentialIntegrityException refused(List<Holder> holders) {
        Holder first = holders.get(0);
        long count = holders.stream()
                .filter(holder -> holder.child() == first.child() && holder.field().equals(first.field()))
                .count();
        String parent = first.parent().concept().getName();
        String why = "cascade".equals(first.onDelete())
                ? "; " + first.child().getName() + " has no softDelete, so a restore could not bring them back"
                : "";
        return new ReferentialIntegrityException(parent, first.field(),
                "Cannot delete " + parent + " " + first.parent().record().id() + ": referenced by " + count + " "
                        + first.child().getName() + " record(s) via '" + first.field() + "'" + why);
    }

    /** The record and, after it, every row carrying its mark that a cascade reaches. */
    private static List<Row> deletedTogether(ConceptStore store, CompiledModel model, String tenantId, Row root) {
        List<Row> together = new ArrayList<>(List.of(root));
        Set<String> seen = new LinkedHashSet<>(List.of(key(root.concept(), root.record())));
        for (int next = 0; next < together.size(); next++) {
            Row parent = together.get(next);
            for (CompiledConcept child : model.getConcepts()) {
                if (!child.isSoftDelete()) {
                    continue;
                }
                for (CompiledField field : child.getFields()) {
                    Object anchor = anchor(field, parent);
                    if (anchor == null || !"cascade".equals(onDelete(field))) {
                        continue;
                    }
                    for (ConceptRecord record : store.findDeletedWith(tenantId, parent.concept().getName(),
                            parent.record().id(), child.getName(), field.getName(), anchor)) {
                        if (seen.add(key(child, record))) {
                            together.add(new Row(child, record));
                        }
                    }
                }
            }
        }
        return together;
    }

    /** Restoring a record is refused while what it points at is deleted (the record itself: the gateway's rule). */
    private static void requireLiveReferences(ConceptStore store, CompiledModel model, String tenantId, List<Row> together) {
        for (int next = 1; next < together.size(); next++) {
            Row row = together.get(next);
            for (CompiledField field : row.concept().getFields()) {
                CompiledConcept target = concept(model, target(field));
                Object value = value(row.record().data(), field.getName());
                if (target == null || !target.isSoftDelete() || value == null
                        || String.valueOf(value).isBlank() || restoredToo(together, field, value)) {
                    continue;
                }
                String via = via(field, target);
                boolean live = via == null
                        ? store.findById(tenantId, target.getName(), String.valueOf(value)).isPresent()
                        : !liveRows(store, tenantId, target.getName(), via, value).isEmpty();
                if (!live) {
                    throw new ReferentialIntegrityException(row.concept().getName(), field.getName(),
                            "Cannot restore: " + row.concept().getName() + "." + field.getName()
                                    + " points at a deleted " + target.getName() + "; restore that one first");
                }
            }
        }
    }

    private static boolean restoredToo(List<Row> together, CompiledField field, Object value) {
        return together.stream().anyMatch(parent -> {
            Object anchor = anchor(field, parent);
            return anchor != null && String.valueOf(anchor).equalsIgnoreCase(String.valueOf(value));
        });
    }

    /** What {@code field} holds when it points at {@code parent}; null when it cannot point at it. */
    private static Object anchor(CompiledField field, Row parent) {
        CompiledReferenceSemantics semantics = field.getReferenceSemantics();
        if (semantics != null && semantics.isMultiple()) {
            return null;
        }
        String target = target(field);
        if (target == null || !target.equalsIgnoreCase(parent.concept().getName())) {
            return null;
        }
        String via = via(field, parent.concept());
        return via == null ? parent.record().id() : value(parent.record().data(), via);
    }

    private static String target(CompiledField field) {
        CompiledReferenceSemantics semantics = field.getReferenceSemantics();
        if (semantics != null && semantics.getTarget() != null && !semantics.getTarget().isBlank()) {
            return semantics.getTarget().trim();
        }
        String target = field.getReferenceTarget();
        return target == null || target.isBlank() ? null : target.trim();
    }

    /** The natural-key field a reference holds instead of the id, or null when it holds the id. */
    private static String via(CompiledField field, CompiledConcept target) {
        CompiledReferenceSemantics semantics = field.getReferenceSemantics();
        String via = semantics == null ? null : semantics.getVia();
        if (via == null || via.isBlank()) {
            return null;
        }
        for (CompiledField candidate : target.getFields()) {
            if (candidate.getName().equalsIgnoreCase(via.trim())) {
                return candidate.isId() ? null : candidate.getName();
            }
        }
        return null;
    }

    private static String onDelete(CompiledField field) {
        CompiledReferenceSemantics semantics = field.getReferenceSemantics();
        String onDelete = semantics == null ? null : semantics.getOnDelete();
        return onDelete == null || onDelete.isBlank() ? "restrict" : onDelete.trim().toLowerCase(Locale.ROOT);
    }

    private static List<ConceptRecord> liveRows(ConceptStore store, String tenantId, String conceptName, String field,
            Object value) {
        List<ConceptRecord> rows = new ArrayList<>();
        for (int offset = 0; ; offset += ConceptQuery.MAX_LIMIT) {
            ConceptPage page = store.query(tenantId, conceptName, new ConceptQuery(
                    List.of(ConceptQuery.Filter.eq(field, value)), List.of(), offset, ConceptQuery.MAX_LIMIT));
            rows.addAll(page.items());
            if (!page.hasMore() || page.items().isEmpty()) {
                return rows;
            }
        }
    }

    private static Object value(Map<String, Object> data, String field) {
        if (data.containsKey(field)) {
            return data.get(field);
        }
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(field)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static CompiledConcept concept(CompiledModel model, String conceptName) {
        if (model == null || conceptName == null) {
            return null;
        }
        for (CompiledConcept concept : model.getConcepts()) {
            if (concept.getName().equalsIgnoreCase(conceptName)) {
                return concept;
            }
        }
        return null;
    }

    private static String key(CompiledConcept concept, ConceptRecord record) {
        return concept.getName().toLowerCase(Locale.ROOT) + "|" + String.valueOf(record.id()).toLowerCase(Locale.ROOT);
    }

    private static Instant next() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        return LAST.updateAndGet(last -> now.isAfter(last) ? now : last.plus(1, ChronoUnit.MICROS));
    }

    private static <T> T run(Supplier<T> work) {
        RUNNING.set(next());
        try {
            return work.get();
        } finally {
            RUNNING.remove();
        }
    }

    private record Row(CompiledConcept concept, ConceptRecord record) {
    }

    private record Emptied(ConceptRecord record, Set<String> fields) {
    }

    private record Holder(String key, Row parent, CompiledConcept child, String field, String onDelete) {
    }

    private record Plan(List<Row> deletions, List<Emptied> emptied) {
    }
}
