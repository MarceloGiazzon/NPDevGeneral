package com.finalexec.oauth;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Locale;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * SURF-8 / B38: the app's public origin, {@code <base>}, in ONE place -- used by the discovery documents, the
 * {@code resource} checks, the {@code WWW-Authenticate} challenge of {@code /api/mcp}, social sign-in callbacks and
 * the agent-link page.
 *
 * <p>In this order of trust: (1) {@code NPDEV_PUBLIC_BASE_URL} when it is a valid http(s) URL; (2) the address the
 * hosting provider itself puts in the environment ({@link #fromHostingProvider}); (3) the request's own address,
 * ONLY when it is a loopback one (local development); (4) otherwise there is no address: the {@code Host} header of
 * a request is written by whoever sends it, so it is never published.
 *
 * <p>A provider variable names the provider's own domain. An app served on a custom domain, or behind any other
 * reverse proxy or tunnel, sets {@code NPDEV_PUBLIC_BASE_URL}.
 */
@Component
public class PublicBaseUrl implements OAuthServerController.BaseUrl {

    /** The path of the MCP endpoint, which is also the {@code resource} identifier. */
    public static final String MCP_PATH = "/api/mcp";

    /** The variable a person sets; it wins over everything else. */
    public static final String VARIABLE = "NPDEV_PUBLIC_BASE_URL";

    /** What an API caller is told when there is no address to publish. */
    public static final String UNKNOWN_MESSAGE = "This app does not know its public address. Set " + VARIABLE
            + " to the address people use (for example https://app.example.com) and restart it.";

    private static final Logger LOG = LoggerFactory.getLogger(PublicBaseUrl.class);

    private static final Pattern HOST_NAME = Pattern.compile(
            "[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)+");
    private static final Pattern LABEL = Pattern.compile("[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?");
    private static final Pattern LOOPBACK_V4 = Pattern.compile("127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");

    /** The address that does not depend on any request: configured, else the hosting provider's; null = neither. */
    private final String fixed;

    @Autowired
    public PublicBaseUrl(Environment environment) {
        this(environment.getProperty(VARIABLE), environment::getProperty);
    }

    /** Only the configured value, no hosting-provider variables (tests and embedding). */
    public PublicBaseUrl(String configured) {
        this(configured, name -> null);
    }

    PublicBaseUrl(String configured, UnaryOperator<String> environment) {
        String own = normalizeConfigured(configured);
        if (own == null && configured != null && !configured.isBlank()) {
            // Owner decision 2026-12-21 (boundary B38): a rejected override must not be silent. The value is NOT
            // logged: a malformed URL may carry credentials in its user-info part.
            LOG.warn("{} is set but is not an absolute http(s) URL with a host and no query, fragment or user info; "
                    + "it is ignored (boundary B38)", VARIABLE);
        }
        if (own == null) {
            Optional<Found> provided = fromHostingProvider(environment);
            own = provided.map(Found::url).orElse(null);
            provided.ifPresent(found -> LOG.info("Public address {} taken from the hosting provider's {}; set {} "
                    + "when people use another one (a custom domain)", found.url(), found.variable(), VARIABLE));
        }
        if (own == null) {
            LOG.info("No public address ({} or a hosting provider's variable): OAuth, MCP discovery and social "
                    + "sign-in answer only requests to a loopback address", VARIABLE);
        }
        this.fixed = own;
    }

    /** The configured or provider address; empty when only a request could tell, which background senders never do. */
    public Optional<String> fixed() {
        return Optional.ofNullable(fixed);
    }

    /** The address to publish while answering {@code request}, or null when there is none to trust. */
    @Override
    public String of(HttpServletRequest request) {
        if (fixed != null) {
            return fixed;
        }
        if (!isLoopback(request.getServerName())) {
            return null;
        }
        String scheme = request.getScheme() == null ? "http" : request.getScheme().toLowerCase(Locale.ROOT);
        int port = request.getServerPort();
        boolean defaultPort = port <= 0 || (scheme.equals("https") && port == 443) || (scheme.equals("http") && port == 80);
        return scheme + "://" + request.getServerName() + (defaultPort ? "" : ":" + port);
    }

    /** {@code localhost}, {@code 127.x.x.x} or {@code [::1]}, as a literal name: nothing is resolved. */
    public static boolean isLoopback(String host) {
        if (host == null) {
            return false;
        }
        String name = host.toLowerCase(Locale.ROOT);
        return name.equals("localhost") || name.equals("[::1]") || name.equals("::1")
                || LOOPBACK_V4.matcher(name).matches();
    }

    private record Found(String url, String variable) {
    }

    /**
     * The variables each provider documents for the app's own public address: Render
     * {@code RENDER_EXTERNAL_URL} (a full URL), Railway {@code RAILWAY_PUBLIC_DOMAIN}, Fly.io {@code FLY_APP_NAME}
     * (every app gets {@code <name>.fly.dev}), Koyeb {@code KOYEB_PUBLIC_DOMAIN}, Azure App Service
     * {@code WEBSITE_HOSTNAME}, Azure Container Apps {@code CONTAINER_APP_NAME} with
     * {@code CONTAINER_APP_ENV_DNS_SUFFIX}. All but the first are host names served over https.
     */
    private static Optional<Found> fromHostingProvider(UnaryOperator<String> environment) {
        String render = normalizeConfigured(environment.apply("RENDER_EXTERNAL_URL"));
        if (render != null) {
            return Optional.of(new Found(render, "RENDER_EXTERNAL_URL"));
        }
        for (String variable : new String[] {"RAILWAY_PUBLIC_DOMAIN", "KOYEB_PUBLIC_DOMAIN", "WEBSITE_HOSTNAME"}) {
            String host = trimmed(environment.apply(variable));
            if (HOST_NAME.matcher(host).matches()) {
                return Optional.of(new Found("https://" + host, variable));
            }
        }
        String flyApp = trimmed(environment.apply("FLY_APP_NAME"));
        if (LABEL.matcher(flyApp).matches()) {
            return Optional.of(new Found("https://" + flyApp + ".fly.dev", "FLY_APP_NAME"));
        }
        String containerApp = trimmed(environment.apply("CONTAINER_APP_NAME"));
        String suffix = trimmed(environment.apply("CONTAINER_APP_ENV_DNS_SUFFIX"));
        if (LABEL.matcher(containerApp).matches() && HOST_NAME.matcher(suffix).matches()) {
            return Optional.of(new Found("https://" + containerApp + "." + suffix, "CONTAINER_APP_NAME"));
        }
        return Optional.empty();
    }

    private static String trimmed(String value) {
        return value == null ? "" : value.trim();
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
