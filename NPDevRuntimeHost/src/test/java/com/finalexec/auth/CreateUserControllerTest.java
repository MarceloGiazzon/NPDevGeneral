package com.finalexec.auth;

import com.finalexec.config.ModelHolder;
import com.npdev.adapters.audit.inproc.InProcAuditLogStore;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledRole;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.audit.AuditRecord;
import com.npdev.kernel.ports.AuditQuery;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.runtime.support.IdentityRoleLookup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * QUAL-41/EXT-10: targeted first-run coverage for {@link CreateUserController}, the ADMIN-gated
 * "mint another login in my own tenant" path exercised the moment a real user (not just the
 * first administrator) needs a second account. REG-177's own
 * regression -- an eagerly-{@code resolve()}d {@code IdentityPackTableNames} crashing Spring bean
 * construction for any app that sets {@code npdev.auth.mode=jwt} without composing the identity
 * pack -- landed in exactly this class's constructor shape before being fixed to the graceful,
 * per-request {@code tryResolve()} this test locks in (see {@code identityPackNotComposedFailsClosed}).
 * Follows {@code LoginControllerTest}'s hermetic H2 pattern (no Spring context).
 */
class CreateUserControllerTest {

    private static final String TENANT = "acme";

    private DataSource dataSource;
    private final RuntimeContextService runtimeContextService = Mockito.mock(RuntimeContextService.class);
    private final InProcAuditLogStore auditLogStore = new InProcAuditLogStore();

    @BeforeEach
    void setUp() {
        String url = "jdbc:h2:mem:" + getClass().getSimpleName() + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        dataSource = new SingleConnectionUrlDataSource(url);
    }

    private CreateUserController controller(CompiledModel model) {
        return new CreateUserController(
                dataSource, runtimeContextService, new ModelHolder(model), auditLogStore,
                "usuarios", "user_id", "senha_hash",
                "entidade_id", "estabelecimento_padrao_id"
        );
    }

    private void authenticateAs(String tenantId, String... roles) {
        when(runtimeContextService.currentContext(any()))
                .thenReturn(ExecutionContext.of(tenantId, "caller").withRoles(Set.of(roles)));
    }

    /** REG-177: a compiled model that never composed the identity pack at all -- identity::User absent. */
    private static CompiledModel modelWithoutIdentityPack() {
        return new CompiledModel("test", "1.0.0", Map.of());
    }

    private static CompiledModel identityModel() {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put("identity::User", new CompiledConcept("User", "User", "identity_users", List.of()));
        concepts.put("identity::Role", new CompiledConcept("Role", "Role", "identity_roles", List.of()));
        concepts.put("identity::UserRole", new CompiledConcept("UserRole", "UserRole", "identity_user_roles", List.of()));
        concepts.put("identity::UserRolePermission",
                new CompiledConcept("UserRolePermission", "UserRolePermission", "identity_user_role_permissions", List.of()));
        return new CompiledModel("test", "1.0.0", concepts);
    }

    /** Roles and users: the identity model plus app-declared roles, for the multi-role paths. */
    private static CompiledModel identityModelWithRoles(CompiledRole... roles) {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put("identity::User", new CompiledConcept("User", "User", "identity_users", List.of()));
        concepts.put("identity::Role", new CompiledConcept("Role", "Role", "identity_roles", List.of()));
        concepts.put("identity::UserRole", new CompiledConcept("UserRole", "UserRole", "identity_user_roles", List.of()));
        concepts.put("identity::UserRolePermission",
                new CompiledConcept("UserRolePermission", "UserRolePermission", "identity_user_role_permissions", List.of()));
        return new CompiledModel(
                "test", "2.0", "1.0.0", concepts,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(),
                null, null,
                List.of(roles)
        );
    }

