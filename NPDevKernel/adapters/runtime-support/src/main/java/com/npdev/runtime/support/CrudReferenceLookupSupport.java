package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException;
import com.npdev.kernel.concepts.ConceptListRequest;
import com.npdev.kernel.concepts.ConceptReadRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.storage.sql.SqlDialects;
import com.npdev.runtime.support.crud.sqlnaming.SqlNamingSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import static com.npdev.runtime.support.crud.bonds.BondNamingSupport.normalizeTenantForBondCheck;
import static com.npdev.runtime.support.crud.sqlnaming.SqlNamingSupport.columnName;
import static com.npdev.runtime.support.crud.sqlnaming.SqlNamingSupport.tableName;
import static com.npdev.runtime.support.crud.valuecoercion.ValueCoercionSupport.referenceValuesEqual;
import static com.npdev.runtime.support.crud.valuecoercion.ValueCoercionSupport.toInteger;
import static com.npdev.runtime.support.crud.valuecoercion.ValueCoercionSupport.toOffsetDateTime;
import static com.npdev.runtime.support.crud.valuecoercion.ValueCoercionSupport.toUuid;
import static com.npdev.runtime.support.GeneratedCrudRuntimeSupport.mapWithStringKeys;
import static com.npdev.runtime.support.GeneratedCrudRuntimeSupport.readMapValue;

/**
 * CARVE-3: reference-target existence checks (SQL and in-memory ConceptGateway paths) and the
 * resource-conflict / scope-exists lookups used by the invariant engine, moved byte-faithfully out of
 * GeneratedCrudRuntimeSupport. The ConceptGateway is optional and set after construction, so it is
 * written through setConceptGateway.
 */
final class CrudReferenceLookupSupport {
    private final GeneratedCrudRuntimeSupport owner;
    private final EntityManager entityManager;
    // The lookup names CelInvariantEngine.Lookups uses, so an INVARIANT_UNCHECKABLE names the same one.
    private static final String CONFLICT_LOOKUP = "conflict";
    private static final String SCOPE_LOOKUP = "scope";

    private ConceptGateway conceptGateway;

    CrudReferenceLookupSupport(GeneratedCrudRuntimeSupport owner, EntityManager entityManager) {
        this.owner = owner;
        this.entityManager = entityManager;
    }

    void setConceptGateway(ConceptGateway conceptGateway) {
        this.conceptGateway = conceptGateway;
    }

    private Optional<CompiledConcept> findEntity(String name) {
        return owner.findEntity(name);
    }

    private CompiledConcept requireEntity(String entityName) {
        return owner.requireEntity(entityName);
    }

    private Optional<CompiledField> idField(CompiledConcept entity) {
        return owner.idField(entity);
    }

    private ExecutionContext resolveCurrentCrudContext() {
        return owner.resolveCurrentCrudContext();
    }

    /**
     * REG-288: backs the field-level "reference points to an existing row" check. Searches only the
     * caller's tenant -- another tenant's row must not satisfy this tenant's reference -- and a failing
     * query throws instead of being answered "not found" (which reported a broken lookup as a bad
     * payload). A row that is genuinely absent is still false.
     */
    boolean existsByAnchor(CompiledConcept entity, CompiledField anchor, Object value) {
        return existsByAnchor(entity, anchor, value, false);
    }

