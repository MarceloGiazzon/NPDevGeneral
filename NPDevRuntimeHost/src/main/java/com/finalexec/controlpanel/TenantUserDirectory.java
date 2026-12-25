package com.finalexec.controlpanel;

import com.finalexec.auth.IdentityProvisioning;
import com.finalexec.auth.OneTimeTokens;
import com.finalexec.auth.UserSessionStore;
import com.finalexec.auth.mfa.MfaStore;
import com.finalexec.db.SqlIds;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.dsl.v1.compiled.SqlIdentifierSupport;
import com.npdev.kernel.storage.sql.SqlDialect;
import com.npdev.kernel.storage.sql.SqlDialects;
import com.npdev.runtime.support.IdentityRoleLookup;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * JDBC access to one tenant's people, for the tenant administrator's Users screen
 * ({@code com.finalexec.api.AppUsersController}). It decides nothing: every authorization rule lives in the
 * controller. EVERY statement here carries the tenant predicate, so a user id from another tenant finds nothing.
 *
 * <p>Table names come from the composed identity pack ({@link IdentityPackTableNames}), the same ones sign-in
 * and role resolution read. Callers own the connection and the transaction.</p>
 */
public final class TenantUserDirectory {

    private static final Logger LOG = Logger.getLogger(TenantUserDirectory.class.getName());

    /** The tenant administrator role; compared without case everywhere, as {@code ExecutionContext} does. */
    public static final String ADMIN_ROLE = "ADMIN";

    public record Account(UUID id, String username, String displayName, String email, boolean active,
                          List<String> roles) {
        public boolean holds(String role) {
            return roles.stream().anyMatch(held -> held.equalsIgnoreCase(role));
        }
    }

    private final IdentityPackTableNames tables;
    private final String mfaTable;

    /** {@code mfaTable} is {@code null} when the composed identity pack has no two-step sign-in. */
    public TenantUserDirectory(IdentityPackTableNames tables, String mfaTable) {
        this.tables = tables;
        this.mfaTable = mfaTable;
    }

    public boolean twoStepAvailable() {
        return mfaTable != null;
    }

    public boolean sessionsAvailable() {
        return tables.userSessionsTable() != null;
    }

