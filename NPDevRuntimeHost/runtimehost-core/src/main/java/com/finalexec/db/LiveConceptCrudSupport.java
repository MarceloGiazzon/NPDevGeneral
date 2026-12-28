package com.finalexec.db;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledConceptAccess;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledRole;
import com.npdev.dsl.v1.compiled.ReferenceLabelSpec;
import com.npdev.dsl.v1.compiled.SqlIdentifierSupport;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptListRequest;
import com.npdev.kernel.concepts.ConceptListSlice;
import com.npdev.kernel.concepts.ConceptPage;
import com.npdev.kernel.concepts.ConceptQuery;
import com.npdev.kernel.concepts.ConceptQueryRequest;
import com.npdev.kernel.concepts.ConceptReadRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptWriteRequest;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * REG-244 Phase 4C: lets a concept added to the model AFTER generation (provisioned live by
 * {@link NewConceptSchemaProvisioner} via {@code /model-reload}) become REST-reachable through
 * {@code GeneratedConceptCrudController} with no regenerate/rebuild/restart. The generated
 * controller's own {@code concepts} map is built once at generation time and stays untouched; this
 * class is the FALLBACK the controller consults on a miss, resolving directly against the live
 * {@link CompiledModel} and the standing {@link ConceptGateway} bean -- already {@code
 * ModelHolder}-aware and schema-live in its production JDBC store ({@link JdbcBusinessConceptStore}),
 * so no new persistence code was needed to make this work.
 *
 * <p>A plain, non-templated class (unlike the controller it feeds) so it is directly unit-testable
 * the same way {@code ConceptQueryControllerExportCsvVolumeTest} tests {@code ConceptQueryController}
 * -- construct a real {@link CompiledModel} + H2-backed {@code JdbcBusinessConceptStore} +
 * {@code DefaultConceptGateway}, no Spring context or generated app required.
 */
public final class LiveConceptCrudSupport {

    private LiveConceptCrudSupport() {
    }

    public record FieldInfo(String name, String columnName, boolean required, boolean id) {
    }

    public record LiveConceptOps(
            String conceptName,
            String route,
            String tableName,
            String idField,
            List<FieldInfo> fields,
            Supplier<ConceptListSlice<ConceptRecord>> list,
            Function<UUID, Optional<ConceptRecord>> getById,
            Function<Map<String, Object>, ConceptRecord> create,
            BiFunction<UUID, Map<String, Object>, Optional<ConceptRecord>> update,
            Predicate<UUID> delete,
            Function<ConceptQuery, ConceptPage> page
    ) {
    }

    /**
     * Matches {@code requestedRoute} against the live model's concepts using the EXACT SAME route
     * derivation the generated controller's own baked {@code {{route}}} template variable uses
     * ({@link SqlIdentifierSupport#restCollectionName}), and the EXACT SAME eligibility check
     * {@link NewConceptSchemaProvisioner} uses to decide whether a concept gets a table -- a concept
     * only gets a live REST binding if it is exactly the shape that class would provision a table
     * for, so "has a table" and "is CRUD-reachable" can never drift apart.
     *
     * <p>Wave 6.3: passes {@code liveModel} itself as the "existing concepts" argument, not some
     * transient pre-reload snapshot -- this runs per REQUEST, long after any reload completed, so by
     * the time it runs, every concept a reload's own {@code outOfScopeReason(concept, oldModel)} check
     * approved is already reflected in {@code liveModel}. A reference field's target existing in the
     * CURRENT model is exactly the right question here, whether that target was there from original
     * generation or was itself live-provisioned earlier.
     */
    public static Optional<LiveConceptOps> resolve(
            CompiledModel liveModel, String requestedRoute, ConceptGateway gateway, ExecutionContext context
    ) {
        return resolve(liveModel, requestedRoute, gateway, context, context, "ADMIN", (concept, operation) -> { });
    }

