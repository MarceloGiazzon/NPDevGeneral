package com.npdev.adapters.persistence.postgres;

import com.npdev.kernel.ports.PersistenceCapabilityContract;
import com.npdev.kernel.storage.sql.PostgresDialect;
import com.npdev.kernel.storage.sql.SqlDialect;
import com.npdev.kernel.storage.sql.SqlDialects;
import com.npdev.test.postgres.PostgresTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A flow step that sends some fields of an existing record. Real Postgres only: it checks NOT NULL on the row of an
 * {@code INSERT ... ON CONFLICT DO UPDATE} before it looks for the conflict, which H2 and SQL Server do not.
 */
class PostgresPersistencePartialUpdateTest {

    private SqlDialect previousDialect;
    private DataSource dataSource;
    private PostgresPersistenceCapabilityAdapter adapter;

    @BeforeEach
    void setUp() {
        dataSource = PostgresTestSupport.dataSource();
        previousDialect = SqlDialects.active();
        SqlDialects.setActive(PostgresDialect.INSTANCE);
        PostgresTestSupport.execute(dataSource,
                "DROP TABLE IF EXISTS partial_orders",
                "CREATE TABLE partial_orders (id VARCHAR(64) PRIMARY KEY, tenant_id VARCHAR(64) NOT NULL,"
                        + " customer VARCHAR(200) NOT NULL, note VARCHAR(200), code VARCHAR(20) UNIQUE,"
                        + " version BIGINT NOT NULL DEFAULT 0, row_version BIGINT NOT NULL DEFAULT 0)",
                "INSERT INTO partial_orders (id, tenant_id, customer, note, code, version, row_version)"
                        + " VALUES ('o1', 'a', 'Ana', 'old', 'C1', 4, 7), ('o2', 'a', 'Bia', 'old', 'C2', 0, 0)");
        adapter = new PostgresPersistenceCapabilityAdapter(dataSource, null, PostgresDialect.INSTANCE);
    }

    @AfterEach
    void tearDown() {
        if (previousDialect != null) {
            SqlDialects.setActive(previousDialect);
            PostgresTestSupport.execute(dataSource, "DROP TABLE IF EXISTS partial_orders");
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

    private String row(String id) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery("SELECT tenant_id, customer, note, version, row_version"
                     + " FROM partial_orders WHERE id = '" + id + "'")) {
            assertTrue(row.next(), "row " + id);
            return row.getString(1) + "|" + row.getString(2) + "|" + row.getString(3) + "|" + row.getLong(4) + "|"
                    + row.getLong(5);
        }
    }

    @Test
    void anUpdateSendingOneFieldKeepsTheRequiredOnesItDidNotSend() throws SQLException {
        adapter.save("partial_orders", entity(PersistenceCapabilityContract.WRITE_MODE_UPDATE, "id", "o1", "note", "new"));

        assertEquals("a|Ana|new|5|8", row("o1"));
        assertEquals("a|Bia|old|0|0", row("o2"));
    }

    @Test
    void aSaveWithNoModeOverAnExistingRowDoesTheSame() throws SQLException {
        adapter.save("partial_orders", entity(null, "id", "o1", "note", "new"));

        assertEquals("a|Ana|new|5|8", row("o1"));
    }

    @Test
    void aValueAnotherRowHoldsIsStillAUniqueViolation() throws SQLException {
        String message = assertThrows(IllegalArgumentException.class, () -> adapter.save("partial_orders",
                entity(PersistenceCapabilityContract.WRITE_MODE_UPDATE, "id", "o1", "code", "C2"))).getMessage();

        assertTrue(message.toLowerCase(java.util.Locale.ROOT).contains("unique constraint"), message);
        assertEquals("a|Ana|old|4|7", row("o1"));
    }

    @Test
    void writesAtTheSameTimeEachMoveTheVersion() throws Exception {
        int writers = 8;
        int each = 10;
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        try {
            Future<?>[] running = new Future<?>[writers];
            for (int w = 0; w < writers; w++) {
                String note = "w" + w;
                running[w] = pool.submit(() -> {
                    go.await();
                    for (int i = 0; i < each; i++) {
                        adapter.save("partial_orders",
                                entity(PersistenceCapabilityContract.WRITE_MODE_UPDATE, "id", "o2", "note", note));
                    }
                    return null;
                });
            }
            go.countDown();
            for (Future<?> one : running) {
                one.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertTrue(row("o2").endsWith("|80|80"), row("o2"));
    }
}
