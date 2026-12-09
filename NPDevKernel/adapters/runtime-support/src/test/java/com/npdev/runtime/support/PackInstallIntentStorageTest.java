package com.npdev.runtime.support;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-376: GET /api/admin/packs/install-intents answered 500 "Failed to read pack install intents" on every page
 * load of an in-memory app. The controller chose the durable table by {@code DataSource != null}, but the
 * step0/trial sandbox boots JPA over an EMPTY H2 for an InMemory-engine model: a DataSource exists, the
 * {@code npdev_pack_install_intent} table never does. {@link PackInstallIntentStorage#usesDatabase} decides by
 * the storage mode the host says (REG-374's lesson), and a missing table is answered from the file instead of
 * failing.
 */
class PackInstallIntentStorageTest {

    private static final AtomicInteger COUNTER = new AtomicInteger();

    private static DataSource emptyH2() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:packintent" + COUNTER.incrementAndGet() + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        return dataSource;
    }

    private static DataSource h2WithIntentTable() throws SQLException {
        DataSource dataSource = emptyH2();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE npdev_pack_install_intent ("
                    + "intent_id VARCHAR(80) PRIMARY KEY, alias VARCHAR(120) NOT NULL, requested_at_ms BIGINT NOT NULL, "
                    + "requested_by VARCHAR(120) NOT NULL, config_written VARCHAR(10) NOT NULL)");
        }
        return dataSource;
    }

    @Test
    void anInMemoryAppWithAnEmptyH2StaysOnTheFileBecauseTheTableNeverExisted() {
        assertFalse(PackInstallIntentStorage.usesDatabase(emptyH2(), "in-memory"),
                "a DataSource over an empty H2 (step0/trial sandbox) is not a durable intent store");
    }

    @Test
    void theHostFlagWinsEvenWhenTheTableHappensToExist() throws Exception {
        DataSource withTable = h2WithIntentTable();
        assertFalse(PackInstallIntentStorage.usesDatabase(withTable, "in-memory"));
        assertFalse(PackInstallIntentStorage.usesDatabase(withTable, " In-Memory "), "case and padding do not matter");
    }

    @Test
    void aJdbcAppWithTheTableUsesTheDatabase() throws Exception {
        // positive control: the same DataSource that the in-memory flag refuses is used once the mode is jdbc
        DataSource withTable = h2WithIntentTable();
        assertTrue(PackInstallIntentStorage.usesDatabase(withTable, "jdbc"));
    }

    @Test
    void aJdbcAppWhoseSchemaLacksTheTableIsAnsweredFromTheFileInsteadOfFailing() {
        assertFalse(PackInstallIntentStorage.usesDatabase(emptyH2(), "jdbc"),
                "no table yet is 'nothing recorded', never a 500");
    }

    @Test
    void noDataSourceMeansTheFile() {
        assertFalse(PackInstallIntentStorage.usesDatabase(null, "jdbc"));
        assertFalse(PackInstallIntentStorage.usesDatabase(null, "in-memory"));
    }

    @Test
    void aDatabaseThatCannotEvenBeProbedFallsBackToTheFile() {
        DataSource broken = (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        throw new SQLException("connection refused");
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        assertFalse(PackInstallIntentStorage.usesDatabase(broken, "jdbc"));
    }
}
