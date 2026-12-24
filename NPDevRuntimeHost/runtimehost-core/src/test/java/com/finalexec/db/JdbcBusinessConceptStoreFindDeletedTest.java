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
    void theTrashListHoldsOnlyThatTenantsDeletedRowsAndSaysWhenItIsCut() {
        String live = UUID.randomUUID().toString();
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        String foreign = UUID.randomUUID().toString();
        store.save(new ConceptRecord(SOFT, live, TENANT_A, Map.of("code", "LIVE")));
        store.save(new ConceptRecord(SOFT, first, TENANT_A, Map.of("code", "ONE")));
        store.save(new ConceptRecord(SOFT, second, TENANT_A, Map.of("code", "TWO")));
        store.save(new ConceptRecord(SOFT, foreign, TENANT_B, Map.of("code", "OTHER")));
        store.deleteById(TENANT_A, SOFT, first);
        store.deleteById(TENANT_A, SOFT, second);
        store.deleteById(TENANT_B, SOFT, foreign);

        var all = store.findDeletedCapped(TENANT_A, SOFT, 10);
        assertEquals(List.of("ONE", "TWO"), all.records().stream()
                .map(record -> String.valueOf(record.data().get("code"))).sorted().toList());
        assertTrue(!all.truncated(), "both fit");

        var cut = store.findDeletedCapped(TENANT_A, SOFT, 1);
        assertEquals(1, cut.records().size());
        assertTrue(cut.truncated(), "a second deleted row exists");

        String hard = UUID.randomUUID().toString();
        store.save(new ConceptRecord(HARD, hard, TENANT_A, Map.of("sku", "W-4")));
        store.deleteById(TENANT_A, HARD, hard);
        assertTrue(store.findDeletedCapped(TENANT_A, HARD, 10).records().isEmpty());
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
