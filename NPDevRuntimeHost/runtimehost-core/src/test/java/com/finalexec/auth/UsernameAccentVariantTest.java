package com.finalexec.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.config.ModelHolder;
import com.npdev.adapters.mail.inproc.InProcMailCapabilityAdapter;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.CapabilityRegistry;
import com.npdev.kernel.RegistryCapabilityDispatcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * On a collation that ignores accents (MySQL's usual one) a lookup by name also finds rows whose name
 * differs by an accent. Only the name itself, in any case, signs in or gets a reset mail.
 */
class UsernameAccentVariantTest {

    private static final String TENANT = "acme";
    private static final String ACCENTED = "adm\u00edn";

    private DataSource dataSource;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:username-accents-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        UUID userId = UUID.randomUUID();
        try (Connection connection = dataSource.getConnection(); Statement s = connection.createStatement()) {
            s.execute("SET COLLATION ENGLISH STRENGTH PRIMARY");
            s.execute("CREATE TABLE identity_users (id UUID PRIMARY KEY, tenant_id VARCHAR(120), "
                    + "username VARCHAR(120), email VARCHAR(200), active BOOLEAN, token_version INT)");
            s.execute("CREATE TABLE identity_roles (id UUID PRIMARY KEY, name VARCHAR(120), tenant_id VARCHAR(120))");
            s.execute("CREATE TABLE identity_user_roles (id UUID PRIMARY KEY, user_id UUID, role_id UUID, "
                    + "tenant_id VARCHAR(120))");
            s.execute("CREATE TABLE identity_v1_password_reset_tokens (id UUID PRIMARY KEY, user_id UUID, "
                    + "token_hash VARCHAR(64), expires_at TIMESTAMP, used_at TIMESTAMP, tenant_id VARCHAR(120))");
            s.execute("CREATE TABLE usuarios (id UUID PRIMARY KEY, user_id UUID, senha_hash VARCHAR(200), "
                    + "tenant_id VARCHAR(120))");
            s.execute("INSERT INTO identity_users VALUES ('" + userId + "', '" + TENANT
                    + "', 'admin', 'admin@example.test', TRUE, 0)");
            s.execute("INSERT INTO usuarios VALUES (RANDOM_UUID(), '" + userId + "', '"
                    + PasswordHasher.hash("correct-horse-battery") + "', '" + TENANT + "')");
        }
    }

    @Test
    void signInNeedsTheStoredNameInAnyCase() throws Exception {
        LoginController login = new LoginController(dataSource, new ObjectMapper(), new DefaultResourceLoader(),
                model(), "usuarios", "user_id", "senha_hash",
                "classpath:npdev/security/test-jwt-private.pem", "https://issuer.npdev.test", "npdev", 600L);

        var accented = login.login(new LoginController.LoginRequest(ACCENTED, "correct-horse-battery", TENANT), null);
        var upperCase = login.login(new LoginController.LoginRequest("ADMIN", "correct-horse-battery", TENANT), null);

        assertEquals(401, accented.getStatusCode().value(), String.valueOf(accented.getBody()));
        assertEquals(200, upperCase.getStatusCode().value(), String.valueOf(upperCase.getBody()));
        // What the sign-in goes on to write names the person as stored: anonymise looks for exactly that name.
        String claims = ((String) upperCase.getBody().get("token")).split("\\.")[1];
        assertEquals("admin", new ObjectMapper().readTree(Base64.getUrlDecoder().decode(claims)).path("sub").asText());
    }

    @Test
    void aResetMailNeedsTheStoredNameInAnyCase() {
        InProcMailCapabilityAdapter mail = new InProcMailCapabilityAdapter();
        CapabilityRegistry registry = new CapabilityRegistry();
        registry.register("mail", "EmailCapability", "mail-inproc", mail);
        PasswordResetController reset = new PasswordResetController(dataSource, registry,
                new RegistryCapabilityDispatcher(registry), new ModelHolder(model()),
                "usuarios", "user_id", "senha_hash", "");

        reset.requestReset(new PasswordResetController.RequestResetRequest(ACCENTED, TENANT), null);
        assertEquals(0, mail.deliveries().size(), "no mail for a name that differs by an accent");

        reset.requestReset(new PasswordResetController.RequestResetRequest("ADMIN", TENANT), null);
        assertEquals(1, mail.deliveries().size());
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
