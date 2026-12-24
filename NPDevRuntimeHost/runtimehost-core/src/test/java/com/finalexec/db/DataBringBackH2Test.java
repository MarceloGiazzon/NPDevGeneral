package com.finalexec.db;

import com.npdev.kernel.storage.sql.H2Dialect;
import com.npdev.kernel.storage.sql.SqlDialects;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * "Back up" then "bring back" on an empty copy of the same database, with the URL settings a generated app
 * uses and the rows an ordinary app holds: text over several lines, links that sort before their target,
 * tables that link to themselves or to each other, documents and auto-numbering counters. Every case is
 * run for both file formats, and a second bring-back must change nothing.
 */
class DataBringBackH2Test {

    private static final List<String> FORMATS = List.of("csv", "sql-insert");

    @TempDir
    Path work;

    private int database;

    @BeforeEach
    void setUp() {
        SqlDialects.setActive(H2Dialect.INSTANCE);
    }

    @Test
    void textOverSeveralLinesWithQuotesSeparatorsAndEmptyVersusNoValueComesBackExactly() throws Exception {
        List<String> schema = List.of("CREATE TABLE notes (id INT PRIMARY KEY, body VARCHAR(500), title VARCHAR(50) NOT NULL)");
        List<String> texts = new ArrayList<>(List.of(
                "Line one\r\nLine \"two\", end", "first\nsecond;\nthird", "a,b;c\"d'e''f", "-- not a comment\n;",
                "ends with a newline\n", "Jo\u00e3o \u20ac \ud83d\ude00", "NULL", ""));
        texts.add(null);
        roundTrip("notes", schema, connection -> {
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO notes VALUES (?, ?, ?)")) {
                for (int i = 0; i < texts.size(); i++) {
                    insert.setInt(1, i + 1);
                    insert.setString(2, texts.get(i));
                    insert.setString(3, i == 0 ? "" : "t");
                    insert.executeUpdate();
                }
            }
        }, List.of("notes"));
    }

    @Test
    void aChildTableThatSortsBeforeItsParentComesBack() throws Exception {
        List<String> schema = List.of(
                "CREATE TABLE zones (id INT PRIMARY KEY, name VARCHAR(20))",
                "CREATE TABLE appointments (id INT PRIMARY KEY, zone_id INT NOT NULL REFERENCES zones(id))");
        roundTrip("child", schema, connection -> run(connection,
                "INSERT INTO zones VALUES (1, 'north')",
                "INSERT INTO appointments VALUES (10, 1)"), List.of("zones", "appointments"));
    }

    @Test
    void aTableThatLinksToItselfComesBackWhateverTheRowOrder() throws Exception {
        List<String> schema = List.of(
                "CREATE TABLE categories (id INT PRIMARY KEY, parent_id INT REFERENCES categories(id), name VARCHAR(20))");
        // Each child has a lower id than its parent, so it is read and written before it.
        roundTrip("self", schema, connection -> run(connection,
                "INSERT INTO categories VALUES (9, NULL, 'root')",
                "INSERT INTO categories VALUES (5, 9, 'middle')",
                "INSERT INTO categories VALUES (1, 5, 'leaf')",
                "INSERT INTO categories VALUES (3, 3, 'its own parent')",
                "INSERT INTO categories VALUES (2, NULL, 'ring a')",
                "INSERT INTO categories VALUES (4, 2, 'ring b')",
                "UPDATE categories SET parent_id = 4 WHERE id = 2"), List.of("categories"));
    }

    @Test
    void twoTablesThatLinkToEachOtherComeBack() throws Exception {
        List<String> schema = List.of(
                "CREATE TABLE departments (id INT PRIMARY KEY, manager_id INT, name VARCHAR(20))",
                "CREATE TABLE employees (id INT PRIMARY KEY, department_id INT NOT NULL REFERENCES departments(id))",
                "ALTER TABLE departments ADD CONSTRAINT fk_manager FOREIGN KEY (manager_id) REFERENCES employees(id)");
        roundTrip("cycle", schema, connection -> run(connection,
                "INSERT INTO departments VALUES (1, NULL, 'sales')",
                "INSERT INTO employees VALUES (7, 1)",
                "UPDATE departments SET manager_id = 7 WHERE id = 1"), List.of("departments", "employees"));
    }

    @Test
    void fieldsAndTablesNamedAfterSqlWordsComeBack() throws Exception {
        // A model is free to call a field "day", "value" or "end"; the generated columns are quoted.
        List<String> schema = List.of("CREATE TABLE \"order\" (id INT PRIMARY KEY, \"day\" DATE, \"value\" VARCHAR(9),"
                + " \"end\" INT REFERENCES \"order\"(id))");
        roundTrip("words", schema, connection -> run(connection,
                "INSERT INTO \"order\" VALUES (2, DATE '2026-12-24', 'b', NULL)",
                "INSERT INTO \"order\" VALUES (1, NULL, 'a', 2)"), List.of("\"order\""));
    }

    @Test
    void aDocumentColumnComesBackAsTheSameDocumentNotAsQuotedText() throws Exception {
        List<String> schema = List.of("CREATE TABLE cards (id INT PRIMARY KEY, extra JSON)");
        roundTrip("json", schema, connection -> run(connection,
                "INSERT INTO cards VALUES (1, JSON '{\"tags\":[\"a\",\"b;c\"],\"note\":\"x\\ny\"}')",
                "INSERT INTO cards VALUES (2, JSON '[]')",
                "INSERT INTO cards VALUES (3, NULL)"), List.of("cards"));
    }

    @Test
    void autoNumberingCountersComeBackAndNeverGoDown() throws Exception {
        List<String> schema = List.of(
                "CREATE TABLE invoices (id INT PRIMARY KEY, number VARCHAR(20) UNIQUE)",
                "CREATE TABLE npdev_sequence_counter (scope_key VARCHAR(100) PRIMARY KEY, current_value BIGINT NOT NULL,"
                        + " created_at TIMESTAMP NOT NULL)");
        for (String format : FORMATS) {
            String source = database("counterSource");
            execute(source, schema);
            execute(source, List.of("INSERT INTO invoices VALUES (1, 'INV-7')",
                    "INSERT INTO npdev_sequence_counter VALUES ('invoice', 7, TIMESTAMP '2026-01-02 03:04:05')"));
            Path copy = export(source, format, "counters-" + format, "business");

            String empty = database("counterEmpty");
            execute(empty, schema);
            importInto(empty, copy, format);
            assertEquals(List.of(List.of("invoice", "7")), rows(empty, "npdev_sequence_counter").stream()
                    .map(row -> row.subList(0, 2)).toList(), format);

            // A booted app may hold a lower counter already (its own start-up records): the copy wins.
            String behind = database("counterBehind");
            execute(behind, schema);
            execute(behind, List.of(
                    "INSERT INTO npdev_sequence_counter VALUES ('invoice', 2, TIMESTAMP '2026-02-02 00:00:00')"));
            importInto(behind, copy, format);
            assertEquals("7", rows(behind, "npdev_sequence_counter").get(0).get(1), format);
        }
        String source = database("counterKeep");
        execute(source, schema);
        execute(source, List.of(
                "INSERT INTO npdev_sequence_counter VALUES ('invoice', 7, TIMESTAMP '2026-01-02 03:04:05')"));
        Path copy = export(source, "csv", "counters-keep", "business");
        String ahead = database("counterAhead");
        execute(ahead, schema);
        execute(ahead, List.of("INSERT INTO npdev_sequence_counter VALUES ('invoice', 40, TIMESTAMP '2026-02-02 00:00:00')"));
        importInto(ahead, copy, "csv");
        assertEquals("40", rows(ahead, "npdev_sequence_counter").get(0).get(1));
    }

    @Test
    void oneTableThatNeedsForceStopsEveryTableSoNothingIsHalfRestored() throws Exception {
        String source = database("forceSource");
        execute(source, List.of("CREATE TABLE a_kept (id INT PRIMARY KEY)", "CREATE TABLE b_grown (id INT PRIMARY KEY)",
                "INSERT INTO a_kept VALUES (1)", "INSERT INTO b_grown VALUES (2)"));
        Path copy = export(source, "csv", "force", "all");
        String target = database("forceTarget");
        execute(target, List.of("CREATE TABLE a_kept (id INT PRIMARY KEY)",
                "CREATE TABLE b_grown (id INT PRIMARY KEY, added VARCHAR(5))"));

        String output = runImport(target, copy, "csv", false);
        assertTrue(output.contains("SKIPPED"), output);
        assertEquals(List.of(), rows(target, "a_kept"), output);

        String forced = runImport(target, copy, "csv", true);
        assertEquals(1, rows(target, "a_kept").size(), forced);
        assertEquals(1, rows(target, "b_grown").size(), forced);
    }

    @Test
    void aSqlScriptThatFailsPartWayLeavesNothingBehind() throws Exception {
        String source = database("partSource");
        List<String> schema = List.of("CREATE TABLE a_first (id INT PRIMARY KEY)", "CREATE TABLE b_second (id INT PRIMARY KEY)");
        execute(source, schema);
        execute(source, List.of("INSERT INTO a_first VALUES (1)", "INSERT INTO b_second VALUES (2)"));
        Path copy = export(source, "sql-insert", "part", "all");
        String target = database("partTarget");
        execute(target, schema);
        execute(target, List.of("INSERT INTO b_second VALUES (2)"));

        runImport(target, copy, "sql-insert", false);

        assertEquals(List.of(), rows(target, "a_first"));
    }

    @Test
    void aCutOrShortenedCsvFileIsRefusedNotHalfRestored() throws Exception {
        String source = database("cutSource");
        List<String> schema = List.of("CREATE TABLE a_first (id INT PRIMARY KEY)",
                "CREATE TABLE b_second (id INT PRIMARY KEY, name VARCHAR(20))");
        execute(source, schema);
        execute(source, List.of("INSERT INTO a_first VALUES (1)",
                "INSERT INTO b_second VALUES (2, 'two')", "INSERT INTO b_second VALUES (3, 'three')"));
        Path copy = export(source, "csv", "cut", "all");
        Path file = copy.resolve("b_second.csv");
        String whole = Files.readString(file, StandardCharsets.UTF_8);
        String target = database("cutTarget");
        execute(target, schema);

        // Cut inside the last row: it must not come back with the missing cell silently empty.
        Files.writeString(file, whole.substring(0, whole.lastIndexOf(",three")), StandardCharsets.UTF_8);
        String inside = runImport(target, copy, "csv", false);
        assertEquals(List.of(), rows(target, "a_first"), inside);
        assertEquals(List.of(), rows(target, "b_second"), inside);

        // Cut between rows: fewer rows than the export counted.
        Files.writeString(file, whole.substring(0, whole.lastIndexOf("3,three")), StandardCharsets.UTF_8);
        String between = runImport(target, copy, "csv", false);
        assertEquals(List.of(), rows(target, "a_first"), between);
        assertEquals(List.of(), rows(target, "b_second"), between);

        // A person who took rows out on purpose says so.
        String forced = runImport(target, copy, "csv", true);
        assertEquals(1, rows(target, "a_first").size(), forced);
        assertEquals(1, rows(target, "b_second").size(), forced);
    }

    @Test
    void aSqlScriptCutBetweenTwoStatementsIsRefused() throws Exception {
        String source = database("cutSqlSource");
        List<String> schema = List.of("CREATE TABLE a_first (id INT PRIMARY KEY)", "CREATE TABLE b_second (id INT PRIMARY KEY)");
        execute(source, schema);
        execute(source, List.of("INSERT INTO a_first VALUES (1)",
                "INSERT INTO b_second VALUES (2)", "INSERT INTO b_second VALUES (3)"));
        Path copy = export(source, "sql-insert", "cutSql", "all");
        Path file = copy.resolve("b_second.sql");
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        Files.write(file, lines.subList(0, lines.size() - 1), StandardCharsets.UTF_8);
        String target = database("cutSqlTarget");
        execute(target, schema);

        ByteArrayOutputStream said = new ByteArrayOutputStream();
        int exit = runImport(target, copy, "sql-insert", false, said);
        assertEquals(ImportMain.EXIT_NEEDS_ATTENTION, exit, said.toString(StandardCharsets.UTF_8));
        assertEquals(List.of(), rows(target, "a_first"), said.toString(StandardCharsets.UTF_8));
        assertEquals(List.of(), rows(target, "b_second"), said.toString(StandardCharsets.UTF_8));

        String forced = runImport(target, copy, "sql-insert", true);
        assertEquals(1, rows(target, "a_first").size(), forced);
        assertEquals(1, rows(target, "b_second").size(), forced);
    }

    @Test
    void aScriptWrittenFromMySqlIsNotRunOnAnotherEngine() throws Exception {
        String source = database("mysqlSource");
        List<String> schema = List.of("CREATE TABLE a_first (id INT PRIMARY KEY)");
        execute(source, schema);
        execute(source, List.of("INSERT INTO a_first VALUES (1)"));
        Path copy = export(source, "sql-insert", "fromMySql", "all");
        Path manifest = copy.resolve(DataTransferManifest.FILE_NAME);
        String written = Files.readString(manifest, StandardCharsets.UTF_8);
        String fromMySql = written.replace("jdbc:h2:", "jdbc:mysql:");
        assertTrue(!fromMySql.equals(written), written);
        Files.writeString(manifest, fromMySql, StandardCharsets.UTF_8);
        String target = database("mysqlTarget");
        execute(target, schema);

        ByteArrayOutputStream said = new ByteArrayOutputStream();
        int exit = runImport(target, copy, "sql-insert", true, said);

        assertEquals(ImportMain.EXIT_NEEDS_ATTENTION, exit, said.toString(StandardCharsets.UTF_8));
        assertEquals(List.of(), rows(target, "a_first"), said.toString(StandardCharsets.UTF_8));
    }

    private interface Filling {
        void fill(Connection connection) throws SQLException;
    }

    private void roundTrip(String name, List<String> schema, Filling filling, List<String> tables) throws Exception {
        for (String format : FORMATS) {
            String source = database(name + "Source");
            execute(source, schema);
            try (Connection connection = DriverManager.getConnection(source)) {
                filling.fill(connection);
            }
            Path copy = export(source, format, name + "-" + format, "all");
            Map<String, List<List<String>>> wanted = contents(source, tables);

            String target = database(name + "Target");
            execute(target, schema);
            String output = importInto(target, copy, format);
            assertEquals(wanted, contents(target, tables), format + ": " + output);

            ByteArrayOutputStream said = new ByteArrayOutputStream();
            int again = runImport(target, copy, format, false, said);
            assertEquals(ImportMain.EXIT_NEEDS_ATTENTION, again, format + " a second time: " + said);
            assertEquals(wanted, contents(target, tables), format + " a second time: " + said);
        }
    }

    private String database(String name) {
        return "jdbc:h2:mem:bring" + name + System.nanoTime() + (database++)
                + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE";
    }

    private Path export(String url, String format, String folder, String scope) {
        Path copy = work.resolve(folder);
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        PrintStream print = new PrintStream(said, true, StandardCharsets.UTF_8);
        int exit = ExportMain.run(
                new String[] {"--url", url, "--out", copy.toString(), "--scope", scope, "--format", format}, print, print);
        assertEquals(ExportMain.EXIT_OK, exit, said.toString(StandardCharsets.UTF_8));
        return copy;
    }

    private String importInto(String url, Path copy, String format) {
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        int exit = runImport(url, copy, format, false, said);
        assertEquals(ImportMain.EXIT_OK, exit, format + ": " + said.toString(StandardCharsets.UTF_8));
        return said.toString(StandardCharsets.UTF_8);
    }

    private String runImport(String url, Path copy, String format, boolean force) {
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        runImport(url, copy, format, force, said);
        return said.toString(StandardCharsets.UTF_8);
    }

    private int runImport(String url, Path copy, String format, boolean force, ByteArrayOutputStream said) {
        List<String> args = new ArrayList<>(List.of("--url", url, "--in", copy.toString(), "--format", format, "--apply"));
        if (force) {
            args.add("--force");
        }
        PrintStream print = new PrintStream(said, true, StandardCharsets.UTF_8);
        return ImportMain.run(args.toArray(new String[0]), print, print);
    }

    private static void execute(String url, List<String> statements) throws SQLException {
        try (Connection connection = DriverManager.getConnection(url)) {
            run(connection, statements.toArray(new String[0]));
        }
    }

    private static void run(Connection connection, String... statements) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private static Map<String, List<List<String>>> contents(String url, List<String> tables)
            throws SQLException, IOException {
        Map<String, List<List<String>>> found = new LinkedHashMap<>();
        for (String table : tables) {
            found.put(table, rows(url, table));
        }
        return found;
    }

    private static List<List<String>> rows(String url, String table) throws SQLException {
        List<List<String>> rows = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection(url);
                Statement statement = connection.createStatement();
                ResultSet found = statement.executeQuery("SELECT * FROM " + table + " ORDER BY 1")) {
            while (found.next()) {
                List<String> row = new ArrayList<>();
                for (int column = 1; column <= found.getMetaData().getColumnCount(); column++) {
                    row.add(found.getString(column));
                }
                rows.add(row);
            }
        }
        return rows;
    }
}
