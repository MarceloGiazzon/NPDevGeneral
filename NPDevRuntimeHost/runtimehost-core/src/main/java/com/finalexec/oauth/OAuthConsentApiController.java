package com.finalexec.oauth;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * SURF-8/9: the API behind {@code /oauth-consent.html} and the "Connected apps" list
 * ({@code contracts/oauth.md} §4 and §6). Everything is under {@code /api/}, so
 * {@code JwtBearerAuthFilter} has already authenticated the user and enforced the CSRF header on POST
 * and DELETE before these methods run; the {@link CallerResolver} only reads who that user is.
 */
@RestController
public class OAuthConsentApiController {

    /** The signed-in user, as the existing controllers see it. */
    public interface Caller {
        String tenantId();

        String username();

        /** Titles of {@code AgentToolCatalog.toolsFor(model, callerRoles)} -- what the client will be able to do. */
        List<String> toolTitles();
    }

    public interface CallerResolver {
        /** Empty when the request carries no authenticated user. */
        Optional<Caller> current(HttpServletRequest request);
    }

    private final OAuthServerController.Settings settings;
    private final OAuthStore store;
    private final OAuthEphemeralStore ephemeral;
    private final OAuthServerController.Audit audit;
    private final CallerResolver callers;
    private final OAuthServerController.AccessTokenMinter minter;

    public OAuthConsentApiController(OAuthServerController.Settings settings, OAuthStore store,
                                     OAuthEphemeralStore ephemeral, OAuthServerController.Audit audit,
                                     CallerResolver callers, OAuthServerController.AccessTokenMinter minter) {
        this.settings = settings;
        this.store = store;
        this.ephemeral = ephemeral;
        this.audit = audit;
        this.callers = callers;
        this.minter = minter;
    }

    private static String who(Caller c) {
        return c.tenantId() + "/" + c.username();
    }

    @GetMapping("/api/oauth/consent/{consentId}")
    public ResponseEntity<Map<String, Object>> show(@PathVariable String consentId, HttpServletRequest request) {
        Optional<Caller> caller = settings.enabled() ? callers.current(request) : Optional.empty();
        if (caller.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        Optional<OAuthEphemeralStore.PendingConsent> p = ephemeral.claim(consentId, who(caller.get()));
        if (p.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("clientName", p.get().clientName());
        out.put("redirectHost", RedirectUriRules.hostOf(p.get().redirectUri()));
        out.put("loopbackOnly", RedirectUriRules.isLoopback(p.get().redirectUri()));
        out.put("user", caller.get().username());
        out.put("tools", caller.get().toolTitles());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(out);
    }

    @PostMapping("/api/oauth/consent/{consentId}")
    public ResponseEntity<Map<String, Object>> decide(@PathVariable String consentId,
                                                      @RequestBody Map<String, Object> body,
                                                      HttpServletRequest request) {
        Optional<Caller> caller = settings.enabled() ? callers.current(request) : Optional.empty();
        if (caller.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        Object decision = body == null ? null : body.get("decision");
        if (!"allow".equals(decision) && !"deny".equals(decision)) {
            return ResponseEntity.badRequest().body(Map.of("error", "decision must be allow or deny"));
        }
        Caller c = caller.get();
        // Read before the consent is consumed, so an unreadable database leaves it usable. A caller who is not
        // an active user has no version: -1 is never current, so the code is refused at the exchange.
        int grantVersion = "allow".equals(decision)
                ? minter.tokenVersion(c.tenantId(), c.username()).orElse(-1) : -1;
        Optional<OAuthEphemeralStore.PendingConsent> taken = ephemeral.takeConsent(consentId, who(c));
        if (taken.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        OAuthEphemeralStore.PendingConsent p = taken.get();
        if ("deny".equals(decision)) {
            audit.record("oauth.consent.denied", c.tenantId(), c.username(), Map.of("clientId", p.clientId()));
            return noStore(Map.of("redirectTo",
                    OAuthServerController.withParams(p.redirectUri(), Map.of("error", "access_denied"), p.state())));
        }
        String code = Pkce.randomToken();
        ephemeral.putCode(new OAuthEphemeralStore.AuthCode(code, p.clientId(), p.redirectUri(), p.codeChallenge(),
                c.tenantId(), c.username(), p.scope(), p.resource(),
                ephemeral.now().plus(OAuthEphemeralStore.CODE_TTL), grantVersion));
        audit.record("oauth.consent.granted", c.tenantId(), c.username(), Map.of("clientId", p.clientId()));
        return noStore(Map.of("redirectTo",
                OAuthServerController.withParams(p.redirectUri(), Map.of("code", code), p.state())));
    }

    /** {@code {"connections":[{clientId, clientName, connectedAt, lastUsedAt}]}}, instants as ISO-8601 UTC strings. */
    @GetMapping("/api/oauth/connections")
    public ResponseEntity<Map<String, Object>> connections(HttpServletRequest request) {
        Optional<Caller> caller = settings.enabled() ? callers.current(request) : Optional.empty();
        if (caller.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        Instant now = ephemeral.now();
        OptionalInt version = minter.tokenVersion(caller.get().tenantId(), caller.get().username());
        List<OAuthStore.ClientConnection> live = version.isEmpty() ? List.of()
                : store.connectionsOf(caller.get().tenantId(), caller.get().username(), version.getAsInt(), now);
        List<Map<String, Object>> items = live.stream().map(cc -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("clientId", cc.clientId());
                    m.put("clientName", cc.clientName());
                    m.put("connectedAt", cc.connectedAt() == null ? null : cc.connectedAt().toString());
                    m.put("lastUsedAt", cc.lastUsedAt() == null ? null : cc.lastUsedAt().toString());
                    return m;
                }).toList();
        return noStore(Map.of("connections", items));
    }

    @DeleteMapping("/api/oauth/connections/{clientId}")
    public ResponseEntity<Map<String, Object>> disconnect(@PathVariable String clientId, HttpServletRequest request) {
        Optional<Caller> caller = settings.enabled() ? callers.current(request) : Optional.empty();
        if (caller.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        int n = store.revokeUserClient(caller.get().tenantId(), caller.get().username(), clientId, ephemeral.now());
        if (n > 0) {
            audit.record("oauth.revoked", caller.get().tenantId(), caller.get().username(), Map.of("clientId", clientId));
        }
        return noStore(Map.of("revoked", n));
    }

    private static ResponseEntity<Map<String, Object>> noStore(Map<String, Object> body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
