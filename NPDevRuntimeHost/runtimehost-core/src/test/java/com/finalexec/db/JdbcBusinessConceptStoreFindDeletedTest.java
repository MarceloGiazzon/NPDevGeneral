package com.finalexec.db;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.concepts.ConceptRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-365: the gateway judges a restore on the soft-deleted row, so the store must hand that row back -- and only that
 * row. {@link JdbcBusinessConceptStore#findDeletedById} is the twin of {@code findById} with the opposite deletion
 * filter: empty for a live row, a missing row, a malformed id, another tenant's row and a concept without soft delete.
 */
class JdbcBusinessConceptStoreFindDeletedTest {

    private static final String SOFT = "Supplier";
    private static final String HARD = "Widget";
    private static final String TENANT_A = "tenant-a";
    private static final String TENANT_B = "tenant-b";

    private JdbcBusinessConceptStore store;

    @BeforeEach
    void setUp() throws SQLException {
        DataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:find-deleted-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE suppliers (id UUID NOT NULL, code VARCHAR(255), "
                    + "tenant_id VARCHAR(120) NOT NULL, deleted_at TIMESTAMP WITH TIME ZONE, PRIMARY KEY (id))");
            statement.execute("CREATE TABLE widgets (id UUID NOT NULL, sku VARCHAR(255), "
                    + "tenant_id VARCHAR(120) NOT NULL, PRIMARY KEY (id))");
        }
        CompiledConcept supplier = new CompiledConcept(
                SOFT, SOFT, "suppliers",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("code", "string", "String", false, false, true)),
                List.of(), List.of(), null, null, null, null, List.of(), null, null, null, null,
                /* softDelete */ true);
        CompiledConcept widget = new CompiledConcept(
                HARD, HARD, "widgets",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("sku", "string", "String", false, false, true)));
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put(supplier.getName(), supplier);
        concepts.put(widget.getName(), widget);
        store = new JdbcBusinessConceptStore(dataSource, new CompiledModel("find-deleted", "1.0.0", "1.0.0", concepts));
    }

    @Test
    void readsOnlyTheSoftDeletedRowOfThatTenant() {
        String id = UUID.randomUUID().toString();
        store.save(new ConceptRecord(SOFT, id, TENANT_A, Map.of("code", "INITECH")));
        assertTrue(store.findDeletedById(TENANT_A, SOFT, id).isEmpty(), "a live row is not a deleted row");

        store.deleteById(TENANT_A, SOFT, id);

        Optional<ConceptRecord> deleted = store.findDeletedById(TENANT_A, SOFT, id);
        assertTrue(deleted.isPresent(), "the deleted row must be readable for the restore decision");
        assertEquals("INITECH", deleted.get().data().get("code"));
        assertTrue(store.findById(TENANT_A, SOFT, id).isEmpty(), "findById must still exclude the deleted row");
        assertTrue(store.findDeletedById(TENANT_B, SOFT, id).isEmpty(), "another tenant never sees the deleted row");

        assertTrue(store.restore(TENANT_A, SOFT, id));
        assertTrue(store.findDeletedById(TENANT_A, SOFT, id).isEmpty(), "a restored row is no longer a deleted row");
        assertTrue(store.findById(TENANT_A, SOFT, id).isPresent());
    }

    @Test
    void aMissingOrMalformedIdIsEmptyNeverADriverError() {
        assertTrue(store.findDeletedById(TENANT_A, SOFT, UUID.randomUUID().toString()).isEmpty());
        assertTrue(store.findDeletedById(TENANT_A, SOFT, "not-a-uuid").isEmpty());
    }

    @Test
    void aConceptWithoutSoftDeleteHasNoDeletedRows() {
        String id = UUID.randomUUID().toString();
        store.save(new ConceptRecord(HARD, id, TENANT_A, Map.of("sku", "W-3")));
        store.deleteById(TENANT_A, HARD, id);

        assertTrue(store.findDeletedById(TENANT_A, HARD, id).isEmpty());
    }
}
