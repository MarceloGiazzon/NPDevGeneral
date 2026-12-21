package com.finalexec.oauth;

import com.npdev.kernel.audit.AuditRecord;
import com.npdev.kernel.ports.AuditLogStore;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * SURF-8: writes the OAuth events ({@code oauth.client.registered}, {@code oauth.consent.granted},
 * {@code oauth.consent.denied}, {@code oauth.token.issued}, {@code oauth.refresh.reuse_detected},
 * {@code oauth.revoked}) to the app's audit log. An audit outage never undoes an OAuth step, so a store
 * failure is swallowed. Nothing secret is ever written: detail keys that name a credential are dropped
 * even if a caller passes one (defence in depth; the callers do not).
 */
public final class AuditLogOAuthAudit implements OAuthServerController.Audit {

    private static final Set<String> SECRET_KEYS = Set.of(
            "code", "token", "access_token", "refresh_token", "code_verifier", "verifier", "code_challenge",
            "client_secret", "password", "authorization");
    /** Outcomes that are not plain successes. */
    private static final Set<String> DENIED_ACTIONS = Set.of("oauth.consent.denied", "oauth.refresh.reuse_detected");

    private final Supplier<AuditLogStore> store;

    public AuditLogOAuthAudit(Supplier<AuditLogStore> store) {
        this.store = store;
    }

    @Override
    public void record(String action, String tenantId, String username, Map<String, Object> details) {
        Map<String, String> meta = new LinkedHashMap<>();
        String clientId = null;
        if (details != null) {
            for (Map.Entry<String, Object> e : details.entrySet()) {
                if (e.getKey() == null || e.getValue() == null || SECRET_KEYS.contains(e.getKey().toLowerCase(Locale.ROOT))) {
                    continue;
                }
                meta.put(e.getKey(), String.valueOf(e.getValue()));
                if ("clientId".equals(e.getKey())) {
                    clientId = String.valueOf(e.getValue());
                }
            }
        }
        try {
            AuditLogStore target = store.get();
            if (target == null) {
                return;
            }
            target.append(AuditRecord.create(tenantId, username, Set.of(), action, "oauthClient", clientId,
                    DENIED_ACTIONS.contains(action) ? "denied" : "success", null, Map.of(), meta));
        } catch (RuntimeException ignored) {
            // an audit outage must not undo an OAuth step
        }
    }
}
