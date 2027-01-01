package com.finalexec.config;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.DefaultBootstrapContext;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * REG-409: an app on the {@code dev} profile can be on the internet ({@code npdev host share}), so no profile may
 * show health details to a caller who has not identified himself.
 */
class HealthDetailsProfileTest {

    @ParameterizedTest
    @ValueSource(strings = {"dev", "prod", "trial", "default"})
    void anAnonymousCallerGetsOnlyTheStatus(String profile) {
        MockEnvironment environment = new MockEnvironment();
        ConfigDataEnvironmentPostProcessor.applyTo(
                environment, new DefaultResourceLoader(), new DefaultBootstrapContext(), profile);

        assertEquals("when-authorized", environment.getProperty("management.endpoint.health.show-details"));
        assertEquals(null, environment.getProperty("management.endpoint.health.show-components"),
                "show-components follows show-details; set apart it could reopen /actuator/health/<component>");
    }
}
