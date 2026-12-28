package com.finalexec.config;

import com.npdev.kernel.ExecutionContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.io.support.SpringFactoriesLoader;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NoSignInTenantEnvironmentPostProcessorTest {

    @AfterEach
    void signInAgain() {
        ExecutionContext.useNoSignInTenant(null);
    }

    @Test
    void anAppWithoutSignInGivesTheKernelItsHomeTenant() {
        run(new MockEnvironment().withProperty("npdev.auth.enabled", "false"));
        assertEquals("dev", ExecutionContext.noSignInTenant());

        run(new MockEnvironment().withProperty("npdev.auth.enabled", "false")
                .withProperty(DefaultTenant.PROPERTY, "Mosaic"));
        assertEquals("mosaic", ExecutionContext.noSignInTenant());
    }

    @Test
    void anAppWithSignInClearsIt() {
        ExecutionContext.useNoSignInTenant("dev");

        run(new MockEnvironment().withProperty("npdev.auth.mode", "jwt"));

        assertNull(ExecutionContext.noSignInTenant());
    }

    // Every spelling Spring binds to a boolean: the app and this setting must never read the switch differently.
    @ParameterizedTest
    @ValueSource(strings = {"1", "yes", "on", "true", " ON ", ""})
    void everySpellingSpringReadsAsOnLeavesSignInOn(String value) {
        ExecutionContext.useNoSignInTenant("dev");

        run(new MockEnvironment().withProperty("npdev.auth.enabled", value));

        assertNull(ExecutionContext.noSignInTenant(), "npdev.auth.enabled='" + value + "'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "no", "off", "false", " OFF "})
    void everySpellingSpringReadsAsOffMeansNoSignIn(String value) {
        run(new MockEnvironment().withProperty("npdev.auth.enabled", value));

        assertEquals("dev", ExecutionContext.noSignInTenant(), "npdev.auth.enabled='" + value + "'");
    }

    @Test
    void springRunsItAtBoot() {
        assertTrue(SpringFactoriesLoader.loadFactoryNames(EnvironmentPostProcessor.class,
                        getClass().getClassLoader())
                .contains(NoSignInTenantEnvironmentPostProcessor.class.getName()));
    }

    private static void run(MockEnvironment environment) {
        new NoSignInTenantEnvironmentPostProcessor().postProcessEnvironment(environment, null);
    }
}
