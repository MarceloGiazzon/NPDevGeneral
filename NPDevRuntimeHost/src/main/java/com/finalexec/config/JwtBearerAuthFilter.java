package com.finalexec.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.generated.runtime.config.RuntimeApiKeyAuthFilter;
import com.npdev.kernel.ports.RequestPaths;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

public class JwtBearerAuthFilter extends OncePerRequestFilter {
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final long CLOCK_SKEW_SECONDS = 60L;

    /**
     * SEC-1 (CSRF): the header every first-party script sends on every request. A cookie-carried
     * credential (npdev_jwt, no Authorization header) is accepted for a state-changing method ONLY
     * when this header is present. A cross-site page cannot add a custom header without a CORS
     * preflight, and CorsConfig / DevCorsPreflightFilterConfig never allow credentials, so the
     * header is proof the request came from a same-origin script, not from a forged form/link.
     */
    public static final String CSRF_HEADER = "X-NPDev-Request";
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");
    /** SURF-8: see the exemption in {@link #shouldNotFilter}. Exact paths, nothing broader. */
    static final Set<String> MCP_OAUTH_PUBLIC_PATHS = Set.of(
            "/.well-known/oauth-protected-resource",
            "/.well-known/oauth-protected-resource/api/mcp",
            "/.well-known/oauth-authorization-server",
            "/oauth/register",
            "/oauth/authorize",
            "/oauth/token",
            "/oauth/revoke",
            "/oauth-consent.html");
    private static final String MCP_PATH = "/api/mcp";

    private final ObjectMapper objectMapper;
    private final ResourceLoader resourceLoader;
    private final String issuer;
    private final String audience;
    private final String publicKeyPath;
    /**
     * SURF-8: for a request to the MCP endpoint, the protected-resource-metadata URL to advertise in
     * {@code WWW-Authenticate} (RFC 9728), or {@code null}/blank when OAuth is not enabled. Evaluated per
     * 401 so a model reload that flips OAuth applies at once; never consulted for any other path.
     */
    private final Function<HttpServletRequest, String> mcpResourceMetadataUrl;

    public JwtBearerAuthFilter(
            ObjectMapper objectMapper,
            ResourceLoader resourceLoader,
            String issuer,
            String audience,
            String publicKeyPath
    ) {
        this(objectMapper, resourceLoader, issuer, audience, publicKeyPath, null);
    }

