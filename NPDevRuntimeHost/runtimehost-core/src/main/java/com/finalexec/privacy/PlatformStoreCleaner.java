package com.finalexec.privacy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.finalexec.collab.AttachmentRef;
import com.npdev.kernel.storage.sql.SqlDialects;
import com.npdev.kernel.storage.sql.TypedBindValue;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The platform's own tables (audit, events, traces, flows, comments, notifications, webhooks...).
 *
 * <p>Plain SQL, rows read and matched in Java, so no database needs its own query. Logs keep every row
 * and lose the values. State that can still run (flows, scheduled events) is touched only where it is
 * about the person. Things that exist only to reach the person are deleted.</p>
 */
final class PlatformStoreCleaner {

    private enum Kind { LOG, STATE, DELETE_ON_MENTION }

    /** {@code actors} hold a login name (replaced only when equal); {@code texts} are scrubbed. */
    private record Table(String name, Kind kind, List<String> keys, List<String> actors, List<String> texts,
                         boolean tenant) {
    }

    private static Table table(String name, Kind kind, String keys, String actors, String texts, boolean tenant) {
        return new Table(name, kind, split(keys), split(actors), split(texts), tenant);
    }

    private static List<String> split(String columns) {
        return columns.isEmpty() ? List.of() : List.of(columns.split(","));
    }

    private static final List<Table> TABLES = List.of(
            table("npdev_audit_log", Kind.LOG, "audit_id", "actor_id,resource_id", "tags_json,meta_json", true),
            table("npdev_event_store", Kind.LOG, "event_id", "actor_id",
                    "correlation_id,payload_json,metadata_json", true),
            table("npdev_trace", Kind.LOG, "execution_id", "actor_id", "correlation_id,trace_json", true),
            table("npdev_flow_instance", Kind.STATE, "execution_id", "actor_id",
                    "correlation_id,state_json,last_error_message", true),
            table("npdev_scheduled_event", Kind.STATE, "id", "", "trigger_correlation_id,payload", true),
            table("npdev_agent_pending_action", Kind.DELETE_ON_MENTION, "confirm_id", "username,channel_user_id",
                    "payload", true),
            table("npdev_webhook_delivery", Kind.LOG, "id", "", "payload,last_error", true),
            table("npdev_schema_history", Kind.LOG, "id", "", "items_json", false),
            table("npdev_publication_execution", Kind.LOG, "publication_execution_id", "", "execution_payload", true),
            table("npdev_publication_audit", Kind.LOG, "publication_audit_id", "",
                    "audit_message,audit_payload", true),
            table("npdev_promotion_state", Kind.LOG, "event_id", "actor_id", "evidence", false),
            table("npdev_pack_install_intent", Kind.LOG, "intent_id", "requested_by", "", false),
            table("npdev_api_credential_policy", Kind.LOG, "credential_id", "created_by", "label", false));

    private static final Pattern ORIGINAL_NAME = Pattern.compile("originalName=([^,}]+)");

    private final Connection connection;
    private final String tenantId;
    private final Scrubber scrubber;
    /** login name (username, external subject) to its marker */
    private final Map<String, String> aliases;
    /** lower concept name to the ids reached in it */
    private final Map<String, Set<String>> reachedByConcept;
    /** lower concept name to its personal (and personal-derived) field names, lower case */
    private final Map<String, Set<String>> personalFields;
    private final Set<String> missing = new LinkedHashSet<>();
    private final boolean appOwner;

    /** A table with no tenant holds what is one per app: only the app's owner may rewrite it. */
    private List<Table> tables() {
        return appOwner ? TABLES : TABLES.stream().filter(Table::tenant).toList();
    }

