package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.kernel.ExecutionContext;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Resolves the roles assigned to an actor in the built-in identity pack, tenant-scoped.
 *
 * <p>Shared so that BOTH context-resolution paths apply identity-backed roles uniformly: the
 * RuntimeHost {@code IdentityAwareContextResolver} (admin / business-UI controllers) and
 * {@link GeneratedCrudRuntimeSupport}'s own per-request context (generated business CRUD permission
 * checks). See {@link #rolesFor} for the difference between "no identity row" (keep the caller's
 * claim-roles) and "a user with no role" (the claim-roles are gone).</p>
 *
 * <p>REG-177: table names are now caller-supplied (an {@link IdentityPackTableNames}, resolved ONCE
 * by each caller from its own already-available {@code CompiledModel}) instead of hardcoded literals
 * ({@code identity_users}/{@code identity_roles}/{@code identity_user_roles}) -- the generator's
 * schema-realization SQL creates these under pack-versioned names (e.g. {@code identity_v1_users}),
 * the same defect shape REG-160/REG-170 already fixed elsewhere. This class cannot resolve the
 * table names itself: it is a {@code NPDevKernel} adapter and has no {@code CompiledModel} of its
 * own to query, only whatever the caller passes in.</p>
 */
public final class IdentityRoleLookup {

    private static final Logger LOG = Logger.getLogger(IdentityRoleLookup.class.getName());

    /**
     * The role every authenticated principal has at least ({@code ExecutionContext}'s own default). What
     * {@link #rolesFor} answers for a known user with nothing assigned, so that no caller mistakes "no role" for
     * "no identity row" and keeps the roles written inside the token.
     */
    public static final String BASELINE_ROLE = "USER";

    // LEFT JOIN: a user with no role must still come back, or it cannot be told from "no such user".
    private static final String ROLE_QUERY_TEMPLATE = """
            SELECT u.active, r.name
            FROM %s u
            LEFT JOIN %s ur ON ur.user_id = u.id AND ur.tenant_id = ?
            LEFT JOIN %s r ON r.id = ur.role_id AND r.tenant_id = ?
            WHERE u.username = ? AND u.tenant_id = ?
            """;

    private static final String TOKEN_VERSION_QUERY_TEMPLATE = """
            SELECT token_version FROM %s WHERE username = ? AND tenant_id = ? AND active = ?
            """;

    private IdentityRoleLookup() {
    }

    /**
     * True for the platform role. {@code SUPERUSER} opens every tenant's ControlPanel and belongs to a platform API
     * key only, never to an identity-pack row: a tenant ADMIN can write those rows (create-user, the role endpoints,
     * the identity concepts' own API), so a row with that name must grant nothing. Same normalisation as
     * {@code ExecutionContext.hasRole}.
     */
    public static boolean isPlatformRole(String role) {
        return role != null && "SUPERUSER".equals(role.trim().toUpperCase(java.util.Locale.ROOT));
    }

    /**
     * LNCH-4: the actor's current {@code token_version} from the identity pack -- the revocation
     * counter a minted JWT's {@code tv} claim is checked against on every request (see
     * {@code IdentityAwareContextResolver} / {@code GeneratedCrudRuntimeSupport}). Incrementing this
     * column (password reset, an explicit "revoke sessions" admin action) invalidates every token
     * minted before the increment, without a growing denylist table to prune.
     *
     * <p>Returns {@code 0} (never blocks) when the actor is unknown, inactive, the identity tables are
     * absent, or the column itself is NULL (pre-migration rows) -- a caller with a token minted before
     * this feature existed (no {@code tv} claim) is never affected; a caller with a {@code tv} claim
     * only fails the comparison once the stored version has genuinely been bumped past it.</p>
     *
     * <p>A transient database fault also returns {@code 0} here, for the minting callers; the revocation
     * decision does not use this method and fails closed on that fault instead (SEC-15, see
     * {@link #isTokenRevoked}).</p>
     */
    public static int tokenVersion(DataSource dataSource, IdentityPackTableNames tables, String tenantId, String actorId) {
        return lookupTokenVersion(dataSource, tables, tenantId, actorId).orElse(0);
    }

