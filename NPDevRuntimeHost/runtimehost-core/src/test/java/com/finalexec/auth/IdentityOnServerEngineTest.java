package com.finalexec.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.auth.mfa.MfaStore;
import com.finalexec.config.ModelHolder;
import com.finalexec.db.ServerEngineStandIn;
import com.npdev.adapters.mail.inproc.InProcMailCapabilityAdapter;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.kernel.CapabilityRegistry;
import com.npdev.kernel.RegistryCapabilityDispatcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Sign-in on an engine whose ids are text (SQL Server answers them as String, MySQL stores CHAR(36)):
 * ids are written through the engine's dialect and read back from text.
 */
class IdentityOnServerEngineTest {

    private static final String TENANT = "acme";

    private String url;
    private DataSource mysql;
    private DataSource textIds;
    private final IdentityPackTableNames tables = IdentityPackTableNames.resolve(model());

    @BeforeEach
    void setUp() throws Exception {
        url = "jdbc:h2:mem:server-engine-ids-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        mysql = ServerEngineStandIn.mysql(url);
        textIds = new DriverManagerDataSource(url);
        sql("CREATE TABLE identity_users (id CHAR(36) PRIMARY KEY, tenant_id VARCHAR(120), username VARCHAR(120), "
                + "display_name VARCHAR(200), email VARCHAR(200), active BOOLEAN, token_version INT)");
        sql("CREATE TABLE identity_roles (id CHAR(36) PRIMARY KEY, name VARCHAR(120), description VARCHAR(400), "
                + "tenant_id VARCHAR(120))");
        sql("CREATE TABLE identity_user_roles (id CHAR(36) PRIMARY KEY, user_id CHAR(36), role_id CHAR(36), "
                + "tenant_id VARCHAR(120))");
        sql("CREATE TABLE identity_user_sessions (id CHAR(36) PRIMARY KEY, tenant_id VARCHAR(120), "
                + "session_id VARCHAR(64), user_id CHAR(36), created_at TIMESTAMP WITH TIME ZONE, "
                + "last_seen_at TIMESTAMP WITH TIME ZONE, revoked_at TIMESTAMP WITH TIME ZONE, "
                + "user_agent VARCHAR(400), ip_address VARCHAR(80))");
        sql("CREATE TABLE identity_v1_password_reset_tokens (id CHAR(36) PRIMARY KEY, user_id CHAR(36), "
                + "token_hash VARCHAR(64), expires_at TIMESTAMP WITH TIME ZONE, used_at TIMESTAMP WITH TIME ZONE, "
                + "tenant_id VARCHAR(120))");
        sql("CREATE TABLE identity_user_mfa (id CHAR(36) PRIMARY KEY, user_id CHAR(36), secret VARCHAR(400), "
                + "enabled_at TIMESTAMP WITH TIME ZONE, last_used_step INT, recovery_codes VARCHAR(4000), "
                + "tenant_id VARCHAR(120))");
        sql("CREATE TABLE usuarios (id CHAR(36) PRIMARY KEY, user_id CHAR(36), senha_hash VARCHAR(200), "
                + "tenant_id VARCHAR(120))");
        sql("CREATE TABLE npdev_tenant (tenant_id VARCHAR(120) PRIMARY KEY, display_name VARCHAR(200), "
                + "status VARCHAR(50), created_at_ms BIGINT)");
    }

    @Test
    void anAccountWithItsRoleAndCredentialIsProvisioned() throws Exception {
        UUID userId = provision("ada", "correct-horse-battery");

        assertEquals(1, count("SELECT COUNT(*) FROM identity_users WHERE id = '" + userId + "' AND active = TRUE"));
        assertEquals(1, count("SELECT COUNT(*) FROM identity_user_roles WHERE user_id = '" + userId + "'"));
        assertEquals(1, count("SELECT COUNT(*) FROM usuarios WHERE user_id = '" + userId + "'"));
    }

    @Test
    void anExistingRoleIsReadBackFromItsTextId() throws Exception {
        UUID roleId = UUID.randomUUID();
        sql("INSERT INTO identity_roles VALUES ('" + roleId.toString().toUpperCase(Locale.ROOT)
                + "', 'ADMIN', 'd', '" + TENANT + "')");

        try (Connection connection = textIds.getConnection()) {
            assertEquals(roleId, IdentityProvisioning.findOrCreateRole(connection, tables, TENANT, "ADMIN", "d"));
        }
    }

    @Test
    void aOneTimeTokenIsStored() throws Exception {
        UUID userId = UUID.randomUUID();
        try (Connection connection = mysql.getConnection()) {
            OneTimeTokens.insert(connection, "identity_v1_password_reset_tokens", userId, "hash",
                    java.time.Instant.now().plusSeconds(60), TENANT);
        }

        assertEquals(1, count("SELECT COUNT(*) FROM identity_v1_password_reset_tokens WHERE user_id = '"
                + userId + "'"));
    }

    @Test
    void aSessionIsOpenedListedAndRevoked() throws Exception {
        provision("ada", "correct-horse-battery");

        String sessionId = UserSessionStore.open(mysql, tables, TENANT, "ada", "agent", "10.0.0.1");

        assertNotNull(sessionId, "the session row must be written");
        assertEquals(1, UserSessionStore.list(mysql, tables, TENANT, "ada").size());
        assertTrue(UserSessionStore.revokeOwned(mysql, tables, TENANT, "ada", sessionId));
        assertTrue(UserSessionStore.list(mysql, tables, TENANT, "ada").isEmpty());
    }

