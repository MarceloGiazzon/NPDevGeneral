package com.finalexec.npdev.service.pluginipc;

import com.finalexec.npdev.service.pluginipc.FlowContextCallbackHandlerTest.RecordingBridge;
import com.npdev.kernel.CapabilityErrorKind;
import com.npdev.kernel.CapabilityResult;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S3.3 -- {@link FlowCodeHost} against REAL pooled worker JVMs: a flow saves through the host, and the workers die or
 * run away at the moments that matter (before the first save, after one). What is asserted is what the host reports AND how many
 * saves actually reached the host's own bridge -- the number the retry decision rests on. Every "not retried" outcome has its
 * "retry is safe" counterpart one fixture away, so neither can pass for the wrong reason. The manifest is the test resource
 * {@code npdev/plugin-runtime/flow-code-refs.json}. Host-independent.
 */
class FlowCodeHostTest {

    private static final String CLASSPATH = System.getProperty("java.class.path");
    private static final Set<String> PRODUCTS = Set.of("Produto");

    @Test
    void aFlowSavesThroughTheHostAndSeesTheStoredRowAsPlainJson() throws Exception {
        RecordingBridge bridge = new RecordingBridge();
        bridge.rowsToReturn = List.of(Map.of("id", "p-1", "validFrom", LocalDate.of(2026, 12, 10)));
        try (PluginIpcChildProcessPool pool = pool(60_000)) {

            CapabilityResult result = new FlowCodeHost(pool, FlowCodeHostSettings.defaults())
                    .run("generated.action.fixtureSaveProduct", bridge, PRODUCTS);

            assertTrue(result.ok(), String.valueOf(result));
            Map<?, ?> value = assertInstanceOf(Map.class, result.value());
            assertEquals(1, value.get("createdCount"));
            assertEquals("user-1", value.get("actorId"), "the actor is the bridge's, sent as a snapshot");
            Map<?, ?> row = (Map<?, ?>) ((List<?>) value.get("produtos")).get(0);
            assertEquals("2026-12-10", row.get("validFrom"));
            assertEquals(1, bridge.saves.size());
            assertEquals("Produto", bridge.saves.get(0).concept());
            assertEquals(List.of(Map.of("id", "p-1", "nome", "Caneta")), bridge.saves.get(0).records());
        }
    }

    @Test
    void theConceptAllowlistServesInWarnModeAndRefusesBeforeTheBridgeInEnforceMode() throws Exception {
        RecordingBridge warnBridge = new RecordingBridge();
        RecordingBridge enforceBridge = new RecordingBridge();
        try (PluginIpcChildProcessPool pool = pool(60_000)) {
            CapabilityResult warn = new FlowCodeHost(pool,
                    new FlowCodeHostSettings(100, FlowCodeHostSettings.ConceptAllowlistMode.WARN))
                    .run("generated.action.fixtureSaveProduct", warnBridge, Set.of("Pedido"));
            CapabilityResult enforce = new FlowCodeHost(pool,
                    new FlowCodeHostSettings(100, FlowCodeHostSettings.ConceptAllowlistMode.ENFORCE))
                    .run("generated.action.fixtureSaveProduct", enforceBridge, Set.of("Pedido"));

            assertTrue(warn.ok(), String.valueOf(warn));
            assertEquals(1, warnBridge.saves.size());
            assertFalse(enforce.ok());
            assertEquals(ManifestDrivenFlowCodeHandler.FAILED, enforce.error().code(), String.valueOf(enforce));
            assertTrue(enforce.error().message().contains(FlowContextCallbackHandler.CONCEPT_NOT_ALLOWED), enforce.error().message());
            assertTrue(enforceBridge.saves.isEmpty());
            assertNull(enforce.error().details().get("partialEffects"), "nothing was written, so nothing is partial");
        }
    }

    @Test
    void aWorkerThatDiesBeforeAnySaveIsRetrySafeAndThePoolServesTheNextCall() throws Exception {
        RecordingBridge bridge = new RecordingBridge();
        try (PluginIpcChildProcessPool pool = pool(60_000)) {
            FlowCodeHost host = new FlowCodeHost(pool, FlowCodeHostSettings.defaults());

            CapabilityResult died = host.run("generated.action.fixtureExitBeforeSave", bridge, PRODUCTS);
            CapabilityResult next = host.run("generated.action.fixtureSaveProduct", bridge, PRODUCTS);

            assertFalse(died.ok());
            assertTrue(died.error().code().startsWith("PLUGIN_"), String.valueOf(died));
            assertEquals(CapabilityErrorKind.TRANSIENT, died.error().kind(), "nothing was written: a retry is safe");
            assertEquals(true, died.error().details().get("retrySafe"));
            assertEquals(0, died.error().details().get("effectCallbacks"));
            assertTrue(next.ok(), "the replacement worker must serve the next call: " + next);
            assertEquals(1, bridge.saves.size(), "only the second call saved");
        }
    }