    PlatformStoreCleaner(Connection connection, String tenantId, Scrubber scrubber, Map<String, String> aliases,
                         Map<String, Set<String>> reachedByConcept, Map<String, Set<String>> personalFields,
                         boolean appOwner) {
        this.appOwner = appOwner;
        this.connection = connection;
        this.tenantId = tenantId;
        this.scrubber = scrubber;
        this.aliases = aliases;
        this.reachedByConcept = reachedByConcept;
        this.personalFields = personalFields;
    }

    /**
     * Read only. Adds to the scrubber the values these tables still remember (old values in audit
     * diffs) and answers with the attachments of the reached records' comments.
     */
    List<AttachmentRef> survey() throws SQLException {
        if (exists("npdev_audit_log")) {
            for (Map<String, String> row : read("npdev_audit_log", List.of("resource_type", "resource_id", "meta_json"),
                    true)) {
                Set<String> fields = fieldsOfReached(row.get("resource_type"), row.get("resource_id"));
                if (fields != null) {
                    harvest(row.get("meta_json"), fields);
                }
            }
        }
        for (Table table : tables()) {
            if (!table.name().equals("npdev_audit_log") && !table.texts().isEmpty() && exists(table.name())) {
                for (Map<String, String> row : read(table.name(), table.texts(), table.tenant())) {
                    row.values().forEach(scrubber::harvest);
                }
            }
        }
        List<AttachmentRef> attachments = new ArrayList<>();
        if (exists("npdev_record_comment")) {
            for (Map<String, String> row : read("npdev_record_comment",
                    List.of("concept_name", "record_id", "file_json"), true)) {
                if (reached(row.get("concept_name"), row.get("record_id"))) {
                    AttachmentRef.parse(row.get("file_json")).ifPresent(ref -> {
                        attachments.add(ref);
                        scrubber.value(ref.originalName(), null);
                    });
                }
            }
        }
        return attachments;
    }

    /** How many flows that are waiting for an event mention the person. */
    int waitingFlows() throws SQLException {
        if (!exists("npdev_flow_instance")) {
            return 0;
        }
        return (int) read("npdev_flow_instance", List.of("status", "actor_id", "state_json"), true).stream()
                .filter(row -> "WAITING_EVENT".equalsIgnoreCase(row.get("status")))
                .filter(row -> aliases.containsKey(row.get("actor_id")) || scrubber.mentions(row.get("state_json")))
                .count();
    }

    void clean() throws SQLException {
        Set<String> correlations = stateCorrelations();
        for (Table table : tables()) {
            if (exists(table.name())) {
                clean(table, correlations);
            }
        }
        cleanIdempotency();
        cleanComments();
        cleanNotifications();
        cleanCredentials();
        cleanPushSubscriptions();
    }

    /** A removed login's devices are forgotten: the browser's address and keys are data about that person. */
    private void cleanPushSubscriptions() throws SQLException {
        if (aliases.isEmpty() || !exists("npdev_push_subscription")) {
            return;
        }
        for (Map<String, String> row : read("npdev_push_subscription", List.of("subscription_id", "actor_id"), true)) {
            if (row.get("actor_id") != null && aliases.containsKey(row.get("actor_id"))) {
                delete("npdev_push_subscription", List.of("subscription_id"), row);
            }
        }
    }

