package com.finalexec.db;

import com.finalexec.config.SpringTransactionRunner;
import com.npdev.kernel.ports.TransactionRunner;
import com.npdev.kernel.storage.sql.H2Dialect;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * B35: {@link JdbcSequenceAllocator#holdUntilCommit} is what makes a {@code conflicts()} check and its write one step:
 * the second transaction waits for the first to commit, then sees the row it wrote.
 */
class JdbcSequenceAllocatorHoldTest {

    private static final String KEY = "npdev-rule-lock|tenant-a|visit";

    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private JdbcSequenceAllocator allocator;
    private TransactionRunner transactions;

    @BeforeEach
    void setUp() {
        dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:holduntilcommit" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE npdev_sequence_counter (scope_key VARCHAR(255) PRIMARY KEY, "
                + "current_value BIGINT NOT NULL, created_at TIMESTAMP NOT NULL)");
        jdbc.execute("CREATE TABLE bookings (who VARCHAR(64))");
        allocator = new JdbcSequenceAllocator(dataSource, H2Dialect.INSTANCE);
        transactions = new SpringTransactionRunner(new DataSourceTransactionManager(dataSource));
    }

    @Test
    void theSecondWriterWaitsForTheFirstToCommitAndThenSeesItsRow() throws Exception {
        CountDownLatch firstHolds = new CountDownLatch(1);
        CompletableFuture<Void> first = CompletableFuture.runAsync(() -> transactions.runInTransaction(() -> {
            allocator.holdUntilCommit(KEY);
            jdbc.update("INSERT INTO bookings VALUES ('ana')");
            firstHolds.countDown();
            sleep(500);
            return null;
        }));
        firstHolds.await(10, TimeUnit.SECONDS);

        int seenBySecond = transactions.runInTransaction(() -> {
            allocator.holdUntilCommit(KEY);
            // Held twice by one transaction (a second row of the same concept): it must not wait on itself.
            allocator.holdUntilCommit(KEY);
            return jdbc.queryForObject("SELECT COUNT(*) FROM bookings", Integer.class);
        });

        first.get(10, TimeUnit.SECONDS);
        assertEquals(1, seenBySecond);
    }

    @Test
    void nothingIsHeldOutsideATransaction() {
        assertFalse(allocator.holdUntilCommit(KEY), "autocommit releases the row lock at once");
    }

    /**
     * A write seeds while it holds a main-pool connection, so the seed comes from the side data source; and a
     * transaction that allocates twice must not seed again, on a second connection, the row it has locked.
     */
    @Test
    void theRowIsSeededFromTheSideDataSourceAndOnce() {
        AtomicInteger seeds = new AtomicInteger();
        DataSource side = new DelegatingDataSource(dataSource) {
            @Override
            public Connection getConnection() throws SQLException {
                seeds.incrementAndGet();
                return super.getConnection();
            }
        };
        JdbcSequenceAllocator numbered = new JdbcSequenceAllocator(dataSource, side, H2Dialect.INSTANCE);

        transactions.runInTransaction(() -> {
            assertEquals(1L, numbered.allocateNext("orders"));
            assertEquals(2L, numbered.allocateNext("orders"));
            return null;
        });
        assertEquals(1, seeds.get());

        jdbc.execute("DELETE FROM npdev_sequence_counter");
        assertEquals(1L, numbered.allocateNext("orders"), "an emptied table is seeded again");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
