package com.finalexec.db;

import com.npdev.kernel.storage.sql.H2Dialect;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SqlInsertScriptTest {

    @Test
    void aStatementEndsAtASemicolonOutsideQuotesAndCommentsAreLeftOut() throws IOException {
        StringReader script = new StringReader("-- made by hand; with a semicolon\n"
                + "INSERT INTO \"odd;name\" VALUES ('a;\r\nb -- c', 'it''s;');\n;\n"
                + "UPDATE t SET a = 5 - -1 -- trailing; note\n;\n"
                + "DELETE FROM t");
        List<String> statements = new ArrayList<>();
        String statement;
        while ((statement = SqlInsertRowSerializer.readStatement(script)) != null) {
            statements.add(statement);
        }

        assertEquals(List.of("INSERT INTO \"odd;name\" VALUES ('a;\r\nb -- c', 'it''s;')",
                "UPDATE t SET a = 5 - -1", "DELETE FROM t"), statements);
    }

    @Test
    void literalsAreSpelledForTheEngineTheyComeFrom() {
        assertEquals("TRUE", SqlInsertRowSerializer.sqlLiteral(true, "h2", false).toUpperCase(java.util.Locale.ROOT));
        assertEquals("1", SqlInsertRowSerializer.sqlLiteral(true, "sqlserver", false));
        assertEquals("N'it''s'", SqlInsertRowSerializer.sqlLiteral("it's", "sqlserver", false));
        assertEquals("'x'", SqlInsertRowSerializer.sqlLiteral("x", "postgres", true));
        assertEquals("JSON '[1]'", SqlInsertRowSerializer.sqlLiteral("[1]", "h2", true));
        assertEquals("NULL", SqlInsertRowSerializer.sqlLiteral(null, "h2", true));
        // MySQL reads a backslash inside quotes as an escape ("C:\new" would come back with a line break).
        assertEquals("'C:\\\\new'", SqlInsertRowSerializer.sqlLiteral("C:\\new", "mysql", false));
        assertEquals("'C:\\new'", SqlInsertRowSerializer.sqlLiteral("C:\\new", "h2", false));
    }

    @Test
    void anExportReadsOneMomentOfTheDatabaseWhileTheAppGoesOnWriting() throws SQLException {
        String url = "jdbc:h2:mem:oneMoment" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection app = DriverManager.getConnection(url);
                Connection export = DriverManager.getConnection(url);
                Connection control = DriverManager.getConnection(url);
                Statement write = app.createStatement()) {
            write.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            write.execute("INSERT INTO t VALUES (1)");
            control.setAutoCommit(false);
            ExportMain.readOneMoment(export, H2Dialect.INSTANCE);
            assertEquals(1, count(export));
            assertEquals(1, count(control));

            write.execute("INSERT INTO t VALUES (2)");

            assertEquals(2, count(control), "a plain transaction sees the new row, so this check can fail");
            assertEquals(1, count(export));
        }
    }

    private static int count(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet found = statement.executeQuery("SELECT COUNT(*) FROM t")) {
            found.next();
            return found.getInt(1);
        }
    }
}