    public JwtBearerAuthFilter(
            ObjectMapper objectMapper,
            ResourceLoader resourceLoader,
            String issuer,
            String audience,
            String publicKeyPath,
            Function<HttpServletRequest, String> mcpResourceMetadataUrl
    ) {
        this.objectMapper = objectMapper;
        this.resourceLoader = resourceLoader;
        this.issuer = normalize(issuer);
        this.audience = normalize(audience);
        this.publicKeyPath = normalize(publicKeyPath);
        this.mcpResourceMetadataUrl = mcpResourceMetadataUrl;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // The routed path, not the raw text: /%61pi/... reaches the /api controllers too.
        String uri = request == null ? null : RequestPaths.routed(request.getRequestURI(), request.getContextPath());
        if (uri == null) {
            return true;
        }
        // Pre-credential probe of the mode the app enforces (AuthModeController): the shell asks it before
        // sign-in so it need not fire /api/me and friends into a guaranteed 401. Exact paths, GET only,
        // side-effect free, reveals nothing the static manifest does not.
        if (uri.equals("/api/auth/mode") || uri.equals("/api/v1/auth/mode")) {
            return true;
        }
        // The login endpoint issues the bearer token this filter validates on every other
        // request -- it must itself be reachable without one, the same chicken-and-egg exemption
        // every JWT-based login flow needs.
        if (uri.equals("/api/auth/login") || uri.equals("/api/v1/auth/login")) {
            return true;
        }
        // SEC-13: the second step of a two-step sign-in. The caller has no token yet; the unguessable,
        // short-lived, attempt-limited challenge id returned by the password step is the credential.
        if (uri.equals("/api/auth/login/mfa") || uri.equals("/api/v1/auth/login/mfa")) {
            return true;
        }
        // SEC-2: logout must work with an expired/invalid cookie (that is when a stale session most
        // needs clearing), and forging a call to it only signs the victim out.
        if (uri.equals("/api/auth/logout") || uri.equals("/api/v1/auth/logout")) {
            return true;
        }
        // Self-disabling: BootstrapAdminController only succeeds while identity_users is empty for
        // the target tenant, so exempting it here doesn't widen the attack surface beyond a one-time
        // first-admin creation -- same chicken-and-egg reasoning as the login exemption above.
        if (uri.equals("/api/auth/bootstrap-admin") || uri.equals("/api/v1/auth/bootstrap-admin")) {
            return true;
        }
        // LNCH-4: password-reset request/confirm are, by design, reachable by someone who is NOT
        // yet authenticated (that's the whole point of self-service reset) -- same chicken-and-egg
        // exemption as login/bootstrap-admin above. Neither leaks anything: request always returns
        // the same generic response, confirm only succeeds against a valid single-use token.
        if (uri.equals("/api/auth/password-reset/request") || uri.equals("/api/v1/auth/password-reset/request")
                || uri.equals("/api/auth/password-reset/confirm") || uri.equals("/api/v1/auth/password-reset/confirm")) {
            return true;
        }
        // SEC-14: opt-in self-signup. Reachable by someone with no account by definition; the controller answers
        // 404 unless npdev.auth.signup.enabled, and otherwise always the same generic 200 (no enumeration).
        if (uri.equals("/api/auth/signup") || uri.equals("/api/v1/auth/signup")) {
            return true;
        }
        // SEC-11 (OAuth browser round trip): the provider redirects the browser back to
        // /api/auth/oauth/<provider>/callback WITHOUT any NPDev credential for the signup/login legs
        // (that is the whole point of the flow), so those paths must be reachable when the request
        // carries neither an Authorization header nor a session cookie. The authenticated account-
        // LINK leg starts from a same-site navigation that DOES carry the npdev_jwt cookie, and a
        // cookie-bearing request falls through to the normal JWT validation below exactly like any
        // other -- a link attempt with a stale or missing session is refused here with the ordinary
        // missing_bearer_token, never silently accepted. The /oauth/config probe is unconditional
        // (it only reports whether OAuth is enabled; the login screen fetches it pre-credential).
        //
        // Wave 3 (NPDEV_FEATURE_PLAN_2026-09-24): this used to hardcode the literal "google" path
        // segment -- a real bug caught live on Pigmentampa's GitHub sign-in button, which this filter
        // rejected with missing_bearer_token before OAuthGoogleController's provider-parameterized
        // authorize/callback routes (see its own javadoc: one class, several providers, since before
        // this fix) ever ran. Match ANY provider segment instead of enumerating providers here a
        // second time -- a third provider added to that controller needs no matching edit in this
        // filter.
        if (uri.equals("/api/auth/oauth/config") || uri.equals("/api/v1/auth/oauth/config")) {
            return true;
        }
        if (isOauthAuthorizeOrCallbackPath(uri)) {
            return normalize(request.getHeader("Authorization")) == null && sessionCookieValue(request) == null;
        }
        // SURF-8: the MCP connector's OAuth 2.1 endpoints are public by design -- discovery documents,
        // dynamic client registration, authorize (its browser round trip may carry a STALE session cookie,
        // which would otherwise be answered with a JSON 401 instead of reaching the consent page), token and
        // revoke (the code / refresh token / PKCE verifier is the credential) -- exact paths only. The consent
        // PAGE is a static shell; the data behind it is /api/oauth/consent/*, which stays authenticated. The
        // controllers answer 404 unless the model enables oauth, so exempting them widens nothing otherwise.
        if (MCP_OAUTH_PUBLIC_PATHS.contains(uri)) {
            return true;
        }
        // R6.2: an inbound webhook door has its OWN independent authentication -- an HMAC-SHA256
        // signature WebhookInboundController itself verifies, using a secret named per-webhook in
        // the model. A third party posting e.g. a payment confirmation holds no NPDev bearer token
        // at all and never will, so this filter must not demand one -- the same "no NPDev credential
        // ever" reasoning as the RuntimeApiKeyAuthFilter template's identical exemption.
        if (uri.startsWith("/api/hooks/")) {
            return true;
        }
        // P6 (G4): the anonymous read surface (PublicReadController) -- GET/HEAD only, and only
        // concepts the model marks access.public. Exempt even when a header/cookie IS present, so a
        // visitor holding an expired session still sees the public gallery instead of a 401.
        if (com.finalexec.publicread.PublicReadPaths.isAnonymousRead(request)) {
            return true;
        }
        // R6.4: the cross-app messaging inbound door has its OWN independent authentication -- an
        // HMAC-SHA256 signature HttpMessagingCapabilityAdapter itself verifies (MessagingDeliveryController
        // calls HttpMessagingCapabilityAdapter#receiveInboundDelivery directly, in-process -- no second
        // HTTP server, no loopback hop), using a secret named per-peer via npdev.messaging.http.peers. A
        // peer app posting a delivery holds no NPDev bearer token at all and never will -- same "no
        // NPDev credential ever" reasoning as the webhook exemption just above.
        if (uri.equals(com.npdev.adapters.messaging.http.HttpMessagingCapabilityAdapter.INBOUND_PATH)) {
            return true;
        }
        // An earlier filter in the chain (SuperUserCredentialAuthFilter, order -110) may already
        // have authenticated this request via a completely independent credential (the ControlPanel's
        // X-Super-User-Key, unrelated to business auth.mode). This filter must not clobber that with
        // its own "missing_bearer_token" rejection just because no JWT was also presented.
        if (request.getAttribute(RuntimeApiKeyAuthFilter.CLAIMS_ATTRIBUTE) != null) {
            return true;
        }
        // Mirrors RuntimeApiKeyAuthFilter's own shouldNotFilter: a caller presenting a bearer
        // token is validated regardless of path. Without this, this filter's protection could only
        // ever cover a fixed, hardcoded path prefix (/api/*) -- but a trusted-source panel's own
        // page/state/procedure routes are ARBITRARY per-app (whatever route the model declares), so
        // no shared RuntimeHost template can know them in advance. A request with no Authorization
        // header outside /api/* still falls through unauthenticated here, exactly as before -- the
        // route's own currentContext()/role check fails closed on the missing claim.
        if (normalize(request.getHeader("Authorization")) != null || sessionCookieValue(request) != null) {
            return false;
        }
        return !(uri.startsWith("/api/") || uri.startsWith("/api/v1/"));
    }

