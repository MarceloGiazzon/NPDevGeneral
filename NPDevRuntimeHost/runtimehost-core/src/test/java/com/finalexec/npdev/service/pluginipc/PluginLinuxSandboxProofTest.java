package com.finalexec.npdev.service.pluginipc;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Rung 4 / S1 -- the proof, on a real Linux host, that the plugin child's OS sandbox is REAL. Until this existed the
 * claim was never checked by any automated test (SEC-10: "no unit test covers wrapCommand's sandbox branch"), and the
 * mechanism it described never launched (a systemd scope rejects PrivateNetwork=).
 *
 * <p>Method: a probe program that tries to leave the sandbox and reports what happened, run twice -- once with NO wrapper
 * (the positive control: it must succeed at everything, otherwise a refusal below proves nothing) and once wrapped by the
 * real limiter. Against a listener that really exists on the host's loopback, a secret file that really exists on the
 * host, and the host's own process id.</p>
 *
 * <p>Where bubblewrap cannot isolate (not installed, user namespaces disabled) the test is SKIPPED locally -- and FAILS
 * when {@code NPDEV_REQUIRE_OS_SANDBOX=1}, which CI sets: a runner that cannot give the proof is a failed setup, not a
 * green tick.</p>
 */
@EnabledOnOs(OS.LINUX)
class PluginLinuxSandboxProofTest {

    static final String REQUIRE_ENV = "NPDEV_REQUIRE_OS_SANDBOX";

    /** The single place that decides "skip" versus "fail" for every test that needs a real sandbox. */
    static PluginProcessResourceLimiter requireOsSandbox(PluginProcessResourceLimits limits) {
        PluginProcessResourceLimiter limiter = PluginProcessResourceLimiter.forCurrentOs();
        if (limiter.networkFilesystemSandboxActive(limits)) {
            return limiter;
        }
        String message = "the OS sandbox is not active on this host (limiter: " + limiter.getClass().getSimpleName()
                + "). Needs bubblewrap installed and unprivileged user namespaces allowed -- see the WARNING the limiter "
                + "logged at construction.";
        if ("1".equals(System.getenv(REQUIRE_ENV))) {
            fail(REQUIRE_ENV + "=1 but " + message);
        }
        assumeTrue(false, message);
        return limiter;
    }

    @Test
    void aSandboxedChildCannotReachTheHostNetworkItsFilesOrItsProcessesWhileTheSameProbeSucceedsWithoutTheSandbox(
            @TempDir Path tmp) throws Exception {
        PluginProcessResourceLimits limits = PluginProcessResourceLimits.NONE;
        PluginProcessResourceLimiter limiter = requireOsSandbox(limits);

        Path secret = Files.writeString(tmp.resolve("secret.txt"), "database-password");
        Path probeDirectory = installProbe(tmp.resolve("probe"));
        Path javaHome = Path.of(System.getProperty("java.home"));

        try (ServerSocket hostListener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            List<String> probe = List.of(
                    javaHome.resolve("bin").resolve("java").toString(), "-XX:-UsePerfData",
                    "-cp", probeDirectory.toString(), SandboxProbeMain.class.getName(),
                    Integer.toString(hostListener.getLocalPort()), secret.toString(),
                    Long.toString(ProcessHandle.current().pid()), probeDirectory.toString());

            Map<String, String> control = run(probe);
            Files.deleteIfExists(Path.of("/tmp/npdev-sandbox-proof-write.txt"));
            assertEquals("ok", control.get("net"), "control: the listener must be reachable without the sandbox: " + control);
            assertEquals("ok", control.get("write"), "control: the probe must be able to write without the sandbox: " + control);
            assertEquals("ok", control.get("read"), "control: the secret must be readable without the sandbox: " + control);
            assertEquals("ok", control.get("hostenv"), "control: the host's /proc/<pid>/environ must be readable: " + control);

            List<String> wrapped = limiter.wrapCommand(
                    probe, limits, PluginSandboxPaths.forChildJvm(javaHome, probeDirectory.toString(), null));
            Map<String, String> sandboxed = run(wrapped);

            assertRefused("network", sandboxed, "net");
            assertRefused("filesystem write", sandboxed, "write");
            assertRefused("host secret file", sandboxed, "read");
            assertRefused("host process environment", sandboxed, "hostenv");
            assertEquals("lo", sandboxed.get("ifaces"), "only loopback may exist in the child's network namespace: " + sandboxed);
        }
    }

    @Test
    void aSandboxedChildDiesWhenItsParentDoes(@TempDir Path tmp) throws Exception {
        PluginProcessResourceLimits limits = PluginProcessResourceLimits.NONE;
        PluginProcessResourceLimiter limiter = requireOsSandbox(limits);
        // The host is modelled by a shell: it starts the sandboxed sleeper, we kill the shell, the sleeper must go.
        String marker = "npdev-sandbox-orphan-" + ProcessHandle.current().pid();
        List<String> sleeper = limiter.wrapCommand(
                List.of("/bin/sh", "-c", "sleep 120", marker), limits, PluginSandboxPaths.NONE);
        List<String> shellCommand = new ArrayList<>(List.of("/bin/sh", "-c"));
        shellCommand.add(String.join(" ", sleeper.stream().map(PluginLinuxSandboxProofTest::quote).toList()) + "; true");
        Process host = new ProcessBuilder(shellCommand).start();
        try {
            assertTrue(awaitSleepers(marker, true), "the sandboxed sleeper never started");
            host.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            assertTrue(awaitSleepers(marker, false),
                    "the sandboxed child outlived its parent: --die-with-parent did not take effect");
        } finally {
            host.destroyForcibly();
            new ProcessBuilder("/usr/bin/pkill", "-f", marker).start().waitFor(5, TimeUnit.SECONDS);
        }
    }

