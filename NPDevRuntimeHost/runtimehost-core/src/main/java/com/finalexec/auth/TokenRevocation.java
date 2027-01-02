package com.finalexec.auth;

import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.kernel.ExecutionContext;
import com.npdev.runtime.support.IdentityRoleLookup;

import javax.sql.DataSource;
import java.util.Map;

/**
 * Whether a signed token was ended after it was issued: its person's sessions were ended (token version) or the
 * one device it belongs to was signed out (session). Many handlers read the claims themselves instead of asking
 * the context resolver, so the gate in front of all of them asks here. The decision itself is
 * {@link IdentityRoleLookup}'s, the same one the resolver and the generated CRUD code use.
 */
public final class TokenRevocation {

    private TokenRevocation() {
    }

    /**
     * @param claims the verified claims of the request
     * @return {@code null} when the token still stands (or the claims do not come from a signed token, such as an
     *         API key's), else {@code token_revoked} or {@code session_revoked}
     * @throws RuntimeException when the session table cannot be read: the answer is unknown, refuse the request
     */
    public static String refusal(Map<?, ?> claims, DataSource dataSource, IdentityPackTableNames tables) {
        // Every token NPDev signs carries iat; an API key's claims do not.
        if (claims == null || claims.get("iat") == null || dataSource == null || tables == null) {
            return null;
        }
        Object subject = claims.get("actor_id") != null ? claims.get("actor_id") : claims.get("sub");
        if (subject == null || String.valueOf(subject).isBlank()) {
            return null;
        }
        Object tenant = claims.get("tenant_id") != null ? claims.get("tenant_id") : claims.get("tenantId");
        ExecutionContext who = ExecutionContext.of(
                tenant == null ? null : String.valueOf(tenant), String.valueOf(subject));
        if (IdentityRoleLookup.isTokenRevoked(claims.get("tv"), dataSource, tables, who.tenantId(), who.actorId())) {
            return "token_revoked";
        }
        return IdentityRoleLookup.isSessionRevoked(claims.get("sid"), dataSource, tables, who.tenantId())
                ? "session_revoked" : null;
    }
}
