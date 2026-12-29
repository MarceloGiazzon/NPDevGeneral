package com.npdev.kernel.concepts;

import com.npdev.kernel.ports.ConceptStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Runs a person's own list request ({@link ConceptQuery.CallerSearch}) for {@link DefaultConceptGateway#query}, after
 * tenant and permission were enforced. The store applies tenant and soft delete as for any query; this class keeps the
 * search, the filters and the sort away from values the caller cannot read, and keeps the window and the total about
 * the rows they may read.
 *
 * <p>Two paths. With no row rule on the concept and no queried field carrying its own read rule, the store answers
 * with one windowed query (SQL {@code LIMIT}/{@code OFFSET}). Otherwise the store is read in
 * {@link ConceptQuery#MAX_LIMIT}-row windows and every row is judged by the same {@code isRowReadable} /
 * {@code filterVisibleFields} a normal read uses, up to {@link ConceptQuery#MAX_CALLER_SCAN_ROWS} rows.</p>
 */
final class CallerQueryExecutor {

    private final ConceptStore store;
    private final ConceptGatewaySemanticPolicy policy;
    private final ConceptGatewaySemanticPolicy.ParentRecordLookup parents;

    CallerQueryExecutor(
            ConceptStore store, ConceptGatewaySemanticPolicy policy,
            ConceptGatewaySemanticPolicy.ParentRecordLookup parents) {
        this.store = store;
        this.policy = policy;
        this.parents = parents;
    }

    /** @throws IllegalArgumentException for an OR predicate or a related record's field among the filters */
    ConceptPage run(String tenantId, String conceptName, ConceptQuery query, ConceptGatewayRequestContext context) {
        ConceptQuery.CallerSearch search = query.callerSearch();
        Set<String> never = policy.neverReadableFields(conceptName);
        Set<String> perRecord = policy.recordDependentReadFields(conceptName);

        boolean judgeValues = false;
        for (ConceptQuery.Filter filter : query.filters()) {
            if (filter.operator() == ConceptQuery.Operator.OR_GROUPS) {
                throw new IllegalArgumentException("A list query takes AND-combined filters only");
            }
            for (String field : referencedFields(filter)) {
                if (field.indexOf('.') >= 0 || field.contains("::")) {
                    // The other concept's own field and row rules are not judged here, so a join could probe them.
                    throw new IllegalArgumentException(
                            "A list query cannot filter on a related record's field: " + field);
                }
                if (never.contains(lower(field))) {
                    return empty();
                }
                judgeValues = judgeValues || perRecord.contains(lower(field));
            }
        }
        List<String> searchFields = search.fields().stream().filter(field -> !never.contains(lower(field))).toList();
        if (search.hasText()) {
            if (searchFields.isEmpty()) {
                return empty();
            }
            judgeValues = judgeValues || searchFields.stream().anyMatch(field -> perRecord.contains(lower(field)));
        }
        List<ConceptQuery.Sort> sorts = query.sorts().stream()
                .filter(sort -> !never.contains(lower(sort.field())))
                .toList();
        List<ConceptQuery.Filter> stored = search.hasText()
                ? withSearch(query.filters(), searchFields, search.text())
                : query.filters();

        if (!judgeValues && !policy.hasRowReadScope(conceptName)) {
            ConceptPage page = store.query(tenantId, conceptName,
                    new ConceptQuery(stored, sorts, query.offset(), query.limit()));
            parents.prefetch(tenantId, conceptName, page.items());
            List<ConceptRecord> visible = new ArrayList<>(page.items().size());
            for (ConceptRecord item : page.items()) {
                if (policy.isRowReadable(item, context, parents)) {
                    visible.add(policy.filterVisibleFields(item, context));
                }
            }
            return new ConceptPage(visible, page.total(), page.hasMore());
        }

        List<ConceptRecord> window = new ArrayList<>();
        long matched = 0;
        boolean truncated = false;
        for (int offset = 0; ; offset += ConceptQuery.MAX_LIMIT) {
            ConceptPage page = store.query(tenantId, conceptName,
                    new ConceptQuery(stored, sorts, offset, ConceptQuery.MAX_LIMIT));
            parents.prefetch(tenantId, conceptName, page.items());
            for (ConceptRecord item : page.items()) {
                if (!policy.isRowReadable(item, context, parents)) {
                    continue;
                }
                ConceptRecord seen = policy.filterVisibleFields(item, context);
                if (judgeValues && !matchesWhatIsSeen(item, seen, query.filters(), search, searchFields, perRecord)) {
                    continue;
                }
                if (matched >= query.offset() && window.size() < query.limit()) {
                    window.add(seen);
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

    private static ConceptPage empty() {
        return new ConceptPage(List.of(), 0, false);
    }

    /** {@code filters AND (field1 CONTAINS text OR field2 CONTAINS text ...)}, as the OR-of-AND the stores render. */
    private static List<ConceptQuery.Filter> withSearch(
            List<ConceptQuery.Filter> filters, List<String> searchFields, String text) {
        List<List<ConceptQuery.Filter>> groups = new ArrayList<>(searchFields.size());
        for (String field : searchFields) {
            List<ConceptQuery.Filter> group = new ArrayList<>(filters);
            group.add(new ConceptQuery.Filter(field, ConceptQuery.Operator.CONTAINS, text));
            groups.add(group);
        }
        return List.of(ConceptQuery.Filter.orGroups(groups));
    }

    /** The store matched the stored values; this asks whether the caller can see what it matched on. */
    private static boolean matchesWhatIsSeen(
            ConceptRecord stored, ConceptRecord seen, List<ConceptQuery.Filter> filters,
            ConceptQuery.CallerSearch search, List<String> searchFields, Set<String> perRecord) {
        for (ConceptQuery.Filter filter : filters) {
            for (String field : referencedFields(filter)) {
                if (perRecord.contains(lower(field)) && key(stored.data(), field) != null
                        && key(seen.data(), field) == null) {
                    return false;
                }
            }
        }
        if (!search.hasText()) {
            return true;
        }
        String needle = lower(search.text());
        for (String field : searchFields) {
            String key = key(seen.data(), field);
            Object value = key == null ? null : seen.data().get(key);
            if (value != null && lower(String.valueOf(value)).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /** The record key holding {@code field} (stores match a query field by name without case), or {@code null}. */
    private static String key(Map<String, Object> data, String field) {
        if (data.containsKey(field)) {
            return field;
        }
        for (String candidate : data.keySet()) {
            if (candidate.equalsIgnoreCase(field)) {
                return candidate;
            }
        }
        return null;
    }

    private static List<String> referencedFields(ConceptQuery.Filter filter) {
        if (filter.value() instanceof ConceptQuery.Distance distance) {
            return distance.coordinates().stream()
                    .filter(ConceptQuery.DistanceOperand::isField)
                    .map(ConceptQuery.DistanceOperand::field)
                    .toList();
        }
        return List.of(filter.field());
    }

    private static String lower(String text) {
        return text.toLowerCase(Locale.ROOT);
    }
}
