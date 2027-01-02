package com.finalexec.oauth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.kernel.dbschema.NpdevOAuthClientTable;
import com.npdev.kernel.dbschema.NpdevOAuthRefreshTokenTable;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.GregorianCalendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TimeZone;

/**
 * SURF-7: JDBC implementation of {@link OAuthStore} over {@code npdev_oauth_client} and
 * {@code npdev_oauth_refresh_token}. Portable statements only (no {@code LIMIT}, no {@code ON CONFLICT},
 * no {@code RETURNING}) so it needs no dialect branch on H2, PostgreSQL, MySQL or SQL Server. Every
 * timestamp is written and read in UTC. The columns are TEXT, so the lengths the OAuth contract
 * names are enforced here (a caller-influenced value must have a bound).
 */
public final class JdbcOAuthStore implements OAuthStore {

    /**
     * Width of a keyed (primary key / indexed) internal text column: every dialect realizes it as
     * {@code VARCHAR(191)} ({@code SqlDialect#keyableTextColumnType}), so a longer id or username could
     * never be stored on a real engine. (The OAuth contract's 256 for {@code username} is therefore 191 here.)
     */
    static final int MAX_KEY_LENGTH = 191;
    static final int MAX_CLIENT_NAME_LENGTH = 100;
    static final int MAX_SCOPE_LENGTH = 200;
    static final int MAX_REDIRECT_URIS_JSON_LENGTH = 8_000;

    private static final String CLIENT = NpdevOAuthClientTable.NAME;
    private static final String REFRESH = NpdevOAuthRefreshTokenTable.NAME;
    private static final TimeZone UTC = TimeZone.getTimeZone("UTC");

    private final DataSource dataSource;
    private final ObjectMapper mapper = new ObjectMapper();

