package com.finalexec.dataimport;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.AuthoredWrites;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptPage;
import com.npdev.kernel.concepts.ConceptQuery;
import com.npdev.kernel.concepts.ConceptQueryRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptWriteRequest;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * DATA-IMPORT: executes one recipe over one source, step by step ({@code batchSize} rows a step):
 * map each row ({@link ImportRowMapper}), resolve reference lookups for the whole step in one query
 * per reference field, find the existing rows for the whole step's natural keys in one query, then
 * create, update or leave each row. Every write is an ordinary {@link ConceptGateway#save} under the
 * caller's {@link ExecutionContext} -- the same permission checks, row-level write rules, field
 * access, invariants and audit a form's save goes through; a row the gateway refuses is rejected
 * with the gateway's own message and the import goes on.
 *
 * <p>A dry run does everything except the writes: it reports what each of its first rows WOULD do
 * (create, update, unchanged, skip, reject) and why.
 */
final class DataImportEngine {

    /** IN-list size per lookup query; keeps every query far below any engine's parameter ceiling. */
    private static final int LOOKUP_GROUP = 400;

    interface RejectedSink {
        void reject(long line, String reason, Map<String, Object> values);
    }

    record PreviewRow(long line, String action, Map<String, Object> data, List<String> problems) {
    }

    private record Pending(long line, Map<String, Object> source, Map<String, Object> data, List<String> problems) {
    }

    private final DataImportDefinition definition;
    private final CompiledModel model;
    private final CompiledConcept concept;
    private final ConceptGateway gateway;
    private final ExecutionContext context;
    private final ImportRowMapper mapper;
    private final Map<String, Map<String, Object>> referenceCache = new HashMap<>();
    private final Set<String> dryRunCreatedKeys = new HashSet<>();

    DataImportEngine(DataImportDefinition definition, CompiledModel model, ConceptGateway gateway, ExecutionContext context) {
        this.definition = definition;
        this.model = model;
        this.concept = model.findConcept(definition.concept())
                .orElseThrow(() -> new IllegalArgumentException("unknown concept " + definition.concept()));
        this.gateway = gateway;
        this.context = context;
        this.mapper = new ImportRowMapper(definition, concept);
    }

    /** Imports every row of {@code reader}; counts land on {@code run}, rejected rows in {@code rejected}. */
    void run(ImportSourceReader reader, DataImportRun run, RejectedSink rejected, Runnable afterStep) {
        List<Pending> step = new ArrayList<>();
        while (reader.hasNext()) {
            Pending pending = read(reader.next(), run, rejected);
            if (pending != null) {
                step.add(pending);
            }
            if (step.size() >= definition.batchSize()) {
                apply(step, run, rejected, null);
                step.clear();
                afterStep.run();
                if (run.cancelRequested.get()) {
                    return;
                }
            }
        }
        if (!step.isEmpty()) {
            apply(step, run, rejected, null);
            afterStep.run();
        }
    }

    /** What the first {@code maxRows} rows would do, without writing anything. */
    List<PreviewRow> preview(ImportSourceReader reader, DataImportRun run, int maxRows) {
        List<PreviewRow> out = new ArrayList<>();
        List<Pending> step = new ArrayList<>();
        RejectedSink collect = (line, reason, values) -> out.add(new PreviewRow(line, "reject", values, List.of(reason)));
        while (reader.hasNext() && run.read.get() < maxRows) {
            long before = run.filtered.get();
            ImportSourceReader.SourceRow row = reader.next();
            Pending pending = read(row, run, collect);
            if (pending != null) {
                step.add(pending);
            } else if (run.filtered.get() > before) {
                out.add(new PreviewRow(row.line(), "filtered", row.values(), List.of("where is not true for this row")));
            }
        }
        apply(step, run, collect, out);
        out.sort((a, b) -> Long.compare(a.line(), b.line()));
        return out;
    }

    private Pending read(ImportSourceReader.SourceRow row, DataImportRun run, RejectedSink rejected) {
        run.read.incrementAndGet();
        if (row.problem() != null) {
            reject(run, rejected, row.line(), row.problem(), row.values());
            return null;
        }
        ImportRowMapper.Mapped mapped = mapper.map(row.values());
        if (mapped.filtered()) {
            run.filtered.incrementAndGet();
            return null;
        }
        if (!mapped.accepted()) {
            reject(run, rejected, row.line(), String.join("; ", mapped.problems()), row.values());
            return null;
        }
        return new Pending(row.line(), row.values(), new LinkedHashMap<>(mapped.data()), new ArrayList<>());
    }

    private void apply(List<Pending> step, DataImportRun run, RejectedSink rejected, List<PreviewRow> preview) {
        resolveReferences(step);
        List<Pending> ready = new ArrayList<>();
        for (Pending pending : step) {
            if (pending.problems().isEmpty()) {
                ready.add(pending);
            } else {
                reject(run, rejected, pending.line(), String.join("; ", pending.problems()), pending.source());
            }
        }
        Map<List<String>, ConceptRecord> existing = definition.mode() == DataImportDefinition.Mode.INSERT
                ? new HashMap<>() : findExisting(ready);
        for (Pending pending : ready) {
            List<String> key = keyOf(pending.data());
            ConceptRecord current = key == null ? null : existing.get(key);
            try {
                if (current == null && definition.mode() == DataImportDefinition.Mode.UPDATE) {
                    run.notFound.incrementAndGet();
                    record(preview, pending, "skip", "no existing row has this key (mode update)");
                } else if (current == null && preview != null && key != null && dryRunCreatedKeys.contains(String.valueOf(key))) {
                    run.updated.incrementAndGet();
                    record(preview, pending, "update", "an earlier row of this file creates the same key");
                } else if (current == null) {
                    String id = UUID.randomUUID().toString();
                    Map<String, Object> data = new LinkedHashMap<>(pending.data());
                    data.put("id", id);
                    if (definition.runField() != null) {
                        data.put(definition.runField(), run.id());
                    }
                    if (preview == null) {
                        // an import carries the record's history: it may name any declared lifecycle state
                        ConceptRecord saved = AuthoredWrites.run(() -> gateway.save(
                                new ConceptWriteRequest(concept.getName(), id, null, data), context));
                        if (key != null) {
                            existing.put(key, saved);
                        }
                    } else if (key != null) {
                        dryRunCreatedKeys.add(String.valueOf(key));
                    }
                    run.created.incrementAndGet();
                    record(preview, pending, "create", null);
                } else {
                    Map<String, Object> merged = new LinkedHashMap<>(current.data());
                    boolean changed = false;
                    for (String field : definition.effectiveUpdateFields()) {
                        Object value = pending.data().get(field);
                        if (!sameValue(merged.get(field), value)) {
                            merged.put(field, value);
                            changed = true;
                        }
                    }
                    if (!changed) {
                        run.unchanged.incrementAndGet();
                        record(preview, pending, "unchanged", null);
                    } else {
                        if (preview == null) {
                            merged.put("id", current.id());
                            ConceptRecord saved = gateway.save(new ConceptWriteRequest(
                                    concept.getName(), current.id(), null, merged, current.rowVersion(), false), context);
                            existing.put(key, saved);
                        }
                        run.updated.incrementAndGet();
                        record(preview, pending, "update", null);
                    }
                }
            } catch (RuntimeException exception) {
                reject(run, rejected, pending.line(), gatewayMessage(exception), pending.source());
            }
        }
    }

    // ---------------------------------------------------------------- reference lookups

    private void resolveReferences(List<Pending> step) {
        for (Map.Entry<String, String> lookup : definition.referenceLookups().entrySet()) {
            String fieldName = lookup.getKey();
            String by = lookup.getValue();
            CompiledField field = mapper.field(fieldName);
            CompiledConcept target = field == null ? null : targetOf(field);
            if (target == null) {
                step.forEach(p -> p.problems().add(fieldName + ": the referenced concept is not in this app"));
                continue;
            }
            CompiledField byField = fieldOf(target, by);
            Map<String, Object> cache = referenceCache.computeIfAbsent(fieldName, k -> new HashMap<>());
            Set<Object> missing = new LinkedHashSet<>();
            for (Pending pending : step) {
                Object raw = pending.data().get(fieldName);
                if (raw == null) {
                    continue;
                }
                Object value;
                try {
                    value = ImportRowMapper.convert(raw, byField);
                } catch (IllegalArgumentException exception) {
                    pending.problems().add(fieldName + ": " + exception.getMessage());
                    continue;
                }
                if (!cache.containsKey(String.valueOf(value))) {
                    missing.add(value);
                }
            }
            for (List<Object> group : groups(new ArrayList<>(missing))) {
                for (Object value : group) {
                    cache.put(String.valueOf(value), null);
                }
                for (ConceptRecord record : queryAll(target.getName(), List.of(ConceptQuery.Filter.in(by, group)))) {
                    String found = String.valueOf(record.data().get(by));
                    Object previous = cache.get(found);
                    cache.put(found, previous == null ? record.id() : AMBIGUOUS);
                }
            }
            for (Pending pending : step) {
                Object raw = pending.data().get(fieldName);
                if (raw == null) {
                    continue;
                }
                Object value;
                try {
                    value = ImportRowMapper.convert(raw, byField);
                } catch (IllegalArgumentException exception) {
                    continue; // already recorded above
                }
                Object id = cache.get(String.valueOf(value));
                if (id == null) {
                    pending.problems().add(fieldName + ": no " + target.getName() + " has " + by + " = '" + value + "'");
                } else if (id == AMBIGUOUS) {
                    pending.problems().add(fieldName + ": more than one " + target.getName() + " has " + by + " = '"
                            + value + "' -- make " + by + " unique, or look up by another field");
                } else {
                    pending.data().put(fieldName, id);
                }
            }
        }
    }

    private static final Object AMBIGUOUS = new Object();

    private CompiledConcept targetOf(CompiledField field) {
        String target = field.getReferenceTarget();
        if (target == null) {
            return null;
        }
        CompiledConcept found = model.findConcept(target).orElse(null);
        if (found == null && !target.contains("::") && concept.getName().contains("::")) {
            found = model.findConcept(concept.getName().substring(0, concept.getName().indexOf("::")) + "::" + target).orElse(null);
        }
        return found;
    }

    private static CompiledField fieldOf(CompiledConcept target, String name) {
        for (CompiledField field : target.getFieldsInDeclaredOrder()) {
            if (field.getName().equals(name)) {
                return field;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- natural keys

    private List<String> keyOf(Map<String, Object> data) {
        if (definition.key().isEmpty()) {
            return null;
        }
        List<String> out = new ArrayList<>(definition.key().size());
        for (String field : definition.key()) {
            out.add(canonical(data.get(field)));
        }
        return out;
    }

    /**
     * The existing rows for every key in the step, in as few queries as the key allows: a key field
     * with one value across the whole step (a constant language, a tenant code) is an equality
     * filter; the field with the most distinct values is an IN list; the rest are matched here.
     */
    private Map<List<String>, ConceptRecord> findExisting(List<Pending> ready) {
        Map<List<String>, ConceptRecord> out = new HashMap<>();
        if (ready.isEmpty() || definition.key().isEmpty()) {
            return out;
        }
        Map<String, Set<Object>> distinct = new LinkedHashMap<>();
        for (String field : definition.key()) {
            distinct.put(field, new LinkedHashSet<>());
        }
        for (Pending pending : ready) {
            for (String field : definition.key()) {
                distinct.get(field).add(pending.data().get(field));
            }
        }
        String inField = null;
        List<ConceptQuery.Filter> fixed = new ArrayList<>();
        for (Map.Entry<String, Set<Object>> entry : distinct.entrySet()) {
            Set<Object> values = entry.getValue();
            if (values.size() == 1 && values.iterator().next() != null) {
                fixed.add(ConceptQuery.Filter.eq(entry.getKey(), values.iterator().next()));
            } else if (inField == null || values.size() > distinct.get(inField).size()) {
                inField = entry.getKey();
            }
        }
        Set<List<String>> wanted = new HashSet<>();
        ready.forEach(p -> wanted.add(keyOf(p.data())));
        List<List<Object>> groups = inField == null ? List.of(List.of())
                : groups(new ArrayList<>(nonNull(distinct.get(inField))));
        for (List<Object> group : groups) {
            List<ConceptQuery.Filter> filters = new ArrayList<>(fixed);
            if (inField != null) {
                if (group.isEmpty()) {
                    continue;
                }
                filters.add(ConceptQuery.Filter.in(inField, group));
            }
            for (ConceptRecord record : queryAll(concept.getName(), filters)) {
                List<String> key = keyOf(record.data());
                if (wanted.contains(key)) {
                    out.putIfAbsent(key, record);
                }
            }
        }
        return out;
    }

    private List<ConceptRecord> queryAll(String conceptName, List<ConceptQuery.Filter> filters) {
        List<ConceptRecord> out = new ArrayList<>();
        int offset = 0;
        while (true) {
            ConceptQuery query = new ConceptQuery(
                    filters, List.of(ConceptQuery.Sort.asc("id")), offset, ConceptQuery.MAX_LIMIT);
            // The import's own match keys, which may be fields nobody is shown.
            ConceptPage page = AuthoredWrites.run(() ->
                    gateway.query(new ConceptQueryRequest(conceptName, context.tenantId(), query), context));
            out.addAll(page.items());
            if (!page.hasMore() || page.items().isEmpty()) {
                return out;
            }
            offset += page.items().size();
        }
    }

    // ---------------------------------------------------------------- helpers

    private static List<List<Object>> groups(List<Object> values) {
        List<List<Object>> out = new ArrayList<>();
        for (int i = 0; i < values.size(); i += LOOKUP_GROUP) {
            out.add(new ArrayList<>(values.subList(i, Math.min(values.size(), i + LOOKUP_GROUP))));
        }
        return out;
    }

    private static Set<Object> nonNull(Set<Object> values) {
        Set<Object> out = new LinkedHashSet<>(values);
        out.remove(null);
        return out;
    }

    /** One textual form per value, so a stored 12 (Long) and a mapped 12 (Long or "12") are the same key. */
    private static String canonical(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            try {
                return new BigDecimal(number.toString()).stripTrailingZeros().toPlainString();
            } catch (NumberFormatException exception) {
                return number.toString();
            }
        }
        return String.valueOf(value);
    }

    private static boolean sameValue(Object a, Object b) {
        return Objects.equals(canonical(a), canonical(b));
    }

    private static void record(List<PreviewRow> preview, Pending pending, String action, String note) {
        if (preview != null) {
            preview.add(new PreviewRow(pending.line(), action, pending.data(), note == null ? List.of() : List.of(note)));
        }
    }

    private static void reject(DataImportRun run, RejectedSink sink, long line, String reason, Map<String, Object> values) {
        run.rejected.incrementAndGet();
        run.sampleRejected(line, reason, values);
        sink.reject(line, reason, values);
    }

    private static String gatewayMessage(RuntimeException exception) {
        String message = exception.getMessage();
        Throwable cause = exception.getCause();
        if ((message == null || message.isBlank()) && cause != null) {
            message = cause.getMessage();
        }
        return message == null || message.isBlank() ? exception.getClass().getSimpleName() : message;
    }
}