    /**
     * Matches {@code /api/auth/oauth/<provider>/authorize} and {@code .../callback} (and their
     * {@code /api/v1/} twins) for ANY single path segment as the provider id -- not just
     * {@code google} or {@code github} by name -- so this filter never needs a second edit when
     * {@link com.finalexec.auth.OAuthGoogleController} gains a third provider.
     */
    private static boolean isOauthAuthorizeOrCallbackPath(String uri) {
        String path = uri.startsWith("/api/v1/") ? "/api/" + uri.substring("/api/v1/".length()) : uri;
        if (!path.startsWith("/api/auth/oauth/")) {
            return false;
        }
        String remainder = path.substring("/api/auth/oauth/".length());
        int slash = remainder.indexOf('/');
        if (slash <= 0) {
            return false;
        }
        String provider = remainder.substring(0, slash);
        String action = remainder.substring(slash + 1);
        return !provider.isEmpty() && (action.equals("authorize") || action.equals("callback"));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String authorization = normalize(request.getHeader("Authorization"));
        String token;
        boolean cookieCredential = false;
        if (authorization != null) {
            if (!authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
                reject(request, response, "missing_bearer_token", false);
                return;
            }
            token = normalize(authorization.substring(7));
        } else {
            // No header: fall back to the session cookie LoginController sets on jwt-mode login.
            // A plain top-level page navigation (an arbitrary role-gated route, e.g. a trusted-source
            // panel's own declared path) never carries a custom header, only a cookie -- this is what
            // makes such a route reachable at all via ordinary browsing, not just fetch()-driven calls.
            token = sessionCookieValue(request);
            cookieCredential = token != null;
        }
        if (token == null) {
            reject(request, response, "missing_bearer_token", false);
            return;
        }
        // SEC-1: an ambient (cookie) credential must not authorize a state-changing request unless
        // the caller also proves it is same-origin script by sending the custom CSRF header.
        if (cookieCredential && requiresCsrfProof(request)) {
            forbidden(response, "csrf_header_required");
            return;
        }

        try {
            Map<String, Object> claims = validateAndExtractClaims(token);
            request.setAttribute(RuntimeApiKeyAuthFilter.CLAIMS_ATTRIBUTE, claims);
            filterChain.doFilter(request, response);
        } catch (JwtValidationException ex) {
            reject(request, response, ex.errorCode(), true);
        }
    }

