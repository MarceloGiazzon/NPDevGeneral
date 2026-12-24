package com.finalexec.agent;

import com.npdev.kernel.dbschema.NpdevAgentPendingActionTable;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * The writes waiting for a Confirm button, kept in {@code npdev_agent_pending_action} so a restart or redeploy
 * does not lose them. {@link #claim} is the only way out: it answers only the chat user AND app user the action
 * was stored for, never after expiry, and deletes the row first, so of two presses exactly one gets it. What a
 * claim returns is a request, not a permission: the caller checks it again and the app's REST API authorizes it.
 *
 * <p>Without a database (or when the row cannot be written) the action is kept in this process instead.
 */
final class PendingActionStore {

    private static final Logger LOG = Logger.getLogger(PendingActionStore.class.getName());

    /** Width of the keyed text column on every engine; a longer value could never be stored. */
    private static final int MAX_KEY_LENGTH = 191;

    private static final String TABLE = NpdevAgentPendingActionTable.NAME;

    /** Who may answer an action: the chat account and the app user it was linked to when the action was asked. */
    private record Owner(String channel, String channelUserId, String tenantId, String username) {
        static Owner of(AgentConversationService.Speaker speaker) {
            return new Owner(text(speaker.channel()), text(speaker.channelUserId()), text(speaker.tenantId()),
                    text(speaker.username()));
        }

        private static String text(String value) {
            return value == null ? "" : value;
        }
    }

    private record Held(Owner owner, String payload, Instant expiresAt) {
    }

    private final Map<String, Held> memory = new ConcurrentHashMap<>();
    private final Supplier<DataSource> dataSource;

    /** @param dataSource the app's database; may supply {@code null} (an app without one) */
    PendingActionStore(Supplier<DataSource> dataSource) {
        this.dataSource = dataSource;
    }

    void put(String id, AgentConversationService.Speaker speaker, String payload, Instant expiresAt) {
        Owner owner = Owner.of(speaker);
        Instant now = Instant.now();
        DataSource source = dataSource.get();
        if (source != null && insert(source, id, owner, payload, expiresAt, now)) {
            return;
        }
        memory.values().removeIf(held -> held.expiresAt().isBefore(now));
        memory.put(id, new Held(owner, payload, expiresAt));
    }

    /**
     * Takes the action away: empty when it does not exist, belongs to someone else, has expired or was already
     * taken.
     *
     * @throws IllegalStateException on a database fault -- never reported as "expired"; the row stays
     */
    Optional<String> claim(String id, AgentConversationService.Speaker speaker, Instant now) {
        Owner owner = Owner.of(speaker);
        Held held = memory.get(id);
        if (held != null) {
            boolean taken = held.owner().equals(owner) && memory.remove(id, held);
            return taken && !held.expiresAt().isBefore(now) ? Optional.of(held.payload()) : Optional.empty();
        }
        DataSource source = dataSource.get();
        if (source == null) {
            return Optional.empty();
        }
        try (Connection connection = source.getConnection()) {
            String payload;
            long expiresAtMillis;
            try (PreparedStatement select = connection.prepareStatement("SELECT payload, expires_at_ms FROM " + TABLE
                    + " WHERE confirm_id = ? AND channel = ? AND channel_user_id = ? AND tenant_id = ? AND username = ?")) {
                bind(select, id, owner);
                try (ResultSet row = select.executeQuery()) {
                    if (!row.next()) {
                        return Optional.empty();
                    }
                    payload = row.getString(1);
                    expiresAtMillis = row.getLong(2);
                }
            }
            // The delete is the claim: two concurrent presses both read the row, only one removes it.
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM " + TABLE
                    + " WHERE confirm_id = ? AND channel = ? AND channel_user_id = ? AND tenant_id = ? AND username = ?")) {
                bind(delete, id, owner);
                if (delete.executeUpdate() != 1) {
                    return Optional.empty();
                }
            }
            return expiresAtMillis < now.toEpochMilli() ? Optional.empty() : Optional.of(payload);
        } catch (SQLException ex) {
            throw new IllegalStateException("pending action store failed (SQLState " + ex.getSQLState() + ")", ex);
        }
    }

    /** False when the row could not be written; the caller then keeps the action in memory. */
    private static boolean insert(DataSource source, String id, Owner owner, String payload, Instant expiresAt,
            Instant now) {
        try (Connection connection = source.getConnection()) {
            try (PreparedStatement purge = connection.prepareStatement(
                    "DELETE FROM " + TABLE + " WHERE expires_at_ms < ?")) {
                purge.setLong(1, now.toEpochMilli());
                purge.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO " + TABLE
                    + " (confirm_id, channel, channel_user_id, tenant_id, username, payload, expires_at_ms)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                bind(insert, id, owner);
                insert.setString(6, payload);
                insert.setLong(7, expiresAt.toEpochMilli());
                insert.executeUpdate();
            }
            return true;
        } catch (SQLException ex) {
            LOG.warning("a pending chat action could not be stored (SQLState " + ex.getSQLState()
                    + "); it is kept in memory and a restart would lose it");
            return false;
        }
    }

    /** Binds parameters 1-5; a value too wide for its column is never stored (the action then stays in memory). */
    private static void bind(PreparedStatement statement, String id, Owner owner) throws SQLException {
        String[] values = {id, owner.channel(), owner.channelUserId(), owner.tenantId(), owner.username()};
        for (int i = 0; i < values.length; i++) {
            if (values[i].length() > MAX_KEY_LENGTH) {
                throw new SQLException("value longer than its column", "22001");
            }
            statement.setString(i + 1, values[i]);
        }
    }
}
