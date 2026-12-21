package com.finalexec.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.DefaultBootstrapContext;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * V-8 (SURF-8, owner decision 2026-12-21): a model that sets {@code auth.mode=jwt} must run in JWT mode on
 * every profile. The generator writes that choice to {@code application-npdev-auth.properties}, which the base
 * {@code application.yml} imports; Spring Boot puts an imported file BELOW the file that imports it and below
 * every profile-specific file, so a profile that pinned {@code npdev.auth.mode=apikey} silently beat the model
 * (the live proof had to set {@code NPDEV_AUTH_MODE=jwt}). The profiles must therefore pin nothing: a missing
 * mode already means apikey in every consumer ({@code matchIfMissing = true}).
 *
 * <p>Hermetic: the shipped profile files are copied into a parentless class loader next to a stand-in for the
 * generated auth file, so neither the app's own generated file nor the environment can change the answer.</p>
 */
class AuthModeProfilePrecedenceTest {

    private static final List<String> SHIPPED = List.of(
            "application.properties", "application.yml",
            "application-dev.properties", "application-dev.yml",
            "application-prod.properties", "application-trial.properties", "application-default.properties");

    @ParameterizedTest
    @ValueSource(strings = {"dev", "prod"})
    void aModelThatChoosesJwtIsNotOverriddenByTheProfile(String profile, @TempDir Path dir) throws IOException {
        assertEquals("jwt", resolveMode(dir, profile, "npdev.auth.enabled=true\nnpdev.auth.mode=jwt\n"),
                "profile '" + profile + "' pins npdev.auth.mode and overrides the model's auth.mode=jwt");
    }

    @ParameterizedTest
    @ValueSource(strings = {"dev", "prod"})
    void aModelThatChoosesApikeyStaysApikey(String profile, @TempDir Path dir) throws IOException {
        assertEquals("apikey", resolveMode(dir, profile, "npdev.auth.enabled=true\nnpdev.auth.mode=apikey\n"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"dev", "prod"})
    void withoutAGeneratedFileTheProfilesPinNothingSoTheCodeDefaultApikeyApplies(String profile, @TempDir Path dir)
            throws IOException {
        assertNull(resolveMode(dir, profile, null),
                "profile '" + profile + "' pins npdev.auth.mode; consumers already treat a missing mode as apikey");
    }

    @Test
    void theStandInLoaderReallyReadsTheShippedFiles(@TempDir Path dir) throws IOException {
        copyShippedProfiles(dir);
        long copied = SHIPPED.stream().filter(name -> Files.exists(dir.resolve(name))).count();
        assertEquals(true, copied >= 3, "the template's profile files were not found on the test classpath");
    }

    private static String resolveMode(Path dir, String profile, String generatedAuthFile) throws IOException {
        copyShippedProfiles(dir);
        if (generatedAuthFile != null) {
            Files.writeString(dir.resolve("application-npdev-auth.properties"), generatedAuthFile, StandardCharsets.UTF_8);
        }
        MockEnvironment environment = new MockEnvironment();
        try (HermeticLoader isolated = new HermeticLoader(dir, AuthModeProfilePrecedenceTest.class.getClassLoader())) {
            ConfigDataEnvironmentPostProcessor.applyTo(
                    environment, new DefaultResourceLoader(isolated), new DefaultBootstrapContext(), profile);
            return environment.getProperty("npdev.auth.mode");
        }
    }

    /**
     * Everything (Spring Boot's own spring.factories included) comes from the app's class loader EXCEPT the
     * {@code application*} config files, which come only from the temp directory -- so the app's own generated
     * {@code application-npdev-auth.properties} can never leak into the answer.
     */
    private static final class HermeticLoader extends ClassLoader implements java.io.Closeable {
        private final URLClassLoader files;

        HermeticLoader(Path dir, ClassLoader parent) throws IOException {
            super(parent);
            this.files = new URLClassLoader(new URL[]{dir.toUri().toURL()}, null);
        }

        @Override
        public URL getResource(String name) {
            return name.startsWith("application") ? files.getResource(name) : super.getResource(name);
        }

        @Override
        public java.util.Enumeration<URL> getResources(String name) throws IOException {
            return name.startsWith("application") ? files.getResources(name) : super.getResources(name);
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            return name.startsWith("application") ? files.getResourceAsStream(name) : super.getResourceAsStream(name);
        }

        @Override
        public void close() throws IOException {
            files.close();
        }
    }

    private static void copyShippedProfiles(Path dir) throws IOException {
        ClassLoader loader = AuthModeProfilePrecedenceTest.class.getClassLoader();
        for (String name : SHIPPED) {
            try (InputStream in = loader.getResourceAsStream(name)) {
                if (in != null) {
                    Files.copy(in, dir.resolve(name), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }
}
