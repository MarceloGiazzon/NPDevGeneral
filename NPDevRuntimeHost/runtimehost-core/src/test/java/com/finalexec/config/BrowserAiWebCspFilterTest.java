package com.finalexec.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** D14 F6: a file a browser AI wrote gets a Content-Security-Policy; a hand-written page and every platform file do not. */
class BrowserAiWebCspFilterTest {

    private static final Set<String> LISTED = Set.of("/ai-widget.js", "/pages/ai-report.html");

    private static MockHttpServletResponse get(BrowserAiWebCspFilter filter, String uri) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setRequestURI(uri);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        assertNotNull(chain.getRequest(), "the request must always continue down the chain");
        return response;
    }

    @Test
    void listedBrowserAiFileGetsTheRestrictivePolicy() throws Exception {
        MockHttpServletResponse response = get(new BrowserAiWebCspFilter(LISTED), "/ai-widget.js");
        String csp = response.getHeader("Content-Security-Policy");
        assertNotNull(csp, "a browser-AI js file must carry a CSP");
        assertTrue(csp.contains("script-src 'self'"), csp);
        assertTrue(csp.contains("connect-src 'self'"), csp);
        assertTrue(csp.contains("object-src 'none'"), csp);
        assertTrue(!csp.contains("unsafe-eval") && !csp.contains("script-src 'self' 'unsafe-inline'"), csp);
        assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
    }

    @Test
    void listedPathIsMatchedAfterNormalisationAndIgnoringCase() throws Exception {
        BrowserAiWebCspFilter filter = new BrowserAiWebCspFilter(LISTED);
        for (String uri : new String[]{"/AI-Widget.JS", "/x/../ai-widget.js", "/ai-widget.js;jsessionid=1", "/pages/./ai-report.html", "/%61i-widget.js"}) {
            assertNotNull(get(filter, uri).getHeader("Content-Security-Policy"), uri);
        }
    }

    @Test
    void handWrittenPagesAndPlatformFilesAreLeftAlone() throws Exception {
        BrowserAiWebCspFilter filter = new BrowserAiWebCspFilter(LISTED);
        for (String uri : new String[]{"/analytics.html", "/shell.js", "/npdev-business-ui/app.js", "/api/concepts", "/"}) {
            assertNull(get(filter, uri).getHeader("Content-Security-Policy"), uri + " must keep its own behaviour");
        }
    }

    @Test
    void noListingMeansNoHeaderAnywhere() throws Exception {
        BrowserAiWebCspFilter filter = new BrowserAiWebCspFilter(Set.of());
        assertNull(get(filter, "/ai-widget.js").getHeader("Content-Security-Policy"));
    }

    @Test
    void policyStaysConsistentWithTheTrustedSourceControllerOnTheDirectives() {
        for (String directive : new String[]{"default-src 'self'", "script-src 'self'", "connect-src 'self'", "object-src 'none'",
                "base-uri 'self'", "frame-src 'none'", "worker-src 'none'"}) {
            assertTrue(BrowserAiWebCspFilter.POLICY.contains(directive), directive);
        }
    }
}
