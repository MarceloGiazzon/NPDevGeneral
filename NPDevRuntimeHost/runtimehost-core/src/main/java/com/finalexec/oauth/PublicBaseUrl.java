package com.finalexec.oauth;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Locale;

/**
 * SURF-8: the app's public origin, {@code <base>}, in ONE place -- used by the discovery documents, the
 * {@code resource} checks and the {@code WWW-Authenticate} challenge of {@code /api/mcp}.
 *
 * <p>{@code NPDEV_PUBLIC_BASE_URL} (the variable {@code AgentChannelsStarter} already reads) wins when
 * it is a valid http(s) URL; otherwise the request's own scheme, host and port are used, default ports
 * left out. <b>Behind a reverse proxy set {@code NPDEV_PUBLIC_BASE_URL}</b> (or forward the host and
 * scheme headers to the container): without it the base is the proxy-to-app address and Claude's
 * {@code resource} check fails.
 */
@Component
public class PublicBaseUrl implements OAuthServerController.BaseUrl {

    /** The path of the MCP endpoint, which is also the {@code resource} identifier. */
    public static final String MCP_PATH = "/api/mcp";

    private static final Logger LOG = LoggerFactory.getLogger(PublicBaseUrl.class);

    private final String configured;

    public PublicBaseUrl(@Value("${NPDEV_PUBLIC_BASE_URL:}") String configured) {
        this.configured = normalizeConfigured(configured);
        if (this.configured == null && configured != null && !configured.isBlank()) {
            // Owner decision 2026-12-21 (boundary B38): a rejected override must not be silent, because the
            // fallback is the request's own Host header. The value is NOT logged: a malformed URL may carry
            // credentials in its user-info part.
            LOG.warn("NPDEV_PUBLIC_BASE_URL is set but is not an absolute http(s) URL with a host and no query, "
                    + "fragment or user info; it is ignored and the OAuth and MCP discovery documents use the "
                    + "request's own Host header instead (boundary B38)");
        }
    }

    @Override
    public String of(HttpServletRequest request) {
        return of(request, configured);
    }

    /** The helper behind {@link #of(HttpServletRequest)}; {@code configuredBase} null/blank/invalid = use the request. */
    public static String of(HttpServletRequest request, String configuredBase) {
        String fixed = normalizeConfigured(configuredBase);
        if (fixed != null) {
            return fixed;
        }
        String scheme = request.getScheme() == null ? "http" : request.getScheme().toLowerCase(Locale.ROOT);
        int port = request.getServerPort();
        boolean defaultPort = port <= 0 || (scheme.equals("https") && port == 443) || (scheme.equals("http") && port == 80);
        return scheme + "://" + request.getServerName() + (defaultPort ? "" : ":" + port);
    }

    /** {@code <base>/.well-known/oauth-protected-resource/api/mcp}: what the 401 challenge points at. */
    public static String resourceMetadataUrl(String base) {
        return base + "/.well-known/oauth-protected-resource" + MCP_PATH;
    }

    /** Trim, drop trailing slashes; only an absolute http(s) URL with a host and no query/fragment counts. */
    static String normalizeConfigured(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.isEmpty()) {
            return null;
        }
        try {
            URI uri = new URI(trimmed);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            boolean valid = (scheme.equals("http") || scheme.equals("https")) && uri.getHost() != null
                    && uri.getRawQuery() == null && uri.getRawFragment() == null && uri.getRawUserInfo() == null;
            return valid ? trimmed : null;
        } catch (java.net.URISyntaxException e) {
            return null;
        }
    }
}
