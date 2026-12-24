package com.finalexec.auth;

import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.ports.AuthenticatedContextResolver;
import com.npdev.runtime.support.IdentityRoleLookup;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Makes the built-in identity pack (identity_users / identity_roles / identity_user_roles)
 * load-bearing for authorization, instead of trusting the roles encoded in the api-key / JWT
 * principal blindly.
 *
 * <p>Resolution is <b>supplement-with-fallback</b>: the wrapped delegate resolves the base
 * {@link ExecutionContext} (tenant + actor + claim-roles); then, IF an identity user exists for that
 * (tenant, actor), what is stored is authoritative and replaces the claim-roles -- including "nothing":
 * a user with no role, or a deactivated one, is left with the baseline USER role only
 * ({@link IdentityRoleLookup#rolesFor}). When the identity tables are absent
 * ({@code internal.tables=false}) or hold no matching user, the claim-roles stand — so apps that don't
 * use the identity pack are unaffected, and the very first ADMIN (who has no identity row yet) can
 * still bootstrap the identity data. A transient database fault refuses the request (503).</p>
 */
public final class IdentityAwareContextResolver implements AuthenticatedContextResolver {

    private final AuthenticatedContextResolver delegate;
    private final ObjectProvider<DataSource> dataSourceProvider;
    // REG-208 (B28 lift): resolved fresh from modelHolder.get() on every request -- empty when this
    // app doesn't compose the identity pack at all (internal.tables=false is a normal, supported
    // configuration, matching this class's own "apps that don't use the identity pack are
    // unaffected" contract above). No rebuild listener needed: a plain lookup, not a snapshot.
    private final ModelHolder modelHolder;

    /** Convenience overload for existing test call sites with a plain {@link CompiledModel} and no
     * live {@link ModelHolder} -- wraps it in a non-reloading holder. */
    public IdentityAwareContextResolver(
            AuthenticatedContextResolver delegate,
            ObjectProvider<DataSource> dataSourceProvider,
            CompiledModel compiledModel
    ) {
        this(delegate, dataSourceProvider, new ModelHolder(compiledModel));
    }

    public IdentityAwareContextResolver(
            AuthenticatedContextResolver delegate,
            ObjectProvider<DataSource> dataSourceProvider,
            ModelHolder modelHolder
    ) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.dataSourceProvider = Objects.requireNonNull(dataSourceProvider, "dataSourceProvider");
        this.modelHolder = Objects.requireNonNull(modelHolder, "modelHolder");
    }

    @Override
    public ExecutionContext resolveFromPrincipal(Map<String, Object> claims, Map<String, String> headers) {
        ExecutionContext base = delegate.resolveFromPrincipal(claims, headers);
        // Resolved ONCE for this request (not once per helper call) -- both this method and
        // rejectIfTokenRevoked must reason about the SAME model snapshot even if a reload swaps it
        // mid-request.
        Optional<IdentityPackTableNames> identityTables = IdentityPackTableNames.tryResolve(modelHolder.get());
        rejectIfTokenRevoked(claims, base, identityTables);
        if (identityTables.isEmpty()) {
            return base;
        }
        Set<String> identityRoles = IdentityRoleLookup.rolesFor(
                dataSourceProvider.getIfAvailable(), identityTables.get(), base.tenantId(), base.actorId());
        return identityRoles.isEmpty() ? base : base.withRoles(identityRoles);
    }

    /**
     * LNCH-4 / REG-23: a JWT with a {@code tv} (token version) claim is valid only while that claim
     * matches {@code identity_users.token_version} for the same (tenant, actor). A token minted before
     * that feature carries no {@code tv} claim; it is not rejected by default (backward compat) UNLESS
     * the operator sets {@code npdev.auth.jwt.reject-tokens-without-tv-after}. The whole decision lives
     * in {@link IdentityRoleLookup#isTokenRevoked} so this path and the kernel
     * {@code GeneratedCrudRuntimeSupport} path can never diverge.
     */
    private void rejectIfTokenRevoked(
            Map<String, Object> claims, ExecutionContext context, Optional<IdentityPackTableNames> identityTables) {
        if (identityTables.isEmpty()) {
            return;
        }
        Object rawTokenVersion = claims == null ? null : claims.get("tv");
        if (IdentityRoleLookup.isTokenRevoked(rawTokenVersion, dataSourceProvider.getIfAvailable(),
                identityTables.get(), context.tenantId(), context.actorId())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "token_revoked");
        }
        // SESS-1: a token for one device whose session row was revoked (the other devices keep working).
        if (IdentityRoleLookup.isSessionRevoked(claims == null ? null : claims.get("sid"),
                dataSourceProvider.getIfAvailable(), identityTables.get(), context.tenantId())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "session_revoked");
        }
    }
}
