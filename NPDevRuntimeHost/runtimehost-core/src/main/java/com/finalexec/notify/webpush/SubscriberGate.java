package com.finalexec.notify.webpush;

import com.npdev.dsl.v1.compiled.IdentityPackTableNames;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Whether the person behind a subscription may still receive this application's notices. A push goes out with no
 * request and no token, so what a request would check has to be checked here, just before sending: the user is still
 * active, nobody bumped their {@code token_version} and the sign-in that subscribed was not revoked.
 */
interface SubscriberGate {

    enum Verdict {
        SEND,
        /** No longer allowed: remove the subscription. */
        DROP,
        /** Unknown right now (database fault): send nothing, keep the row. */
        SKIP
    }

    /** The version to remember with a new subscription; null when the actor has no identity row. */
    Integer tokenVersion(String tenantId, String actorId);

    Verdict verdict(PushSubscription subscription);

    /** For an application with no user table of its own (API keys name the actors). */
    SubscriberGate OPEN = new SubscriberGate() {
        @Override
        public Integer tokenVersion(String tenantId, String actorId) {
            return null;
        }

        @Override
        public Verdict verdict(PushSubscription subscription) {
            return Verdict.SEND;
        }
    };

    /** Over the identity pack's tables. {@code tables} is asked every time: a model reload may change them. */
    static SubscriberGate overUserTables(DataSource dataSource, Supplier<Optional<IdentityPackTableNames>> tables) {
        Logger log = Logger.getLogger(SubscriberGate.class.getName());
        return new SubscriberGate() {
            @Override
            public Integer tokenVersion(String tenantId, String actorId) {
                Optional<IdentityPackTableNames> names = tables.get();
                if (names.isEmpty()) {
                    return null;
                }
                try (Connection connection = dataSource.getConnection();
                     PreparedStatement statement = connection.prepareStatement("SELECT token_version FROM "
                             + names.get().usersTable() + " WHERE username = ? AND tenant_id = ?")) {
                    statement.setString(1, actorId);
                    statement.setString(2, tenantId);
                    try (ResultSet rs = statement.executeQuery()) {
                        return rs.next() ? rs.getInt(1) : null;
                    }
                } catch (SQLException e) {
                    throw new IllegalStateException("Could not read the user for a push subscription (SQLState "
                            + e.getSQLState() + ")");
                }
            }

            @Override
            public Verdict verdict(PushSubscription subscription) {
                Optional<IdentityPackTableNames> names = tables.get();
                if (names.isEmpty()) {
                    return Verdict.SEND;
                }
                try (Connection connection = dataSource.getConnection()) {
                    try (PreparedStatement statement = connection.prepareStatement("SELECT active, token_version FROM "
                            + names.get().usersTable() + " WHERE username = ? AND tenant_id = ?")) {
                        statement.setString(1, subscription.actorId());
                        statement.setString(2, subscription.tenantId());
                        try (ResultSet rs = statement.executeQuery()) {
                            if (!rs.next()) {
                                // Had a user row when subscribed and has none now: the user was removed.
                                return subscription.tokenVersion() == null ? Verdict.SEND : Verdict.DROP;
                            }
                            boolean active = rs.getBoolean(1);
                            int version = rs.getInt(2);
                            if (!active || subscription.tokenVersion() == null
                                    || subscription.tokenVersion() != version) {
                                return Verdict.DROP;
                            }
                        }
                    }
                    String sessions = names.get().userSessionsTable();
                    if (subscription.sessionId() != null && sessions != null) {
                        try (PreparedStatement statement = connection.prepareStatement("SELECT revoked_at FROM "
                                + sessions + " WHERE session_id = ? AND tenant_id = ?")) {
                            statement.setString(1, subscription.sessionId());
                            statement.setString(2, subscription.tenantId());
                            try (ResultSet rs = statement.executeQuery()) {
                                if (rs.next() && rs.getTimestamp(1) != null) {
                                    return Verdict.DROP;
                                }
                            }
                        }
                    }
                    return Verdict.SEND;
                } catch (SQLException e) {
                    log.warning("web push: could not check the user before sending (SQLState " + e.getSQLState() + ")");
                    return Verdict.SKIP;
                }
            }
        };
    }
}
