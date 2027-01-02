package com.finalexec.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.auth.mfa.MfaChallengeStore;
import com.finalexec.auth.mfa.MfaStore;
import com.finalexec.auth.mfa.MfaTables;
import com.finalexec.config.ModelHolder;
import com.finalexec.oauth.PublicBaseUrl;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.adapters.idp.github.GitHubIdentityProvider;
import com.npdev.adapters.idp.google.GoogleIdentityProvider;
import com.npdev.adapters.idp.oidc.OidcIdentityProvider;
import com.npdev.kernel.ports.IdentityProvider;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.WebUtils;

import javax.sql.DataSource;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.finalexec.config.DefaultTenant;

/**
 * The browser-facing half of the external identity-provider abstraction (SEC-11,
 * NPDEV_MEGA_ROADMAP.md Session 3b): the {@code authorize} -> provider -> {@code callback}
 * authorization-code round trip, plus a small {@code config} probe the generated login/signup
 * screens use to decide which "Continue with ..." buttons to render.
 *
 * <p>Provider-parameterized: this class name predates a second provider (originally Google-only)
 * and is kept rather than renamed, per this platform's own "don't rename casually" rule -- the
 * class's actual behavior is now provider-agnostic. Each configured provider gets its own route
 * segment ({@code /api/auth/oauth/google/...}, {@code /api/auth/oauth/github/...}); a provider with
 * no client id/secret configured simply has no entry in {@link #providers} and its routes 503.
 *
 * <p>Three browser flows land here, per provider:
 * <ul>
 *   <li><b>Sign up fresh with a provider</b>: {@code authorize?purpose=login} from the signup
 *       screen; the callback creates the {@code identity::User} + linkage and hands back a
 *       session.</li>
 *   <li><b>Log in with a provider thereafter</b>: the same {@code login} callback, now resolving
 *       via the stored linkage.</li>
 *   <li><b>Link a provider to an existing account</b>: {@code authorize?purpose=link} from a
 *       signed-in profile screen; the callback requires a valid session cookie (the JWT filter
 *       validates it before this controller runs) and only links after proving the provider's
 *       email is the account's own.</li>
 * </ul>
 *
 * <p>Credentials/state security: the state parameter is minted and single-use by
 * {@link OAuthStateStore} and tied to the browser by a cookie (CSRF for the redirect leg), shared across every provider -- the
 * provider itself is identified by the callback URL's own path segment, never by the state, so no
 * per-provider state scoping is needed. The client secret never enters the app's config beyond the
 * launcher-injected environment variable. The callback accepts {@code next} only as a same-origin
 * relative path (open-redirect guard).
 *
 * <p>When a given provider is not configured (no client id/secret, or a verify-only deployment
 * with no signing key) its routes report {@code oauth_not_configured}-shaped 503s rather than
 * failing cryptically -- the same degraded shape as {@link LoginController}'s verify-only mode.
 * {@code npdev.auth.oauth.<provider>.<endpoint>} overrides let a deployment point either flow at a
 * local fake provider (the live-verification harness), with each provider's real endpoints as the
 * defaults.
 */
@RestController
@ConditionalOnProperty(name = "npdev.auth.mode", havingValue = "jwt")
public class OAuthGoogleController {

    private static final String CLAIMS_ATTRIBUTE = "npdev.auth.claims";
    private static final String CALLBACK_PATH_TEMPLATE = "/api/auth/oauth/{provider}/callback";
    private static final String AUTHORIZE_PATH_TEMPLATE = "/api/auth/oauth/{provider}/authorize";

    /** Ties a pending sign-in to the browser that started it; see {@link #callback}. */
    static final String STATE_COOKIE = "npdev_oauth_state";
    private static final String STATE_COOKIE_PATH = "/api/auth/oauth";

    private final OAuthStateStore stateStore;
    private final Map<String, IdentityProvider> providers;
    private final Map<String, OAuthGoogleAuthService> authServices;
    private final long expirySeconds;
    /** SEC-9: operator-supplied button labels for OIDC providers (google/github use the built-in names). */
    private final Map<String, String> labels;
    /** SEC-13: used only to ask whether the signed-in user has two-step sign-in on; null in the test-only constructor. */
    private final DataSource dataSource;
    private final ModelHolder modelHolder;
    /** SEC-14: reported to the login page so it can render the e-mail signup form; false in the test-only constructors. */
    private final boolean signupEnabled;
    /** Reported to the login page too: whether a provider sign-in creates an account for someone who has none. */
    private final boolean oauthSignupEnabled;
    /** B38: the one place that knows the app's public address. */
    private final PublicBaseUrl publicBaseUrl;

