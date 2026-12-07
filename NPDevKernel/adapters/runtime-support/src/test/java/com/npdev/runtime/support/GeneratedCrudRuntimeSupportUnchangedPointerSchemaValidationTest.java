package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledConceptAccess;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledReferenceSemantics;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConfiguredConceptGatewaySemanticPolicy;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.InvariantEngine;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import jakarta.servlet.http.HttpServletRequest;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-372 follow-up (the "unproven suspicion"): schema validation of a reference WITHOUT {@code linkWithoutRead} must
 * give the same answer in the in-memory and the JDBC engine. The target's {@code access.read} keeps the writer out
 * ({@code Warehouse} is ADMIN-only), and an update re-sends the whole merged record, so an UNCHANGED pointer travels
 * through {@code validateEntityDetailed} for a role that cannot read the target. JDBC answers with a tenant +
 * existence SELECT; the in-memory engine must not turn that into "points to non-existent" with the writer's own read
 * scope. A pointer to a row that really is absent (or in another tenant) stays refused in both.
 */
class GeneratedCrudRuntimeSupportUnchangedPointerSchemaValidationTest {

    private static final String CLAIMS_ATTRIBUTE = "npdev.auth.claims";
    private static final String TENANT = "tenant-a";

    private final UUID warehouseA = UUID.randomUUID();
    private final UUID foreignWarehouse = UUID.randomUUID();

    @AfterEach
    void clearRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    private static List<String> referenceViolations(GeneratedCrudRuntimeSupport support, Map<String, Object> payload) {
        // validateEntityDetailed's first step; its invariant-engine half needs a RuntimeInvariantEngineFactory this
        // probe has no use for.
        CompiledConcept lot = support.findEntity("Lot").orElseThrow();
        return new CrudSchemaValidationSupport(support).validateFieldTypesAndReferences(lot, payload).stream()
                .filter(message -> message.contains("points to non-existent"))
                .toList();
    }

    private GeneratedCrudRuntimeSupport inMemory() {
        InMemoryConceptStore store = new InMemoryConceptStore();
        store.save(new ConceptRecord("Warehouse", warehouseA.toString(), TENANT,
                Map.of("id", warehouseA.toString(), "code", "WH-A")));
        store.save(new ConceptRecord("Warehouse", foreignWarehouse.toString(), "tenant-b",
                Map.of("id", foreignWarehouse.toString(), "code", "WH-X")));
        CompiledModel model = model();
        return new GeneratedCrudRuntimeSupport(() -> model, kernelRunner(), null, null, null, null)
                .withConceptGateway(DefaultConceptGateway.governedBy(store, model))
                .withFieldDefaults(ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(model));
    }

