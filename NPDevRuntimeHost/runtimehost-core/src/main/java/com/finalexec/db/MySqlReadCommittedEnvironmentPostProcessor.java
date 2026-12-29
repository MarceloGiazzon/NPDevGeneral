package com.finalexec.db;

import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Runs MySQL and MariaDB transactions at READ COMMITTED, which is what PostgreSQL, SQL Server and H2 already do.
 *
 * <p>Their own default is REPEATABLE READ: a transaction that waited for a write lock still reads the snapshot it
 * took before the wait, so a check that locks and then reads (conflicts(), and the other rules that hold writes
 * until commit) let two simultaneous bookings through, and concurrent inserts into one table deadlocked.
 *
 * <p>The setting is added with the lowest precedence, so an operator's own
 * {@code spring.datasource.hikari.transaction-isolation} still wins. Registered in {@code META-INF/spring.factories}
 * with no order, so it runs after the config files that name the database URL have been read.
 */
public class MySqlReadCommittedEnvironmentPostProcessor implements EnvironmentPostProcessor {

    static final String PROPERTY = "spring.datasource.hikari.transaction-isolation";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String url = environment.getProperty("spring.datasource.url", "");
        if (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:")) {
            environment.getPropertySources().addLast(new MapPropertySource(
                    "npdevMySqlReadCommitted", Map.of(PROPERTY, "TRANSACTION_READ_COMMITTED")));
        }
    }
}
