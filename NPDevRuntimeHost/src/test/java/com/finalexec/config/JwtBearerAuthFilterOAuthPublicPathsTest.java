package com.finalexec.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * SURF-8: the OAuth endpoints of the MCP connector are anonymous by design. An anonymous request must reach
 * the controller on EVERY one of them -- also when it carries a stale session cookie or a junk Authorization
 * header, which is exactly what a browser sent to /oauth/authorize by Claude may carry -- while the consent
 * DATA endpoints under /api/ and near-miss paths stay authenticated.
 */
class JwtBearerAuthFilterOAuthPublicPathsTest {

    private final JwtBearerAuthFilter filter = new JwtBearerAuthFilter(
            new ObjectMapper(), new DefaultResourceLoader(), "issuer", "audience", "");

    private static final List<String> PUBLIC = List.of(
            "/.well-known/oauth-protected-resource/api/mcp",
            "/.well-known/oauth-protected-resource",
            "/.well-known/oauth-authorization-server",
            "/oauth/register",
            "/oauth/authorize",
            "/oauth/token",
            "/oauth/revoke",
            "/oauth-consent.html");

    private static MockHttpServletRequest request(String method, String path) {
        return new MockHttpServletRequest(method, path);
    }

    @Test
    void theExemptListIsExactlyTheContractsEndpointsPlusTheConsentShell() {
        assertEquals(java.util.Set.copyOf(PUBLIC), JwtBearerAuthFilter.MCP_OAUTH_PUBLIC_PATHS);
    }

    @Test
    void everyOAuthEndpointIsReachableAnonymously() throws Exception {
        for (String path : PUBLIC) {
            for (String method : new String[]{"GET", "POST"}) {
                assertNotNull(chainOf(request(method, path)), method + " " + path + " must reach the controller");
            }
        }
    }

    private Object chainOf(MockHttpServletRequest request) throws Exception {
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, new MockHttpServletResponse(), chain);
        return chain.getRequest();
    }

    @Test
    void aStaleSessionCookieOrJunkAuthorizationHeaderDoesNotTurnTheOAuthPagesInto401() throws Exception {
        for (String path : PUBLIC) {
            MockHttpServletRequest stale = request("GET", path);
            stale.setCookies(new Cookie("npdev_jwt", "expired.stale.cookie"));
            assertNotNull(chainOf(stale), "stale cookie on " + path);

            MockHttpServletRequest junk = request("GET", path);
            junk.addHeader("Authorization", "Bearer junk");
            assertNotNull(chainOf(junk), "junk bearer on " + path);
        }
    }

    @Test
    void aCookiePostToTheTokenEndpointIsNotAskedForTheCsrfHeader() throws Exception {
        // The token / registration / revoke calls are made by a server (no cookie) -- and, were a cookie ever
        // present, the code or refresh token is the credential, not the cookie: no csrf_header_required.
        for (String path : List.of("/oauth/token", "/oauth/register", "/oauth/revoke")) {
            MockHttpServletRequest post = request("POST", path);
            post.setCookies(new Cookie("npdev_jwt", "a.b.c"));
            assertNotNull(chainOf(post), path);
        }
    }

    @Test
    void theConsentDataEndpointsAndNearMissPathsStayAuthenticated() throws Exception {
        for (String path : List.of("/api/oauth/consent/abc", "/api/oauth/connections", "/api/oauth/connections/x",
                "/oauth/token/", "/oauth/tokens", "/oauth/other", "/oauth/", "/oauth",
                "/.well-known/oauth-authorization-server/x", "/.well-known/other", "/oauth-consent.html/x",
                "/api/oauth/register")) {
            MockHttpServletRequest request = request("GET", path);
            // outside /api/ a request is only filtered when it carries a credential: give it a junk one
            request.addHeader("Authorization", "Bearer junk");
            MockFilterChain chain = new MockFilterChain();
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request, response, chain);
            assertNull(chain.getRequest(), path + " must still be authenticated");
            assertEquals(401, response.getStatus(), path);
        }
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request("GET", "/api/oauth/connections"), response, chain);
        assertNull(chain.getRequest(), "no credential on the consent data API");
        assertEquals(401, response.getStatus());
    }
}
