package com.finalexec.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * SURF-2 (claude.ai connector, static token): Claude's custom-connector header auth needs a clean
 * HTTP 401 when the credential is missing or wrong, answered BEFORE any JSON-RPC processing.
 * {@code /api/mcp} is an ordinary {@code /api/*} route, so in an {@code auth.mode=jwt} app this
 * filter is the one that answers; this test pins that it does, with the real filter chain step
 * (not just {@code shouldNotFilter}), and that the controller behind it is never reached.
 */
class JwtBearerAuthFilterMcpNoCredentialTest {

    private final JwtBearerAuthFilter filter = new JwtBearerAuthFilter(
            new ObjectMapper(), new DefaultResourceLoader(), "issuer", "audience", "");

    private static boolean shouldNotFilter(JwtBearerAuthFilter filter, MockHttpServletRequest request) throws Exception {
        Method method = JwtBearerAuthFilter.class.getDeclaredMethod("shouldNotFilter", jakarta.servlet.http.HttpServletRequest.class);
        method.setAccessible(true);
        return (boolean) method.invoke(filter, request);
    }

    private static MockHttpServletRequest mcpPost() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/mcp");
        request.setContentType("application/json");
        request.setContent("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}".getBytes());
        return request;
    }

    private MockHttpServletResponse run(MockHttpServletRequest request, MockFilterChain chain) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response;
    }

    @Test
    void theMcpRouteIsFilteredLikeAnyOtherApiRoute() throws Exception {
        assertFalse(shouldNotFilter(filter, mcpPost()), "/api/mcp is not exempt from the bearer filter");
        assertFalse(shouldNotFilter(filter, new MockHttpServletRequest("POST", "/api/v1/mcp")));
    }

    @Test
    void aMcpPostWithNoCredentialIsAnHttp401AndNeverReachesTheController() throws Exception {
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletResponse response = run(mcpPost(), chain);

        assertEquals(401, response.getStatus());
        assertEquals("{\"error\":\"missing_bearer_token\"}", response.getContentAsString());
        assertEquals("application/json", response.getContentType());
        assertNull(chain.getRequest(), "the filter chain (and so the MCP controller) must not run");
    }

    @Test
    void anEncodedOrParameterisedApiPathAsksForTheSameCredential() throws Exception {
        for (String uri : new String[] {"/%61pi/mcp", "/api;x=1/mcp", "//api/mcp", "/a%70i/concepts/Order"}) {
            MockFilterChain chain = new MockFilterChain();

            MockHttpServletResponse response = run(new MockHttpServletRequest("GET", uri), chain);

            assertEquals(401, response.getStatus(), uri);
            assertNull(chain.getRequest(), uri + " must not reach a controller");
        }
    }

    @Test
    void aWrongAuthorizationSchemeOrGarbageTokenIsAlso401() throws Exception {
        MockHttpServletRequest basic = mcpPost();
        basic.addHeader("Authorization", "Basic dXNlcjpwYXNz");
        MockFilterChain basicChain = new MockFilterChain();
        MockHttpServletResponse basicResponse = run(basic, basicChain);
        assertEquals(401, basicResponse.getStatus());
        assertEquals("{\"error\":\"missing_bearer_token\"}", basicResponse.getContentAsString());
        assertNull(basicChain.getRequest());

        MockHttpServletRequest garbage = mcpPost();
        garbage.addHeader("Authorization", "Bearer not-a-jwt");
        MockFilterChain garbageChain = new MockFilterChain();
        MockHttpServletResponse garbageResponse = run(garbage, garbageChain);
        assertEquals(401, garbageResponse.getStatus());
        assertEquals("{\"error\":\"invalid_jwt_structure\"}", garbageResponse.getContentAsString());
        assertNull(garbageChain.getRequest());
    }

    @Test
    void anApiKeyHeaderAloneDoesNotAuthenticateAMcpPostInJwtMode() throws Exception {
        MockHttpServletRequest request = mcpPost();
        request.addHeader("X-Api-Key", "some-key");
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletResponse response = run(request, chain);

        assertEquals(401, response.getStatus());
        assertEquals("{\"error\":\"missing_bearer_token\"}", response.getContentAsString());
        assertNull(chain.getRequest());
    }
}
