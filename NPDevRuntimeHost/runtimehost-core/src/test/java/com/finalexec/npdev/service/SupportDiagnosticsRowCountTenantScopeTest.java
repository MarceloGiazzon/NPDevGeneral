package com.finalexec.npdev.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ExecutionContext;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/** Business persistence evidence is open to a tenant ADMIN, so its row counts stop at that tenant. */
class SupportDiagnosticsRowCountTenantScopeTest {

    private final String url = "jdbc:h2:mem:supportcounts" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";

    @BeforeEach
    void twoTenantsShareATableAndOneTableKeepsNoTenant() throws Exception {
        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE invoices (id INT PRIMARY KEY, tenant_id VARCHAR(120) NOT NULL)");
            statement.execute("INSERT INTO invoices VALUES (1,'t1'), (2,'t1'), (3,'t2'), (4,'t2'), (5,'t2')");
            statement.execute("CREATE TABLE countries (id INT PRIMARY KEY)");
            statement.execute("INSERT INTO countries VALUES (1), (2), (3), (4)");
        }
    }

    @AfterEach
    void drop() throws Exception {
        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }

    @Test
    void aTenantAdminCountsOnlyTheirOwnRows() throws Exception {
        Map<String, Object> counts = rowCounts(ExecutionContext.of("t1", "ana").withRoles(Set.of("ADMIN")));

        assertEquals(2L, counts.get("Invoice"));
        assertEquals(null, counts.get("Country"), "a table with no tenant column is not counted for a tenant");
    }

    @Test
    void aSuperUserStillCountsEverything() throws Exception {
        Map<String, Object> counts = rowCounts(
                ExecutionContext.of("t1", "root").withRoles(Set.of("ADMIN", "SUPERUSER")));

        assertEquals(5L, counts.get("Invoice"));
        assertEquals(4L, counts.get("Country"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> rowCounts(ExecutionContext requester) throws Exception {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenAnswer(call -> DriverManager.getConnection(url));
        ObjectProvider<DataSource> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(dataSource);

        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put("Invoice", concept("Invoice", "invoices"));
        concepts.put("Country", concept("Country", "countries"));
        CompiledModel model = new CompiledModel(
                "demo", "1.0.0", "v1", concepts, List.of(), List.of(), List.of(), List.of());

        Map<String, Object> evidence = new SupportDiagnosticsService(null, provider, new ModelHolder(model))
                .businessPersistenceEvidence(requester);

        assertEquals("ok", evidence.get("status"), String.valueOf(evidence.get("error")));
        Map<String, Object> counts = new HashMap<>();
        for (Map<String, Object> table : (List<Map<String, Object>>) evidence.get("businessTables")) {
            counts.put(String.valueOf(table.get("concept")), table.get("rowCount"));
        }
        return counts;
    }

    private static CompiledConcept concept(String name, String table) {
        return new CompiledConcept(name, name, table,
                List.of(new CompiledField("id", "uuid", "java.util.UUID", true, true, false)),
                List.of(), List.of(), null, null, null, null, List.of(), null, null, null, null,
                false, false, null, List.of(), List.of(), null, false);
    }
}
