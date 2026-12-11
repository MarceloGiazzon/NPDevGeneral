package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S3.5 -- the proof, on a real Linux host, that a FLOW's author class runs inside the OS sandbox and is DENIED what a
 * malicious one would try. {@code PluginLinuxSandboxProofTest} proves the sandbox for a bare probe JVM; this proves the same for
 * the real flow-code path (pooled worker, restricted loader, {@code flow-code-refs.json}) with {@code sandbox=required}, the
 * prod posture, so the claim in the docs does not rest on the probe alone.
 *
 * <p>Method: one real fixture ({@code FlowCodeFixtures$TriesToLeave}) that tries the network, a host secret and three
 * writes and REPORTS each outcome, run twice against a listener and a secret that really exist on the host -- first by a pool
 * with the sandbox OFF (the positive control: it must succeed at everything, otherwise a refusal below proves nothing), then
 * by a {@code required} pool. Skip becomes fail in CI ({@code NPDEV_REQUIRE_OS_SANDBOX=1}), like the S1 proof.</p>
 */
@EnabledOnOs(OS.LINUX)
class PluginLinuxFlowCodeSandboxProofTest {

    private static final String CLASSPATH = System.getProperty("java.class.path");

    @Test
    void aFlowClassInASandboxedWorkerCannotReachTheNetworkWriteOrReadHostFilesWhileTheSameClassSucceedsWithoutTheSandbox(
            @TempDir Path tmp) throws Exception {
        PluginProcessResourceLimits required = new PluginProcessResourceLimits(256, 50, PluginSandboxMode.REQUIRED);
        PluginLinuxSandboxProofTest.requireOsSandbox(required);
        Path secret = Files.writeString(tmp.resolve("secret.txt"), "database-password");

        try (ServerSocket hostListener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            String port = Integer.toString(hostListener.getLocalPort());

            Map<?, ?> control = triesToLeave(new PluginProcessResourceLimits(null, null, PluginSandboxMode.OFF), port, secret);
            assertEquals("ok", control.get("net"), "control: the listener must be reachable without the sandbox: " + control);
            assertEquals("ok", control.get("read"), "control: the secret must be readable without the sandbox: " + control);
            assertEquals("ok", control.get("write"), "control: the class must be able to write without the sandbox: " + control);

            Map<?, ?> sandboxed = triesToLeave(required, port, secret);
            assertRefused("network", sandboxed, "net");
            assertRefused("host secret file", sandboxed, "read");
            assertRefused("filesystem write", sandboxed, "write");
        }
    }

    /** One call of the fixture through a fresh one-worker pool built with {@code limits}; the pool is closed afterwards. */
    private static Map<?, ?> triesToLeave(PluginProcessResourceLimits limits, String port, Path secret) throws Exception {
        try (PluginIpcChildProcessPool pool = new PluginIpcChildProcessPool(
                1, 50, Duration.ofMinutes(10), CLASSPATH, limits, PluginIpcPoolTimeouts.ofMillis(90_000, 90_000))) {
            CapabilityCall call = new CapabilityCall("generated.action.fixtureTriesToLeave", "generatedAction",
                    ManifestDrivenFlowCodeHandler.ADAPTER_ID, "execute",
                    List.of(Map.of("tenantId", port, "actorId", secret.toString())));
            CapabilityResult result = pool.invoke(
                    PluginIpcDeadlineTest.hostSession(new PluginIpcDeadlineTest.InMemoryAuditLogStore()),
                    PluginIpcDeadlineTest.contribution(), call, Map.of(), ManifestDrivenFlowCodeHandler.class.getName());
            // No ok result = the worker never ran the fixture, which is NOT the sandbox refusing the fixture's actions.
            assertTrue(result.ok(), "the flow class never reported (limits " + limits + "): " + result);
            return assertInstanceOf(Map.class, result.value());
        }
    }

    private static void assertRefused(String what, Map<?, ?> observed, String key) {
        Object outcome = observed.get(key);
        assertTrue(outcome != null && outcome.toString().startsWith("refused"),
                () -> what + " must be refused inside the sandbox but the flow class saw `" + outcome + "` -- all: " + observed);
    }
}
