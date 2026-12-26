package com.finalexec.notify.webpush;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** {@link PushSubscriptionStore} over the {@code npdev_push_subscription} internal table. Portable SQL only. */
final class JdbcPushSubscriptionStore implements PushSubscriptionStore {

    private static final String COLUMNS = "subscription_id, tenant_id, actor_id, endpoint_hash, endpoint, p256dh, "
            + "auth, token_version, session_id, key_id, home_path, created_at, last_seen_at";
    private static final String SELECT = "SELECT " + COLUMNS + " FROM npdev_push_subscription WHERE ";

    private final DataSource dataSource;

    JdbcPushSubscriptionStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public Optional<PushSubscription> findByEndpointHash(String endpointHash) {
        return query(SELECT + "endpoint_hash = ?", endpointHash).stream().findFirst();
    }

    @Override
    public Optional<PushSubscription> findById(String id) {
        return query(SELECT + "subscription_id = ?", id).stream().findFirst();
    }

    @Override
    public List<PushSubscription> listByActor(String tenantId, String actorId) {
        return query(SELECT + "tenant_id = ? AND actor_id = ? ORDER BY last_seen_at DESC, subscription_id",
                tenantId, actorId);
    }

    /** Tries of one save: two requests for the same browser at once end with the later one winning. */
    private static final int ATTEMPTS = 5;

    @Override
    public void save(PushSubscription subscription) {
        for (int attempt = 1; ; attempt++) {
            try {
                replace(subscription);
                return;
            } catch (SQLException failed) {
                // 23: the other request's row got there first; 40: the engine picked this one as a deadlock victim
                String state = failed.getSQLState();
                if (attempt == ATTEMPTS || state == null || !(state.startsWith("23") || state.startsWith("40"))) {
                    throw failure("store", failed);
                }
            }
        }
    }

    @Override
    public void delete(String tenantId, String actorId, String endpointHash) {
        update("DELETE FROM npdev_push_subscription WHERE tenant_id = ? AND actor_id = ? AND endpoint_hash = ?",
                tenantId, actorId, endpointHash);
    }

    @Override
    public void deleteById(String id) {
        update("DELETE FROM npdev_push_subscription WHERE subscription_id = ?", id);
    }

    private void replace(PushSubscription s) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            int isolation = connection.getTransactionIsolation();
            // MySQL's default level locks the gap where the DELETE finds nothing: two new browsers then deadlock.
            connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM npdev_push_subscription WHERE endpoint_hash = ?")) {
                    delete.setString(1, s.endpointHash());
                    delete.executeUpdate();
                }
                try (PreparedStatement insert = connection.prepareStatement("INSERT INTO npdev_push_subscription ("
                        + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                    insert.setString(1, s.id());
                    insert.setString(2, s.tenantId());
                    insert.setString(3, s.actorId());
                    insert.setString(4, s.endpointHash());
                    insert.setString(5, s.endpoint());
                    insert.setString(6, s.p256dh());
                    insert.setString(7, s.auth());
                    if (s.tokenVersion() == null) {
                        insert.setNull(8, Types.INTEGER);
                    } else {
                        insert.setInt(8, s.tokenVersion());
                    }
                    insert.setString(9, s.sessionId());
                    insert.setString(10, s.keyId());
                    insert.setString(11, s.homePath());
                    insert.setTimestamp(12, new Timestamp(s.createdAtEpochMs()));
                    insert.setTimestamp(13, new Timestamp(s.lastSeenAtEpochMs()));
                    insert.executeUpdate();
                }
                connection.commit();
            } catch (SQLException failed) {
                connection.rollback();
                throw failed;
            } finally {
                connection.setAutoCommit(autoCommit);
                connection.setTransactionIsolation(isolation);
            }
        }
    }

    private List<PushSubscription> query(String sql, String... values) {
        List<PushSubscription> out = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                statement.setString(i + 1, values[i]);
            }
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    int version = rs.getInt(8);
                    Integer tokenVersion = rs.wasNull() ? null : version;
                    out.add(new PushSubscription(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5), rs.getString(6), rs.getString(7), tokenVersion, rs.getString(9),
                            rs.getString(10), rs.getString(11), rs.getTimestamp(12).getTime(),
                            rs.getTimestamp(13).getTime()));
                }
            }
        } catch (SQLException e) {
            throw failure("read", e);
        }
        return out;
    }

    private void update(String sql, String... values) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                statement.setString(i + 1, values[i]);
            }
            statement.executeUpdate();
        } catch (SQLException e) {
            throw failure("remove", e);
        }
    }

    /** The SQL state only: a driver's message can quote the row, and the row holds the browser's secrets. */
    private static IllegalStateException failure(String what, SQLException e) {
        return new IllegalStateException("Could not " + what + " a push subscription (SQLState "
                + e.getSQLState() + ")");
    }
}
