package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.CapabilityResult;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Found by CI after rung 4 / S3.0: the Windows job-object memory-ceiling test went red because the new 16 MiB frame cap read the
 * first four bytes of a dying JVM's fatal-error banner ("#", LF, "#", space = a length of 587866912) as an oversized frame and
 * reported {@code PLUGIN_IPC_FRAME_TOO_LARGE} for what is a worker killed by its memory ceiling. A banner on the wire is a
 * DEAD worker and must be reported as one; a genuinely oversized numeric length must still be {@code FRAME_TOO_LARGE}. Real
 * child JVMs, host-independent. Each half is the other's positive control.
 */
class PluginIpcCrashBannerTest {

    private static final String CLASSPATH = System.getProperty("java.class.path");

    @Test
    void aJvmBannerOnTheWireIsReportedAsTheWorkerDyingNotAsAnOversizedFrame() throws Exception {
        try (PluginIpcChildProcess child = PluginIpcChildProcess.start(
                JvmBannerOnWirePluginHandler.class.getName(), CLASSPATH, PluginProcessResourceLimits.NONE)) {

            CapabilityResult result = invoke(child);

            assertFalse(result.ok());
            assertEquals("PLUGIN_EXECUTION_PROCESS_KILLED", result.error().code(), String.valueOf(result));
            assertNotNull(result.error().details().get("exitValue"), "a death carries its exit code: " + result);
            assertFalse(child.isAlive());
        }
    }

    @Test
    void positiveControlAnOversizedNumericLengthIsStillAFrameTooLarge() throws Exception {
        try (PluginIpcChildProcess child = PluginIpcChildProcess.start(
                HostileFramePluginHandler.class.getName(), CLASSPATH, PluginProcessResourceLimits.NONE)) {

            CapabilityResult result = invoke(child);

            assertFalse(result.ok());
            assertEquals(PluginIpcFrameTooLargeException.CODE, result.error().code(), String.valueOf(result));
            assertFalse(child.isAlive(), "the hostile worker is killed either way");
        }
    }

    @Test
    void theTextTestIsTrueForJvmOutputAndFalseForRealLengths() {
        assertTrue(new PluginIpcFrameTooLargeException(0x230A2320L, 16_777_216).looksLikeText(), "\"#\\n# \" is a fatal-error banner");
        assertTrue(new PluginIpcFrameTooLargeException(0x4572726FL, 16_777_216).looksLikeText(), "\"Erro\"r occurred during initialization");
        assertTrue(new PluginIpcFrameTooLargeException(0x4F70656EL, 16_777_216).looksLikeText(), "\"Open\"JDK 64-Bit Server VM warning");
        assertFalse(new PluginIpcFrameTooLargeException(0x7FFFFFFFL, 16_777_216).looksLikeText());
        assertFalse(new PluginIpcFrameTooLargeException(0x02000000L, 16_777_216).looksLikeText(), "a plausible 32 MiB length");
        assertFalse(new PluginIpcFrameTooLargeException(0x01000001L, 16_777_216).looksLikeText());
        assertFalse(new PluginIpcFrameTooLargeException(0x2300_0A20L, 16_777_216).looksLikeText(), "one non-printable byte is enough");
    }

    private static CapabilityResult invoke(PluginIpcChildProcess child) {
        return child.invoke(PluginIpcDeadlineTest.hostSession(new PluginIpcDeadlineTest.InMemoryAuditLogStore()),
                PluginIpcDeadlineTest.contribution(), PluginIpcDeadlineTest.appendCall(), Map.of(), null, Duration.ofSeconds(60));
    }
}
