package com.npdev.kernel.storage.sql;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.Types;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** How each engine wants JSON text bound, and how it wants a guarded DDL script run. No server needed. */
class DialectBindingTest {

    private static final String JSON = "{\"name\":\"Marisól\"}";

    @Test
    void jsonBytesReachMySqlAndSqlServerAsText() {
        byte[] bytes = JSON.getBytes(StandardCharsets.UTF_8);
        // bound as bytes, MySQL refuses them for a JSON column and SQL Server converts them into other characters
        assertEquals(JSON, MySqlDialect.INSTANCE.bindableValue(bytes));
        assertEquals(JSON, SqlServerDialect.INSTANCE.bindableValue(bytes));
    }

    @Test
    void aTimestampReachesSqlServerSayingWhichInstantItIs() {
        // bound as a Timestamp, DATETIMEOFFSET keeps the JVM's local wall clock and calls it +00:00
        java.util.TimeZone before = java.util.TimeZone.getDefault();
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/Montevideo"));
        try {
            java.time.Instant instant = java.time.Instant.parse("2026-10-01T14:00:00Z");
            assertEquals(instant.atOffset(java.time.ZoneOffset.UTC),
                    SqlServerDialect.INSTANCE.bindableValue(java.sql.Timestamp.from(instant)));
        } finally {
            java.util.TimeZone.setDefault(before);
        }
    }

    @Test
    void jsonTextIsBoundAsEachEngineStoresItAsADocument() {
        // a plain String parameter is VARCHAR to PostgreSQL, which a jsonb column refuses
        assertEquals(new TypedBindValue(JSON, Types.OTHER), PostgresDialect.INSTANCE.bindableJson(JSON));
        // a plain String parameter is one JSON string to H2; the bytes are the document
        assertArrayEquals(JSON.getBytes(StandardCharsets.UTF_8), (byte[]) H2Dialect.INSTANCE.bindableJson(JSON));
        assertEquals(JSON, MySqlDialect.INSTANCE.bindableJson(JSON));
        assertEquals(JSON, SqlServerDialect.INSTANCE.bindableJson(JSON));
    }

    @Test
    void aMySqlGuardScriptIsRunOneStatementAtATime() {
        String script = MySqlDialect.INSTANCE.guardedCreateIndex("ix_t_a", "t", "CREATE INDEX ix_t_a ON t (a)");
        var statements = MySqlDialect.INSTANCE.statements(script);
        assertEquals(4, statements.size(), statements.toString());
        assertEquals("EXECUTE npdev_stmt", statements.get(2));

        String table = MySqlDialect.INSTANCE.guardedCreateTable("t", "CREATE TABLE t (a INTEGER)");
        assertEquals(java.util.List.of(table), MySqlDialect.INSTANCE.statements(table));
        String batch = SqlServerDialect.INSTANCE.guardedCreateIndex("ix_t_a", "t", "CREATE INDEX ix_t_a ON t (a)");
        assertEquals(java.util.List.of(batch), SqlServerDialect.INSTANCE.statements(batch));
    }
}
