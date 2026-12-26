package com.finalexec.db;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.concepts.ConceptRecord;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link JdbcBusinessConceptStore#findByIds}: many rows in one statement, with exactly the reach of {@code findById} --
 * the tenant's live rows and nothing else -- and keyed by the id that was asked for.
 */
class JdbcBusinessConceptStoreFindByIdsTest {

    private static final String LIVE = "11111111-1111-1111-1111-111111111111";
    private static final String UPPER = "ABCDEF01-2345-6789-ABCD-EF0123456789";
    private static final String GONE = "22222222-2222-2222-2222-222222222222";
    private static final String THEIRS = "33333333-3333-3333-3333-333333333333";

    @Test
    void readsTheTenantsLiveRowsUnderTheIdsAskedFor() throws Exception {
        DataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:find-by-ids-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE items (id UUID NOT NULL, name VARCHAR(255), tenant_id VARCHAR(120) NOT NULL, "
                    + "deleted_at TIMESTAMP, row_version BIGINT NOT NULL DEFAULT 0, PRIMARY KEY (id))");
            statement.execute("INSERT INTO items (id, name, tenant_id) VALUES ('" + LIVE + "', 'live', 'tenant-a'), ('"
                    + UPPER + "', 'upper', 'tenant-a'), ('" + THEIRS + "', 'theirs', 'tenant-b')");
            statement.execute("INSERT INTO items (id, name, tenant_id, deleted_at) VALUES ('" + GONE
                    + "', 'gone', 'tenant-a', CURRENT_TIMESTAMP)");
        }
        CompiledConcept item = new CompiledConcept("Item", "Item", "items",
                List.of(new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("name", "string", "String", false, true, false)),
                List.of(), List.of(), null, null, null, null, List.of(), null, null, null, null, true);
        CompiledModel model = new CompiledModel("find-by-ids", "1.0.0", "1.0.0", Map.of(item.getName(), item));
        JdbcBusinessConceptStore store = new JdbcBusinessConceptStore(dataSource, model);

        Map<String, ConceptRecord> found = store.findByIds("tenant-a", "Item",
                List.of(LIVE, UPPER, GONE, THEIRS, "not-a-uuid", "44444444-4444-4444-4444-444444444444"));

        assertEquals(Set.of(LIVE, UPPER), found.keySet(), "deleted, other tenant, malformed and missing are absent");
        assertEquals("upper", found.get(UPPER).data().get("name"), "keyed as asked, whatever case the row is read in");
        assertEquals(store.findById("tenant-a", "Item", LIVE).orElseThrow(), found.get(LIVE));
        assertTrue(store.findByIds("tenant-a", "Item", List.of()).isEmpty());
        assertTrue(store.findByIds("tenant-a", "Item", List.of("not-a-uuid")).isEmpty());
    }
}