    private List<String> rolesInDb(String username) throws Exception {
        List<String> roles = new java.util.ArrayList<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT r.name FROM identity_users u JOIN identity_user_roles ur ON ur.user_id = u.id "
                        + "JOIN identity_roles r ON r.id = ur.role_id WHERE u.username = ? ORDER BY r.name")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    roles.add(rs.getString(1));
                }
            }
        }
        return roles;
    }

    private void createSchema() throws Exception {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE identity_users (id UUID PRIMARY KEY, username VARCHAR(120), "
                    + "display_name VARCHAR(200), email VARCHAR(200), active BOOLEAN, tenant_id VARCHAR(120))");
            s.execute("CREATE TABLE identity_roles (id UUID PRIMARY KEY, name VARCHAR(120), "
                    + "description VARCHAR(400), tenant_id VARCHAR(120))");
            s.execute("CREATE TABLE identity_user_roles (id UUID PRIMARY KEY, user_id UUID, role_id UUID, "
                    + "tenant_id VARCHAR(120))");
            s.execute("CREATE TABLE identity_user_role_permissions (id UUID PRIMARY KEY, user_role_id UUID, "
                    + "tenant_id VARCHAR(120))");
            s.execute("CREATE TABLE usuarios (id UUID PRIMARY KEY, user_id UUID, senha_hash VARCHAR(200), "
                    + "tenant_id VARCHAR(120), entidade_id UUID, estabelecimento_padrao_id UUID)");
            s.execute("CREATE TABLE npdev_tenant (tenant_id VARCHAR(120) PRIMARY KEY, display_name VARCHAR(200), "
                    + "status VARCHAR(50), created_at_ms BIGINT)");
        }
    }

    @Test
    void nonAdminCallerIsForbidden() {
        authenticateAs(TENANT, "USER");

        var exception = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> controller(identityModel()).createUser(
                        new CreateUserController.CreateUserRequest(
                                "bob", "Bob", "s3cret!-horse", null, null, null, null),
                        null));

        assertEquals(403, exception.getStatusCode().value());
    }

    @Test
    void identityPackNotComposedFailsClosedNotEagerCrash() {
        // REG-177's own regression: this must be a clean 503 on the request path, never an
        // ApplicationContext startup failure -- there is no ApplicationContext here, so a bean
        // construction that once resolved eagerly would have made this test impossible to write
        // (the controller wouldn't have survived its own constructor).
        authenticateAs(TENANT, "ADMIN");

        var exception = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> controller(modelWithoutIdentityPack()).createUser(
                        new CreateUserController.CreateUserRequest(
                                "bob", "Bob", "s3cret!-horse", null, "USER", null, null),
                        null));

        assertEquals(503, exception.getStatusCode().value());
    }

    @Test
    void missingRequiredFieldReturns400() {
        authenticateAs(TENANT, "ADMIN");

        var response = controller(identityModel()).createUser(
                new CreateUserController.CreateUserRequest(
                        "  ", "Bob", "s3cret!-horse", null, null, null, null),
                null);

        assertEquals(400, response.getStatusCode().value());
        assertEquals("missing_required_field", response.getBody().get("error"));
    }

    @Test
    void aRequestThatNamesNoRoleIsRefusedAndCreatesNothing() throws Exception {
        createSchema();
        authenticateAs(TENANT, "ADMIN");

        for (List<String> roleNames : java.util.Arrays.asList(null, List.<String>of(), List.of("  "))) {
            var response = controller(identityModel()).createUser(new CreateUserController.CreateUserRequest(
                    "bob", "Bob", "s3cret!-horse", null, null, null, null, roleNames), null);
            assertEquals(400, response.getStatusCode().value(), String.valueOf(roleNames));
            assertEquals("missing_required_field", response.getBody().get("error"));
        }
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement();
             var rs = s.executeQuery("SELECT COUNT(*) FROM identity_users")) {
            assertTrue(rs.next());
            assertEquals(0, rs.getInt(1), "no account is written");
        }
    }

    @Test
    void weakPasswordIsRejectedByThePolicy() {
        authenticateAs(TENANT, "ADMIN");

        var tooShort = controller(identityModel()).createUser(
                new CreateUserController.CreateUserRequest("bob", "Bob", "abc", null, "USER", null, null), null);
        assertEquals(400, tooShort.getStatusCode().value());
        assertEquals("password_too_short", tooShort.getBody().get("error"));
        assertEquals(8, tooShort.getBody().get("minLength"));

        var common = controller(identityModel()).createUser(
                new CreateUserController.CreateUserRequest("bob", "Bob", "password123", null, "USER", null, null), null);
        assertEquals("password_too_common", common.getBody().get("error"));
    }

    @Test
    void usernameTakenReturns409() throws Exception {
        createSchema();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO identity_users (id, username, display_name, active, tenant_id) VALUES "
                        + "(RANDOM_UUID(), 'ada', 'Ada', TRUE, ?)")) {
            ps.setString(1, TENANT);
            ps.executeUpdate();
        }
        authenticateAs(TENANT, "ADMIN");

        var response = controller(identityModel()).createUser(
                new CreateUserController.CreateUserRequest(
                        "ada", "Ada Two", "s3cret!-horse", null, "USER", null, null),
                null);

        assertEquals(409, response.getStatusCode().value());
        assertEquals("username_taken", response.getBody().get("error"));
    }

    @Test
    void successfulCreateInsertsUserRoleCredentialAndAutoRegistersTenant() throws Exception {
        createSchema();
        authenticateAs(TENANT, "ADMIN");

        var response = controller(identityModel()).createUser(
                new CreateUserController.CreateUserRequest(
                        "bob", "Bob", "s3cret!-horse", "bob@example.test", "ADMIN", null, null),
                null);

        assertEquals(201, response.getStatusCode().value());
        Map<String, Object> body = response.getBody();
        assertNotNull(body);
        assertEquals("bob", body.get("username"));
        assertEquals(TENANT, body.get("tenantId"));
        assertEquals("ADMIN", body.get("roleName"));

        try (Connection c = dataSource.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT display_name, email FROM identity_users WHERE username = ? AND tenant_id = ?")) {
                ps.setString(1, "bob");
                ps.setString(2, TENANT);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next(), "identity user row must exist");
                    assertEquals("Bob", rs.getString(1));
                    assertEquals("bob@example.test", rs.getString(2));
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT COUNT(*) FROM identity_user_roles ur JOIN identity_roles r ON ur.role_id = r.id "
                            + "WHERE r.name = 'ADMIN' AND r.tenant_id = ?")) {
                ps.setString(1, TENANT);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertEquals(1, rs.getInt(1), "the new user must be linked to an ADMIN role row");
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT senha_hash FROM usuarios WHERE tenant_id = ?")) {
                ps.setString(1, TENANT);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next(), "credential row must exist");
                    assertTrue(PasswordHasher.verify("s3cret!-horse", rs.getString(1)),
                            "the stored hash must verify against the plaintext password submitted");
                }
            }
            // First-run tenant auto-registration (IdentityProvisioning.ensureTenantRegistered),
            // exercised as a side effect of insertIdentityUser -- proves the belt-and-suspenders
            // real-time registration path fires from THIS controller, not just from
            // TenantAutoRegistrationRunner's separate boot-time reconciliation sweep.
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT COUNT(*) FROM npdev_tenant WHERE tenant_id = ?")) {
                ps.setString(1, TENANT);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertEquals(1, rs.getInt(1), "the tenant must be auto-registered on first user provisioning");
                }
            }
        }
    }

    private static final class SingleConnectionUrlDataSource implements DataSource {
        private final String url;

        private SingleConnectionUrlDataSource(String url) {
            this.url = url;
        }

        @Override public Connection getConnection() throws SQLException { return DriverManager.getConnection(url); }
        @Override public Connection getConnection(String u, String p) throws SQLException { return DriverManager.getConnection(url, u, p); }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter out) { }
        @Override public void setLoginTimeout(int seconds) { }
        @Override public int getLoginTimeout() { return 0; }
        @Override public Logger getParentLogger() { return Logger.getLogger(getClass().getName()); }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { throw new SQLException("not a wrapper"); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }

    @Test
    void roleNamesGivesTheNewLoginEveryRoleUnderTheModelsSpelling() throws Exception {
        createSchema();
        authenticateAs(TENANT, "ADMIN");
        CompiledModel model = identityModelWithRoles(new CompiledRole("Member", List.of("EXECUTE_FLOW")));

        var response = controller(model).createUser(new CreateUserController.CreateUserRequest(
                "tavo", "Tavo", "pw-1-correct-horse", null, null, null, null, List.of("MEMBER", "user")), null);

        assertEquals(201, response.getStatusCode().value());
        assertEquals(List.of("Member", "USER"), response.getBody().get("roleNames"));
        assertEquals(List.of("Member", "USER"), rolesInDb("tavo"));
    }

    @Test
    void tenantAdminAssignsAndRevokesDeclaredRoles() throws Exception {
        createSchema();
        authenticateAs(TENANT, "ADMIN");
        CompiledModel model = identityModelWithRoles(
                new CompiledRole("Member", List.of("EXECUTE_FLOW")), new CompiledRole("Curator", List.of("READ_AUDIT")));
        CreateUserController controller = controller(model);
        controller.createUser(new CreateUserController.CreateUserRequest(
                "tavo", "Tavo", "pw-1-correct-horse", null, "member", null, null), null);

        var assigned = controller.assignRoles("tavo",
                new CreateUserController.AssignRolesRequest(List.of("curator", "Member")), null);
        assertEquals(200, assigned.getStatusCode().value());
        assertEquals(List.of("Curator", "Member"), assigned.getBody().get("roleNames"),
                "an already-held role is skipped, not duplicated");

        var revoked = controller.revokeRole("tavo", "MEMBER", null);
        assertEquals(200, revoked.getStatusCode().value());
        assertEquals(List.of("Curator"), rolesInDb("tavo"));

        assertEquals(404, controller.revokeRole("tavo", "Member", null).getStatusCode().value());
        assertEquals(404, controller.assignRoles("nobody",
                new CreateUserController.AssignRolesRequest(List.of("Member")), null).getStatusCode().value());
    }

    @Test
    void aTenantAdminCannotMintThePlatformRole() throws Exception {
        createSchema();
        authenticateAs(TENANT, "ADMIN");
        // Even a model that declares a role with that name must not let a tenant hand it out.
        CompiledModel model = identityModelWithRoles(new CompiledRole("superuser", List.of("EXECUTE_FLOW")));
        CreateUserController controller = controller(model);

        for (String spelling : List.of("superuser", " SuperUser ", "SUPERUSER")) {
            var created = controller.createUser(new CreateUserController.CreateUserRequest(
                    "mallory", "Mallory", "pw-1-correct-horse", null, null, null, null, List.of(spelling)), null);
            assertEquals(400, created.getStatusCode().value(), spelling);
            assertEquals("role_not_allowed", created.getBody().get("error"));
        }
        assertEquals(List.of(), rolesInDb("mallory"));

        controller.createUser(new CreateUserController.CreateUserRequest(
                "tavo", "Tavo", "pw-1-correct-horse", null, "USER", null, null), null);
        var assigned = controller.assignRoles("tavo",
                new CreateUserController.AssignRolesRequest(List.of("superuser")), null);
        assertEquals(400, assigned.getStatusCode().value());
        assertEquals(List.of("USER"), rolesInDb("tavo"));
    }

    /** The second road in: a tenant ADMIN writing the identity rows through the concepts' own API. */
    @Test
    void aPlatformRoleRowInTheIdentityTablesGrantsNothing() throws Exception {
        createSchema();
        authenticateAs(TENANT, "ADMIN");
        CompiledModel model = identityModel();
        controller(model).createUser(new CreateUserController.CreateUserRequest(
                "tavo", "Tavo", "pw-1-correct-horse", null, "USER", null, null), null);
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO identity_roles (id, name, tenant_id) VALUES "
                    + "('00000000-0000-0000-0000-000000000001', 'SuperUser', '" + TENANT + "')");
            s.execute("INSERT INTO identity_user_roles (id, user_id, role_id, tenant_id) SELECT "
                    + "'00000000-0000-0000-0000-000000000002', id, '00000000-0000-0000-0000-000000000001', '"
                    + TENANT + "' FROM identity_users WHERE username = 'tavo'");
        }

        assertEquals(List.of("SuperUser", "USER"), rolesInDb("tavo"), "the row is there");
        assertEquals(Set.of("USER"), IdentityRoleLookup.rolesFor(
                dataSource, IdentityPackTableNames.tryResolve(model).orElseThrow(), TENANT, "tavo"));
    }

    @Test
    void assignRejectsRolesTheModelDoesNotDeclare() throws Exception {
        createSchema();
        authenticateAs(TENANT, "ADMIN");
        CompiledModel model = identityModelWithRoles(new CompiledRole("Member", List.of("EXECUTE_FLOW")));
        CreateUserController controller = controller(model);
        controller.createUser(new CreateUserController.CreateUserRequest(
                "tavo", "Tavo", "pw-1-correct-horse", null, "Member", null, null), null);

        var response = controller.assignRoles("tavo",
                new CreateUserController.AssignRolesRequest(List.of("Member", "Overlord")), null);

        assertEquals(400, response.getStatusCode().value());
        assertEquals("role_not_declared_by_model", response.getBody().get("error"));
        assertEquals(List.of("Overlord"), response.getBody().get("rejected"));
        assertEquals(List.of("Member"), rolesInDb("tavo"), "a rejected request changes nothing");
    }

    private void addUser(CreateUserController controller, String username, String role) {
        assertEquals(201, controller.createUser(new CreateUserController.CreateUserRequest(
                username, username, "pw-1-correct-horse", null, role, null, null), null).getStatusCode().value());
    }

    private List<AuditRecord> audit() {
        return auditLogStore.search(AuditQuery.emptyForTenant(TENANT));
    }

    private AuditRecord audited(String action, String outcome, String targetUser) {
        return audit().stream()
                .filter(record -> action.equals(record.action()) && outcome.equals(record.outcome())
                        && targetUser.equals(record.resourceId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no " + outcome + " " + action + " for " + targetUser));
    }

    @Test
    void theLastActiveAdministratorKeepsTheRole() throws Exception {
        createSchema();
        authenticateAs(TENANT, "ADMIN");
        CreateUserController controller = controller(identityModel());
        addUser(controller, "alice", "ADMIN");
        addUser(controller, "bob", "ADMIN");
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("UPDATE identity_users SET active = FALSE WHERE username = 'bob'");
        }

        var refused = controller.revokeRole("alice", "admin", null);

        assertEquals(409, refused.getStatusCode().value(), "a deactivated administrator does not count");
        assertEquals("last_admin", refused.getBody().get("error"));
        assertEquals(List.of("ADMIN"), rolesInDb("alice"));
        assertEquals("last_admin", audited("tenant_user.roles", "DENY", "alice").reasonCode());
        assertEquals(200, controller.revokeRole("bob", "ADMIN", null).getStatusCode().value(),
                "taking ADMIN from a deactivated account removes no active administrator");

        addUser(controller, "carol", "ADMIN");
        assertEquals(200, controller.revokeRole("alice", "ADMIN", null).getStatusCode().value());
        assertEquals(List.of(), rolesInDb("alice"));
    }

    @Test
    void nobodyRemovesTheirOwnAdminRole() throws Exception {
        createSchema();
        authenticateAs(TENANT, "ADMIN");
        CompiledModel model = identityModelWithRoles(new CompiledRole("Member", List.of("EXECUTE_FLOW")));
        CreateUserController controller = controller(model);
        // "caller" is the signed-in user of authenticateAs.
        addUser(controller, "caller", "ADMIN");
        addUser(controller, "bob", "ADMIN");
        controller.assignRoles("caller", new CreateUserController.AssignRolesRequest(List.of("Member")), null);

        var refused = controller.revokeRole("caller", "Admin", null);

        assertEquals(409, refused.getStatusCode().value());
        assertEquals("cannot_remove_own_admin", refused.getBody().get("error"));
        assertEquals(List.of("ADMIN", "Member"), rolesInDb("caller"));
        assertEquals("cannot_remove_own_admin",
                audited("tenant_user.roles", "DENY", "caller").reasonCode());
        assertEquals(200, controller.revokeRole("caller", "Member", null).getStatusCode().value(),
                "another role of one's own can go");
    }

    @Test
    void twoRemovalsAtTheSameMomentCannotLeaveNoAdministrator() throws Exception {
        createSchema();
        authenticateAs(TENANT, "ADMIN");
        CreateUserController controller = controller(identityModel());
        addUser(controller, "alice", "ADMIN");
        addUser(controller, "bob", "ADMIN");
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (Connection holder = dataSource.getConnection()) {
            // Hold the lock both removals must take, so both are under way before either can count.
            holder.setAutoCommit(false);
            try (PreparedStatement ps = holder.prepareStatement(
                    "UPDATE identity_roles SET name = name WHERE tenant_id = 'acme' AND UPPER(name) = 'ADMIN'")) {
                assertEquals(1, ps.executeUpdate());
            }
            var first = threads.submit(() -> controller.revokeRole("alice", "ADMIN", null));
            var other = threads.submit(() -> controller.revokeRole("bob", "ADMIN", null));
            Thread.sleep(500);
            assertFalse(first.isDone() || other.isDone(), "both wait for the administrators lock");
            holder.commit();

            assertEquals(Set.of(200, 409), Set.of(
                    first.get(10, TimeUnit.SECONDS).getStatusCode().value(),
                    other.get(10, TimeUnit.SECONDS).getStatusCode().value()));
        } finally {
            threads.shutdownNow();
        }
        assertEquals(1, rolesInDb("alice").size() + rolesInDb("bob").size());
    }

    @Test
    void grantsAndRemovalsAreAudited() throws Exception {
        createSchema();
        authenticateAs(TENANT, "ADMIN");
        CompiledModel model = identityModelWithRoles(new CompiledRole("Member", List.of("EXECUTE_FLOW")));
        CreateUserController controller = controller(model);

        addUser(controller, "tavo", "USER");
        controller.assignRoles("tavo", new CreateUserController.AssignRolesRequest(List.of("Member")), null);
        assertEquals("USER", audited("tenant_user.create", "OK", "tavo").tags().get("roles"));
        AuditRecord granted = audited("tenant_user.roles", "OK", "tavo");
        assertEquals("caller", granted.actorId());
        assertEquals("USER", granted.tags().get("before"));
        assertEquals("Member,USER", granted.tags().get("after"));

        controller.revokeRole("tavo", "Member", null);
        assertTrue(audit().stream().anyMatch(record -> "tenant_user.roles".equals(record.action())
                && "Member,USER".equals(record.tags().get("before"))
                && "USER".equals(record.tags().get("after"))), "the removal is recorded");

        controller.createUser(new CreateUserController.CreateUserRequest(
                "mallory", "Mallory", "pw-1-correct-horse", null, "superuser", null, null), null);
        assertEquals("role_not_allowed", audited("tenant_user.create", "DENY", "mallory").reasonCode());
    }

    @Test
    void roleEndpointsRequireAdmin() {
        authenticateAs(TENANT, "USER");
        CreateUserController controller = controller(identityModel());
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> controller.assignRoles(
                "tavo", new CreateUserController.AssignRolesRequest(List.of("USER")), null));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> controller.revokeRole("tavo", "USER", null));
    }
}
