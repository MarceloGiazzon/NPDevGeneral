package com.finalexec.auth;

import com.finalexec.db.SqlIds;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

/**
 * Shared JDBC identity-provisioning steps (identity pack's User/Role/UserRole tables + an app's own
 * credential table) used by every controller that mints a login against the identity pack:
 * {@link CreateUserController} and the ControlPanel's
 * cross-tenant admin-user/tenant-users controllers. Callers own the transaction (commit/rollback).
 *
 * <p>Physical table names are resolved from the compiled model ({@link IdentityPackTableNames#resolve})
 * rather than hardcoded, because they are pack-versioned (e.g. {@code identity_v1_users} today) and
 * the generator, not this class, owns that naming scheme -- see REG-160 (the identical fix, applied
 * first to {@code WorkspaceMenuSeeder}) and REG-170 (this class's own instance of the same defect
 * shape). {@code IdentityPackTableNames} itself lives in {@code NPDevContract/dsl}, not here --
 * REG-177 found the identical defect in two {@code NPDevKernel} adapters
 * ({@code IdentityRoleLookup}, {@code IdentityPermissionOverrideLookup}) that cannot depend on
 * {@code NPDevRuntimeHost}, so the shared type moved to the one module every caller can reach.</p>
 */
public final class IdentityProvisioning {

    /** The role of a tenant's administrator: the one the ControlPanel and the first boot give. */
    public static final String ADMIN_ROLE_NAME = "ADMIN";

    private IdentityProvisioning() {
    }

