package com.finalexec.privacy;

import com.npdev.dsl.v1.compiled.CompiledAggregateCollection;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.ports.ConceptStore;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Which stored records are about the person in one picked record: that record, every record whose
 * personal reference points at a reached one, the rows a reached record owns (composition and
 * satellites). Live and trashed, the whole tenant, whoever may or may not read them.
 */
final class PrivacyPlanner {

    record Reached(CompiledConcept concept, ConceptRecord record, boolean live) {
    }

    private final PrivacyModel model;
    private final ConceptStore store;
    private final String tenantId;
    private final Map<String, List<Reached>> cache = new LinkedHashMap<>();

    PrivacyPlanner(PrivacyModel model, ConceptStore store, String tenantId) {
        this.model = model;
        this.store = store;
        this.tenantId = tenantId;
    }

    static String key(String concept, String id) {
        return PrivacyModel.lower(concept) + "\n" + id;
    }

    /** Every row of one concept, the trashed ones too. Read once per request. */
    List<Reached> rows(CompiledConcept concept) {
        return cache.computeIfAbsent(PrivacyModel.lower(concept.getName()), ignored -> {
            List<Reached> rows = new ArrayList<>();
            for (ConceptRecord record : store.findAll(tenantId, concept.getName())) {
                rows.add(new Reached(concept, record, true));
            }
            if (concept.isSoftDelete()) {
                for (ConceptRecord record : store.findDeletedCapped(tenantId, concept.getName(), Integer.MAX_VALUE - 1)
                        .records()) {
                    rows.add(new Reached(concept, record, false));
                }
            }
            return rows;
        });
    }

    Reached find(CompiledConcept concept, String id) {
        return rows(concept).stream().filter(row -> row.record().id().equals(id)).findFirst().orElse(null);
    }

    /** Reached records in the order found, keyed by {@link #key}. */
    Map<String, Reached> reach(Reached start) {
        Map<String, Reached> reached = new LinkedHashMap<>();
        Map<String, List<CompiledAggregateCollection>> expanded = new LinkedHashMap<>();
        Deque<Map.Entry<Reached, List<CompiledAggregateCollection>>> queue = new ArrayDeque<>();
        queue.add(Map.entry(start, model.ownedCollections(start.concept())));
        while (!queue.isEmpty()) {
            Map.Entry<Reached, List<CompiledAggregateCollection>> next = queue.removeFirst();
            Reached current = next.getKey();
            String key = key(current.concept().getName(), current.record().id());
            List<CompiledAggregateCollection> owned = next.getValue();
            // a row found twice is expanded again only when the second path owns something new
            if (reached.putIfAbsent(key, current) != null && expanded.get(key).containsAll(owned)) {
                continue;
            }
            expanded.computeIfAbsent(key, ignored -> new ArrayList<>()).addAll(owned);
            follow(current, owned, queue);
        }
        return reached;
    }

    private void follow(Reached current, List<CompiledAggregateCollection> owned,
                        Deque<Map.Entry<Reached, List<CompiledAggregateCollection>>> queue) {
        CompiledConcept concept = current.concept();
        for (CompiledConcept other : model.concepts()) {
            CompiledField personal = PrivacyModel.personalReference(other);
            boolean satellite = other.getSatelliteOf() != null && other.getSatelliteOf().equalsIgnoreCase(concept.getName());
            for (CompiledField field : other.getFields()) {
                boolean about = personal != null && field.getName().equals(personal.getName());
                boolean base = satellite && PrivacyModel.unique(other, field);
                if ((about || base) && PrivacyModel.pointsAt(field, concept)) {
                    for (Reached row : pointing(other, field, current)) {
                        queue.add(Map.entry(row, model.ownedCollections(other)));
                    }
                }
            }
        }
        for (CompiledAggregateCollection collection : owned) {
            CompiledConcept child = model.concept(collection.concept());
            CompiledField field = child == null ? null : PrivacyModel.field(child, collection.childField());
            if (field == null) {
                continue;
            }
            List<CompiledAggregateCollection> below = new ArrayList<>(PrivacyModel.owned(collection.collections()));
            below.addAll(model.ownedCollections(child));
            for (Reached row : pointing(child, field, current)) {
                queue.add(Map.entry(row, below));
            }
        }
    }

    private List<Reached> pointing(CompiledConcept concept, CompiledField field, Reached target) {
        String via = PrivacyModel.viaField(field);
        Object anchor = via == null ? target.record().id() : target.record().data().get(via);
        if (anchor == null) {
            return List.of();
        }
        String wanted = String.valueOf(anchor);
        return rows(concept).stream()
                .filter(row -> Objects.equals(wanted, text(row.record().data().get(field.getName()))))
                .toList();
    }

    static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
