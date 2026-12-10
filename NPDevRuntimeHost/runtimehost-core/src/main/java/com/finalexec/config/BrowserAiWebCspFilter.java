package com.finalexec.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * D14 F6 (sandbox review 2026-12-10): a {@code web/*.js} (or html/svg that carries a script) a browser AI wrote and
 * the owner accepted is served from the app's own origin, so it runs with whatever that origin can do -- the
 * visitor's identity included -- and until now had no Content-Security-Policy of its own (the trusted-source
 * controller's panels/widgets did). This filter adds one to exactly those files.
 *
 * <p><b>Which files.</b> The generator lists them in {@code npdev/browser-ai-web-files.txt} (one static URL path per
 * line, from the app's {@code browser-ai-code.json}); a file the owner wrote by hand is NOT in it and keeps its own
 * behaviour -- the hand-written pages of real apps carry inline scripts, which this policy would break. No listing = the
 * filter does nothing.
 *
 * <p><b>The policy</b> is the one {@code UntrustedExtensionControllerTemplate.FULL_CSP} gives trusted-source panels
 * ({@code default-src 'self'; script-src 'self'; connect-src 'self'; ...}), with three deliberate differences: inline
 * styles stay allowed (an accepted html page is styled inline), {@code frame-ancestors} is {@code 'self'} (the shell may
 * show a menu page in a frame of its own origin) and there is no {@code upgrade-insecure-requests} (it would break a
 * plain-http dev app). Consequence worth knowing: an accepted html page can no longer run an INLINE script -- its code
 * goes in a {@code web/*.js} file, which carries its own owner confirmation.
 *
 * <p>The path is decoded and normalised before the lookup, and compared case-insensitively, for the same reason as
 * {@link AppSourceGuardFilter}'s: the container's pattern match is exact, the static handler may be case-insensitive.
 */
public class BrowserAiWebCspFilter extends OncePerRequestFilter {

    /** Classpath resource the generator writes (twin: FinalAppAssembler, NPDevGenerator). */
    public static final String LISTING_RESOURCE = "npdev/browser-ai-web-files.txt";

    public static final String POLICY = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
            + "img-src 'self' data:; font-src 'self' data:; connect-src 'self'; form-action 'self'; object-src 'none'; "
            + "base-uri 'self'; frame-src 'none'; frame-ancestors 'self'; worker-src 'none'; manifest-src 'self'";

    private final Set<String> restrictedPaths;

    /** {@code paths}: static URL paths such as {@code /widget.js}; compared lower-case. */
    public BrowserAiWebCspFilter(Set<String> paths) {
        Set<String> normalised = new HashSet<>();
        for (String path : paths) {
            String clean = normalise(path);
            if (clean != null) {
                normalised.add(clean.toLowerCase(Locale.ROOT));
            }
        }
        this.restrictedPaths = Set.copyOf(normalised);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (restrictedPaths.isEmpty()) {
            return true;
        }
        String path = normalise(stripContext(request.getRequestURI(), request.getContextPath()));
        return path == null || !restrictedPaths.contains(path.toLowerCase(Locale.ROOT));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("Content-Security-Policy", POLICY);
        response.setHeader("X-Content-Type-Options", "nosniff");
        chain.doFilter(request, response);
    }

    private static String stripContext(String requestUri, String contextPath) {
        if (requestUri == null) {
            return null;
        }
        return contextPath != null && !contextPath.isEmpty() && requestUri.startsWith(contextPath)
                ? requestUri.substring(contextPath.length())
                : requestUri;
    }

    /** {@code /a/../b;x=1/./c.js} -> {@code /b/c.js}; null for a path that cannot be decoded (treated as no match). */
    static String normalise(String raw) {
        if (raw == null) {
            return null;
        }
        String decoded;
        try {
            decoded = URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformedPercentEscape) {
            return null;
        }
        Deque<String> segments = new ArrayDeque<>();
        for (String segment : decoded.replace('\\', '/').split("/")) {
            int parameters = segment.indexOf(';');
            String clean = parameters >= 0 ? segment.substring(0, parameters) : segment;
            if (clean.isEmpty() || clean.equals(".")) {
                continue;
            }
            if (clean.equals("..")) {
                segments.pollLast();
                continue;
            }
            segments.addLast(clean);
        }
        return segments.isEmpty() ? null : "/" + String.join("/", segments);
    }
}
