
package com.npdev.adapters.persistence.postgres;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledLifecycle;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.SqlIdentifierSupport;
import com.npdev.dsl.v1.compiled.SqlTypeSupport;
import com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException;
import com.npdev.kernel.concepts.ConceptGatewayOperation;
import com.npdev.kernel.concepts.ConceptGatewayRequestContext;
import com.npdev.kernel.concepts.ConceptGatewaySemanticPolicy;
import com.npdev.kernel.concepts.ConceptSemanticDecision;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.ports.PersistenceCapabilityContract;
import com.npdev.kernel.storage.sql.H2Dialect;
import com.npdev.kernel.storage.sql.PostgresDialect;
import com.npdev.kernel.storage.sql.SqlDialect;
import com.npdev.kernel.storage.sql.SqlDialects;
import com.npdev.kernel.storage.sql.UpsertPlan;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.ports.TenantScope;
import com.npdev.kernel.ports.TenantScopedPersistenceCapabilityContract;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * JDBC-based Postgres implementation of the persistence capability.
 *
 * Runtime payload keys are accepted only when they can be resolved to actual
 * database columns for the target table. This prevents accidental SQL generation
 * from stale or non-canonical field names.
 */
public final class PostgresPersistenceCapabilityAdapter
        implements PersistenceCapabilityContract, TenantScopedPersistenceCapabilityContract {

    private final DataSource dataSource;
    private final CompiledModel compiledModel;
    private final Map<String, TableColumns> tableColumnsCache = new ConcurrentHashMap<>();
    private final SqlDialect dialect;
    private volatile ConceptGatewaySemanticPolicy semanticPolicy;
    private volatile ConceptStore conceptStore;

    public PostgresPersistenceCapabilityAdapter(DataSource dataSource) {
        this(dataSource, null);
    }

    // Flow-compiled createConcept/updateConcept steps dispatch straight to this adapter's save(),
    // bypassing the generated per-concept service's enforceWithKernel/validateLifecycleTransitions
    // check that generic CRUD PUT/POST goes through (that check only exists in generated code, not
    // here). Without compiledModel, a concept's lifecycle-declared transitions were silently
    // unenforced on this path -- confirmed live: a flow-driven update jumped a Recebimento straight
    // from its initial stage to its terminal stage, skipping two required stages, with no error.
    public PostgresPersistenceCapabilityAdapter(DataSource dataSource, CompiledModel compiledModel) {
        this(dataSource, compiledModel, SqlDialects.active());
    }

    /** Explicit dialect, for the conformance suite and for a host that pins its engine at boot. */
    public PostgresPersistenceCapabilityAdapter(
            DataSource dataSource, CompiledModel compiledModel, SqlDialect dialect) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.compiledModel = compiledModel;
        this.dialect = Objects.requireNonNull(dialect, "dialect");
    }

    /**
     * ENG-6: the same defaulting pass generic CRUD create runs (defaults, defaultExpression incl.
     * sequences, derived values, lifecycle initial state). Set by the host after construction
     * (a setter, not a constructor argument, so every existing call site keeps compiling);
     * {@code null} keeps the legacy literal-default-only behaviour. Applied on create only.
     */
    public void setSemanticPolicy(ConceptGatewaySemanticPolicy policy) {
        this.semanticPolicy = policy;
    }

    /**
     * The application's ConceptStore, which this adapter's writes pass through ({@link ConceptStore#writeThrough})
     * so that rollups and live-change notices follow a flow's write as they follow every other one. Set by the host
     * after construction; {@code null} (a bare adapter) writes the row and nothing else.
     */
    public void setConceptStore(ConceptStore store) {
        this.conceptStore = store;
    }

    @Override
    public Object save(Object entity) {
        return save("default", entity);
    }

    public Object save(Object concept, Object entity) {
        String table = tableName(concept);
        Map<String, Object> runtimeRecord = mutableRecord(entity);
        // REG-264: a flow updateConcept step, or a createConcept that skips, marks its save; the marker is never a column.
        Object writeMode = runtimeRecord.remove(PersistenceCapabilityContract.WRITE_MODE_KEY);
        // REG-337: the flow's authenticated actor, for a $user default on create; never a column.
        Object flowActor = runtimeRecord.remove(PersistenceCapabilityContract.ACTOR_KEY);
        useDeclaredFieldNames(concept, runtimeRecord);

        Object id = PersistenceCapabilityContract.writtenRowId(concept, runtimeRecord);
        boolean idWasGenerated = false;
        if (id == null) {
            id = UUID.randomUUID().toString();
            idWasGenerated = true;
        }
        // Always normalize the id onto the canonical runtime "id" key. The schema-aware
        // resolveColumn maps "id" to whatever the table's real primary-key column is (e.g.
        // "id" or "user_id"), so injecting a concept-derived field like "contactId" only
        // produces a phantom column that normalizeRecordForSave rejects.
        runtimeRecord.put("id", id);

        Object rowId = id;
        boolean newId = idWasGenerated;
        CompiledConcept followed = followedConcept(concept);
        if (followed == null) {
            return writeRow(concept, table, runtimeRecord, rowId, newId, writeMode, flowActor);
        }
        String tenant = recordTenant(runtimeRecord);
        return conceptStore.writeThrough(tenant == null ? TenantScope.DEFAULT_TENANT_ID : tenant,
                followed.getName(), String.valueOf(rowId),
                () -> writeRow(concept, table, runtimeRecord, rowId, newId, writeMode, flowActor));
    }

    /**
     * The payload under the declared field names: the lifecycle and value checks below look a field up by its declared
     * name, while {@link #resolveColumn} takes other spellings of it to the same column.
     */
    private void useDeclaredFieldNames(Object concept, Map<String, Object> runtimeRecord) {
        ConceptGatewaySemanticPolicy policy = semanticPolicy;
        if (policy == null) {
            return;
        }
        Map<String, Object> declared;
        try {
            declared = new LinkedHashMap<>(policy.withDeclaredFieldNames(String.valueOf(concept), runtimeRecord));
        } catch (ConceptGatewayAccessDeniedException refused) {
            throw new IllegalArgumentException(refused.code() + ": " + refused.getMessage(), refused);
        }
        runtimeRecord.clear();
        runtimeRecord.putAll(declared);
    }

    /** The model's concept behind {@code concept} when this adapter's writes go through a store, else {@code null}. */
    private CompiledConcept followedConcept(Object concept) {
        return conceptStore == null ? null : findCompiledConcept(concept);
    }

    private Object writeRow(Object concept, String table, Map<String, Object> runtimeRecord, Object id,
                            boolean idWasGenerated, Object writeMode, Object flowActor) {
        boolean updateOnly = PersistenceCapabilityContract.WRITE_MODE_UPDATE.equals(writeMode);
        boolean insertOnly = PersistenceCapabilityContract.WRITE_MODE_INSERT.equals(writeMode);
        try (Connection connection = dataSource.getConnection()) {
            TableColumns tableColumns = resolveTableColumns(connection, table);
            String idColumn = resolveIdColumn(table, tableColumns);
            // ENG-6: defaults are a CREATE-time concern. A freshly minted id is always a create; an
            // explicit id is a create only when no row carries it yet. An update never re-defaults
            // (a partial updateConcept payload must not reset untouched fields).
            // TEN-1: when the record carries a tenant and the table is tenant-scoped, an existing row
            // owned by ANOTHER tenant is refused -- matching it by id alone would overwrite it and
            // re-stamp it as the caller's. Tables without a tenant_id column stay unscoped (REG-43/50).
            String recordTenant = recordTenant(runtimeRecord);
            boolean tenantScoped = recordTenant != null && tableColumns.hasColumn(TENANT_COLUMN);
            if (recordTenant != null) {
                enforceMetadataAvailableForTenantScoping(tableColumns, table, "save");
            }
            RowOwnership ownership = idWasGenerated
                    ? RowOwnership.ABSENT
                    : rowOwnership(connection, table, tableColumns, idColumn, id, tenantScoped ? recordTenant : null,
                            deletionMarkColumn(concept, tableColumns));
            if (ownership == RowOwnership.OTHER_TENANT) {
                throw new IllegalArgumentException(
                        "PERSISTENCE_RECORD_NOT_IN_TENANT: record not found for this tenant in " + table);
            }
            if (ownership == RowOwnership.DELETED && !updateOnly) {
                throw new IllegalArgumentException("PERSISTENCE_RECORD_DELETED: Unique constraint violated: a deleted "
                        + table + " record has id " + id);
            }
            if (ownership == RowOwnership.SAME_TENANT && insertOnly) {
                throw new IllegalArgumentException(
                        "Unique constraint violated: a " + table + " record already has id " + id);
            }
            boolean creating = ownership == RowOwnership.ABSENT;
            if (updateOnly && ownership != RowOwnership.SAME_TENANT) {
                // REG-264: the REST PUT answers 404 for an id with no row; an updateConcept step must
                // not turn the same id into a create. IllegalArgumentException is the adapter's
                // CONTRACT-failure signal (the caller named something that is not there).
                throw new IllegalArgumentException(
                        "PERSISTENCE_RECORD_NOT_FOUND: no " + table + " record with id " + id + " to update");
            }
            boolean versionMoves = false;
            if (creating) {
                applyCreateDefaults(concept, runtimeRecord, flowActor);
            } else {
                // REG-263: a written-over row moves to the next version, whatever the write mode, so a form opened
                // before the write is refused instead of undoing it.
                versionMoves = bumpVersion(connection, table, tableColumns, idColumn, id, runtimeRecord);
            }
            applyFieldRules(concept, runtimeRecord);
            enforceLifecycleTransition(connection, concept, table, tableColumns, id, runtimeRecord,
                    tenantScoped ? recordTenant : null);
            Map<String, Object> sqlRecord = normalizeRecordForSave(table, runtimeRecord, tableColumns);
            refuseDeletionMark(concept, table, tableColumns, sqlRecord);
            // TEN-1: tenantId, tenant_id and TENANT_ID name one column and the last one wins. The tenant written is
            // the one the ownership check above used, not another spelling a caller's payload carried.
            if (tenantScoped) {
                sqlRecord.put(tableColumns.columnName(TENANT_COLUMN), recordTenant);
            }
            // The same for the id: the row written is the row the ownership check looked at, not another one named by a
            // second spelling ("ID") in the payload.
            sqlRecord.put(idColumn, id);

            List<String> columns = new ArrayList<>(sqlRecord.keySet());
            ensureColumnFirst(columns, idColumn);

            // A row that appears after the check above still ends as a unique violation when only an insert is allowed.
            UpsertPlan plan;
            if (!creating) {
                plan = buildUpdatePlan(connection, table, columns, idColumn, tableColumns, versionMoves,
                        tenantScoped ? tableColumns.columnName(TENANT_COLUMN) : null,
                        deletionMarkColumn(concept, tableColumns));
                if (plan == null) {
                    return immutableRecord(runtimeRecord);
                }
            } else {
                plan = insertOnly
                        ? buildInsertPlan(connection, table, columns)
                        : buildUpsertPlan(connection, table, columns, idColumn);
            }
            Map<String, String> dslTypeByColumn = dslTypeByColumn(concept, table, tableColumns);
            // UpsertPlan's execution rule, in one place: run the steps in order and STOP after the
            // first that affects a row. One step is "just run it" (the engines whose native upsert
            // can name its conflict target); two steps are UPDATE-then-INSERT, where the INSERT runs
            // only when the UPDATE matched nothing -- i.e. the row is not there yet (STOR-11).
            boolean written = false;
            for (UpsertPlan.Step step : plan.steps()) {
                try (PreparedStatement ps = connection.prepareStatement(step.sql())) {
                    int idx = 1;
                    for (String column : step.bindColumns()) {
                        Object value = sqlRecord.get(column);
                        value = coerceValueForColumn(column, value, dslTypeByColumn.get(column));
                        ps.setObject(idx++, bindable(ps, value));
                    }
                    if (ps.executeUpdate() > 0) {
                        written = true;
                        break;
                    }
                }
            }
            if (!creating && !written) {
                throw new IllegalArgumentException("PERSISTENCE_RECORD_NOT_FOUND: the " + table + " record with id "
                        + id + " was removed while it was being updated");
            }
            return immutableRecord(runtimeRecord);

        } catch (SQLException e) {
            if (dialect.isUniqueViolation(e)) {
                // REG-306: a duplicate answers 409 through the generated service's requireFlowSucceeded,
                // which matches the failure text on "unique constraint"; H2's own wording matched nothing,
                // so a flow write's duplicate answered 500. Name it here, whatever the engine says.
                throw new IllegalArgumentException(logged(table, e,
                        "Unique constraint violated persisting " + concept + ": another record holds that value"), e);
            }
            if (isIntegrityConstraintViolation(e)) {
                // SQLState class 23 = integrity constraint violation (foreign key / unique / not null
                // / check). Surface it as IllegalArgumentException so the kernel classifies the
                // capability failure as a CONTRACT violation (a bad/missing reference supplied by the
                // caller) instead of a generic system_exception. The DB still rejects the write — this
                // only sharpens the error code reported to the caller (e.g. a bond to a missing row).
                throw new IllegalArgumentException(logged(table, e, "Referential/constraint violation persisting "
                        + concept + ": a value names no record, or a required value is missing"), e);
            }
            throw new IllegalStateException(logged(table, e, "Persistence save failed for " + concept), e);
        }
    }

    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(PostgresPersistenceCapabilityAdapter.class.getName());

    /** The database's own words (table, statement) go to the server log; {@code answer} is what the caller reads. */
    private static String logged(String table, SQLException failure, String answer) {
        LOG.log(java.util.logging.Level.WARNING, answer + " (table " + table + ")", failure);
        return answer;
    }

    private static final String VERSION_FIELD = "version";
    private static final String ROW_VERSION_COLUMN = "row_version";

    /**
     * REG-263: a write over a row changes it, so its {@code version} moves to the next value the way the REST PUT's
     * does. A higher version the caller named is kept; one read before never moves the row back. Leaves the record
     * alone when the table keeps no version, or the stored value is not a number. True when the version moves by one:
     * the statement then adds it to what is stored, so two writes at once each count.
     */
    private boolean bumpVersion(Connection connection, String table, TableColumns tableColumns, String idColumn,
                             Object id, Map<String, Object> runtimeRecord) throws SQLException {
        if (!tableColumns.hasColumn(VERSION_FIELD)) {
            return false;
        }
        String versionColumn = tableColumns.columnName(VERSION_FIELD);
        String sql = named("SELECT {2} FROM {1} WHERE {0} = ?", idColumn, table, versionColumn);
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setObject(1, bindable(ps, coerceValueForColumn(idColumn, id)));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs == null || !rs.next()) {
                    return false;
                }
                Object stored = rs.getObject(1);
                long current = stored instanceof Number number ? number.longValue() : 0L;
                if ((stored == null || stored instanceof Number)
                        && !(runtimeRecord.get(VERSION_FIELD) instanceof Number named && named.longValue() > current)) {
                    runtimeRecord.put(VERSION_FIELD, current + 1);
                    return true;
                }
            }
        }
        return false;
    }

    /** Who owns the row an id points at, as far as the caller's tenant is concerned (TEN-1). DELETED is a soft-deleted
     *  row of the caller's own tenant: the access rules read live rows only, so nothing here may write over it. */
    private enum RowOwnership { ABSENT, SAME_TENANT, OTHER_TENANT, DELETED }

    private static final String DELETION_MARK_COLUMN = "deleted_at";

    /** The column that marks a soft-deleted row, or null when the concept is not soft-deleted or declares that field itself. */
    private String deletionMarkColumn(Object concept, TableColumns tableColumns) {
        CompiledConcept compiledConcept = findCompiledConcept(concept);
        if (compiledConcept == null || !compiledConcept.isSoftDelete() || !tableColumns.hasColumn(DELETION_MARK_COLUMN)
                || compiledConcept.getFields().stream()
                        .anyMatch(field -> DELETION_MARK_COLUMN.equalsIgnoreCase(toDbColumn(field.getName())))) {
            return null;
        }
        return tableColumns.columnName(DELETION_MARK_COLUMN);
    }

    /** Only a delete or a restore sets the deletion mark, each with its own rule; a save naming it would be either one
     *  unjudged. An empty mark on the live row says nothing new and is dropped. */
    private void refuseDeletionMark(Object concept, String table, TableColumns tableColumns, Map<String, Object> sqlRecord) {
        String column = deletionMarkColumn(concept, tableColumns);
        if (column != null && sqlRecord.remove(column) != null) {
            throw unknownFieldException(table, List.of(toRuntimeField(column)), tableColumns);
        }
    }

    /** The tenant stamped on a save payload (tenantId / tenant_id), or null when it carries none. */
    private static String recordTenant(Map<String, Object> runtimeRecord) {
        Object tenant = runtimeRecord.get("tenantId");
        if (tenant == null) {
            tenant = runtimeRecord.get(TENANT_COLUMN);
        }
        return tenant == null || String.valueOf(tenant).isBlank() ? null : String.valueOf(tenant);
    }

    /**
     * Existence check for save(). With a {@code tenantId} (tenant-scoped table, tenant-stamped record)
     * it also reads the row's tenant, so a row of another tenant is told apart from "no such row".
     * Without one it is the plain by-id lookup. The native upsert that follows runs on this same
     * connection straight after, so this check is the guard for engines whose upsert is keyed on the
     * primary key alone.
     */
    private RowOwnership rowOwnership(Connection connection, String table, TableColumns tableColumns,
                                      String idColumn, Object id, String tenantId, String deletionMark) throws SQLException {
        String tenantColumn = tenantId == null ? null : tableColumns.columnName(TENANT_COLUMN);
        String sql = named(
                "SELECT {0}" + (tenantColumn == null ? "" : ", {2}") + (deletionMark == null ? "" : ", {3}")
                        + " FROM {1} WHERE {0} = ?", idColumn, table, tenantColumn, deletionMark);
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setObject(1, bindable(ps, coerceValueForColumn(idColumn, id)));
            // A null ResultSet (a minimal JDBC double that does not stub executeQuery) means "no row".
            try (ResultSet rs = ps.executeQuery()) {
                if (rs == null || !rs.next()) {
                    return RowOwnership.ABSENT;
                }
                String owner = tenantColumn == null ? null : rs.getString(2);
                if (owner != null && !owner.equals(tenantId)) {
                    return RowOwnership.OTHER_TENANT;
                }
                return deletionMark != null && rs.getObject(tenantColumn == null ? 2 : 3) != null
                        ? RowOwnership.DELETED : RowOwnership.SAME_TENANT;
            }
        }
    }

    private void enforceLifecycleTransition(
            Connection connection,
            Object concept,
            String table,
            TableColumns tableColumns,
            Object id,
            Map<String, Object> runtimeRecord,
            String tenantId
    ) throws SQLException {
        if (compiledModel == null) {
            return;
        }
        CompiledConcept compiledConcept = findCompiledConcept(concept);
        if (compiledConcept == null) {
            return;
        }
        CompiledLifecycle lifecycle = compiledConcept.getLifecycle();
        if (lifecycle == null || lifecycle.getStatusField() == null || lifecycle.getStatusField().isBlank()) {
            return;
        }
        String statusField = lifecycle.getStatusField();
        if (!runtimeRecord.containsKey(statusField)) {
            return;
        }
        String statusColumn = resolveColumn(table, statusField, tableColumns);
        String idColumn = resolveIdColumn(table, tableColumns);
        if (statusColumn == null) {
            return;
        }

        String previousValue = null;
        boolean rowExists = false;
        // TEN-1: on a tenant-scoped save the previous state is read from the caller's own row only.
        String sql = "SELECT " + quoted(statusColumn) + " FROM " + quoted(table) + " WHERE " + quoted(idColumn) + " = ?"
                + (tenantId == null ? "" : " AND " + quoted(tableColumns.columnName(TENANT_COLUMN)) + " = ?");
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setObject(1, bindable(ps, coerceValueForColumn(idColumn, id)));
            if (tenantId != null) {
                ps.setString(2, tenantId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    rowExists = true;
                    Object raw = rs.getObject(1);
                    previousValue = raw == null ? null : String.valueOf(raw);
                }
            }
        }
        if (!rowExists || previousValue == null) {
            return;
        }

        Object nextValueRaw = runtimeRecord.get(statusField);
        String nextValue = nextValueRaw == null ? null : String.valueOf(nextValueRaw);
        if (previousValue.equals(nextValue)) {
            return;
        }
        String fromValue = previousValue;
        boolean allowed = lifecycle.getTransitions().stream()
                .anyMatch(transition -> fromValue.equals(transition.getFrom())
                        && Objects.equals(nextValue, transition.getTo()));
        if (!allowed) {
            throw new IllegalArgumentException(
                    "Status transition from '" + previousValue + "' to '" + nextValue
                            + "' is not allowed for " + compiledConcept.getName());
        }
    }

    /**
     * Maps each of the target concept's declared fields onto its resolved column name, with the type
     * its column holds, so {@link #coerceValueForColumn} can convert the JSON-string value it receives
     * from a Flow's runtime payload into a real {@code java.sql.Date}/{@code Timestamp}/{@code UUID}
     * instead of relying on the English-naming-convention heuristics
     * ({@code isUuidColumn}/{@code isDateColumn}/{@code isTimestampColumn}) (which never matched Portuguese-named columns like {@code data_movimento} —
     * confirmed live: every date-bearing WmsOffice concept saved via a Flow's createConcept/
     * updateConcept step failed against Postgres with "column is of type date but expression is
     * of type character varying" until this lookup was added). Empty when the model doesn't know
     * the concept (mirrors every other {@code compiledModel == null} guard in this class).
     */
    private Map<String, String> dslTypeByColumn(Object concept, String table, TableColumns tableColumns) {
        CompiledConcept compiledConcept = findCompiledConcept(concept);
        if (compiledConcept == null) {
            return Map.of();
        }
        Map<String, String> out = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (CompiledField field : compiledConcept.getFields()) {
            String dslType = SqlTypeSupport.storedDslType(field, compiledModel.getConcepts());
            String column = resolveColumn(table, field.getName(), tableColumns);
            if (column != null && dslType != null && !dslType.isBlank()) {
                out.put(column, dslType);
            }
        }
        return out;
    }

    // Flow-compiled createConcept/updateConcept steps dispatch straight to save() (see the
    // constructor note above), bypassing ConceptGatewaySemanticPolicy.applyDefaultsAndDerivedValues
    // -- the pass generic CRUD create goes through. Without this, a flow create that omits a field
    // with a declared default persisted it as null/missing instead of the default (ARCH-8b).
    // ENG-6: with a semantic policy wired (the live runtime), a flow create runs the SAME pass as
    // generic CRUD create -- literal and defaultExpression defaults (incl. nextNumber sequences),
    // derived values, lifecycle initialState. Without one (unit tests, bare hosts) the legacy
    // literal-defaultValue-only loop below stays. Called on CREATE only.
    private void applyCreateDefaults(Object concept, Map<String, Object> runtimeRecord, Object flowActor) {
        ConceptGatewaySemanticPolicy policy = semanticPolicy;
        if (policy == null) {
            applyFieldDefaults(concept, runtimeRecord);
            return;
        }
        Object idValue = runtimeRecord.get("id");
        Object tenant = runtimeRecord.get("tenantId");
        if (tenant == null) {
            tenant = runtimeRecord.get("tenant_id");
        }
        String tenantId = tenant == null || String.valueOf(tenant).isBlank() ? "default" : String.valueOf(tenant);
        ConceptGatewayRequestContext context = new ConceptGatewayRequestContext(
                ConceptGatewayOperation.SAVE,
                String.valueOf(concept),
                idValue == null ? null : String.valueOf(idValue),
                tenantId,
                runtimeRecord,
                // REG-337: a $user default resolves to the flow's acting user; null = anonymous.
                flowActor == null || String.valueOf(flowActor).isBlank()
                        ? null : ExecutionContext.of(tenantId, String.valueOf(flowActor)),
                Optional.empty());
        ConceptSemanticDecision defaults = policy.applyDefaultsAndDerivedValues(context);
        if (!defaults.allowed()) {
            throw new IllegalArgumentException(defaults.code() + ": " + defaults.message());
        }
        ConceptSemanticDecision lifecycle = policy.validateLifecycleTransition(context.withData(defaults.data()));
        if (!lifecycle.allowed()) {
            throw new IllegalArgumentException(lifecycle.code() + ": " + lifecycle.message());
        }
        runtimeRecord.clear();
        runtimeRecord.putAll(lifecycle.data());
    }

    // A flow's createConcept/updateConcept never goes through ConceptGateway.save, so the declared value
    // rules (pattern, lengths, range, precision, check digits, type format) run here, on the fields this
    // write carries, for a create and an update alike. The normalized values are what gets stored.
    private void applyFieldRules(Object concept, Map<String, Object> runtimeRecord) {
        ConceptGatewaySemanticPolicy policy = semanticPolicy;
        if (policy == null) {
            return;
        }
        Object idValue = runtimeRecord.get("id");
        ConceptSemanticDecision rules = policy.validateFieldRules(new ConceptGatewayRequestContext(
                ConceptGatewayOperation.SAVE,
                String.valueOf(concept),
                idValue == null ? null : String.valueOf(idValue),
                recordTenant(runtimeRecord),
                runtimeRecord,
                null,
                Optional.empty()));
        if (!rules.allowed()) {
            throw new IllegalArgumentException(rules.code() + ": " + rules.message());
        }
        runtimeRecord.putAll(rules.data());
    }

    // Legacy literal-defaultValue-only pass (no semantic policy wired).
    private void applyFieldDefaults(Object concept, Map<String, Object> runtimeRecord) {
        CompiledConcept compiledConcept = findCompiledConcept(concept);
        if (compiledConcept == null) {
            return;
        }
        for (CompiledField field : compiledConcept.getFields()) {
            if (field.getSchema() == null || field.getSchema().getDefaultValue() == null) {
                continue;
            }
            Object existing = runtimeRecord.get(field.getName());
            if (existing == null || (existing instanceof String text && text.isBlank())) {
                runtimeRecord.put(field.getName(), field.getSchema().getDefaultValue());
            }
        }
    }

    private CompiledConcept findCompiledConcept(Object concept) {
        if (concept == null || compiledModel == null) {
            return null;
        }
        String name = String.valueOf(concept);
        for (CompiledConcept candidate : compiledModel.getConcepts()) {
            if (candidate.getName().equalsIgnoreCase(name)) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean isIntegrityConstraintViolation(SQLException exception) {
        for (SQLException current = exception; current != null; current = current.getNextException()) {
            String sqlState = current.getSQLState();
            if (sqlState != null && sqlState.startsWith("23")) {
                return true;
            }
        }
        String message = exception.getMessage() == null
                ? ""
                : exception.getMessage().toLowerCase(java.util.Locale.ROOT);
        return message.contains("referential integrity")
                || message.contains("foreign key")
                || message.contains("unique index or primary key")
                || message.contains("unique constraint")
                || message.contains("constraint violation");
    }

    @Override
    public Object findById(Object concept, Object id) {
        if (id == null) {
            return null;
        }
        String table = tableName(concept);

        try (Connection c = dataSource.getConnection()) {
            TableColumns tableColumns = resolveTableColumns(c, table);
            String idColumn = resolveIdColumn(table, tableColumns);
            String sql = "select " + selectListSql(concept, table, tableColumns, idColumn) + " from " + quoted(table)
                    + " where " + quoted(idColumn) + " = ?";

            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setObject(1, bindable(ps, coerceValueForColumn(idColumn, id)));
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    return rowToMap(rs);
                }
            }

        } catch (SQLException e) {
            throw new IllegalStateException(logged(table, e, "Persistence findById failed for " + concept), e);
        }
    }

    @Override
    public Object query(Object concept, Object criteria) {
        String table = tableName(concept);
        Map<String, Object> crit = criteriaMap(criteria);

        try (Connection connection = dataSource.getConnection()) {
            TableColumns tableColumns = resolveTableColumns(connection, table);
            Map<String, Object> sqlCriteria = normalizeCriteria(table, crit, tableColumns);
            Map<String, String> dslTypeByColumn = dslTypeByColumn(concept, table, tableColumns);

            StringBuilder sql = new StringBuilder("select ").append(selectListSql(concept, table, tableColumns))
                    .append(" from ").append(quoted(table));
            List<Object> params = new ArrayList<>();

            if (!sqlCriteria.isEmpty()) {
                sql.append(" where ");
                boolean first = true;
                for (Map.Entry<String, Object> entry : sqlCriteria.entrySet()) {
                    if (!first) {
                        sql.append(" and ");
                    }
                    first = false;
                    String column = entry.getKey();
                    sql.append(quoted(column)).append(" = ?");
                    params.add(coerceValueForColumn(column, entry.getValue(), dslTypeByColumn.get(column)));
                }
            }

            try (PreparedStatement ps = connection.prepareStatement(sql.toString())) {
                for (int i = 0; i < params.size(); i++) {
                    ps.setObject(i + 1, bindable(ps, params.get(i)));
                }

                List<Map<String, Object>> out = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rowToMap(rs));
                    }
                }
                return List.copyOf(out);
            }

        } catch (SQLException e) {
            throw new IllegalStateException(logged(table, e, "Persistence query failed for " + concept), e);
        }
    }

    @Override
    public Object delete(Object concept, Object id) {
        if (id == null) {
            return false;
        }
        CompiledConcept followed = followedConcept(concept);
        if (followed == null) {
            return deleteRow(concept, id);
        }
        return deleteFollowed(followed, storedTenant(concept, id), id, () -> deleteRow(concept, id));
    }

    /**
     * A delete the store follows. A {@code softDelete} concept's row must stay in the table, so the store itself flags
     * it (never this adapter's DELETE); any other row is deleted here and the store does its upkeep around that.
     */
    private Object deleteFollowed(CompiledConcept followed, String tenant, Object id, Supplier<Object> rawDelete) {
        String name = followed.getName();
        String rowId = String.valueOf(id);
        if (followed.isSoftDelete()) {
            boolean live = conceptStore.findById(tenant, name, rowId).isPresent();
            if (live) {
                conceptStore.deleteById(tenant, name, rowId);
            }
            return live;
        }
        return conceptStore.writeThrough(tenant, name, rowId, rawDelete);
    }

    /** The tenant on the stored row; the default tenant when the table, the row or the column says nothing. */
    private String storedTenant(Object concept, Object id) {
        String table = tableName(concept);
        try (Connection c = dataSource.getConnection()) {
            TableColumns tableColumns = resolveTableColumns(c, table);
            if (!tableColumns.hasColumn(TENANT_COLUMN)) {
                return TenantScope.DEFAULT_TENANT_ID;
            }
            String idColumn = resolveIdColumn(table, tableColumns);
            String sql = named(
                    "SELECT {2} FROM {1} WHERE {0} = ?", idColumn, table, tableColumns.columnName(TENANT_COLUMN));
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setObject(1, bindable(ps, coerceValueForColumn(idColumn, id)));
                try (ResultSet rs = ps.executeQuery()) {
                    String tenant = rs.next() ? rs.getString(1) : null;
                    return tenant == null || tenant.isBlank() ? TenantScope.DEFAULT_TENANT_ID : tenant;
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException(logged(table, e, "Persistence delete failed for " + concept), e);
        }
    }

    private Object deleteRow(Object concept, Object id) {
        String table = tableName(concept);

        try (Connection c = dataSource.getConnection()) {
            TableColumns tableColumns = resolveTableColumns(c, table);
            String idColumn = resolveIdColumn(table, tableColumns);
            String sql = "delete from " + quoted(table) + " where " + quoted(idColumn) + " = ?";

            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setObject(1, bindable(ps, coerceValueForColumn(idColumn, id)));
                return ps.executeUpdate() > 0;
            }

        } catch (SQLException e) {
            throw new IllegalStateException(logged(table, e, "Persistence delete failed for " + concept), e);
        }
    }

    @Override
    public Object exists(Object concept, Object field, Object value) {
        String table = tableName(concept);
        String fieldName = Objects.toString(field, "").trim();
        if (fieldName.isBlank()) {
            return false;
        }

        try (Connection connection = dataSource.getConnection()) {
            TableColumns tableColumns = resolveTableColumns(connection, table);
            String column = resolveCriteriaColumn(table, fieldName, tableColumns);
            // Existence probe: any matching row answers it, so no ORDER BY and no offset.
            String sql = dialect.rowLimited(
                    "select 1 from " + quoted(table) + " where " + quoted(column) + " = ? ", 1).stripTrailing();

            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setObject(1, bindable(ps, coerceValueForColumn(
                        column, value, dslTypeByColumn(concept, table, tableColumns).get(column))));
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }

        } catch (SQLException e) {
            throw new IllegalStateException(logged(table, e, "Persistence exists failed for " + concept), e);
        }
    }

    @Override
    public Object unique(Object concept, Object field, Object value) {
        return !(Boolean) exists(concept, field, value);
    }


    // ---------------------------------------------------------------------------------------------
    // REG-46: the tenant-scoped port. The tenant is prepended by RegistryCapabilityDispatcher from the
    // flow's authenticated state -- it is never one of the model author's declared step arguments.
    //
    // Scoping is applied only when the table actually HAS a tenant_id column, decided from the live
    // catalog the adapter already reads. Internal or shared tables without one keep working exactly as
    // before, and no statement gains a predicate the database would reject.
    // ---------------------------------------------------------------------------------------------

    private static final String TENANT_COLUMN = "tenant_id";

    /**
     * REG-50(a): a genuine metadata-query failure must never be treated the same as "this table
     * legitimately has no tenant_id column" -- the latter falls back to the unscoped overload by
     * design (internal/shared tables), the former must fail closed instead. Owner's decision: a
     * tri-state (not blanket fail-closed for every metadata failure everywhere), matching REG-43's
     * precedent that blanket fail-closed bricks apps/tables that were never meant to be scoped.
     */
    private static void enforceMetadataAvailableForTenantScoping(TableColumns tableColumns, String table, String operation) {
        if (tableColumns.queryFailed()) {
            throw new IllegalStateException(
                    "Cannot verify tenant scoping for table " + table + " (" + operation + "): "
                            + "table-metadata query failed, so whether this table has a tenant_id "
                            + "column is unknown -- refusing rather than silently falling back to "
                            + "an unscoped operation.");
        }
    }

    @Override
    public Object save(TenantScope scope, Object entity) {
        return save(stampTenant(entity, scope.tenantId()));
    }

    @Override
    public Object findById(TenantScope scope, Object concept, Object id) {
        if (id == null) {
            return null;
        }
        String table = tableName(concept);
        try (Connection c = dataSource.getConnection()) {
            TableColumns tableColumns = resolveTableColumns(c, table);
            enforceMetadataAvailableForTenantScoping(tableColumns, table, "findById");
            if (!tableColumns.hasColumn(TENANT_COLUMN)) {
                return findById(concept, id);
            }
            String idColumn = resolveIdColumn(table, tableColumns);
            String tenantColumn = tableColumns.columnName(TENANT_COLUMN);
            // The tenant column is filtered on, not selected: a flow's row keeps the shape the unscoped read gives.
            String sql = "select " + selectListSql(concept, table, tableColumns, idColumn)
                    + " from " + quoted(table) + " where " + quoted(idColumn) + " = ? and " + quoted(tenantColumn) + " = ?";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setObject(1, bindable(ps, coerceValueForColumn(idColumn, id)));
                ps.setString(2, scope.tenantId());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rowToMap(rs) : null;
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException(
                    logged(table, e, "Persistence findById failed for " + concept), e);
        }
    }

    @Override
    public Object query(TenantScope scope, Object concept, Object criteria) {
        // query() already builds an equality predicate per criterion, so scoping is just one more
        // criterion -- which also means it goes through the same column-resolution and binding path
        // rather than a second, hand-written one that could drift from it.
        return query(concept, withTenantCriterion(concept, criteria, scope.tenantId()));
    }

    @Override
    public Object delete(TenantScope scope, Object concept, Object id) {
        if (id == null) {
            return false;
        }
        CompiledConcept followed = followedConcept(concept);
        if (followed == null) {
            return deleteScopedRow(scope, concept, id);
        }
        return deleteFollowed(followed, scope.tenantId(), id, () -> deleteScopedRow(scope, concept, id));
    }

    private Object deleteScopedRow(TenantScope scope, Object concept, Object id) {
        String table = tableName(concept);
        try (Connection c = dataSource.getConnection()) {
            TableColumns tableColumns = resolveTableColumns(c, table);
            enforceMetadataAvailableForTenantScoping(tableColumns, table, "delete");
            if (!tableColumns.hasColumn(TENANT_COLUMN)) {
                return deleteRow(concept, id);
            }
            String idColumn = resolveIdColumn(table, tableColumns);
            String sql = "delete from " + quoted(table) + " where " + quoted(idColumn) + " = ? and "
                    + quoted(tableColumns.columnName(TENANT_COLUMN)) + " = ?";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setObject(1, bindable(ps, coerceValueForColumn(idColumn, id)));
                ps.setString(2, scope.tenantId());
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(
                    logged(table, e, "Persistence delete failed for " + concept), e);
        }
    }

    @Override
    public Object exists(TenantScope scope, Object concept, Object field, Object value) {
        String table = tableName(concept);
        String fieldName = Objects.toString(field, "").trim();
        if (fieldName.isBlank()) {
            return false;
        }
        try (Connection connection = dataSource.getConnection()) {
            TableColumns tableColumns = resolveTableColumns(connection, table);
            enforceMetadataAvailableForTenantScoping(tableColumns, table, "exists");
            if (!tableColumns.hasColumn(TENANT_COLUMN)) {
                return exists(concept, field, value);
            }
            String column = resolveCriteriaColumn(table, fieldName, tableColumns);
            String sql = dialect.rowLimited("select 1 from " + quoted(table) + " where " + quoted(column) + " = ? and "
                    + quoted(tableColumns.columnName(TENANT_COLUMN)) + " = ? ", 1).stripTrailing();
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setObject(1, bindable(ps, coerceValueForColumn(
                        column, value, dslTypeByColumn(concept, table, tableColumns).get(column))));
                ps.setString(2, scope.tenantId());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException(
                    logged(table, e, "Persistence exists failed for " + concept), e);
        }
    }

    @Override
    public Object unique(TenantScope scope, Object concept, Object field, Object value) {
        // Deliberately tenant-scoped: "is this value free?" must be asked of the caller's OWN rows.
        // Asking globally would both leak the existence of another tenant's row and refuse a value
        // this tenant is entitled to use.
        return !(Boolean) exists(scope, concept, field, value);
    }

    /** Forces the tenant onto a save payload so a caller cannot write into another tenant. */
    private static Object stampTenant(Object entity, String tenantId) {
        if (!(entity instanceof Map<?, ?> source) || tenantId == null || tenantId.isBlank()) {
            return entity;
        }
        Map<String, Object> stamped = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            stamped.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        stamped.put("tenantId", tenantId);
        stamped.put(TENANT_COLUMN, tenantId);
        return stamped;
    }

    /** Adds the tenant as one more equality criterion, when the table carries the column. */
    private Object withTenantCriterion(Object concept, Object criteria, String tenantId) {
        String table = tableName(concept);
        Map<String, Object> scoped = new LinkedHashMap<>(criteriaMap(criteria));
        try (Connection connection = dataSource.getConnection()) {
            TableColumns tableColumns = resolveTableColumns(connection, table);
            enforceMetadataAvailableForTenantScoping(tableColumns, table, "query");
            if (!tableColumns.hasColumn(TENANT_COLUMN)) {
                return criteria;
            }
            // Several spellings name the tenant column and the last one wins: drop every one the caller sent.
            String tenantColumn = tableColumns.columnName(TENANT_COLUMN);
            scoped.keySet().removeIf(name -> tenantColumn.equals(resolveColumn(table, name, tableColumns)));
        } catch (SQLException e) {
            throw new IllegalStateException(
                    logged(table, e, "Persistence query failed for " + concept), e);
        }
        scoped.put(TENANT_COLUMN, tenantId);
        return scoped;
    }

    private TableColumns resolveTableColumns(Connection connection, String table) {
        return tableColumnsCache.computeIfAbsent(table.toLowerCase(Locale.ROOT), ignored -> loadTableColumns(connection, table));
    }

    private static TableColumns loadTableColumns(Connection connection, String table) {
        DatabaseMetaData metaData;
        try {
            metaData = connection.getMetaData();
        } catch (SQLException exception) {
            // REG-50(a): the metadata query itself could not even start -- a genuine failure, not
            // "this table has no columns". Must never be treated the same as the latter for a
            // tenant-scoped table's fallback check.
            return TableColumns.queryFailedResult();
        }
        if (metaData == null) {
            return TableColumns.queryFailedResult();
        }

        try {
            TableColumns columns = readColumns(metaData, null, table);
            if (!columns.isEmpty()) {
                return columns;
            }

            columns = readColumns(metaData, null, table.toLowerCase(Locale.ROOT));
            if (!columns.isEmpty()) {
                return columns;
            }

            columns = readColumns(metaData, null, table.toUpperCase(Locale.ROOT));
            if (!columns.isEmpty()) {
                return columns;
            }
        } catch (SQLException exception) {
            // REG-50(a): the catalog query threw mid-read -- also a genuine failure, distinct from
            // all three case variants legitimately returning zero columns (a real "no such table").
            return TableColumns.queryFailedResult();
        }

        // All three case variants queried successfully and genuinely found zero columns -- a real
        // "no such table", not a failure. Legitimate for a table that was never tenant-scoped.
        return TableColumns.unavailable();
    }

    private static TableColumns readColumns(DatabaseMetaData metaData, String schemaPattern, String tableName) throws SQLException {
        TableColumns columns = new TableColumns(true);
        try (ResultSet rs = metaData.getColumns(null, schemaPattern, tableName, null)) {
            while (rs.next()) {
                String columnName = rs.getString("COLUMN_NAME");
                if (columnName != null && !columnName.isBlank()) {
                    columns.add(columnName);
                }
            }
        }
        return columns;
    }

    private static Map<String, Object> normalizeRecordForSave(String table, Map<String, Object> runtimeRecord, TableColumns tableColumns) {
        if (!tableColumns.isAvailable()) {
            return dbColumnRecord(runtimeRecord);
        }

        LinkedHashMap<String, Object> sqlRecord = new LinkedHashMap<>();
        List<String> unknownFields = new ArrayList<>();

        for (Map.Entry<String, Object> entry : runtimeRecord.entrySet()) {
            String runtimeField = entry.getKey();
            String column = resolveColumn(table, runtimeField, tableColumns);
            if (column == null) {
                unknownFields.add(runtimeField);
                continue;
            }
            sqlRecord.put(column, entry.getValue());
        }

        if (!unknownFields.isEmpty()) {
            throw unknownFieldException(table, unknownFields, tableColumns);
        }

        String idColumn = resolveIdColumn(table, tableColumns);
        if (!sqlRecord.containsKey(idColumn)) {
            throw new IllegalArgumentException(
                    "Persistence save requires id field/column '" + idColumn + "' for table " + table);
        }

        return sqlRecord;
    }

    private static String resolveIdColumn(String table, TableColumns tableColumns) {
        if (tableColumns == null || !tableColumns.isAvailable()) {
            return "id";
        }
        String idColumn = resolveColumn(table, "id", tableColumns);
        if (idColumn == null || idColumn.isBlank()) {
            throw new IllegalArgumentException(
                    "Persistence table " + table + " has no resolvable id column. Allowed database columns: "
                            + tableColumns.columnNames());
        }
        return idColumn;
    }

    private static Map<String, Object> normalizeCriteria(String table, Map<String, Object> runtimeCriteria, TableColumns tableColumns) {
        if (!tableColumns.isAvailable()) {
            // REG-50(b): metadata is unavailable, so there is no catalog to cross-check a derived
            // column name against -- route through the SAME whitelist "Runtime/generated SQL"
            // identifiers already use elsewhere in the platform (SqlIdentifierSupport, per
            // docs/REG16_POSTGRES_ADAPTER_SQL_ADVERSARIAL_REVIEW.md's "two independent whitelists"),
            // not a third, bespoke one. safeSqlIdentifier coerces to [a-z0-9_]+ and enforces
            // Postgres's 63-char identifier limit; a hostile field name can never reach SQL text.
            LinkedHashMap<String, Object> dbCriteria = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : runtimeCriteria.entrySet()) {
                dbCriteria.put(SqlIdentifierSupport.safeSqlIdentifier(entry.getKey()), entry.getValue());
            }
            return dbCriteria;
        }

        LinkedHashMap<String, Object> sqlCriteria = new LinkedHashMap<>();
        List<String> unknownFields = new ArrayList<>();

        for (Map.Entry<String, Object> entry : runtimeCriteria.entrySet()) {
            String column = resolveColumn(table, entry.getKey(), tableColumns);
            if (column == null) {
                unknownFields.add(entry.getKey());
                continue;
            }
            sqlCriteria.put(column, entry.getValue());
        }

        if (!unknownFields.isEmpty()) {
            throw unknownFieldException(table, unknownFields, tableColumns);
        }

        return sqlCriteria;
    }

    private static String resolveCriteriaColumn(String table, String runtimeField, TableColumns tableColumns) {
        if (!tableColumns.isAvailable()) {
            // REG-50(b): see normalizeCriteria's identical comment above.
            return SqlIdentifierSupport.safeSqlIdentifier(runtimeField);
        }

        String column = resolveColumn(table, runtimeField, tableColumns);
        if (column == null) {
            throw unknownFieldException(table, List.of(runtimeField), tableColumns);
        }
        return column;
    }

    /**
     * A3 (REAL_LIFT_PLAN_2026-09-03, B5 "real lift"): the explicit column list to {@code SELECT} for
     * {@code concept} -- never {@code *}. Built from THIS BUILD's compiled model ({@link
     * CompiledConcept#getFields()}) plus {@code alwaysInclude} (the id column, and the tenant column
     * for a tenant-scoped read), each resolved through {@link #resolveColumn} -- which already only
     * resolves a field to a column that ALSO actually exists live, so a column this build expects but
     * a genuinely different live schema is missing is silently excluded here rather than causing a
     * raw SQL error (the existing schema-state machinery, not this method, decides whether that gap
     * is tolerable or must refuse the boot). Falls back to {@code *} when there is no compiled model
     * wired in (a generic/non-generated deployment, e.g. a caller using the no-{@link CompiledModel}
     * constructor) or the concept is unknown to it, preserving today's behavior exactly for those
     * cases.
     *
     * <p>A NEWER database can carry columns this build's compiled model has never heard of (B5's
     * schema-ahead case) -- they are never candidates here, since the candidate list comes from the
     * COMPILED MODEL, not from live introspection; only the resolution step (does the live table have
     * it) looks at the database, mirroring exactly what {@link #save} already does for writes (class
     * javadoc: "accepted only when they can be resolved to actual database columns").
     */
    private String selectListSql(Object concept, String table, TableColumns tableColumns, String... alwaysInclude) {
        CompiledConcept compiledConcept = findCompiledConcept(concept);
        if (compiledConcept == null) {
            return "*";
        }
        LinkedHashSet<String> columns = new LinkedHashSet<>();
        for (String extra : alwaysInclude) {
            if (extra != null) {
                columns.add(extra);
            }
        }
        for (CompiledField field : compiledConcept.getFields()) {
            String column = resolveColumn(table, field.getName(), tableColumns);
            if (column != null) {
                columns.add(column);
            }
        }
        if (columns.isEmpty()) {
            return "*";
        }
        return columns.stream().map(this::quoted)
                .collect(java.util.stream.Collectors.joining(", "));
    }

    private static String resolveColumn(String table, String runtimeField, TableColumns tableColumns) {
        if (runtimeField == null || runtimeField.isBlank()) {
            return null;
        }

        if (tableColumns.hasColumn(runtimeField)) {
            return tableColumns.columnName(runtimeField);
        }

        String dbColumn = toDbColumn(runtimeField);
        if (tableColumns.hasColumn(dbColumn)) {
            return tableColumns.columnName(dbColumn);
        }

        if ("id".equalsIgnoreCase(runtimeField)) {
            String inferredIdColumn = toDbColumn(inferredRuntimeIdField(null, table));
            if (tableColumns.hasColumn(inferredIdColumn)) {
                return tableColumns.columnName(inferredIdColumn);
            }
        }

        String runtimeAlias = toRuntimeField(runtimeField);
        if (tableColumns.hasRuntimeField(runtimeAlias)) {
            return tableColumns.columnNameForRuntimeField(runtimeAlias);
        }

        String dbAliasRuntimeField = toRuntimeField(dbColumn);
        if (tableColumns.hasRuntimeField(dbAliasRuntimeField)) {
            return tableColumns.columnNameForRuntimeField(dbAliasRuntimeField);
        }

        return null;
    }

    private static IllegalArgumentException unknownFieldException(String table, List<String> unknownFields, TableColumns tableColumns) {
        return new IllegalArgumentException(
                "Unknown persistence field(s) for table " + table + ": " + unknownFields
                        + ". Allowed runtime fields: " + tableColumns.allowedRuntimeFields()
                        + ". Allowed database columns: " + tableColumns.columnNames()
        );
    }

    private static Map<String, Object> dbColumnRecord(Map<String, Object> runtimeRecord) {
        // REG-50(b): same unavailable-metadata fallback as normalizeCriteria/resolveCriteriaColumn --
        // same whitelist, same reasoning.
        LinkedHashMap<String, Object> dbRecord = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : runtimeRecord.entrySet()) {
            dbRecord.put(SqlIdentifierSupport.safeSqlIdentifier(entry.getKey()), entry.getValue());
        }
        return dbRecord;
    }

    /** One plain name as this engine writes it: quoted when the engine reserves the word. */
    private String quoted(String name) {
        return dialect.identifier(SqlIdentifierSupport.requirePlainIdentifier(name));
    }

    /**
     * {@code SqlIdentifierSupport.sqlWithIdentifiers} with each name also quoted when this engine reserves it: a table
     * named {@code rows} or a column named {@code order} is otherwise a syntax error.
     */
    private String named(String template, String... names) {
        String sql = template;
        for (int i = 0; i < names.length; i++) {
            if (names[i] != null) {
                sql = sql.replace("{" + i + "}", quoted(names[i]));
            }
        }
        return sql;
    }

    /**
     * The concept's physical table: the compiled model's own name when it knows the concept (a
     * pack-composed concept lives in a pack-versioned table such as {@code leave_v1_leave_requests}
     * that no derivation from the bare name can reach), else the derivation below.
     */
    private String tableName(Object concept) {
        CompiledConcept compiled = findCompiledConcept(concept);
        if (compiled != null) {
            String resolved = SqlIdentifierSupport.tableName(compiled);
            if (!resolved.isBlank()) {
                return resolved;
            }
        }
        return derivedTableName(concept);
    }

    private static String derivedTableName(Object concept) {
        String raw = Objects.toString(concept, "default").trim();
        if (raw.isBlank()) {
            raw = "default";
        }
        // Concept names are PascalCase/camelCase (e.g. "CareLogEntry"); the generated schema's
        // table names are snake_case-pluralized (e.g. "care_log_entrys") via SqlIdentifierSupport.
        // A plain toLowerCase() here would compute "carelogentrys" and never find the real table --
        // this conversion must keep matching that naming, since callers (e.g. Flow createConcept
        // steps) pass bare concept names rather than already-resolved table names.
        String snake = toSnakeCase(raw);
        if (snake.isBlank()) {
            snake = "default";
        }
        return snake.endsWith("s") ? snake : snake + "s";
    }

    private static String toSnakeCase(String value) {
        StringBuilder out = new StringBuilder(value.length() + 8);
        char previous = '\0';
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (Character.isUpperCase(current) && index > 0
                    && (Character.isLowerCase(previous) || Character.isDigit(previous))) {
                out.append('_');
            }
            if (Character.isLetterOrDigit(current)) {
                out.append(Character.toLowerCase(current));
            } else {
                out.append('_');
            }
            previous = current;
        }
        return out.toString().replaceAll("_+", "_").replaceAll("^_+|_+$", "");
    }

    private static String inferredRuntimeIdField(Object concept, String table) {
        String raw = concept == null ? "" : Objects.toString(concept, "").trim();
        String base;
        if (!raw.isBlank()) {
            base = raw.substring(0, 1).toLowerCase(Locale.ROOT) + raw.substring(1);
        } else {
            String normalizedTable = table == null ? "" : table.trim().toLowerCase(Locale.ROOT);
            if (normalizedTable.endsWith("ies") && normalizedTable.length() > 3) {
                base = normalizedTable.substring(0, normalizedTable.length() - 3) + "y";
            } else if (normalizedTable.endsWith("s") && normalizedTable.length() > 1) {
                base = normalizedTable.substring(0, normalizedTable.length() - 1);
            } else {
                base = normalizedTable;
            }
            base = toRuntimeField(base);
        }
        if (base.isBlank() || "default".equalsIgnoreCase(base)) {
            return "id";
        }
        return base + "Id";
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

    private static void ensureColumnFirst(List<String> columns, String firstColumn) {
        columns.remove(firstColumn);
        columns.add(0, firstColumn);
    }

    private static String toDbColumn(String name) {
        if (name == null || name.isBlank() || "id".equals(name)) {
            return name;
        }
        StringBuilder sb = new StringBuilder();
        char[] chars = name.toCharArray();
        for (int i = 0; i < chars.length; i++) {
            char ch = chars[i];
            if (Character.isUpperCase(ch)) {
                if (i > 0) {
                    sb.append('_');
                }
                sb.append(Character.toLowerCase(ch));
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static String toRuntimeField(String columnLabel) {
        if (columnLabel == null || columnLabel.isBlank() || !columnLabel.contains("_")) {
            return columnLabel;
        }
        StringBuilder sb = new StringBuilder();
        boolean upperNext = false;
        for (char ch : columnLabel.toCharArray()) {
            if (ch == '_') {
                upperNext = true;
                continue;
            }
            if (upperNext) {
                sb.append(Character.toUpperCase(ch));
                upperNext = false;
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    /**
     * PRE-EXTRACTION this method WAS the dialect layer: an inline probe of the connection's product
     * name choosing between two hand-written statements. It stays connection-driven rather than
     * moving to {@link SqlDialects#active()} because this adapter is also used to write into a
     * SECOND, differently-engined database during cross-engine promotion, where the app's configured
     * engine is the wrong answer.
     *
     * <p><b>The probe was still a TWO-WAY choice, and that was the bug (STOR-10).</b> It read
     * {@code isH2Connection(c) ? H2 : Postgres}, so a MySQL connection got the Postgres dialect and
     * this method returned {@code ON CONFLICT (id) DO UPDATE SET ... EXCLUDED}, which MySQL rejects.
     * Measured against a real MySQL 8.4: the app booted, realized its schema, and every write
     * returned 500. Nothing in the dialect seam could see it -- the statement came from
     * PostgresDialect, correctly, in answer to a question asked wrong. It now asks
     * {@link SqlDialects#forConnection}, which knows all four engines and REFUSES an unrecognised
     * one instead of defaulting.
     */
    private static UpsertPlan buildUpsertPlan(Connection connection, String table, List<String> columns, String idColumn) {
        SqlDialect connectionDialect = SqlDialects.forConnection(connection);
        return connectionDialect.upsert().planFor(table, List.of(idColumn), columns);
    }

    /**
     * A save over a row that is there: a plain {@code UPDATE} of the columns it carries, never the upsert. Postgres
     * checks NOT NULL on the row an {@code INSERT ... ON CONFLICT} would add before it looks for the conflict, so a
     * step sending one field was refused for the required fields it did not send. {@code row_version} moves as every
     * ConceptStore write moves it: a save holding the version read before this write is then refused instead of undoing
     * it. The tenant and the deletion mark are in the condition, so a row that changed since the ownership check is not
     * written. Null when there is nothing to change.
     */
    private static UpsertPlan buildUpdatePlan(Connection connection, String table, List<String> columns, String idColumn,
                                              TableColumns tableColumns, boolean versionMoves, String tenantColumn,
                                              String deletionMark) {
        SqlDialect connectionDialect = SqlDialects.forConnection(connection);
        String rowVersion = tableColumns.hasColumn(ROW_VERSION_COLUMN) ? tableColumns.columnName(ROW_VERSION_COLUMN) : null;
        String version = versionMoves ? tableColumns.columnName(VERSION_FIELD) : null;
        List<String> bound = new ArrayList<>();
        List<String> terms = new ArrayList<>();
        for (String column : columns) {
            if (!column.equals(idColumn) && !column.equals(rowVersion) && !column.equals(version)) {
                terms.add(connectionDialect.identifier(column) + " = ?");
                bound.add(column);
            }
        }
        for (String counter : new String[] {version, rowVersion}) {
            if (counter != null) {
                String name = connectionDialect.identifier(counter);
                terms.add(name + " = COALESCE(" + name + ", 0) + 1");
            }
        }
        if (terms.isEmpty()) {
            return null;
        }
        String where = connectionDialect.identifier(idColumn) + " = ?";
        bound.add(idColumn);
        if (tenantColumn != null) {
            String tenant = connectionDialect.identifier(tenantColumn);
            where += " AND (" + tenant + " = ? OR " + tenant + " IS NULL)";
            bound.add(tenantColumn);
        }
        if (deletionMark != null) {
            where += " AND " + connectionDialect.identifier(deletionMark) + " IS NULL";
        }
        return UpsertPlan.single("UPDATE " + connectionDialect.identifier(table) + " SET " + String.join(", ", terms)
                + " WHERE " + where, bound);
    }

    /** A plain insert, for a save that may only add a row: an existing one is then a unique violation on every engine. */
    private static UpsertPlan buildInsertPlan(Connection connection, String table, List<String> columns) {
        SqlDialect connectionDialect = SqlDialects.forConnection(connection);
        return UpsertPlan.single("INSERT INTO " + connectionDialect.identifier(table)
                + " (" + String.join(", ", connectionDialect.identifiers(columns)) + ") VALUES ("
                + String.join(", ", Collections.nCopies(columns.size(), "?")) + ")", columns);
    }

    private static boolean isH2Connection(Connection connection) {
        try {
            DatabaseMetaData metaData = connection.getMetaData();
            if (metaData == null) {
                return false;
            }

            String productName = metaData.getDatabaseProductName();
            return productName != null && productName.toLowerCase(Locale.ROOT).contains("h2");
        } catch (SQLException ignored) {
            return false;
        }
    }

    private static Object coerceValueForColumn(String column, Object value, String knownDslType) {
        // The model's type first (exact, works for any column-naming language) -- falls back to
        // the heuristic-based overload's English-naming guesses only when the caller has no
        // CompiledModel field-type info for this column (e.g. the id-lookup/delete call sites).
        if (value == null || knownDslType == null
                || value instanceof Map<?, ?> || value instanceof List<?> || isJacksonJsonNode(value.getClass())) {
            return coerceValueForColumn(column, value);
        }
        if (SqlTypeSupport.holdsUuid(knownDslType)) {
            return coerceUuid(value);
        }
        return switch (knownDslType.trim().toLowerCase(Locale.ROOT)) {
            case "date" -> coerceDate(value);
            case "datetime" -> coerceTimestamp(value);
            default -> value;
        };
    }

    /**
     * The last step before {@code setObject}: let the connection's dialect shape the value.
     *
     * <p>Every bind in this class goes through here. Before STOR-10 they went straight to
     * {@code setObject}, which is correct on the two engines this adapter was written against and
     * silently wrong on the other two -- MySQL Java-SERIALIZED the {@code java.util.UUID} that
     * {@code coerceUuid} produces, and reported it as an {@code Incorrect string value} on the
     * {@code id} column -- the offending bytes being the Java serialization stream header
     * ({@code 0xACED0005}) rather than text at all.
     *
     * <p>Resolving the dialect from the statement's own connection (rather than
     * {@code SqlDialects.active()}) keeps cross-engine promotion correct, which is the same reason
     * {@code buildUpsertSql} is connection-driven.
     */
    private static Object bindable(PreparedStatement statement, Object value) throws SQLException {
        return SqlDialects.forConnection(statement.getConnection()).bindableValue(value);
    }

    private static Object coerceValueForColumn(String column, Object value) {
        // Object/array fields arrive here as a parsed Map/List (from the Flow's runtime
        // payload). Passing that raw Java structure straight to setObject() makes the JDBC
        // driver serialize it as a JAVA_OBJECT blob instead of writing it into the column's
        // actual JSON type, which the generated (non-Flow) CRUD repository path avoids by
        // always writing JSON text. Mirror that here so Flow-driven persistence of nested
        // object/array fields round-trips the same way.
        // REG-304: JSON goes to the driver as UTF-8 BYTES, as JdbcBusinessConceptStore#coerceValue does:
        // H2 stores a bound String in a JSON column as a JSON string VALUE (quoted), not the object it
        // spells, and the dialect's bindableValue turns bytes into whatever its engine wants (Postgres:
        // typed text).
        if (value instanceof Map<?, ?> || value instanceof List<?>) {
            return toJsonText(value).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }
        // A flow payload can also carry a Jackson JsonNode (e.g. a NullNode for an unset file field).
        // Raw, the driver Java-serializes it ("JAVA_OBJECT to JSON" on H2). Its toString() IS its JSON
        // text; a JSON null is no value at all. Matched by name: this adapter has no Jackson dependency.
        if (value != null && isJacksonJsonNode(value.getClass())) {
            String json = value.toString();
            return "null".equals(json) ? null : json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }
        if (isUuidColumn(column)) {
            return coerceUuid(value);
        }
        if (isDateColumn(column)) {
            return coerceDate(value);
        }
        if (isTimestampColumn(column)) {
            return coerceTimestamp(value);
        }
        return value;
    }

    private static boolean isJacksonJsonNode(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if ("com.fasterxml.jackson.databind.JsonNode".equals(c.getName())) {
                return true;
            }
        }
        return false;
    }

    private static String toJsonText(Object value) {
        StringBuilder sb = new StringBuilder();
        appendJson(sb, value);
        return sb.toString();
    }

    private static void appendJson(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Map<?, ?> map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                appendJsonString(sb, String.valueOf(entry.getKey()));
                sb.append(':');
                appendJson(sb, entry.getValue());
            }
            sb.append('}');
        } else if (value instanceof List<?> list) {
            sb.append('[');
            boolean first = true;
            for (Object item : list) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                appendJson(sb, item);
            }
            sb.append(']');
        } else if (value instanceof CharSequence) {
            appendJsonString(sb, value.toString());
        } else if (value instanceof Boolean || value instanceof Number) {
            sb.append(value);
        } else {
            appendJsonString(sb, value.toString());
        }
    }

    private static void appendJsonString(StringBuilder sb, String text) {
        sb.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }

    private static boolean isUuidColumn(String column) {
        if (column == null || column.isBlank()) {
            return false;
        }
        String normalized = column.toLowerCase(Locale.ROOT);
        return "id".equals(normalized) || normalized.endsWith("_id");
    }

    private static boolean isDateColumn(String column) {
        if (column == null || column.isBlank()) {
            return false;
        }
        String normalized = column.toLowerCase(Locale.ROOT);
        return normalized.endsWith("_date") || normalized.startsWith("date_") || normalized.contains("_date_");
    }

    private static boolean isTimestampColumn(String column) {
        if (column == null || column.isBlank()) {
            return false;
        }
        String normalized = column.toLowerCase(Locale.ROOT);
        return normalized.endsWith("_at")
                || normalized.endsWith("_time")
                || normalized.contains("timestamp");
    }

    private static Object coerceUuid(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof UUID) {
            return value;
        }
        if (value instanceof CharSequence) {
            String text = value.toString().trim();
            if (text.isEmpty()) {
                return null;
            }
            try {
                return UUID.fromString(text);
            } catch (IllegalArgumentException ignore) {
                return value;
            }
        }
        return value;
    }

    private static Object coerceDate(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Date || value instanceof LocalDate) {
            return value;
        }
        if (value instanceof CharSequence) {
            String text = value.toString().trim();
            if (text.isEmpty()) {
                return null;
            }
            try {
                return Date.valueOf(LocalDate.parse(text));
            } catch (DateTimeParseException ignore) {
                return value;
            }
        }
        return value;
    }

    private static Object coerceTimestamp(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Timestamp
                || value instanceof OffsetDateTime
                || value instanceof Instant
                || value instanceof java.util.Date) {
            return value;
        }
        if (value instanceof LocalDateTime localDateTime) {
            return Timestamp.valueOf(localDateTime);
        }
        if (value instanceof CharSequence) {
            String text = value.toString().trim();
            if (text.isEmpty()) {
                return null;
            }
            try {
                return OffsetDateTime.parse(text);
            } catch (DateTimeParseException ignore) {
            }
            try {
                LocalDateTime localDateTime = LocalDateTime.parse(text);
                return Timestamp.valueOf(localDateTime);
            } catch (DateTimeParseException ignore) {
            }
            try {
                Instant instant = Instant.parse(text);
                return Timestamp.from(instant);
            } catch (DateTimeParseException ignore) {
                return value;
            }
        }
        return value;
    }

    /**
     * One row as a runtime record, with every value passed through the connection's dialect.
     *
     * <p>{@code rs.getObject} returns whatever the DRIVER thinks the column is, and that differs per
     * engine for the same declared model type. A {@code datetime} field is an
     * {@code OffsetDateTime} on Postgres and H2 and a zone-less {@code LocalDateTime} on MySQL, so
     * this map used to hand back a value the generated DTO could not bind -- and only on MySQL, only
     * after a write that had already SUCCEEDED (STOR-10). {@link SqlDialect#readValue} is the inverse
     * of {@link SqlDialect#bindableValue}, and both live on the dialect for the same reason: the
     * shape of a value is the engine's business.
     */
    private static Map<String, Object> rowToMap(ResultSet rs) throws SQLException {
        ResultSetMetaData md = rs.getMetaData();
        int cols = md.getColumnCount();
        SqlDialect dialect = SqlDialects.forConnection(rs.getStatement().getConnection());
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 1; i <= cols; i++) {
            String columnLabel = md.getColumnLabel(i);
            out.put(toRuntimeField(columnLabel), dialect.readValue(rs.getObject(i), md.getColumnTypeName(i)));
        }
        return immutableRecord(out);
    }

    private static Map<String, Object> immutableRecord(Map<String, Object> source) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    private static final class TableColumns {
        private final boolean available;
        // REG-50(a): tri-state -- distinguishes "queried the catalog successfully, this table
        // genuinely has zero/no such columns" (available=false, queryFailed=false -- a legitimate
        // state for a table that was never meant to be tenant-scoped) from "the metadata query
        // itself threw/couldn't run" (queryFailed=true -- a transient failure that must never be
        // silently treated the same as the first case for a table that SHOULD be tenant-scoped).
        private final boolean queryFailed;
        private final Map<String, String> columnsByLowerName = new LinkedHashMap<>();
        private final Map<String, String> columnsByRuntimeFieldLowerName = new LinkedHashMap<>();

        private TableColumns(boolean available) {
            this(available, false);
        }

        private TableColumns(boolean available, boolean queryFailed) {
            this.available = available;
            this.queryFailed = queryFailed;
        }

        static TableColumns queryFailedResult() {
            return new TableColumns(false, true);
        }

        boolean queryFailed() {
            return queryFailed;
        }

        static TableColumns unavailable() {
            return new TableColumns(false);
        }

        void add(String columnName) {
            String actual = columnName.trim();
            String lower = actual.toLowerCase(Locale.ROOT);
            columnsByLowerName.put(lower, actual);
            columnsByRuntimeFieldLowerName.put(toRuntimeField(actual).toLowerCase(Locale.ROOT), actual);
        }

        boolean isAvailable() {
            return available;
        }

        boolean isEmpty() {
            return columnsByLowerName.isEmpty();
        }

        boolean hasColumn(String name) {
            return name != null && columnsByLowerName.containsKey(name.toLowerCase(Locale.ROOT));
        }

        String columnName(String name) {
            return columnsByLowerName.get(name.toLowerCase(Locale.ROOT));
        }

        boolean hasRuntimeField(String runtimeField) {
            return runtimeField != null && columnsByRuntimeFieldLowerName.containsKey(runtimeField.toLowerCase(Locale.ROOT));
        }

        String columnNameForRuntimeField(String runtimeField) {
            return columnsByRuntimeFieldLowerName.get(runtimeField.toLowerCase(Locale.ROOT));
        }

        List<String> columnNames() {
            return List.copyOf(columnsByLowerName.values());
        }

        List<String> allowedRuntimeFields() {
            Set<String> runtimeFields = new LinkedHashSet<>();
            for (String columnName : columnsByLowerName.values()) {
                runtimeFields.add(toRuntimeField(columnName));
            }
            return List.copyOf(runtimeFields);
        }
    }
}
