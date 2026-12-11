package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.CapabilityErrorKind;
import com.npdev.kernel.CapabilityResult;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S3.3 -- the retry rule of {@link FlowCodeHost#classify}, as a table, with no process: a flow's saves are neither
 * idempotent nor atomic, so a failure of the isolation itself may be retried ONLY if no save had reached the host. This is the
 * property that stops a killed worker from writing the same records twice; the end-to-end proof with real dying workers is
 * {@link FlowCodeHostTest}.
 */
class FlowCodeHostRetryRuleTest {

    private static final String[][] ISOLATION_FAILURES = {
            // code, kind the pool gave it
            {"PLUGIN_EXECUTION_TIMEOUT", "TIMEOUT"},
            {"PLUGIN_EXECUTION_PROCESS_KILLED", "PERMANENT"},
            {"PLUGIN_IPC_CHANNEL_CLOSED", "PERMANENT"},
            {"PLUGIN_IPC_FRAME_TOO_LARGE", "PERMANENT"},
            {"PLUGIN_EXECUTION_HOST_ERROR", "PERMANENT"},
            {"PLUGIN_POOL_EXHAUSTED", "TRANSIENT"},
    };

    @Test
    void beforeAnySaveAnIsolationFailureIsRetryableNeverPermanent() {
        for (String[] failure : ISOLATION_FAILURES) {
            CapabilityResult classified = FlowCodeHost.classify(failure(failure[0], failure[1]), 0);

            assertNotEquals(CapabilityErrorKind.PERMANENT, classified.error().kind(), failure[0]);
            assertEquals(0, classified.error().details().get("effectCallbacks"), failure[0]);
            assertNull(classified.error().details().get("partialEffects"), failure[0]);
        }
    }

    @Test
    void beforeAnySaveAnAlreadyRetryableKindIsLeftExactlyAsThePoolGaveIt() {
        assertEquals(CapabilityErrorKind.TIMEOUT, FlowCodeHost.classify(failure("PLUGIN_EXECUTION_TIMEOUT", "TIMEOUT"), 0).error().kind());
        assertEquals(CapabilityErrorKind.TRANSIENT, FlowCodeHost.classify(failure("PLUGIN_POOL_EXHAUSTED", "TRANSIENT"), 0).error().kind());
        assertEquals(CapabilityErrorKind.TRANSIENT, FlowCodeHost.classify(failure("PLUGIN_IPC_CHANNEL_CLOSED", "PERMANENT"), 0).error().kind());
        assertEquals(true, FlowCodeHost.classify(failure("PLUGIN_IPC_CHANNEL_CLOSED", "PERMANENT"), 0).error().details().get("retrySafe"));
    }

    @Test
    void afterAnySaveEveryIsolationFailureIsPermanentCarriesPartialEffectsAndSaysWhyItIsNotRetried() {
        for (String[] failure : ISOLATION_FAILURES) {
            for (int effects : new int[] {1, 7}) {
                CapabilityResult classified = FlowCodeHost.classify(failure(failure[0], failure[1]), effects);

                assertEquals(CapabilityErrorKind.PERMANENT, classified.error().kind(), failure[0] + "/" + effects);
                assertEquals(true, classified.error().details().get("partialEffects"), failure[0]);
                assertEquals(effects, classified.error().details().get("effectCallbacks"), failure[0]);
                assertEquals(failure[0], classified.error().code(), "the original cause code is kept");
                assertTrue(classified.error().message().contains("NOT retried"), classified.error().message());
                assertNull(classified.error().details().get("retrySafe"));
            }
        }
    }

    @Test
    void anAuthorFailureStaysPermanentAndOnlyGainsThePartialEffectsDetailWhenSavesHappened() {
        CapabilityResult noSaves = FlowCodeHost.classify(failure(ManifestDrivenFlowCodeHandler.FAILED, "PERMANENT"), 0);
        CapabilityResult afterSaves = FlowCodeHost.classify(failure(ManifestDrivenFlowCodeHandler.FAILED, "PERMANENT"), 2);

        assertEquals(CapabilityErrorKind.PERMANENT, noSaves.error().kind());
        assertNull(noSaves.error().details().get("partialEffects"));
        assertEquals(CapabilityErrorKind.PERMANENT, afterSaves.error().kind());
        assertEquals(true, afterSaves.error().details().get("partialEffects"));
        assertFalse(afterSaves.error().message().contains("NOT retried"), "the author's own message is left alone");
        assertEquals("boom", afterSaves.error().message());
    }

    @Test
    void aSuccessIsReturnedUntouchedWhateverTheEffectCount() {
        CapabilityResult ok = CapabilityResult.success(Map.of("createdCount", 1));

        assertSame(ok, FlowCodeHost.classify(ok, 0));
        assertSame(ok, FlowCodeHost.classify(ok, 3));
    }

    private static CapabilityResult failure(String code, String kind) {
        return CapabilityResult.failure(code, "boom", CapabilityErrorKind.valueOf(kind), Map.of("capability", "generated.action.x"));
    }
}