    /**
     * {@code existenceOnly} is what the field-level schema validation always passes (and, in {@code
     * enforceBondTargetTenant}, what every reference that is not strictly read passes): in the in-memory engine the id
     * anchor is then read with {@code readForLabel} (tenant + soft delete + field visibility, the target's own
     * {@code access.read} NOT evaluated), which is what the JDBC engine's tenant + existence SELECT below already does
     * for every reference. A {@code via} anchor keeps the strict list in the in-memory engine -- a known remaining
     * difference from JDBC for a role that cannot read the target (no label-only list exists on the gateway).
     */
    boolean existsByAnchor(CompiledConcept entity, CompiledField anchor, Object value, boolean existenceOnly) {
        if (entity == null || anchor == null || value == null) {
            return false;
        }
        if (owner.usesGatewayStore()) {
            return existenceOnly
                    ? existsByAnchorViaConceptGateway(entity, anchor, value, null, true)
                    : existsByAnchorViaConceptGateway(entity, anchor, value);
        }
        String table = tableName(entity);
        String column = columnName(anchor);
        if (table.isBlank() || column.isBlank()) {
            return false;
        }

        try {
            Query query = entityManager.createNativeQuery(
                    SqlNamingSupport.existsSql(table, SqlNamingSupport.asText(column) + " = :value AND tenant_id = :tenantId")
            );
            query.setParameter("value", String.valueOf(value));
            query.setParameter("tenantId", callerTenant());
            List<?> rows = query.getResultList();
            return rows != null && !rows.isEmpty();
        } catch (RuntimeException failure) {
            throw new IllegalStateException(
                    "Checking reference target " + entity.getName() + " in table " + table + " failed", failure);
        }
    }

    // Reference-existence fallback for npdev.storage.mode=in-memory, where there is no
    // EntityManager and the referenced concept lives only in the ConceptGateway/ConceptStore.
    private boolean existsByAnchorViaConceptGateway(CompiledConcept entity, CompiledField anchor, Object value) {
        return existsByAnchorViaConceptGateway(entity, anchor, value, null);
    }

    // explicitContext: the caller's context when it has one (enforceBondTargetTenant), so the
    // tenant-keyed store read is scoped to THAT tenant; null falls back to the current CRUD context.
    // REG-288: a failed gateway read throws instead of being answered "not found"; an access denial
    // on the target concept propagates unchanged (it names the concept, never a row).
    boolean existsByAnchorViaConceptGateway(
            CompiledConcept entity,
            CompiledField anchor,
            Object value,
            ExecutionContext explicitContext
    ) {
        return existsByAnchorViaConceptGateway(entity, anchor, value, explicitContext, false);
    }

    // existenceOnly (REG-336): the scalar bond check's tenant + existence question, the one the JDBC engine's
    // SELECT answers -- an id anchor is read with readForLabel, so the target's own row-level access.read does not
    // turn an UNCHANGED reference into a refusal (the strict read is GeneratedCrudRuntimeSupport's separate check
    // for a changed one). A `via` anchor keeps the list below.
    boolean existsByAnchorViaConceptGateway(
            CompiledConcept entity,
            CompiledField anchor,
            Object value,
            ExecutionContext explicitContext,
            boolean existenceOnly
    ) {
        if (conceptGateway == null) {
            return false;
        }
        try {
            ExecutionContext context = explicitContext != null ? explicitContext : resolveCurrentCrudContext();
            String anchorName = anchor.getName();
            if ("id".equalsIgnoreCase(anchorName)) {
                ConceptReadRequest request = new ConceptReadRequest(entity.getName(), String.valueOf(value), context.tenantId());
                return (existenceOnly
                        ? conceptGateway.readForLabel(request, context)
                        : conceptGateway.read(request, context)
                ).isPresent();
            }
            return conceptGateway.list(new ConceptListRequest(entity.getName(), context.tenantId()), context)
                    .stream()
                    .anyMatch(record -> referenceValuesEqual(record.data().get(anchorName), value));
        } catch (ConceptGatewayAccessDeniedException denied) {
            throw denied;
        } catch (RuntimeException failure) {
            throw new IllegalStateException(
                    "Checking reference target " + entity.getName() + " through the ConceptGateway failed", failure);
        }
    }

    /**
     * One field of the stored row {@code id}, read through the ConceptGateway: the in-memory storage
     * mode has no EntityManager, so the row lives only in the ConceptStore (REG-275: the lifecycle
     * transition check needs the row's CURRENT status and silently skipped itself without one).
     * Empty when there is no gateway or no such row. REG-288: a failed read throws instead of being
     * answered "empty", which made the lifecycle transition check silently skip itself; an access
     * denial propagates unchanged.
     */
    Optional<Object> readFieldViaConceptGateway(CompiledConcept entity, UUID id, String fieldName) {
        if (conceptGateway == null || entity == null || id == null || fieldName == null) {
            return Optional.empty();
        }
        try {
            ExecutionContext context = resolveCurrentCrudContext();
            return conceptGateway.read(new ConceptReadRequest(entity.getName(), id.toString(), context.tenantId()), context)
                    .map(record -> record.data().get(fieldName));
        } catch (ConceptGatewayAccessDeniedException denied) {
            throw denied;
        } catch (RuntimeException failure) {
            throw new IllegalStateException(
                    "Reading " + entity.getName() + "." + fieldName + " through the ConceptGateway failed", failure);
        }
    }

