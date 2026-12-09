package com.finalexec.config;

import com.finalexec.controlpanel.SuperUserCredentialAuthFilter;
import com.npdev.generated.runtime.config.RuntimeApiKeyAuthFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * O7 / REG-375: {@code app-files.json}, {@code app-tree.json} and {@code app-tree-v2.json} are static
 * files the app-tree pages fetch, and they hold the content of EVERY file of the app's definition
 * (config, model, seeds, capability sources, web pages). The api-key / JWT filters guard {@code /api/*}
 * only, so until now anyone who could reach the port could read them without logging in.
 *
 * <p>They are now served only on the live {@code X-Super-User-Key} path -- the same rule, and the same
 * marker, as {@link ActuatorAdminGuardFilter} (REG-22): ADMIN is deliberately NOT enough, because in an
 * {@code auth.mode=none} app the generated {@code RuntimeContextService} grants ADMIN to every anonymous
 * caller, so it would be no gate at all in a dev app (docs/maintainers/SUBSYSTEM_CONTRACTS.md, "The agent
 * proxy"). The pages that fetch these files (app-tree.html, app-tree-v2.html, agent-prompter.html) send the
 * key the Control Panel already stores.
 *
 * <p>Registered on {@code /*}, not on three url-patterns, and the file name is compared case-insensitively
 * after the path is decoded and normalised: the container's pattern match is case-sensitive, but the
 * static-resource handler of an app started from its exploded resources (bootRun) reads a case-insensitive
 * file system, so {@code /App-Tree.JSON}, {@code /app-tree.json;x=1}, {@code /a/../app-tree.json} or
 * {@code /app-tree.json.} would otherwise reach the same bytes past an exact-match guard.</p>
 */
public class AppSourceGuardFilter extends OncePerRequestFilter {

    /** Lower-case file names, matched on the LAST segment of the normalised path, wherever it is mounted. */
    static final Set<String> PROTECTED_FILE_NAMES = Set.of("app-files.json", "app-tree.json", "app-tree-v2.json");

    private static final String REQUIRED_ROLE = "SUPERUSER";

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !isProtectedPath(request.getRequestURI(), request.getContextPath());
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        // REG-22 rule: the LIVE super-key path (the marker SuperUserCredentialAuthFilter sets only after the
        // header resolved to an ACTIVE SUPERUSER credential), not merely a SUPERUSER role in some claims.
        boolean viaSuperKey = Boolean.TRUE.equals(request.getAttribute(
                SuperUserCredentialAuthFilter.SUPER_USER_AUTHENTICATED_ATTRIBUTE));
        Object claims = request.getAttribute(RuntimeApiKeyAuthFilter.CLAIMS_ATTRIBUTE);
        if (!viaSuperKey || !(claims instanceof Map<?, ?> claimsMap) || !hasSuperuserRole(claimsMap.get("roles"))) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json");
            response.getWriter().write("{\"error\":\"app_source_requires_super_user_key\"}");
            return;
        }
        filterChain.doFilter(request, response);
    }

    /**
     * True when the request path, once decoded and normalised the way the file system will resolve it,
     * names one of the protected files. A path that cannot be decoded is treated as protected (fail
     * closed); the container rejects such a request before it gets here anyway.
     */
    static boolean isProtectedPath(String requestUri, String contextPath) {
        if (requestUri == null) {
            return false;
        }
        String path = requestUri;
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        try {
            path = URLDecoder.decode(path.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformedPercentEscape) {
            return true;
        }
        Deque<String> segments = new ArrayDeque<>();
        for (String raw : path.replace('\\', '/').split("/")) {
            int parameters = raw.indexOf(';');
            String segment = parameters >= 0 ? raw.substring(0, parameters) : raw;
            if (segment.isEmpty() || segment.equals(".")) {
                continue;
            }
            if (segment.equals("..")) {
                segments.pollLast();
                continue;
            }
            segments.addLast(segment);
        }
        String last = segments.peekLast();
        if (last == null) {
            return false;
        }
        // Windows drops trailing dots and spaces when it opens a file, so "app-tree.json." is the same file there.
        int end = last.length();
        while (end > 0 && (last.charAt(end - 1) == '.' || last.charAt(end - 1) == ' ')) {
            end--;
        }
        return PROTECTED_FILE_NAMES.contains(last.substring(0, end).toLowerCase(Locale.ROOT));
    }

    private static boolean hasSuperuserRole(Object roles) {
        return roles instanceof Collection<?> collection && collection.contains(REQUIRED_ROLE);
    }
}
