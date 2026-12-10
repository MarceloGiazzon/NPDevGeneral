package com.finalexec.npdev.service.pluginipc;

import com.finalexec.npdev.service.pluginipc.PluginLinuxCgroupResourceLimiter.Mode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S1 -- how the ceilings (systemd-run --scope) and the sandbox (bubblewrap) compose, for every combination,
 * with no OS probing: the limiter's own seam takes the mechanism it should believe in. SEC-10 recorded that no unit test
 * covered this branch ("the constructor probes real OS state"); this seam is what closes that.
 */
class PluginLinuxCgroupResourceLimiterWrapTest {

    private static final List<String> CHILD = List.of("/jdk/bin/java", "Main");
    private static final String BWRAP = "/usr/bin/bwrap";
    private static final PluginProcessResourceLimits CEILINGS = new PluginProcessResourceLimits(256, 50);

    @Test
    void ceilingsOutsideAndTheSandboxInsideSoTheScopeExecsIntoBubblewrapWhichRunsTheChild() {
        PluginLinuxCgroupResourceLimiter limiter = new PluginLinuxCgroupResourceLimiter(Mode.SYSTEMD_RUN, BWRAP);

        List<String> argv = limiter.wrapCommand(CHILD, CEILINGS, PluginSandboxPaths.NONE);

        assertEquals(List.of("systemd-run", "--user", "--scope", "--quiet", "--collect",
                "-p", "MemoryMax=256M", "-p", "MemorySwapMax=0", "-p", "CPUQuota=50%", "--", BWRAP),
                argv.subList(0, 13));
        assertEquals(CHILD, argv.subList(argv.size() - CHILD.size(), argv.size()));
        assertTrue(argv.contains("--unshare-net"));
    }

    @Test
    void theSandboxNeverUsesSystemdExecutionPropertiesBecauseAScopeRejectsThemAtLaunch() {
        // Measured: `systemd-run --user --scope --property=PrivateNetwork=yes` => "Unknown assignment" on a real runner.
        for (Mode mode : Mode.values()) {
            List<String> argv = new PluginLinuxCgroupResourceLimiter(mode, BWRAP)
                    .wrapCommand(CHILD, CEILINGS, PluginSandboxPaths.NONE);
            assertFalse(String.join(" ", argv).contains("PrivateNetwork"), () -> mode + ": " + argv);
            assertFalse(String.join(" ", argv).contains("ProtectSystem"), () -> mode + ": " + argv);
            assertFalse(String.join(" ", argv).contains("--property="), () -> mode + ": " + argv);
        }
    }

    @Test
    void aSandboxWithNoCeilingsIsJustBubblewrapWithNoScope() {
        PluginLinuxCgroupResourceLimiter limiter = new PluginLinuxCgroupResourceLimiter(Mode.SYSTEMD_RUN, BWRAP);

        List<String> argv = limiter.wrapCommand(CHILD, PluginProcessResourceLimits.NONE, PluginSandboxPaths.NONE);

        assertEquals(BWRAP, argv.get(0));
        assertFalse(argv.contains("systemd-run"));
    }

    @Test
    void theSandboxAppliesEvenWhenNoCeilingMechanismExistsOnThisHost() {
        PluginLinuxCgroupResourceLimiter limiter = new PluginLinuxCgroupResourceLimiter(Mode.UNAVAILABLE, BWRAP);

        List<String> argv = limiter.wrapCommand(CHILD, CEILINGS, PluginSandboxPaths.NONE);

        assertEquals(BWRAP, argv.get(0));
        assertTrue(limiter.networkFilesystemSandboxActive(CEILINGS));
        assertFalse(limiter.isAvailable(), "isAvailable() keeps meaning: a ceiling mechanism exists");
        assertTrue(limiter.sandboxProven());
    }

    @Test
    void ceilingsStillApplyWhenThereIsNoSandboxOnThisHost() {
        PluginLinuxCgroupResourceLimiter limiter = new PluginLinuxCgroupResourceLimiter(Mode.SYSTEMD_RUN, null);

        List<String> argv = limiter.wrapCommand(CHILD, CEILINGS, PluginSandboxPaths.NONE);

        assertEquals("systemd-run", argv.get(0));
        assertEquals(CHILD, argv.subList(argv.size() - CHILD.size(), argv.size()));
        assertFalse(argv.contains("bwrap") || argv.contains(BWRAP));
        assertFalse(limiter.networkFilesystemSandboxActive(CEILINGS));
    }

    @Test
    void theOwnersOffSwitchIsHonouredEvenWhenBubblewrapIsProven() {
        PluginLinuxCgroupResourceLimiter limiter = new PluginLinuxCgroupResourceLimiter(Mode.SYSTEMD_RUN, BWRAP);
        PluginProcessResourceLimits off = new PluginProcessResourceLimits(256, 50, PluginSandboxMode.OFF);

        assertFalse(limiter.networkFilesystemSandboxActive(off));
        assertFalse(limiter.wrapCommand(CHILD, off, PluginSandboxPaths.NONE).contains(BWRAP));
    }

    @Test
    void nothingToApplyReturnsTheVeryCommandItWasGiven() {
        PluginLinuxCgroupResourceLimiter limiter = new PluginLinuxCgroupResourceLimiter(Mode.UNAVAILABLE, null);

        assertSame(CHILD, limiter.wrapCommand(CHILD, CEILINGS, PluginSandboxPaths.NONE));
        assertSame(CHILD, limiter.wrapCommand(CHILD, PluginProcessResourceLimits.NONE, PluginSandboxPaths.NONE));
    }

    @Test
    void theRawCgroupFallbackDoesNotWrapForCeilingsBecauseItAttachesAfterStart() {
        PluginLinuxCgroupResourceLimiter limiter = new PluginLinuxCgroupResourceLimiter(Mode.RAW_CGROUP, null);

        assertSame(CHILD, limiter.wrapCommand(CHILD, CEILINGS, PluginSandboxPaths.NONE));
    }

    @Test
    void theAllowedPathsReachBubblewrapUnchanged() {
        PluginLinuxCgroupResourceLimiter limiter = new PluginLinuxCgroupResourceLimiter(Mode.UNAVAILABLE, BWRAP);
        PluginSandboxPaths paths = new PluginSandboxPaths(List.of(java.nio.file.Path.of("/app/kernel.jar")));

        List<String> argv = limiter.wrapCommand(CHILD, PluginProcessResourceLimits.NONE, paths);

        assertTrue(argv.contains(java.nio.file.Path.of("/app/kernel.jar").toString()), argv::toString);
    }
}
