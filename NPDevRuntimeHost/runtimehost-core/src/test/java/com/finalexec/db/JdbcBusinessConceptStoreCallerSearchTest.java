package com.finalexec.db;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptPage;
import com.npdev.kernel.concepts.ConceptQuery;
import com.npdev.kernel.concepts.ConceptQueryRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConfiguredConceptGatewaySemanticPolicy;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.concepts.InMemoryConceptGatewayTraceSink;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.PermissionEvaluator;
import com.npdev.kernel.ports.TenantIsolationPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The grid's free-text search on the SQL store: {@code DefaultConceptGatewayCallerSearchTest}'s contract, run as
 * real parameterized {@code LIKE} on H2, over more rows than one store window.
 */
class JdbcBusinessConceptStoreCallerSearchTest {

    private static final String TENANT = "tenant-a";

    private static final String MODEL = "{"
            + "\"dslVersion\":\"3.0.0\",\"namespace\":\"callersearch.jdbc\",\"version\":\"1.0\",\"concepts\":["
            + "{\"name\":\"Note\",\"softDelete\":true,\"fields\":["
            + "{\"name\":\"id\",\"type\":\"uuid\",\"id\":true,\"required\":true},"
            + "{\"name\":\"title\",\"type\":\"string\"},"
            + "{\"name\":\"token\",\"type\":\"string\",\"sensitive\":true},"
            + "{\"name\":\"owner\",\"type\":\"string\"}"
            + "]},"
            + "{\"name\":\"Diary\",\"access\":{\"read\":\"owner == $user.id\"},\"fields\":["
            + "{\"name\":\"id\",\"type\":\"uuid\",\"id\":true,\"required\":true},"
            + "{\"name\":\"title\",\"type\":\"string\"},"
            + "{\"name\":\"owner\",\"type\":\"string\"}"
            + "]}]}";

    private JdbcBusinessConceptStore store;
    private DefaultConceptGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        CompiledModel model = new ModelCompiler().compile(
                new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        DataSource dataSource = new UrlDataSource("jdbc:h2:mem:caller-search-" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1");
        createTables(dataSource, model);
        store = new JdbcBusinessConceptStore(dataSource, model);
        gateway = new DefaultConceptGateway(store, PermissionEvaluator.allowAll(), TenantIsolationPolicy.STRICT_EQUALS,
                AuditLogStore.noop(), ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(model),
                new InMemoryConceptGatewayTraceSink());
    }

    @Test
    void findsMatchesBeyondTheFirstThousandRowsAndPagesThem() {
        for (int i = 0; i < 1300; i++) {
            note(TENANT, "filler " + String.format("%05d", i), "", "ana");
        }
        note(TENANT, "zz needle one", "", "ana");
        note(TENANT, "zz needle two", "", "ana");

        ConceptPage second = search("Note", "NEEDLE", 1, 1);

        assertEquals(2, second.total());
        assertEquals(List.of("zz needle two"), titles(second));
    }

    @Test
    void theTextIsBoundAndItsLikeWildcardsAreOrdinaryCharacters() {
        note(TENANT, "50%_off!", "", "ana");
        note(TENANT, "500 off", "", "ana");
        note(TENANT, "O'Malley [a]", "", "ana");
        note(TENANT, "back\\slash", "", "ana");

        assertEquals(List.of("50%_off!"), titles(search("Note", "0%_o", 0, 20)));
        assertEquals(List.of("50%_off!"), titles(search("Note", "f!", 0, 20)));
        assertEquals(List.of("O'Malley [a]"), titles(search("Note", "y [a]", 0, 20)));
        assertEquals(List.of("back\\slash"), titles(search("Note", "k\\s", 0, 20)));
        assertEquals(0, search("Note", "' OR '1'='1", 0, 20).total());
        assertEquals(1, search("Note", "%", 0, 20).total());
    }

    @Test
    void deletedRowsOtherTenantsAndSensitiveFieldsStayOutOfReach() {
        String deleted = note(TENANT, "secret plan deleted", "", "ana");
        note("tenant-b", "secret plan of another tenant", "", "ana");
        note(TENANT, "visible", "secret token", "ana");
        store.deleteById(TENANT, "Note", deleted);

        assertEquals(0, search("Note", "secret", 0, 20).total());
    }

    @Test
    void aRowRuleCountsAndPagesOnlyTheCallersRows() {
        for (int i = 0; i < 1500; i++) {
            diary("entry " + String.format("%05d", i), i % 500 == 0 ? "ana" : "bia");
        }

        ConceptPage page = search("Diary", "entry", 2, 2);

        assertEquals(3, page.total());
        assertEquals(List.of("entry 01000"), titles(page));
        assertTrue(page.items().stream().allMatch(r -> "ana".equals(r.data().get("owner"))));
    }

    private ConceptPage search(String concept, String text, int offset, int limit) {
        ConceptQuery query = new ConceptQuery(List.of(), List.of(ConceptQuery.Sort.asc("title")), offset, limit)
                .forCaller(text, concept.equals("Note") ? List.of("title", "token") : List.of("title"));
        return gateway.query(new ConceptQueryRequest(concept, TENANT, query), ExecutionContext.of(TENANT, "ana"));
    }

    private String note(String tenant, String title, String token, String owner) {
        String id = UUID.randomUUID().toString();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("title", title);
        data.put("token", token);
        data.put("owner", owner);
        store.save(new ConceptRecord("Note", id, tenant, data));
        return id;
    }

    private void diary(String title, String owner) {
        String id = UUID.randomUUID().toString();
        store.save(new ConceptRecord("Diary", id, TENANT, Map.of("id", id, "title", title, "owner", owner)));
    }

    private static List<String> titles(ConceptPage page) {
        return page.items().stream().map(r -> String.valueOf(r.data().get("title"))).toList();
    }

    private static void createTables(DataSource dataSource, CompiledModel model) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE " + table(model, "Note") + " (id UUID PRIMARY KEY, title VARCHAR(255), "
                    + "token VARCHAR(255), owner VARCHAR(255), deleted_at TIMESTAMP, "
                    + "tenant_id VARCHAR(120) NOT NULL)");
            statement.execute("CREATE TABLE " + table(model, "Diary") + " (id UUID PRIMARY KEY, title VARCHAR(255), "
                    + "owner VARCHAR(255), tenant_id VARCHAR(120) NOT NULL)");
        }
    }

    private static String table(CompiledModel model, String concept) {
        String declared = model.getConcepts().stream()
                .filter(candidate -> concept.equals(candidate.getName()))
                .findFirst()
                .orElseThrow()
                .getTableName();
        return declared == null || declared.isBlank() ? concept.toLowerCase(java.util.Locale.ROOT) + "s" : declared;
    }

    /** H2 is a runtime-only test dependency of this module, so the data source goes through the driver manager. */
    private record UrlDataSource(String url) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url);
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {
        }

        @Override
        public void setLoginTimeout(int seconds) {
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getLogger(getClass().getName());
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
