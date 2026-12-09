package com.finalexec.config;

import com.finalexec.db.JdbcSequenceAllocator;
import com.npdev.kernel.ports.SequenceAllocator;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-378: which {@link SequenceAllocator} backs {@code nextNumber()} is decided by the host's storage mode,
 * never by the mere presence of a {@link DataSource}. The step0/trial sandbox boots JPA over an EMPTY H2 for an
 * InMemory-engine model, so a DataSource exists while {@code npdev_sequence_counter} does not; choosing the JDBC
 * allocator there made every create of a concept with a {@code nextNumber()} default answer 500
 * ("Failed seeding sequence counter row for scope ...").
 *
 * <p>Pure unit test: the allocator's constructor only null-checks the DataSource, so a stub that fails on any
 * call proves the selection never touches the database.
 */
class NpdevSequenceAllocatorSelectionTest {

    private static final DataSource EMPTY_H2_LIKE = (DataSource) Proxy.newProxyInstance(
            NpdevSequenceAllocatorSelectionTest.class.getClassLoader(),
            new Class<?>[] {DataSource.class},
            (proxy, method, args) -> {
                throw new AssertionError("selecting an allocator must not touch the DataSource: " + method.getName());
            });

    @Test
    void anInMemoryAppWithADataSourceStillAllocatesInMemory() {
        // The REG-378 shape: step0/trial gives an in-memory app a DataSource over an empty H2.
        SequenceAllocator allocator = NpdevCapabilityBindingConfig.sequenceAllocatorFor(EMPTY_H2_LIKE, "in-memory");

        assertFalse(allocator instanceof JdbcSequenceAllocator, "the table does not exist in an InMemory-engine app");
        assertEquals(1L, allocator.allocateNext("orderNumber|dev|2026"));
        assertEquals(2L, allocator.allocateNext("orderNumber|dev|2026"));
    }

    @Test
    void theModeIsComparedTheWayTheCrudSupportComparesIt() {
        assertFalse(NpdevCapabilityBindingConfig.sequenceAllocatorFor(EMPTY_H2_LIKE, "  In-Memory ")
                instanceof JdbcSequenceAllocator);
    }

    @Test
    void aJdbcStorageModeWithADataSourceAllocatesThroughTheDatabase() {
        // Positive control: the fix must not turn the database allocator off for the apps that need it.
        assertTrue(NpdevCapabilityBindingConfig.sequenceAllocatorFor(EMPTY_H2_LIKE, "jdbc")
                instanceof JdbcSequenceAllocator);
    }

    @Test
    void noDataSourceAllocatesInMemoryWhateverTheMode() {
        assertFalse(NpdevCapabilityBindingConfig.sequenceAllocatorFor(null, "jdbc")
                instanceof JdbcSequenceAllocator);
        assertFalse(NpdevCapabilityBindingConfig.sequenceAllocatorFor(null, "in-memory")
                instanceof JdbcSequenceAllocator);
    }
}
