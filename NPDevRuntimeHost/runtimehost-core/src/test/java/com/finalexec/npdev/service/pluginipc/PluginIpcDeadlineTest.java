package com.finalexec.npdev.service.pluginipc;

import com.finalexec.npdev.model.RuntimePluginManifest;
import com.finalexec.npdev.service.PluginExecutionPolicyEvaluator;
import com.finalexec.npdev.service.RuntimePluginAdapterRegistry;
import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityErrorKind;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.audit.AuditRecord;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.AuditQuery;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Rung 4 / S3.0 -- what the plugin worker pool guarantees about time, with REAL child JVMs (no stubs): a runaway plugin is
 * killed at its hard deadline, the pool replaces the worker and serves the next call, a caller never queues without bound
 * for a worker, and a worker that sends an absurd frame is killed instead of exhausting the host's memory. Every refusal has
 * a positive control (the same path with a well-behaved plugin succeeds), so none passes for the wrong reason. Host-independent:
 * runs the same on Windows, Linux and macOS.
 */
class PluginIpcDeadlineTest {

    private static final String CLASSPATH = System.getProperty("java.class.path");

    @Test
    void aRunawayChildIsKilledAtItsDeadlineAndTheCallFailsWithTimeout() throws Exception {
        try (PluginIpcChildProcess child = PluginIpcChildProcess.start(
                SleepForeverPluginHandler.class.getName(), CLASSPATH, PluginProcessResourceLimits.NONE)) {
            long startedAt = System.nanoTime();

            CapabilityResult result = child.invoke(
                    hostSession(new InMemoryAuditLogStore()), contribution(), appendCall(), Map.of(), null, Duration.ofMillis(2000));

            assertFalse(result.ok());
            assertEquals(PluginIpcChildProcess.TIMEOUT_CODE, result.error().code(), String.valueOf(result));
            assertEquals(CapabilityErrorKind.TIMEOUT, result.error().kind());
            assertTrue(elapsedMillis(startedAt) < 30_000, "the call must end at the deadline, not hang: " + elapsedMillis(startedAt));
            assertFalse(child.isAlive(), "the runaway worker must be dead");
        }
    }

    @Test
    void positiveControlAWellBehavedChildCompletesAndSurvivesTheSameDeadline() throws Exception {
        InMemoryAuditLogStore store = new InMemoryAuditLogStore();
        try (PluginIpcChildProcess child = PluginIpcChildProcess.start(
                AuditLogEchoPluginHandler.class.getName(), CLASSPATH, PluginProcessResourceLimits.NONE)) {

            CapabilityResult result = child.invoke(
                    hostSession(store), contribution(), appendCall(), Map.of(), null, Duration.ofSeconds(30));

            assertTrue(result.ok(), String.valueOf(result));
            assertEquals(1, store.records.size());
        }
    }

    @Test
    void thePoolReplacesAKilledWorkerAndServesTheNextCall() throws Exception {
        try (PluginIpcChildProcessPool pool = new PluginIpcChildProcessPool(
                1, 50, Duration.ofMinutes(10), CLASSPATH, PluginProcessResourceLimits.NONE, PluginIpcPoolTimeouts.ofMillis(2000, 30_000))) {
            InMemoryAuditLogStore store = new InMemoryAuditLogStore();

            CapabilityResult runaway = pool.invoke(hostSession(store), contribution(), appendCall(), Map.of(),
                    SleepForeverPluginHandler.class.getName());
            CapabilityResult next = pool.invoke(hostSession(store), contribution(), appendCall(), Map.of(),
                    AuditLogEchoPluginHandler.class.getName());

            assertEquals(PluginIpcChildProcess.TIMEOUT_CODE, runaway.error().code(), String.valueOf(runaway));
            assertTrue(next.ok(), "the call after the kill must run on a replacement worker: " + next);
        }
    }

