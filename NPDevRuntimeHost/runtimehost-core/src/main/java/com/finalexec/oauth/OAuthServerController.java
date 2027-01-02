package com.finalexec.oauth;

import com.finalexec.auth.ClientAddress;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SURF-8: registration, authorize, token and revoke ({@code contracts/oauth.md} §3-§6). The two
 * discovery documents live in {@link OAuthMetadataController}.
 *
 * <p>Every route answers 404 unless the model enables {@code agentAccess.channels.mcp} with
 * {@code oauth.enabled} ({@link Settings#enabled()}, read per call so a model hot reload applies).
 * The collaborators are small interfaces on purpose: {@link OAuthWiring} binds them to the real
 * classes, the tests pass fakes.
 *
 * <p>No outbound call is made here: {@code /oauth/register} and {@code /oauth/token} must answer in
 * well under the 10 s Claude gives them.
 */
@RestController
public class OAuthServerController {

    /** Read from the compiled model each call (a hot reload may change it). */
    public interface Settings {
        /** {@code mcp.enabled && mcp.oauth.enabled}. */
        boolean enabled();

        int accessTokenMinutes();

        int refreshTokenDays();

        List<String> extraRedirectUris();

        /** The model namespace, shown as {@code resource_name}. */
        String resourceName();

        /** WP-08b; false until client-id-metadata documents are implemented. */
        boolean cimdEnabled();
    }

    /** Mints an ordinary app JWT with the user's CURRENT roles, only for a grant that is still current. */
    public interface AccessTokenMinter {
        /**
         * The user's current {@code token_version}; empty when the user is gone or disabled.
         *
         * @throws RuntimeException when the answer is unknown
         */
        OptionalInt tokenVersion(String tenantId, String username);

        /**
         * @param grantVersion the {@code token_version} the person had when they gave the grant
         * @param clientId     the connected app the token is for
         * @param grantId      the connection (token family) it belongs to; the token dies when that is revoked
         * @return the token, or empty when the user is gone or disabled, or has ended their sessions since
         * @throws RuntimeException when the answer is unknown (signing key missing, database fault): the
         *                          caller answers 503 and revokes nothing
         */
        Optional<String> mint(String tenantId, String username, int grantVersion, Duration lifetime, String clientId,
                              String grantId);
    }

    /** Audit trail. Details must never carry a token, a code or a verifier. */
    public interface Audit {
        void record(String action, String tenantId, String username, Map<String, Object> details);
    }

    public interface BaseUrl {
        /** The address to publish ({@link PublicBaseUrl}), or null when the app has none it can trust (B38). */
        String of(HttpServletRequest request);
    }

    static final int MAX_CLIENTS = 10_000;
    static final int REGISTRATIONS_PER_IP_PER_MINUTE = 20;
    /** Higher than registration on purpose: claude.ai calls /token from a few shared server IPs for ALL users. */
    static final int TOKEN_CALLS_PER_IP_PER_MINUTE = 300;
    static final int MAX_REDIRECT_URIS = 10;
    static final int MAX_REDIRECT_URI_LENGTH = 512;
    private static final Set<String> KNOWN_SCOPES = Set.of("mcp", "offline_access");

    private final Settings settings;
    private final OAuthStore store;
    private final OAuthEphemeralStore ephemeral;
    private final AccessTokenMinter minter;
    private final Audit audit;
    private final BaseUrl baseUrl;
    private final Map<String, long[]> rate = new ConcurrentHashMap<>(); // key -> [windowStartMillis, count]

    public OAuthServerController(Settings settings, OAuthStore store, OAuthEphemeralStore ephemeral,
                                 AccessTokenMinter minter, Audit audit, BaseUrl baseUrl) {
        this.settings = settings;
        this.store = store;
        this.ephemeral = ephemeral;
        this.minter = minter;
        this.audit = audit;
        this.baseUrl = baseUrl;
    }

    // ------------------------------------------------------------------ §3 registration

    @PostMapping(path = "/oauth/register", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> register(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        if (!settings.enabled()) {
            return ResponseEntity.notFound().build();
        }
        if (!allow("register:" + ClientAddress.of(request), REGISTRATIONS_PER_IP_PER_MINUTE)) {
            return oauthError(HttpStatus.TOO_MANY_REQUESTS, "slow_down", "too many registrations");
        }
        if (baseUrl.of(request) == null) {
            return oauthError(HttpStatus.SERVICE_UNAVAILABLE, "temporarily_unavailable", PublicBaseUrl.UNKNOWN_MESSAGE);
        }
        Object method = body.get("token_endpoint_auth_method");
        if (method != null && !"none".equals(method)) {
            return oauthError(HttpStatus.BAD_REQUEST, "invalid_client_metadata", "token_endpoint_auth_method must be none");
        }
        List<String> uris = new ArrayList<>();
        if (body.get("redirect_uris") instanceof List<?> list) {
            for (Object o : list) {
                uris.add(String.valueOf(o));
            }
        }
        if (uris.isEmpty() || uris.size() > MAX_REDIRECT_URIS
                || uris.stream().anyMatch(u -> u.length() > MAX_REDIRECT_URI_LENGTH
                || !RedirectUriRules.registrable(u, settings.extraRedirectUris()))) {
            return oauthError(HttpStatus.BAD_REQUEST, "invalid_redirect_uri", "redirect_uri not allowed");
        }
        Instant now = ephemeral.now();
        if (store.countClients() >= MAX_CLIENTS) {
            store.deleteStaleClients(now.minus(Duration.ofDays(7)), now);
            if (store.countClients() >= MAX_CLIENTS) {
                return oauthError(HttpStatus.SERVICE_UNAVAILABLE, "temporarily_unavailable", "too many clients");
            }
        }
        String name = cleanName(body.get("client_name"));
        OAuthStore.OAuthClient client = store.register(new OAuthStore.OAuthClient(
                UUID.randomUUID().toString(), null, name, List.copyOf(new LinkedHashSet<>(uris)), now, null));
        audit.record("oauth.client.registered", null, null, Map.of("clientId", client.clientId(), "clientName", name));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("client_id", client.clientId());
        out.put("client_id_issued_at", now.getEpochSecond());
        out.put("client_name", name);
        out.put("redirect_uris", client.redirectUris());
        out.put("grant_types", List.of("authorization_code", "refresh_token"));
        out.put("response_types", List.of("code"));
        out.put("token_endpoint_auth_method", "none");
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(out);
    }

    static String cleanName(Object raw) {
        String s = raw == null ? "" : String.valueOf(raw).replaceAll("\\p{Cntrl}", "").trim();
        if (s.length() > 100) {
            s = s.substring(0, 100).trim();
        }
        return s.isEmpty() ? "MCP client" : s;
    }

    /** Fixed one-minute window per key. The key carries {@link ClientAddress#of} (right-most X-Forwarded-For entry, else the socket peer). */
    private boolean allow(String key, int perMinute) {
        long now = System.currentTimeMillis();
        long[] slot = rate.compute(key, (k, v) -> {
            if (v == null || now - v[0] >= 60_000) {
                return new long[]{now, 1};
            }
            v[1]++;
            return v;
        });
        if (rate.size() > 50_000) {
            rate.entrySet().removeIf(e -> now - e.getValue()[0] >= 60_000);
        }
        return slot[1] <= perMinute;
    }

    // ------------------------------------------------------------------ §4 authorize

    @GetMapping("/oauth/authorize")
    public ResponseEntity<String> authorize(@RequestParam Map<String, String> q, HttpServletRequest request) {
        if (!settings.enabled()) {
            return ResponseEntity.notFound().build();
        }
        String base = baseUrl.of(request);
        if (base == null) {
            return noAddressPage(request);
        }
        String clientId = q.get("client_id");
        String redirectUri = q.get("redirect_uri");
        Optional<OAuthStore.OAuthClient> client = clientId == null || clientId.length() > 191
                ? Optional.empty() : store.findClient(clientId);
        // Step 1: never redirect to an unverified URI.
        if (client.isEmpty() || redirectUri == null
                || client.get().redirectUris().stream().noneMatch(r -> RedirectUriRules.matches(r, redirectUri))) {
            return errorPage(request);
        }
        String state = q.get("state");
        // Step 2: errors go back to the client.
        if (!"code".equals(q.get("response_type"))) {
            return redirect(withParams(redirectUri, Map.of("error", "unsupported_response_type"), state));
        }
        if (!"S256".equals(q.get("code_challenge_method")) || !Pkce.isValidChallenge(q.get("code_challenge"))) {
            return redirect(withParams(redirectUri, Map.of("error", "invalid_request",
                    "error_description", "PKCE S256 required"), state));
        }
        String resource = q.get("resource");
        if (resource != null && !resource.equals(base + "/api/mcp")) {
            return redirect(withParams(redirectUri, Map.of("error", "invalid_target",
                    "error_description", wrongResource(base)), state));
        }
        // Step 3: park and send the browser to the generated consent page. A relative Location keeps
        // the browser on the host it is already on (no dependence on the Host header or a proxy).
        String consentId = Pkce.randomToken();
        boolean parked = ephemeral.park(new OAuthEphemeralStore.PendingConsent(consentId, clientId,
                client.get().clientName(), redirectUri, q.get("code_challenge"), state,
                knownScopes(q.get("scope")), resource, null,
                ephemeral.now().plus(OAuthEphemeralStore.CONSENT_TTL)));
        if (!parked) {
            return redirect(withParams(redirectUri, Map.of("error", "temporarily_unavailable"), state));
        }
        return redirect("/oauth-consent.html?consent=" + consentId);
    }

    /** The scopes we know, in request order, default {@code mcp}; anything else is dropped. */
    static String knownScopes(String requested) {
        Set<String> out = new LinkedHashSet<>();
        if (requested != null) {
            for (String s : requested.trim().split("\\s+")) {
                if (KNOWN_SCOPES.contains(s)) {
                    out.add(s);
                }
            }
        }
        return out.isEmpty() ? "mcp" : String.join(" ", out);
    }

    // ------------------------------------------------------------------ §5 token

    @PostMapping(path = "/oauth/token", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> token(@RequestParam MultiValueMap<String, String> form,
                                                     HttpServletRequest request) {
        if (!settings.enabled()) {
            return ResponseEntity.notFound().build();
        }
        if (!allow("token:" + ClientAddress.of(request), TOKEN_CALLS_PER_IP_PER_MINUTE)) {
            return oauthError(HttpStatus.TOO_MANY_REQUESTS, "slow_down", null);
        }
        String grant = form.getFirst("grant_type");
        try {
            if ("authorization_code".equals(grant)) {
                return codeGrant(form, request);
            }
            if ("refresh_token".equals(grant)) {
                return refreshGrant(form);
            }
        } catch (RuntimeException unknownOutcome) {
            // The signing key or the database is not answering: nothing was revoked, the client may retry.
            return oauthError(HttpStatus.SERVICE_UNAVAILABLE, "temporarily_unavailable", null);
        }
        return oauthError(HttpStatus.BAD_REQUEST, "unsupported_grant_type", null);
    }

    private ResponseEntity<Map<String, Object>> codeGrant(MultiValueMap<String, String> form, HttpServletRequest request) {
        // Consume first: a code is dead after this line whatever happens.
        Optional<OAuthEphemeralStore.AuthCode> taken = ephemeral.takeCode(form.getFirst("code"));
        if (taken.isEmpty()) {
            return oauthError(HttpStatus.BAD_REQUEST, "invalid_grant", "code unknown, used or expired");
        }
        OAuthEphemeralStore.AuthCode code = taken.get();
        if (!code.clientId().equals(form.getFirst("client_id"))
                || !code.redirectUri().equals(form.getFirst("redirect_uri"))
                || !Pkce.verify(form.getFirst("code_verifier"), code.codeChallenge())) {
            return oauthError(HttpStatus.BAD_REQUEST, "invalid_grant", "code does not match");
        }
        String resource = form.getFirst("resource");
        if (resource != null) {
            String base = baseUrl.of(request);
            if (base == null || !resource.equals(base + "/api/mcp")) {
                return oauthError(HttpStatus.BAD_REQUEST, "invalid_target",
                        base == null ? PublicBaseUrl.UNKNOWN_MESSAGE : wrongResource(base));
            }
        }
        Instant now = ephemeral.now();
        String familyId = OAuthStore.newFamilyId(code.tokenVersion());
        Optional<String> access = minter.mint(code.tenantId(), code.username(), code.tokenVersion(),
                Duration.ofMinutes(settings.accessTokenMinutes()), code.clientId(), familyId);
        if (access.isEmpty()) {
            return oauthError(HttpStatus.BAD_REQUEST, "invalid_grant", "user unavailable");
        }
        String refresh = Pkce.randomToken();
        store.insertRefresh(new OAuthStore.RefreshRow(Pkce.sha256Hex(refresh),
                familyId,
                code.clientId(), code.tenantId(), code.username(), code.scope(), now,
                now.plus(Duration.ofDays(settings.refreshTokenDays())), now, null, null));
        store.touchClient(code.clientId(), now);
        audit.record("oauth.token.issued", code.tenantId(), code.username(),
                Map.of("clientId", code.clientId(), "grant", "authorization_code"));
        return tokenResponse(access.get(), refresh, code.scope());
    }

    private ResponseEntity<Map<String, Object>> refreshGrant(MultiValueMap<String, String> form) {
        String presented = form.getFirst("refresh_token");
        if (presented == null || presented.isBlank()) {
            return oauthError(HttpStatus.BAD_REQUEST, "invalid_request", "refresh_token required");
        }
        Instant now = ephemeral.now();
        Optional<OAuthStore.RefreshRow> found = store.findRefresh(Pkce.sha256Hex(presented));
        if (found.isEmpty()) {
            return oauthError(HttpStatus.BAD_REQUEST, "invalid_grant", null);
        }
        OAuthStore.RefreshRow row = found.get();
        if (row.replacedBy() != null) {
            // Reuse of a rotated token: someone else has a copy. Kill the family.
            store.revokeFamily(row.familyId(), now);
            audit.record("oauth.refresh.reuse_detected", row.tenantId(), row.username(),
                    Map.of("clientId", row.clientId(), "familyId", row.familyId()));
            return oauthError(HttpStatus.BAD_REQUEST, "invalid_grant", null);
        }
        if (!row.live(now) || !row.clientId().equals(form.getFirst("client_id"))) {
            return oauthError(HttpStatus.BAD_REQUEST, "invalid_grant", null);
        }
        // Empty also when the person ended their sessions after granting this: the family dies with them.
        Optional<String> access = minter.mint(row.tenantId(), row.username(), row.tokenVersion(),
                Duration.ofMinutes(settings.accessTokenMinutes()), row.clientId(), row.familyId());
        if (access.isEmpty()) {
            store.revokeFamily(row.familyId(), now);
            return oauthError(HttpStatus.BAD_REQUEST, "invalid_grant", "user unavailable");
        }
        String next = Pkce.randomToken();
        String nextHash = Pkce.sha256Hex(next);
        if (!store.markRotated(row.tokenHash(), nextHash, now)) {
            // Lost a race with a concurrent refresh of the same token: treat as reuse.
            store.revokeFamily(row.familyId(), now);
            audit.record("oauth.refresh.reuse_detected", row.tenantId(), row.username(),
                    Map.of("clientId", row.clientId(), "familyId", row.familyId()));
            return oauthError(HttpStatus.BAD_REQUEST, "invalid_grant", null);
        }
        // created_at stays the connection's start (what "connected since" shows); last_used_at is this refresh.
        store.insertRefresh(new OAuthStore.RefreshRow(nextHash, row.familyId(), row.clientId(), row.tenantId(),
                row.username(), row.scope(), row.createdAt(), now.plus(Duration.ofDays(settings.refreshTokenDays())),
                now, null, null));
        // "Disconnect" (or a reuse detection) may have arrived between the rotation above and this insert, which
        // would then have re-opened the family just closed. Close the new row too: the tokens answered below are
        // dead, as if the revocation had arrived a moment later.
        if (store.findRefresh(row.tokenHash()).map(old -> old.revokedAt() != null).orElse(true)) {
            store.revokeFamily(row.familyId(), now);
        }
        store.touchClient(row.clientId(), now);
        audit.record("oauth.token.issued", row.tenantId(), row.username(),
                Map.of("clientId", row.clientId(), "grant", "refresh_token"));
        return tokenResponse(access.get(), next, row.scope());
    }

    private ResponseEntity<Map<String, Object>> tokenResponse(String access, String refresh, String scope) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("access_token", access);
        out.put("token_type", "Bearer");
        out.put("expires_in", settings.accessTokenMinutes() * 60);
        out.put("refresh_token", refresh);
        out.put("scope", scope == null ? "mcp" : scope);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header(HttpHeaders.PRAGMA, "no-cache").body(out);
    }

    // ------------------------------------------------------------------ §6 revoke

    @PostMapping(path = "/oauth/revoke", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<Void> revoke(@RequestParam MultiValueMap<String, String> form) {
        if (!settings.enabled()) {
            return ResponseEntity.notFound().build();
        }
        String token = form.getFirst("token");
        if (token != null && !token.isBlank()) {
            store.findRefresh(Pkce.sha256Hex(token)).ifPresent(row -> {
                store.revokeFamily(row.familyId(), ephemeral.now());
                audit.record("oauth.revoked", row.tenantId(), row.username(), Map.of("clientId", row.clientId()));
            });
        }
        return ResponseEntity.ok().build(); // RFC 7009: always 200
    }

    // ------------------------------------------------------------------ helpers

    /**
     * {@code redirectUri} with the given query parameters (and {@code state} when present) appended, every
     * name and value percent-encoded so a hostile {@code state} cannot add parameters or a fragment.
     */
    static String withParams(String redirectUri, Map<String, String> params, String state) {
        StringBuilder out = new StringBuilder(redirectUri);
        char separator = redirectUri.indexOf('?') >= 0 ? '&' : '?';
        for (Map.Entry<String, String> e : params.entrySet()) {
            out.append(separator).append(encode(e.getKey())).append('=').append(encode(e.getValue()));
            separator = '&';
        }
        if (state != null) {
            out.append(separator).append("state=").append(encode(state));
        }
        return out.toString();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static ResponseEntity<String> redirect(String location) {
        return ResponseEntity.status(HttpStatus.FOUND).cacheControl(CacheControl.noStore()).location(URI.create(location)).build();
    }

    private static String wrongResource(String base) {
        return "resource is not " + base + "/api/mcp, this app's address (" + PublicBaseUrl.VARIABLE + " sets it)";
    }

    private static ResponseEntity<String> errorPage(HttpServletRequest request) {
        return page(request, HttpStatus.BAD_REQUEST,
                "This connection request is not valid (unknown client or redirect address).",
                "Este pedido de conex&atilde;o n&atilde;o &eacute; v&aacute;lido (cliente ou endere&ccedil;o de retorno desconhecido).");
    }

    /** B38: no address to publish, so no connection can be set up; says which variable fixes it. */
    private static ResponseEntity<String> noAddressPage(HttpServletRequest request) {
        return page(request, HttpStatus.SERVICE_UNAVAILABLE,
                "This app does not know its public address. Whoever runs it has to set NPDEV_PUBLIC_BASE_URL "
                        + "(for example https://app.example.com) and restart it.",
                "Este aplicativo n&atilde;o sabe o pr&oacute;prio endere&ccedil;o p&uacute;blico. Quem o administra "
                        + "precisa definir NPDEV_PUBLIC_BASE_URL (por exemplo https://app.example.com) e reinici&aacute;-lo.");
    }

    /** Static text only (never echo a request parameter into HTML); English or Portuguese by Accept-Language. */
    private static ResponseEntity<String> page(HttpServletRequest request, HttpStatus status, String english,
                                               String inPortuguese) {
        String language = request.getHeader(HttpHeaders.ACCEPT_LANGUAGE);
        boolean portuguese = language != null && language.trim().toLowerCase(Locale.ROOT).startsWith("pt");
        String title = portuguese ? "Erro de conex&atilde;o" : "Connection error";
        String html = "<!DOCTYPE html><html lang=\"" + (portuguese ? "pt" : "en") + "\"><head><meta charset=\"utf-8\">"
                + "<title>" + title + "</title></head><body><h1>" + title + "</h1><p>"
                + (portuguese ? inPortuguese : english) + "</p></body></html>";
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).contentType(MediaType.TEXT_HTML).body(html);
    }

    private static ResponseEntity<Map<String, Object>> oauthError(HttpStatus status, String error, String description) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        if (description != null) {
            body.put("error_description", description);
        }
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache").body(body);
    }
}
