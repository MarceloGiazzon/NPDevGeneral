package com.finalexec.controlpanel;

import com.finalexec.auth.SessionCookies;
import com.finalexec.auth.TokenRevocation;
import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.generated.runtime.config.RuntimeApiKeyAuthFilter;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.ports.RequestPaths;
import com.npdev.adapters.runtime.validation.RuntimeSettings;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Gives "deactivate" real teeth: a request authenticated as a deactivated identity user is answered 401
 * {@code account_disabled}, whatever token it carries. Ending sessions and bumping {@code token_version}
 * (what the Users screen does) is not enough on its own: the version lookup only reads ACTIVE users, so a
 * token with version 0 and no session id (an agent or connector token) would keep working, as a plain USER.
 * An API key is not a session: ending a person's sessions leaves it alone, deactivating the person does not.
 *
 * <p>Runs after the authentication filters, which set the claims; a request without claims passes. A user
 * with no identity row is not "deactivated". A transient database fault refuses the request (503): an unknown
 * answer is never taken as "active" (SEC-15, fail closed). A schema mismatch (no such table or column) passes,
 * as it does for the token-version check, so a missing column cannot lock every user out.</p>
 *
 * <p>A page opened by a browser that still holds such a session is served as to a stranger, and the cookie is
 * cleared: refusing it would keep the next person of a shared computer from reaching the sign-in page.</p>
 *
 * <p>The same gate refuses a signed token that was ended after it was issued (password change or reset, "sign out
 * everywhere", one device signed out): 401 {@code token_revoked} or {@code session_revoked}. Handlers that read the
 * claims themselves would otherwise keep serving it until it expires. A page request is served as to a stranger;
 * the cookie is left alone, because a request still carrying the old token may answer after the new one was set.</p>
 */
public final class DeactivatedUserAccessFilter extends OncePerRequestFilter {

    private static final Logger LOG = Logger.getLogger(DeactivatedUserAccessFilter.class.getName());

    /**
     * Registered in every auth mode (an API key names an actor too) and switched off when authentication is off.
     * Nested so that the registration and the filter are compiled, or left out, together (the template build drops
     * every source that names the generated runtime when it is absent).
     */
    @Configuration
    public static class Registration {

        @Bean
        public FilterRegistrationBean<DeactivatedUserAccessFilter> deactivatedUserAccessFilterRegistration(
                ObjectProvider<DataSource> dataSourceProvider,
                ModelHolder modelHolder,
                RuntimeSettings runtimeSettings
        ) {
            FilterRegistrationBean<DeactivatedUserAccessFilter> bean = new FilterRegistrationBean<>();
            bean.setFilter(new DeactivatedUserAccessFilter(dataSourceProvider, modelHolder));
            bean.addUrlPatterns("/*");
            // After the authentication filters (-110, -100) and the disabled-tenant check (-90).
            bean.setOrder(-89);
            bean.setEnabled(runtimeSettings.authEnabled());
            return bean;
        }
    }

    private final ObjectProvider<DataSource> dataSourceProvider;
    private final ModelHolder modelHolder;

    public DeactivatedUserAccessFilter(ObjectProvider<DataSource> dataSourceProvider, ModelHolder modelHolder) {
        this.dataSourceProvider = dataSourceProvider;
        this.modelHolder = modelHolder;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // The platform operator's live super key is not a user of this workspace: a tenant administrator must
        // not be able to lock it out by deactivating an account that happens to carry the same name.
        boolean superKey = Boolean.TRUE.equals(
                request.getAttribute(SuperUserCredentialAuthFilter.SUPER_USER_AUTHENTICATED_ATTRIBUTE));
        if (!superKey
                && request.getAttribute(RuntimeApiKeyAuthFilter.CLAIMS_ATTRIBUTE) instanceof Map<?, ?> claims) {
            Boolean deactivated = isDeactivated(claims);
            if (deactivated == null) {
                refuse(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "account_check_unavailable");
                return;
            }
            if (deactivated && isBrowserPage(request)) {
                request.removeAttribute(RuntimeApiKeyAuthFilter.CLAIMS_ATTRIBUTE);
                response.addHeader(HttpHeaders.SET_COOKIE, SessionCookies.expired(request.isSecure()).toString());
            } else if (deactivated) {
                refuse(response, HttpServletResponse.SC_UNAUTHORIZED, "account_disabled");
                return;
            } else {
                String ended;
                try {
                    ended = TokenRevocation.refusal(claims, dataSourceProvider.getIfAvailable(),
                            IdentityPackTableNames.tryResolve(modelHolder.get()).orElse(null));
                } catch (RuntimeException unknown) {
                    LOG.log(Level.WARNING, "Could not check whether the session was ended: " + unknown.getMessage());
                    refuse(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "account_check_unavailable");
                    return;
                }
                if (ended != null && (isBrowserPage(request) || isProviderRedirect(request))) {
                    request.removeAttribute(RuntimeApiKeyAuthFilter.CLAIMS_ATTRIBUTE);
                } else if (ended != null) {
                    refuse(response, HttpServletResponse.SC_UNAUTHORIZED, ended);
                    return;
                }
            }
        }
        chain.doFilter(request, response);
    }

    /** A GET outside the API whose only credential is the session cookie. */
    private static boolean isBrowserPage(HttpServletRequest request) {
        return "GET".equals(request.getMethod())
                && !RequestPaths.routed(request.getRequestURI(), request.getContextPath()).startsWith("/api/")
                && request.getHeader(HttpHeaders.AUTHORIZATION) == null
                && request.getCookies() != null;
    }

    /** The browser's round trip to a sign-in provider: someone with a dead cookie must be able to sign in again. */
    private static boolean isProviderRedirect(HttpServletRequest request) {
        String path = RequestPaths.routed(request.getRequestURI(), request.getContextPath())
                .replaceFirst("^/api/v1/", "/api/");
        return "GET".equals(request.getMethod())
                && path.startsWith("/api/auth/oauth/")
                && (path.endsWith("/authorize") || path.endsWith("/callback"))
                && request.getHeader(HttpHeaders.AUTHORIZATION) == null;
    }

    private static void refuse(HttpServletResponse response, int status, String code) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"" + code + "\"}");
    }

    /** {@code null} = the database could not answer. */
    private Boolean isDeactivated(Map<?, ?> claims) {
        String actor = claim(claims, "actor_id", "sub");
        DataSource dataSource = dataSourceProvider.getIfAvailable();
        if (actor == null || dataSource == null) {
            return false;
        }
        Optional<IdentityPackTableNames> tables = IdentityPackTableNames.tryResolve(modelHolder.get());
        if (tables.isEmpty()) {
            return false;
        }
        // The same tenant normalization every ExecutionContext applies.
        String tenant = ExecutionContext.of(claim(claims, "tenant_id", "tenantId"), actor).tenantId();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(
                     "SELECT active FROM " + tables.get().usersTable() + " WHERE username = ? AND tenant_id = ?")) {
            ps.setString(1, actor);
            ps.setString(2, tenant);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && !rs.getBoolean(1);
            }
        } catch (SQLException unavailable) {
            LOG.log(Level.WARNING, "Could not check whether the account is active: " + unavailable.getMessage());
            String state = unavailable.getSQLState();
            return state != null && state.startsWith("42") ? Boolean.FALSE : null;
        }
    }

    private static String claim(Map<?, ?> claims, String first, String second) {
        Object value = claims.get(first) != null ? claims.get(first) : claims.get(second);
        String text = value == null ? "" : String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }
}
