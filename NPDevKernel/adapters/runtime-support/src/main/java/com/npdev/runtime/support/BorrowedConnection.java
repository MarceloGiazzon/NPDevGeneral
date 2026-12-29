package com.npdev.runtime.support;

import org.springframework.jdbc.datasource.DataSourceUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * The connection of the caller's transaction when there is one, else one of its own. A create or update asks who the
 * caller is, and writes its links, while it already holds a connection: taking a second one there let as many
 * simultaneous writes as the pool is large wait on one another until the pool timeout.
 */
record BorrowedConnection(Connection connection, DataSource dataSource) implements AutoCloseable {

    static BorrowedConnection from(DataSource dataSource) throws SQLException {
        return new BorrowedConnection(DataSourceUtils.doGetConnection(dataSource), dataSource);
    }

    boolean inTransaction() {
        return DataSourceUtils.isConnectionTransactional(connection, dataSource);
    }

    @Override
    public void close() {
        DataSourceUtils.releaseConnection(connection, dataSource);
    }
}
