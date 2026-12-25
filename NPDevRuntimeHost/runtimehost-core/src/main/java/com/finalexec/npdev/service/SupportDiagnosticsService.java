package com.finalexec.npdev.service;

import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.kernel.ExecutionContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class SupportDiagnosticsService {

    private static final Path DIRECT_EXECUTION_ROOT = Path.of("runtime-data", "direct-executions");
    private static final Path CROSS_TENANT_GOVERNANCE_ROOT = Path.of("runtime-data", "cross-tenant-governance");
    private static final Path GOVERNANCE_WORKSPACE_ROOT = Path.of("runtime-data", "governance-workspace-decisions");
    private static final Path PUBLICATION_FAILURE_RECOVERY_ROOT = Path.of("runtime-data", "publication-failure-recovery");
    private static final Path ROLLBACK_EXECUTION_ROOT = Path.of("runtime-data", "rollback-executions");

    /**
     * STOR-28 (B4 lift): set by {@code SchemaLifecycleExecutor} when a boot DEGRADES past a timed-out
     * migration lock instead of refusing -- the live schema was verified externally compatible
     * (no incompatibilities), so this instance boots WITHOUT applying its own pending migration.
     * Static, not a constructor-injected dependency: {@code SchemaLifecycleExecutor} runs from a
     * {@code FlywayMigrationStrategy} callback, well before this bean exists, against a raw
     * {@code DataSource}/{@code Flyway} pair -- there is no bean graph to wire through at that point.
     * {@code null} means "not deferred"; a non-null value is the operator-facing reason, surfaced by
     * {@link #diagnostics}.
     */
    private static volatile String migrationDeferredReason;

    /** Public: called from {@code com.finalexec.db.SchemaLifecycleExecutor}, a different package. */
    public static void markMigrationDeferred(String reason) {
        migrationDeferredReason = reason;
    }

    private final PublicationChainReferenceResolver referenceResolver;
    private final DataSource dataSource;
    // REG-208 (B28 lift): a live ModelHolder -- the businessTables() reader below does a fresh
    // per-request lookup, so modelHolder.get() alone observes a reload; no listener needed.
    private final ModelHolder modelHolder;

    public SupportDiagnosticsService(
            PublicationChainReferenceResolver referenceResolver,
            ObjectProvider<DataSource> dataSourceProvider,
            ModelHolder modelHolder
    ) {
        this.referenceResolver = referenceResolver;
        this.dataSource = dataSourceProvider == null ? null : dataSourceProvider.getIfAvailable();
        this.modelHolder = modelHolder;
    }

    public Map<String, Object> diagnostics(ExecutionContext requesterContext) {
        List<Map<String, Object>> issueItems = issues(requesterContext).containsKey("items")
                ? castItems(issues(requesterContext).get("items"))
                : List.of();
        List<Map<String, Object>> blockedItems = blockedStates(requesterContext).containsKey("items")
                ? castItems(blockedStates(requesterContext).get("items"))
                : List.of();
        List<Map<String, Object>> traceItems = traces(requesterContext).containsKey("items")
                ? castItems(traces(requesterContext).get("items"))
                : List.of();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("surfaceName", "Observability and Support Diagnostics v1");
        response.put("requesterTenantId", requesterContext == null ? "" : requesterContext.tenantId());
        response.put("issueCount", issueItems.size());
        response.put("blockedStateCount", blockedItems.size());
        response.put("traceCount", traceItems.size());
        response.put("highSeverityIssueCount", countSeverity(issueItems, "HIGH"));
        response.put("likelyNextInspectionPoints", List.of(
                "/execution-monitor",
                "/explainability-graph",
                "/governance-workspace",
                "/runtime-topology-explorer",
                "/api/admin/publication-rollback/history",
                "/api/admin/publication-failure-recovery/history"
        ));
        response.put("diagnosticPosture", issueItems.isEmpty() && blockedItems.isEmpty()
                ? "QUIET_RUNTIME_OR_LIGHT_EVIDENCE"
                : "SUPPORT_DIAGNOSTICS_LINKED_TO_REAL_RECORDS");
        // STOR-28 (B4 lift): surfaced whenever this boot degraded past a timed-out migration lock
        // instead of refusing -- see markMigrationDeferred's own javadoc.
        String deferredReason = migrationDeferredReason;
        response.put("migrationDeferred", deferredReason != null);
        if (deferredReason != null) {
            response.put("migrationDeferredReason", deferredReason);
        }
        return response;
    }

    public Map<String, Object> issues(ExecutionContext requesterContext) {
        List<Map<String, Object>> items = new ArrayList<>();

        for (Map<String, Object> record : visibleRecords(DIRECT_EXECUTION_ROOT, "requesterTenantId", requesterContext)) {
            String status = executionStatus(record);
            if ("REJECTED".equals(status) || isFailure(status)) {
                items.add(issueFromDirectExecution(record, status));
            }
        }

        for (Map<String, Object> record
                : visibleRecords(CROSS_TENANT_GOVERNANCE_ROOT, "requestingTenantId", requesterContext)) {
            String status = referenceResolver.extractFirstString(record, "governanceDecision", "governanceOutcome", "governanceStatus");
            if ("CROSS_TENANT_ALLOWED_WITH_AUDIT".equals(status) || "CROSS_TENANT_REJECTED".equals(status) || status.contains("REJECT")) {
                items.add(issueFromGovernance(record, status));
            }
        }

        items.sort(Comparator.comparing((Map<String, Object> item) -> String.valueOf(item.get("severity"))).reversed());

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("surfaceName", "Observability and Support Diagnostics v1");
        response.put("count", items.size());
        response.put("items", items);
        return response;
    }

    public Map<String, Object> traces(ExecutionContext requesterContext) {
        List<Map<String, Object>> items = new ArrayList<>();

        for (Map<String, Object> record : visibleRecords(DIRECT_EXECUTION_ROOT, "requesterTenantId", requesterContext)) {
            String reference = referenceResolver.extractFirstString(record, "directExecutionReference", "directExecutionId");
            String executionId = nestedResultField(record, "executionId");
            String flowName = referenceResolver.extractFirstString(record, "flowName");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("traceReference", reference);
            item.put("flowName", flowName);
            item.put("executionId", executionId);
            item.put("traceLinks", List.of(
                    link("Execution Monitor", "/execution-monitor"),
                    link("Execution Detail", executionId.isBlank() ? "/execution-monitor" : "/api/executions/" + executionId),
                    link("Explainability", "/explainability-graph"),
                    link("Governance Workspace", "/governance-workspace"),
                    link("Runtime Topology", "/runtime-topology-explorer"),
                    link("Rollback History", "/api/admin/publication-rollback/history")
            ));
            item.put("traceSummary", "support trace");
            items.add(item);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("surfaceName", "Observability and Support Diagnostics v1");
        response.put("count", items.size());
        response.put("items", items);
        return response;
    }

    public Map<String, Object> blockedStates(ExecutionContext requesterContext) {
        List<Map<String, Object>> items = new ArrayList<>();

        for (Map<String, Object> record : visibleRecords(DIRECT_EXECUTION_ROOT, "requesterTenantId", requesterContext)) {
            String status = executionStatus(record);
            if ("WAITING_EVENT".equals(status) || "REJECTED".equals(status) || isFailure(status)) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("blockedStateReference", referenceResolver.extractFirstString(record, "directExecutionReference", "directExecutionId"));
                item.put("flowName", referenceResolver.extractFirstString(record, "flowName"));
                item.put("status", status);
                item.put("tenantScopeStatus", referenceResolver.extractFirstString(record, "tenantScopeStatus"));
                item.put("blockReason", blockReason(record, status));
                item.put("nextInspection", List.of(
                        "/execution-monitor",
                        "/explainability-graph",
                        "/governance-workspace",
                        "/runtime-topology-explorer"
                ));
                items.add(item);
            }
        }

        for (Map<String, Object> record
                : visibleRecords(PUBLICATION_FAILURE_RECOVERY_ROOT, "tenantId", requesterContext)) {
            String status = referenceResolver.extractFirstString(record, "failureRecoveryStatus", "recoveryStatus");
            if (!status.isBlank()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("blockedStateReference", referenceResolver.extractFirstString(record, "failureRecoveryReference", "recoveryReference"));
                item.put("flowName", referenceResolver.extractFirstString(record, "flowName", "publicationReference"));
                item.put("status", status);
                item.put("tenantScopeStatus", referenceResolver.extractFirstString(record, "tenantId"));
                item.put("blockReason", "Recovery record requires operator review.");
                item.put("nextInspection", List.of(
                        "/api/admin/publication-failure-recovery/history",
                        "/execution-monitor",
                        "/runtime-topology-explorer"
                ));
                items.add(item);
            }
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("surfaceName", "Observability and Support Diagnostics v1");
        response.put("count", items.size());
        response.put("items", items);
        return response;
    }

    public Map<String, Object> businessPersistenceEvidence(ExecutionContext requesterContext) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("surfaceName", "Business Persistence Evidence v1");
        response.put("requesterTenantId", requesterContext == null ? "" : requesterContext.tenantId());
        if (dataSource == null) {
            response.put("status", "datasource_unavailable");
            return response;
        }

        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData metaData = connection.getMetaData();
            response.put("status", "ok");
            if (isSuperUser(requesterContext)) {
                response.put("jdbcUrl", withoutCredentials(metaData == null ? "" : firstNonBlank(metaData.getURL())));
            }
            response.put("flywayRuntimeMigrationsApplied", flywayScripts(connection, "V%__%"));
            response.put("businessMigrationsApplied", flywayScripts(connection, "R__npdev_business_%"));

            List<Map<String, Object>> tables = new ArrayList<>();
            com.npdev.dsl.v1.compiled.CompiledModel model = modelHolder.get();
            for (CompiledConcept concept : model == null ? List.<CompiledConcept>of() : model.getConcepts()) {
                String tableName = concept.getTableName() == null || concept.getTableName().isBlank()
                        ? concept.getName().toLowerCase() + "s"
                        : concept.getTableName().trim().toLowerCase();
                boolean exists = tableExists(metaData, tableName);
                Map<String, Object> table = new LinkedHashMap<>();
                table.put("concept", concept.getName());
                table.put("tableName", tableName);
                table.put("exists", exists);
                table.put("rowCount",
                        exists ? visibleRowCount(connection, metaData, tableName, requesterContext) : null);
                tables.add(table);
            }
            response.put("businessTables", tables);
            return response;
        } catch (Exception exception) {
            response.put("status", "failed");
            response.put("error", failureText(exception, requesterContext));
            return response;
        }
    }

    private static boolean isSuperUser(ExecutionContext requester) {
        return requester != null && requester.hasRole("SUPERUSER");
    }

    /** The records of one root the requester may see: all for a SUPERUSER, else those their own tenant made. */
    private List<Map<String, Object>> visibleRecords(Path root, String tenantField, ExecutionContext requester) {
        List<Map<String, Object>> records = referenceResolver.readRecords(root);
        if (isSuperUser(requester)) {
            return records;
        }
        return records.stream()
                .filter(record -> requester != null && requester.tenantId().equals(record.get(tenantField)))
                .toList();
    }

    /** A driver's message can quote the connection URL: only a SUPERUSER reads a message, and never one with a URL. */
    static String failureText(Exception failure, ExecutionContext requester) {
        String message = failure.getMessage();
        boolean readable = isSuperUser(requester) && message != null && !message.contains("jdbc:");
        return readable ? message : failure.getClass().getName();
    }

    /** The address only: a URL naming a user is hidden whole, and everything from its first parameter on is cut. */
    static String withoutCredentials(String url) {
        if (url == null || url.indexOf('@') >= 0) {
            return "";
        }
        String address = url.split("[?;&]", 2)[0];
        int equals = address.indexOf('=');
        return equals < 0 ? address : address.substring(0, address.lastIndexOf(':', equals) + 1);
    }

    private static List<Map<String, Object>> flywayScripts(Connection connection, String scriptLikePattern) {
        if (connection == null) {
            return List.of();
        }
        String sql = "SELECT version, description, script, success FROM flyway_schema_history "
                + "WHERE script LIKE ? AND success = ? ORDER BY installed_rank";
        try (var statement = connection.prepareStatement(sql)) {
            statement.setString(1, scriptLikePattern);
            statement.setBoolean(2, true);
            try (ResultSet rows = statement.executeQuery()) {
                List<Map<String, Object>> scripts = new ArrayList<>();
                while (rows.next()) {
                    Map<String, Object> script = new LinkedHashMap<>();
                    script.put("version", rows.getString("version"));
                    script.put("description", rows.getString("description"));
                    script.put("script", rows.getString("script"));
                    script.put("success", rows.getBoolean("success"));
                    scripts.add(script);
                }
                return scripts;
            }
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private static boolean tableExists(DatabaseMetaData metaData, String tableName) {
        if (metaData == null || tableName == null || tableName.isBlank()) {
            return false;
        }
        for (String candidate : List.of(tableName, tableName.toLowerCase(), tableName.toUpperCase())) {
            try (ResultSet rows = metaData.getTables(null, null, candidate, new String[]{"TABLE"})) {
                if (rows.next()) {
                    return true;
                }
            } catch (Exception ignored) {
                return false;
            }
        }
        return false;
    }

    /**
     * How many rows the requester may be told about: the whole table for a SUPERUSER, else their own tenant's rows.
     * {@code null} (not counted) when the table keeps no tenant, so another tenant's volume is never reported.
     */
    private static Long visibleRowCount(
            Connection connection,
            DatabaseMetaData metaData,
            String tableName,
            ExecutionContext requester
    ) throws Exception {
        if (isSuperUser(requester)) {
            return rowCount(connection, tableName);
        }
        if (requester == null || !hasTenantColumn(metaData, tableName)) {
            return null;
        }
        try (var statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM " + tableName + " WHERE tenant_id = ?")) {
            statement.setString(1, requester.tenantId());
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0L;
            }
        }
    }

    private static boolean hasTenantColumn(DatabaseMetaData metaData, String tableName) throws Exception {
        for (String table : List.of(tableName, tableName.toLowerCase(), tableName.toUpperCase())) {
            for (String column : List.of("tenant_id", "TENANT_ID")) {
                try (ResultSet rows = metaData.getColumns(null, null, table, column)) {
                    if (rows.next()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static long rowCount(Connection connection, String tableName) throws Exception {
        try (var statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
            return rows.next() ? rows.getLong(1) : 0L;
        }
    }

    private Map<String, Object> issueFromDirectExecution(Map<String, Object> record, String status) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("issueReference", referenceResolver.extractFirstString(record, "directExecutionReference", "directExecutionId"));
        item.put("category", "DIRECT_EXECUTION");
        item.put("severity", "REJECTED".equals(status) ? "MEDIUM" : "HIGH");
        item.put("flowName", referenceResolver.extractFirstString(record, "flowName"));
        item.put("status", status);
        item.put("summary", firstNonBlank(
                nestedResultField(record, "error"),
                nestedResultField(record, "errorMessage"),
                referenceResolver.extractFirstString(record, "rejectionReason")
        ));
        item.put("nextInspection", List.of(
                "/execution-monitor",
                "/explainability-graph",
                "/runtime-topology-explorer"
        ));
        return item;
    }

    private Map<String, Object> issueFromGovernance(Map<String, Object> record, String status) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("issueReference", referenceResolver.extractFirstString(record, "governanceReference", "crossTenantGovernanceReference"));
        item.put("category", "GOVERNANCE");
        item.put("severity", "HIGH");
        item.put("flowName", referenceResolver.extractFirstString(record, "scope", "targetReference"));
        item.put("status", status);
        item.put("summary", "Governance review or rejection requires support/operator interpretation.");
        item.put("nextInspection", List.of(
                "/governance-workspace",
                "/execution-monitor",
                "/runtime-topology-explorer"
        ));
        return item;
    }

    private int countSeverity(List<Map<String, Object>> items, String severity) {
        int count = 0;
        for (Map<String, Object> item : items) {
            if (severity.equals(item.get("severity"))) {
                count++;
            }
        }
        return count;
    }

    private String executionStatus(Map<String, Object> record) {
        String status = referenceResolver.extractFirstString(record, "executionResultStatus");
        if (!status.isBlank()) {
            return status;
        }
        return nestedResultField(record, "status");
    }

    @SuppressWarnings("unchecked")
    private String nestedResultField(Map<String, Object> record, String key) {
        Object raw = record.get("result");
        if (raw instanceof Map<?, ?> nested) {
            Object value = ((Map<String, Object>) nested).get(key);
            return value == null ? "" : String.valueOf(value).trim();
        }
        return "";
    }

    private boolean isFailure(String status) {
        return !status.isBlank()
                && !"OK".equals(status)
                && !"WAITING_EVENT".equals(status)
                && !"REJECTED".equals(status);
    }

    private String blockReason(Map<String, Object> record, String status) {
        if ("WAITING_EVENT".equals(status)) {
            return "Execution is waiting for an event or follow-up signal.";
        }
        if ("REJECTED".equals(status)) {
            return firstNonBlank(
                    referenceResolver.extractFirstString(record, "rejectionReason"),
                    "Execution was rejected by current beta policy."
            );
        }
        return firstNonBlank(
                nestedResultField(record, "error"),
                nestedResultField(record, "errorMessage"),
                "Execution failed and needs support inspection."
        );
    }

    private Map<String, Object> link(String label, String path) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("label", label);
        item.put("path", path);
        return item;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> castItems(Object value) {
        if (value instanceof List<?> list) {
            List<Map<String, Object>> items = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    items.add((Map<String, Object>) map);
                }
            }
            return items;
        }
        return List.of();
    }

    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }
}
