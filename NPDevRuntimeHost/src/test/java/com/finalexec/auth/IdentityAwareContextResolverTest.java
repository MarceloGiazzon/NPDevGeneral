package com.finalexec.auth;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.ports.AuthenticatedContextResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Verifies the supplement-with-fallback contract: when an identity user exists for the (tenant, actor), what is
 * stored is authoritative -- including no role at all; with no identity row the delegate's claim-roles stand.
 */
class IdentityAwareContextResolverTest {

    // Delegate that mimics the api-key/JWT path: tenant + actor + the claim-roles (USER unless a test names one).
    private static final AuthenticatedContextResolver CLAIMS_DELEGATE = (claims, headers) ->
            ExecutionContext.of(String.valueOf(claims.get("tenant_id")), String.valueOf(claims.get("actor_id")))
                    .withRoles(Set.of(String.valueOf(claims.getOrDefault("role", "USER"))));

    private DataSource dataSource;
    private IdentityAwareContextResolver resolver;

    @BeforeEach
    void setUp() throws SQLException {
        String url = "jdbc:h2:mem:" + getClass().getSimpleName() + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        dataSource = new SingleConnectionUrlDataSource(url);
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE identity_users (id UUID PRIMARY KEY, username VARCHAR(120), active BOOLEAN, tenant_id VARCHAR(120), token_version INT)");
            s.execute("CREATE TABLE identity_roles (id UUID PRIMARY KEY, name VARCHAR(120), tenant_id VARCHAR(120))");
            s.execute("CREATE TABLE identity_user_roles (id UUID PRIMARY KEY, user_id UUID, role_id UUID, tenant_id VARCHAR(120))");
            s.execute("INSERT INTO identity_users VALUES ('11111111-1111-1111-1111-111111111111','charlie',TRUE,'tenantx',2)");
            s.execute("INSERT INTO identity_users VALUES ('33333333-3333-3333-3333-333333333333','dormant',FALSE,'tenantx',NULL)");
            s.execute("INSERT INTO identity_users VALUES ('44444444-4444-4444-4444-444444444444','eve',TRUE,'tenantx',NULL)");
            s.execute("INSERT INTO identity_roles VALUES ('22222222-2222-2222-2222-222222222222','ADMIN','tenantx')");
            s.execute("INSERT INTO identity_user_roles VALUES ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa','11111111-1111-1111-1111-111111111111','22222222-2222-2222-2222-222222222222','tenantx')");
            s.execute("INSERT INTO identity_user_roles VALUES ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb','33333333-3333-3333-3333-333333333333','22222222-2222-2222-2222-222222222222','tenantx')");
        }
        resolver = new IdentityAwareContextResolver(CLAIMS_DELEGATE, new FixedProvider(dataSource), identityModel());
    }

    // REG-177: IdentityAwareContextResolver now resolves table names from a CompiledModel rather
    // than hardcoded literals -- this fabricates one matching this test's own H2 schema (see the
    // NpdevObservabilityConfigSensitiveFieldTest precedent for the same hand-built-CompiledModel
    // pattern). The map KEY (not the concept's own name) is what CompiledModel.findConcept matches.
    private static CompiledModel identityModel() {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put("identity::User", new CompiledConcept("User", "User", "identity_users", List.of()));
        concepts.put("identity::Role", new CompiledConcept("Role", "Role", "identity_roles", List.of()));
        concepts.put("identity::UserRole", new CompiledConcept("UserRole", "UserRole", "identity_user_roles", List.of()));
        concepts.put("identity::UserRolePermission",
                new CompiledConcept("UserRolePermission", "UserRolePermission", "identity_user_role_permissions", List.of()));
        return new CompiledModel("test", "1.0.0", concepts);
    }

    private ExecutionContext resolve(String tenant, String actor) {
        return resolver.resolveFromPrincipal(Map.of("tenant_id", tenant, "actor_id", actor), Map.of());
    }

    private ExecutionContext resolveWithTokenVersion(String tenant, String actor, int tv) {
        return resolver.resolveFromPrincipal(
                Map.of("tenant_id", tenant, "actor_id", actor, "tv", tv), Map.of());
    }

    @Test
    void persistedRolesOverrideClaimRolesForMatchingActiveUser() {
        assertEquals(Set.of("ADMIN"), resolve("tenantx", "charlie").roles());
    }

    @Test
    void fallsBackToClaimRolesWhenNoIdentityRecord() {
        assertEquals(Set.of("USER"), resolve("tenantx", "nobody").roles());
    }

    /** What an already issued token says, against what the database says now. */
    private ExecutionContext resolveClaimingAdmin(IdentityAwareContextResolver from, String tenant, String actor) {
        return from.resolveFromPrincipal(Map.of("tenant_id", tenant, "actor_id", actor, "role", "ADMIN"), Map.of());
    }

    @Test
    void aDeactivatedUserKeepsNoRoleFromTheToken() {
        assertEquals(Set.of("USER"), resolveClaimingAdmin(resolver, "tenantx", "dormant").roles());
    }

    @Test
    void aKnownUserWithNoRoleKeepsNoRoleFromTheToken() {
        assertEquals(Set.of("USER"), resolveClaimingAdmin(resolver, "tenantx", "eve").roles());
    }

    @Test
    void removingEveryRoleTakesTheTokensRolesAway() throws SQLException {
        assertEquals(Set.of("ADMIN"), resolveClaimingAdmin(resolver, "tenantx", "charlie").roles());
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("DELETE FROM identity_user_roles WHERE user_id = '11111111-1111-1111-1111-111111111111'");
        }
        ExecutionContext after = resolveClaimingAdmin(resolver, "tenantx", "charlie");
        assertEquals(Set.of("USER"), after.roles());
        assertFalse(after.hasRole("ADMIN"));
    }

    @Test
    void aCallerWithNoIdentityRowKeepsItsClaimRoles() {
        assertEquals(Set.of("ADMIN"), resolveClaimingAdmin(resolver, "tenantx", "nobody").roles());
    }

    @Test
    void aTransientDatabaseFaultRefusesTheRequest() {
        DataSource down = new SingleConnectionUrlDataSource("jdbc:h2:mem:never;IFEXISTS=TRUE") {
            @Override public Connection getConnection() throws SQLException {
                throw new SQLException("pool exhausted", "08001");
            }
        };
        IdentityAwareContextResolver faulty =
                new IdentityAwareContextResolver(CLAIMS_DELEGATE, new FixedProvider(down), identityModel());

        org.springframework.web.server.ResponseStatusException thrown = assertThrows(
                org.springframework.web.server.ResponseStatusException.class,
                () -> resolveClaimingAdmin(faulty, "tenantx", "charlie"));
        assertEquals(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, thrown.getStatusCode());
    }

    @Test
    void missingIdentityTablesLeaveTheClaimRoles() {
        IdentityAwareContextResolver noTables = new IdentityAwareContextResolver(
                CLAIMS_DELEGATE, new FixedProvider(emptyDataSource()), identityModel());
        assertEquals(Set.of("ADMIN"), resolveClaimingAdmin(noTables, "tenantx", "charlie").roles());
    }

    @Test
    void identityLookupIsTenantScoped() {
        // Same actor name, different tenant: no identity match -> claim-roles stand.
        assertEquals(Set.of("ADMIN"), resolveClaimingAdmin(resolver, "othertenant", "charlie").roles());
    }

    @Test
    void fallsBackWhenIdentityPackNotComposed() {
        // REG-177: "identity tables absent" now means the app's own CompiledModel doesn't compose
        // the identity pack at all (checked once at construction, not per-request) -- an empty
        // CompiledModel is the faithful equivalent of the old "physically empty database" fixture.
        IdentityAwareContextResolver noIdentityPack = new IdentityAwareContextResolver(
                CLAIMS_DELEGATE, new FixedProvider(emptyDataSource()), new CompiledModel("test", "1.0.0", Map.of()));
        assertEquals(Set.of("USER"), noIdentityPack.resolveFromPrincipal(
                Map.of("tenant_id", "tenantx", "actor_id", "charlie"), Map.of()).roles());
    }

    @Test
    void tokenWithCurrentVersionIsAccepted() {
        assertEquals(Set.of("ADMIN"), resolveWithTokenVersion("tenantx", "charlie", 2).roles());
    }

    @Test
    void tokenWithStaleVersionIsRejected() {
        org.springframework.web.server.ResponseStatusException thrown = org.junit.jupiter.api.Assertions.assertThrows(
                org.springframework.web.server.ResponseStatusException.class,
                () -> resolveWithTokenVersion("tenantx", "charlie", 1));
        assertEquals(org.springframework.http.HttpStatus.UNAUTHORIZED, thrown.getStatusCode());
    }

    @Test
    void tokenWithNoTvClaimIsNeverRejected() {
        // Pre-LNCH-4 tokens (minted before revocation existed) carry no 'tv' claim at all -- must
        // keep working exactly as before, not be treated as "version 0 vs current 2" and rejected.
        assertEquals(Set.of("ADMIN"), resolve("tenantx", "charlie").roles());
    }

    @Test
    void nullStoredTokenVersionIsTreatedAsZero() {
        // 'eve' has a NULL token_version column (a pre-migration row, or a user who has never had
        // sessions revoked) -- a token minted with tv=0 must still be accepted.
        assertEquals(Set.of("USER"), resolveWithTokenVersion("tenantx", "eve", 0).roles());
    }

    private DataSource emptyDataSource() {
        return new SingleConnectionUrlDataSource(
                "jdbc:h2:mem:empty" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
    }

    private record FixedProvider(DataSource dataSource) implements ObjectProvider<DataSource> {
        @Override public DataSource getObject(Object... args) { return dataSource; }
        @Override public DataSource getObject() { return dataSource; }
        @Override public DataSource getIfAvailable() { return dataSource; }
        @Override public DataSource getIfAvailable(Supplier<DataSource> defaultSupplier) { return dataSource; }
        @Override public DataSource getIfUnique() { return dataSource; }
        @Override public DataSource getIfUnique(Supplier<DataSource> defaultSupplier) { return dataSource; }
    }

    private static class SingleConnectionUrlDataSource implements DataSource {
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
}
