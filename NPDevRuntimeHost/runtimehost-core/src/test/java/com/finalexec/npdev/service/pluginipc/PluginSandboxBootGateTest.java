package com.finalexec.npdev.service.pluginipc;

import com.finalexec.boundary.BoundaryBootException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S2 -- the boot decision behind {@code sandbox=required}. Every refusal is paired with a positive control
 * (the same host, one input changed, boots) so a refusal cannot pass for the wrong reason.
 */
class PluginSandboxBootGateTest {

    private static final PluginProcessResourceLimiter FULL_HOST = host(true, true);

    private static PluginProcessResourceLimits limits(PluginSandboxMode mode) {
        return new PluginProcessResourceLimits(512, 50, mode);
    }

    private static PluginProcessResourceLimiter host(boolean sandbox, boolean ceilings) {
        return new PluginProcessResourceLimiter() {
            @Override
            public boolean isAvailable() {
                return ceilings;
            }

            @Override
            public boolean networkFilesystemSandboxActive(PluginProcessResourceLimits limits) {
                return sandbox && limits.sandboxEnabled();
            }
        };
    }

    private static String refusal(PluginProcessResourceLimits limits, PluginProcessResourceLimiter limiter, boolean prod) {
        return assertThrows(BoundaryBootException.class, () -> PluginSandboxBootGate.check(limits, limiter, prod)).getMessage();
    }

    @Test
    void requiredOnAHostWithEverythingBoots() {
        assertDoesNotThrow(() -> PluginSandboxBootGate.check(limits(PluginSandboxMode.REQUIRED), FULL_HOST, false));
        assertDoesNotThrow(() -> PluginSandboxBootGate.check(limits(PluginSandboxMode.REQUIRED), FULL_HOST, true));
    }

    @Test
    void requiredWithoutTheSandboxRefusesAndTellsHowToGetBubblewrap() {
        String message = refusal(limits(PluginSandboxMode.REQUIRED), host(false, true), false);

        assertTrue(message.contains(PluginSandboxBootGate.CODE_REQUIRED_UNAVAILABLE), message);
        assertTrue(message.contains("bubblewrap"), message);
        assertTrue(message.contains("user namespaces"), message);
        assertTrue(message.contains("Docker"), message);
    }

    @Test
    void requiredWithoutACeilingMechanismRefusesAndNamesSystemd() {
        String message = refusal(limits(PluginSandboxMode.REQUIRED), host(true, false), false);

        assertTrue(message.contains(PluginSandboxBootGate.CODE_REQUIRED_UNAVAILABLE), message);
        assertTrue(message.contains("systemd"), message);
        assertTrue(!message.contains("bubblewrap"), "the sandbox is fine here, so it must not be blamed: " + message);
    }

    @Test
    void requiredWithoutConfiguredCeilingsRefusesAndNamesTheProperties() {
        for (PluginProcessResourceLimits unbounded : new PluginProcessResourceLimits[] {
                new PluginProcessResourceLimits(null, null, PluginSandboxMode.REQUIRED),
                new PluginProcessResourceLimits(512, null, PluginSandboxMode.REQUIRED),
                new PluginProcessResourceLimits(null, 50, PluginSandboxMode.REQUIRED)}) {
            String message = refusal(unbounded, FULL_HOST, false);

            assertTrue(message.contains(PluginSandboxBootGate.CODE_REQUIRED_UNAVAILABLE), message);
            assertTrue(message.contains("memory-limit-mb") && message.contains("cpu-rate-percent"), message);
        }
    }

    @Test
    void whenSeveralPiecesAreMissingEveryOneIsNamedInOneMessage() {
        String message = refusal(new PluginProcessResourceLimits(null, null, PluginSandboxMode.REQUIRED),
                host(false, false), false);

        assertTrue(message.contains("bubblewrap") && message.contains("systemd") && message.contains("memory-limit-mb"), message);
    }

    @Test
    void prodRefusesAnythingButRequiredEvenOnAHostThatCouldSandbox() {
        for (PluginSandboxMode weaker : new PluginSandboxMode[] {PluginSandboxMode.AUTO, PluginSandboxMode.OFF}) {
            String message = refusal(limits(weaker), FULL_HOST, true);

            assertTrue(message.contains(PluginSandboxBootGate.CODE_NOT_REQUIRED_IN_PROD), message);
            assertTrue(message.contains("=required"), message);
        }
    }

    @Test
    void outsideProdAutoAndOffNeverRefuseEvenWithNoSandboxAtAll() {
        PluginProcessResourceLimiter bareHost = host(false, false);

        assertDoesNotThrow(() -> PluginSandboxBootGate.check(limits(PluginSandboxMode.AUTO), bareHost, false));
        assertDoesNotThrow(() -> PluginSandboxBootGate.check(limits(PluginSandboxMode.OFF), bareHost, false));
        assertDoesNotThrow(() -> PluginSandboxBootGate.check(PluginProcessResourceLimits.NONE, bareHost, false));
    }

    @Test
    void anUnsetPropertyMeansRequiredInProdAndAutoElsewhere() {
        assertEquals(PluginSandboxMode.REQUIRED, PluginSandboxBootGate.parseMode("", true));
        assertEquals(PluginSandboxMode.REQUIRED, PluginSandboxBootGate.parseMode(null, true));
        assertEquals(PluginSandboxMode.AUTO, PluginSandboxBootGate.parseMode("", false));
        assertEquals(PluginSandboxMode.OFF, PluginSandboxBootGate.parseMode("off", false));
    }

    @Test
    void anInvalidValueRefusesTheBootWithItsOwnCodeAndTheRenameHint() {
        for (String bad : new String[] {"on", "tru", "requierd"}) {
            BoundaryBootException refused = assertThrows(BoundaryBootException.class,
                    () -> PluginSandboxBootGate.parseMode(bad, false), bad);

            assertTrue(refused.getMessage().contains(PluginSandboxBootGate.CODE_MODE_INVALID), refused.getMessage());
            assertTrue(refused.getMessage().contains("'on' was renamed to 'auto'"), refused.getMessage());
            assertEquals("B30", refused.getViolation().boundaryId());
        }
    }
}