    /**
     * Rung 4 / S2: {@code sandbox=required} on a host that really can sandbox starts a real child -- through the very
     * spawn-time checks that refuse an unwrapped child -- and the child answers a real IPC ping. Skip becomes fail in CI,
     * like the isolation proof above; the refusing half of the contract is host-independent
     * ({@code PluginIpcChildProcessSandboxRequiredTest}, {@code PluginSandboxBootGateTest}).
     */
    @Test
    void sandboxRequiredOnARealSandboxStartsAWorkingChild() throws Exception {
        PluginProcessResourceLimits required = new PluginProcessResourceLimits(256, 50, PluginSandboxMode.REQUIRED);
        requireOsSandbox(required);

        try (PluginIpcChildProcess child = PluginIpcChildProcess.startPooled(System.getProperty("java.class.path"), required)) {
            assertNotNull(child);
        }
    }

    /**
     * Rung 4 / S3.0, on the REAL sandbox: the hard deadline kills the worker AND everything under it. The worker the host
     * holds is the {@code systemd-run}/{@code bwrap} wrapper; the plugin's JVM is a descendant in another PID namespace, so
     * killing only the wrapper would leave it running if {@code --die-with-parent} did not take effect. We snapshot the
     * descendants while the runaway is in flight, then require every one of them to be gone.
     */
    @Test
    void aRunawayChildInsideTheSandboxIsKilledAtItsDeadlineTogetherWithItsWholeProcessTree() throws Exception {
        requireOsSandbox(PluginProcessResourceLimits.NONE);
        java.util.concurrent.ExecutorService background = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (PluginIpcChildProcess child = PluginIpcChildProcess.start(
                SleepForeverPluginHandler.class.getName(), System.getProperty("java.class.path"), PluginProcessResourceLimits.NONE)) {
            java.util.concurrent.Future<com.npdev.kernel.CapabilityResult> call = background.submit(() -> child.invoke(
                    PluginIpcDeadlineTest.hostSession(new PluginIpcDeadlineTest.InMemoryAuditLogStore()),
                    PluginIpcDeadlineTest.contribution(), PluginIpcDeadlineTest.appendCall(), Map.of(), null, Duration.ofSeconds(6)));
            ProcessHandle wrapper = child.processHandle();
            Set<ProcessHandle> tree = Set.of();
            long giveUpAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (tree.isEmpty() && System.nanoTime() < giveUpAt) {
                tree = wrapper.descendants().collect(Collectors.toSet());
                Thread.sleep(100);
            }
            assertTrue(!tree.isEmpty(), "the sandboxed child JVM never appeared under the wrapper");

            com.npdev.kernel.CapabilityResult result = call.get(30, TimeUnit.SECONDS);

            assertEquals(PluginIpcChildProcess.TIMEOUT_CODE, result.error().code(), String.valueOf(result));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            for (ProcessHandle member : tree) {
                while (member.isAlive() && System.nanoTime() < deadline) {
                    Thread.sleep(50);
                }
                assertTrue(!member.isAlive(), "pid " + member.pid() + " outlived the hard deadline: the kill did not reach the sandboxed JVM");
            }
            assertTrue(!wrapper.isAlive(), "the wrapper itself must be dead");
        } finally {
            background.shutdownNow();
        }
    }

    private static void assertRefused(String what, Map<String, String> observed, String key) {
        String outcome = observed.get(key);
        assertTrue(outcome != null && outcome.startsWith("refused"),
                () -> what + " must be refused inside the sandbox but the probe saw `" + outcome + "` -- all: " + observed);
    }

    /** Copies the one compiled probe class into its own directory, the only thing the sandbox will be allowed to read. */
    private static Path installProbe(Path directory) throws Exception {
        String resource = SandboxProbeMain.class.getName().replace('.', '/') + ".class";
        Path target = directory.resolve(resource);
        Files.createDirectories(target.getParent());
        try (InputStream in = SandboxProbeMain.class.getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(in, "probe class not on the test classpath");
            Files.copy(in, target);
        }
        return directory;
    }

    private static Map<String, String> run(List<String> command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!process.waitFor(90, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("the probe did not finish within 90 s: " + command);
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String line = output.lines().filter(l -> l.startsWith("ran ")).findFirst().orElse(null);
        // No `ran` line = the launcher failed, which is NOT the sandbox refusing anything.
        assertNotNull(line, "the probe never ran (exit " + process.exitValue() + ") -- launcher output:\n" + output
                + "\ncommand: " + command);
        Map<String, String> fields = new HashMap<>();
        for (String token : line.substring("ran ".length()).split(" ")) {
            int eq = token.indexOf('=');
            fields.put(token.substring(0, eq), token.substring(eq + 1));
        }
        return fields;
    }

    private static boolean awaitSleepers(String marker, boolean expectPresent) throws Exception {
        for (int attempt = 0; attempt < 40; attempt++) {
            Process pgrep = new ProcessBuilder("/usr/bin/pgrep", "-f", "sleep 120 " + marker).start();
            boolean found = pgrep.waitFor(5, TimeUnit.SECONDS) && pgrep.exitValue() == 0;
            if (found == expectPresent) {
                return true;
            }
            Thread.sleep(250);
        }
        return false;
    }

    private static String quote(String word) {
        return "'" + word.replace("'", "'\\''") + "'";
    }
}
