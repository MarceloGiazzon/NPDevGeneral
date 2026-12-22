package com.finalexec.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Baseline browser-hardening response headers, so they hold WITHOUT a reverse proxy in front (Caddy is optional;
 * Render, Koyeb and a bare {@code java -jar} have none). One filter, every response:
 *
 * <ul>
 *   <li>{@code X-Content-Type-Options: nosniff};
 *   <li>{@code Referrer-Policy: strict-origin-when-cross-origin};
 *   <li>{@code Content-Security-Policy: frame-ancestors 'self'; object-src 'none'; base-uri 'self'} -- a BASE policy
 *       with no {@code default-src}/{@code script-src}/{@code style-src}, deliberately: the business UI and the
 *       hand-written pages use inline code and a stricter policy would break them. Routes that want more set their
 *       own (see {@link BrowserAiWebCspFilter}, the upload/download controllers, the trusted-source panels);
 *   <li>{@code X-Frame-Options: SAMEORIGIN}, only while the frame ancestors are exactly {@code 'self'} (the header
 *       cannot express an allow list, and when both are sent a browser that honours it would defeat the wider CSP
 *       source list);
 *   <li>{@code Strict-Transport-Security: max-age=31536000}, only when the request arrived over TLS (or the proxy says
 *       {@code X-Forwarded-Proto: https}); never {@code includeSubDomains}, which is a decision for a domain's owner.
 * </ul>
 *
 * <p><b>A route's own header always wins.</b> The defaults are written before the chain runs (so error pages and
 * short-circuiting filters carry them too); the response handed down the chain is a wrapper that drops a default the
 * moment anything downstream writes the same header -- {@code setHeader} replaces it, and {@code addHeader} (what Spring
 * MVC's {@code ResponseEntity} writes) becomes a {@code setHeader}, so a route that sets its own
 * {@code Content-Security-Policy} never ends up with two policies. A header already on the response when this filter
 * runs is left alone.
 *
 * <p><b>Framing.</b> {@code frameAncestors} is {@code 'self'} by default. A deployment that embeds the app in another
 * origin (the Manager's Studio preview does, from a local app) sets {@code npdev.security-headers.frame-ancestors} to
 * the allowed source list, or to blank for "no restriction".
 */
public class SecurityHeadersFilter extends OncePerRequestFilter {

    /** The frame-ancestors value that gets the matching {@code X-Frame-Options} header. */
    public static final String SELF = "'self'";

    public static final String HSTS = "max-age=31536000";
    public static final String REFERRER_POLICY = "strict-origin-when-cross-origin";

    private final String frameAncestors;

    /**
     * @param frameAncestors CSP {@code frame-ancestors} source list; {@code null}/blank = no framing restriction
     *                       (neither the directive nor {@code X-Frame-Options} is sent)
     */
    public SecurityHeadersFilter(String frameAncestors) {
        this.frameAncestors = frameAncestors == null ? "" : frameAncestors.trim();
    }

    /** The base policy this filter sends. */
    String contentSecurityPolicy() {
        String rest = "object-src 'none'; base-uri 'self'";
        return frameAncestors.isEmpty() ? rest : "frame-ancestors " + frameAncestors + "; " + rest;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Map<String, String> defaults = new LinkedHashMap<>();
        defaults.put("X-Content-Type-Options", "nosniff");
        defaults.put("Referrer-Policy", REFERRER_POLICY);
        defaults.put("Content-Security-Policy", contentSecurityPolicy());
        if (SELF.equals(frameAncestors)) {
            defaults.put("X-Frame-Options", "SAMEORIGIN");
        }
        if (isSecure(request)) {
            defaults.put("Strict-Transport-Security", HSTS);
        }
        DefaultingResponse guarded = new DefaultingResponse(response, defaults);
        guarded.applyDefaults();
        chain.doFilter(request, guarded);
    }

    /** TLS here, or terminated by a proxy that says so (the right-most {@code X-Forwarded-Proto} entry, the proxy's). */
    static boolean isSecure(HttpServletRequest request) {
        if (request.isSecure()) {
            return true;
        }
        String forwarded = request.getHeader("X-Forwarded-Proto");
        if (forwarded == null) {
            return false;
        }
        String[] entries = forwarded.split(",");
        for (int i = entries.length - 1; i >= 0; i--) {
            String entry = entries[i].trim();
            if (!entry.isEmpty()) {
                return "https".equalsIgnoreCase(entry);
            }
        }
        return false;
    }

    /** Holds the defaults until something downstream writes the same header itself. */
    private static final class DefaultingResponse extends HttpServletResponseWrapper {

        private final Map<String, String> defaults;
        /** Lower-case names whose current value is this filter's own default, not a route's. */
        private final Set<String> ownDefaults = new HashSet<>();

        DefaultingResponse(HttpServletResponse response, Map<String, String> defaults) {
            super(response);
            this.defaults = defaults;
        }

        void applyDefaults() {
            defaults.forEach((name, value) -> {
                if (!super.containsHeader(name)) {
                    super.setHeader(name, value);
                    ownDefaults.add(key(name));
                }
            });
        }

        @Override
        public void setHeader(String name, String value) {
            ownDefaults.remove(key(name));
            super.setHeader(name, value);
        }

        @Override
        public void addHeader(String name, String value) {
            if (ownDefaults.remove(key(name))) {
                super.setHeader(name, value);
            } else {
                super.addHeader(name, value);
            }
        }

        @Override
        public void reset() {
            super.reset();
            ownDefaults.clear();
            applyDefaults();
        }

        private static String key(String name) {
            return name == null ? "" : name.toLowerCase(Locale.ROOT);
        }
    }
}