    @Test
    void twoStepEnrollmentRoundTrips() throws Exception {
        UUID userId = UUID.randomUUID();
        try (Connection connection = mysql.getConnection()) {
            MfaStore.upsertPending(connection, "identity_user_mfa", userId, TENANT, "secret");
            assertTrue(MfaStore.enable(connection, "identity_user_mfa", userId, TENANT, 1, List.of("one", "two")));
            assertTrue(MfaStore.isEnabled(connection, "identity_user_mfa", userId, TENANT));
            assertTrue(MfaStore.setLastUsedStep(connection, "identity_user_mfa", userId, TENANT, 2));
            assertTrue(MfaStore.consumeRecoveryCode(connection, "identity_user_mfa", userId, TENANT, "one"));
            assertEquals(List.of("two"),
                    MfaStore.find(connection, "identity_user_mfa", userId, TENANT).orElseThrow().recoveryCodeHashes());
            MfaStore.replaceRecoveryCodes(connection, "identity_user_mfa", userId, TENANT, List.of("three"));
            MfaStore.delete(connection, "identity_user_mfa", userId, TENANT);
            assertFalse(MfaStore.isEnabled(connection, "identity_user_mfa", userId, TENANT));
        }
    }

    @Test
    void aResetLinkIsConfirmedWhenTheTokenIdsAreText() throws Exception {
        UUID userId = UUID.randomUUID();
        sql("INSERT INTO identity_users VALUES ('" + userId + "', '" + TENANT + "', 'ada', 'Ada', "
                + "'ada@example.test', TRUE, 0)");
        sql("INSERT INTO usuarios VALUES ('" + UUID.randomUUID() + "', '" + userId + "', 'old', '" + TENANT + "')");
        sql("INSERT INTO identity_v1_password_reset_tokens VALUES ('" + UUID.randomUUID() + "', '" + userId + "', '"
                + OneTimeTokens.sha256Hex("raw-token") + "', DATEADD('MINUTE', 30, CURRENT_TIMESTAMP), NULL, '"
                + TENANT + "')");

        var response = resetController(textIds, new InProcMailCapabilityAdapter()).confirmReset(
                new PasswordResetController.ConfirmResetRequest("raw-token", "brand-new-password", TENANT));

        assertEquals(200, response.getStatusCode().value(), String.valueOf(response.getBody()));
    }

    @Test
    void aResetPasswordSignsInFromRequestToLogin() throws Exception {
        provision("ada", "correct-horse-battery");
        InProcMailCapabilityAdapter mail = new InProcMailCapabilityAdapter();
        PasswordResetController reset = resetController(mysql, mail);

        reset.requestReset(new PasswordResetController.RequestResetRequest("ada", TENANT), null);
        assertEquals(1, mail.deliveries().size(), "the reset mail must be sent");
        String body = String.valueOf(mail.deliveries().get(0).get("body"));
        String token = body.substring(body.indexOf(": ") + 2, body.indexOf('\n'));
        var confirmed = reset.confirmReset(
                new PasswordResetController.ConfirmResetRequest(token, "brand-new-password", TENANT));
        assertEquals(200, confirmed.getStatusCode().value(), String.valueOf(confirmed.getBody()));

        LoginController login = new LoginController(mysql, new ObjectMapper(), new DefaultResourceLoader(),
                model(), "usuarios", "user_id", "senha_hash",
                "classpath:npdev/security/test-jwt-private.pem", "https://issuer.npdev.test", "npdev", 600L);
        var signedIn = login.login(new LoginController.LoginRequest("ada", "brand-new-password", TENANT), null);

        assertEquals(200, signedIn.getStatusCode().value(), String.valueOf(signedIn.getBody()));
        assertEquals(1, count("SELECT COUNT(*) FROM identity_user_sessions"));
    }

    private UUID provision(String username, String password) throws Exception {
        UUID userId = UUID.randomUUID();
        try (Connection connection = mysql.getConnection()) {
            IdentityProvisioning.insertIdentityUser(
                    connection, tables, userId, username, username, username + "@example.test", TENANT);
            UUID roleId = IdentityProvisioning.findOrCreateRole(connection, tables, TENANT, "ADMIN", "d");
            IdentityProvisioning.insertUserRole(connection, tables, userId, roleId, TENANT);
            IdentityProvisioning.insertCredential(connection, "usuarios", "user_id", "senha_hash",
                    UUID.randomUUID(), userId, password, TENANT, null, null, null, null);
        }
        sql("UPDATE identity_users SET token_version = 0");
        return userId;
    }

    private static PasswordResetController resetController(DataSource dataSource, InProcMailCapabilityAdapter mail) {
        CapabilityRegistry registry = new CapabilityRegistry();
        registry.register("mail", "EmailCapability", "mail-inproc", mail);
        return new PasswordResetController(dataSource, registry, new RegistryCapabilityDispatcher(registry),
                new ModelHolder(model()), "usuarios", "user_id", "senha_hash", "");
    }

    private void sql(String statement) throws Exception {
        try (Connection connection = DriverManager.getConnection(url); Statement s = connection.createStatement()) {
            s.execute(statement);
        }
    }

    private int count(String query) throws Exception {
        try (Connection connection = DriverManager.getConnection(url);
             Statement s = connection.createStatement();
             ResultSet rs = s.executeQuery(query)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static CompiledModel model() {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        for (String[] concept : new String[][] {
                {"User", "identity_users"},
                {"Role", "identity_roles"},
                {"UserRole", "identity_user_roles"},
                {"UserRolePermission", "identity_user_role_permissions"},
                {"UserSession", "identity_user_sessions"},
                {"PasswordResetToken", "identity_v1_password_reset_tokens"}}) {
            concepts.put("identity::" + concept[0],
                    new CompiledConcept(concept[0], concept[0], concept[1], List.of()));
        }
        return new CompiledModel("test", "1.0.0", concepts);
    }
}
