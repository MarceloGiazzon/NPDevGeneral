package com.finalexec.db;

import com.npdev.kernel.storage.sql.SqlDialect;
import com.npdev.kernel.storage.sql.SqlDialects;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * A minimal, self-contained CSV reader/writer -- no new dependency for a format this narrow (one
 * file per table, always UTF-8, always comma-delimited; as in RFC4180 a quoted field may spread a
 * record over several lines). {@code null} and an empty string ARE distinguishable on
 * round-trip: a bare, unquoted empty field is {@code null}; an explicitly quoted empty field
 * ({@code ""}) is an empty string. Without this, a NOT NULL text column that legitimately holds ''
 * (e.g. Flyway's own {@code flyway_schema_history.script} baseline row) re-imports as SQL NULL and
 * fails that column's NOT NULL constraint -- reproduced live 2026-09-24 against a running app.
 *
 * <p>Every value round-trips through {@link Object#toString()} on export and a small
 * {@code dataType}-driven parse on import, rather than a blind {@link PreparedStatement#setObject}
 * with the raw string: H2 accepts a plain string for most column types, but the Postgres driver
 * rejects it outright for non-text columns ("column is of type integer but expression is of type
 * character varying"), which a cross-engine CSV import must not assume away.
 */
final class CsvRowSerializer implements RowSerializer {

    @Override
    public String format() {
        return "csv";
    }

    @Override
    public long exportTable(Connection connection, String table, List<DataTransferManifest.ColumnMeta> columns, Path outFile)
            throws SQLException, IOException {
        SqlDialect dialect = SqlDialects.forConnection(connection);
        long written = 0;
        String columnList = columns.stream()
                .map(column -> SchemaLifecycleExecutor.quotedIdentifier(column.name()))
                .collect(Collectors.joining(", "));
        String sql = "SELECT " + columnList + " FROM " + SchemaLifecycleExecutor.quotedIdentifier(table);
        if (outFile.getParent() != null) {
            Files.createDirectories(outFile.getParent());
        }
        try (PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet resultSet = statement.executeQuery();
                BufferedWriter writer = Files.newBufferedWriter(outFile, StandardCharsets.UTF_8)) {
            writer.write(columns.stream().map(column -> csvCell(column.name())).collect(Collectors.joining(",")));
            writer.write("\n");
            while (resultSet.next()) {
                List<String> cells = new ArrayList<>(columns.size());
                for (int index = 0; index < columns.size(); index++) {
                    DataTransferManifest.ColumnMeta column = columns.get(index);
                    Object value = TransferValueText.read(resultSet, index + 1,
                            dialect.isJsonColumnType(column.dataType()));
                    cells.add(csvCell(TransferValueText.text(value)));
                }
                writer.write(String.join(",", cells));
                writer.write("\n");
                written++;
            }
        }
        return written;
    }

    /** The columns of one row that could not be written with it, because the row they point at was not there yet. */
    record LaterLink(String sql, List<String> cells, List<String> dataTypes) {
    }

    @Override
    public long importTable(Connection connection, String table, List<DataTransferManifest.ColumnMeta> sourceColumns, Path inFile)
            throws SQLException, IOException {
        return importTable(connection, table, sourceColumns, inFile, List.of(), List.of(), new ArrayList<>());
    }

    /**
     * As above, but the {@code deferred} columns are inserted empty and each value they held is added to
     * {@code later}, for {@link #applyLater} once every table is in (see {@link ForeignKeyOrder}).
     */
    long importTable(Connection connection, String table, List<DataTransferManifest.ColumnMeta> sourceColumns, Path inFile,
            List<String> deferred, List<String> keyColumns, List<LaterLink> later)
            throws SQLException, IOException {
        SqlDialect targetDialect = SqlDialects.forConnection(connection);
        String columnList = sourceColumns.stream()
                .map(column -> SchemaLifecycleExecutor.quotedIdentifier(column.name()))
                .collect(Collectors.joining(", "));
        String placeholders = sourceColumns.stream().map(column -> "?").collect(Collectors.joining(", "));
        String sql = "INSERT INTO " + SchemaLifecycleExecutor.quotedIdentifier(table)
                + " (" + columnList + ") VALUES (" + placeholders + ")";
        List<Integer> deferredAt = positions(sourceColumns, deferred);
        List<Integer> keyAt = positions(sourceColumns, keyColumns);
        if (keyAt.size() != keyColumns.size() || keyAt.isEmpty()) {
            deferredAt = List.of();
        }
        long inserted = 0;
        try (BufferedReader reader = Files.newBufferedReader(inFile, StandardCharsets.UTF_8);
                PreparedStatement statement = connection.prepareStatement(sql)) {
            String headerLine = readRecord(reader);
            if (headerLine == null) {
                return 0;
            }
            String line;
            while ((line = readRecord(reader)) != null) {
                // With one column an empty line IS a row: its only value is empty.
                if (line.isEmpty() && sourceColumns.size() != 1) {
                    continue;
                }
                List<String> cells = wholeRow(line, sourceColumns.size(), inFile, inserted + 1);
                List<Integer> held = new ArrayList<>();
                for (int index = 0; index < sourceColumns.size(); index++) {
                    String cell = cells.get(index);
                    if (cell != null && deferredAt.contains(index)) {
                        held.add(index);
                        cell = null;
                    }
                    bindCell(statement, index + 1, cell, sourceColumns.get(index).dataType(), targetDialect, connection);
                }
                statement.executeUpdate();
                inserted++;
                if (!held.isEmpty()) {
                    later.add(laterLink(table, sourceColumns, cells, held, keyAt));
                }
            }
        }
        return inserted;
    }

    void applyLater(Connection connection, List<LaterLink> links) throws SQLException {
        SqlDialect targetDialect = SqlDialects.forConnection(connection);
        for (LaterLink link : links) {
            try (PreparedStatement statement = connection.prepareStatement(link.sql())) {
                for (int index = 0; index < link.cells().size(); index++) {
                    bindCell(statement, index + 1, link.cells().get(index), link.dataTypes().get(index),
                            targetDialect, connection);
                }
                statement.executeUpdate();
            }
        }
    }

    /**
     * The counters behind auto-numbered fields. A target that has booted may already hold a counter, so the
     * higher value wins: a number that was given out before the backup is never given out again.
     */
    long mergeCounters(Connection connection, String table, List<DataTransferManifest.ColumnMeta> sourceColumns,
            Path inFile) throws SQLException, IOException {
        List<Integer> at = positions(sourceColumns, List.of("scope_key", "current_value"));
        if (at.size() != 2) {
            return importTable(connection, table, sourceColumns, inFile);
        }
        int scopeAt = at.get(0);
        int valueAt = at.get(1);
        String quotedTable = SchemaLifecycleExecutor.quotedIdentifier(table);
        String columnList = sourceColumns.stream()
                .map(column -> SchemaLifecycleExecutor.quotedIdentifier(column.name()))
                .collect(Collectors.joining(", "));
        String placeholders = sourceColumns.stream().map(column -> "?").collect(Collectors.joining(", "));
        SqlDialect targetDialect = SqlDialects.forConnection(connection);
        long merged = 0;
        try (BufferedReader reader = Files.newBufferedReader(inFile, StandardCharsets.UTF_8);
                PreparedStatement read = connection.prepareStatement(
                        "SELECT current_value FROM " + quotedTable + " WHERE scope_key = ?");
                PreparedStatement raise = connection.prepareStatement(
                        "UPDATE " + quotedTable + " SET current_value = ? WHERE scope_key = ?");
                PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO " + quotedTable + " (" + columnList + ") VALUES (" + placeholders + ")")) {
            if (readRecord(reader) == null) {
                return 0;
            }
            String line;
            while ((line = readRecord(reader)) != null) {
                if (line.isEmpty()) {
                    continue;
                }
                List<String> cells = wholeRow(line, sourceColumns.size(), inFile, merged + 1);
                long wanted = Long.parseLong(cells.get(valueAt));
                read.setString(1, cells.get(scopeAt));
                Long present = null;
                try (ResultSet resultSet = read.executeQuery()) {
                    if (resultSet.next()) {
                        present = resultSet.getLong(1);
                    }
                }
                if (present == null) {
                    for (int index = 0; index < sourceColumns.size(); index++) {
                        bindCell(insert, index + 1, cells.get(index), sourceColumns.get(index).dataType(),
                                targetDialect, connection);
                    }
                    insert.executeUpdate();
                } else if (present < wanted) {
                    raise.setLong(1, wanted);
                    raise.setString(2, cells.get(scopeAt));
                    raise.executeUpdate();
                }
                merged++;
            }
        }
        return merged;
    }

    private static LaterLink laterLink(String table, List<DataTransferManifest.ColumnMeta> columns, List<String> cells,
            List<Integer> held, List<Integer> keyAt) {
        String set = held.stream().map(index -> SchemaLifecycleExecutor.quotedIdentifier(columns.get(index).name()) + " = ?")
                .collect(Collectors.joining(", "));
        String where = keyAt.stream().map(index -> SchemaLifecycleExecutor.quotedIdentifier(columns.get(index).name()) + " = ?")
                .collect(Collectors.joining(" AND "));
        List<String> values = new ArrayList<>();
        List<String> types = new ArrayList<>();
        for (List<Integer> group : List.of(held, keyAt)) {
            for (int index : group) {
                values.add(index < cells.size() ? cells.get(index) : null);
                types.add(columns.get(index).dataType());
            }
        }
        return new LaterLink("UPDATE " + SchemaLifecycleExecutor.quotedIdentifier(table) + " SET " + set
                + " WHERE " + where, values, types);
    }

    /** Where each wanted column (in the order wanted) sits among {@code columns}; absent ones are left out. */
    private static List<Integer> positions(List<DataTransferManifest.ColumnMeta> columns, List<String> wanted) {
        List<Integer> found = new ArrayList<>();
        for (String name : wanted) {
            for (int index = 0; index < columns.size(); index++) {
                if (columns.get(index).name().equalsIgnoreCase(name)) {
                    found.add(index);
                    break;
                }
            }
        }
        return found;
    }

    /**
     * The cells of one row, refused unless there is one for every column: a file that was cut short would otherwise
     * bring its last row back with the missing values silently empty.
     */
    private static List<String> wholeRow(String line, int columns, Path file, long row) throws IOException {
        List<String> cells = parseCsvLine(line);
        if (cells.size() != columns) {
            throw new IOException("row " + row + " of " + file.getFileName() + " has " + cells.size()
                    + " value(s) where the table has " + columns + " column(s) -- the file is damaged or was cut");
        }
        return cells;
    }

    /** One record, which a quoted field may spread over several lines. Null at the end of the file. */
    static String readRecord(java.io.Reader reader) throws IOException {
        StringBuilder record = new StringBuilder();
        boolean inQuotes = false;
        int c;
        while ((c = reader.read()) != -1) {
            if (c == '\n' && !inQuotes) {
                int last = record.length() - 1;
                if (last >= 0 && record.charAt(last) == '\r') {
                    record.setLength(last);
                }
                return record.toString();
            }
            if (c == '"') {
                inQuotes = !inQuotes;
            }
            record.append((char) c);
        }
        return record.length() == 0 ? null : record.toString();
    }

    private void bindCell(PreparedStatement statement, int index, String cell, String dataType, SqlDialect targetDialect,
            Connection connection) throws SQLException {
        if (cell == null) {
            // Untyped: PostgreSQL refuses a NULL announced as varchar for a number, date or uuid column.
            statement.setNull(index, Types.NULL);
            return;
        }
        if (targetDialect.isJsonColumnType(dataType)) {
            bindJson(statement, index, cell, targetDialect, connection);
            return;
        }
        String type = dataType == null ? "" : dataType.toUpperCase(Locale.ROOT);
        if (type.equals("UUID")) {
            statement.setObject(index, UUID.fromString(cell));
        } else if (type.contains("INT")) {
            statement.setObject(index, Long.parseLong(cell));
        } else if (type.contains("NUMERIC") || type.contains("DECIMAL")) {
            statement.setObject(index, new BigDecimal(cell));
        } else if (type.contains("DOUBLE") || type.contains("FLOAT") || type.contains("REAL")) {
            statement.setObject(index, Double.parseDouble(cell));
        } else if (type.contains("BOOL")) {
            statement.setObject(index, "1".equals(cell) || Boolean.parseBoolean(cell));
        } else if (type.contains("TIMESTAMP")) {
            statement.setObject(index, timestampValue(cell));
        } else if (type.contains("DATE")) {
            statement.setObject(index, java.sql.Date.valueOf(cell));
        } else {
            statement.setObject(index, cell);
        }
    }

    /**
     * exportTable writes {@code String.valueOf(getObject())}: a TIMESTAMP WITH TIME ZONE comes out
     * as {@code OffsetDateTime.toString()} ("2026-10-01T07:00-03:00") and a plain TIMESTAMP as
     * {@code LocalDateTime.toString()} on H2/Postgres drivers that return java.time types. Accept
     * those ISO forms first, then JDBC's "yyyy-mm-dd hh:mm:ss[.f]" from drivers that return
     * java.sql.Timestamp -- whatever export wrote, import must read back.
     */
    static Object timestampValue(String cell) {
        try {
            return java.time.OffsetDateTime.parse(cell);
        } catch (java.time.format.DateTimeParseException notOffset) {
            // fall through
        }
        try {
            return java.time.LocalDateTime.parse(cell);
        } catch (java.time.format.DateTimeParseException notLocal) {
            // fall through
        }
        return Timestamp.valueOf(cell);
    }

    private void bindJson(PreparedStatement statement, int index, String cell, SqlDialect targetDialect, Connection connection)
            throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName();
        if ("postgresql".equalsIgnoreCase(product)) {
            org.postgresql.util.PGobject jsonValue = new org.postgresql.util.PGobject();
            jsonValue.setType(targetDialect.jsonColumnType());
            jsonValue.setValue(cell);
            statement.setObject(index, jsonValue);
        } else if ("h2".equalsIgnoreCase(product)) {
            // A String bound to H2's JSON type is stored as one quoted JSON string; bytes are read as the document.
            statement.setBytes(index, cell.getBytes(StandardCharsets.UTF_8));
        } else {
            statement.setObject(index, cell);
        }
    }

    private static String csvCell(String value) {
        if (value == null) {
            return "";
        }
        if (value.isEmpty()) {
            return "\"\"";
        }
        boolean needsQuoting = value.contains(",") || value.contains("\"") || value.contains("\n") || value.contains("\r");
        if (!needsQuoting) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    /** A cell's value is {@code null} (SQL NULL) unless it was quoted -- {@code ""} is the only way
     *  to write an explicit empty string, so an unquoted empty field between commas is NULL. */
    private static List<String> parseCsvLine(String line) {
        List<String> cells = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        current.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    current.append(c);
                }
            } else if (c == '"') {
                inQuotes = true;
                quoted = true;
            } else if (c == ',') {
                cells.add(quoted || current.length() > 0 ? current.toString() : null);
                current.setLength(0);
                quoted = false;
            } else {
                current.append(c);
            }
        }
        cells.add(quoted || current.length() > 0 ? current.toString() : null);
        return cells;
    }
}