    @Test
    void aWorkerThatDiesAfterASaveIsPermanentAndNeverRetriedBecauseARetryCouldWriteTwice() throws Exception {
        RecordingBridge bridge = new RecordingBridge();
        try (PluginIpcChildProcessPool pool = pool(60_000)) {

            CapabilityResult died = new FlowCodeHost(pool, FlowCodeHostSettings.defaults())
                    .run("generated.action.fixtureSaveThenExit", bridge, PRODUCTS);

            assertFalse(died.ok());
            assertEquals(1, bridge.saves.size(), "the save really reached the host before the worker died");
            assertEquals(CapabilityErrorKind.PERMANENT, died.error().kind(), String.valueOf(died));
            assertNotEquals(CapabilityErrorKind.TRANSIENT, died.error().kind());
            assertNotEquals(CapabilityErrorKind.TIMEOUT, died.error().kind());
            assertEquals(true, died.error().details().get("partialEffects"));
            assertEquals(1, died.error().details().get("effectCallbacks"));
            assertTrue(died.error().message().contains("NOT retried"), died.error().message());
        }
    }

    @Test
    void aRunawayBeforeAnySaveStaysATimeoutTheKernelMayRetryButAfterASaveItIsPermanent() throws Exception {
        RecordingBridge beforeBridge = new RecordingBridge();
        RecordingBridge afterBridge = new RecordingBridge();
        // One pool per scenario, each answering on its constructor-started worker. The pool replaces a killed worker with a cold
        // JVM, and a cold start plus the author class's first load plus one callback does not fit in a tight deadline on a loaded
        // machine -- the second scenario would then time out BEFORE its save and be (correctly) reported retry-safe.
        CapabilityResult before;
        try (PluginIpcChildProcessPool pool = pool(4_000)) {
            before = new FlowCodeHost(pool, FlowCodeHostSettings.defaults())
                    .run("generated.action.fixtureLoopBeforeSave", beforeBridge, PRODUCTS);
        }
        CapabilityResult after;
        try (PluginIpcChildProcessPool pool = pool(4_000)) {
            after = new FlowCodeHost(pool, FlowCodeHostSettings.defaults())
                    .run("generated.action.fixtureSaveThenLoop", afterBridge, PRODUCTS);
        }

        assertEquals(PluginIpcChildProcess.TIMEOUT_CODE, before.error().code(), String.valueOf(before));
        assertEquals(CapabilityErrorKind.TIMEOUT, before.error().kind());
        assertTrue(beforeBridge.saves.isEmpty());

        assertEquals(PluginIpcChildProcess.TIMEOUT_CODE, after.error().code(), "the cause code is kept: " + after);
        assertEquals(CapabilityErrorKind.PERMANENT, after.error().kind(), "a TIMEOUT after a save must not be retried");
        assertEquals(true, after.error().details().get("partialEffects"));
        assertEquals(1, afterBridge.saves.size());
    }

    @Test
    void anAuthorExceptionAfterASaveStaysTheAuthorsFailureButSaysDataWasWritten() throws Exception {
        RecordingBridge bridge = new RecordingBridge();
        try (PluginIpcChildProcessPool pool = pool(60_000)) {

            CapabilityResult result = new FlowCodeHost(pool, FlowCodeHostSettings.defaults())
                    .run("generated.action.fixtureSaveThenThrow", bridge, PRODUCTS);

            assertEquals(ManifestDrivenFlowCodeHandler.FAILED, result.error().code(), String.valueOf(result));
            assertEquals("after the save", result.error().message(), "the author's own message is not rewritten");
            assertEquals(CapabilityErrorKind.PERMANENT, result.error().kind());
            assertEquals(true, result.error().details().get("partialEffects"));
            assertEquals(1, result.error().details().get("effectCallbacks"));
            assertEquals(1, bridge.saves.size());
        }
    }

    private static PluginIpcChildProcessPool pool(long invokeTimeoutMs) throws Exception {
        return new PluginIpcChildProcessPool(
                1, 50, Duration.ofMinutes(10), CLASSPATH, PluginProcessResourceLimits.NONE,
                PluginIpcPoolTimeouts.ofMillis(invokeTimeoutMs, 60_000));
    }
}
