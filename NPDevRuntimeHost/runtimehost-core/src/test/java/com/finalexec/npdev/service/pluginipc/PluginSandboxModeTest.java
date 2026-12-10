package com.finalexec.npdev.service.pluginipc;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Rung 4 / S2 -- the three values of {@code npdev.runtime.plugin-ipc-pool.sandbox}, and what is refused instead of guessed. */
class PluginSandboxModeTest {

    @Test
    void theThreeValuesParseIgnoringCaseAndSurroundingBlanks() {
        assertEquals(PluginSandboxMode.OFF, PluginSandboxMode.parse("off", PluginSandboxMode.REQUIRED));
        assertEquals(PluginSandboxMode.AUTO, PluginSandboxMode.parse("AUTO", PluginSandboxMode.REQUIRED));
        assertEquals(PluginSandboxMode.REQUIRED, PluginSandboxMode.parse("  Required ", PluginSandboxMode.OFF));
    }

    @Test
    void anUnsetValueTakesTheCallersDefaultNotAHardcodedOne() {
        assertEquals(PluginSandboxMode.REQUIRED, PluginSandboxMode.parse(null, PluginSandboxMode.REQUIRED));
        assertEquals(PluginSandboxMode.AUTO, PluginSandboxMode.parse("", PluginSandboxMode.AUTO));
        assertEquals(PluginSandboxMode.AUTO, PluginSandboxMode.parse("   ", PluginSandboxMode.AUTO));
    }

    @Test
    void theOldOnAndEveryTypoAreRefusedNotReadAsSomethingElse() {
        for (String bad : new String[] {"on", "true", "yes", "of", "offf", "require", "required x", "1"}) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> PluginSandboxMode.parse(bad, PluginSandboxMode.AUTO), bad);
            assertTrue(refused.getMessage().contains("off|auto|required"), refused.getMessage());
            assertTrue(refused.getMessage().contains("'on' was renamed to 'auto'"), refused.getMessage());
        }
    }

    @Test
    void theLimitsRecordCarriesTheModeAndOnlyOffMeansNoSandbox() {
        assertEquals(PluginSandboxMode.AUTO, PluginProcessResourceLimits.NONE.sandboxMode());
        assertEquals(PluginSandboxMode.AUTO, new PluginProcessResourceLimits(64, 50).sandboxMode());
        assertTrue(new PluginProcessResourceLimits(null, null, PluginSandboxMode.AUTO).sandboxEnabled());
        assertTrue(new PluginProcessResourceLimits(null, null, PluginSandboxMode.REQUIRED).sandboxEnabled());
        assertEquals(false, new PluginProcessResourceLimits(null, null, PluginSandboxMode.OFF).sandboxEnabled());
        assertThrows(NullPointerException.class, () -> new PluginProcessResourceLimits(null, null, null));
    }
}