    private void clean(Table table, Set<String> correlations) throws SQLException {
        List<String> columns = new ArrayList<>(table.keys());
        columns.addAll(table.actors());
        columns.addAll(table.texts());
        boolean audit = table.name().equals("npdev_audit_log");
        if (audit) {
            columns.add("resource_type");
        }
        for (Map<String, String> row : read(table.name(), columns, table.tenant())) {
            boolean mentioned = mentions(table, row);
            if (table.kind() == Kind.DELETE_ON_MENTION) {
                if (mentioned) {
                    delete(table.name(), table.keys(), row);
                }
                continue;
            }
            if (table.kind() == Kind.STATE && !mentioned
                    && !correlations.contains(row.get(correlationColumn(table)))) {
                continue;
            }
            Map<String, String> changes = new LinkedHashMap<>();
            for (String column : table.actors()) {
                String marker = row.get(column) == null ? null : aliases.get(row.get(column));
                if (marker != null && !marker.equals(row.get(column))) {
                    changes.put(column, marker);
                }
            }
            Set<String> diffFields = audit ? fieldsOfReached(row.get("resource_type"), row.get("resource_id")) : null;
            for (String column : table.texts()) {
                String before = row.get(column);
                if (before == null) {
                    continue;
                }
                String after = diffFields != null && column.equals("meta_json")
                        ? clearDiff(before, diffFields) : before;
                after = table.name().equals("npdev_webhook_delivery") && column.equals("payload")
                        ? scrubWrapped(after) : scrubber.text(after);
                if (!after.equals(before)) {
                    changes.put(column, after);
                }
            }
            if (!changes.isEmpty()) {
                update(table.name(), changes, table.keys(), row);
            }
        }
    }

    private static String correlationColumn(Table table) {
        return table.name().equals("npdev_scheduled_event") ? "trigger_correlation_id" : "correlation_id";
    }

    private Set<String> stateCorrelations() throws SQLException {
        Set<String> correlations = new LinkedHashSet<>();
        for (Table table : tables()) {
            if (table.kind() != Kind.STATE || !exists(table.name())) {
                continue;
            }
            List<String> columns = new ArrayList<>(table.actors());
            columns.addAll(table.texts());
            for (Map<String, String> row : read(table.name(), columns, table.tenant())) {
                String correlation = row.get(correlationColumn(table));
                if (correlation != null && !correlation.isBlank() && mentions(table, row)) {
                    correlations.add(correlation);
                }
            }
        }
        return correlations;
    }

    private boolean mentions(Table table, Map<String, String> row) {
        return table.actors().stream().anyMatch(column -> row.get(column) != null && aliases.containsKey(row.get(column)))
                || table.texts().stream().anyMatch(column -> scrubber.mentions(row.get(column)));
    }

