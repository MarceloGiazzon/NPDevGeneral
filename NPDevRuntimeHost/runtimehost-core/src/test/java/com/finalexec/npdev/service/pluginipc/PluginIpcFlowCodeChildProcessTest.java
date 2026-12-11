package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityErrorKind;
import com.npdev.kernel.CapabilityResult;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S3.2 -- a flow's author class run by a REAL pooled worker JVM (no piped streams, no in-process shortcut): the
 * worker reads {@code flow-code-refs.json} from the classpath, loads the class through the restricted loader by its listed name,
 * hands it a Proxy context, and answers over the real Jackson wire. Host-independent (same as {@code PluginIpcDeadlineTest}).
 * The manifest is the test resource {@code npdev/plugin-runtime/flow-code-refs.json}. Callbacks are covered against a fake host
 * in {@link ManifestDrivenFlowCodeHandlerTest}; the host's own serving of {@code flow-ctx} callbacks is S3.3's test.
 */
class PluginIpcFlowCodeChildProcessTest {

    private static final String CLASSPATH = System.getProperty("java.class.path");

    @Test
    void aFlowClassRunsInARealWorkerAndTheSameWorkerKeepsServingAfterEveryRefusal() throws Exception {
        try (PluginIpcChildProcessPool pool = new PluginIpcChildProcessPool(
                1, 50, Duration.ofMinutes(10), CLASSPATH, PluginProcessResourceLimits.NONE, PluginIpcPoolTimeouts.ofMillis(10_000, 60_000))) {

            CapabilityResult echo = run(pool, "generated.action.fixtureEchoSnapshot");
            CapabilityResult wire = run(pool, "generated.action.fixtureWireTypes");
            CapabilityResult unknown = run(pool, "generated.action.notInTheManifest");
            CapabilityResult thrown = run(pool, "generated.action.fixtureThrows");
            CapabilityResult echoAgain = run(pool, "generated.action.fixtureEchoSnapshot");

            assertTrue(echo.ok(), String.valueOf(echo));
            assertEquals(Map.of("tenantId", "acme", "actorId", "user-1"), echo.value());

            assertTrue(wire.ok(), String.valueOf(wire));
            Map<?, ?> wireValue = assertInstanceOf(Map.class, wire.value());
            assertEquals("2026-12-10T10:15:30Z", wireValue.get("at"));
            assertEquals("2026-12-10T10:15:30", wireValue.get("localAt"));
            assertEquals(List.of("a", "b"), wireValue.get("tags"));
            assertEquals("x", wireValue.get("maybe"));
            assertNull(wireValue.get("none"));

            assertFalse(unknown.ok());
            assertEquals(ManifestDrivenFlowCodeHandler.REF_NOT_FOUND, unknown.error().code(), String.valueOf(unknown));

            assertFalse(thrown.ok());
            assertEquals(ManifestDrivenFlowCodeHandler.FAILED, thrown.error().code(), String.valueOf(thrown));
            assertEquals("boom", thrown.error().message());
            assertEquals(CapabilityErrorKind.PERMANENT, thrown.error().kind());

            assertTrue(echoAgain.ok(), "a refusal and an author exception are results: the worker must still serve: " + echoAgain);
            assertEquals(echo.value(), echoAgain.value());
        }
    }

    private static CapabilityResult run(PluginIpcChildProcessPool pool, String capability) throws InterruptedException {
        CapabilityCall call = new CapabilityCall(capability, "generatedAction", ManifestDrivenFlowCodeHandler.ADAPTER_ID, "execute",
                List.of(Map.of("tenantId", "acme", "actorId", "user-1")));
        return pool.invoke(PluginIpcDeadlineTest.hostSession(new PluginIpcDeadlineTest.InMemoryAuditLogStore()),
                PluginIpcDeadlineTest.contribution(), call, Map.of(), ManifestDrivenFlowCodeHandler.class.getName());
    }
}
