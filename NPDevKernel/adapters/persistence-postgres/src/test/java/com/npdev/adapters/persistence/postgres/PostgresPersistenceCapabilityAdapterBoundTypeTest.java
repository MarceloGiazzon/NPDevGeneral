package com.npdev.adapters.persistence.postgres;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.storage.sql.H2Dialect;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The model's type decides how a value is bound, not the column's name: Postgres refuses text for a uuid
 * column, and a text column may hold something that looks like an id.
 */
class PostgresPersistenceCapabilityAdapterBoundTypeTest {

    @Test
    void aReferenceIsBoundAsAnIdWhateverItsNameAndATextFieldAsText() throws Exception {
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:adapter-bound-types-" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        try (Connection connection = h2.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE links (id UUID NOT NULL PRIMARY KEY, main_tag UUID, "
                    + "external_id VARCHAR(255), tenant_id VARCHAR(120) NOT NULL, "
                    + "row_version BIGINT NOT NULL DEFAULT 0)");
        }
        Map<String, Class<?>> boundTypes = new HashMap<>();
        String tag = UUID.randomUUID().toString();
        String external = UUID.randomUUID().toString();
        PostgresPersistenceCapabilityAdapter adapter = new PostgresPersistenceCapabilityAdapter(
                recording(h2, boundTypes), model(), H2Dialect.INSTANCE);

        adapter.save("Link", Map.of("id", UUID.randomUUID().toString(), "tenantId", "tenant-a",
                "mainTag", tag, "externalId", external));

        assertEquals(UUID.class, boundTypes.get(tag));
        assertEquals(String.class, boundTypes.get(external));

        boundTypes.clear();
        assertEquals(1, ((List<?>) adapter.query("Link", Map.of("mainTag", tag))).size());
        assertEquals(true, adapter.exists("Link", "externalId", external));
        assertEquals(UUID.class, boundTypes.get(tag));
        assertEquals(String.class, boundTypes.get(external));
    }

    private static CompiledModel model() {
        CompiledConcept tag = new CompiledConcept("Tag", "Tag", "tags", List.of(
                new CompiledField("id", "uuid", "java.util.UUID", true, true, false)));
        CompiledConcept link = new CompiledConcept("Link", "Link", "links", List.of(
                new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                new CompiledField("mainTag", "reference", "java.util.UUID", false, false, false, List.of(), "Tag"),
                new CompiledField("externalId", "string", "String", false, false, false)));
        return new CompiledModel("bound-types", "1.0.0", "1.0.0", Map.of("Tag", tag, "Link", link));
    }

    /** The database itself, with every value a statement binds noted with its Java type. */
    private static DataSource recording(DataSource target, Map<String, Class<?>> boundTypes) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class[]{DataSource.class},
                (proxy, method, args) -> {
                    Object result = call(method, target, args);
                    return result instanceof Connection connection ? recording(connection, boundTypes) : result;
                });
    }

    private static Connection recording(Connection target, Map<String, Class<?>> boundTypes) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class[]{Connection.class},
                (proxy, method, args) -> {
                    Object result = call(method, target, args);
                    return result instanceof PreparedStatement statement ? recording(statement, boundTypes) : result;
                });
    }

    private static PreparedStatement recording(PreparedStatement target, Map<String, Class<?>> boundTypes) {
        return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                new Class[]{PreparedStatement.class}, (proxy, method, args) -> {
                    if ("setObject".equals(method.getName()) && args[1] != null) {
                        boundTypes.put(args[1].toString(), args[1].getClass());
                    }
                    return call(method, target, args);
                });
    }

    private static Object call(java.lang.reflect.Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException failure) {
            throw failure.getCause();
        }
    }
}