    /** A JSON column may hold one JSON string: scrub what is inside it and keep it a JSON string. */
    private String scrubWrapped(String stored) {
        if (stored.startsWith("\"")) {
            try {
                JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(stored);
                if (node.isTextual()) {
                    String inner = node.asText();
                    String scrubbed = scrubber.text(inner);
                    return scrubbed.equals(inner) ? stored : scrubber.write(TextNode.valueOf(scrubbed));
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException notJson) {
                return scrubber.text(stored);
            }
        }
        return scrubber.text(stored);
    }

    private void cleanIdempotency() throws SQLException {
        if (!exists("npdev_idempotency")) {
            return;
        }
        List<String> keys = List.of("tenant_id", "capability", "operation", "idempotency_key");
        List<String> columns = new ArrayList<>(keys);
        columns.add("result_json_redacted");
        for (Map<String, String> row : read("npdev_idempotency", columns, true)) {
            if (scrubber.holdsValue(row.get("idempotency_key"))) {
                delete("npdev_idempotency", keys, row);
                continue;
            }
            String before = row.get("result_json_redacted");
            String after = before == null ? null : scrubber.text(before);
            if (before != null && !before.equals(after)) {
                update("npdev_idempotency", Map.of("result_json_redacted", after), keys, row);
            }
        }
    }

    private void cleanComments() throws SQLException {
        if (!exists("npdev_record_comment")) {
            return;
        }
        for (Map<String, String> row : read("npdev_record_comment",
                List.of("comment_id", "concept_name", "record_id", "author", "body", "file_json"), true)) {
            Map<String, String> changes = new LinkedHashMap<>();
            String marker = row.get("author") == null ? null : aliases.get(row.get("author"));
            if (marker != null) {
                changes.put("author", marker);
            }
            String body = row.get("body");
            if (reached(row.get("concept_name"), row.get("record_id"))) {
                if (body != null && !body.equals(Scrubber.REMOVED)) {
                    changes.put("body", Scrubber.REMOVED);
                }
                if (row.get("file_json") != null) {
                    changes.put("file_json", null);
                }
            } else if (body != null && !scrubber.text(body).equals(body)) {
                changes.put("body", scrubber.text(body));
            }
            if (!changes.isEmpty()) {
                update("npdev_record_comment", changes, List.of("comment_id"), row);
            }
        }
    }

    private void cleanNotifications() throws SQLException {
        if (!exists("npdev_notification")) {
            return;
        }
        for (Map<String, String> row : read("npdev_notification",
                List.of("notification_id", "recipient", "title", "body", "link"), true)) {
            String link = row.get("link");
            boolean about = link != null && scrubber.recordIds().stream().anyMatch(link::contains);
            if (about || (row.get("recipient") != null && aliases.containsKey(row.get("recipient")))) {
                delete("npdev_notification", List.of("notification_id"), row);
                continue;
            }
            Map<String, String> changes = new LinkedHashMap<>();
            for (String column : List.of("title", "body", "link")) {
                String before = row.get(column);
                if (before != null && !scrubber.text(before).equals(before)) {
                    changes.put(column, scrubber.text(before));
                }
            }
            if (!changes.isEmpty()) {
                update("npdev_notification", changes, List.of("notification_id"), row);
            }
        }
    }

    /** Keys and sessions that act as a removed login stop working. */
    private void cleanCredentials() throws SQLException {
        if (aliases.isEmpty()) {
            return;
        }
        if (exists("npdev_api_credential")) {
            for (Map<String, String> row : read("npdev_api_credential", List.of("credential_id", "actor_id"), true)) {
                String marker = row.get("actor_id") == null ? null : aliases.get(row.get("actor_id"));
                if (marker != null && !marker.equals(row.get("actor_id"))) {
                    update("npdev_api_credential", Map.of("status", "REVOKED", "actor_id", marker),
                            List.of("credential_id"), row);
                }
            }
        }
        if (exists("npdev_oauth_refresh_token")) {
            for (Map<String, String> row : read("npdev_oauth_refresh_token", List.of("token_hash", "username"), true)) {
                if (row.get("username") != null && aliases.containsKey(row.get("username"))) {
                    delete("npdev_oauth_refresh_token", List.of("token_hash"), row);
                }
            }
        }
    }

    // ---- audit diffs ------------------------------------------------------------------------------------------

    private boolean reached(String concept, String id) {
        return fieldsOfReached(concept, id) != null;
    }

    /** The personal fields of the reached record a row is about, or null when it is about something else. */
    private Set<String> fieldsOfReached(String concept, String id) {
        if (concept == null || id == null) {
            return null;
        }
        String name = concept.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, Set<String>> entry : reachedByConcept.entrySet()) {
            String key = entry.getKey();
            if ((key.equals(name) || key.endsWith("::" + name)) && entry.getValue().contains(id)) {
                return personalFields.getOrDefault(key, Set.of());
            }
        }
        return null;
    }

    private void harvest(String meta, Set<String> fields) {
        JsonNode node = scrubber.parse(meta);
        JsonNode changes = node == null ? null : scrubber.parse(node.path("fieldChanges").asText(null));
        if (changes == null) {
            return;
        }
        for (JsonNode change : changes) {
            if (!fields.contains(change.path("field").asText("").toLowerCase(Locale.ROOT))) {
                continue;
            }
            for (String side : List.of("before", "after")) {
                String value = change.path(side).asText(null);
                if (!Scrubber.worthHunting(value)) {
                    continue;
                }
                Matcher name = ORIGINAL_NAME.matcher(value);
                if (name.find()) {
                    scrubber.value(name.group(1), null);
                }
                scrubber.value(value, null);
            }
        }
    }

