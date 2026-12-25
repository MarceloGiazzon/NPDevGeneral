package com.finalexec.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.mock.web.MockHttpServletRequest;

/** What a caller with no credential reaches in a sign-in app. Extend the list only on purpose. */
class JwtBearerAuthFilterAnonymousPathsTest {

    private final JwtBearerAuthFilter filter = new JwtBearerAuthFilter(
            new ObjectMapper(), new DefaultResourceLoader(), "issuer", "audience", "");

    @Test
    void theAnonymousApiPathsAreExactlyThese() {
        assertEquals(Set.of(
                "/api/auth/mode",
                "/api/auth/login",
                "/api/auth/login/mfa",
                "/api/auth/logout",
                "/api/auth/password-reset/request",
                "/api/auth/password-reset/confirm",
                "/api/auth/signup",
                "/api/auth/oauth/config"), JwtBearerAuthFilter.ANONYMOUS_API_PATHS);
        for (String path : JwtBearerAuthFilter.ANONYMOUS_API_PATHS) {
            assertTrue(open(path), path);
            assertTrue(open(path.replace("/api/", "/api/v1/")), "v1 " + path);
            assertFalse(open(path + "/x"), "below " + path);
        }
    }

    @Test
    void everythingThatCreatesAUserNeedsACredential() {
        for (String path : List.of("/api/auth/bootstrap-admin", "/api/v1/auth/bootstrap-admin",
                "/api/auth/create-user", "/api/auth/invite", "/api/admin/tenant-admins", "/api/admin/tenants",
                "/api/%61dmin/tenant-admins", "/api;x=1/admin/tenant-admins", "/%61pi/auth/create-user")) {
            assertFalse(open(path), path);
        }
    }

    private boolean open(String path) {
        return filter.shouldNotFilter(new MockHttpServletRequest("POST", path));
    }
}
