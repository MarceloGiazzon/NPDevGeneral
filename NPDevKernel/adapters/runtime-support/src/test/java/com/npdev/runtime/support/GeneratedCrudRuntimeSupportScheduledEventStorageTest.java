package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.events.EventEnvelope;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.InvariantEngine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-378: the durable {@code npdev_scheduled_event} table exists only when the host runs a JDBC storage mode AND a
 * DataSource exists. The step0/trial sandbox gives an InMemory-engine app a DataSource over an EMPTY H2 (no internal
 * tables), so "DataSource present" alone made every delayed {@code scheduleEvent} step fail and made the drain poll a
 * missing table. The single predicate is {@link GeneratedCrudRuntimeSupport#usesScheduledEventTable()}; with the host
 * flag {@code withInMemoryStorage(true)} the schedule must be the in-memory daemon-timer one and must never touch the
 * DataSource. The DataSource stub here fails with an {@link AssertionError} on ANY call, so a regression to the
 * "DataSource present" test cannot hide behind a swallowed exception.
 */
class GeneratedCrudRuntimeSupportScheduledEventStorageTest {

    private final AtomicInteger dataSourceCalls = new AtomicInteger();
    private DataSource throwingDataSource;
    private GeneratedCrudRuntimeSupport scheduledSupport;

    @BeforeEach
    void setUp() {
        throwingDataSource = (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "throwing DataSource";
                    default -> {
                        dataSourceCalls.incrementAndGet();
                        throw new AssertionError("the DataSource must not be touched: " + method.getName());
                    }
                });
    }

    @AfterEach
    void stopInMemoryTimer() throws Exception {
        // The in-memory schedule keeps a daemon single-thread timer; stop it so nothing outlives the test.
        if (scheduledSupport == null) {
            return;
        }
        Field field = GeneratedCrudRuntimeSupport.class.getDeclaredField("inMemoryScheduler");
        field.setAccessible(true);
        ScheduledExecutorService timer = (ScheduledExecutorService) field.get(scheduledSupport);
        if (timer != null) {
            timer.shutdownNow();
        }
    }

    @Test
    void theScheduledEventTableIsUsedOnlyForAJdbcModeWithADataSource() {
        assertTrue(support(throwingDataSource, false).usesScheduledEventTable(),
                "JDBC mode WITH a DataSource: the durable table is the schedule");
        assertFalse(support(throwingDataSource, true).usesScheduledEventTable(),
                "in-memory mode WITH a DataSource (the step0/trial shape, REG-378): the empty H2 has no table");
        assertFalse(support(null, false).usesScheduledEventTable(), "no DataSource: no table");
        assertFalse(support(null, true).usesScheduledEventTable(), "no DataSource and in-memory mode: no table");
        assertEquals(0, dataSourceCalls.get(), "evaluating the predicate never touches the DataSource");
    }

    @Test
    void anInMemoryModeWithADataSourceSchedulesInMemoryWithoutTouchingTheDataSource() {
        scheduledSupport = support(throwingDataSource, true);
        EventEnvelope envelope = EventEnvelope.create(
                "ReminderDue", Map.of("orderId", "ord-1"), "corr-378", "exec-378", "PlaceWidgetOrder", 2,
                "tenant-a", null);

        long oneHourFromNow = System.currentTimeMillis() + 3_600_000L;
        assertTrue(scheduledSupport.scheduleDeferredFlowEvent(envelope, oneHourFromNow),
                "a delayed scheduleEvent step must succeed in an in-memory app that has a DataSource");
        assertTrue(scheduledSupport.scheduleDeferredFlowEvent(envelope, oneHourFromNow),
                "re-scheduling the same (flow, step, execution, correlation, event) is a no-op while pending");

        assertTrue(scheduledSupport.listScheduledEvents(10, 0).isEmpty(),
                "there is no durable table to list in an in-memory app");
        Map<String, Object> drained = scheduledSupport.processDueScheduledEvents(Boolean.FALSE, 10);
        assertEquals("scheduler_unavailable", drained.get("status"),
                "the drain reports the table is unavailable instead of polling a missing table");
        assertEquals(0, drained.get("scanned"));
        assertEquals(0, drained.get("processed"));
        assertEquals(0, dataSourceCalls.get(), "no schedule operation of an in-memory app may touch the DataSource");
    }

    @Test
    void positiveControlAJdbcModeWithADataSourceHeadsForTheDurableTable() {
        // The predicate only: the DB paths are not called, so the throwing stub stays untouched. The first test's
        // in-memory answers are therefore caused by the flag, not by anything else about the construction.
        GeneratedCrudRuntimeSupport jdbcApp = support(throwingDataSource, false);
        assertTrue(jdbcApp.usesScheduledEventTable());
        assertEquals(0, dataSourceCalls.get());
        assertNull(inMemorySchedulerOf(jdbcApp), "no in-memory timer is created for a durable-table app");
    }

    private static GeneratedCrudRuntimeSupport support(DataSource dataSource, boolean inMemoryStorage) {
        return new GeneratedCrudRuntimeSupport(
                () -> new CompiledModel("reg378-scheduled", "1.0.0", "v1", Map.<String, CompiledConcept>of()),
                kernelRunner(), null, null, null, dataSource)
                .withInMemoryStorage(inMemoryStorage);
    }

    private static Object inMemorySchedulerOf(GeneratedCrudRuntimeSupport support) {
        try {
            Field field = GeneratedCrudRuntimeSupport.class.getDeclaredField("inMemoryScheduler");
            field.setAccessible(true);
            return field.get(support);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static KernelRunner kernelRunner() {
        return new KernelRunner((EventBus) event -> {
        }, new InvariantEngine() {
            @Override
            public List<String> evaluate(String entityName, Object payload) {
                return List.of();
            }
        });
    }
}
