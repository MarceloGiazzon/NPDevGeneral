package com.finalexec.db;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.storage.sql.H2Dialect;
import com.npdev.kernel.storage.sql.PostgresDialect;
import com.npdev.kernel.storage.sql.SqlDialect;
import com.npdev.kernel.storage.sql.SqlDialects;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A save carrying only some fields of a record that exists. Postgres refuses it as an upsert (it checks NOT NULL before
 * it looks for the conflict), and H2 does not, so on H2 the statements themselves are checked; the same save runs on a
 * real Postgres when {@code NPDEV_TEST_POSTGRES_URL} names one.
 */
class JdbcBusinessConceptStorePartialSaveTest {

    private final List<String> statements = new ArrayList<>();
    private SqlDialect previousDialect;

    @BeforeEach
    void setUp() {
        previousDialect = SqlDialects.active();
    }

    @AfterEach
    void tearDown() {
        SqlDialects.setActive(previousDialect);
    }

    @Test
    void anExistingRowIsUpdatedAndNeverUpserted() throws SQLException {
        for (boolean versioned : new boolean[] {true, false}) {
            savesSomeFields("jdbc:h2:mem:partial" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", null, null,
                    H2Dialect.INSTANCE, versioned);
        }
    }

    @Test
    void aRealPostgresAcceptsIt() throws SQLException {
        String url = System.getenv("NPDEV_TEST_POSTGRES_URL");
        Assumptions.assumeTrue(url != null && !url.isBlank(), "NPDEV_TEST_POSTGRES_URL names no Postgres");
        for (boolean versioned : new boolean[] {true, false}) {
            savesSomeFields(url, System.getenv("NPDEV_TEST_POSTGRES_USER"), System.getenv("NPDEV_TEST_POSTGRES_PASSWORD"),
                    PostgresDialect.INSTANCE, versioned);
        }
    }

    private void savesSomeFields(String url, String user, String password, SqlDialect dialect, boolean versioned)
            throws SQLException {
        SqlDialects.setActive(dialect);
        try (Connection connection = DriverManager.getConnection(url, user, password);
             Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS partial_people");
            statement.execute("CREATE TABLE partial_people (id UUID NOT NULL PRIMARY KEY, name VARCHAR(255) NOT NULL,"
                    + " note VARCHAR(255), tenant_id VARCHAR(120) NOT NULL"
                    + (versioned ? ", row_version BIGINT NOT NULL DEFAULT 0)" : ")"));
        }
        JdbcBusinessConceptStore store = new JdbcBusinessConceptStore(recording(url, user, password), model());
        String id = UUID.randomUUID().toString();
        store.save(new ConceptRecord("Person", id, "a", Map.of("name", "Ana", "note", "old")));
        statements.clear();

        store.save(new ConceptRecord("Person", id, "a", Map.of("note", "new")));

        ConceptRecord stored = store.findById("a", "Person", id).orElseThrow();
        assertEquals("Ana", stored.data().get("name"));
        assertEquals("new", stored.data().get("note"));
        assertEquals(versioned ? 1L : null, stored.rowVersion());
        assertTrue(statements.stream().anyMatch(sql -> sql.startsWith("UPDATE")), statements.toString());
        assertTrue(statements.stream().noneMatch(sql -> sql.startsWith("INSERT") || sql.startsWith("MERGE")),
                statements.toString());
    }

    private static CompiledModel model() {
        CompiledConcept person = new CompiledConcept("Person", "Person", "partial_people", List.of(
                new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                new CompiledField("name", "string", "String", false, true, false),
                new CompiledField("note", "string", "String", false, false, false)));
        return new CompiledModel("test", "1.0.0", "1.0.0", Map.of(person.getName(), person));
    }

    private DataSource recording(String url, String user, String password) {
        return (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[] {DataSource.class},
                (proxy, method, args) -> {
                    if (!"getConnection".equals(method.getName())) {
                        return method.getReturnType() == boolean.class ? Boolean.FALSE : null;
                    }
                    Connection real = DriverManager.getConnection(url, user, password);
                    return Proxy.newProxyInstance(getClass().getClassLoader(), new Class[] {Connection.class},
                            (ignored, call, callArgs) -> {
                                if ("prepareStatement".equals(call.getName())) {
                                    statements.add(String.valueOf(callArgs[0]).strip().toUpperCase(Locale.ROOT));
                                }
                                try {
                                    return call.invoke(real, callArgs);
                                } catch (InvocationTargetException failure) {
                                    throw failure.getCause();
                                }
                            });
                });
    }
}