    /**
     * REG-287: backs a REST write's conflicts()/overlapsProvider() rule. Searches only the caller's
     * tenant -- a booking in another tenant must not block this tenant's slot -- and refuses with
     * {@link CelInvariantEngine.LookupUnavailableException} (INVARIANT_UNCHECKABLE) when the rule names
     * an unknown concept or field or the query fails, instead of answering "no conflict". A payload
     * missing the resource, start or duration has nothing to collide with and is still "no conflict".
     */
    boolean resourceHasConflict(
            String entityName,
            String resourceFieldPath,
            Object resourceIdValue,
            String startsAtFieldPath,
            Object scheduledAtValue,
            String durationMinutesFieldPath,
            Object durationMinutesValue,
            Object excludeIdValue,
            Object payload
    ) {
        CompiledConcept entity = requireLookupEntity(CONFLICT_LOOKUP, entityName);
        requireLookupField(CONFLICT_LOOKUP, entity, resourceFieldPath);
        requireLookupField(CONFLICT_LOOKUP, entity, startsAtFieldPath);
        requireLookupField(CONFLICT_LOOKUP, entity, durationMinutesFieldPath);

        Object effectiveExcludeId = resolveConflictExcludeId(excludeIdValue, payload);
        // Whatever the field holds: a reference id, or a text such as a room code (which used to be "no conflict" here).
        UUID resourceUuid = toUuid(resourceIdValue);
        String resourceId = resourceUuid != null ? resourceUuid.toString()
                : resourceIdValue == null ? "" : String.valueOf(resourceIdValue).trim();
        OffsetDateTime start = toOffsetDateTime(scheduledAtValue);
        Integer durationMinutes = toInteger(durationMinutesValue);
        UUID excludeId = toUuid(effectiveExcludeId);
        if (resourceId.isEmpty() || start == null || durationMinutes == null || durationMinutes <= 0) {
            return false;
        }
        OffsetDateTime newEnd = start.plusMinutes(durationMinutes);
        if (owner.usesGatewayStore()) {
            // B35: every row of the tenant, not the ones the caller may read -- a hidden booking is still a booking.
            com.npdev.kernel.ports.ConceptStore rows = owner.ruleRows();
            if (rows != null) {
                try {
                    return CelInvariantEngine.Lookups.fromConceptStore(rows, callerTenant(), entity.getName()).conflict()
                            .conflicts(resourceFieldPath, resourceId, startsAtFieldPath, start, durationMinutesFieldPath,
                                    durationMinutes, excludeId == null ? null : excludeId.toString(), payload);
                } catch (RuntimeException failure) {
                    throw unavailable(CONFLICT_LOOKUP, "searching " + entity.getName() + " failed: " + failure.getMessage());
                }
            }
            return resourceHasConflictViaConceptGateway(
                    entity, resourceFieldPath, resourceId, startsAtFieldPath, start, durationMinutesFieldPath, newEnd, excludeId);
        }

        String table = tableName(entity);
        Optional<CompiledField> idField = idField(entity);
        if (table.isBlank() || idField.isEmpty()) {
            throw unavailable(CONFLICT_LOOKUP, "entity " + entityName + " has no table or id column to search");
        }
        String resourceColumn = columnName(entity, resourceFieldPath);
        String startsAtColumn = columnName(entity, startsAtFieldPath);
        String durationColumn = columnName(entity, durationMinutesFieldPath);
        String idColumn = columnName(idField.get());

        List<?> rows;
        try {
            // Case ignored, as the store search and referenceValuesEqual do: an id or a code written in capitals is
            // the same resource.
            Query query = entityManager.createNativeQuery(
                    "SELECT " + idColumn + ", " + startsAtColumn + ", " + durationColumn + " "
                            + "FROM " + table + " "
                            + "WHERE LOWER(" + SqlNamingSupport.asText(resourceColumn) + ") = :resourceId "
                            + "  AND tenant_id = :tenantId "
                            + "  AND (:excludeId = '' OR LOWER(" + SqlNamingSupport.asText(idColumn) + ") <> :excludeId)"
                            // REG-400: a deleted booking no longer holds its slot.
                            + (entity.isSoftDelete() ? " AND deleted_at IS NULL" : "")
            );
            query.setParameter("resourceId", resourceId.toLowerCase(java.util.Locale.ROOT));
            query.setParameter("tenantId", callerTenant());
            query.setParameter("excludeId", excludeId == null ? "" : excludeId.toString());
            rows = query.getResultList();
        } catch (RuntimeException failure) {
            throw unavailable(CONFLICT_LOOKUP, "searching " + table + " failed: " + failure.getMessage());
        }
        if (rows == null) {
            return false;
        }
        for (Object row : rows) {
            if (!(row instanceof Object[] values) || values.length < 3) {
                continue;
            }
            // A native query answers in the driver's own types: SQL Server's datetime is one no JDK code reads, and
            // taken as "no start" it let a restore bring a booking back over a newer one.
            Object existingStart = SqlDialects.active().readValue(values[1]);
            if (existingStart != null && toOffsetDateTime(existingStart) == null) {
                throw unavailable(CONFLICT_LOOKUP, "the " + startsAtColumn + " of a row in " + table
                        + " is a " + existingStart.getClass().getName() + ", not a date and time");
            }
            if (overlaps(start, newEnd, existingStart, values[2])) {
                return true;
            }
        }
        return false;
    }