    /**
     * 401 with the usual JSON body; for the MCP endpoint, when OAuth is enabled, ALSO the RFC 9728 challenge
     * Claude needs to start the connection ({@code WWW-Authenticate: Bearer resource_metadata="..."}).
     * {@code invalidToken} (a bearer token WAS presented and failed validation) adds
     * {@code error="invalid_token"}, as RFC 6750 asks; no credential at all, or an unsupported scheme, does not.
     */
    private void reject(HttpServletRequest request, HttpServletResponse response, String code, boolean invalidToken)
            throws IOException {
        String challenge = mcpChallenge(request, invalidToken);
        if (challenge != null) {
            response.setHeader("WWW-Authenticate", challenge);
        }
        unauthorized(response, code);
    }

    private String mcpChallenge(HttpServletRequest request, boolean invalidToken) {
        if (mcpResourceMetadataUrl == null || !MCP_PATH.equals(request.getRequestURI())) {
            return null;
        }
        String url = mcpResourceMetadataUrl.apply(request);
        if (url == null || url.isBlank()) {
            return null;
        }
        return "Bearer " + (invalidToken ? "error=\"invalid_token\", " : "") + "resource_metadata=\"" + url + "\"";
    }

    private Map<String, Object> validateAndExtractClaims(String token) {
        String[] segments = token.split("\\.");
        if (segments.length != 3) {
            throw new JwtValidationException("invalid_jwt_structure");
        }

        Map<String, Object> header = parseSegment(segments[0], "invalid_jwt_header");
        Map<String, Object> claims = parseSegment(segments[1], "invalid_jwt_payload");

        String alg = normalize(stringValue(header.get("alg")));
        if (!"RS256".equalsIgnoreCase(alg)) {
            throw new JwtValidationException("unsupported_jwt_algorithm");
        }

        if (publicKeyPath == null) {
            throw new JwtValidationException("jwt_public_key_not_configured");
        }

        verifySignature(segments[0], segments[1], segments[2]);
        validateIssuer(claims);
        validateAudience(claims);
        validateTimeClaims(claims);

        LinkedHashMap<String, Object> normalizedClaims = new LinkedHashMap<>(claims);
        normalizeRoles(normalizedClaims);
        return Map.copyOf(normalizedClaims);
    }