    /** An audit row about a reached record loses the old and new values of its personal fields. */
    private String clearDiff(String meta, Set<String> fields) {
        JsonNode parsed = scrubber.parse(meta);
        if (!(parsed instanceof ObjectNode object)) {
            return meta;
        }
        boolean changed = false;
        JsonNode changes = scrubber.parse(object.path("fieldChanges").asText(null));
        if (changes instanceof ArrayNode array) {
            boolean cleared = false;
            for (JsonNode change : array) {
                if (change instanceof ObjectNode entry
                        && fields.contains(entry.path("field").asText("").toLowerCase(Locale.ROOT))) {
                    for (String side : List.of("before", "after")) {
                        if (!Scrubber.REMOVED.equals(entry.path(side).asText())) {
                            entry.put(side, Scrubber.REMOVED);
                            cleared = true;
                        }
                    }
                }
            }
            if (cleared) {
                object.put("fieldChanges", scrubber.write(array));
                changed = true;
            }
        }
        String diff = object.path("fieldDiff").asText(null);
        if (diff != null && !diff.equals(Scrubber.REMOVED)) {
            String lower = diff.toLowerCase(Locale.ROOT);
            if (fields.stream().anyMatch(lower::contains)) {
                object.put("fieldDiff", Scrubber.REMOVED);
                changed = true;
            }
        }
        return changed ? scrubber.write(object) : meta;
    }

    // ---- SQL ----------------------------------------------------------------------------------------------

    private boolean exists(String table) throws SQLException {
        if (missing.contains(table)) {
            return false;
        }
        DatabaseMetaData metadata = connection.getMetaData();
        for (String name : List.of(table, table.toUpperCase(Locale.ROOT))) {
            try (ResultSet rs = metadata.getTables(connection.getCatalog(), connection.getSchema(), name,
                    new String[] {"TABLE"})) {
                if (rs.next()) {
                    return true;
                }
            }
        }
        missing.add(table);
        return false;
    }

    private List<Map<String, String>> read(String table, List<String> columns, boolean tenant) throws SQLException {
        // a webhook queued before the column existed has no tenant
        String where = !tenant ? ""
                : table.equals("npdev_webhook_delivery") ? " WHERE tenant_id = ? OR tenant_id IS NULL"
                : " WHERE tenant_id = ?";
        List<Map<String, String>> rows = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT " + String.join(", ", columns) + " FROM " + table + where)) {
            if (tenant) {
                statement.setString(1, tenantId);
            }
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    Map<String, String> row = new LinkedHashMap<>();
                    for (String column : columns) {
                        row.put(column, rs.getString(column));
                    }
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    private void update(String table, Map<String, String> changes, List<String> keys, Map<String, String> row)
            throws SQLException {
        List<String> columns = new ArrayList<>(changes.keySet());
        String sql = "UPDATE " + table + " SET " + String.join(" = ?, ", columns) + " = ? WHERE "
                + String.join(" = ? AND ", keys) + " = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int at = 1;
            for (String column : columns) {
                // the one native JSON column among these tables; every other one is text
                if (table.equals("npdev_webhook_delivery") && column.equals("payload")) {
                    bindJson(statement, at++, changes.get(column));
                } else {
                    statement.setString(at++, changes.get(column));
                }
            }
            for (String key : keys) {
                statement.setString(at++, row.get(key));
            }
            statement.executeUpdate();
        }
    }

    private void bindJson(PreparedStatement statement, int index, String json) throws SQLException {
        Object value = SqlDialects.forConnection(connection).bindableJson(json);
        if (value instanceof TypedBindValue typed) {
            statement.setObject(index, typed.value(), typed.sqlType());
        } else {
            statement.setObject(index, value);
        }
    }

    private void delete(String table, List<String> keys, Map<String, String> row) throws SQLException {
        String sql = "DELETE FROM " + table + " WHERE " + String.join(" = ? AND ", keys) + " = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int at = 1;
            for (String key : keys) {
                statement.setString(at++, row.get(key));
            }
            statement.executeUpdate();
        }
    }
}
