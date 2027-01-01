package com.npdev.adapters.persistence.inproc;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException;
import com.npdev.kernel.concepts.ConceptGatewayOperation;
import com.npdev.kernel.concepts.ConceptGatewayRequestContext;
import com.npdev.kernel.concepts.ConceptGatewaySemanticPolicy;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptSemanticDecision;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.ports.PersistenceCapabilityContract;
import com.npdev.kernel.ports.TenantScope;
import com.npdev.kernel.ports.TenantScopedPersistenceCapabilityContract;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory implementation of the persistence capability contract for in-proc runtime mode.
 */
public final class InMemoryPersistenceCapabilityAdapter
        implements PersistenceCapabilityContract, TenantScopedPersistenceCapabilityContract {
    private final Map<String, Map<Object, Map<String, Object>>> storeByConcept = new ConcurrentHashMap<>();
    private final CompiledModel compiledModel;
    // REG-187: when a ConceptStore is provided (the runtime injects the SAME store the generated
    // service's CRUD reads), save() delegates to it, so a flow-driven create is visible to the
    // service's post-flow findById under InMemory. Null keeps the legacy isolated Map (unit tests /
    // non-runtime wiring).
    private final ConceptStore conceptStore;
    private volatile ConceptGatewaySemanticPolicy semanticPolicy;

    public InMemoryPersistenceCapabilityAdapter() {
        this(null);
    }

    // See PostgresPersistenceCapabilityAdapter's constructor note: flow-compiled createConcept/
    // updateConcept steps dispatch straight to save(), bypassing the ConceptGatewaySemanticPolicy
    // defaults pass generic CRUD create goes through. Without compiledModel, a flow create under
    // InMemory storage that omits a field with a declared default persisted it as null/missing
    // (ARCH-8b).
    public InMemoryPersistenceCapabilityAdapter(CompiledModel compiledModel) {
        this(compiledModel, null);
    }

    public InMemoryPersistenceCapabilityAdapter(CompiledModel compiledModel, ConceptStore conceptStore) {
        this.compiledModel = compiledModel;
        this.conceptStore = conceptStore;
    }

    /** ENG-6: the CRUD defaulting pass for flow creates; see PostgresPersistenceCapabilityAdapter. */
    public void setSemanticPolicy(ConceptGatewaySemanticPolicy policy) {
        this.semanticPolicy = policy;
    }

    @Override
    public Object save(Object entity) {
        return save("default", entity);
    }

    public Object save(Object concept, Object entity) {
        String conceptKey = normalizeConcept(concept);
        Map<String, Object> record = mutableRecord(entity);
        // REG-264: a flow updateConcept step, or a createConcept that skips, marks its save; the marker is never stored.
        Object writeMode = record.remove(PersistenceCapabilityContract.WRITE_MODE_KEY);
        boolean updateOnly = PersistenceCapabilityContract.WRITE_MODE_UPDATE.equals(writeMode);
        // REG-337: the flow's authenticated actor, for a $user default on create; never stored.
        Object flowActor = record.remove(PersistenceCapabilityContract.ACTOR_KEY);
        useDeclaredFieldNames(concept, record);

        Object id = PersistenceCapabilityContract.writtenRowId(concept, record);
        boolean idWasGenerated = false;
        if (id == null) {
            id = UUID.randomUUID().toString();
            idWasGenerated = true;
        }
        refuseOtherTenantsRecord(conceptKey, record, id);
        // REG-263: an existing row is MERGED into, never replaced -- a partial payload (an
        // updateConcept naming only the fields it changes) must leave the others as they were.
        Map<String, Object> stored = idWasGenerated ? null : storedData(conceptKey, record, id);
        if (updateOnly && stored == null) {
            // REG-264: the REST PUT answers 404 for an id with no row; an updateConcept step must not
            // turn the same id into a create.
            throw new IllegalArgumentException(
                    "PERSISTENCE_RECORD_NOT_FOUND: no " + conceptKey + " record with id " + id + " to update");
        }
        if (stored != null && PersistenceCapabilityContract.WRITE_MODE_INSERT.equals(writeMode)) {
            throw new IllegalArgumentException(
                    "Unique constraint violated: a " + conceptKey + " record already has id " + id);
        }
        // The access rules read live rows only, so a create must not write over (and bring back) a soft-deleted one.
        if (stored == null && !idWasGenerated && conceptStore != null
                && conceptStore.findDeletedById(tenantOf(record), conceptKey, String.valueOf(id)).isPresent()) {
            throw new IllegalArgumentException("PERSISTENCE_RECORD_DELETED: Unique constraint violated: a deleted "
                    + conceptKey + " record has id " + id);
        }
        // ENG-6: defaults are a CREATE-time concern -- a minted id, or an explicit id with no stored
        // record yet. An update never re-defaults (a partial payload must not reset untouched fields).
        if (stored == null) {
            applyCreateDefaults(concept, record, id, flowActor);
        }
        // What THIS write carries (a create with its defaults, or an update's own fields), before any merge.
        applyFieldRules(concept, record, id);
        if (stored != null) {
            Map<String, Object> merged = new LinkedHashMap<>(stored);
            merged.putAll(record);
            Object previous = stored.get("version");
            if (previous instanceof Number || (updateOnly && previous == null)) {
                // REG-263: a written-over row moves to the next version, whatever the write mode. A higher version
                // the caller named is kept; one read before never moves the row back.
                long next = (previous instanceof Number number ? number.longValue() : 0L) + 1;
                if (!(record.get("version") instanceof Number named && named.longValue() >= next)) {
                    merged.put("version", next);
                }
            }
            record.clear();
            record.putAll(merged);
        }
        // The in-memory store is keyed on the canonical "id" field. Always expose it
        // so callers, findById, and delete all agree on the same key. Any concept-specific
        // id field the record arrived with (e.g. "userId") is read above but never used to
        // hide the canonical id.
        record.put("id", id);

        if (conceptStore != null) {
            // REG-187: write to the SAME ConceptStore the generated service's CRUD reads, so a
            // flow-driven create is visible to the service's post-flow findById under InMemory. The
            // tenant the kernel stamped into the entity (persistence.save tenant isolation) is what
            // the service's own read uses, so both sides agree.
            Object tenant = record.get("tenantId");
            if (tenant == null) {
                tenant = record.get("tenant_id");
            }
            String tenantId = (tenant == null || String.valueOf(tenant).isBlank())
                    ? "default" : String.valueOf(tenant);
            ConceptRecord saved = conceptStore.save(
                    new ConceptRecord(conceptKey, String.valueOf(id), tenantId, new LinkedHashMap<>(record)));
            return immutableRecord(new LinkedHashMap<>(saved.data()));
        }

        storeByConcept
                .computeIfAbsent(conceptKey, k -> new ConcurrentHashMap<>())
                .put(id, new LinkedHashMap<>(record));

        return immutableRecord(record);
    }


    // ---------------------------------------------------------------------------------------------
    // REG-46: the tenant-scoped port. The in-memory adapter had exactly the same hole as the Postgres
    // one -- which is why REG-46 was a gap in the PORT rather than a difference between backends -- so
    // it is closed here too. Dev and production must not disagree about who can read what, or an
    // isolation bug is invisible until deployment.
    //
    // A record with no tenant marker is visible to everyone, matching the Postgres adapter's rule of
    // only scoping tables that actually carry a tenant column.
    // ---------------------------------------------------------------------------------------------

    @Override
    public Object save(TenantScope scope, Object entity) {
        Map<String, Object> record = mutableRecord(entity);
        record.put("tenantId", scope.tenantId());
        return save((Object) "default", (Object) record);
    }

    @Override
    public Object findById(TenantScope scope, Object concept, Object id) {
        if (conceptStore != null) {
            return findInStore(scope.tenantId(), concept, id);
        }
        Object found = findById(concept, id);
        return visibleTo(scope, found) ? found : null;
    }

    @Override
    public Object query(TenantScope scope, Object concept, Object criteria) {
        if (conceptStore != null) {
            return queryStore(scope.tenantId(), concept, criteria);
        }
        Object rows = query(concept, criteria);
        if (!(rows instanceof List<?> list)) {
            return rows;
        }
        List<Object> visible = new ArrayList<>();
        for (Object row : list) {
            if (visibleTo(scope, row)) {
                visible.add(row);
            }
        }
        return List.copyOf(visible);
    }

    @Override
    public Object delete(TenantScope scope, Object concept, Object id) {
        if (conceptStore != null) {
            return deleteFromStore(scope.tenantId(), concept, id);
        }
        // Read first: deleting a row the caller cannot see must report "nothing deleted" rather than
        // deleting it, and must not disclose that it exists.
        if (!visibleTo(scope, findById(concept, id))) {
            return false;
        }
        return delete(concept, id);
    }

    @Override
    public Object exists(TenantScope scope, Object concept, Object field, Object value) {
        // As in SQL, NULL equals nothing; a flow's optional value can be null, which Map.of would refuse.
        if (value == null) {
            return false;
        }
        Object rows = query(scope, concept, Map.of(Objects.toString(field, ""), value));
        return rows instanceof List<?> list && !list.isEmpty();
    }

    @Override
    public Object unique(TenantScope scope, Object concept, Object field, Object value) {
        return !(Boolean) exists(scope, concept, field, value);
    }

    /** A record belongs to the caller when it carries no tenant marker, or carries theirs. */
    private static boolean visibleTo(TenantScope scope, Object record) {
        if (record == null) {
            return false;
        }
        if (!(record instanceof Map<?, ?> map)) {
            return true;
        }
        Object owner = map.get("tenantId");
        if (owner == null) {
            owner = map.get("tenant_id");
        }
        return scope.covers(owner == null ? null : String.valueOf(owner));
    }

    @Override
    public Object findById(Object concept, Object id) {
        if (conceptStore != null) {
            return findInStore("default", concept, id);
        }
        if (id == null) {
            return null;
        }
        Map<Object, Map<String, Object>> byId = storeByConcept.get(normalizeConcept(concept));
        if (byId == null) {
            return null;
        }
        Map<String, Object> record = byId.get(id);
        return record == null ? null : immutableRecord(record);
    }

    @Override
    public Object query(Object concept, Object criteria) {
        if (conceptStore != null) {
            return queryStore("default", concept, criteria);
        }
        Map<Object, Map<String, Object>> byId = storeByConcept.get(normalizeConcept(concept));
        if (byId == null) {
            return List.of();
        }

        Map<String, Object> criteriaMap = criteriaMap(criteria);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> record : byId.values()) {
            if (matchesCriteria(record, criteriaMap)) {
                out.add(immutableRecord(record));
            }
        }
        return List.copyOf(out);
    }

    @Override
    public Object delete(Object concept, Object id) {
        if (id == null) {
            return false;
        }
        if (conceptStore != null) {
            return deleteFromStore("default", concept, id);
        }
        Map<Object, Map<String, Object>> byId = storeByConcept.get(normalizeConcept(concept));
        if (byId == null) {
            return false;
        }
        return byId.remove(id) != null;
    }

    /** With a ConceptStore the rows live there (see {@link #save}), so a delete goes there too, upkeep included. */
    private boolean deleteFromStore(String tenantId, Object concept, Object id) {
        if (id == null) {
            return false;
        }
        String conceptKey = normalizeConcept(concept);
        if (conceptStore.findById(tenantId, conceptKey, String.valueOf(id)).isEmpty()) {
            return false;
        }
        conceptStore.deleteById(tenantId, conceptKey, String.valueOf(id));
        return true;
    }

    @Override
    public Object exists(Object concept, Object field, Object value) {
        if (conceptStore != null) {
            return exists(TenantScope.of("default"), concept, field, value);
        }
        Map<Object, Map<String, Object>> byId = storeByConcept.get(normalizeConcept(concept));
        if (byId == null) {
            return false;
        }
        String fieldName = Objects.toString(field, "");
        for (Map<String, Object> record : byId.values()) {
            Object candidate = record.get(fieldName);
            if (Objects.equals(candidate, value)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Object unique(Object concept, Object field, Object value) {
        boolean exists = (Boolean) exists(concept, field, value);
        return !exists;
    }

    /** With a ConceptStore the rows live there (see {@link #save}), so reads go there too, in one tenant only. */
    private Object findInStore(String tenantId, Object concept, Object id) {
        if (id == null) {
            return null;
        }
        return conceptStore.findById(tenantId, normalizeConcept(concept), String.valueOf(id))
                .map(InMemoryPersistenceCapabilityAdapter::rowOf)
                .orElse(null);
    }

    private List<Map<String, Object>> queryStore(String tenantId, Object concept, Object criteria) {
        Map<String, Object> wanted = new LinkedHashMap<>(criteriaMap(criteria));
        // The store is already read in one tenant, and a row the CRUD API wrote carries no tenant entry to match the
        // criterion the kernel stamps.
        wanted.keySet().removeIf(name -> "tenantId".equalsIgnoreCase(name) || "tenant_id".equalsIgnoreCase(name));
        List<Map<String, Object>> out = new ArrayList<>();
        for (ConceptRecord record : conceptStore.findAll(tenantId, normalizeConcept(concept))) {
            Map<String, Object> row = rowOf(record);
            if (matchesCriteria(row, wanted)) {
                out.add(row);
            }
        }
        return List.copyOf(out);
    }

    private static Map<String, Object> rowOf(ConceptRecord record) {
        Map<String, Object> row = new LinkedHashMap<>();
        if (record.data() != null) {
            row.putAll(record.data());
        }
        row.putIfAbsent("id", record.id());
        return immutableRecord(row);
    }

    private static String tenantOf(Map<String, Object> record) {
        Object tenant = record.get("tenantId");
        if (tenant == null) {
            tenant = record.get("tenant_id");
        }
        return tenant == null || String.valueOf(tenant).isBlank() ? "default" : String.valueOf(tenant);
    }

    /**
     * TEN-1: the isolated fallback store is keyed on concept + id alone, so a tenant-stamped save of
     * an id that another tenant already owns would replace that record. Refuse it, with the same code
     * and no hint of who owns the record, as the Postgres adapter does. (With a ConceptStore the
     * store itself keys on the tenant.) A record with no tenant marker on either side stays visible
     * to everyone, as before.
     */
    private void refuseOtherTenantsRecord(String conceptKey, Map<String, Object> record, Object id) {
        if (conceptStore != null) {
            return;
        }
        Map<Object, Map<String, Object>> byId = storeByConcept.get(conceptKey);
        Map<String, Object> existing = byId == null ? null : byId.get(id);
        if (existing == null) {
            return;
        }
        String incoming = explicitTenantOf(record);
        String owner = explicitTenantOf(existing);
        if (incoming != null && owner != null && !incoming.equals(owner)) {
            throw new IllegalArgumentException(
                    "PERSISTENCE_RECORD_NOT_IN_TENANT: record not found for this tenant in " + conceptKey);
        }
    }

    private static String explicitTenantOf(Map<String, Object> record) {
        Object tenant = record.get("tenantId");
        if (tenant == null) {
            tenant = record.get("tenant_id");
        }
        return tenant == null || String.valueOf(tenant).isBlank() ? null : String.valueOf(tenant);
    }

    /** The stored row's data for this concept + id (this record's tenant), or null when there is none. */
    private Map<String, Object> storedData(String conceptKey, Map<String, Object> record, Object id) {
        if (conceptStore != null) {
            return conceptStore.findById(tenantOf(record), conceptKey, String.valueOf(id))
                    .map(found -> found.data() == null ? new LinkedHashMap<String, Object>() : new LinkedHashMap<>(found.data()))
                    .orElse(null);
        }
        Map<Object, Map<String, Object>> byId = storeByConcept.get(conceptKey);
        Map<String, Object> existing = byId == null ? null : byId.get(id);
        return existing == null ? null : new LinkedHashMap<>(existing);
    }

    // ENG-6: same shape as PostgresPersistenceCapabilityAdapter#applyCreateDefaults -- with a
    // semantic policy wired, the full CRUD defaulting pass; without one, the legacy literal pass.
    private void applyCreateDefaults(Object concept, Map<String, Object> record, Object id, Object flowActor) {
        ConceptGatewaySemanticPolicy policy = semanticPolicy;
        if (policy == null) {
            applyFieldDefaults(concept, record);
            return;
        }
        ConceptGatewayRequestContext context = new ConceptGatewayRequestContext(
                ConceptGatewayOperation.SAVE,
                String.valueOf(concept),
                String.valueOf(id),
                tenantOf(record),
                record,
                // REG-337: a $user default resolves to the flow's acting user; null = anonymous.
                flowActor == null || String.valueOf(flowActor).isBlank()
                        ? null : ExecutionContext.of(tenantOf(record), String.valueOf(flowActor)),
                Optional.empty());
        ConceptSemanticDecision defaults = policy.applyDefaultsAndDerivedValues(context);
        if (!defaults.allowed()) {
            throw new IllegalArgumentException(defaults.code() + ": " + defaults.message());
        }
        ConceptSemanticDecision lifecycle = policy.validateLifecycleTransition(context.withData(defaults.data()));
        if (!lifecycle.allowed()) {
            throw new IllegalArgumentException(lifecycle.code() + ": " + lifecycle.message());
        }
        record.clear();
        record.putAll(lifecycle.data());
    }

    // Same as PostgresPersistenceCapabilityAdapter#applyFieldRules: a flow write never goes through
    // ConceptGateway.save, so the declared value rules run here and the normalized values are stored.
    private void applyFieldRules(Object concept, Map<String, Object> record, Object id) {
        ConceptGatewaySemanticPolicy policy = semanticPolicy;
        if (policy == null) {
            return;
        }
        ConceptSemanticDecision rules = policy.validateFieldRules(new ConceptGatewayRequestContext(
                ConceptGatewayOperation.SAVE,
                String.valueOf(concept),
                String.valueOf(id),
                tenantOf(record),
                record,
                null,
                Optional.empty()));
        if (!rules.allowed()) {
            throw new IllegalArgumentException(rules.code() + ": " + rules.message());
        }
        record.putAll(rules.data());
    }

    // Legacy literal-defaultValue-only pass (no semantic policy wired).
    private void applyFieldDefaults(Object concept, Map<String, Object> record) {
        if (compiledModel == null) {
            return;
        }
        String name = normalizeConcept(concept);
        CompiledConcept compiledConcept = null;
        for (CompiledConcept candidate : compiledModel.getConcepts()) {
            if (candidate.getName().equalsIgnoreCase(name)) {
                compiledConcept = candidate;
                break;
            }
        }
        if (compiledConcept == null) {
            return;
        }
        for (CompiledField field : compiledConcept.getFields()) {
            if (field.getSchema() == null || field.getSchema().getDefaultValue() == null) {
                continue;
            }
            Object existing = record.get(field.getName());
            if (existing == null || (existing instanceof String text && text.isBlank())) {
                record.put(field.getName(), field.getSchema().getDefaultValue());
            }
        }
    }

    private static String normalizeConcept(Object concept) {
        String value = Objects.toString(concept, "default").trim().toLowerCase();
        return value.isBlank() ? "default" : value;
    }

    /** The payload under the declared field names, as PostgresPersistenceCapabilityAdapter#useDeclaredFieldNames makes it. */
    private void useDeclaredFieldNames(Object concept, Map<String, Object> record) {
        ConceptGatewaySemanticPolicy policy = semanticPolicy;
        if (policy == null) {
            return;
        }
        Map<String, Object> declared;
        try {
            declared = new LinkedHashMap<>(policy.withDeclaredFieldNames(String.valueOf(concept), record));
        } catch (ConceptGatewayAccessDeniedException refused) {
            throw new IllegalArgumentException(refused.code() + ": " + refused.getMessage(), refused);
        }
        record.clear();
        record.putAll(declared);
    }

    private static Map<String, Object> mutableRecord(Object entity) {
        if (!(entity instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Persistence save expects a map-like entity");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                out.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return out;
    }

    private static Map<String, Object> criteriaMap(Object criteria) {
        if (criteria == null) {
            return Map.of();
        }
        if (!(criteria instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Query criteria must be a map");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                out.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return out;
    }

    private static boolean matchesCriteria(Map<String, Object> record, Map<String, Object> criteria) {
        for (Map.Entry<String, Object> criterion : criteria.entrySet()) {
            if (!Objects.equals(record.get(criterion.getKey()), criterion.getValue())) {
                return false;
            }
        }
        return true;
    }

    private static Map<String, Object> immutableRecord(Map<String, Object> source) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
