package com.npdev.kernel.concepts;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * LNCH-5: the adapter-neutral query contract for a tenant-scoped concept list. It carries a filter
 * tree (AND-combined single-field comparisons -- the same {@code ==}/{@code !=}/comparison shapes the
 * legacy {@link ConceptQueryFilterSupport} understood, extended with ordered comparisons), sort keys,
 * and an offset/limit page window. A {@link ConceptStore} implements it once at the port: the JDBC
 * adapters compile it to parameterized SQL (LIMIT/OFFSET pushed to the database), while the in-memory
 * adapter evaluates the identical contract over the tenant's records via {@link ConceptQueryEngine}.
 *
 * <p>The point is the contract, not the engine: a generated grid that filters/sorts/pages a 100k-row
 * concept must not stream the whole table through the JVM and browser, so the store -- not a
 * post-fetch {@code .stream().filter()} -- is responsible for narrowing the result set.
 */
public record ConceptQuery(
        List<Filter> filters,
        List<Sort> sorts,
        int offset,
        int limit,
        CallerSearch callerSearch
) {
    /** Default page size when a caller does not specify a limit. */
    public static final int DEFAULT_LIMIT = 50;
    /** Hard ceiling so a single page can never request an unbounded scan. */
    public static final int MAX_LIMIT = 1000;
    /**
     * A caller's query that cannot be windowed in the store (the concept has a row rule, or a queried field has its own
     * read rule) is judged row by row; this is how many matching rows that judges before it says so
     * ({@link ConceptPage#truncated()}).
     */
    public static final int MAX_CALLER_SCAN_ROWS = 100 * MAX_LIMIT;

    /** The plain contract: no free text, and filter values are trusted as the model's own. */
    public ConceptQuery(List<Filter> filters, List<Sort> sorts, int offset, int limit) {
        this(filters, sorts, offset, limit, null);
    }

    /**
     * What a person's own list request adds to a query. The gateway resolves it and no store ever receives it:
     * <ul>
     *   <li>{@code text} (blank = none) is a case-insensitive substring search, OR-combined over {@code fields} and
     *       AND-combined with {@link #filters()}; {@code %} and {@code _} are ordinary characters;</li>
     *   <li>the text, the filters and the sort never work on a value this caller cannot read;</li>
     *   <li>{@code offset}, {@code limit} and the total count only the rows the caller may read.</li>
     * </ul>
     */
    public record CallerSearch(String text, List<String> fields) {
        public CallerSearch {
            text = text == null ? "" : text.trim();
            fields = fields == null ? List.of() : List.copyOf(fields);
        }

        public boolean hasText() {
            return !text.isEmpty();
        }
    }

    /** This query as a person's own list request -- see {@link CallerSearch}. */
    public ConceptQuery forCaller(String text, List<String> fields) {
        return new ConceptQuery(filters, sorts, offset, limit, new CallerSearch(text, fields));
    }

    /** The same query over another page window. */
    public ConceptQuery window(int windowOffset, int windowLimit) {
        return new ConceptQuery(filters, sorts, windowOffset, windowLimit, callerSearch);
    }

    public ConceptQuery {
        filters = filters == null ? List.of() : List.copyOf(filters);
        sorts = sorts == null ? List.of() : List.copyOf(sorts);
        if (offset < 0) {
            offset = 0;
        }
        if (limit <= 0) {
            limit = DEFAULT_LIMIT;
        } else if (limit > MAX_LIMIT) {
            limit = MAX_LIMIT;
        }
    }

    /** First page of {@link #DEFAULT_LIMIT} rows, no filter, no sort. */
    public static ConceptQuery firstPage() {
        return new ConceptQuery(List.of(), List.of(), 0, DEFAULT_LIMIT);
    }

    public enum Operator {
        EQ("=="), NEQ("!="), LT("<"), LTE("<="), GT(">"), GTE(">="),
        /**
         * RUN-28 (2026-08-25 remediation plan W2.2): case-insensitive, trimmed, STRING-CAST equality
         * -- the same rule {@code ConceptStore#uniqueValuesCollide} and the generated CRUD's own
         * (pre-pushdown) {@code uniqueValuesEqual} apply whenever either side is a {@link String}.
         * Unlike {@link #EQ}, this always compares the field's TEXTUAL representation (cast to text
         * first, even for a UUID/numeric/date column) -- correct for a caller whose comparison value
         * is inherently a string (a URL path segment, an HTML form field) and does not know or care
         * about the field's declared DSL type. {@link #EQ} stays untouched (native-typed, exact,
         * case-sensitive) for every existing caller.
         */
        EQ_CI("==~"),
        /** Case-insensitive substring match -- SQL {@code LIKE '%value%'} on the JDBC adapters. */
        CONTAINS("contains"),
        /** R4.3 (Roadmap Wave 1): case-insensitive prefix match -- SQL {@code LIKE 'value%'} on the
         *  JDBC adapters, same case-folding convention {@link #CONTAINS} already uses. */
        STARTS_WITH("startsWith"),
        /** R4.3: {@code field IN (v1, v2, ...)}. {@link Filter#value()} carries a non-empty
         *  {@code List<Object>} -- each element is bound as its own parameter (never spliced),
         *  via {@code SqlDialect#inPlaceholders}. */
        IN("in"),
        /** R4.3: {@code field IS NULL}. {@link Filter#value()} is unused (conventionally {@code null}). */
        IS_NULL("is null"),
        /** R4.3: {@code field IS NOT NULL}. {@link Filter#value()} is unused (conventionally {@code null}). */
        IS_NOT_NULL("is not null"),
        /**
         * FORM P3-T4: the great-circle distance between two coordinates, compared with a radius --
         * {@code withinKm(lat1, lng1, lat2, lng2, km)} and {@code distanceKm(...) <op> km}.
         * {@link Filter#value()} is a {@link Distance}; {@link Filter#field()} is its first field
         * operand, or {@link Distance#SENTINEL_FIELD} when all four coordinates are values. A store
         * renders it with {@code SqlDialect#greatCircleKm}; an in-memory adapter calls
         * {@link Distance#matches}. A missing coordinate makes the clause false (SQL NULL semantics).
         */
        DISTANCE_KM("distanceKm"),
        /**
         * R4.3: NOT a real per-field comparison -- a MARKER that carries this query's whole
         * OR-of-AND predicate ({@code QueryPredicateGrammar}'s v2 grammar) without changing
         * {@link ConceptQuery}'s own record shape, which generated code across every existing
         * FinalApp constructs positionally
         * ({@code business-concept-crud-controller.mustache}: {@code new ConceptQuery(filters,
         * sorts, offset, limit)}) -- widening that constructor's arity would break every already-
         * generated app's compiled call site, which this feature must not do.
         *
         * <p>When present, {@link Filter#value()} is a {@code List<List<Filter>>}: the OUTER list's
         * groups are OR-combined, each INNER list's clauses are AND-combined -- exactly the shape
         * {@code QueryPredicateGrammar#parseGroups} parses and
         * {@code ConceptQueryPredicateCompiler#compileToConceptQueryFilters} produces. A query built
         * this way carries NO other filter alongside the marker -- {@link Filter#orGroups} is the
         * only supported constructor, and a store is entitled to assume the marker is alone in
         * {@link ConceptQuery#filters()} when present, exactly as
         * {@code JdbcBusinessConceptStore} does.
         */
        OR_GROUPS("__or_groups__");

        private final String token;

        Operator(String token) {
            this.token = token;
        }

        public String token() {
            return token;
        }
    }

    /**
     * A single predicate entry. For every operator except {@link Operator#OR_GROUPS}, {@code field}
     * names the column to compare -- either a plain field name (unchanged since LNCH-5) or, as of
     * R4.3, a reference-path join string in {@code com.npdev.dsl.v1.query.GroupByJoinGrammar}'s own
     * dotted/context-qualified shape ({@code "lote.produtoId"}, {@code "inventory::lote.produtoId"}),
     * bounded at the same {@code GroupByJoinGrammar#MAX_JOIN_HOPS} hops a {@code groupBy} path is --
     * resolved by a store via the identical join machinery a {@code groupBy} join already uses (see
     * {@code JdbcBusinessConceptStore#registerJoinChain}), so a predicate join and a {@code groupBy}
     * join to the same reference chain are deduplicated into one SQL {@code JOIN}.
     *
     * <p>All filters in a {@link ConceptQuery#filters()} list are AND-combined, UNLESS the list is
     * exactly one {@link Operator#OR_GROUPS} marker (see that constant's own javadoc), which is the
     * only way to express a top-level OR.
     */
    public record Filter(String field, Operator operator, Object value) {
        public Filter {
            field = requireField(field);
            operator = Objects.requireNonNull(operator, "operator");
        }

        public static Filter eq(String field, Object value) {
            return new Filter(field, Operator.EQ, value);
        }

        /** RUN-28: {@code field ==~ value} -- case-insensitive, trimmed, string-cast equality. See
         *  {@link Operator#EQ_CI}'s own javadoc for exactly when to prefer this over {@link #eq}. */
        public static Filter eqCaseInsensitive(String field, Object value) {
            return new Filter(field, Operator.EQ_CI, value);
        }

        /** R4.3: {@code field startsWith value} (case-insensitive prefix match). */
        public static Filter startsWith(String field, Object value) {
            return new Filter(field, Operator.STARTS_WITH, value);
        }

        /** R4.3: {@code field in (values...)}. {@code values} must be non-empty -- an empty IN list
         *  is a caller bug refused here rather than silently rendered as "no rows match". */
        public static Filter in(String field, List<Object> values) {
            if (values == null || values.isEmpty()) {
                throw new IllegalArgumentException("Filter.in(" + field + ") requires at least one value");
            }
            return new Filter(field, Operator.IN, List.copyOf(values));
        }

        /** R4.3: {@code field is null}. */
        public static Filter isNull(String field) {
            return new Filter(field, Operator.IS_NULL, null);
        }

        /** R4.3: {@code field is not null}. */
        public static Filter isNotNull(String field) {
            return new Filter(field, Operator.IS_NOT_NULL, null);
        }

        /** FORM P3-T4: a {@link Operator#DISTANCE_KM} clause. */
        public static Filter distanceKm(Distance distance) {
            Objects.requireNonNull(distance, "distance");
            return new Filter(distance.firstFieldOrSentinel(), Operator.DISTANCE_KM, distance);
        }

        /**
         * R4.3: wraps {@code groups} (OR-of-AND clause groups; each inner list is AND-combined, the
         * outer list is OR-combined) as the sole entry of a {@link ConceptQuery}'s {@code filters}
         * list -- see {@link Operator#OR_GROUPS}'s own javadoc for why this exists instead of a
         * wider {@link ConceptQuery} record shape.
         *
         * @throws IllegalArgumentException if {@code groups} is null/empty, or any group is empty
         */
        public static Filter orGroups(List<List<Filter>> groups) {
            if (groups == null || groups.isEmpty()) {
                throw new IllegalArgumentException("Filter.orGroups requires at least one group");
            }
            List<List<Filter>> copy = new java.util.ArrayList<>();
            for (List<Filter> group : groups) {
                if (group == null || group.isEmpty()) {
                    throw new IllegalArgumentException("Filter.orGroups: every group must have at least one clause");
                }
                copy.add(List.copyOf(group));
            }
            return new Filter("__or_groups__", Operator.OR_GROUPS, List.copyOf(copy));
        }
    }

    /** How a {@link Distance} is compared with its radius. {@code withinKm} is {@link #LTE}. */
    public enum DistanceCmp {
        LT, LTE, GT, GTE
    }

    /**
     * One coordinate of a {@link Distance}: either a field of the row (a plain name or a reference path,
     * resolved by the store) or an already-resolved value (a bound parameter, a caller value, a literal).
     */
    public record DistanceOperand(String field, Object value) {
        public static DistanceOperand ofField(String field) {
            return new DistanceOperand(Objects.requireNonNull(field, "field"), null);
        }

        public static DistanceOperand ofValue(Object value) {
            return new DistanceOperand(null, value);
        }

        public boolean isField() {
            return field != null;
        }
    }

    /**
     * FORM P3-T4: {@code distance(lat1, lng1, lat2, lng2) <cmp> km}. The distance is the haversine on a
     * mean Earth radius of 6371 km, rounded to metres -- the SAME value {@code distanceKm()} computes in
     * the expression language ({@code StdlibFunctions#distanceKmBetween}), which is what keeps the SQL a
     * store renders and the in-memory evaluation answering alike.
     */
    public record Distance(DistanceOperand lat1, DistanceOperand lng1, DistanceOperand lat2, DistanceOperand lng2,
                           DistanceCmp cmp, Object km) {
        /** The {@link Filter#field()} of a clause whose four coordinates are all values. */
        public static final String SENTINEL_FIELD = "__distance__";

        public Distance {
            Objects.requireNonNull(lat1, "lat1");
            Objects.requireNonNull(lng1, "lng1");
            Objects.requireNonNull(lat2, "lat2");
            Objects.requireNonNull(lng2, "lng2");
            Objects.requireNonNull(cmp, "cmp");
        }

        public List<DistanceOperand> coordinates() {
            return List.of(lat1, lng1, lat2, lng2);
        }

        String firstFieldOrSentinel() {
            for (DistanceOperand operand : coordinates()) {
                if (operand.isField()) {
                    return operand.field();
                }
            }
            return SENTINEL_FIELD;
        }

        /** In-memory evaluation; {@code read} resolves a field operand to its value. A missing coordinate or radius is false. */
        public boolean matches(java.util.function.Function<String, Object> read) {
            java.math.BigDecimal distance = com.npdev.dsl.v1.expr.StdlibFunctions.distanceKmBetween(
                    valueOf(lat1, read), valueOf(lng1, read), valueOf(lat2, read), valueOf(lng2, read));
            java.math.BigDecimal limit = decimal(km);
            if (distance == null || limit == null) {
                return false;
            }
            int order = distance.compareTo(limit);
            return switch (cmp) {
                case LT -> order < 0;
                case LTE -> order <= 0;
                case GT -> order > 0;
                case GTE -> order >= 0;
            };
        }

        private static Object valueOf(DistanceOperand operand, java.util.function.Function<String, Object> read) {
            return operand.isField() ? read.apply(operand.field()) : operand.value();
        }

        private static java.math.BigDecimal decimal(Object value) {
            if (value == null) {
                return null;
            }
            try {
                return value instanceof java.math.BigDecimal big ? big : new java.math.BigDecimal(value.toString().trim());
            } catch (NumberFormatException notANumber) {
                return null;
            }
        }
    }

    /** A single sort key; multiple sorts apply as a stable, left-to-right ordering. */
    public record Sort(String field, boolean descending) {
        public Sort {
            field = requireField(field);
        }

        public static Sort asc(String field) {
            return new Sort(field, false);
        }

        public static Sort desc(String field) {
            return new Sort(field, true);
        }
    }

    private static String requireField(String field) {
        if (field == null || field.isBlank()) {
            throw new IllegalArgumentException("query field must be non-blank");
        }
        return field.trim();
    }

    /** Lower-cased field name, for case-insensitive whitelist lookups in an adapter. */
    static String normalizeField(String field) {
        return field == null ? "" : field.trim().toLowerCase(Locale.ROOT);
    }
}
