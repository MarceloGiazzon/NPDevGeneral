package com.finalexec.oauth;

import com.finalexec.agent.AgentToolCatalog;
import com.finalexec.config.ModelHolder;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.ports.AuthenticatedContextResolver;
import jakarta.servlet.http.HttpServletRequest;

import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * SURF-8: who is signed in, for the consent API. {@code JwtBearerAuthFilter} has already validated the
 * token and stored its claims under {@value #CLAIMS_ATTRIBUTE}; the claims are turned into an
 * {@link ExecutionContext} by the same {@link AuthenticatedContextResolver} the other core controllers
 * use ({@code CurrentUserController}), so roles and token-version revocation behave identically.
 */
public final class AuthenticatedCallerResolver implements OAuthConsentApiController.CallerResolver {

    /** Same value as {@code RuntimeApiKeyAuthFilter.CLAIMS_ATTRIBUTE} (core cannot see that class). */
    static final String CLAIMS_ATTRIBUTE = "npdev.auth.claims";

    private final Supplier<AuthenticatedContextResolver> contextResolver;
    private final ModelHolder modelHolder;

    public AuthenticatedCallerResolver(Supplier<AuthenticatedContextResolver> contextResolver, ModelHolder modelHolder) {
        this.contextResolver = contextResolver;
        this.modelHolder = modelHolder;
    }

    @Override
    public Optional<OAuthConsentApiController.Caller> current(HttpServletRequest request) {
        Object rawClaims = request.getAttribute(CLAIMS_ATTRIBUTE);
        AuthenticatedContextResolver resolver = contextResolver.get();
        if (resolver == null || !(rawClaims instanceof Map<?, ?> rawMap) || rawMap.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> claims = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            if (entry.getKey() != null) {
                claims.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        Map<String, String> headers = new LinkedHashMap<>();
        Enumeration<String> names = request.getHeaderNames();
        while (names != null && names.hasMoreElements()) {
            String name = names.nextElement();
            if (name != null && name.toLowerCase(Locale.ROOT).startsWith("x-tag-")) {
                headers.put(name, request.getHeader(name));
            }
        }
        ExecutionContext context = resolver.resolveFromPrincipal(claims, headers);
        if (context == null || !context.hasActor()) {
            return Optional.empty();
        }
        return Optional.of(new SignedInUser(context, modelHolder));
    }

    private record SignedInUser(ExecutionContext context, ModelHolder modelHolder)
            implements OAuthConsentApiController.Caller {

        @Override
        public String tenantId() {
            return context.tenantId();
        }

        @Override
        public String username() {
            return context.actorId();
        }

        @Override
        public List<String> toolTitles() {
            return AgentToolCatalog.toolsFor(modelHolder.get(), context.roles()).stream()
                    .map(tool -> tool.title() == null || tool.title().isBlank() ? tool.name() : tool.title())
                    .toList();
        }
    }
}
