package com.finalexec.npdev.service.pluginipc;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S2, defence in depth: {@code PluginIpcChildProcess.spawn} never starts a child outside a sandbox that was
 * REQUIRED. The two checks it makes are package-private functions so every branch runs on every host with a stub limiter;
 * the real thing (REQUIRED on a real Linux sandbox) is the third test of {@link PluginLinuxSandboxProofTest}, which CI
 * turns from skip into fail. Each refusal has a positive control, so none can pass for the wrong reason.
 */
class PluginIpcChildProcessSandboxRequiredTest {

    private static final PluginProcessResourceLimits REQUIRED = new PluginProcessResourceLimits(256, 50, PluginSandboxMode.REQUIRED);

    private static PluginProcessResourceLimiter limiter(boolean sandboxing) {
        return new PluginProcessResourceLimiter() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public boolean networkFilesystemSandboxActive(PluginProcessResourceLimits limits) {
                return sandboxing;
            }
        };
    }

    @Test
    void requiredWithALimiterThatDoesNotSandboxRefusesBeforeAnythingIsWrapped() {
        PluginSandboxUnavailableException refused = assertThrows(PluginSandboxUnavailableException.class,
                () -> PluginIpcChildProcess.requireSandboxBeforeWrap(REQUIRED, limiter(false)));

        assertTrue(refused.getMessage().contains("B30:plugin_sandbox_required_unavailable"), refused.getMessage());
    }

    @Test
    void positiveControlRequiredWithASandboxingLimiterPasses() {
        assertDoesNotThrow(() -> PluginIpcChildProcess.requireSandboxBeforeWrap(REQUIRED, limiter(true)));
    }

    @Test
    void autoAndOffNeverRefuseEvenWithALimiterThatDoesNotSandbox() {
        for (PluginSandboxMode mode : new PluginSandboxMode[] {PluginSandboxMode.AUTO, PluginSandboxMode.OFF}) {
            PluginProcessResourceLimits limits = new PluginProcessResourceLimits(256, 50, mode);

            assertDoesNotThrow(() -> PluginIpcChildProcess.requireSandboxBeforeWrap(limits, limiter(false)), mode.name());
            assertDoesNotThrow(() -> PluginIpcChildProcess.requireBubblewrapInCommand(limits, List.of("/jdk/bin/java", "Main")), mode.name());
        }
    }

    @Test
    void requiredWhoseWrappedCommandDoesNotRunBubblewrapRefuses() {
        List<String> unwrapped = List.of("/jdk/bin/java", "-cp", "/app.jar", "Main");
        List<String> scopeOnly = List.of("systemd-run", "--user", "--scope", "--", "/jdk/bin/java", "Main");

        for (List<String> command : List.of(unwrapped, scopeOnly)) {
            PluginSandboxUnavailableException refused = assertThrows(PluginSandboxUnavailableException.class,
                    () -> PluginIpcChildProcess.requireBubblewrapInCommand(REQUIRED, command), command.toString());

            assertTrue(refused.getMessage().contains("does not run bubblewrap"), refused.getMessage());
        }
    }

    @Test
    void positiveControlRequiredWhoseCommandRunsBubblewrapPassesWhetherOrNotAScopeWrapsIt() {
        List<String> bare = List.of("/usr/bin/bwrap", "--unshare-net", "--", "/jdk/bin/java", "Main");
        List<String> underScope = List.of("systemd-run", "--user", "--scope", "--", "/usr/bin/bwrap", "--", "/jdk/bin/java");

        assertDoesNotThrow(() -> PluginIpcChildProcess.requireBubblewrapInCommand(REQUIRED, bare));
        assertDoesNotThrow(() -> PluginIpcChildProcess.requireBubblewrapInCommand(REQUIRED, underScope));
        assertDoesNotThrow(() -> PluginIpcChildProcess.requireBubblewrapInCommand(REQUIRED, List.of("bwrap", "--", "java")));
    }

    @Test
    void offAndAutoStillStartARealChildOnAnyHost() throws Exception {
        for (PluginSandboxMode mode : new PluginSandboxMode[] {PluginSandboxMode.OFF, PluginSandboxMode.AUTO}) {
            try (PluginIpcChildProcess child = PluginIpcChildProcess.startPooled(
                    System.getProperty("java.class.path"), new PluginProcessResourceLimits(null, null, mode))) {
                assertNotNull(child, mode.name());
            }
        }
    }
}