    /** Is there any user at all, of any tenant, active or not? */
    public static boolean anyUser(Connection connection, IdentityPackTableNames tables) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement("SELECT COUNT(*) FROM " + tables.usersTable());
                ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1) > 0;
        }
    }

    /**
     * A tenant administrator on the caller's transaction: the user, the {@link #ADMIN_ROLE_NAME} role (found or made),
     * the app's own {@code superUserRole} when it is another one, and the password. The platform's admin routes ask for
     * ADMIN; the concepts a role restricts are granted to {@code security.superUserRole}. The user row goes first, so
     * two writers of the same username meet at its unique key before either has written anything else.
     */
    public static UUID createAdministrator(
            Connection connection, IdentityPackTableNames tables, String credentialTable, String userIdColumn,
            String passwordColumn, String username, String displayName, String email, String password,
            String tenantId, String roleDescription, String superUserRole
    ) throws Exception {
        UUID userId = UUID.randomUUID();
        insertIdentityUser(connection, tables, userId, username, displayName, email, tenantId);
        UUID roleId = findOrCreateRole(connection, tables, tenantId, ADMIN_ROLE_NAME, roleDescription);
        insertUserRole(connection, tables, userId, roleId, tenantId);
        String appRole = superUserRole == null ? "" : superUserRole.trim();
        // SUPERUSER belongs to the platform key: a user's row of it grants nothing (IdentityRoleLookup)
        if (!appRole.isEmpty() && !ADMIN_ROLE_NAME.equals(appRole) && !"SUPERUSER".equalsIgnoreCase(appRole)) {
            UUID appRoleId = findOrCreateRole(connection, tables, tenantId, appRole, roleDescription);
            insertUserRole(connection, tables, userId, appRoleId, tenantId);
        }
        insertCredential(connection, credentialTable, userIdColumn, passwordColumn,
                UUID.randomUUID(), userId, password, tenantId, null, null, null, null);
        return userId;
    }

    public static boolean usernameTaken(Connection connection, IdentityPackTableNames tables, String tenantId,
                                         String username) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT COUNT(*) FROM " + tables.usersTable() + " WHERE tenant_id = ? AND username = ?")) {
            ps.setString(1, tenantId);
            ps.setString(2, username);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1) > 0;
            }
        }
    }

    public static void insertIdentityUser(Connection connection, IdentityPackTableNames tables, UUID userId,
                                           String username, String displayName, String tenantId) throws Exception {
        insertIdentityUser(connection, tables, userId, username, displayName, null, tenantId);
    }

    /**
     * LNCH-4: {@code email} is optional (self-service password reset simply can't reach a user with
     * none on file -- they fall back to an admin-forced reset in ControlPanel) but every caller
     * should pass a real value when the registration flow collected one, since it's the only way
     * {@link PasswordResetController} can find someone to email.
     */
    public static void insertIdentityUser(Connection connection, IdentityPackTableNames tables, UUID userId,
                                           String username, String displayName, String email, String tenantId)
            throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO " + tables.usersTable() + " (id, username, display_name, email, active, tenant_id) "
                        + "VALUES (?, ?, ?, ?, ?, ?)")) {
            SqlIds.bind(ps, 1, userId);
            ps.setString(2, username);
            ps.setString(3, displayName);
            ps.setString(4, email == null || email.isBlank() ? null : email.trim());
            ps.setBoolean(5, true);
            ps.setString(6, tenantId);
            ps.executeUpdate();
        }
        ensureTenantRegistered(connection, tenantId);
    }

    /**
     * Belt-and-suspenders companion to {@code TenantAutoRegistrationRunner} (which reconciles at
     * every boot): registers a tenant the moment its first identity user is provisioned, in the
     * SAME transaction, so a tenant created via a path that never calls
     * {@code TenantRegistryService.create()} directly (e.g. the ControlPanel's
     * first administrator) still shows up in the ControlPanel's workspace list
     * immediately, not just after the next restart. Skips the reserved "default" sentinel (see
     * {@code TenantRegistryService.RESERVED_DEFAULT_TENANT_ID}) and silently no-ops if the row
     * already exists (idempotent, race-safe).
     */
    public static void ensureTenantRegistered(Connection connection, String tenantId) throws Exception {
        if (tenantId == null || tenantId.isBlank()
                || "default".equals(tenantId.trim().toLowerCase(Locale.ROOT))) {
            return;
        }
        String id = tenantId.trim();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT COUNT(*) FROM npdev_tenant WHERE tenant_id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                if (rs.getInt(1) > 0) {
                    return;
                }
            }
        }
        // PostgreSQL aborts the whole transaction on a refused statement: a lost race goes back to here and carries on.
        Savepoint beforeTenant = connection.getAutoCommit() ? null : connection.setSavepoint();
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO npdev_tenant (tenant_id, display_name, status, created_at_ms) "
                        + "VALUES (?, ?, 'ACTIVE', ?)")) {
            ps.setString(1, id);
            ps.setString(2, id);
            ps.setLong(3, Instant.now().toEpochMilli());
            ps.executeUpdate();
        } catch (SQLException raceLost) {
            if (raceLost.getSQLState() == null || !raceLost.getSQLState().startsWith("23")) {
                throw raceLost;
            }
            if (beforeTenant != null) {
                connection.rollback(beforeTenant); // never released: SQL Server cannot
            }
        }
    }

    public static UUID findOrCreateRole(Connection connection, IdentityPackTableNames tables, String tenantId,
                                         String roleName, String description) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT id FROM " + tables.rolesTable() + " WHERE name = ? AND tenant_id = ?")) {
            ps.setString(1, roleName);
            ps.setString(2, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return SqlIds.read(rs, 1);
                }
            }
        }

        UUID roleId = UUID.randomUUID();
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO " + tables.rolesTable() + " (id, name, description, tenant_id) VALUES (?, ?, ?, ?)")) {
            SqlIds.bind(ps, 1, roleId);
            ps.setString(2, roleName);
            ps.setString(3, description);
            ps.setString(4, tenantId);
            ps.executeUpdate();
        }
        return roleId;
    }

    public static void insertUserRole(Connection connection, IdentityPackTableNames tables, UUID userId, UUID roleId,
                                       String tenantId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO " + tables.userRolesTable() + " (id, user_id, role_id, tenant_id) VALUES (?, ?, ?, ?)")) {
            SqlIds.bind(ps, 1, UUID.randomUUID());
            SqlIds.bind(ps, 2, userId);
            SqlIds.bind(ps, 3, roleId);
            ps.setString(4, tenantId);
            ps.executeUpdate();
        }
    }

    /**
     * Optional link columns are omitted from the INSERT entirely (not even NULL-bound) when their
     * id is blank, so callers with no link columns at all (e.g. the ControlPanel's admin user)
     * can just pass two nulls for the link column names.
     */
    public static void insertCredential(
            Connection connection, String credentialTable, String userIdColumn, String passwordColumn,
            UUID credentialId, UUID userId, String password, String tenantId,
            String primaryLinkColumn, String primaryLinkId,
            String secondaryLinkColumn, String secondaryLinkId
    ) throws Exception {
        boolean hasPrimary = primaryLinkColumn != null && primaryLinkId != null && !primaryLinkId.isBlank();
        boolean hasSecondary = secondaryLinkColumn != null && secondaryLinkId != null && !secondaryLinkId.isBlank();

        StringBuilder columns = new StringBuilder("id, " + userIdColumn + ", " + passwordColumn + ", tenant_id");
        StringBuilder placeholders = new StringBuilder("?, ?, ?, ?");
        if (hasPrimary) {
            columns.append(", ").append(primaryLinkColumn);
            placeholders.append(", ?");
        }
        if (hasSecondary) {
            columns.append(", ").append(secondaryLinkColumn);
            placeholders.append(", ?");
        }

        String sql = "INSERT INTO " + credentialTable + " (" + columns + ") VALUES (" + placeholders + ")";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int index = 1;
            SqlIds.bind(ps, index++, credentialId);
            SqlIds.bind(ps, index++, userId);
            ps.setString(index++, PasswordHasher.hash(password));
            ps.setString(index++, tenantId);
            if (hasPrimary) {
                SqlIds.bind(ps, index++, UUID.fromString(primaryLinkId));
            }
            if (hasSecondary) {
                SqlIds.bind(ps, index++, UUID.fromString(secondaryLinkId));
            }
            ps.executeUpdate();
        }
    }
}
