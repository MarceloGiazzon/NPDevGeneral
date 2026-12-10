package com.finalexec.npdev.service.pluginipc;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D14 F3 (sandbox review 2026-12-10): the plugin child process used to inherit the host's whole
 * environment ({@code new ProcessBuilder(command)} without clearing it), so a database password, JWT key or
 * API key the host received through the environment was readable by the child. The child now gets only the
 * allowlist in {@link PluginIpcChildProcess#CHILD_ENVIRONMENT_ALLOWLIST}.
 */
class PluginIpcChildEnvironmentTest {

    private static final String SECRET_NAME = "NPDEV_TEST_SECRET_TOKEN";
    private static final String SECRET_VALUE = "s3cr3t-value-must-not-leak";

    @TempDir
    Path tempDir;

    @Test
    void secretLookingVariablesAreDroppedAndEssentialsKept() {
        Map<String, String> host = new LinkedHashMap<>();
        host.put("DB_PASSWORD", "pw");
        host.put("NPDEV_JWT_SECRET", "jwt");
        host.put("OPENAI_API_KEY", "key");
        host.put(SECRET_NAME, SECRET_VALUE);
        host.put("JAVA_TOOL_OPTIONS", "-Dfoo=bar");
        host.put("Path", "/usr/bin");          // case-insensitive (Windows spells it Path)
        host.put("SystemRoot", "C:\\Windows");  // the JVM / Winsock need it on Windows
        host.put("TEMP", "/tmp");

        Map<String, String> child = PluginIpcChildProcess.childEnvironment(host);

        assertEquals(Map.of("Path", "/usr/bin", "SystemRoot", "C:\\Windows", "TEMP", "/tmp"), child);
    }

    @Test
    void realChildJvmDoesNotSeeTheHostSecretButStillStarts() throws Exception {
        Path source = tempDir.resolve("EnvDump.java");
        Files.writeString(source, """
                public class EnvDump {
                    public static void main(String[] args) {
                        System.getenv().forEach((k, v) -> System.out.println(k + "=" + v));
                        System.out.println("CHILD_STARTED");
                    }
                }
                """, StandardCharsets.UTF_8);
        String javaBin = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        List<String> command = List.of(javaBin, source.toString());

        // Control: a plain ProcessBuilder (the old behaviour) hands the secret to the child.
        ProcessBuilder legacy = new ProcessBuilder(command);
        legacy.environment().put(SECRET_NAME, SECRET_VALUE);
        String legacyOutput = run(legacy);
        assertTrue(legacyOutput.contains(SECRET_NAME + "=" + SECRET_VALUE),
                "control: an uncleared builder must leak the secret, else this test proves nothing: " + legacyOutput);

        // The real builder, fed the same host environment plus the secret.
        Map<String, String> host = new LinkedHashMap<>(System.getenv());
        host.put(SECRET_NAME, SECRET_VALUE);
        String output = run(PluginIpcChildProcess.newChildProcessBuilder(command, host));

        assertTrue(output.contains("CHILD_STARTED"), "a child JVM must still start with the cleared environment: " + output);
        assertFalse(output.contains(SECRET_VALUE), "the secret must not reach the child: " + output);
        assertFalse(output.contains(SECRET_NAME), "the secret variable must not exist in the child: " + output);
    }

    private static String run(ProcessBuilder builder) throws Exception {
        builder.redirectErrorStream(true);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "child did not finish");
        return output;
    }
}