    /**
     * Every operation of the answer first asks {@link #rolePermits} about {@code caller}: a refused one answers 403,
     * after telling {@code refusalAudit} (concept, operation). {@code caller} is the one the CRUD routes decide for
     * ({@code resolveCurrentCrudContext}); {@code context} only carries the rows. With auth off they differ.
     */
    public static Optional<LiveConceptOps> resolve(
            CompiledModel liveModel, String requestedRoute, ConceptGateway gateway, ExecutionContext context,
            ExecutionContext caller, String superUserRole, BiConsumer<String, String> refusalAudit
    ) {
        for (CompiledConcept concept : liveModel.getConcepts()) {
            String route = SqlIdentifierSupport.restCollectionName(concept, liveModel.getContexts());
            if (route.equals(requestedRoute)
                    && !concept.isSystem()
                    && NewConceptSchemaProvisioner.outOfScopeReason(concept, liveModel) == null) {
                Consumer<String> require = operation -> {
                    if (!rolePermits(liveModel, concept, operation, caller, superUserRole)) {
                        refusalAudit.accept(concept.getName(), operation);
                        throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                                "forbidden: " + concept.getName() + "." + operation);
                    }
                };
                return Optional.of(buildOps(concept, route, gateway, context, require));
            }
        }
        return Optional.empty();
    }

    /**
     * Whether {@code context} may do {@code operation} on a live-added concept. The permission manifest was written
     * at generation time and has no grant for it, so the generator's own rule (RuntimeApiEmitter
     * .generatePermissionManifest) is applied to the live model: a concept some role names belongs to the roles
     * naming it for that operation; one no role names is open to every role when the model declares no roles or the
     * concept has an access rule, else to the super-user. A built-in pack's concept is the super-user's. The
     * super-user always may.
     */
    static boolean rolePermits(CompiledModel model, CompiledConcept concept, String operation,
                               ExecutionContext context, String superUserRole) {
        return rolePermits(model, concept, operation, context::hasRole, superUserRole);
    }

    /** The same rule for a caller known only by its roles: {@code hasRole} answers for one role name, in any case. */
    static boolean rolePermits(CompiledModel model, CompiledConcept concept, String operation,
                               Predicate<String> hasRole, String superUserRole) {
        if (hasRole.test(superUserRole)) {
            return true;
        }
        if (ReferenceLabelSpec.isBuiltinPackConcept(concept.getName())) {
            return false;
        }
        String wanted = operation.toLowerCase(Locale.ROOT);
        boolean named = false;
        for (CompiledRole role : model.getRoles()) {
            for (Map.Entry<String, List<String>> entry : role.concepts().entrySet()) {
                if (!entry.getKey().equalsIgnoreCase(concept.getName())) {
                    continue;
                }
                named = true;
                if (hasRole.test(role.name()) && entry.getValue().stream().anyMatch(granted ->
                        granted.equalsIgnoreCase(wanted)
                                || ("list".equals(wanted) && granted.equalsIgnoreCase("read")))) {
                    return true;
                }
            }
        }
        if (named) {
            return false;
        }
        if (model.getRoles().isEmpty()) {
            return hasRole.test("USER");
        }
        CompiledConceptAccess access = concept.getAccess();
        boolean ruled = access != null
                && (hasText(access.getRead()) || hasText(access.getWrite()) || hasText(access.getDelete()));
        return ruled && (hasRole.test("USER")
                || model.getRoles().stream().anyMatch(role -> hasRole.test(role.name())));
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static LiveConceptOps buildOps(
            CompiledConcept concept, String route, ConceptGateway gateway, ExecutionContext context,
            Consumer<String> require
    ) {
        String name = concept.getName();
        List<FieldInfo> fields = new ArrayList<>();
        String idField = "id";
        for (CompiledField field : concept.getFields()) {
            fields.add(new FieldInfo(field.getName(), SqlIdentifierSupport.columnName(field),
                    field.isRequired(), field.isId()));
            if (field.isId()) {
                idField = field.getName();
            }
        }
        String resolvedIdField = idField;

        return new LiveConceptOps(
                name, route, SqlIdentifierSupport.tableName(concept), resolvedIdField, List.copyOf(fields),
                () -> {
                    require.accept("LIST");
                    return gateway.listCapped(new ConceptListRequest(name, null), context, ConceptQuery.MAX_LIMIT);
                },
                id -> {
                    require.accept("READ");
                    return gateway.read(new ConceptReadRequest(name, id.toString(), null), context);
                },
                data -> {
                    require.accept("CREATE");
                    String newId = UUID.randomUUID().toString();
                    // The store's save() echoes back whatever data map it was given (no re-SELECT) --
                    // unlike an update (whose merge starts from a freshly-read record that already has
                    // its id), a create's caller-supplied body never carries the generated id, so it
                    // must be folded in here or the response (and the very next getById) would see a
                    // record with no id in its data.
                    Map<String, Object> withId = new LinkedHashMap<>(data);
                    withId.put(resolvedIdField, newId);
                    return gateway.save(new ConceptWriteRequest(name, newId, null, withId), context);
                },
                (id, partial) -> {
                    require.accept("UPDATE");
                    Optional<ConceptRecord> existing = gateway.read(
                            new ConceptReadRequest(name, id.toString(), null), context);
                    if (existing.isEmpty()) {
                        return Optional.empty();
                    }
                    // Partial merge, not full replace: the generated controller's own batch setField
                    // path already calls update() with a SINGLETON one-field map, so a full replace
                    // here would silently null out every other column on a bulk field edit.
                    Map<String, Object> merged = new LinkedHashMap<>(existing.get().data());
                    merged.putAll(partial);
                    return Optional.of(gateway.save(
                            new ConceptWriteRequest(name, id.toString(), null, merged), context));
                },
                id -> {
                    require.accept("DELETE");
                    ConceptReadRequest readRequest = new ConceptReadRequest(name, id.toString(), null);
                    boolean found = gateway.read(readRequest, context).isPresent();
                    if (found) {
                        gateway.delete(readRequest, context);
                    }
                    return found;
                },
                query -> {
                    require.accept("LIST");
                    return gateway.query(new ConceptQueryRequest(name, null, query), context);
                }
        );
    }
}
