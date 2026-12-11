package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.CapabilityResult;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S3.3 -- a sandboxed flow's host session serves exactly ONE callback capability and nothing else: a callback to any
 * other capability (here the audit log, which a plugin session would allow) is refused without ever reaching the flow's
 * dispatcher or any plugin policy. The same worker class run under a plugin session is the positive control: it succeeds, so
 * the refusal is the session's doing and not a broken fixture. Real child JVMs; host-independent.
 */
class PluginIpcHostSessionFlowOnlyTest {

    private static final String CLASSPATH = System.getProperty("java.class.path");

    @Test
    void aFlowSessionRefusesACallbackToAnyOtherCapabilityAndNeverCallsItsDispatcher() throws Exception {
        AtomicInteger dispatched = new AtomicInteger();
        PluginIpcHostSession flowSession = PluginIpcHostSession.forFlowCode("flow-ctx", call -> {
            dispatched.incrementAndGet();
            return CapabilityResult.success(null);
        });

        try (PluginIpcChildProcess child = PluginIpcChildProcess.start(
                AuditLogEchoPluginHandler.class.getName(), CLASSPATH, PluginProcessResourceLimits.NONE)) {
            CapabilityResult result = child.invoke(flowSession, PluginIpcDeadlineTest.contribution(),
                    PluginIpcDeadlineTest.appendCall(), java.util.Map.of(), null, Duration.ofSeconds(60));

            assertFalse(result.ok(), String.valueOf(result));
            assertEquals("PLUGIN_IPC_CALLBACK_NOT_ALLOWED", result.error().code());
            assertTrue(result.error().message().contains("flow-ctx"), result.error().message());
            assertEquals(0, dispatched.get(), "a refused callback must never reach the flow's dispatcher");
        }
    }

    @Test
    void positiveControlTheSameWorkerUnderAPluginSessionIsServedItsCallback() throws Exception {
        PluginIpcDeadlineTest.InMemoryAuditLogStore store = new PluginIpcDeadlineTest.InMemoryAuditLogStore();

        try (PluginIpcChildProcess child = PluginIpcChildProcess.start(
                AuditLogEchoPluginHandler.class.getName(), CLASSPATH, PluginProcessResourceLimits.NONE)) {
            CapabilityResult result = child.invoke(PluginIpcDeadlineTest.hostSession(store), PluginIpcDeadlineTest.contribution(),
                    PluginIpcDeadlineTest.appendCall(), java.util.Map.of(), null, Duration.ofSeconds(60));

            assertTrue(result.ok(), String.valueOf(result));
        }
    }

    @Test
    void aFlowSessionNeedsTheCapabilityItServesAndADispatcher() {
        assertThrows(IllegalArgumentException.class, () -> PluginIpcHostSession.forFlowCode(" ", call -> null));
        assertThrows(IllegalArgumentException.class, () -> PluginIpcHostSession.forFlowCode(null, call -> null));
        assertThrows(NullPointerException.class, () -> PluginIpcHostSession.forFlowCode("flow-ctx", null));
    }
}
