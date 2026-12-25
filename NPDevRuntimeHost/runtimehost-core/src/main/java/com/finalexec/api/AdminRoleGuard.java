package com.finalexec.api;

import com.npdev.adapters.runtime.validation.RuntimeSettings;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.ports.AuthenticatedContextResolver;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Lets an ADMIN or SUPERUSER through and nobody else, decided the way the generated RuntimeContextService decides it:
 * an app without sign-in treats every caller as ADMIN, otherwise the claims the auth filter left on the request must
 * resolve to a context with the role. No claims is 401, no role is 403.
 */
@Component
public class AdminRoleGuard {

    /** The generated auth filter's attribute, by name: this module cannot depend on generated classes. */
    static final String CLAIMS_ATTRIBUTE = "npdev.auth.claims";

    private final ObjectProvider<RuntimeSettings> runtimeSettings;
    private final ObjectProvider<AuthenticatedContextResolver> authenticatedContextResolver;

    public AdminRoleGuard(
            ObjectProvider<RuntimeSettings> runtimeSettings,
            ObjectProvider<AuthenticatedContextResolver> authenticatedContextResolver
    ) {
        this.runtimeSettings = runtimeSettings;
        this.authenticatedContextResolver = authenticatedContextResolver;
    }

    public void require(HttpServletRequest request) {
        RuntimeSettings settings = runtimeSettings.getIfAvailable();
        if (settings != null && !settings.authEnabled()) {
            return;
        }
        if (!(request.getAttribute(CLAIMS_ATTRIBUTE) instanceof Map<?, ?> rawClaims) || rawClaims.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "unauthorized");
        }
        Map<String, Object> claims = new LinkedHashMap<>();
        rawClaims.forEach((key, value) -> claims.put(String.valueOf(key), value));
        AuthenticatedContextResolver resolver = authenticatedContextResolver.getIfAvailable();
        ExecutionContext context = resolver == null ? null : resolver.resolveFromPrincipal(claims, Map.of());
        if (context == null || !(context.hasRole("ADMIN") || context.hasRole("SUPERUSER"))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden");
        }
    }
}
