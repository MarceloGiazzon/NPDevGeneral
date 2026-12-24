package com.finalexec.db;

import com.npdev.kernel.dbschema.NpdevSequenceCounterTable;
import com.npdev.kernel.storage.sql.SqlDialect;
import com.npdev.kernel.storage.sql.SqlDialects;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * The human-readable dump/restore format: one {@code INSERT INTO ... VALUES (...);} statement per
 * row, one file per table -- a literal SQL script rather than typed data, so importing it needs no
 * structure check ({@link ImportMain} skips one entirely for this format): the target engine's own
 * parser is the only thing that decides whether a statement is valid.
 *
 * <p>A statement ends at a {@code ;} outside quotes, so a value may span lines. A link that could not be
 * written with its row (see {@link ForeignKeyOrder}) is an {@code UPDATE} in {@link #LATER_FILE}, run
 * after every table. {@link ImportMain} runs the whole set in one transaction; a failure is reported with
 * the file and statement number, never silently swallowed.
 */
final class SqlInsertRowSerializer implements RowSerializer {

    /** Run last. A hyphen cannot appear in a table name NPDev creates, so this never shadows a table's file. */
    static final String LATER_FILE = "after-all-tables.sql";

    @Override
    public String format() {
        return "sql-insert";
    }

    @Override
    public long exportTable(Connection connection, String table, List<DataTransferManifest.ColumnMeta> columns, Path outFile)
            throws SQLException, IOException {
        return exportTable(connection, table, columns, outFile, List.of(), List.of(), Writer.nullWriter());
    }

    /** As above, writing each {@code deferred} column as NULL and its real value to {@code later}. */
    long exportTable(Connection connection, String table, List<DataTransferManifest.ColumnMeta> columns, Path outFile,
            List<String> deferred, List<String> keyColumns, Writer later) throws SQLException, IOException {
        SqlDialect dialect = SqlDialects.forConnection(connection);
        long written = 0;
        String columnList = columns.stream()
                .map(column -> SchemaLifecycleExecutor.quotedIdentifier(column.name()))
                .collect(Collectors.joining(", "));
        String quotedTable = SchemaLifecycleExecutor.quotedIdentifier(table);
        String sql = "SELECT " + columnList + " FROM " + quotedTable;
        if (outFile.getParent() != null) {
            Files.createDirectories(outFile.getParent());
        }
        boolean counters = NpdevSequenceCounterTable.NAME.equalsIgnoreCase(table);
        try (PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet resultSet = statement.executeQuery();
                BufferedWriter writer = Files.newBufferedWriter(outFile, StandardCharsets.UTF_8)) {
            while (resultSet.next()) {
                written++;
                if (counters) {
                    writeCounter(writer, quotedTable, columnList, columns, resultSet, dialect);
                    continue;
                }
                StringBuilder values = new StringBuilder();
                List<String> set = new ArrayList<>();
                List<String> where = new ArrayList<>();
                for (int index = 0; index < columns.size(); index++) {
                    DataTransferManifest.ColumnMeta column = columns.get(index);
                    boolean json = dialect.isJsonColumnType(column.dataType());
                    String literal = sqlLiteral(TransferValueText.read(resultSet, index + 1, json), dialect.name(), json);
                    String name = column.name().toLowerCase(Locale.ROOT);
                    String assignment = SchemaLifecycleExecutor.quotedIdentifier(column.name()) + " = " + literal;
                    if (keyColumns.contains(name)) {
                        where.add(assignment);
                    }
                    if (deferred.contains(name) && !"NULL".equals(literal)) {
                        set.add(assignment);
                        literal = "NULL";
                    }
                    if (index > 0) {
                        values.append(", ");
                    }
                    values.append(literal);
                }
                writer.write("INSERT INTO " + quotedTable + " (" + columnList + ") VALUES (" + values + ");");
                writer.write("\n");
                if (!set.isEmpty()) {
                    later.write("UPDATE " + quotedTable + " SET " + String.join(", ", set)
                            + " WHERE " + String.join(" AND ", where) + ";\n");
                }
            }
        }
        return written;
    }

    /**
     * An auto-numbering counter is raised when the target already holds it lower and added when it does
     * not hold it: a target that has booted may have counters of its own, and no number is given out twice.
     */
    private static void writeCounter(Writer writer, String quotedTable, String columnList,
            List<DataTransferManifest.ColumnMeta> columns, ResultSet row, SqlDialect dialect)
            throws SQLException, IOException {
        List<String> literals = new ArrayList<>(columns.size());
        String key = null;
        String value = null;
        for (int index = 0; index < columns.size(); index++) {
            String literal = sqlLiteral(TransferValueText.read(row, index + 1, false), dialect.name(), false);
            literals.add(literal);
            if ("scope_key".equalsIgnoreCase(columns.get(index).name())) {
                key = literal;
            } else if ("current_value".equalsIgnoreCase(columns.get(index).name())) {
                value = literal;
            }
        }
        writer.write("UPDATE " + quotedTable + " SET current_value = " + value + " WHERE scope_key = " + key
                + " AND current_value < " + value + ";\n");
        // Selected from a one-row table: not every engine takes a WHERE on a SELECT that reads from nothing.
        writer.write("INSERT INTO " + quotedTable + " (" + columnList + ") SELECT " + String.join(", ", literals)
                + " FROM (SELECT 1 AS one) AS single_row"
                + " WHERE NOT EXISTS (SELECT 1 FROM " + quotedTable + " WHERE scope_key = " + key + ");\n");
    }

    /** Runs the file's statements on {@code connection}, in whatever transaction the caller has open. */
    @Override
    public long importTable(Connection connection, String table, List<DataTransferManifest.ColumnMeta> sourceColumns, Path inFile)
            throws SQLException, IOException {
        long executed = 0;
        try (BufferedReader reader = Files.newBufferedReader(inFile, StandardCharsets.UTF_8);
                Statement statement = connection.createStatement()) {
            String sql;
            while ((sql = readStatement(reader)) != null) {
                try {
                    statement.execute(sql);
                    executed++;
                } catch (SQLException failure) {
                    throw new SQLException("Statement " + (executed + 1) + " in " + inFile.getFileName()
                            + " failed: " + failure.getMessage(), failure);
                }
            }
        }
        return executed;
    }

    /**
     * The next statement, without its {@code ;}, or null at the end. A {@code ;}, a line break or
     * {@code --} inside quotes belongs to the value; outside them {@code --} starts a comment.
     */
    static String readStatement(Reader reader) throws IOException {
        StringBuilder statement = new StringBuilder();
        char quote = 0;
        int c;
        while ((c = reader.read()) != -1) {
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '\'' || c == '"') {
                quote = (char) c;
            } else if (c == ';') {
                if (!statement.toString().isBlank()) {
                    return statement.toString().strip();
                }
                statement.setLength(0);
                continue;
            } else if (c == '-' && statement.length() > 0 && statement.charAt(statement.length() - 1) == '-') {
                statement.setLength(statement.length() - 1);
                int skipped;
                do {
                    skipped = reader.read();
                } while (skipped != -1 && skipped != '\n');
                statement.append('\n');
                continue;
            }
            statement.append((char) c);
        }
        return statement.toString().isBlank() ? null : statement.toString().strip();
    }

    static String sqlLiteral(Object value, String engine, boolean json) {
        if (value == null) {
            return "NULL";
        }
        boolean sqlServer = "sqlserver".equals(engine);
        if (value instanceof Boolean flag) {
            // T-SQL has no TRUE/FALSE: the bare words are read as column names.
            return sqlServer ? (flag ? "1" : "0") : String.valueOf(flag);
        }
        if (value instanceof Number) {
            return String.valueOf(value);
        }
        String text = TransferValueText.text(value);
        if ("mysql".equals(engine)) {
            // MySQL reads a backslash inside quotes as an escape; doubled, it is the character itself.
            text = text.replace("\\", "\\\\");
        }
        String quoted = "'" + text.replace("'", "''") + "'";
        if (json && "h2".equals(engine)) {
            // Without the keyword H2 stores the text as one quoted JSON string.
            return "JSON " + quoted;
        }
        return sqlServer ? "N" + quoted : quoted;
    }
}
