package com.finalexec.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * O7 / REG-375: the three static files that hold the content of every file of an app's definition
 * (app-files.json, app-tree.json, app-tree-v2.json) were served to anyone who could reach the port.
 * They now need the live Super user key. These tests fail on the code before the filter existed: with
 * no filter on /app-tree.json the chain always continues and the response is never 403.
 */
class AppSourceGuardFilterTest {

    // Literal copy of the claims attribute name: this test file must not textually reference the generated
    // runtime package at all (not even in a comment) -- the generated build.gradle's `test` task excludes any
    // test source whose text contains that package prefix (see ActuatorAdminGuardFilterTest).
    private static final String CLAIMS_ATTRIBUTE = "npdev.auth.claims";
    // Literal copy of SuperUserCredentialAuthFilter.SUPER_USER_AUTHENTICATED_ATTRIBUTE -- the marker that
    // filter sets only after a live X-Super-User-Key resolves to an ACTIVE SUPERUSER credential.
    private static final String SUPER_USER_AUTHENTICATED_ATTRIBUTE = "npdev.auth.superuser.authenticated";

    private static MockHttpServletRequest request(String uri) {
        return new MockHttpServletRequest("GET", uri);
    }

    private static MockHttpServletRequest withLiveSuperKey(MockHttpServletRequest request) {
        request.setAttribute(CLAIMS_ATTRIBUTE, Map.of(
                "tenant_id", "default",
                "actor_id", "root",
                "roles", List.of("SUPERUSER")
        ));
        request.setAttribute(SUPER_USER_AUTHENTICATED_ATTRIBUTE, Boolean.TRUE);
        return request;
    }

    private static MockHttpServletResponse run(MockHttpServletRequest request, MockFilterChain chain) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        new AppSourceGuardFilter().doFilter(request, response, chain);
        return response;
    }

    @Test
    void refusesEachProtectedFileWithoutAnyCredential() throws Exception {
        for (String path : List.of("/app-files.json", "/app-tree.json", "/app-tree-v2.json")) {
            MockHttpServletRequest request = request(path);
            MockFilterChain chain = new MockFilterChain();

            MockHttpServletResponse response = run(request, chain);

            assertEquals(403, response.getStatus(), path);
            assertTrue(response.getContentAsString().contains("app_source_requires_super_user_key"), path);
            assertFalse(chain.getRequest() == request, "Chain must not continue for " + path);
        }
    }

    @Test
    void refusesAdminAndBusinessCredentialsBecauseAdminIsNoGateInANoAuthApp() throws Exception {
        MockHttpServletRequest request = request("/app-tree.json");
        request.setAttribute(CLAIMS_ATTRIBUTE, Map.of(
                "tenant_id", "default",
                "actor_id", "someone",
                "roles", List.of("ADMIN")
        ));
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletResponse response = run(request, chain);

        assertEquals(403, response.getStatus());
        assertFalse(chain.getRequest() == request);
    }

    /** REG-22 shape: a SUPERUSER role in the claims that did NOT arrive via the live super-key path is not enough. */
    @Test
    void refusesSuperuserRoleWithoutTheSuperKeyMarker() throws Exception {
        MockHttpServletRequest request = request("/app-files.json");
        request.setAttribute(CLAIMS_ATTRIBUTE, Map.of(
                "tenant_id", "default",
                "actor_id", "root",
                "roles", List.of("SUPERUSER")
        ));
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletResponse response = run(request, chain);

        assertEquals(403, response.getStatus());
        assertFalse(chain.getRequest() == request);
    }

    @Test
    void refusesTheMarkerWhenTheClaimsCarryNoSuperuserRole() throws Exception {
        MockHttpServletRequest request = request("/app-tree-v2.json");
        request.setAttribute(CLAIMS_ATTRIBUTE, Map.of(
                "tenant_id", "default",
                "actor_id", "someone",
                "roles", List.of("ADMIN")
        ));
        request.setAttribute(SUPER_USER_AUTHENTICATED_ATTRIBUTE, Boolean.TRUE);
        MockFilterChain chain = new MockFilterChain();

        assertEquals(403, run(request, chain).getStatus());
        assertFalse(chain.getRequest() == request);
    }

    @Test
    void servesEachProtectedFileOnTheLiveSuperKeyPath() throws Exception {
        for (String path : List.of("/app-files.json", "/app-tree.json", "/app-tree-v2.json")) {
            MockHttpServletRequest request = withLiveSuperKey(request(path));
            MockFilterChain chain = new MockFilterChain();

            MockHttpServletResponse response = run(request, chain);

            assertEquals(200, response.getStatus(), path);
            assertTrue(chain.getRequest() == request, "Chain must continue to the static file " + path);
        }
    }

    /**
     * The container's url-pattern match is case-sensitive, but an app run from its exploded resources reads a
     * case-insensitive file system -- every spelling that resolves to the same file must be refused too.
     */
    @Test
    void refusesEverySpellingThatResolvesToTheSameFile() throws Exception {
        List<String> spellings = List.of(
                "/App-Tree.JSON",
                "/APP-FILES.json",
                "/app-tree-V2.json",
                "/app-tree.json;jsessionid=1",
                "/x/../app-tree-v2.json",
                "/./app-tree.json",
                "//app-files.json",
                "/app-tree.json.",
                "/app-tree.json/",
                "/app%2Dtree.json",
                "/app%2dfiles.JSON",
                "/nested/dir/app-tree.json"
        );
        for (String path : spellings) {
            MockHttpServletRequest request = request(path);
            MockFilterChain chain = new MockFilterChain();

            MockHttpServletResponse response = run(request, chain);

            assertEquals(403, response.getStatus(), path);
            assertFalse(chain.getRequest() == request, "Chain must not continue for " + path);
        }
    }

    @Test
    void leavesEveryOtherPathAlone() throws Exception {
        for (String path : List.of(
                "/", "/app-tree.html", "/app-tree-v2.html", "/agent-prompter.html", "/info.json", "/api/agent-proxy/config",
                "/my-app-tree.json", "/app-tree.json.bak", "/app-tree.js", "/x/app-tree.json/y", "/api/v1/x")) {
            MockHttpServletRequest request = request(path);
            MockFilterChain chain = new MockFilterChain();

            MockHttpServletResponse response = run(request, chain);

            assertEquals(200, response.getStatus(), path);
            assertTrue(chain.getRequest() == request, "Chain must continue for " + path);
        }
    }

    @Test
    void honoursAContextPathAndFailsClosedOnAMalformedEscape() {
        assertTrue(AppSourceGuardFilter.isProtectedPath("/ctx/app-tree.json", "/ctx"));
        assertFalse(AppSourceGuardFilter.isProtectedPath("/ctx/other.json", "/ctx"));
        assertTrue(AppSourceGuardFilter.isProtectedPath("/app-tree.json%zz", ""));
        assertFalse(AppSourceGuardFilter.isProtectedPath(null, ""));
    }
}
