package com.npdev.adapters.persistence.postgres;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ports.PersistenceCapabilityContract;
import com.npdev.kernel.storage.sql.H2Dialect;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A table or a field may carry a word the engine keeps for itself ({@code order}): every statement has to quote it. */
class PostgresPersistenceReservedNamesTest {

    @Test
    void aRecordWithReservedNamesIsWrittenReadFoundAndDeleted() throws Exception {
        H2Dialect dialect = H2Dialect.INSTANCE;
        JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:adapter-reserved-" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        try (Connection connection = h2.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE " + dialect.identifier("user") + " (id UUID NOT NULL PRIMARY KEY, "
                    + dialect.identifier("order") + " VARCHAR(40) NOT NULL, note VARCHAR(40), "
                    + "tenant_id VARCHAR(120) NOT NULL, version BIGINT NOT NULL DEFAULT 0, "
                    + "row_version BIGINT NOT NULL DEFAULT 0)");
        }
        CompiledConcept concept = new CompiledConcept("Row", "Row", "user", List.of(
                new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                new CompiledField("order", "string", "String", true, false, false),
                new CompiledField("note", "string", "String", false, false, false)));
        PostgresPersistenceCapabilityAdapter adapter = new PostgresPersistenceCapabilityAdapter(
                h2, new CompiledModel("reserved", "1.0.0", "1.0.0", Map.of("Row", concept)), dialect);
        String id = UUID.randomUUID().toString();

        adapter.save("Row", Map.of("id", id, "tenantId", "a", "order", "first"));
        adapter.save("Row", Map.of("id", id, "tenantId", "a", "note", "kept",
                PersistenceCapabilityContract.WRITE_MODE_KEY, PersistenceCapabilityContract.WRITE_MODE_UPDATE));

        assertTrue(String.valueOf(adapter.findById("Row", id)).contains("order=first"),
                String.valueOf(adapter.findById("Row", id)));
        assertEquals(1, ((List<?>) adapter.query("Row", Map.of("order", "first"))).size());
        assertEquals(true, adapter.exists("Row", "order", "first"));

        adapter.delete("Row", id);

        assertEquals(false, adapter.exists("Row", "order", "first"));
    }
}
