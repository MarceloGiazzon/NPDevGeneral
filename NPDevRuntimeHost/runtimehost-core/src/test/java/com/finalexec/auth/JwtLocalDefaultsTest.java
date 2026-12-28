package com.finalexec.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;

/**
 * A jwt app boots with no setting but {@code auth.mode=jwt}: issuer, audience and the two key paths have local
 * defaults that everything else outranks. The defaults alone are asked through {@code addLocalDefaults}, which makes
 * no file (the default paths are relative to the process's folder).
 */
class JwtLocalDefaultsTest {

    private static final String ISSUER = "npdev.auth.jwt.issuer";
    private static final String AUDIENCE = "npdev.auth.jwt.audience";
    private static final String PUBLIC_KEY = "npdev.auth.jwt.public-key-path";
    private static final String PRIVATE_KEY = "npdev.auth.jwt.private-key-path";

    @Test
    void anAppThatSetsNothingGetsTheLocalValues() {
        MockEnvironment environment = new MockEnvironment();

        JwtKeyPairEnvironmentPostProcessor.addLocalDefaults(environment);

        assertEquals("npdev-app", environment.getProperty(ISSUER));
        assertEquals("npdev-runtime", environment.getProperty(AUDIENCE));
        assertEquals("secrets/jwt/jwt-public.pem", environment.getProperty(PUBLIC_KEY));
        assertEquals("secrets/jwt/jwt-private-pkcs8.pem", environment.getProperty(PRIVATE_KEY));
    }

    @Test
    void theProdProfileGetsNoDefault() {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty("npdev.auth.mode", "jwt");
        environment.setActiveProfiles("prod");

        new JwtKeyPairEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

        assertNull(environment.getProperty(ISSUER));
        assertNull(environment.getProperty(PUBLIC_KEY));
    }

    @Test
    void aDeploymentThatNamesOnlyAPublicKeyStaysVerifyOnly() {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty(PUBLIC_KEY, "their-public.pem");

        JwtKeyPairEnvironmentPostProcessor.addLocalDefaults(environment);

        assertNull(environment.getProperty(PRIVATE_KEY), "a default private key would stop a verify-only boot");
        assertNull(environment.getProperty(ISSUER), "who signs somebody else's tokens is not guessed");
        assertNull(environment.getProperty(AUDIENCE));
    }

    @Test
    void aPrivatePathSetBlankOnPurposeStaysBlank() {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty(PRIVATE_KEY, "");

        JwtKeyPairEnvironmentPostProcessor.addLocalDefaults(environment);

        assertEquals("", environment.getProperty(PRIVATE_KEY));
        assertNull(environment.getProperty(ISSUER));
    }

    @Test
    void environmentVariablesWin(@TempDir Path dir) {
        ConfigurableEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        Map.of("NPDEV_AUTH_MODE", "jwt",
                                "NPDEV_AUTH_JWT_ISSUER", "my-issuer",
                                "NPDEV_AUTH_JWT_PUBLICKEYPATH", dir.resolve("public.pem").toString(),
                                "NPDEV_AUTH_JWT_PRIVATEKEYPATH", dir.resolve("private.pem").toString())));
        ConfigurationPropertySources.attach(environment);

        new JwtKeyPairEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

        assertEquals("my-issuer", environment.getProperty(ISSUER));
        assertEquals("npdev-runtime", environment.getProperty(AUDIENCE), "what nobody set still gets its default");
        assertEquals(dir.resolve("private.pem").toString(), environment.getProperty(PRIVATE_KEY));
        assertTrue(Files.exists(dir.resolve("private.pem")), "the pair is made where the operator said");
    }

    /** A real start, so the defaults are ranked against configuration files the way an app ranks them. */
    @Test
    void aProfileYamlWins(@TempDir Path dir) throws Exception {
        String keys = dir.toString().replace('\\', '/');
        Files.writeString(dir.resolve("application.yml"), "npdev:\n  auth:\n    mode: jwt\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("application-mine.yml"), "npdev:\n  auth:\n    jwt:\n      issuer: from-yaml\n"
                + "      public-key-path: " + keys + "/yaml-public.pem\n"
                + "      private-key-path: " + keys + "/yaml-private.pem\n", StandardCharsets.UTF_8);
        SpringApplication application = new SpringApplication(Empty.class);
        application.setWebApplicationType(WebApplicationType.NONE);

        try (ConfigurableApplicationContext context = application.run(
                "--spring.config.location=file:" + keys + "/", "--spring.profiles.active=mine")) {
            ConfigurableEnvironment environment = context.getEnvironment();
            assertEquals("from-yaml", environment.getProperty(ISSUER));
            assertEquals("npdev-runtime", environment.getProperty(AUDIENCE));
            assertEquals(keys + "/yaml-private.pem", environment.getProperty(PRIVATE_KEY));
            assertTrue(Files.exists(dir.resolve("yaml-private.pem")));
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Empty {
    }
}
