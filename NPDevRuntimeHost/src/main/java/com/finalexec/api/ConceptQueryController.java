package com.finalexec.api;

import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.ReferenceLabelSpec;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import com.npdev.runtime.support.GeneratedCrudRuntimeSupport;
import org.springframework.beans.factory.annotation.Autowired;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptGatewaySemanticException;
import com.npdev.kernel.concepts.ConceptReadRequest;
import com.npdev.kernel.concepts.ConceptPage;
import com.npdev.kernel.concepts.ConceptQuery;
import com.npdev.kernel.concepts.ConceptQueryRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptWriteRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * LNCH-5: a server-side paged, filtered, sorted list over the generic concept surface, pushing the
 * window down to the store (SQL {@code LIMIT}/{@code OFFSET} on JDBC) via
 * {@link ConceptGateway#query} instead of the generated CRUD controller's fetch-all-then-slice. A
 * grid over a 100k-row concept therefore streams one page, not the whole table.
 *
 * <p>{@code GET /api/v1/concepts/{concept}/page} accepts {@code offset}/{@code limit} (or Spring-style
 * {@code page}/{@code size}), {@code sort} + {@code direction}, {@code filter} (the grid's free-text
 * search, over the concept's string and enum fields), and every other query parameter as an
 * equality filter on that field. It returns {@code {items, total, hasMore, offset, limit}}. Tenant,
 * permission, row-rule and field-visibility enforcement are the gateway's, identical to a normal list
 * ({@link ConceptQuery.CallerSearch}); the JDBC store rejects filter/sort fields that are not declared
 * columns, so this is not an injection surface. {@code where} is refused here (400) rather than ignored:
 * it belongs to {@code GET /api/concepts/{name}}.
 */
@RestController
@RequestMapping({"/api/v1/concepts", "/api/concepts"})
public class ConceptQueryController {

    private static final Set<String> RESERVED_PARAMS =
            Set.of("offset", "limit", "page", "size", "sort", "direction", "filter", "where");

    private final RuntimeContextService runtimeContextService;
    private final ConceptGateway conceptGateway;
    private final ModelHolder modelHolder;
    private final GeneratedCrudRuntimeSupport crudSupport;

    /** No two-argument constructor on purpose: every caller states its role gate, so the routes below never run unguarded. */
    @Autowired
    public ConceptQueryController(
            RuntimeContextService runtimeContextService,
            ConceptGateway conceptGateway,
            ModelHolder modelHolder,
            GeneratedCrudRuntimeSupport crudSupport
    ) {
        this.runtimeContextService = runtimeContextService;
        this.conceptGateway = conceptGateway;
        this.modelHolder = modelHolder;
        this.crudSupport = crudSupport;
    }

    // --- Label-only reference lookup -------------------------------------------------------------

    /** At most this many reference values per {@code /_labels} call. */
    static final int MAX_LABEL_IDS = 50;
    /** Pointer proof pages through at most this many {@link ConceptQuery#MAX_LIMIT}-row windows of the source. */
    static final int POINTER_PROOF_MAX_PAGES = 5;
    static final String VIA_LABEL_KEY = "__viaLabel";

    /**
     * Label-only reference lookup: whoever may read a SOURCE record (Lot) sees the display label of the record its
     * reference field points at (Warehouse), without read on the target concept -- and nothing else of it.
     *
     * <p>{@code GET /api/concepts/_labels?from=<SourceConcept>.<field>&ids=v1,v2,...} (ids also repeatable, at most
     * {@value #MAX_LABEL_IDS}). Every id must pass, in order: an authenticated caller; {@code from} names a reference
     * field of a persisted concept whose target is persisted (else 404) and not a built-in platform concept (else
     * 403); the caller's role may READ the source (the CRUD service's own {@code isCrudPermitted}, else 403);
     * POINTER PROOF -- a source row the caller can actually see (tenant, row-level {@code access.read}, field
     * visibility all applied by the gateway) holds that exact value in {@code field}; the target row read through
     * the gateway's label-only read ({@code readForLabel}/{@code queryForLabel}: tenant, field visibility incl.
     * {@code sensitive}, soft delete -- but NOT the target concept's own {@code access.read}, which in the packs is
     * where a role is kept out of the target; the pointer proof above is the authorization) exists.
     * Only the anchor/id and the label fields ({@code displayTemplate}'s placeholders, else the one display field --
     * {@link ReferenceLabelSpec#labelFields}) are projected; a satellite target adds {@code __viaLabel}, its base
     * record's display field, read the same way. An id failing any check, or throwing, is simply absent from
     * {@code rows} -- "forbidden" and "does not exist" are indistinguishable.
     */
    @GetMapping("/_labels")
    public Map<String, Object> labels(HttpServletRequest request,
                                      @RequestParam(name = "from", required = false) String from) {
        if (conceptGateway == null || modelHolder == null || crudSupport == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "label lookup not configured");
        }
        ExecutionContext context = runtimeContextService.currentContext(request);
        if (context == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "unauthorized");
        }
        List<String> ids = parseLabelIds(request.getParameterValues("ids"));
        if (from == null || from.isBlank() || from.lastIndexOf('.') <= 0 || from.lastIndexOf('.') == from.length() - 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "from must be <SourceConcept>.<field>");
        }
        String sourceName = from.substring(0, from.lastIndexOf('.')).trim();
        String fieldName = from.substring(from.lastIndexOf('.') + 1).trim();

        Map<String, CompiledConcept> concepts = ReferenceLabelSpec.persistedConceptsByName(modelHolder.get());
        CompiledConcept source = concepts.get(sourceName);
        CompiledField field = source == null ? null : fieldNamed(source, fieldName);
        String targetName = field == null ? null : ReferenceLabelSpec.referenceTarget(field, concepts);
        CompiledConcept target = targetName == null ? null : concepts.get(targetName);
        if (target == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "unknown reference: " + from);
        }
        if (field.getReferenceSemantics() != null && field.getReferenceSemantics().isMultiple()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "multi-valued reference has no label lookup: " + from);
        }
        if (ReferenceLabelSpec.isBuiltinPackConcept(target.getName())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "labels of a built-in concept are never disclosed");
        }
        if (!crudSupport.isCrudPermitted(source.getName(), "READ", context)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden: " + source.getName() + ".READ");
        }

        String targetIdField = ReferenceLabelSpec.idField(target).getName();
        String anchorField = ReferenceLabelSpec.anchorField(field, target);
        String displayField = ReferenceLabelSpec.displayField(field, target);
        String displayTemplate = ReferenceLabelSpec.declaredDisplayTemplate(field);
        List<String> labelFields = ReferenceLabelSpec.labelFields(field, target);
        Optional<ReferenceLabelSpec.LabelVia> labelVia = ReferenceLabelSpec.labelVia(target, concepts)
                .filter(via -> !ReferenceLabelSpec.isBuiltinPackConcept(via.baseConcept()));

        // A reference matched on a business-key anchor (`via`) gets no label this way: the anchor is enumerable (WH-01,
        // WH-02, ...) and need not be unique, so a caller who may write the source could walk the whole target table through
        // this route, and the row the label came from could be one outside the caller's scope. No pack declares `via` today;
        // such a reference keeps the quiet `<missing: id>` / raw-id fallback. Plain id references are the supported case.
        boolean anchored = !anchorField.equals(targetIdField);
        Set<String> proven = anchored ? Set.of() : provenPointers(source, field.getName(), ids, context);
        Map<String, ConceptRecord> targets = proven.isEmpty()
                ? Map.of()
                : readTargets(target, proven, context);

        Map<String, Object> rows = new LinkedHashMap<>();
        for (String id : ids) {
            ConceptRecord record = targets.get(id);
            if (record == null) {
                continue;
            }
            try {
                Map<String, Object> row = projectLabelRow(record, anchorField, targetIdField, labelFields);
                if (labelVia.isPresent()) {
                    String viaLabel = viaLabel(labelVia.get(), record, context);
                    if (viaLabel != null) {
                        row.put(VIA_LABEL_KEY, viaLabel);
                    }
                }
                if (row.containsKey(VIA_LABEL_KEY) || labelFields.stream().anyMatch(row::containsKey)) {
                    rows.put(id, row);
                }
            } catch (RuntimeException failClosed) {
                // any failure while evaluating one id leaves that id out
            }
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("displayField", displayField);
        response.put("displayFields", labelFields);
        response.put("displayTemplate", displayTemplate == null ? "" : displayTemplate);
        response.put("targetIdField", targetIdField);
        response.put("anchorField", anchorField);
        response.put("rows", rows);
        return response;
    }

    // --- Per-row action hints --------------------------------------------------------------------

    /** At most this many ids per {@code /_can} call (a screen sends the rows it is showing). */
    static final int MAX_CAN_IDS = 100;

    /**
     * REG-366: which of these rows the caller could update and delete RIGHT NOW -- a HINT so a screen can hide an Edit or
     * Delete the server would refuse (a concept whose {@code access.write} / {@code access.delete} depends on the stored
     * row: its status, owner, parent).
     * {@code GET /api/concepts/_can?concept=<Concept>&ids=a,b,...} (ids also repeatable, at most {@value #MAX_CAN_IDS})
     * answers {@code {concept, update: {<id>: true|false}, delete: {<id>: true|false}}}.
     *
     * <p>Nothing here decides anything: the write itself still enforces every gate, and a row the caller cannot read
     * answers {@code false} exactly like a missing id, so the route reveals nothing a read would not. The caller must be
     * authenticated and hold READ on the concept (else 401 / 403); an unknown concept is 404. An id the gateway cannot
     * judge is simply absent: the screen keeps its button and the write decides. {@code update} is the role's UPDATE and
     * the row rule on the row as stored; field rules, the lifecycle and invariants judge the values actually sent.
     */
    @GetMapping("/_can")
    public Map<String, Object> can(HttpServletRequest request,
                                   @RequestParam(name = "concept", required = false) String concept) {
        if (conceptGateway == null || modelHolder == null || crudSupport == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "action hints not configured");
        }
        ExecutionContext context = runtimeContextService.currentContext(request);
        if (context == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "unauthorized");
        }
        List<String> ids = parseIds(request.getParameterValues("ids"), MAX_CAN_IDS);
        CompiledConcept target = concept == null || concept.isBlank()
                ? null
                : ReferenceLabelSpec.persistedConceptsByName(modelHolder.get()).get(concept.trim());
        if (target == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "unknown concept");
        }
        if (!crudSupport.isCrudPermitted(target.getName(), "READ", context)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden: " + target.getName() + ".READ");
        }
        Map<String, Boolean> updatable = new LinkedHashMap<>();
        Map<String, Boolean> deletable = new LinkedHashMap<>();
        // The generated update asks the role before the row, so the hint does too.
        boolean roleMayUpdate = crudSupport.isCrudPermitted(target.getName(), "UPDATE", context);
        try {
            conceptGateway.rowRights(target.getName(), ids, context.tenantId(), context).forEach((id, rights) -> {
                updatable.put(id, roleMayUpdate && rights.update());
                deletable.put(id, rights.delete());
            });
        } catch (RuntimeException unknown) {
            // no answers: the screen keeps its buttons and the writes decide
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("concept", target.getName());
        response.put("update", updatable);
        response.put("delete", deletable);
        return response;
    }

    /** The batch route's row id as the UUID the CRUD payload builder takes; null for a non-UUID id. */
    private static java.util.UUID uuidOrNull(String id) {
        try {
            return id == null ? null : java.util.UUID.fromString(id);
        } catch (IllegalArgumentException notAUuid) {
            return null;
        }
    }

    /** {@code ids} from one comma-separated and/or repeated parameter: trimmed, blanks dropped, deduplicated, order
     *  kept; none or more than {@value #MAX_LABEL_IDS} is a 400. */
    static List<String> parseLabelIds(String[] raw) {
        return parseIds(raw, MAX_LABEL_IDS);
    }

    /** The same parsing for any route that takes an id list: at most {@code max} ids, none or more is a 400. */
    static List<String> parseIds(String[] raw, int max) {
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        if (raw != null) {
            for (String chunk : raw) {
                if (chunk == null) {
                    continue;
                }
                for (String part : chunk.split(",")) {
                    String id = part.trim();
                    if (!id.isEmpty()) {
                        ids.add(id);
                    }
                }
            }
        }
        if (ids.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "ids must not be empty");
        }
        if (ids.size() > max) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "at most " + max + " ids per call");
        }
        return List.copyOf(ids);
    }

    /** The values among {@code ids} that some source row the caller can SEE holds in {@code field} (the field itself
     *  visible too). The gateway applies tenant, row-level read and field visibility. Fail closed: an error proves
     *  nothing. Bounded at {@value #POINTER_PROOF_MAX_PAGES} pages; a value referenced only beyond that window, or
     *  only by rows the store returns after many unreadable ones, gets no label (never a wrong one). */
    private Set<String> provenPointers(CompiledConcept source, String field, List<String> ids, ExecutionContext context) {
        Set<String> proven = new java.util.HashSet<>();
        String sourceId = ReferenceLabelSpec.idField(source).getName();
        try {
            int offset = 0;
            for (int pageNo = 0; pageNo < POINTER_PROOF_MAX_PAGES; pageNo++) {
                List<Object> pending = new ArrayList<>();
                for (String id : ids) {
                    if (!proven.contains(id)) {
                        pending.add(id);
                    }
                }
                ConceptQuery query = new ConceptQuery(
                        List.of(ConceptQuery.Filter.in(field, pending)),
                        List.of(ConceptQuery.Sort.asc(sourceId)), offset, ConceptQuery.MAX_LIMIT);
                ConceptPage page = conceptGateway.query(
                        new ConceptQueryRequest(source.getName(), context.tenantId(), query), context);
                for (ConceptRecord record : page.items()) {
                    Object value = record.data() == null ? null : record.data().get(field);
                    if (value != null && ids.contains(String.valueOf(value))) {
                        proven.add(String.valueOf(value));
                    }
                }
                if (proven.size() == ids.size() || !page.hasMore() || page.items().isEmpty() && offset > 0) {
                    break;
                }
                offset += ConceptQuery.MAX_LIMIT;
            }
        } catch (RuntimeException failClosed) {
            // whatever was proven before the failure stands; nothing else does
        }
        return proven;
    }

    /** The target records for the proven ids, keyed by the id sent, read through the gateway's label-only read as the caller. */
    private Map<String, ConceptRecord> readTargets(CompiledConcept target, Set<String> ids, ExecutionContext context) {
        Map<String, ConceptRecord> out = new LinkedHashMap<>();
        for (String id : ids) {
            try {
                conceptGateway.readForLabel(new ConceptReadRequest(target.getName(), id, context.tenantId()), context)
                        .ifPresent(record -> out.put(id, record));
            } catch (RuntimeException failClosed) {
                // absent
            }
        }
        return out;
    }

    /** {anchor, label fields the caller can see} -- nothing else of the target record. */
    private static Map<String, Object> projectLabelRow(ConceptRecord record, String anchorField, String targetIdField,
                                                       List<String> labelFields) {
        Map<String, Object> data = record.data() == null ? Map.of() : record.data();
        Map<String, Object> row = new LinkedHashMap<>();
        Object anchor = anchorField.equals(targetIdField) ? record.id() : data.get(anchorField);
        row.put(anchorField, anchor);
        for (String labelField : labelFields) {
            if (labelField.equals(targetIdField) && !data.containsKey(labelField)) {
                row.put(labelField, record.id());
            } else if (data.containsKey(labelField) && data.get(labelField) != null) {
                row.put(labelField, data.get(labelField));
            }
        }
        return row;
    }

    /** A satellite's base-record label, one hop, read through the gateway as the caller; {@code null} when the link
     *  or the base record or its display field is not visible. */
    private String viaLabel(ReferenceLabelSpec.LabelVia via, ConceptRecord satellite, ExecutionContext context) {
        Object link = satellite.data() == null ? null : satellite.data().get(via.linkField());
        if (link == null || String.valueOf(link).isBlank()) {
            return null;
        }
        try {
            return conceptGateway.readForLabel(
                            new ConceptReadRequest(via.baseConcept(), String.valueOf(link), context.tenantId()), context)
                    .map(base -> base.data() == null ? null : base.data().get(via.displayField()))
                    .map(String::valueOf)
                    .filter(text -> !text.isBlank())
                    .orElse(null);
        } catch (RuntimeException failClosed) {
            return null;
        }
    }

    private static CompiledField fieldNamed(CompiledConcept concept, String name) {
        for (CompiledField candidate : concept.getFields()) {
            if (candidate != null && name.equals(candidate.getName())) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * REG-371: a {@code rollups[]} target belongs to the platform (RollupConceptStoreDecorator rewrites it on every save of
     * the parent), so a client's value for it must not reach the gateway's invariant and lifecycle rules: the batch merge
     * puts the STORED value back, the same thing {@code GeneratedCrudRuntimeSupport.materializeEntityValues} does for the
     * generated CRUD update.
     */
    private void restorePlatformKeptFields(String conceptName, Map<String, Object> merged, Map<String, Object> stored) {
        CompiledConcept compiled = ReferenceLabelSpec.persistedConceptsByName(modelHolder.get()).get(conceptName);
        if (compiled == null) {
            return;
        }
        for (com.npdev.dsl.v1.compiled.CompiledRollup rollup : compiled.getRollups()) {
            String field = rollup == null ? null : rollup.field();
            if (field == null) {
                continue;
            }
            if (stored.containsKey(field)) {
                merged.put(field, stored.get(field));
            } else {
                merged.remove(field);
            }
        }
    }

    /**
     * The ROLE-level gate the generated CRUD routes apply ({@code <operation>:<concept>}, see
     * {@code GeneratedCrudRuntimeSupport#checkCrudPermission}). The routes below talk to the gateway directly, and the
     * gateway's own evaluator is allow-all, so without this a signed-in role the CRUD layer denies could list, export,
     * change or delete any concept that declares no role-bearing {@code access.read}/{@code access.write} -- found live on
     * 2026-11-30: a plain app role read {@code identity::Credential}, {@code identity::User} and {@code identity::UserSession}
     * through {@code /page}. Fail closed: no context is 401, no gate bean is 503; a denial is 403 and audited.
     */
    private ExecutionContext authorized(HttpServletRequest request, String concept, String operation) {
        ExecutionContext context = runtimeContextService.currentContext(request);
        if (context == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "unauthorized");
        }
        if (crudSupport == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "permission check not configured");
        }
        crudSupport.checkCrudPermission(concept, operation, context);
        return context;
    }

    @GetMapping("/{concept}/page")
    public Map<String, Object> page(HttpServletRequest request, @PathVariable String concept) {
        if (conceptGateway == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "concept gateway not configured");
        }
        ConceptQuery query = callerQuery(concept, request.getParameterMap());
        ExecutionContext context = authorized(request, concept, "LIST");
        try {
            ConceptPage result = conceptGateway.query(new ConceptQueryRequest(concept, context.tenantId(), query), context);
            List<Map<String, Object>> items = new ArrayList<>(result.items().size());
            for (ConceptRecord record : result.items()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", record.id());
                item.putAll(record.data());
                items.add(item);
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("items", items);
            response.put("total", result.total());
            response.put("hasMore", result.hasMore());
            response.put("offset", query.offset());
            response.put("limit", query.limit());
            if (result.truncated()) {
                response.put("truncated", true);
            }
            return response;
        } catch (IllegalArgumentException ex) {
            // Unknown concept or a filter/sort on a field the concept does not declare.
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage());
        }
    }

    /**
     * {@link #parseConceptQuery} as this caller's own list request: the {@code filter} text searched over the
     * concept's string and enum fields (the ones the generated grid marks filterable), values they cannot read
     * never matched, and the window counted over the rows they may read.
     */
    private ConceptQuery callerQuery(String concept, Map<String, String[]> params) {
        String where = firstParam(params, "where");
        if (where != null && !where.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "where is not supported on this route; use GET /api/concepts/{name}");
        }
        String filter = firstParam(params, "filter");
        List<String> searchFields = filter == null || filter.isBlank() ? List.of() : searchableFields(concept);
        return parseConceptQuery(params).forCaller(filter, searchFields);
    }

    private List<String> searchableFields(String concept) {
        CompiledConcept compiled = modelHolder == null || modelHolder.get() == null
                ? null
                : ReferenceLabelSpec.persistedConceptsByName(modelHolder.get()).get(concept);
        if (compiled == null) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (CompiledField field : compiled.getFields()) {
            String type = field.getDslType() == null || field.getDslType().isBlank()
                    ? "string" : field.getDslType().trim().toLowerCase(Locale.ROOT);
            if ("string".equals(type) || "enum".equals(type)) {
                names.add(field.getName());
            }
        }
        return names;
    }

    private static final int EXPORT_PAGE_SIZE = ConceptQuery.MAX_LIMIT;

    /**
     * LNCH-10 slice 1: exports the concept's current filtered/sorted view as CSV -- the same
     * {@code filter}/{@code sort}/equality query params {@link #page} accepts (parsed through the
     * identical {@link #callerQuery}), so both routes answer the same query. Streams page-by-page
     * through {@link ConceptGateway#query} (bounded at {@link ConceptQuery#MAX_LIMIT} rows in memory
     * at any one time, flushed to the response after each page) rather than materializing the whole
     * result set, so a 100k-row concept exports without holding more than one page in the JVM at
     * once. An export that stops at {@link ConceptQuery#MAX_CALLER_SCAN_ROWS} says so with
     * {@code X-List-Truncated: true}.
     *
     * <p>The first page is fetched (and any unknown-concept/field error surfaced as a normal 400)
     * before any response header is written, so a bad request never produces a half-written CSV
     * with a 200 status; every page after that is inherently trusted (same query, same concept).
     */
    @GetMapping("/{concept}/export.csv")
    public void exportCsv(
            HttpServletRequest request,
            HttpServletResponse response,
            @PathVariable String concept
    ) throws IOException {
        if (conceptGateway == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "concept gateway not configured");
        }
        ConceptQuery baseQuery = callerQuery(concept, request.getParameterMap());
        ExecutionContext context = authorized(request, concept, "LIST");   // before any header or row leaves

        ConceptQuery firstPageQuery = baseQuery.window(0, EXPORT_PAGE_SIZE);
        ConceptPage firstPage;
        try {
            firstPage = conceptGateway.query(new ConceptQueryRequest(concept, context.tenantId(), firstPageQuery), context);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage());
        }

        response.setContentType("text/csv;charset=UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename=\"" + csvFilename(concept) + "\"");
        if (firstPage.truncated()) {
            response.setHeader("X-List-Truncated", "true");
        }
        PrintWriter writer = response.getWriter();

        List<String> columns = resolveColumns(firstPage.items());
        writer.write(toCsvRow(columns));

        ConceptPage page = firstPage;
        int offset = 0;
        while (true) {
            for (ConceptRecord record : page.items()) {
                writer.write(toCsvRow(rowValues(record, columns)));
            }
            writer.flush();
            offset += page.items().size();
            if (!page.hasMore() || page.items().isEmpty()) {
                break;
            }
            ConceptQuery nextPageQuery = baseQuery.window(offset, EXPORT_PAGE_SIZE);
            page = conceptGateway.query(new ConceptQueryRequest(concept, context.tenantId(), nextPageQuery), context);
        }
    }

    private static String csvFilename(String concept) {
        String safe = concept == null ? "export" : concept.replaceAll("[^A-Za-z0-9_-]", "_");
        return (safe.isBlank() ? "export" : safe) + ".csv";
    }

    /** {@code record.data()} already carries an "id" entry on at least the JDBC adapter (every
     * SELECT * column, including the id column, becomes a data() entry) -- a
     * {@link java.util.LinkedHashSet} dedupes that against the explicit leading "id" column
     * (found live: without this, the CSV header repeated "id" twice). */
    private static List<String> resolveColumns(List<ConceptRecord> sampleRecords) {
        java.util.LinkedHashSet<String> columns = new java.util.LinkedHashSet<>();
        columns.add("id");
        if (!sampleRecords.isEmpty()) {
            columns.addAll(sampleRecords.get(0).data().keySet());
        }
        return List.copyOf(columns);
    }

    private static List<Object> rowValues(ConceptRecord record, List<String> columns) {
        List<Object> values = new ArrayList<>(columns.size());
        for (String column : columns) {
            values.add("id".equals(column) ? record.id() : record.data().get(column));
        }
        return values;
    }

    /** Minimal RFC4180 quoting: a value containing a comma, quote, or newline is wrapped in
     * quotes with internal quotes doubled; everything else is written as-is. */
    /** Delegates to {@link CsvCells} -- see that class for why the encoding lives outside this
     * controller (this one imports com.npdev.generated.*, so it is not compiled in a bare-template
     * checkout, and the formula-injection defence must verify in every configuration). */
    static String toCsvRow(List<?> values) {
        return CsvCells.toCsvRow(values);
    }

    /**
     * Maps HTTP query parameters to a {@link ConceptQuery}. {@code offset}/{@code limit} (or
     * {@code page}/{@code size}) set the window; {@code sort}+{@code direction} the ordering; every
     * other parameter is an equality filter on the field of that name. Kept static and free of any
     * servlet/generated dependency so it is unit-testable in the hermetic gate.
     */
    static ConceptQuery parseConceptQuery(Map<String, String[]> params) {
        Integer size = optionalInt(params, "size");
        Integer page = optionalInt(params, "page");
        int limit = size != null ? size : intParam(params, "limit", ConceptQuery.DEFAULT_LIMIT);
        int offset;
        if (params.containsKey("offset")) {
            offset = intParam(params, "offset", 0);
        } else if (page != null) {
            offset = Math.max(0, page) * Math.max(1, limit);
        } else {
            offset = 0;
        }

        List<ConceptQuery.Sort> sorts = new ArrayList<>();
        String sortField = firstParam(params, "sort");
        if (sortField != null && !sortField.isBlank()) {
            boolean descending = "desc".equalsIgnoreCase(firstParam(params, "direction"))
                    || "descending".equalsIgnoreCase(firstParam(params, "direction"));
            sorts.add(new ConceptQuery.Sort(sortField, descending));
        }

        List<ConceptQuery.Filter> filters = new ArrayList<>();
        for (Map.Entry<String, String[]> entry : params.entrySet()) {
            String key = entry.getKey();
            if (key == null || RESERVED_PARAMS.contains(key.toLowerCase(Locale.ROOT))) {
                continue;
            }
            String[] values = entry.getValue();
            if (values == null || values.length == 0 || values[0] == null || values[0].isBlank()) {
                continue;
            }
            filters.add(new ConceptQuery.Filter(key, ConceptQuery.Operator.EQ, values[0]));
        }
        return new ConceptQuery(filters, sorts, offset, limit);
    }

    private static String firstParam(Map<String, String[]> params, String name) {
        String[] values = params.get(name);
        return values == null || values.length == 0 ? null : values[0];
    }

    private static int intParam(Map<String, String[]> params, String name, int fallback) {
        Integer value = optionalInt(params, name);
        return value == null ? fallback : value;
    }

    private static Integer optionalInt(Map<String, String[]> params, String name) {
        String raw = firstParam(params, name);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    // --- R7.8: batched endpoints for bulk selection UI ---

    /**
     * R7.8: batch update — applies a set of field updates to multiple records atomically.
     * Each entry in the body specifies an id and a map of fields to update.
     */
    @PatchMapping("/{concept}/batch")
    public Map<String, Object> batchUpdate(
            HttpServletRequest request,
            @PathVariable String concept,
            @RequestBody List<Map<String, Object>> ops
    ) {
        if (conceptGateway == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "concept gateway not configured");
        }
        if (ops == null || ops.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "batch operations list must not be empty");
        }
        // once, before the loop: the per-row catch below would otherwise swallow a 403 into a "failed" row
        ExecutionContext context = authorized(request, concept, "UPDATE");
        int succeeded = 0;
        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> op : ops) {
            String id = op.get("id") == null ? null : op.get("id").toString();
            @SuppressWarnings("unchecked")
            Map<String, Object> fields = (Map<String, Object>) op.get("fields");
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", id);
            if (id == null || fields == null || fields.isEmpty()) {
                result.put("status", "skipped");
                result.put("reason", "missing id or fields");
            } else {
                try {
                    ConceptReadRequest readRequest = new ConceptReadRequest(concept, id, context.tenantId());
                    ConceptRecord current = conceptGateway.read(readRequest, context).orElse(null);
                    if (current == null) {
                        result.put("status", "failed");
                        result.put("reason", "record not found");
                    } else {
                        Map<String, Object> merged = new LinkedHashMap<>(current.data());
                        merged.putAll(fields);
                        restorePlatformKeptFields(concept, merged, current.data());
                        merged.put("id", id);
                        // REG-336: the same reference check a generated-CRUD update runs (tenant + existence, and the
                        // target's strict read for a CHANGED reference) -- without it this route could plant a pointer
                        // that /_labels then answers. A refusal is a failed row worded like a missing target.
                        crudSupport.enforceBondTargetTenant(concept,
                                crudSupport.buildUpdateInvariantPayload(concept, uuidOrNull(id), current.data(), fields),
                                context, current.data());
                        conceptGateway.save(new ConceptWriteRequest(concept, id, context.tenantId(), merged), context);
                        result.put("status", "updated");
                        succeeded++;
                    }
                } catch (ConceptGatewaySemanticException refused) {
                    // The message is for the person; the rule's name and expression stay readable for tools.
                    result.put("status", "failed");
                    result.put("reason", refused.getMessage());
                    result.putAll(refused.rule());
                } catch (Exception e) {
                    result.put("status", "failed");
                    result.put("reason", e.getMessage());
                }
            }
            results.add(result);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("concept", concept);
        response.put("total", ops.size());
        response.put("succeeded", succeeded);
        response.put("results", results);
        return response;
    }

    /**
     * R7.8: batch delete — deletes multiple records by id.
     */
    @DeleteMapping("/{concept}/batch")
    public Map<String, Object> batchDelete(
            HttpServletRequest request,
            @PathVariable String concept,
            @RequestParam List<String> ids
    ) {
        if (conceptGateway == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "concept gateway not configured");
        }
        if (ids == null || ids.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "ids must not be empty");
        }
        ExecutionContext context = authorized(request, concept, "DELETE");   // once, before the loop (see batchUpdate)
        int succeeded = 0;
        List<Map<String, Object>> results = new ArrayList<>();
        for (String id : ids) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", id);
            try {
                conceptGateway.delete(new ConceptReadRequest(concept, id, context.tenantId()), context);
                result.put("status", "deleted");
                succeeded++;
            } catch (Exception e) {
                result.put("status", "failed");
                result.put("reason", e.getMessage());
            }
            results.add(result);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("concept", concept);
        response.put("total", ids.size());
        response.put("succeeded", succeeded);
        response.put("results", results);
        return response;
    }
}
