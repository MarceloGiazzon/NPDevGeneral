package com.finalexec.auth;

import com.finalexec.config.ModelHolder;
import com.finalexec.db.ServerEngineStandIn;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.CapabilityRegistry;
import com.npdev.kernel.RegistryCapabilityDispatcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An identity timestamp means the same instant whatever time zone the server process runs in. */
class IdentityTimestampsOnSqlServerTest {

    private static final String TENANT = "acme";

    private TimeZone previousZone;
    private String url;

    @BeforeEach
    void setUp() throws Exception {
        previousZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("America/Sao_Paulo"));
        url = "jdbc:h2:mem:identity-timestamps-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        sql("CREATE TABLE identity_users (id UUID PRIMARY KEY, tenant_id VARCHAR(120), username VARCHAR(120), "
                + "token_version INT)");
        sql("CREATE TABLE identity_v1_password_reset_tokens (id UUID PRIMARY KEY, user_id UUID, "
                + "token_hash VARCHAR(64), expires_at TIMESTAMP WITH TIME ZONE, used_at TIMESTAMP WITH TIME ZONE, "
                + "tenant_id VARCHAR(120))");
        sql("CREATE TABLE usuarios (id UUID PRIMARY KEY, user_id UUID, senha_hash VARCHAR(200), "
                + "tenant_id VARCHAR(120))");
    }

    @AfterEach
    void restoreZone() {
        TimeZone.setDefault(previousZone);
    }

    @Test
    void aFreshResetLinkIsAcceptedOnSqlServer() throws Exception {
        assertFreshLinkAccepted(ServerEngineStandIn.sqlServer(url));
    }

    @Test
    void aFreshResetLinkIsAcceptedAndKeepsItsInstantOnH2() throws Exception {
        assertFreshLinkAccepted(new DriverManagerDataSource(url));
    }

    private void assertFreshLinkAccepted(DataSource dataSource) throws Exception {
        UUID userId = UUID.randomUUID();
        sql("INSERT INTO identity_users VALUES ('" + userId + "', '" + TENANT + "', 'ada', 0)");
        sql("INSERT INTO usuarios VALUES (RANDOM_UUID(), '" + userId + "', 'old', '" + TENANT + "')");
        Instant expiresAt = Instant.now().plus(Duration.ofMinutes(30));
        try (Connection connection = dataSource.getConnection()) {
            OneTimeTokens.insert(connection, "identity_v1_password_reset_tokens", userId,
                    OneTimeTokens.sha256Hex("raw-token"), expiresAt, TENANT);
        }
        try (Connection connection = DriverManager.getConnection(url);
             Statement s = connection.createStatement();
             ResultSet rs = s.executeQuery("SELECT expires_at FROM identity_v1_password_reset_tokens")) {
            rs.next();
            Instant stored = rs.getTimestamp(1).toInstant();
            assertTrue(Duration.between(stored, expiresAt).abs().toSeconds() < 2,
                    "stored " + stored + " for " + expiresAt);
        }

        CapabilityRegistry registry = new CapabilityRegistry();
        PasswordResetController controller = new PasswordResetController(dataSource, registry,
                new RegistryCapabilityDispatcher(registry), new ModelHolder(model()),
                "usuarios", "user_id", "senha_hash", "");
        var response = controller.confirmReset(
                new PasswordResetController.ConfirmResetRequest("raw-token", "brand-new-password", TENANT));

        assertEquals(200, response.getStatusCode().value(), String.valueOf(response.getBody()));
    }

    private void sql(String statement) throws Exception {
        try (Connection connection = DriverManager.getConnection(url); Statement s = connection.createStatement()) {
            s.execute(statement);
        }
    }

    private static CompiledModel model() {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        for (String[] concept : new String[][] {
                {"User", "identity_users"},
                {"Role", "identity_roles"},
                {"UserRole", "identity_user_roles"},
                {"UserRolePermission", "identity_user_role_permissions"},
                {"PasswordResetToken", "identity_v1_password_reset_tokens"}}) {
            concepts.put("identity::" + concept[0],
                    new CompiledConcept(concept[0], concept[0], concept[1], List.of()));
        }
        return new CompiledModel("test", "1.0.0", concepts);
    }
}
