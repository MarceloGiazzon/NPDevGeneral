package com.finalexec.db;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.concepts.ConceptAggregateQuery;
import com.npdev.kernel.concepts.ConceptRecord;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * SQL Server answers an id as upper-case text. A uuid or reference value leaves the store in the
 * lower case every written string already has, so ids compare equal as strings.
 */
class JdbcBusinessConceptStoreTextIdCaseTest {

    private static final String ID = "ABCDEF01-2345-6789-ABCD-EF0123456789";
    private static final String OWNER = "FEDCBA98-7654-3210-FEDC-BA9876543210";

    @Test
    void uuidAndReferenceValuesAreReadInLowerCaseAndOtherTextIsKept() throws Exception {
        DataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:text-id-case-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE items (id VARCHAR(36) NOT NULL, owner_id VARCHAR(36), "
                    + "name VARCHAR(255), tenant_id VARCHAR(120) NOT NULL, row_version BIGINT NOT NULL DEFAULT 0, "
                    + "PRIMARY KEY (id))");
            statement.execute("INSERT INTO items (id, owner_id, name, tenant_id) VALUES ('" + ID + "', '" + OWNER
                    + "', 'Alice', 'tenant-a')");
        }
        CompiledConcept item = new CompiledConcept("Item", "Item", "items", List.of(
                new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                new CompiledField("ownerId", "reference", "java.util.UUID", false, false, false),
                new CompiledField("name", "string", "String", false, true, false)));
        CompiledModel model = new CompiledModel("text-id-case", "1.0.0", "1.0.0", Map.of(item.getName(), item));

        JdbcBusinessConceptStore store = new JdbcBusinessConceptStore(dataSource, model);

        ConceptRecord record = store.findAll("tenant-a", "Item").get(0);
        var grouped = store.aggregate("tenant-a", "Item", new ConceptAggregateQuery(List.of(),
                List.of(new ConceptAggregateQuery.GroupByField("ownerId", null)),
                List.of(new ConceptAggregateQuery.AggregateFunction("total", "count", "id")),
                List.of(), List.of(), null));

        assertEquals("abcdef01-2345-6789-abcd-ef0123456789", record.id());
        assertEquals("abcdef01-2345-6789-abcd-ef0123456789", record.data().get("id"));
        assertEquals("fedcba98-7654-3210-fedc-ba9876543210", record.data().get("ownerId"));
        assertEquals("Alice", record.data().get("name"));
        assertEquals("fedcba98-7654-3210-fedc-ba9876543210", grouped.rows().get(0).get("ownerId"));
    }
}