    /**
     * The tenant's users ordered by username, filtered by {@code search} (username, display name or e-mail).
     * At most {@code limit + 1} rows come back, so the caller can tell that there are more.
     */
    public List<Account> list(Connection connection, String tenantId, String search, int limit) throws SQLException {
        SqlDialect dialect = SqlDialects.forConnection(connection);
        String term = search == null || search.isBlank() ? null
                : dialect.containsPattern(search.trim().toLowerCase(Locale.ROOT));
        String like = " LIKE ? " + dialect.likeEscapeClause();
        String sql = "SELECT id, username, display_name, email, active FROM " + tables.usersTable()
                + " WHERE tenant_id = ?"
                + (term == null ? "" : " AND (LOWER(username)" + like + " OR LOWER(display_name)" + like
                        + " OR LOWER(email)" + like + ")")
                + " ORDER BY username";
        Map<UUID, List<String>> roles = rolesByUser(connection, tenantId);
        List<Account> accounts = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setMaxRows(limit + 1);
            ps.setString(1, tenantId);
            if (term != null) {
                ps.setString(2, term);
                ps.setString(3, term);
                ps.setString(4, term);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    accounts.add(account(rs, roles));
                }
            }
        }
        return accounts;
    }

    public Optional<Account> find(Connection connection, String tenantId, UUID userId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT id, username, display_name, email, active FROM " + tables.usersTable()
                        + " WHERE id = ? AND tenant_id = ?")) {
            SqlIds.bind(ps, 1, userId);
            ps.setString(2, tenantId);
            return one(connection, tenantId, ps);
        }
    }

    public Optional<Account> findByUsername(Connection connection, String tenantId, String username)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT id, username, display_name, email, active FROM " + tables.usersTable()
                        + " WHERE username = ? AND tenant_id = ?")) {
            ps.setString(1, username);
            ps.setString(2, tenantId);
            return one(connection, tenantId, ps);
        }
    }

    private Optional<Account> one(Connection connection, String tenantId, PreparedStatement ps) throws SQLException {
        try (ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return Optional.empty();
            }
            UUID id = UUID.fromString(String.valueOf(rs.getObject("id")));
            return Optional.of(new Account(id, rs.getString("username"), rs.getString("display_name"),
                    rs.getString("email"), rs.getBoolean("active"), rolesOf(connection, tenantId, id)));
        }
    }

    private static Account account(ResultSet rs, Map<UUID, List<String>> roles) throws SQLException {
        UUID id = UUID.fromString(String.valueOf(rs.getObject("id")));
        return new Account(id, rs.getString("username"), rs.getString("display_name"), rs.getString("email"),
                rs.getBoolean("active"), roles.getOrDefault(id, List.of()));
    }

    private Map<UUID, List<String>> rolesByUser(Connection connection, String tenantId) throws SQLException {
        Map<UUID, List<String>> byUser = new HashMap<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT ur.user_id, r.name FROM " + tables.userRolesTable() + " ur JOIN " + tables.rolesTable()
                        + " r ON r.id = ur.role_id WHERE ur.tenant_id = ? AND r.tenant_id = ? ORDER BY r.name")) {
            ps.setString(1, tenantId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    byUser.computeIfAbsent(UUID.fromString(String.valueOf(rs.getObject(1))), key -> new ArrayList<>())
                            .add(rs.getString(2));
                }
            }
        }
        return byUser;
    }

    private List<String> rolesOf(Connection connection, String tenantId, UUID userId) throws SQLException {
        List<String> roles = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT r.name FROM " + tables.userRolesTable() + " ur JOIN " + tables.rolesTable()
                        + " r ON r.id = ur.role_id WHERE ur.user_id = ? AND ur.tenant_id = ? AND r.tenant_id = ?"
                        + " ORDER BY r.name")) {
            SqlIds.bind(ps, 1, userId);
            ps.setString(2, tenantId);
            ps.setString(3, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    roles.add(rs.getString(1));
                }
            }
        }
        return roles;
    }

    /** The account has signed in, or has set its own password through a one-time link. */
    public static final String ALREADY_SIGNED_IN = "already_signed_in";
    /** No invitation or sign-up is waiting for this account, so there is nothing to send again. */
    public static final String NO_PENDING_INVITATION = "no_pending_invitation";

    /**
     * Why this account must NOT be handed a fresh invitation link, or empty when an invitation is still pending.
     * The link sets the password, so this is the strict counterpart of {@link #lastSignIns}: a query that fails
     * throws (the caller refuses), and only an account that has an unused one-time token and no trace of ever
     * having been used passes. Which traces can exist is decided from the composed {@code model}, not from
     * whether a query worked.
     */
    public Optional<String> invitationRefusal(Connection connection, CompiledModel model, String tenantId,
                                              UUID userId) throws SQLException {
        if (sessionsAvailable() && countFor(connection, SqlIdentifierSupport.sqlWithIdentifiers(
                "SELECT COUNT(*) FROM {0} WHERE user_id = ? AND tenant_id = ?", tables.userSessionsTable()),
                tenantId, userId) > 0) {
            return Optional.of(ALREADY_SIGNED_IN);
        }
        if (UserSessionStore.tracksLastLogin(model) && countFor(connection, SqlIdentifierSupport.sqlWithIdentifiers(
                "SELECT COUNT(last_login_at) FROM {0} WHERE id = ? AND tenant_id = ?", tables.usersTable()),
                tenantId, userId) > 0) {
            return Optional.of(ALREADY_SIGNED_IN);
        }
        String externalIdentities = model.findConcept("identity::ExternalIdentity")
                .map(CompiledConcept::getTableName)
                .filter(name -> name != null && !name.isBlank())
                .orElse(null);
        if (externalIdentities != null && countFor(connection, SqlIdentifierSupport.sqlWithIdentifiers(
                "SELECT COUNT(*) FROM {0} WHERE user_id = ? AND tenant_id = ?", externalIdentities),
                tenantId, userId) > 0) {
            return Optional.of(ALREADY_SIGNED_IN);
        }
        String tokens = OneTimeTokens.tableName(model);
        if (tokens == null) {
            return Optional.of(NO_PENDING_INVITATION);
        }
        if (countFor(connection, SqlIdentifierSupport.sqlWithIdentifiers(
                "SELECT COUNT(used_at) FROM {0} WHERE user_id = ? AND tenant_id = ?", tokens), tenantId, userId) > 0) {
            return Optional.of(ALREADY_SIGNED_IN);
        }
        return countFor(connection, SqlIdentifierSupport.sqlWithIdentifiers(
                "SELECT COUNT(*) FROM {0} WHERE user_id = ? AND tenant_id = ?", tokens), tenantId, userId) > 0
                ? Optional.empty()
                : Optional.of(NO_PENDING_INVITATION);
    }

    private static long countFor(Connection connection, String sql, String tenantId, UUID userId)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            SqlIds.bind(ps, 1, userId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    /**
     * When each user last signed in: the newest device session, or {@code last_login_at} when that is newer
     * (every sign-in writes it). Best effort, for the list screen only: an identity pack without either column,
     * or a failed query, answers "unknown". Never a permission to do anything -- {@link #invitationRefusal}.
     */
    public Map<UUID, Instant> lastSignIns(Connection connection, String tenantId) {
        Map<UUID, Instant> latest = new HashMap<>();
        if (sessionsAvailable()) {
            mergeInstants(connection, tenantId, latest, "SELECT user_id, MAX(created_at) FROM "
                    + tables.userSessionsTable() + " WHERE tenant_id = ? GROUP BY user_id");
        }
        mergeInstants(connection, tenantId, latest,
                "SELECT id, last_login_at FROM " + tables.usersTable() + " WHERE tenant_id = ?");
        return latest;
    }

    private static void mergeInstants(Connection connection, String tenantId, Map<UUID, Instant> into, String sql) {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Timestamp when = rs.getTimestamp(2);
                    if (when != null) {
                        into.merge(UUID.fromString(String.valueOf(rs.getObject(1))), when.toInstant(),
                                (a, b) -> a.isAfter(b) ? a : b);
                    }
                }
            }
        } catch (SQLException unavailable) {
            LOG.log(Level.FINE, "Last sign-in unavailable: " + unavailable.getMessage());
        }
    }

    public Set<UUID> twoStepUsers(Connection connection, String tenantId) {
        Set<UUID> users = new HashSet<>();
        if (mfaTable == null) {
            return users;
        }
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT user_id FROM " + mfaTable + " WHERE tenant_id = ? AND enabled_at IS NOT NULL")) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    users.add(UUID.fromString(String.valueOf(rs.getObject(1))));
                }
            }
        } catch (SQLException unavailable) {
            LOG.log(Level.WARNING, "Two-step sign-in status unavailable: " + unavailable.getMessage());
        }
        return users;
    }

    /**
     * Serializes every change to who administers a tenant: a no-op UPDATE takes the row lock of the tenant's
     * ADMIN role on every engine and holds it until commit, so two administrators cannot remove each other in
     * the same instant (on one node or several). Call FIRST inside the transaction, then re-read the facts.
     */
    public void lockAdministrators(Connection connection, String tenantId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE " + tables.rolesTable() + " SET name = name WHERE tenant_id = ? AND UPPER(name) = ?")) {
            ps.setString(1, tenantId);
            ps.setString(2, ADMIN_ROLE);
            ps.executeUpdate();
        }
    }

    /** Active users of the tenant who hold ADMIN, not counting {@code userId}. */
    public int activeAdministratorsBesides(Connection connection, String tenantId, UUID userId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT COUNT(DISTINCT u.id) FROM " + tables.usersTable() + " u"
                        + " JOIN " + tables.userRolesTable() + " ur ON ur.user_id = u.id"
                        + " JOIN " + tables.rolesTable() + " r ON r.id = ur.role_id"
                        + " WHERE u.tenant_id = ? AND ur.tenant_id = ? AND r.tenant_id = ? AND u.active = ?"
                        + " AND UPPER(r.name) = ? AND u.id <> ?")) {
            ps.setString(1, tenantId);
            ps.setString(2, tenantId);
            ps.setString(3, tenantId);
            ps.setBoolean(4, true);
            ps.setString(5, ADMIN_ROLE);
            SqlIds.bind(ps, 6, userId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** Removes the named roles from the user (with their permission overrides) and grants the others. */
    public void changeRoles(Connection connection, String tenantId, UUID userId, List<String> remove, List<String> add)
            throws Exception {
        Map<String, List<UUID>> held = new LinkedHashMap<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT ur.id, r.name FROM " + tables.userRolesTable() + " ur JOIN " + tables.rolesTable()
                        + " r ON r.id = ur.role_id WHERE ur.user_id = ? AND ur.tenant_id = ? AND r.tenant_id = ?")) {
            SqlIds.bind(ps, 1, userId);
            ps.setString(2, tenantId);
            ps.setString(3, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    held.computeIfAbsent(rs.getString(2).toUpperCase(Locale.ROOT), key -> new ArrayList<>())
                            .add(UUID.fromString(String.valueOf(rs.getObject(1))));
                }
            }
        }
        for (String role : remove) {
            for (UUID userRoleId : held.getOrDefault(role.toUpperCase(Locale.ROOT), List.of())) {
                delete(connection, "DELETE FROM " + tables.userRolePermissionsTable()
                        + " WHERE user_role_id = ? AND tenant_id = ?", userRoleId, tenantId);
                delete(connection, "DELETE FROM " + tables.userRolesTable()
                        + " WHERE id = ? AND tenant_id = ?", userRoleId, tenantId);
            }
        }
        for (String role : add) {
            UUID roleId = findRoleIgnoringCase(connection, tenantId, role);
            if (roleId == null) {
                roleId = IdentityProvisioning.findOrCreateRole(connection, tables, tenantId, role, "Assigned from the Users screen");
            }
            IdentityProvisioning.insertUserRole(connection, tables, userId, roleId, tenantId);
        }
    }

    private static void delete(Connection connection, String sql, UUID id, String tenantId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            SqlIds.bind(ps, 1, id);
            ps.setString(2, tenantId);
            ps.executeUpdate();
        }
    }

    private UUID findRoleIgnoringCase(Connection connection, String tenantId, String role) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT id FROM " + tables.rolesTable() + " WHERE tenant_id = ? AND UPPER(name) = ?")) {
            ps.setString(1, tenantId);
            ps.setString(2, role.toUpperCase(Locale.ROOT));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? UUID.fromString(String.valueOf(rs.getObject(1))) : null;
            }
        }
    }

    public void setActive(Connection connection, String tenantId, UUID userId, boolean active) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE " + tables.usersTable() + " SET active = ? WHERE id = ? AND tenant_id = ?")) {
            ps.setBoolean(1, active);
            SqlIds.bind(ps, 2, userId);
            ps.setString(3, tenantId);
            ps.executeUpdate();
        }
    }

    /**
     * Ends every sign-in of the user: bumps {@code token_version} (refuses every older token) and revokes the
     * device sessions. Returns the revoked session ids; after the commit the caller passes them to
     * {@link #forgetSessions} so this node stops trusting its cached "not revoked" answer at once. Apps the
     * user connected through OAuth are disconnected by the same bump ({@code OAuthStore#newFamilyId}); API keys
     * are not sessions and are not touched.
     */
    public List<String> endSessions(Connection connection, String tenantId, UUID userId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("UPDATE " + tables.usersTable()
                + " SET token_version = COALESCE(token_version, 0) + 1 WHERE id = ? AND tenant_id = ?")) {
            SqlIds.bind(ps, 1, userId);
            ps.setString(2, tenantId);
            ps.executeUpdate();
        }
        List<String> ended = new ArrayList<>();
        if (!sessionsAvailable()) {
            return ended;
        }
        try (PreparedStatement ps = connection.prepareStatement("SELECT session_id FROM " + tables.userSessionsTable()
                + " WHERE user_id = ? AND tenant_id = ? AND revoked_at IS NULL")) {
            SqlIds.bind(ps, 1, userId);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ended.add(rs.getString(1));
                }
            }
        }
        try (PreparedStatement ps = connection.prepareStatement("UPDATE " + tables.userSessionsTable()
                + " SET revoked_at = ? WHERE user_id = ? AND tenant_id = ? AND revoked_at IS NULL")) {
            SqlIds.bindInstant(ps, 1, Instant.now());
            SqlIds.bind(ps, 2, userId);
            ps.setString(3, tenantId);
            ps.executeUpdate();
        }
        return ended;
    }

    /** Removes the user's authenticator enrollment and recovery codes; they can enroll again. */
    public void removeTwoStep(Connection connection, String tenantId, UUID userId) throws SQLException {
        MfaStore.delete(connection, mfaTable, userId, tenantId);
    }

    public static void forgetSessions(String tenantId, List<String> sessionIds) {
        sessionIds.forEach(sessionId -> IdentityRoleLookup.forgetSession(tenantId, sessionId));
    }
}