    /** {@code ?error=} code the login page words: the app has no address a provider could send the person back to. */
    static final String NO_PUBLIC_ADDRESS = "oauth_public_address_unknown";

    @Autowired
    public OAuthGoogleController(
            DataSource dataSource,
            ObjectMapper objectMapper,
            ModelHolder modelHolder,
            @Value("${npdev.auth.jwt.private-key-path:}") String privateKeyPath,
            @Value("${npdev.auth.jwt.issuer:}") String issuer,
            @Value("${npdev.auth.jwt.audience:}") String audience,
            @Value("${npdev.auth.jwt.expiry-seconds:28800}") long expirySeconds,
            @Value("${npdev.auth.oauth.google.client-id:}") String googleClientId,
            @Value("${npdev.auth.oauth.google.client-secret:}") String googleClientSecret,
            @Value("${npdev.auth.oauth.google.authorization-endpoint:https://accounts.google.com/o/oauth2/v2/auth}") String googleAuthorizationEndpoint,
            @Value("${npdev.auth.oauth.google.token-endpoint:https://oauth2.googleapis.com/token}") String googleTokenEndpoint,
            @Value("${npdev.auth.oauth.google.tokeninfo-endpoint:https://oauth2.googleapis.com/tokeninfo}") String googleTokenInfoEndpoint,
            @Value("${npdev.auth.oauth.github.client-id:}") String githubClientId,
            @Value("${npdev.auth.oauth.github.client-secret:}") String githubClientSecret,
            @Value("${npdev.auth.oauth.github.authorization-endpoint:https://github.com/login/oauth/authorize}") String githubAuthorizationEndpoint,
            @Value("${npdev.auth.oauth.github.token-endpoint:https://github.com/login/oauth/access_token}") String githubTokenEndpoint,
            @Value("${npdev.auth.oauth.github.user-endpoint:https://api.github.com/user}") String githubUserEndpoint,
            @Value("${npdev.auth.oauth.github.user-emails-endpoint:https://api.github.com/user/emails}") String githubUserEmailsEndpoint,
            @Value("${npdev.auth.oauth.state-ttl-seconds:600}") long stateTtlSeconds,
            @Value("${npdev.auth.signup.enabled:false}") boolean signupEnabled,
            @Value("${npdev.auth.oauth.signup-enabled:false}") boolean oauthSignupEnabled,
            Environment environment,
            PublicBaseUrl publicBaseUrl
    ) throws Exception {
        this.publicBaseUrl = publicBaseUrl;
        this.signupEnabled = signupEnabled;
        this.oauthSignupEnabled = oauthSignupEnabled;
        this.expirySeconds = expirySeconds;
        this.dataSource = dataSource;
        this.modelHolder = modelHolder;
        this.stateStore = new OAuthStateStore(Math.max(1L, stateTtlSeconds) * 1000L);

        PrivateKey privateKey = (privateKeyPath == null || privateKeyPath.isBlank())
                ? null
                : JwtSigner.loadPrivateKey(LoginController.readKeyFile(
                        new org.springframework.core.io.DefaultResourceLoader(), privateKeyPath));
        // No signing key -> no provider can mint a session, same "verify-only" degradation the
        // single-provider version had: every provider ends up simply absent from `providers` below.
        JwtSigner jwtSigner = privateKey == null
                ? null
                : new JwtSigner(objectMapper, privateKey, issuer, audience, expirySeconds);
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

        Map<String, IdentityProvider> providers = new LinkedHashMap<>();
        Map<String, OAuthGoogleAuthService> authServices = new LinkedHashMap<>();
        if (jwtSigner != null && present(googleClientId) && present(googleClientSecret)) {
            IdentityProvider google = new GoogleIdentityProvider(googleClientId, googleClientSecret,
                    googleAuthorizationEndpoint, googleTokenEndpoint, googleTokenInfoEndpoint, httpClient);
            providers.put(google.providerId(), google);
            authServices.put(google.providerId(), new OAuthGoogleAuthService(dataSource, modelHolder, google, jwtSigner,
                    OidcProviderConfig.domains(environment.getProperty("npdev.auth.oauth.google.allowed-domains")),
                    oauthSignupEnabled));
        }
        if (jwtSigner != null && present(githubClientId) && present(githubClientSecret)) {
            IdentityProvider github = new GitHubIdentityProvider(githubClientId, githubClientSecret,
                    githubAuthorizationEndpoint, githubTokenEndpoint, githubUserEndpoint, githubUserEmailsEndpoint,
                    httpClient);
            providers.put(github.providerId(), github);
            authServices.put(github.providerId(), new OAuthGoogleAuthService(dataSource, modelHolder, github, jwtSigner,
                    OidcProviderConfig.domains(environment.getProperty("npdev.auth.oauth.github.allowed-domains")),
                    oauthSignupEnabled));
        }
        // SEC-9: any number of generic OIDC providers, configured purely by npdev.auth.oidc.* environment.
        Map<String, String> labels = new LinkedHashMap<>();
        if (jwtSigner != null) {
            for (OidcProviderConfig.Entry entry : OidcProviderConfig.fromEnvironment(environment)) {
                String id = entry.settings().providerId();
                if (providers.containsKey(id)) {
                    continue;
                }
                IdentityProvider oidc = new OidcIdentityProvider(entry.settings(), httpClient, java.time.Clock.systemUTC());
                providers.put(id, oidc);
                authServices.put(id, new OAuthGoogleAuthService(
                        dataSource, modelHolder, oidc, jwtSigner, entry.allowedDomains(), oauthSignupEnabled));
                labels.put(id, entry.label());
            }
        }
        this.providers = providers;
        this.authServices = authServices;
        this.labels = labels;
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * Package-private convenience for standalone unit tests: a single fully-wired provider,
     * pre-resolved. Production wiring flows through the Spring constructor above, which can wire
     * several providers side by side.
     */
    OAuthGoogleController(
            OAuthStateStore stateStore,
            IdentityProvider provider,
            OAuthGoogleAuthService authService,
            long expirySeconds
    ) {
        this(stateStore, provider, authService, expirySeconds, null, null);
    }

    /** As above, plus the database/model the SEC-13 "does this user have two-step sign-in" check reads. */
    OAuthGoogleController(
            OAuthStateStore stateStore,
            IdentityProvider provider,
            OAuthGoogleAuthService authService,
            long expirySeconds,
            DataSource dataSource,
            ModelHolder modelHolder
    ) {
        this.stateStore = stateStore;
        this.providers = Map.of(provider.providerId(), provider);
        this.authServices = Map.of(provider.providerId(), authService);
        this.expirySeconds = expirySeconds;
        this.labels = Map.of();
        this.dataSource = dataSource;
        this.modelHolder = modelHolder;
        this.signupEnabled = false;
        this.oauthSignupEnabled = false;
        this.publicBaseUrl = new PublicBaseUrl("");
    }

    /** Every provider this app currently offers a "Continue with ..." button for. */
    @GetMapping("/api/auth/oauth/config")
    public ResponseEntity<Map<String, Object>> config() {
        List<Map<String, Object>> entries = new ArrayList<>();
        for (String providerId : providers.keySet()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", providerId);
            entry.put("label", labelFor(providerId));
            entry.put("authorizePath", authorizePath(providerId));
            entries.add(entry);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("providers", entries);
        body.put("signupEnabled", signupEnabled);
        body.put("oauthSignupEnabled", oauthSignupEnabled);
        return ResponseEntity.ok(body);
    }

    @GetMapping(AUTHORIZE_PATH_TEMPLATE)
    public ResponseEntity<Void> authorize(
            @PathVariable String provider,
            @RequestParam(defaultValue = "login") String purpose,
            @RequestParam(defaultValue = "/") String next,
            HttpServletRequest request
    ) {
        IdentityProvider identityProvider = providers.get(provider);
        if (identityProvider == null) {
            return ResponseEntity.status(503).build();
        }
        String callback = callbackUrl(request, provider);
        if (callback == null) {
            return redirectWithError("/login.html", NO_PUBLIC_ADDRESS);
        }
        String state = stateStore.create("link".equals(purpose) ? "link" : "login", sanitizeNext(next));
        String authorizationUrl;
        try {
            authorizationUrl = identityProvider.authorizationUrl(state, callback);
        } catch (IllegalStateException discoveryFailed) {
            // e.g. OIDC discovery against an unreachable issuer: a 503, not a 500 stack trace.
            return ResponseEntity.status(503).build();
        }
        // Lax for the reason in redirectWithSession: the provider's redirect back must carry it.
        ResponseCookie stateCookie = ResponseCookie.from(STATE_COOKIE, state)
                .httpOnly(true)
                .secure(request.isSecure())
                .sameSite("Lax")
                .path(STATE_COOKIE_PATH)
                .maxAge(stateStore.ttlSeconds())
                .build();
        return ResponseEntity.status(HttpServletResponse.SC_FOUND)
                .header(HttpHeaders.SET_COOKIE, stateCookie.toString())
                .header(HttpHeaders.LOCATION, authorizationUrl)
                .build();
    }

    @GetMapping(CALLBACK_PATH_TEMPLATE)
    public ResponseEntity<Void> callback(
            @PathVariable String provider,
            @RequestParam(required = false) String code,
            @RequestParam(required = false) String state,
            HttpServletRequest request
    ) {
        OAuthGoogleAuthService authService = authServices.get(provider);
        if (authService == null) {
            return ResponseEntity.status(503).build();
        }
        if (code == null || code.isBlank()) {
            return redirectWithError("/", "oauth_provider_refused");
        }
        // Only the browser that started a sign-in may finish it. The cookie needs no clearing: the state is
        // single-use here and the cookie expires with it.
        OAuthStateStore.Pending pending = startedByThisBrowser(request, state)
                ? stateStore.consume(state).orElse(null)
                : null;
        if (pending == null) {
            return redirectWithError("/", "oauth_state_invalid");
        }
        String target = sanitizeNext(pending.next());

        String callback = callbackUrl(request, provider);
        if (callback == null) {
            return redirectWithError("/login.html", NO_PUBLIC_ADDRESS);
        }
        if ("link".equals(pending.purpose())) {
            return handleLinkCallback(authService, code, target, request, callback);
        }
        OAuthGoogleAuthService.SessionTicket ticket =
                authService.resolveAndSignIn(code, callback, DefaultTenant.id());
        if (ticket.token() == null) {
            return redirectWithError(target, ticket.errorCode());
        }
        // SEC-13: a user with two-step sign-in on gets the same second step after a provider sign-in --
        // otherwise linking a social account would be a way around it. The token minted above is
        // discarded (never reaches the browser) and no cookie is set; only the login/signup leg is gated
        // (the account-LINK leg runs for an already-signed-in user and returns above).
        Boolean mfaRequired = mfaRequiredFor(ticket);
        if (mfaRequired == null) {
            return redirectWithError(target, "oauth_login_failed");
        }
        if (mfaRequired) {
            String challenge = MfaChallengeStore.shared().create(ticket.tenantId(), ticket.username(), target);
            return ResponseEntity.status(HttpServletResponse.SC_FOUND)
                    .header(HttpHeaders.LOCATION, "/login.html?mfa=" + challenge + "&next="
                            + URLEncoder.encode(target, StandardCharsets.UTF_8))
                    .build();
        }
        return redirectWithSession(ticket, target, request);
    }

    private static boolean startedByThisBrowser(HttpServletRequest request, String state) {
        Cookie cookie = WebUtils.getCookie(request, STATE_COOKIE);
        return cookie != null && state != null && MessageDigest.isEqual(
                cookie.getValue().getBytes(StandardCharsets.UTF_8), state.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Whether the just-authenticated user has a CONFIRMED authenticator enrollment. {@code false} when the
     * app has no {@code identity::UserMfa} (older identity pack). {@code null} = could not be determined
     * (database error): the caller fails closed rather than minting a session without the check.
     */
    private Boolean mfaRequiredFor(OAuthGoogleAuthService.SessionTicket ticket) {
        if (dataSource == null || modelHolder == null) {
            return Boolean.FALSE;
        }
        String mfaTable = MfaTables.userMfaTable(modelHolder.get());
        if (mfaTable == null) {
            return Boolean.FALSE;
        }
        java.util.Optional<IdentityPackTableNames> tables = IdentityPackTableNames.tryResolve(modelHolder.get());
        if (tables.isEmpty()) {
            return Boolean.FALSE;
        }
        try (Connection connection = dataSource.getConnection()) {
            return MfaStore.isEnabledForUsername(connection, tables.get().usersTable(), mfaTable,
                    ticket.username(), ticket.tenantId());
        } catch (Exception exception) {
            java.util.logging.Logger.getLogger(OAuthGoogleController.class.getName())
                    .log(java.util.logging.Level.WARNING, "Could not determine MFA state after provider sign-in", exception);
            return null;
        }
    }

    private ResponseEntity<Void> handleLinkCallback(
            OAuthGoogleAuthService authService, String code, String target, HttpServletRequest request, String callback
    ) {
        @SuppressWarnings("unchecked")
        Map<String, Object> claims = (Map<String, Object>) request.getAttribute(CLAIMS_ATTRIBUTE);
        if (claims == null || claims.isEmpty()) {
            return redirectWithError(target, "oauth_link_requires_session");
        }
        String actor = claimAsString(claims, "actor_id");
        if (actor == null) {
            actor = claimAsString(claims, "sub");
        }
        String tenant = claimAsString(claims, "tenant_id");
        if (tenant == null) {
            tenant = DefaultTenant.id();
        }
        OAuthGoogleAuthService.SessionTicket ticket =
                authService.linkToAuthenticatedUser(code, callback, tenant, actor);
        if (ticket.outcome() == OAuthGoogleAuthService.Outcome.LINKED) {
            return redirectWithError(target, null);
        }
        return redirectWithError(target, ticket.errorCode());
    }

    private ResponseEntity<Void> redirectWithSession(
            OAuthGoogleAuthService.SessionTicket ticket,
            String target,
            HttpServletRequest request
    ) {
        // SameSite=Lax, not Strict (REG-233): Lax still blocks this cookie from riding along on
        // cross-site subrequests and form posts -- CSRF protection is preserved -- but it permits
        // the cookie on a top-level GET navigation that lands here via a cross-site redirect, which
        // Strict does not. That distinction is required here specifically: the account-LINK leg of
        // this very flow (handleLinkCallback, above) depends on JwtBearerAuthFilter reading this
        // same npdev_jwt cookie back on the redirect FROM the provider to our own callback URL -- a
        // top-level navigation browsers treat as cross-site-initiated even though the destination
        // is same-origin. With Strict, the cookie set here on a prior login never rode along on
        // that hop and the link leg failed with oauth_link_requires_session every time.
        ResponseCookie sessionCookie = SessionCookies.session(ticket.token(), expirySeconds, request.isSecure());
        return ResponseEntity.status(HttpServletResponse.SC_FOUND)
                .header(HttpHeaders.SET_COOKIE, sessionCookie.toString())
                .header(HttpHeaders.LOCATION, target)
                .build();
    }

    private ResponseEntity<Void> redirectWithError(String target, String errorCode) {
        String location = target + (errorCode == null || errorCode.isBlank() ? "" : "?error=" + errorCode);
        return ResponseEntity.status(HttpServletResponse.SC_FOUND)
                .header(HttpHeaders.LOCATION, location)
                .build();
    }

    /**
     * Open-redirect guard for the {@code next} parameter: only same-origin relative paths are
     * accepted. Anything else (absolute URL, protocol-relative, backslash tricks) falls back to
     * the app root. Static so the test suite can pin it directly.
     */
    static String sanitizeNext(String next) {
        // A browser drops tabs and line breaks from an address, so "/<tab>/host" would read as "//host".
        if (next == null || next.chars().anyMatch(Character::isISOControl)) {
            return "/";
        }
        String candidate = next.trim();
        boolean relative = candidate.startsWith("/")
                && !candidate.startsWith("//")
                && !candidate.contains("://")
                && !candidate.contains("\\");
        return relative ? candidate : "/";
    }

    private static String authorizePath(String provider) {
        return "/api/auth/oauth/" + provider + "/authorize";
    }

    /** Display label for the login page's button text -- UI-only, so it stays out of the kernel port. */
    private String labelFor(String providerId) {
        String configured = labels.get(providerId);
        if (configured != null) {
            return configured;
        }
        return switch (providerId) {
            case "google" -> "Google";
            case "github" -> "GitHub";
            default -> providerId;
        };
    }

    /**
     * The absolute callback URL this app serves for the given provider to redirect back to; the provider keys
     * the authorization by this exact value. Built on {@link PublicBaseUrl} (B38), so sign-in starts from the
     * app's public address (or a loopback one). Null when there is no such address.
     */
    private String callbackUrl(HttpServletRequest request, String provider) {
        String base = publicBaseUrl.of(request);
        return base == null ? null : base + "/api/auth/oauth/" + provider + "/callback";
    }

    private static String claimAsString(Map<String, Object> claims, String key) {
        if (claims == null || key == null) {
            return null;
        }
        Object value = claims.get(key);
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isBlank() ? null : text;
    }
}