    /** The stored version, or empty when a transient (non-schema) database fault means it is unknown. */
    private static java.util.OptionalInt lookupTokenVersion(
            DataSource dataSource, IdentityPackTableNames tables, String tenantId, String actorId) {
        if (dataSource == null || tables == null || actorId == null || actorId.isBlank()) {
            return java.util.OptionalInt.of(0);
        }
        String tenant = tenantKey(tenantId);
        String query = TOKEN_VERSION_QUERY_TEMPLATE.formatted(tables.usersTable());
        try (BorrowedConnection borrowed = BorrowedConnection.from(dataSource);
             PreparedStatement statement = borrowed.connection().prepareStatement(query)) {
            statement.setString(1, actorId);
            statement.setString(2, tenant);
            statement.setBoolean(3, true);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return java.util.OptionalInt.of(0);
                }
                int version = resultSet.getInt(1);
                return java.util.OptionalInt.of(resultSet.wasNull() ? 0 : version);
            }
        } catch (SQLException exception) {
            // REG-39: this method's "never throws" contract stays (it's on the hot per-request
            // claim-to-context path, both here and in GeneratedCrudRuntimeSupport, so making it throw
            // would ripple into every caller) -- but a schema mismatch (stale built-in-pack copy
            // missing token_version) must not fail SILENTLY the way it did for WmsOffice. Log it
            // loudly; StartupValidator already fails the app at boot for this specific case, so
            // reaching here at all means that check was bypassed or the drift is in a column it
            // doesn't yet cover.
            if (isSchemaMismatch(exception)) {
                LOG.severe("token_version lookup failed: identity pack schema mismatch (see "
                        + "docs/CONFIGURATION.md#identity-pack-freshness-checked-at-boot) -- "
                        + exception.getMessage());
                return java.util.OptionalInt.of(0);
            }
            // SEC-15 (owner decision 2026-10-28: fail closed): a transient fault (lock/statement
            // timeout, pool exhaustion) makes the version UNKNOWN, not 0 -- answering 0 accepted a
            // revoked version-0 token for as long as the database errored. The schema-mismatch path
            // above stays fail-open: a missing column must not lock every user out.
            LOG.warning("token_version lookup failed (SQLState " + exception.getSQLState()
                    + ") -- version unknown, so a token carrying a tv claim is REFUSED for tenant='" + tenantId
                    + "', actor='" + actorId + "' on this request: " + exception.getMessage());
            return java.util.OptionalInt.empty();
        }
    }

    private static boolean isSchemaMismatch(SQLException exception) {
        String state = exception.getSQLState();
        if (state == null) {
            return false;
        }
        // SQL Server does not use class 42 for these two: 208 invalid object name, 207 invalid column name.
        return state.startsWith("42")
                || state.startsWith("S0") && (exception.getErrorCode() == 208 || exception.getErrorCode() == 207);
    }

    /** The canonical tenant key every {@code ExecutionContext} applies (REG-25), so both callers agree. */
    private static String tenantKey(String tenantId) {
        return ExecutionContext.of(tenantId, null).tenantId();
    }

    /** REG-23: config property (JVM system property, bridged from Spring by RuntimeHost at boot) — an
     * ISO-8601 instant after which legacy tokens with NO {@code tv} claim are rejected. Unset/blank =
     * today's lenient behavior. */
    public static final String REJECT_TVLESS_AFTER_PROPERTY = "npdev.auth.jwt.reject-tokens-without-tv-after";

    /** REG-291: the only {@code tv} claim shape {@link #isTokenRevoked} accepts -- an int that cannot overflow. */
    private static final java.util.regex.Pattern TOKEN_VERSION_CLAIM = java.util.regex.Pattern.compile("-?\\d{1,9}");

    /**
     * REG-23: THE single revocation decision point, called by BOTH claim->context paths (RuntimeHost
     * {@code IdentityAwareContextResolver} and {@link GeneratedCrudRuntimeSupport}) so they can never
     * diverge. A token WITH a {@code tv} claim is revoked when its version no longer matches the stored
     * {@code token_version}. A token WITHOUT a {@code tv} claim (legacy, pre-{@code tv}) is NOT revoked
     * -- backward compatible -- UNTIL the operator sets {@link #REJECT_TVLESS_AFTER_PROPERTY} to a past
     * instant (chosen {@code >= } the max token lifetime after {@code tv} shipped, so no legitimate
     * tv-less token can still exist), after which every tv-less token is rejected. A {@code tv} claim
     * that is present but not an integer is revoked (REG-291). Never throws; a
     * malformed cutover fails OPEN (treated as unset) — {@code StartupValidator} rejects a malformed
     * value at boot so it never reaches here.
     */
    public static boolean isTokenRevoked(
            Object rawTokenVersion, DataSource dataSource, IdentityPackTableNames tables, String tenantId, String actorId) {
        if (rawTokenVersion == null) {
            return rejectTvlessTokensNow();
        }
        String claimedText = String.valueOf(rawTokenVersion);
        if (!TOKEN_VERSION_CLAIM.matcher(claimedText).matches()) {
            // REG-291/X0: a tv claim that is present but not an integer is not a version this
            // platform minted (JwtSigner writes an int, Jackson reads it back as one), so it cannot
            // match the stored token_version -- the token is revoked, never waved through.
            return true;
        }
        int claimedVersion = Integer.parseInt(claimedText);
        java.util.OptionalInt stored = lookupTokenVersion(dataSource, tables, tenantId, actorId);
        // SEC-15: an unknown stored version (transient database fault) is revoked -- fail closed.
        return stored.isEmpty() || claimedVersion != stored.getAsInt();
    }

    // ---------------------------------------------------------------------------------------------
    // SESS-1: per-device sessions. A token carrying a `sid` claim is refused once its
    // identity::UserSession row is revoked. Same shared-decision-point rule as isTokenRevoked: BOTH
    // claim->context paths call this, so they cannot diverge.
    // ---------------------------------------------------------------------------------------------

    /** How long a "not revoked" answer is trusted -- the documented upper bound on how long a revoked
     *  session keeps working. A revoked answer is cached for the same time; either way one request in
     *  30 s per session costs a query, not every request. */
    static final long SESSION_CACHE_MILLIS = 30_000L;
    /** last_seen_at is refreshed at most this often per session. */
    static final long SESSION_TOUCH_MILLIS = 5 * 60_000L;
    private static final int SESSION_CACHE_MAX = 10_000;

    private record SessionVerdict(boolean revoked, long checkedAtMillis) {
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, SessionVerdict> SESSION_VERDICTS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Evicts one session's cached verdict on THIS node, so a revoke made here shows at once here
     *  (other nodes converge within {@value #SESSION_CACHE_MILLIS} ms). */
    public static void forgetSession(String tenantId, String sessionId) {
        SESSION_VERDICTS.remove(tenantKey(tenantId) + "|" + sessionId);
    }

    /** For tests: forget every cached verdict. */
    public static void clearSessionCache() {
        SESSION_VERDICTS.clear();
    }

    /**
     * True when {@code rawSessionId} names a session of this tenant whose {@code revoked_at} is set.
     * A token with no {@code sid} (minted before sessions), an app whose model has no sessions table, a sid
     * with no row, or a table that does not match the pack (SQLState of a missing table or column) all
     * answer {@code false}. Any other database error throws 503 {@code session_unavailable}: nobody knows
     * then whether the session was revoked, and the request is not served on a guess.
     * Also refreshes {@code last_seen_at}, at most once per {@value #SESSION_TOUCH_MILLIS} ms; a failed
     * refresh never refuses the request.
     */
    public static boolean isSessionRevoked(
            Object rawSessionId, DataSource dataSource, IdentityPackTableNames tables, String tenantId) {
        if (rawSessionId == null || dataSource == null || tables == null || tables.userSessionsTable() == null) {
            return false;
        }
        String sid = String.valueOf(rawSessionId).trim();
        if (sid.isEmpty()) {
            return false;
        }
        String tenant = tenantKey(tenantId);
        String key = tenant + "|" + sid;
        long now = System.currentTimeMillis();
        SessionVerdict cached = SESSION_VERDICTS.get(key);
        if (cached != null && now - cached.checkedAtMillis() < SESSION_CACHE_MILLIS) {
            return cached.revoked();
        }
        boolean revoked = false;
        try (BorrowedConnection borrowed = BorrowedConnection.from(dataSource)) {
            Connection connection = borrowed.connection();
            java.sql.Timestamp revokedAt = null;
            java.sql.Timestamp lastSeen = null;
            boolean found = false;
            String select = "SELECT revoked_at, last_seen_at FROM " + tables.userSessionsTable()
                    + " WHERE session_id = ? AND tenant_id = ?";
            try (PreparedStatement statement = connection.prepareStatement(select)) {
                statement.setString(1, sid);
                statement.setString(2, tenant);
                try (ResultSet resultSet = statement.executeQuery()) {
                    if (resultSet.next()) {
                        found = true;
                        revokedAt = resultSet.getTimestamp(1);
                        lastSeen = resultSet.getTimestamp(2);
                    }
                }
            }
            revoked = found && revokedAt != null;
            // Never inside the caller's transaction: the stamp would keep the session row locked until that commits.
            if (found && !revoked && !borrowed.inTransaction()
                    && (lastSeen == null || now - lastSeen.getTime() >= SESSION_TOUCH_MILLIS)) {
                touchSession(connection, tables, tenant, sid, now);
            }
        } catch (SQLException unavailable) {
            if (isSchemaMismatch(unavailable)) {
                // As for token_version above: a stale private identity pack must not lock every user out.
                LOG.severe("session revocation lookup failed: identity pack schema mismatch (see "
                        + "docs/CONFIGURATION.md#identity-pack-freshness-checked-at-boot) -- "
                        + unavailable.getMessage());
                return false;
            }
            LOG.warning("session revocation lookup failed (SQLState " + unavailable.getSQLState()
                    + ") -- the request is refused for tenant='" + tenantId + "': " + unavailable.getMessage());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "session_unavailable");
        }
        if (SESSION_VERDICTS.size() >= SESSION_CACHE_MAX) {
            SESSION_VERDICTS.clear();
        }
        SESSION_VERDICTS.put(key, new SessionVerdict(revoked, now));
        return revoked;
    }

    private static void touchSession(
            Connection connection, IdentityPackTableNames tables, String tenant, String sid, long now) {
        String update = "UPDATE " + tables.userSessionsTable()
                + " SET last_seen_at = ? WHERE session_id = ? AND tenant_id = ?";
        try (PreparedStatement statement = connection.prepareStatement(update)) {
            // With its offset: SQL Server reads the wall clock of a zone-less Timestamp as UTC.
            statement.setObject(1, java.time.Instant.ofEpochMilli(now).atOffset(java.time.ZoneOffset.UTC));
            statement.setString(2, sid);
            statement.setString(3, tenant);
            statement.executeUpdate();
        } catch (SQLException exception) {
            // Only a "last used" stamp: the revocation answer was already read.
            LOG.fine("session last_seen_at not refreshed: " + exception.getMessage());
        }
    }

    private static boolean rejectTvlessTokensNow() {
        String configured = System.getProperty(REJECT_TVLESS_AFTER_PROPERTY);
        if (configured == null || configured.isBlank()) {
            return false;
        }
        try {
            java.time.Instant cutover = java.time.Instant.parse(configured.trim());
            return !java.time.Instant.now().isBefore(cutover);
        } catch (java.time.format.DateTimeParseException malformed) {
            return false;
        }
    }

    /**
     * The roles an identity user holds right now. Callers depend on the difference between the two answers:
     * <ul>
     *   <li><b>Empty</b>: there is no identity row to speak of (no actor, no DataSource, no such user in this
     *       tenant, or the identity tables are absent or older than the query). The caller keeps the roles its own
     *       credential carries (API keys, agent and OAuth tokens, apps without the identity pack).</li>
     *   <li><b>Not empty</b>: the user exists and what is stored is authoritative. A user with nothing assigned,
     *       or a deactivated one, has {@link #BASELINE_ROLE} only, whatever the token still says.</li>
     * </ul>
     *
     * @throws ResponseStatusException 503 when a transient database fault leaves it unknown which of the two
     *         applies (SEC-15: an unknown answer is never replaced by the token's roles)
     */
    public static Set<String> rolesFor(DataSource dataSource, IdentityPackTableNames tables, String tenantId, String actorId) {
        if (dataSource == null || tables == null || actorId == null || actorId.isBlank()) {
            return Set.of();
        }
        String tenant = tenantKey(tenantId);
        String query = ROLE_QUERY_TEMPLATE.formatted(tables.usersTable(), tables.userRolesTable(), tables.rolesTable());
        try (BorrowedConnection borrowed = BorrowedConnection.from(dataSource);
             PreparedStatement statement = borrowed.connection().prepareStatement(query)) {
            statement.setString(1, tenant);
            statement.setString(2, tenant);
            statement.setString(3, actorId);
            statement.setString(4, tenant);
            try (ResultSet resultSet = statement.executeQuery()) {
                boolean known = false;
                Set<String> roles = new LinkedHashSet<>();
                while (resultSet.next()) {
                    known = true;
                    boolean active = resultSet.getBoolean(1);
                    String role = resultSet.getString(2);
                    if (active && role != null && !role.isBlank() && !isPlatformRole(role)) {
                        roles.add(role.trim());
                    }
                }
                if (known && roles.isEmpty()) {
                    roles.add(BASELINE_ROLE);
                }
                return roles;
            }
        } catch (SQLException exception) {
            if (isSchemaMismatch(exception)) {
                LOG.fine("identity roles unavailable (schema): " + exception.getMessage());
                return Set.of();
            }
            LOG.warning("role lookup failed (SQLState " + exception.getSQLState() + ") -- roles unknown, so the "
                    + "request is REFUSED for tenant='" + tenantId + "', actor='" + actorId + "': "
                    + exception.getMessage());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "roles_unavailable");
        }
    }
}