    @Test
    void aCallerWaitsOnlyAsLongAsTheAcquireTimeoutForAWorker() throws Exception {
        ExecutorService background = Executors.newSingleThreadExecutor();
        try (PluginIpcChildProcessPool pool = new PluginIpcChildProcessPool(
                1, 50, Duration.ofMinutes(10), CLASSPATH, PluginProcessResourceLimits.NONE, PluginIpcPoolTimeouts.ofMillis(8000, 400))) {
            InMemoryAuditLogStore store = new InMemoryAuditLogStore();
            Future<CapabilityResult> holder = background.submit(() -> pool.invoke(hostSession(store), contribution(),
                    appendCall(), Map.of(), SleepForeverPluginHandler.class.getName()));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (pool.idleWorkerCount() != 0) {
                if (System.nanoTime() > deadline) {
                    fail("the runaway call never checked the only worker out");
                }
                Thread.sleep(20);
            }
            long startedAt = System.nanoTime();

            CapabilityResult exhausted = pool.invoke(hostSession(store), contribution(), appendCall(), Map.of(),
                    AuditLogEchoPluginHandler.class.getName());

            assertEquals(PluginIpcChildProcessPool.POOL_EXHAUSTED_CODE, exhausted.error().code(), String.valueOf(exhausted));
            assertEquals(CapabilityErrorKind.TRANSIENT, exhausted.error().kind(), "nothing ran, so a retry is safe");
            assertTrue(elapsedMillis(startedAt) < 5000, "must fail at the acquire timeout, took " + elapsedMillis(startedAt));
            assertEquals(PluginIpcChildProcess.TIMEOUT_CODE, holder.get(30, TimeUnit.SECONDS).error().code());
        } finally {
            background.shutdownNow();
        }
    }

    @Test
    void aWorkerThatSendsAnAbsurdFrameIsKilledAtOnceAndReplaced() throws Exception {
        try (PluginIpcChildProcessPool pool = new PluginIpcChildProcessPool(
                1, 50, Duration.ofMinutes(10), CLASSPATH, PluginProcessResourceLimits.NONE, PluginIpcPoolTimeouts.ofMillis(60_000, 30_000))) {
            InMemoryAuditLogStore store = new InMemoryAuditLogStore();
            long startedAt = System.nanoTime();

            CapabilityResult hostile = pool.invoke(hostSession(store), contribution(), appendCall(), Map.of(),
                    HostileFramePluginHandler.class.getName());
            long tookMillis = elapsedMillis(startedAt);
            CapabilityResult next = pool.invoke(hostSession(store), contribution(), appendCall(), Map.of(),
                    AuditLogEchoPluginHandler.class.getName());

            assertEquals(PluginIpcFrameTooLargeException.CODE, hostile.error().code(), String.valueOf(hostile));
            assertTrue(tookMillis < 30_000, "refused at the header, not at the 60 s deadline: " + tookMillis);
            assertTrue(next.ok(), "the worker that spoke out of step must not be reused: " + next);
        }
    }

    private static long elapsedMillis(long startedAtNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
    }

    static CapabilityCall appendCall() {
        return new CapabilityCall(
                "auditLog", "AuditLogCapability", "auditlog-inproc", "append",
                List.of(Map.of(
                        "tenantId", "acme", "actorId", "user-1", "action", "LOGIN",
                        "resourceType", "Session", "resourceId", "s-1", "outcome", "SUCCESS"
                ))
        );
    }

    static PluginIpcHostSession hostSession(AuditLogStore store) {
        return new PluginIpcHostSession(
                registry(), new PluginExecutionPolicyEvaluator(null, "dev", "", "", "", ""),
                call -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> fields = (Map<String, Object>) call.input();
                    AuditRecord record = AuditRecord.create(
                            (String) fields.get("tenantId"), (String) fields.get("actorId"), Set.of("USER"),
                            (String) fields.get("action"), (String) fields.get("resourceType"),
                            (String) fields.get("resourceId"), (String) fields.get("outcome"),
                            null, Map.of(), Map.of());
                    store.append(record);
                    return CapabilityResult.success(Map.of("auditId", record.auditId()));
                });
    }

    static RuntimePluginAdapterRegistry.RegisteredAdapterContribution contribution() {
        return new RuntimePluginAdapterRegistry.RegisteredAdapterContribution(
                "auditlog-plugin", "1.0.0", "auditLog", "append", "auditlog-inproc",
                "auditLog.append", "class", "com.example.AuditLogHandler"
        );
    }

    private static RuntimePluginAdapterRegistry registry() {
        RuntimePluginManifest manifest = new RuntimePluginManifest(
                "test-manifest.json", "1",
                List.of(new RuntimePluginManifest.PluginContribution(
                        "auditlog-plugin", "Audit Log Plugin", "1.0.0", true,
                        List.of(new RuntimePluginManifest.AdapterContribution(
                                "auditLog", "append", "auditlog-inproc", "auditLog.append",
                                new RuntimePluginManifest.ImplementationRef("class", "com.example.AuditLogHandler")
                        ))
                ))
        );
        return new RuntimePluginAdapterRegistry(manifest);
    }

    static final class InMemoryAuditLogStore implements AuditLogStore {
        private final List<AuditRecord> records = new CopyOnWriteArrayList<>();

        @Override
        public void append(AuditRecord record) {
            records.add(record);
        }

        @Override
        public List<AuditRecord> search(AuditQuery query) {
            return List.copyOf(records);
        }
    }
}