    // Conflict-detection fallback for npdev.storage.mode=in-memory, where there is no
    // EntityManager and the resource's existing bookings live only in the ConceptGateway/ConceptStore.
    private boolean resourceHasConflictViaConceptGateway(
            CompiledConcept entity,
            String resourceFieldPath,
            String resourceId,
            String startsAtFieldPath,
            OffsetDateTime start,
            String durationMinutesFieldPath,
            OffsetDateTime newEnd,
            UUID excludeId
    ) {
        return listViaConceptGateway(CONFLICT_LOOKUP, entity).stream().anyMatch(record -> {
            Map<String, Object> data = record.data();
            if (!referenceValuesEqual(data.get(resourceFieldPath), resourceId)) {
                return false;
            }
            UUID rowId = toUuid(data.get("id"));
            if (excludeId != null && excludeId.equals(rowId)) {
                return false;
            }
            return overlaps(start, newEnd, data.get(startsAtFieldPath), data.get(durationMinutesFieldPath));
        });
    }

    static boolean overlaps(OffsetDateTime start, OffsetDateTime newEnd, Object existingStartValue, Object existingDurationValue) {
        OffsetDateTime existingStart = toOffsetDateTime(existingStartValue);
        Integer existingDuration = toInteger(existingDurationValue);
        if (existingStart == null || existingDuration == null || existingDuration <= 0) {
            return false;
        }
        OffsetDateTime existingEnd = existingStart.plusMinutes(existingDuration);
        return start.isBefore(existingEnd) && existingStart.isBefore(newEnd);
    }

