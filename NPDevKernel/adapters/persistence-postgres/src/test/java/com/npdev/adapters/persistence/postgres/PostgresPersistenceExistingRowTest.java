package com.npdev.adapters.persistence.postgres;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.concepts.LiveConceptGatewaySemanticPolicy;
import com.npdev.kernel.ports.PersistenceCapabilityContract;
import com.npdev.kernel.ports.SequenceAllocator;
import com.npdev.kernel.storage.sql.H2Dialect;
import com.npdev.kernel.storage.sql.SqlDialect;
import com.npdev.kernel.storage.sql.SqlDialects;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a flow's save does when a row with its id is already there: a create that may only add never writes over it, and
 * a soft-deleted row is never changed unseen, by a create or by an update.
 */
class PostgresPersistenceExistingRowTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"existing.test","version":"1.0","concepts":[
              {"name":"Ticket","softDelete":true,"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"note","type":"string"},
                {"name":"status","type":"string"}],
               "lifecycle":{"statusField":"status",
                "states":[{"value":"NEW","label":"New","initial":true},{"value":"DONE","label":"Done","terminal":true}],
                "transitions":[{"from":"NEW","to":"DONE","event":"finish","actionLabel":"Finish"}]}}]}""";

    private SqlDialect previousDialect;
    private DataSource dataSource;
    private PostgresPersistenceCapabilityAdapter adapter;

    @BeforeEach
    void setUp() throws Exception {
        previousDialect = SqlDialects.active();
        SqlDialects.setActive(H2Dialect.INSTANCE);
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:existing" + System.nanoTime() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        dataSource = h2;
        execute("CREATE TABLE tickets (id VARCHAR(64) PRIMARY KEY, note VARCHAR(200), status VARCHAR(32),"
                + " tenant_id VARCHAR(64), deleted_at TIMESTAMP WITH TIME ZONE)");
        execute("INSERT INTO tickets VALUES ('live', 'original', 'NEW', 'a', NULL),"
                + " ('gone', 'original', 'NEW', 'a', CURRENT_TIMESTAMP)");
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        adapter = new PostgresPersistenceCapabilityAdapter(dataSource, model, H2Dialect.INSTANCE);
        adapter.setSemanticPolicy(new LiveConceptGatewaySemanticPolicy(() -> model, SequenceAllocator.inMemory()));
    }

    @AfterEach
    void tearDown() throws SQLException {
        execute("DROP ALL OBJECTS");
        SqlDialects.setActive(previousDialect);
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private String column(String id, String column) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery("SELECT " + column + " FROM tickets WHERE id = '" + id + "'")) {
            assertTrue(row.next(), "row " + id);
            return row.getString(1);
        }
    }

    private static Map<String, Object> entity(String mode, Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        out.put("tenantId", "a");
        if (mode != null) {
            out.put(PersistenceCapabilityContract.WRITE_MODE_KEY, mode);
        }
        return out;
    }

    private String refusal(Map<String, Object> entity) {
        return assertThrows(IllegalArgumentException.class, () -> adapter.save("Ticket", entity)).getMessage();
    }

    @Test
    void aSaveOverARowMovesItsRowVersionSoAnOlderSaveIsSeen() throws SQLException {
        execute("ALTER TABLE tickets ADD COLUMN row_version BIGINT DEFAULT 3 NOT NULL");

        adapter.save("Ticket", entity(PersistenceCapabilityContract.WRITE_MODE_UPDATE, "id", "live", "note", "x"));
        assertEquals("4", column("live", "row_version"));
        adapter.save("Ticket", entity(null, "id", "live", "note", "y"));
        assertEquals("5", column("live", "row_version"));

        adapter.save("Ticket", entity(null, "id", "new", "note", "z"));
        assertEquals("3", column("new", "row_version"));
    }

    @Test
    void anInsertOnlySaveNeverWritesOverARow() throws SQLException {
        for (String id : new String[] {"live", "gone"}) {
            String message = refusal(entity(PersistenceCapabilityContract.WRITE_MODE_INSERT, "id", id, "note", "x"));

            assertTrue(message.toLowerCase(Locale.ROOT).contains("unique constraint"), message);
            assertEquals("original", column(id, "note"));
        }
    }

    @Test
    void anInsertOnlySaveOfAFreeIdAddsTheRow() throws SQLException {
        Map<?, ?> saved = (Map<?, ?>) adapter.save("Ticket",
                entity(PersistenceCapabilityContract.WRITE_MODE_INSERT, "id", "free", "note", "x"));

        assertEquals("x", column("free", "note"));
        assertEquals("NEW", column("free", "status"));
        assertFalse(saved.containsKey(PersistenceCapabilityContract.WRITE_MODE_KEY));
    }

    @Test
    void aCreateWithTheIdOfADeletedRowIsRefusedAndTheRowIsUntouched() throws SQLException {
        assertTrue(refusal(entity(null, "id", "gone", "note", "x")).contains("PERSISTENCE_RECORD_DELETED"));

        assertEquals("original", column("gone", "note"));
        assertNotNull(column("gone", "deleted_at"));
    }

    @Test
    void anUpdateOfADeletedRowAnswersThatItIsNotThere() throws SQLException {
        assertTrue(refusal(entity(PersistenceCapabilityContract.WRITE_MODE_UPDATE, "id", "gone", "note", "x"))
                .contains("PERSISTENCE_RECORD_NOT_FOUND"));

        assertEquals("original", column("gone", "note"));
    }

    @Test
    void theDeletionMarkIsNotAFieldAFlowCanWrite() throws SQLException {
        assertTrue(refusal(entity(PersistenceCapabilityContract.WRITE_MODE_UPDATE,
                "id", "live", "deletedAt", "2020-01-01T00:00:00Z")).contains("deletedAt"));

        assertNull(column("live", "deleted_at"));
    }

    @Test
    void anotherSpellingOfTheStatusFieldDoesNotSkipTheLifecycle() throws SQLException {
        String message = refusal(entity(PersistenceCapabilityContract.WRITE_MODE_UPDATE, "id", "live", "STATUS", "NOWHERE"));

        assertTrue(message.contains("not allowed"), message);
        assertEquals("NEW", column("live", "status"));
    }
}
