package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.InvariantEngine;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * "A known user with no role" is not "a user we know nothing about": the first leaves the roles written inside a
 * token without effect, the second keeps them (API keys, agent tokens, apps without the identity pack). Checked
 * on {@link IdentityRoleLookup#rolesFor} and on the generated CRUD path's own per-request context.
 */
class IdentityRoleLookupStoredRolesTest {

    private static final IdentityPackTableNames TABLES = new IdentityPackTableNames(
            "identity_users", "identity_roles", "identity_user_roles", "identity_user_role_permissions");

    private DataSource dataSource;

    @BeforeEach
    void setUp() throws Exception {
        String url = "jdbc:h2:mem:stored-roles-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        dataSource = dataSource(() -> DriverManager.getConnection(url));
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE identity_users (id INT PRIMARY KEY, username VARCHAR(120), active BOOLEAN, "
                    + "tenant_id VARCHAR(120), token_version INT)");
            s.execute("CREATE TABLE identity_roles (id INT PRIMARY KEY, name VARCHAR(120), tenant_id VARCHAR(120))");
            s.execute("CREATE TABLE identity_user_roles (id INT PRIMARY KEY, user_id INT, role_id INT, "
                    + "tenant_id VARCHAR(120))");
            s.execute("INSERT INTO identity_users VALUES (1,'ana',TRUE,'acme',0), (2,'bare',TRUE,'acme',0), "
                    + "(3,'gone',FALSE,'acme',0), (4,'platform',TRUE,'acme',0)");
            s.execute("INSERT INTO identity_roles VALUES (1,'ADMIN','acme'), (2,'SuperUser','acme')");
            s.execute("INSERT INTO identity_user_roles VALUES (1,1,1,'acme'), (2,3,1,'acme'), (3,4,2,'acme')");
        }
    }

    @AfterEach
    void forgetRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void storedRolesAreAuthoritativeAndAKnownUserIsNeverAnswerEmpty() {
        assertEquals(Set.of("ADMIN"), rolesFor("acme", "ana"));
        assertEquals(Set.of("ADMIN"), rolesFor(" ACME ", "ana"), "the tenant key ExecutionContext applies");
        assertEquals(Set.of("USER"), rolesFor("acme", "bare"), "no role stored");
        assertEquals(Set.of("USER"), rolesFor("acme", "gone"), "deactivated, its ADMIN row does not count");
        assertEquals(Set.of("USER"), rolesFor("acme", "platform"), "a platform-role row grants nothing");
    }

    @Test
    void noIdentityRowIsAnEmptyAnswer() {
        assertEquals(Set.of(), rolesFor("acme", "api-key-actor"));
        assertEquals(Set.of(), rolesFor("elsewhere", "ana"), "another tenant's user is not this tenant's");
        assertEquals(Set.of(), IdentityRoleLookup.rolesFor(dataSource, null, "acme", "ana"));
    }

    @Test
    void aSchemaMismatchIsAnEmptyAnswerOnEveryEngine() {
        assertEquals(Set.of(), IdentityRoleLookup.rolesFor(failing("42S02", 0), TABLES, "acme", "ana"));
        assertEquals(Set.of(), IdentityRoleLookup.rolesFor(failing("S0002", 208), TABLES, "acme", "ana"),
                "SQL Server: invalid object name");
    }

    @Test
    void aTransientFaultRefusesInsteadOfGuessing() {
        for (DataSource fault : List.of(failing("40001", 0), failing("08001", 0), failing(null, 0),
                failing("S0002", 1222))) {
            ResponseStatusException refused = assertThrows(ResponseStatusException.class,
                    () -> IdentityRoleLookup.rolesFor(fault, TABLES, "acme", "ana"));
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, refused.getStatusCode());
        }
    }

    @Test
    void theGeneratedCrudPathDropsTheTokensRolesForAKnownUserOnly() {
        assertEquals(Set.of("USER"), crudContext(dataSource, "bare").roles(), "the token still says ADMIN");
        assertEquals(Set.of("USER"), crudContext(dataSource, "gone").roles());
        assertEquals(Set.of("ADMIN"), crudContext(dataSource, "api-key-actor").roles());
    }

    @Test
    void theGeneratedCrudPathRefusesOnATransientFaultRatherThanTurningAnonymous() {
        ResponseStatusException refused =
                assertThrows(ResponseStatusException.class, () -> crudContext(failing("40001", 0), "ana"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, refused.getStatusCode());
    }

    @Test
    void aSignedInRequestWhoseContextCannotBeResolvedIsNeverServedAsTheAnonymousUser() {
        DataSource broken = dataSource(() -> {
            throw new IllegalStateException("pool is shut down");
        });

        ResponseStatusException refused =
                assertThrows(ResponseStatusException.class, () -> crudContext(broken, "ana"));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, refused.getStatusCode());
    }

    /**
     * A create asks who the caller is while it holds a connection. Taking a second one there let as many
     * simultaneous creates as the pool is large wait on one another until the pool timeout.
     */
    @Test
    void lookupsInsideATransactionUseItsConnection() {
        AtomicInteger opened = new AtomicInteger();
        DataSource counted = dataSource(() -> {
            opened.incrementAndGet();
            return dataSource.getConnection();
        });

        new TransactionTemplate(new DataSourceTransactionManager(counted)).executeWithoutResult(status -> {
            assertEquals(Set.of("ADMIN"), IdentityRoleLookup.rolesFor(counted, TABLES, "acme", "ana"));
            assertEquals(0, IdentityRoleLookup.tokenVersion(counted, TABLES, "acme", "ana"));
        });
        assertEquals(1, opened.get(), "only the transaction's own connection");

        assertEquals(Set.of("ADMIN"), IdentityRoleLookup.rolesFor(counted, TABLES, "acme", "ana"));
        assertEquals(2, opened.get(), "outside a transaction it opens its own");
    }

    private Set<String> rolesFor(String tenant, String actor) {
        return IdentityRoleLookup.rolesFor(dataSource, TABLES, tenant, actor);
    }

    /** The context the generated CRUD service builds for a request whose token claims ADMIN and carries no tv. */
    private static ExecutionContext crudContext(DataSource source, String actor) {
        Map<String, Object> claims = Map.of("tenant_id", "acme", "actor_id", actor, "roles", List.of("ADMIN"));
        HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(
                IdentityRoleLookupStoredRolesTest.class.getClassLoader(), new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> "getAttribute".equals(method.getName())
                        && "npdev.auth.claims".equals(args[0]) ? claims : null);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        InvariantEngine noInvariants = new InvariantEngine() {
            @Override
            public List<String> evaluate(String entityName, Object payload) {
                return List.of();
            }
        };
        CompiledModel model = identityModel();
        return new GeneratedCrudRuntimeSupport(
                () -> model, new KernelRunner((EventBus) event -> {
                }, noInvariants), null, null, null, source)
                .resolveCurrentExecutionContext();
    }

    private static CompiledModel identityModel() {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put("identity::User", new CompiledConcept("identity::User", "User", "identity_users", List.of()));
        concepts.put("identity::Role", new CompiledConcept("identity::Role", "Role", "identity_roles", List.of()));
        concepts.put("identity::UserRole",
                new CompiledConcept("identity::UserRole", "UserRole", "identity_user_roles", List.of()));
        concepts.put("identity::UserRolePermission", new CompiledConcept("identity::UserRolePermission",
                "UserRolePermission", "identity_user_role_permissions", List.of()));
        return new CompiledModel("demo", "1.0.0", "v1", concepts);
    }

    private static DataSource failing(String sqlState, int errorCode) {
        return dataSource(() -> {
            throw new SQLException("unavailable", sqlState, errorCode);
        });
    }

    @FunctionalInterface
    private interface Connections {
        Connection open() throws SQLException;
    }

    private static DataSource dataSource(Connections connections) {
        return (DataSource) Proxy.newProxyInstance(
                IdentityRoleLookupStoredRolesTest.class.getClassLoader(), new Class<?>[]{DataSource.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getConnection" -> connections.open();
                    // a transaction keeps its connection in a map keyed by the data source
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }
}
