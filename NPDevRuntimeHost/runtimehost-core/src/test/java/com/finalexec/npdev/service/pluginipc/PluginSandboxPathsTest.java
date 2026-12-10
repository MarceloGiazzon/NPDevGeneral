package com.finalexec.npdev.service.pluginipc;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Rung 4 / S1 -- the allowlist a sandboxed plugin child gets: exactly what its JVM needs, never a parent directory. */
class PluginSandboxPathsTest {

    @Test
    void everyClasspathEntryIsAllowedButNeverItsParentSoSiblingsLikeSecretsStayOut(@TempDir Path app) throws IOException {
        Path classes = Files.createDirectories(app.resolve("build").resolve("classes"));
        Path jar = Files.createFile(app.resolve("kernel.jar"));
        Files.createDirectories(app.resolve("secrets"));

        PluginSandboxPaths paths = PluginSandboxPaths.forChildJvm(
                null, classes + File.pathSeparator + jar, null);

        List<Path> allowed = paths.readOnly();
        assertTrue(allowed.contains(classes.toAbsolutePath().normalize()));
        assertTrue(allowed.contains(jar.toAbsolutePath().normalize()));
        assertFalse(allowed.contains(app.toAbsolutePath().normalize()), "the app root would expose secrets/ and data/");
        assertFalse(allowed.contains(app.resolve("secrets").toAbsolutePath().normalize()));
    }

    @Test
    void theArgfileTheLauncherReadsBeforeAnyFlagIsAllowedToo(@TempDir Path tmp) throws IOException {
        Path argFile = Files.createFile(tmp.resolve("npdev-plugin-ipc-classpath-1.args"));

        PluginSandboxPaths paths = PluginSandboxPaths.forChildJvm(null, "", argFile);

        assertEquals(List.of(argFile.toAbsolutePath().normalize()), paths.readOnly());
    }

    @Test
    void blankAndDuplicateEntriesCollapseAndParentsComeBeforeChildren(@TempDir Path dir) throws IOException {
        Path parent = Files.createDirectories(dir.resolve("lib"));
        Path child = Files.createDirectories(parent.resolve("extra"));

        PluginSandboxPaths paths = PluginSandboxPaths.forChildJvm(
                null, child + File.pathSeparator + File.pathSeparator + parent + File.pathSeparator + child, null);

        assertEquals(List.of(parent.toAbsolutePath().normalize(), child.toAbsolutePath().normalize()), paths.readOnly(),
                "a child bound before its parent would be hidden by the parent's own bind");
    }

    @Test
    void theJdkIsAllowedTogetherWithWhereItsOwnSymlinksPoint(@TempDir Path root) throws IOException {
        // Debian/Ubuntu OpenJDK: <java.home>/conf -> /etc/java-N-openjdk. Without the target the JVM cannot read
        // java.security and dies before main().
        Path jdk = Files.createDirectories(root.resolve("jdk"));
        Path etc = Files.createDirectories(root.resolve("etc-java"));
        try {
            Files.createSymbolicLink(jdk.resolve("conf"), etc);
        } catch (UnsupportedOperationException | IOException noSymlinks) {
            assumeTrue(false, "this host cannot create symlinks: " + noSymlinks);
        }

        PluginSandboxPaths paths = PluginSandboxPaths.forChildJvm(jdk, "", null);

        assertTrue(paths.readOnly().contains(jdk.toRealPath()));
        assertTrue(paths.readOnly().contains(etc.toRealPath()), "the target of the JDK's own link must be readable: " + paths);
    }

    @Test
    void aMissingJdkDirectoryDoesNotThrow() {
        PluginSandboxPaths paths = PluginSandboxPaths.forChildJvm(Path.of("/definitely/not/here"), "", null);

        assertEquals(1, paths.readOnly().size());
    }
}
