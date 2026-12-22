package com.finalexec.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The baseline hardening headers: present by default, never over a route's own, HSTS only over TLS, never a script policy. */
class SecurityHeadersFilterTest {

    private static final String CSP = "Content-Security-Policy";
    private static final String BASE_CSP = "frame-ancestors 'self'; object-src 'none'; base-uri 'self'";

    private static MockHttpServletResponse run(SecurityHeadersFilter filter, MockHttpServletRequest request, FilterChain downstream)
            throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, downstream);
        return response;
    }

    private static MockHttpServletRequest get(String uri) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setRequestURI(uri);
        return request;
    }

    private static final FilterChain NOTHING = (req, res) -> { };

    @Test
    void aPlainHttpResponseCarriesTheBaselineButNoHsts() throws Exception {
        MockHttpServletResponse response = run(new SecurityHeadersFilter("'self'"), get("/npdev-business-ui/index.html"), NOTHING);

        assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
        assertEquals("strict-origin-when-cross-origin", response.getHeader("Referrer-Policy"));
        assertEquals("SAMEORIGIN", response.getHeader("X-Frame-Options"));
        assertEquals(BASE_CSP, response.getHeader(CSP));
        assertNull(response.getHeader("Strict-Transport-Security"), "HSTS over plain http is meaningless and wrong to advertise");
    }

    @Test
    void theBasePolicyNeverRestrictsScriptsStylesOrFetches() throws Exception {
        String csp = run(new SecurityHeadersFilter("'self'"), get("/"), NOTHING).getHeader(CSP);
        for (String forbidden : new String[]{"default-src", "script-src", "style-src", "connect-src", "img-src", "frame-src"}) {
            assertFalse(csp.contains(forbidden), "the business UI uses inline code; a base policy must not carry " + forbidden + ": " + csp);
        }
    }

    @Test
    void hstsFollowsTheTransportTheRequestArrivedOn() throws Exception {
        SecurityHeadersFilter filter = new SecurityHeadersFilter("'self'");

        MockHttpServletRequest tls = get("/");
        tls.setSecure(true);
        assertEquals("max-age=31536000", run(filter, tls, NOTHING).getHeader("Strict-Transport-Security"));

        MockHttpServletRequest proxied = get("/");
        proxied.addHeader("X-Forwarded-Proto", "https");
        assertEquals("max-age=31536000", run(filter, proxied, NOTHING).getHeader("Strict-Transport-Security"));

        MockHttpServletRequest proxiedPlain = get("/");
        proxiedPlain.addHeader("X-Forwarded-Proto", "http");
        assertNull(run(filter, proxiedPlain, NOTHING).getHeader("Strict-Transport-Security"));

        // the proxy's own (right-most) entry decides, not a leading one the caller wrote
        MockHttpServletRequest spoofed = get("/");
        spoofed.addHeader("X-Forwarded-Proto", "https, http");
        assertNull(run(filter, spoofed, NOTHING).getHeader("Strict-Transport-Security"));
    }

    @Test
    void aRoutesOwnSetHeaderWinsOverTheDefault() throws Exception {
        MockHttpServletResponse response = run(new SecurityHeadersFilter("'self'"), get("/api/files/1/content"), (req, res) -> {
            HttpServletResponse http = (HttpServletResponse) res;
            http.setHeader(CSP, "default-src 'none'; sandbox");
            http.setHeader("X-Content-Type-Options", "nosniff");
        });

        assertEquals(java.util.List.of("default-src 'none'; sandbox"), response.getHeaders(CSP));
        assertEquals(java.util.List.of("nosniff"), response.getHeaders("X-Content-Type-Options"));
        // the defaults the route did not touch are still there
        assertEquals("SAMEORIGIN", response.getHeader("X-Frame-Options"));
        assertEquals("strict-origin-when-cross-origin", response.getHeader("Referrer-Policy"));
    }

    @Test
    void aRoutesAddHeaderReplacesTheDefaultInsteadOfSittingNextToIt() throws Exception {
        // Spring MVC's ResponseEntity headers are written with addHeader.
        MockHttpServletResponse response = run(new SecurityHeadersFilter("'self'"), get("/api/public/concepts/Cap/c1/image/photo"), (req, res) -> {
            HttpServletResponse http = (HttpServletResponse) res;
            http.addHeader(CSP, "default-src 'none'; sandbox");
            http.addHeader("X-Frame-Options", "DENY");
        });

        assertEquals(java.util.List.of("default-src 'none'; sandbox"), response.getHeaders(CSP), "exactly one policy: the route's");
        assertEquals(java.util.List.of("DENY"), response.getHeaders("X-Frame-Options"));
    }

    @Test
    void aSecondAddHeaderOfTheRouteStillAppends() throws Exception {
        MockHttpServletResponse response = run(new SecurityHeadersFilter("'self'"), get("/x"), (req, res) -> {
            HttpServletResponse http = (HttpServletResponse) res;
            http.addHeader(CSP, "script-src 'self'");
            http.addHeader(CSP, "object-src 'none'");
        });

        assertEquals(java.util.List.of("script-src 'self'", "object-src 'none'"), response.getHeaders(CSP));
    }

    @Test
    void aHeaderAlreadyOnTheResponseWhenTheFilterRunsIsLeftAlone() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setHeader(CSP, "default-src 'self'");
        new SecurityHeadersFilter("'self'").doFilter(get("/"), response, NOTHING);

        assertEquals(java.util.List.of("default-src 'self'"), response.getHeaders(CSP));
        assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
    }

    @Test
    void aResponseResetDoesNotLoseTheDefaults() throws Exception {
        MockHttpServletResponse response = run(new SecurityHeadersFilter("'self'"), get("/"), (req, res) -> {
            HttpServletResponse http = (HttpServletResponse) res;
            http.setHeader(CSP, "default-src 'none'");
            http.reset();
        });

        assertEquals(BASE_CSP, response.getHeader(CSP));
        assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
    }

    @Test
    void theBrowserAiPolicyOnItsOwnRoutesIsNeverStackedWithTheBase() throws Exception {
        SecurityHeadersFilter security = new SecurityHeadersFilter("'self'");
        BrowserAiWebCspFilter browserAi = new BrowserAiWebCspFilter(Set.of("/ai-widget.js"));

        MockHttpServletResponse listed = run(security, get("/ai-widget.js"),
                (req, res) -> browserAi.doFilter(req, res, NOTHING));
        assertEquals(java.util.List.of(BrowserAiWebCspFilter.POLICY), listed.getHeaders(CSP));

        MockHttpServletResponse other = run(security, get("/analytics.html"),
                (req, res) -> browserAi.doFilter(req, res, NOTHING));
        assertEquals(java.util.List.of(BASE_CSP), other.getHeaders(CSP));
    }

    @Test
    void aBlankFrameAncestorsSettingSendsNeitherTheDirectiveNorXFrameOptions() throws Exception {
        for (String unrestricted : new String[]{"", "   ", null}) {
            MockHttpServletResponse response = run(new SecurityHeadersFilter(unrestricted), get("/"), NOTHING);
            assertEquals("object-src 'none'; base-uri 'self'", response.getHeader(CSP));
            assertNull(response.getHeader("X-Frame-Options"));
            assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
        }
    }

    @Test
    void anAllowListOfAncestorsGoesIntoTheDirectiveAndDropsXFrameOptions() throws Exception {
        MockHttpServletResponse response = run(
                new SecurityHeadersFilter("'self' tauri: http://tauri.localhost"), get("/"), NOTHING);

        assertEquals("frame-ancestors 'self' tauri: http://tauri.localhost; object-src 'none'; base-uri 'self'", response.getHeader(CSP));
        assertNull(response.getHeader("X-Frame-Options"), "X-Frame-Options cannot express the list and would defeat it");
    }

    @Test
    void theRegistrationRunsEarlyOnEveryPathAndCanBeSwitchedOff() {
        FilterRegistrationBean<SecurityHeadersFilter> on = new SecurityHeadersConfig().securityHeadersFilterRegistration(true, "'self'");
        assertEquals(-130, on.getOrder());
        assertTrue(on.getUrlPatterns().contains("/*"));
        assertTrue(on.isEnabled());

        assertFalse(new SecurityHeadersConfig().securityHeadersFilterRegistration(false, "'self'").isEnabled());
    }
}
