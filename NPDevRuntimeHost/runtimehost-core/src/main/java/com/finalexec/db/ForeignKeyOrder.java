package com.finalexec.db;

import com.npdev.kernel.storage.sql.SqlDialect;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The order rows can be written back in without ever pointing at a row that is not there yet: tables a
 * foreign key points at come first. No order can do that for a table that references itself, or for two
 * that reference each other, so for those the plan also names the columns to insert empty and fill in once
 * every row exists. Read from the live database's own keys, so it needs no compiled model.
 */
final class ForeignKeyOrder {

    /**
     * @param tables   the names given to {@link #plan}, parents first
     * @param deferred per lower-cased table name, the lower-cased columns to set after all rows are in
     * @param keys     per lower-cased table name with deferred columns, the primary key that finds a row again
     */
    record Plan(List<String> tables, Map<String, List<String>> deferred, Map<String, List<String>> keys) {

        List<String> deferredColumns(String table) {
            return deferred.getOrDefault(lower(table), List.of());
        }

        List<String> keyColumns(String table) {
            return keys.getOrDefault(lower(table), List.of());
        }
    }

    /** One foreign key: the table it points at, and those of its columns that may be left empty for a while. */
    private record Link(String parent, List<String> deferrable) {
    }

    private record Node(String name, List<Link> links, List<String> primaryKey) {

        boolean canDefer(Link link) {
            return !link.deferrable().isEmpty() && !primaryKey.isEmpty();
        }
    }

    private ForeignKeyOrder() {
    }

    static Plan plan(Connection connection, SqlDialect dialect, List<String> tables) throws SQLException {
        Map<String, String> liveNames = new LinkedHashMap<>();
        for (String live : DataTransferIntrospection.listTables(connection, dialect)) {
            liveNames.put(lower(live), live);
        }
        Map<String, Node> pending = new LinkedHashMap<>();
        for (String table : tables) {
            pending.put(lower(table), node(connection, dialect, table, liveNames.getOrDefault(lower(table), table)));
        }
        List<String> ordered = new ArrayList<>(pending.size());
        Map<String, List<String>> deferred = new LinkedHashMap<>();
        Map<String, List<String>> keys = new LinkedHashMap<>();
        while (!pending.isEmpty()) {
            String next = nextTable(pending);
            Node node = pending.remove(next);
            ordered.add(node.name());
            Set<String> later = new LinkedHashSet<>();
            for (Link link : node.links()) {
                boolean parentNotComplete = link.parent().equals(next) || pending.containsKey(link.parent());
                if (parentNotComplete && node.canDefer(link)) {
                    later.addAll(link.deferrable());
                }
            }
            if (!later.isEmpty()) {
                deferred.put(next, List.copyOf(later));
                keys.put(next, node.primaryKey());
            }
        }
        return new Plan(List.copyOf(ordered), deferred, keys);
    }

    /** A table whose parents are all written; failing that, one whose missing parents can all be linked later. */
    private static String nextTable(Map<String, Node> pending) {
        for (Map.Entry<String, Node> entry : pending.entrySet()) {
            boolean ready = entry.getValue().links().stream()
                    .allMatch(link -> link.parent().equals(entry.getKey()) || !pending.containsKey(link.parent()));
            if (ready) {
                return entry.getKey();
            }
        }
        for (Map.Entry<String, Node> entry : pending.entrySet()) {
            Node node = entry.getValue();
            boolean cuttable = node.links().stream()
                    .filter(link -> !link.parent().equals(entry.getKey()) && pending.containsKey(link.parent()))
                    .allMatch(node::canDefer);
            if (cuttable) {
                return entry.getKey();
            }
        }
        return pending.keySet().iterator().next();
    }

    private static Node node(Connection connection, SqlDialect dialect, String name, String liveName)
            throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        Map<Short, String> primaryKeyBySequence = new TreeMap<>();
        try (ResultSet rows = metadata.getPrimaryKeys(connection.getCatalog(), connection.getSchema(), liveName)) {
            while (rows.next()) {
                primaryKeyBySequence.put(rows.getShort("KEY_SEQ"), lower(rows.getString("COLUMN_NAME")));
            }
        }
        List<String> primaryKey = List.copyOf(primaryKeyBySequence.values());

        Set<String> nullable = new LinkedHashSet<>();
        for (DataTransferManifest.ColumnMeta column : DataTransferIntrospection.listColumns(connection, dialect, liveName)) {
            if (column.nullable()) {
                nullable.add(lower(column.name()));
            }
        }

        Map<String, String> parentByKey = new LinkedHashMap<>();
        Map<String, List<String>> columnsByKey = new LinkedHashMap<>();
        try (ResultSet rows = metadata.getImportedKeys(connection.getCatalog(), connection.getSchema(), liveName)) {
            while (rows.next()) {
                String parent = lower(rows.getString("PKTABLE_NAME"));
                String keyName = rows.getString("FK_NAME") + "->" + parent;
                parentByKey.put(keyName, parent);
                columnsByKey.computeIfAbsent(keyName, ignored -> new ArrayList<>())
                        .add(lower(rows.getString("FKCOLUMN_NAME")));
            }
        }
        List<Link> links = new ArrayList<>();
        parentByKey.forEach((keyName, parent) -> links.add(new Link(parent, columnsByKey.get(keyName).stream()
                .filter(column -> nullable.contains(column) && !primaryKey.contains(column))
                .toList())));
        return new Node(name, links, primaryKey);
    }

    private static String lower(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}
