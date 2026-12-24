package com.finalexec.config;

import com.npdev.adapters.runtime.validation.RuntimeSettings;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * The second lock on the generated CRUD routes. The generated services treat a request that carries no claims as
 * an anonymous caller with the built-in role USER (the same fallback serves background work and apps without
 * sign-in), so a claim-less request that got past the authentication filters -- through an exempt path prefix that
 * a concept's route happens to start with, or a filter change -- would read as a signed-in user. With
 * authentication on, a generated controller therefore answers 401 unless a filter actually established a caller.
 */
@Configuration
public class GeneratedRouteCallerGuard implements HandlerInterceptor, WebMvcConfigurer {

    /** The request attribute every authentication filter sets ({@code RuntimeApiKeyAuthFilter.CLAIMS_ATTRIBUTE}). */
    static final String CLAIMS_ATTRIBUTE = "npdev.auth.claims";
    static final String GENERATED_CONTROLLERS = "com.npdev.generated.controllers.";

    private final RuntimeSettings runtimeSettings;

    public GeneratedRouteCallerGuard(RuntimeSettings runtimeSettings) {
        this.runtimeSettings = runtimeSettings;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!runtimeSettings.authEnabled()
                || !(handler instanceof HandlerMethod method)
                || !method.getBeanType().getName().startsWith(GENERATED_CONTROLLERS)
                || isPageRoute(method)) {
            return true;
        }
        if (request.getAttribute(CLAIMS_ATTRIBUTE) instanceof Map<?, ?> claims && !claims.isEmpty()) {
            return true;
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "unauthorized");
    }

    /**
     * The Business UI's own redirects and forward: a plain {@code @Controller} method that names a view. A browser's
     * page load carries no key or token (the page asks for one), and such a method hands out no data. Anything whose
     * return value is the response body is not one.
     */
    private static boolean isPageRoute(HandlerMethod method) {
        return method.getMethod().getReturnType() == String.class
                && !method.hasMethodAnnotation(ResponseBody.class)
                && !AnnotatedElementUtils.hasAnnotation(method.getBeanType(), ResponseBody.class);
    }
}
