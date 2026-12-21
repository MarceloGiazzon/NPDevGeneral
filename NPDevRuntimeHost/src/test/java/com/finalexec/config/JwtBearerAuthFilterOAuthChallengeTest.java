package com.finalexec.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SURF-8: the 401 on {@code /api/mcp} that starts Claude's OAuth flow. With OAuth enabled and no credential
 * the response is exactly {@code WWW-Authenticate: Bearer resource_metadata="..."}; a token that was
 * presented and failed validation adds {@code error="invalid_token", }. Never for another path, never when
 * OAuth is off, and the JSON body stays the one every other 401 has.
 */
class JwtBearerAuthFilterOAuthChallengeTest {

    private static final String METADATA = "https://rides.example.com/.well-known/oauth-protected-resource/api/mcp";
    private static final String CHALLENGE = "Bearer resource_metadata=\"" + METADATA + "\"";
    private static final String INVALID_TOKEN_CHALLENGE =
            "Bearer error=\"invalid_token\", resource_metadata=\"" + METADATA + "\"";

    private static JwtBearerAuthFilter filter(Function<jakarta.servlet.http.HttpServletRequest, String> provider) {
        return new JwtBearerAuthFilter(new ObjectMapper(), new DefaultResourceLoader(), "issuer", "audience", "", provider);
    }

    private static MockHttpServletRequest mcp(String method) {
        return new MockHttpServletRequest(method, "/api/mcp");
    }

    private static MockHttpServletResponse run(JwtBearerAuthFilter filter, MockHttpServletRequest request,
                                               MockFilterChain chain) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response;
    }

    @Test
    void noCredentialOnTheMcpEndpointCarriesTheResourceMetadataChallenge() throws Exception {
        for (String method : new String[]{"POST", "GET"}) {
            MockFilterChain chain = new MockFilterChain();
            MockHttpServletResponse response = run(filter(request -> METADATA), mcp(method), chain);
            assertEquals(401, response.getStatus(), method);
            assertEquals(CHALLENGE, response.getHeader("WWW-Authenticate"), method);
            assertEquals("{\"error\":\"missing_bearer_token\"}", response.getContentAsString(), "body unchanged");
            assertNull(chain.getRequest(), "the controller is not reached");
        }
    }

    @Test
    void aPresentButInvalidTokenAddsErrorInvalidToken() throws Exception {
        JwtBearerAuthFilter filter = filter(request -> METADATA);
        MockHttpServletRequest garbage = mcp("POST");
        garbage.addHeader("Authorization", "Bearer not-a-jwt");
        MockHttpServletResponse response = run(filter, garbage, new MockFilterChain());
        assertEquals(401, response.getStatus());
        assertEquals(INVALID_TOKEN_CHALLENGE, response.getHeader("WWW-Authenticate"));

        MockHttpServletRequest cookie = mcp("GET");
        cookie.setCookies(new Cookie("npdev_jwt", "a.b.c"));
        assertEquals(INVALID_TOKEN_CHALLENGE, run(filter, cookie, new MockFilterChain()).getHeader("WWW-Authenticate"));
    }

    @Test
    void anUnsupportedSchemeOrAnEmptyBearerIsNoCredentialNotAnInvalidToken() throws Exception {
        JwtBearerAuthFilter filter = filter(request -> METADATA);
        MockHttpServletRequest basic = mcp("POST");
        basic.addHeader("Authorization", "Basic dXNlcjpwYXNz");
        assertEquals(CHALLENGE, run(filter, basic, new MockFilterChain()).getHeader("WWW-Authenticate"));

        MockHttpServletRequest empty = mcp("POST");
        empty.addHeader("Authorization", "Bearer ");
        assertEquals(CHALLENGE, run(filter, empty, new MockFilterChain()).getHeader("WWW-Authenticate"));
    }

    @Test
    void noChallengeWhenOAuthIsOffOrNoProviderIsWired() throws Exception {
        MockHttpServletResponse off = run(filter(request -> null), mcp("POST"), new MockFilterChain());
        assertEquals(401, off.getStatus());
        assertNull(off.getHeader("WWW-Authenticate"));
        assertEquals("{\"error\":\"missing_bearer_token\"}", off.getContentAsString());

        assertNull(run(filter(request -> "  "), mcp("POST"), new MockFilterChain()).getHeader("WWW-Authenticate"));

        JwtBearerAuthFilter legacy = new JwtBearerAuthFilter(new ObjectMapper(), new DefaultResourceLoader(),
                "issuer", "audience", "");
        assertNull(run(legacy, mcp("POST"), new MockFilterChain()).getHeader("WWW-Authenticate"));
    }

    @Test
    void theProviderIsAskedPerRequestSoAModelReloadAppliesAtOnce() throws Exception {
        boolean[] oauth = {false};
        JwtBearerAuthFilter filter = filter(request -> oauth[0] ? METADATA : null);
        assertNull(run(filter, mcp("POST"), new MockFilterChain()).getHeader("WWW-Authenticate"));
        oauth[0] = true;
        assertNotNull(run(filter, mcp("POST"), new MockFilterChain()).getHeader("WWW-Authenticate"));
    }

    @Test
    void otherApiPathsNeverGetTheChallenge() throws Exception {
        JwtBearerAuthFilter filter = filter(request -> METADATA);
        for (String path : new String[]{"/api/things", "/api/mcp/extra", "/api/v1/mcp", "/api/oauth/connections",
                "/api/oauth/consent/abc"}) {
            MockHttpServletResponse response = run(filter, new MockHttpServletRequest("GET", path), new MockFilterChain());
            assertEquals(401, response.getStatus(), path);
            assertNull(response.getHeader("WWW-Authenticate"), path);
        }
    }

    @Test
    void theProviderReceivesTheRequestSoTheBaseCanComeFromIt() throws Exception {
        MockHttpServletRequest request = mcp("POST");
        request.setServerName("shop.example");
        MockHttpServletResponse response = run(filter(r -> "https://" + r.getServerName() + "/m"), request,
                new MockFilterChain());
        assertTrue(response.getHeader("WWW-Authenticate").endsWith("resource_metadata=\"https://shop.example/m\""));
    }
}
