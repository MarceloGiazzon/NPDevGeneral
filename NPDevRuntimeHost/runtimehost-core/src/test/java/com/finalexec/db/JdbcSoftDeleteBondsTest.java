package com.finalexec.db;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledReferenceSemantics;
import com.npdev.dsl.v1.compiled.CompiledRollup;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ReferentialIntegrityException;
import com.npdev.kernel.ports.ConceptStore;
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
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A soft delete is an UPDATE, so no foreign key fires: the store the app runs (rollup decorator over the JDBC store)
 * has to honour {@code onDelete} itself, and a restore brings back exactly what that delete took.
 */
class JdbcSoftDeleteBondsTest {

    private static final String T = "tenant-a";

    private ConceptStore store;

    private static CompiledField id() {
        return new CompiledField("id", "uuid", "java.util.UUID", true, true, false);
    }

    private static CompiledField field(String name, String type) {
        return new CompiledField(name, type, "int".equals(type) ? "Integer" : "String", false, false, false);
    }

    private static CompiledField reference(String name, String target, String onDelete, String via) {
        CompiledReferenceSemantics semantics = new CompiledReferenceSemantics(
                target, false, null, List.of(), List.of(), null, null, List.of(), null, null, via, onDelete);
        return new CompiledField(name, via == null ? "reference" : "string", via == null ? "java.util.UUID" : "String",
                false, false, false, List.of(), target, semantics, null, null, List.of(), null);
    }

    private static CompiledConcept concept(String name, String table, boolean softDelete, List<CompiledRollup> rollups,
            CompiledField... fields) {
        return new CompiledConcept(name, name, table, List.of(fields), List.of(), List.of(), null, null, null, null,
                List.of(), null, null, null, null, softDelete, false, null, rollups);
    }

    @BeforeEach
    void setUp() throws SQLException {
        DataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:soft-bonds-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "sa", "");
        String tail = ", tenant_id VARCHAR(120) NOT NULL, deleted_at TIMESTAMP WITH TIME ZONE, PRIMARY KEY (id))";
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE customers (id UUID NOT NULL, code VARCHAR(255)" + tail);
            statement.execute("CREATE TABLE products (id UUID NOT NULL, line_count INTEGER" + tail);
            statement.execute("CREATE TABLE sales (id UUID NOT NULL, customer UUID, line_count INTEGER" + tail);
            statement.execute("CREATE TABLE sale_lines (id UUID NOT NULL, sale UUID, product UUID" + tail);
            statement.execute("CREATE TABLE drafts (id UUID NOT NULL, sale UUID, "
                    + "tenant_id VARCHAR(120) NOT NULL, PRIMARY KEY (id))");
            statement.execute("CREATE TABLE tags (id UUID NOT NULL, sale UUID" + tail);
            statement.execute("CREATE TABLE visits (id UUID NOT NULL, customer_code VARCHAR(255)" + tail);
        }
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        for (CompiledConcept concept : List.of(
                concept("Customer", "customers", true, List.of(), id(), field("code", "string")),
                concept("Product", "products", true,
                        List.of(new CompiledRollup("lineCount", "Line", "product", "count", null)),
                        id(), field("lineCount", "int")),
                concept("Sale", "sales", true,
                        List.of(new CompiledRollup("lineCount", "Line", "sale", "count", null)),
                        id(), reference("customer", "Customer", "restrict", null), field("lineCount", "int")),
                concept("Line", "sale_lines", true, List.of(), id(), reference("sale", "Sale", "cascade", null),
                        reference("product", "Product", "restrict", null)),
                concept("Draft", "drafts", false, List.of(), id(), reference("sale", "Sale", "cascade", null)),
                concept("Tag", "tags", true, List.of(), id(), reference("sale", "Sale", "nullify", null)),
                concept("Visit", "visits", true, List.of(), id(),
                        reference("customerCode", "Customer", "restrict", "code")))) {
            concepts.put(concept.getName(), concept);
        }
        CompiledModel model = new CompiledModel("soft-bonds", "1.0.0", "1.0.0", concepts);
        store = new RollupConceptStoreDecorator(new JdbcBusinessConceptStore(dataSource, model), () -> model);
    }

    private String save(String concept, Object... pairs) {
        String id = UUID.randomUUID().toString();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        for (int i = 0; i < pairs.length; i += 2) {
            data.put((String) pairs[i], pairs[i + 1]);
        }
        store.save(new ConceptRecord(concept, id, T, data));
        return id;
    }

    private boolean live(String concept, String id) {
        return store.findById(T, concept, id).isPresent();
    }

    private Object value(String concept, String id, String field) {
        return store.findById(T, concept, id).orElseThrow().data().get(field);
    }

    private int count(String concept, String id) {
        return ((Number) value(concept, id, "lineCount")).intValue();
    }

    @Test
    void restrictRefusesByIdAndByNaturalKey() {
        String byId = save("Customer", "code", "ACME");
        save("Sale", "customer", byId);
        String byCode = save("Customer", "code", "INITECH");
        save("Visit", "customerCode", "INITECH");

        assertThrows(ReferentialIntegrityException.class, () -> store.deleteById(T, "Customer", byId));
        assertThrows(ReferentialIntegrityException.class, () -> store.deleteById(T, "Customer", byCode));
        assertTrue(live("Customer", byId));
        assertTrue(live("Customer", byCode));
    }

    @Test
    void cascadeTakesTheLinesAndRestoreBringsBackOnlyThose() {
        String product = save("Product");
        String sale = save("Sale");
        String kept = save("Line", "sale", sale, "product", product);
        String goneBefore = save("Line", "sale", sale);
        store.deleteById(T, "Line", goneBefore);
        assertEquals(1, count("Product", product));

        store.deleteById(T, "Sale", sale);
        assertTrue(!live("Line", kept), "the line goes with its sale");
        assertEquals(0, count("Product", product), "a cascaded row still updates the rollups");

        assertTrue(store.restore(T, "Sale", sale));
        assertTrue(live("Line", kept));
        assertTrue(!live("Line", goneBefore), "deleted by the person before, so it stays in the trash");
        assertEquals(1, count("Product", product));
        assertEquals(1, count("Sale", sale));
    }

    @Test
    void cascadeIntoAConceptWithoutSoftDeleteIsRefusedAndChangesNothing() {
        String sale = save("Sale");
        String line = save("Line", "sale", sale);
        String draft = save("Draft", "sale", sale);

        assertThrows(ReferentialIntegrityException.class, () -> store.deleteById(T, "Sale", sale));
        assertTrue(live("Sale", sale));
        assertTrue(live("Line", line));
        assertTrue(live("Draft", draft));
    }

    @Test
    void nullifyEmptiesTheFieldOfLiveRows() {
        String sale = save("Sale");
        String tag = save("Tag", "sale", sale);

        store.deleteById(T, "Sale", sale);

        assertNull(value("Tag", tag, "sale"));
    }

    @Test
    void restoreIsRefusedWhileACascadedLinePointsAtATrashedProduct() {
        String product = save("Product");
        String sale = save("Sale");
        String line = save("Line", "sale", sale, "product", product);
        store.deleteById(T, "Sale", sale);
        store.deleteById(T, "Product", product);

        assertThrows(ReferentialIntegrityException.class, () -> store.restore(T, "Sale", sale));
        assertTrue(!live("Sale", sale), "a refused restore changes nothing");

        assertTrue(store.restore(T, "Product", product));
        assertTrue(store.restore(T, "Sale", sale));
        assertTrue(live("Line", line));
    }
}