    private Map<String, Object> parseSegment(String segment, String errorCode) {
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(segment);
            return objectMapper.readValue(decoded, MAP_TYPE);
        } catch (Exception ex) {
            throw new JwtValidationException(errorCode, ex);
        }
    }

    private void verifySignature(String headerSegment, String payloadSegment, String signatureSegment) {
        try {
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(loadPublicKey());
            verifier.update((headerSegment + "." + payloadSegment).getBytes(StandardCharsets.UTF_8));
            byte[] signatureBytes = Base64.getUrlDecoder().decode(signatureSegment);
            if (!verifier.verify(signatureBytes)) {
                throw new JwtValidationException("invalid_jwt_signature");
            }
        } catch (JwtValidationException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new JwtValidationException("invalid_jwt_signature", ex);
        }
    }

    private PublicKey loadPublicKey() {
        try {
            String pem;
            if (publicKeyPath.startsWith("classpath:")) {
                Resource resource = resourceLoader.getResource(publicKeyPath);
                if (!resource.exists()) {
                    throw new JwtValidationException("jwt_public_key_not_found");
                }
                try (var inputStream = resource.getInputStream()) {
                    pem = new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
                }
            } else {
                Path path = Path.of(publicKeyPath);
                if (!Files.exists(path)) {
                    throw new JwtValidationException("jwt_public_key_not_found");
                }
                pem = Files.readString(path, StandardCharsets.UTF_8);
            }

            String normalizedPem = pem
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s+", "");
            byte[] keyBytes = Base64.getDecoder().decode(normalizedPem);
            return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(keyBytes));
        } catch (JwtValidationException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new JwtValidationException("jwt_public_key_invalid", ex);
        }
    }

    private void validateIssuer(Map<String, Object> claims) {
        if (issuer == null) {
            return;
        }
        String actualIssuer = normalize(stringValue(claims.get("iss")));
        if (!issuer.equals(actualIssuer)) {
            throw new JwtValidationException("invalid_jwt_issuer");
        }
    }

    private void validateAudience(Map<String, Object> claims) {
        if (audience == null) {
            return;
        }
        Object rawAudience = claims.get("aud");
        if (rawAudience instanceof String audText && audience.equals(audText.trim())) {
            return;
        }
        if (rawAudience instanceof Collection<?> values) {
            for (Object value : values) {
                if (audience.equals(normalize(stringValue(value)))) {
                    return;
                }
            }
        }
        throw new JwtValidationException("invalid_jwt_audience");
    }

    private void validateTimeClaims(Map<String, Object> claims) {
        long nowEpochSeconds = System.currentTimeMillis() / 1000L;
        long issuedAt = requireNumericDate(claims, "iat", "missing_jwt_iat", "invalid_jwt_iat");
        long expiresAt = requireNumericDate(claims, "exp", "missing_jwt_exp", "invalid_jwt_exp");
        Long notBefore = optionalNumericDate(claims, "nbf", "invalid_jwt_nbf");

        if (issuedAt > nowEpochSeconds + CLOCK_SKEW_SECONDS) {
            throw new JwtValidationException("invalid_jwt_iat");
        }
        if (expiresAt <= issuedAt) {
            throw new JwtValidationException("invalid_jwt_exp");
        }
        if (expiresAt <= nowEpochSeconds - CLOCK_SKEW_SECONDS) {
            throw new JwtValidationException("expired_jwt");
        }
        if (notBefore != null && notBefore > nowEpochSeconds + CLOCK_SKEW_SECONDS) {
            throw new JwtValidationException("jwt_not_yet_valid");
        }
    }

    private long requireNumericDate(
            Map<String, Object> claims,
            String claimName,
            String missingErrorCode,
            String invalidErrorCode
    ) {
        Object rawValue = claims.get(claimName);
        if (rawValue == null) {
            throw new JwtValidationException(missingErrorCode);
        }
        return toEpochSeconds(rawValue, invalidErrorCode);
    }

    private Long optionalNumericDate(Map<String, Object> claims, String claimName, String invalidErrorCode) {
        Object rawValue = claims.get(claimName);
        if (rawValue == null) {
            return null;
        }
        return toEpochSeconds(rawValue, invalidErrorCode);
    }

    private long toEpochSeconds(Object rawValue, String invalidErrorCode) {
        if (rawValue instanceof Number number) {
            return number.longValue();
        }
        String value = normalize(stringValue(rawValue));
        if (value == null) {
            throw new JwtValidationException(invalidErrorCode);
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException exception) {
            throw new JwtValidationException(invalidErrorCode, exception);
        }
    }

    private void normalizeRoles(Map<String, Object> claims) {
        Object rawRoles = claims.get("roles");
        if (rawRoles == null) {
            rawRoles = claims.get("role");
        }
        if (rawRoles == null) {
            return;
        }

        Set<String> roles = new LinkedHashSet<>();
        if (rawRoles instanceof String text) {
            for (String token : text.split(",")) {
                String normalized = normalize(token);
                if (normalized != null) {
                    roles.add(normalized.toUpperCase(Locale.ROOT));
                }
            }
        } else if (rawRoles instanceof Collection<?> values) {
            for (Object value : values) {
                String normalized = normalize(stringValue(value));
                if (normalized != null) {
                    roles.add(normalized.toUpperCase(Locale.ROOT));
                }
            }
        } else {
            String normalized = normalize(stringValue(rawRoles));
            if (normalized != null) {
                roles.add(normalized.toUpperCase(Locale.ROOT));
            }
        }

        if (!roles.isEmpty()) {
            claims.put("roles", List.copyOf(roles));
        }
    }

    private static void unauthorized(HttpServletResponse response, String code) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"" + code + "\"}");
    }

    /** Package-private so JwtBearerAuthFilterCsrfTest can pin it without reflection. */
    static boolean requiresCsrfProof(HttpServletRequest request) {
        String method = request.getMethod() == null ? "GET" : request.getMethod().toUpperCase(Locale.ROOT);
        if (SAFE_METHODS.contains(method)) {
            return false;
        }
        return !StringUtils.hasText(request.getHeader(CSRF_HEADER));
    }

    private static void forbidden(HttpServletResponse response, String code) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"" + code + "\"}");
    }

    private static String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String normalize(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        return value.trim();
    }

    /** The session cookie LoginController sets on a successful jwt-mode login (name must match). */
    private static String sessionCookieValue(HttpServletRequest request) {
        jakarta.servlet.http.Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (jakarta.servlet.http.Cookie cookie : cookies) {
            if ("npdev_jwt".equals(cookie.getName())) {
                return normalize(cookie.getValue());
            }
        }
        return null;
    }

    private static final class JwtValidationException extends RuntimeException {
        private final String errorCode;

        private JwtValidationException(String errorCode) {
            super(errorCode);
            this.errorCode = errorCode;
        }

        private JwtValidationException(String errorCode, Throwable cause) {
            super(errorCode, cause);
            this.errorCode = errorCode;
        }

        private String errorCode() {
            return errorCode;
        }
    }
}
