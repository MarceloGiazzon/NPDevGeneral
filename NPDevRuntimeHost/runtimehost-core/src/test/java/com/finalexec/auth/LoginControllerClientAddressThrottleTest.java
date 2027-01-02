package com.finalexec.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The login throttle's per-IP arm keys on the address the nearest proxy appended to {@code X-Forwarded-For}, not on its
 * first entry: a caller who writes a different leading entry on every attempt must still fill ONE bucket. The per-user
 * arm is unchanged and covered elsewhere.
 */
class LoginControllerClientAddressThrottleTest {

    private static final String TENANT = "dev";
    private static final String PROXY_APPENDED = "203.0.113.50";

    @Test
    void spoofedLeadingForwardedForEntriesCannotBuyAFreshIpBucket() throws Exception {
        DataSource down = mock(DataSource.class);
        when(down.getConnection()).thenThrow(new SQLException("connection refused", "08001"));
        LoginController controller = new LoginController(down, new ObjectMapper(), new DefaultResourceLoader(),
                identityModel(), "usuarios", "user_id", "senha_hash",
                "classpath:npdev/security/test-jwt-private.pem", "https://issuer.npdev.test", "npdev-runtime-beta", 600L);

        // A spray: every attempt carries a different, caller-chosen leading entry in front of the proxy's own.
        for (int attempt = 0; attempt < LoginThrottle.IP_MAX_ATTEMPTS; attempt++) {
            ResponseEntity<Map<String, Object>> response = controller.login(
                    new LoginController.LoginRequest("", "", TENANT), behindProxy("198.51.100." + attempt + ", " + PROXY_APPENDED));
            assertEquals(401, response.getStatusCode().value(), "attempt " + attempt);
        }

        // The ceiling is reached for the proxy-appended address, whatever the caller writes in front of it...
        ResponseEntity<Map<String, Object>> locked = controller.login(
                new LoginController.LoginRequest("grace", "pw", TENANT), behindProxy("192.0.2.77, " + PROXY_APPENDED));
        assertEquals(429, locked.getStatusCode().value(), String.valueOf(locked.getBody()));
        assertEquals("too_many_attempts", locked.getBody().get("error"));

        // ...and a different client behind the same proxy is untouched (it reaches the identity store, which is down here).
        ResponseEntity<Map<String, Object>> other = controller.login(
                new LoginController.LoginRequest("grace", "pw", TENANT), behindProxy("203.0.113.51"));
        assertNotEquals(429, other.getStatusCode().value(), String.valueOf(other.getBody()));
        assertEquals(503, other.getStatusCode().value());
    }

    /** SEC-APPS-6: with no proxy configured, what a direct caller writes in the header picks nothing. */
    @Test
    void aDirectCallerCannotBuyAFreshIpBucketWithTheHeader() throws Exception {
        DataSource down = mock(DataSource.class);
        when(down.getConnection()).thenThrow(new SQLException("connection refused", "08001"));
        LoginController controller = new LoginController(down, new ObjectMapper(), new DefaultResourceLoader(),
                identityModel(), "usuarios", "user_id", "senha_hash",
                "classpath:npdev/security/test-jwt-private.pem", "https://issuer.npdev.test", "npdev-runtime-beta", 600L);

        for (int attempt = 0; attempt < LoginThrottle.IP_MAX_ATTEMPTS; attempt++) {
            controller.login(new LoginController.LoginRequest("", "", TENANT),
                    from("198.18.0.7", "198.51.100." + attempt));
        }

        ResponseEntity<Map<String, Object>> locked = controller.login(
                new LoginController.LoginRequest("grace", "pw", TENANT), from("198.18.0.7", "192.0.2.77"));
        assertEquals(429, locked.getStatusCode().value(), String.valueOf(locked.getBody()));
        ResponseEntity<Map<String, Object>> other = controller.login(
                new LoginController.LoginRequest("grace", "pw", TENANT), from("198.18.0.8", "198.51.100.1"));
        assertEquals(503, other.getStatusCode().value(), "another address is not locked");
    }

    /** A proxy on this machine (the case that needs no setting). */
    private static MockHttpServletRequest behindProxy(String forwardedFor) {
        return from("127.0.0.1", forwardedFor);
    }

    private static MockHttpServletRequest from(String peer, String forwardedFor) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/login");
        request.setRemoteAddr(peer);
        request.addHeader("X-Forwarded-For", forwardedFor);
        return request;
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
}
