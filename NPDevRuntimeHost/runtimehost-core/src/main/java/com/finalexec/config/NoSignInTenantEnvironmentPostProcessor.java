package com.finalexec.config;

import com.npdev.kernel.ExecutionContext;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Tells the kernel the one tenant of an app without sign-in ({@code npdev.auth.enabled=false}), so the record API,
 * flows and schedules use the same tenant as the screens, seeds and search. Runs before any bean: schedules are
 * registered while the context starts. With sign-in it clears the setting, and a caller that names no tenant stays
 * on the kernel's "default" sentinel. Registered in META-INF/spring.factories.
 */
public class NoSignInTenantEnvironmentPostProcessor implements EnvironmentPostProcessor {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        // Read the way the app binds it (1, yes and on are true; an empty value leaves sign-in on): every
        // signed-in caller moving into one tenant is the worst a disagreement here could do.
        boolean noSignIn = !environment.getProperty("npdev.auth.enabled", Boolean.class, true);
        ExecutionContext.useNoSignInTenant(noSignIn
                ? DefaultTenant.normalize(environment.getProperty(DefaultTenant.PROPERTY))
                : null);
    }
}
