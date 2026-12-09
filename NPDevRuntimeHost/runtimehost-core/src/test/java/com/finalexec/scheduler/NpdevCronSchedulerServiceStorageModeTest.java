package com.finalexec.scheduler;

import com.finalexec.config.ModelHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;

import javax.sql.DataSource;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * REG-378: cron fire claiming needs the durable {@code npdev_cron_fire_claim} table, which exists only when the host
 * runs a JDBC storage mode AND a DataSource exists. The step0/trial sandbox gives an InMemory-engine app a DataSource
 * over an EMPTY H2 (no internal tables), so a claim store built from the DataSource alone made every scheduled fire
 * fail and no scheduled flow ever ran. The mode is read the way REG-374 reads it: {@code npdev.storage.mode}, trimmed,
 * case-insensitive. The DataSource stub fails on ANY call, and constructing the claim store must not touch it.
 */
class NpdevCronSchedulerServiceStorageModeTest {

    private final AtomicInteger dataSourceCalls = new AtomicInteger();
    private DataSource throwingDataSource;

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

    @Test
    void anInMemoryModeWithADataSourceHasNoClaimStore() throws Exception {
        NpdevCronSchedulerService service = service(providerOf(throwingDataSource), "in-memory");
        assertNull(claimStore(service), "the step0/trial shape (REG-378): a DataSource exists but has no claim table");
        assertEquals(0, dataSourceCalls.get());
    }

    @Test
    void theModeIsComparedTrimmedAndCaseInsensitively() throws Exception {
        assertNull(claimStore(service(providerOf(throwingDataSource), "  In-Memory ")));
        assertNull(claimStore(service(providerOf(throwingDataSource), "IN-MEMORY")));
        assertEquals(0, dataSourceCalls.get());
    }

    @Test
    void positiveControlAJdbcModeWithADataSourceHasAClaimStore() throws Exception {
        for (String mode : new String[] {"jdbc", "postgres", "h2", " JDBC "}) {
            Object store = claimStore(service(providerOf(throwingDataSource), mode));
            assertNotNull(store, "mode '" + mode + "' with a DataSource must keep the multi-instance fire claim");
            assertInstanceOf(CronFireClaimStore.class, store);
        }
        assertEquals(0, dataSourceCalls.get(), "constructing the claim store does not touch the DataSource");
    }

    @Test
    void noDataSourceMeansNoClaimStoreWhateverTheMode() throws Exception {
        assertNull(claimStore(service(providerOf(null), "jdbc")));
        assertNull(claimStore(service(providerOf(null), "in-memory")));
        assertNull(claimStore(service(providerOf(null), null)));
        assertNull(claimStore(service(null, "jdbc")), "no provider at all behaves like no DataSource");
    }

    @Test
    void theFiveArgConstructorWithAnUnknownModeKeepsTheDataSourceOnlyBehaviour() throws Exception {
        NpdevCronSchedulerService service = new NpdevCronSchedulerService(
                new ModelHolder(), null, new ScheduleOutcomeTracker(), 2, providerOf(throwingDataSource));
        assertInstanceOf(CronFireClaimStore.class, claimStore(service));
        assertNull(claimStore(new NpdevCronSchedulerService(
                new ModelHolder(), null, new ScheduleOutcomeTracker(), 2, providerOf(null))));
        // An explicitly null mode on the full constructor is the same "mode unknown" answer.
        assertInstanceOf(CronFireClaimStore.class, claimStore(service(providerOf(throwingDataSource), null)));
        assertEquals(0, dataSourceCalls.get());
    }

    private static NpdevCronSchedulerService service(ObjectProvider<DataSource> dataSource, String storageMode) {
        return new NpdevCronSchedulerService(
                new ModelHolder(), null, new ScheduleOutcomeTracker(), 2, dataSource, storageMode);
    }

    private static Object claimStore(NpdevCronSchedulerService service) throws Exception {
        Field field = NpdevCronSchedulerService.class.getDeclaredField("claimStore");
        field.setAccessible(true);
        return field.get(service);
    }

    /** An ObjectProvider that resolves to {@code dataSource} (or to nothing when it is null). */
    private static ObjectProvider<DataSource> providerOf(DataSource dataSource) {
        return new ObjectProvider<>() {
            @Override
            public DataSource getObject(Object... args) throws BeansException {
                return getObject();
            }

            @Override
            public DataSource getObject() throws BeansException {
                if (dataSource == null) {
                    throw new org.springframework.beans.factory.NoSuchBeanDefinitionException(DataSource.class);
                }
                return dataSource;
            }

            @Override
            public DataSource getIfAvailable() throws BeansException {
                return dataSource;
            }

            @Override
            public DataSource getIfUnique() throws BeansException {
                return dataSource;
            }
        };
    }
}
