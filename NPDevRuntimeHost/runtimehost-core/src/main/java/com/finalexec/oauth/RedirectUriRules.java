package com.finalexec.oauth;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;

/**
 * SURF-8: which redirect URIs a client may register, and whether an authorize request's
 * {@code redirect_uri} matches a registered one ({@code contracts/oauth.md} §3 and §4 step 1).
 * Complete -- copy as is, then write the matcher tests listed in the WP-08 card.
 */
public final class RedirectUriRules {

    public static final String CLAUDE_CALLBACK = "https://claude.ai/api/mcp/auth_callback";

    private RedirectUriRules() {
    }

    /** May a client register this URI? {@code extras} = {@code oauth.extraRedirectUris} (https, exact). */
    public static boolean registrable(String uri, List<String> extras) {
        if (uri == null) {
            return false;
        }
        if (CLAUDE_CALLBACK.equals(uri)) {
            return true;
        }
        if (extras != null && extras.contains(uri) && uri.startsWith("https://")) {
            return true;
        }
        return isLoopbackCallback(uri);
    }

    /**
     * Does the requested URI match the registered one? Exact string match, except loopback URIs
     * where the port may differ (RFC 8252 §7.3).
     */
    public static boolean matches(String registered, String requested) {
        if (registered == null || requested == null) {
            return false;
        }
        if (registered.equals(requested)) {
            return true;
        }
        if (!isLoopbackCallback(registered) || !isLoopbackCallback(requested)) {
            return false;
        }
        URI a = parse(registered);
        URI b = parse(requested);
        return a != null && b != null
                && a.getHost().equalsIgnoreCase(b.getHost())
                && a.getPath().equals(b.getPath());
    }

    public static boolean isLoopback(String uri) {
        return isLoopbackCallback(uri);
    }

    /** {@code http://localhost|127.0.0.1[:port]/callback}, no query, no fragment, no user info. */
    static boolean isLoopbackCallback(String uri) {
        URI u = parse(uri);
        if (u == null || !"http".equals(u.getScheme()) || u.getHost() == null) {
            return false;
        }
        String host = u.getHost().toLowerCase(Locale.ROOT);
        return (host.equals("localhost") || host.equals("127.0.0.1"))
                && "/callback".equals(u.getRawPath())
                && u.getRawQuery() == null
                && u.getRawFragment() == null
                && u.getRawUserInfo() == null;
    }

    private static URI parse(String uri) {
        if (uri == null) {
            return null;
        }
        try {
            URI u = new URI(uri);
            return u.isAbsolute() && u.getRawFragment() == null ? u : null;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /** The host shown in bold on the consent page. */
    public static String hostOf(String uri) {
        URI u = parse(uri);
        return u == null || u.getHost() == null ? "?" : u.getHost();
    }
}