    public JdbcOAuthStore(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    @Override
    public OAuthClient register(OAuthClient client) {
        update("INSERT INTO " + CLIENT + " (client_id, tenant_id, client_name, redirect_uris, created_at, last_used_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?)",
                bound(client.clientId(), MAX_KEY_LENGTH, "clientId"),
                client.tenantId() == null ? null : bound(client.tenantId(), MAX_KEY_LENGTH, "tenantId"),
                bound(client.clientName(), MAX_CLIENT_NAME_LENGTH, "clientName"),
                bound(json(client.redirectUris()), MAX_REDIRECT_URIS_JSON_LENGTH, "redirectUris"),
                client.createdAt(), client.lastUsedAt());
        return client;
    }

    @Override
    public Optional<OAuthClient> findClient(String clientId) {
        return queryOne("SELECT client_id, tenant_id, client_name, redirect_uris, created_at, last_used_at"
                + " FROM " + CLIENT + " WHERE client_id = ?", rs -> new OAuthClient(
                rs.getString(1), rs.getString(2), rs.getString(3), list(rs.getString(4)),
                instant(rs, 5), instant(rs, 6)), clientId);
    }

    @Override
    public void touchClient(String clientId, Instant at) {
        update("UPDATE " + CLIENT + " SET last_used_at = ? WHERE client_id = ?", at, clientId);
    }

    @Override
    public void insertRefresh(RefreshRow row) {
        update("INSERT INTO " + REFRESH + " (token_hash, family_id, client_id, tenant_id, username, scope,"
                        + " created_at, expires_at, last_used_at, replaced_by, revoked_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                bound(row.tokenHash(), MAX_KEY_LENGTH, "tokenHash"),
                bound(row.familyId(), MAX_KEY_LENGTH, "familyId"),
                bound(row.clientId(), MAX_KEY_LENGTH, "clientId"),
                bound(row.tenantId(), MAX_KEY_LENGTH, "tenantId"),
                bound(row.username(), MAX_KEY_LENGTH, "username"),
                bound(row.scope(), MAX_SCOPE_LENGTH, "scope"),
                row.createdAt(), row.expiresAt(), row.lastUsedAt(), row.replacedBy(), row.revokedAt());
    }

    @Override
    public Optional<RefreshRow> findRefresh(String tokenHash) {
        return queryOne("SELECT token_hash, family_id, client_id, tenant_id, username, scope, created_at, expires_at,"
                        + " last_used_at, replaced_by, revoked_at FROM " + REFRESH + " WHERE token_hash = ?",
                rs -> new RefreshRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), instant(rs, 7), instant(rs, 8), instant(rs, 9),
                        rs.getString(10), instant(rs, 11)), tokenHash);
    }

    @Override
    public boolean markRotated(String oldHash, String newHash, Instant at) {
        return update("UPDATE " + REFRESH + " SET replaced_by = ?, last_used_at = ?"
                + " WHERE token_hash = ? AND replaced_by IS NULL AND revoked_at IS NULL", newHash, at, oldHash) == 1;
    }

    @Override
    public boolean isFamilyActive(String familyId, Instant now) {
        return queryOne("SELECT COUNT(*) FROM " + REFRESH
                        + " WHERE family_id = ? AND revoked_at IS NULL AND expires_at > ?",
                rs -> rs.getLong(1), familyId, now).orElse(0L) > 0;
    }

    @Override
    public int revokeFamily(String familyId, Instant at) {
        return update("UPDATE " + REFRESH + " SET revoked_at = ? WHERE family_id = ? AND revoked_at IS NULL",
                at, familyId);
    }

    @Override
    public int revokeUserClient(String tenantId, String username, String clientId, Instant at) {
        return update("UPDATE " + REFRESH + " SET revoked_at = ?"
                        + " WHERE tenant_id = ? AND username = ? AND client_id = ? AND revoked_at IS NULL",
                at, tenantId, username, clientId);
    }

    @Override
    public List<ClientConnection> connectionsOf(String tenantId, String username, int tokenVersion, Instant now) {
        // Live rows of this user joined to their client; grouped by client in Java (portable).
        List<Object[]> rows = queryAll("SELECT r.client_id, c.client_name, r.created_at, r.last_used_at"
                        + " FROM " + REFRESH + " r JOIN " + CLIENT + " c ON c.client_id = r.client_id"
                        + " WHERE r.tenant_id = ? AND r.username = ? AND r.revoked_at IS NULL"
                        + " AND r.replaced_by IS NULL AND r.expires_at > ? AND r.family_id LIKE ?"
                        + " ORDER BY r.created_at, r.client_id",
                rs -> new Object[]{rs.getString(1), rs.getString(2), instant(rs, 3), instant(rs, 4)},
                tenantId, username, now, "%" + FAMILY_VERSION + tokenVersion);
        Map<String, ClientConnection> byClient = new LinkedHashMap<>();
        for (Object[] row : rows) {
            String id = (String) row[0];
            Instant created = (Instant) row[2];
            Instant used = (Instant) row[3];
            ClientConnection previous = byClient.get(id);
            if (previous != null) {
                created = earlier(previous.connectedAt(), created);
                used = later(previous.lastUsedAt(), used);
            }
            byClient.put(id, new ClientConnection(id, (String) row[1], created, used));
        }
        return new ArrayList<>(byClient.values());
    }

    @Override
    public int deleteStaleClients(Instant olderThan, Instant now) {
        return update("DELETE FROM " + CLIENT + " WHERE created_at < ? AND NOT EXISTS ("
                + "SELECT 1 FROM " + REFRESH + " r WHERE r.client_id = " + CLIENT + ".client_id"
                + " AND r.revoked_at IS NULL AND r.replaced_by IS NULL AND r.expires_at > ?)", olderThan, now);
    }

    @Override
    public long countClients() {
        return queryOne("SELECT COUNT(*) FROM " + CLIENT, rs -> rs.getLong(1)).orElse(0L);
    }

    // ------------------------------------------------------------------ helpers

    private interface RowMapper<T> {
        T map(ResultSet rs) throws SQLException;
    }

    private int update(String sql, Object... args) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, args);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("oauth store failed (SQLState " + e.getSQLState() + ")", e);
        }
    }

    private <T> Optional<T> queryOne(String sql, RowMapper<T> rowMapper, Object... args) {
        List<T> all = queryAll(sql, rowMapper, args);
        return all.isEmpty() ? Optional.empty() : Optional.of(all.get(0));
    }

    private <T> List<T> queryAll(String sql, RowMapper<T> rowMapper, Object... args) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, args);
            try (ResultSet rs = statement.executeQuery()) {
                List<T> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(rowMapper.map(rs));
                }
                return out;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("oauth store failed (SQLState " + e.getSQLState() + ")", e);
        }
    }

    private static void bind(PreparedStatement statement, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            Object value = args[i];
            if (value instanceof Instant instant) {
                statement.setTimestamp(i + 1, Timestamp.from(instant), new GregorianCalendar(UTC));
            } else {
                statement.setObject(i + 1, value);
            }
        }
    }

    private static Instant instant(ResultSet rs, int column) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(column, new GregorianCalendar(UTC));
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static String bound(String value, int maxLength, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        if (value.length() > maxLength) {
            throw new IllegalArgumentException(field + " longer than " + maxLength + " characters");
        }
        return value;
    }

    private String json(List<String> values) {
        try {
            return mapper.writeValueAsString(values == null ? List.of() : values);
        } catch (Exception e) {
            throw new IllegalStateException("cannot encode redirect URIs", e);
        }
    }

    private List<String> list(String json) {
        try {
            return json == null ? List.of() : List.of(mapper.readValue(json, String[].class));
        } catch (Exception e) {
            return List.of();
        }
    }

    private static Instant earlier(Instant a, Instant b) {
        return a == null ? b : b == null ? a : a.isBefore(b) ? a : b;
    }

    private static Instant later(Instant a, Instant b) {
        return a == null ? b : b == null ? a : a.isAfter(b) ? a : b;
    }
}