    private GeneratedCrudRuntimeSupport jdbc() throws SQLException {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:unchanged_pointer_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE warehouses (id UUID PRIMARY KEY, code VARCHAR(40), tenant_id VARCHAR(120) NOT NULL)");
            statement.executeUpdate("INSERT INTO warehouses VALUES ('" + warehouseA + "', 'WH-A', '" + TENANT + "')");
            statement.executeUpdate("INSERT INTO warehouses VALUES ('" + foreignWarehouse + "', 'WH-X', 'tenant-b')");
        }
        InMemoryConceptStore store = new InMemoryConceptStore();
        store.save(new ConceptRecord("Warehouse", warehouseA.toString(), TENANT,
                Map.of("id", warehouseA.toString(), "code", "WH-A")));
        CompiledModel model = model();
        return new GeneratedCrudRuntimeSupport(() -> model, kernelRunner(), jdbcEntityManager(dataSource), null, null, dataSource)
                .withConceptGateway(DefaultConceptGateway.governedBy(store, model))
                .withFieldDefaults(ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(model));
    }

    @Test
    void inMemoryEngineAcceptsAnUnchangedPointerForARoleThatCannotReadTheTarget() {
        callAs("lm1", "LOTMANAGER");
        GeneratedCrudRuntimeSupport support = inMemory();
        assertEquals(List.of(), referenceViolations(support, Map.of("warehouse", warehouseA.toString(), "quantity", 9)),
                "a role that cannot read the target re-sends the stored pointer: tenant + existence only, as in JDBC");
    }

    @Test
    void jdbcEngineAcceptsAnUnchangedPointerForARoleThatCannotReadTheTarget() throws Exception {
        callAs("lm1", "LOTMANAGER");
        GeneratedCrudRuntimeSupport support = jdbc();
        assertEquals(List.of(), referenceViolations(support, Map.of("warehouse", warehouseA.toString(), "quantity", 9)));
    }

    @Test
    void bothEnginesStillRefuseAMissingTarget() throws Exception {
        callAs("lm1", "LOTMANAGER");
        Map<String, Object> missing = Map.of("warehouse", UUID.randomUUID().toString());
        assertEquals(1, referenceViolations(inMemory(), missing).size());
        assertEquals(1, referenceViolations(jdbc(), missing).size());
    }

    @Test
    void bothEnginesStillRefuseAnotherTenantsTarget() throws Exception {
        callAs("lm1", "LOTMANAGER");
        Map<String, Object> foreign = Map.of("warehouse", foreignWarehouse.toString());
        assertEquals(1, referenceViolations(inMemory(), foreign).size());
        assertEquals(1, referenceViolations(jdbc(), foreign).size());
    }

    @Test
    void anAdminTheReadRuleLetsInIsAcceptedInBothEngines() throws Exception {
        callAs("ad1", "ADMIN");
        Map<String, Object> payload = Map.of("warehouse", warehouseA.toString());
        assertTrue(referenceViolations(inMemory(), payload).isEmpty());
        assertTrue(referenceViolations(jdbc(), payload).isEmpty());
    }

    private static CompiledModel model() {
        CompiledConcept warehouse = new CompiledConcept("Warehouse", "Warehouse", "warehouses",
                List.of(new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("code", "string", "String", false, false, false)),
                List.of(), List.of(), null, null, null, null, List.of(),
                new CompiledConceptAccess("$user.roles.contains('ADMIN')", null), null, null);
        CompiledReferenceSemantics toWarehouse = new CompiledReferenceSemantics(
                "Warehouse", false, null, List.of(), List.of(), null, null, List.of(), null, null, null, "restrict");
        CompiledConcept lot = new CompiledConcept("Lot", "Lot", "lots",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("warehouse", "reference", "java.util.UUID", false, false, false,
                                List.of(), "Warehouse", toWarehouse, null, null, List.of(), null, null),
                        new CompiledField("quantity", "integer", "Integer", false, false, false)
                ));
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put(warehouse.getName(), warehouse);
        concepts.put(lot.getName(), lot);
        return new CompiledModel("demo", "1.0.0", "v1", concepts);
    }

    private static KernelRunner kernelRunner() {
        return new KernelRunner((EventBus) event -> {
        }, new InvariantEngine() {
            @Override
            public List<String> evaluate(String entityName, Object payload) {
                return List.of();
            }
        });
    }

    private static void callAs(String actor, String role) {
        Map<String, Object> claims = Map.of("tenant_id", TENANT, "actor_id", actor, "roles", List.of(role));
        HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAttribute" -> CLAIMS_ATTRIBUTE.equals(args[0]) ? claims : null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    /** Just enough EntityManager for native queries: ":name" parameters become JDBC "?" in order. */
    private static EntityManager jdbcEntityManager(DataSource dataSource) {
        return (EntityManager) Proxy.newProxyInstance(
                EntityManager.class.getClassLoader(),
                new Class<?>[]{EntityManager.class},
                (proxy, method, args) -> "createNativeQuery".equals(method.getName())
                        ? jdbcQuery(dataSource, (String) args[0])
                        : null);
    }

    private static Query jdbcQuery(DataSource dataSource, String namedSql) {
        List<String> names = new ArrayList<>();
        Matcher matcher = Pattern.compile(":(\\w+)").matcher(namedSql);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        String sql = matcher.replaceAll("?");
        Map<String, Object> values = new HashMap<>();
        return (Query) Proxy.newProxyInstance(
                Query.class.getClassLoader(),
                new Class<?>[]{Query.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "setParameter" -> {
                        values.put((String) args[0], args[1]);
                        yield proxy;
                    }
                    case "setMaxResults" -> proxy;
                    case "getResultList" -> {
                        try (Connection connection = dataSource.getConnection();
                             PreparedStatement statement = connection.prepareStatement(sql)) {
                            for (int i = 0; i < names.size(); i++) {
                                statement.setObject(i + 1, values.get(names.get(i)));
                            }
                            List<Object> rows = new ArrayList<>();
                            try (ResultSet resultSet = statement.executeQuery()) {
                                int columns = resultSet.getMetaData().getColumnCount();
                                while (resultSet.next()) {
                                    Object[] row = new Object[columns];
                                    for (int c = 0; c < columns; c++) {
                                        row[c] = resultSet.getObject(c + 1);
                                    }
                                    rows.add(columns == 1 ? row[0] : row);
                                }
                            }
                            yield rows;
                        } catch (SQLException failure) {
                            throw new IllegalStateException(failure);
                        }
                    }
                    default -> null;
                });
    }
}
