package com.finalexec.db;

import com.finalexec.config.ModelHolder;
import com.finalexec.config.NpdevRuntimeModeConfig;
import com.finalexec.live.LiveChangeHub;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.concepts.ConceptGatewaySemanticException;
import com.npdev.kernel.ports.ConceptStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The same cases on a database, wired as the app wires it: there, only a transaction undoes the child write a
 * parent's rule refuses, including the write a flow makes with its own SQL.
 */
class JdbcRollupParentInvariantTest extends RollupParentInvariantTest {

    private DataSource database;

    @Override
    ConceptStore newStore(CompiledModel model) throws Exception {
        database = new DriverManagerDataSource(
                "jdbc:h2:mem:rollup-rules-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "sa", "");
        String platform = "tenant_id VARCHAR(120) NOT NULL, row_version BIGINT DEFAULT 0 NOT NULL, PRIMARY KEY (id))";
        try (Connection connection = database.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE requests (id UUID NOT NULL, status VARCHAR(40), total DECIMAL(19,2), "
                    + "line_count INTEGER, " + platform);
            statement.execute("CREATE TABLE lines (id UUID NOT NULL, request_id UUID, amount DECIMAL(19,2), "
                    + platform);
        }
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("transactionManager", new DataSourceTransactionManager(database));
        return new NpdevRuntimeModeConfig().jdbcConceptStore(database, new ModelHolder(model),
                new LiveChangeHub(5, 16, 0, Runnable::run), beans.getBeanProvider(PlatformTransactionManager.class));
    }

    @Test
    void aFlowsOwnSqlWriteIsUndoneToo() {
        String line = UUID.randomUUID().toString();
        JdbcTemplate flow = new JdbcTemplate(new TransactionAwareDataSourceProxy(database));

        assertThrows(ConceptGatewaySemanticException.class,
                () -> store.writeThrough("default", "Line", line, () -> flow.update(
                        "INSERT INTO lines (id, request_id, amount, tenant_id) VALUES (?, ?, ?, ?)",
                        UUID.fromString(line), UUID.fromString("11111111-1111-1111-1111-111111111111"),
                        90000, "default")));

        assertEquals(0, new JdbcTemplate(database).queryForObject(
                "SELECT COUNT(*) FROM lines WHERE id = ?", Integer.class, UUID.fromString(line)));
    }
}