    /**
     * REG-287: backs a REST write's scope.exists(concept, field, value). Searches only the caller's
     * tenant -- another tenant's row must neither satisfy the rule nor reveal that it exists -- and
     * refuses with {@link CelInvariantEngine.LookupUnavailableException} when the concept or field is
     * unknown (a dotted path included) or the query fails, instead of answering "not found". A null or
     * blank expected value matches nothing and is still "not found".
     */
    boolean scopeExists(String conceptName, String fieldPath, Object expectedValue) {
        CompiledConcept entity = requireLookupEntity(SCOPE_LOOKUP, conceptName);
        String field = fieldPath == null ? "" : fieldPath.trim();
        requireLookupField(SCOPE_LOOKUP, entity, field);
        String expectedText = expectedValue == null ? "" : String.valueOf(expectedValue).trim();
        if (expectedText.isEmpty()) {
            return false;
        }
        if (owner.usesGatewayStore()) {
            com.npdev.kernel.ports.ConceptStore rows = owner.ruleRows();
            if (rows != null) {
                try {
                    return rows.existsUnique(callerTenant(), entity.getName(), List.of(field), List.of(expectedText), null);
                } catch (RuntimeException failure) {
                    throw unavailable(SCOPE_LOOKUP, "searching " + entity.getName() + " failed: " + failure.getMessage());
                }
            }
            return listViaConceptGateway(SCOPE_LOOKUP, entity).stream()
                    .anyMatch(record -> referenceValuesEqual(record.data().get(field), expectedText));
        }

        String table = tableName(entity);
        if (table.isBlank()) {
            throw unavailable(SCOPE_LOOKUP, "entity " + conceptName + " has no table to search");
        }
        String column = columnName(entity, field);
        try {
            Query query = entityManager.createNativeQuery(
                    SqlNamingSupport.existsSql(table,
                            SqlNamingSupport.asText(column) + " = :expectedValue AND tenant_id = :tenantId")
            );
            query.setParameter("expectedValue", expectedText);
            query.setParameter("tenantId", callerTenant());
            List<?> rows = query.getResultList();
            return rows != null && !rows.isEmpty();
        } catch (RuntimeException failure) {
            throw unavailable(SCOPE_LOOKUP, "searching " + table + " failed: " + failure.getMessage());
        }
    }

    // The tenant the generated service writes into tenant_id: the caller's, "default" when there is none.
    private String callerTenant() {
        return normalizeTenantForBondCheck(resolveCurrentCrudContext().tenantId());
    }

    private CompiledConcept requireLookupEntity(String lookup, String entityName) {
        if (entityName == null || entityName.isBlank()) {
            throw unavailable(lookup, "the rule names no entity");
        }
        return findEntity(entityName)
                .orElseThrow(() -> unavailable(lookup, "unknown entity " + entityName));
    }

    private static void requireLookupField(String lookup, CompiledConcept entity, String fieldName) {
        boolean declared = fieldName != null && !fieldName.isBlank() && entity.getFields().stream()
                .anyMatch(field -> field != null && fieldName.trim().equalsIgnoreCase(field.getName()));
        if (!declared) {
            throw unavailable(lookup, "entity " + entity.getName() + " has no field '" + fieldName + "'");
        }
    }

    private List<ConceptRecord> listViaConceptGateway(String lookup, CompiledConcept entity) {
        if (conceptGateway == null) {
            throw unavailable(lookup, "there is neither an EntityManager nor a ConceptGateway to search");
        }
        try {
            ExecutionContext context = resolveCurrentCrudContext();
            return conceptGateway.list(new ConceptListRequest(entity.getName(), context.tenantId()), context);
        } catch (RuntimeException failure) {
            throw unavailable(lookup, "listing " + entity.getName() + " failed: " + failure.getMessage());
        }
    }

    private static CelInvariantEngine.LookupUnavailableException unavailable(String lookup, String reason) {
        return new CelInvariantEngine.LookupUnavailableException(lookup, reason);
    }

    private Object resolveConflictExcludeId(Object excludeIdValue, Object payload) {
        UUID explicit = toUuid(excludeIdValue);
        if (explicit != null) {
            return explicit;
        }
        if (!(payload instanceof Map<?, ?> rawMap)) {
            return excludeIdValue;
        }
        Map<String, Object> map = mapWithStringKeys(rawMap);
        Object fromId = readMapValue(map, "id");
        UUID id = toUuid(fromId);
        if (id != null) {
            return id;
        }
        Object fromShadowId = readMapValue(map, "__id");
        UUID shadowId = toUuid(fromShadowId);
        if (shadowId != null) {
            return shadowId;
        }
        return excludeIdValue;
    }
}
