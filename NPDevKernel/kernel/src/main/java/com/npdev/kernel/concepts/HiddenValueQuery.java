package com.npdev.kernel.concepts;

import com.npdev.dsl.v1.query.GroupByJoinGrammar;
import com.npdev.kernel.ports.ConceptStore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A value a caller is not shown on a record does not answer through a query over that record either: not a total, a
 * group, a filter or a sort. This class says which parts of a query ask about such a value, and runs a list query
 * whose filters do.
 */
final class HiddenValueQuery {

    /** A field the caller is not shown, and the concept it is a field of. */
    record Hidden(String concept, String field) {
    }

    private final ConceptStore store;
    private final ConceptGatewaySemanticPolicy policy;
    private final ConceptGatewaySemanticPolicy.ParentRecordLookup parents;
    private final ConceptGatewayRequestContext context;

    HiddenValueQuery(ConceptStore store, ConceptGatewaySemanticPolicy policy,
                     ConceptGatewaySemanticPolicy.ParentRecordLookup parents, ConceptGatewayRequestContext context) {
        this.store = store;
        this.policy = policy;
        this.parents = parents;
        this.context = context;
    }

    /** The first field along {@code path} (a field, or a join path) the caller is not shown on every record. */
    Optional<Hidden> hiddenAlong(String conceptName, String path) {
        GroupByJoinGrammar.Target target;
        try {
            target = GroupByJoinGrammar.parse(path);
        } catch (GroupByJoinGrammar.UnsupportedGroupByPathException notAPath) {
            return hidden(conceptName, path);
        }
        if (!(target instanceof GroupByJoinGrammar.Target.Join join)) {
            return hidden(conceptName, ((GroupByJoinGrammar.Target.Direct) target).field());
        }
        String current = conceptName;
        for (String referenceField : join.referenceFields()) {
            Optional<Hidden> found = hidden(current, referenceField);
            String next = policy.resolveReferenceTarget(current, referenceField).orElse(null);
            if (found.isPresent() || next == null) {
                return found;
            }
            current = next;
        }
        return hidden(current, join.targetField());
    }

    private Optional<Hidden> hidden(String conceptName, String field) {
        return notShown(conceptName).contains(lower(field))
                ? Optional.of(new Hidden(conceptName, field))
                : Optional.empty();
    }

    private Set<String> notShown(String conceptName) {
        return policy.fieldsNotShownOnEveryRecord(conceptName, context.executionContext());
    }

    /** {@code sorts} without the ones that would order records by a value the caller is not shown. */
    List<ConceptQuery.Sort> shownSorts(String conceptName, List<ConceptQuery.Sort> sorts) {
        return sorts.stream().filter(sort -> hiddenAlong(conceptName, sort.field()).isEmpty()).toList();
    }

    boolean asksAboutHidden(String conceptName, List<ConceptQuery.Filter> filters) {
        return fieldsOf(filters).stream().anyMatch(path -> hiddenAlong(conceptName, path).isPresent());
    }

    /** Every field path the filters read, including those inside an OR predicate and a distance. */
    static List<String> fieldsOf(List<ConceptQuery.Filter> filters) {
        List<String> fields = new ArrayList<>();
        for (ConceptQuery.Filter filter : filters) {
            if (filter.operator() == ConceptQuery.Operator.OR_GROUPS) {
                for (List<ConceptQuery.Filter> group : groups(filter)) {
                    fields.addAll(fieldsOf(group));
                }
            } else {
                fields.addAll(CallerQueryExecutor.referencedFields(filter));
            }
        }
        return fields;
    }

    @SuppressWarnings("unchecked")
    private static List<List<ConceptQuery.Filter>> groups(ConceptQuery.Filter orGroups) {
        return (List<List<ConceptQuery.Filter>>) orGroups.value();
    }

    /**
     * A list query whose filters read a hidden value: a record matches only on values the caller is shown on that
     * record. Bounded like a person's list request ({@link ConceptQuery#MAX_CALLER_SCAN_ROWS}).
     */
    ConceptPage run(String tenantId, String conceptName, ConceptQuery query, List<ConceptQuery.Sort> sorts) {
        List<ConceptRecord> window = new ArrayList<>();
        long matched = 0;
        boolean truncated = false;
        for (int offset = 0; ; offset += ConceptQuery.MAX_LIMIT) {
            ConceptPage page = store.query(tenantId, conceptName,
                    new ConceptQuery(query.filters(), sorts, offset, ConceptQuery.MAX_LIMIT));
            parents.prefetch(tenantId, conceptName, page.items());
            for (ConceptRecord item : page.items()) {
                if (!policy.isRowReadable(item, context, parents) || !matchesOnShown(conceptName, item, query)) {
                    continue;
                }
                if (matched >= query.offset() && window.size() < query.limit()) {
                    window.add(policy.filterVisibleFields(item, context));
                }
                matched++;
            }
            if (!page.hasMore() || page.items().isEmpty()) {
                break;
            }
            if (offset + ConceptQuery.MAX_LIMIT >= ConceptQuery.MAX_CALLER_SCAN_ROWS) {
                truncated = true;
                break;
            }
        }
        boolean hasMore = (long) query.offset() + window.size() < matched;
        return new ConceptPage(window, matched, hasMore, truncated);
    }

    /** The store matched the stored values; this asks whether the caller is shown what it matched on. */
    private boolean matchesOnShown(String conceptName, ConceptRecord item, ConceptQuery query) {
        List<ConceptQuery.Filter> filters = query.filters();
        if (filters.size() != 1 || filters.get(0).operator() != ConceptQuery.Operator.OR_GROUPS) {
            return isShown(conceptName, item, filters);
        }
        for (List<ConceptQuery.Filter> group : groups(filters.get(0))) {
            // Which group the store matched on is not said, so each one is asked again here.
            if (isShown(conceptName, item, group) && ConceptQueryEngine.matchesAll(item, group)) {
                return true;
            }
        }
        return false;
    }

    /** Whether the caller is shown, on this record, every value {@code clauses} read. */
    private boolean isShown(String conceptName, ConceptRecord item, List<ConceptQuery.Filter> clauses) {
        for (String path : fieldsOf(clauses)) {
            if (hiddenAlong(conceptName, path).isEmpty()) {
                continue;
            }
            // A related record's field is not judged record by record, so a hidden one never matches.
            if (path.indexOf('.') >= 0 || path.contains("::") || !shownOn(conceptName, item, path)) {
                return false;
            }
        }
        return true;
    }

    private boolean shownOn(String conceptName, ConceptRecord item, String field) {
        // The record is given a value for the field when it holds none, so "not shown" does not read as "not set".
        String name = policy.withDeclaredFieldNames(conceptName, Map.of(field, ""), item.data())
                .keySet().iterator().next();
        String key = item.data().keySet().stream().filter(name::equalsIgnoreCase).findFirst().orElse(name);
        Map<String, Object> data = new LinkedHashMap<>(item.data());
        data.putIfAbsent(key, "");
        return policy.filterVisibleFields(new ConceptRecord(
                        item.conceptName(), item.id(), item.tenantId(), data, item.rowVersion()), context)
                .data().containsKey(key);
    }

    private static String lower(String text) {
        return text.toLowerCase(Locale.ROOT);
    }
}
