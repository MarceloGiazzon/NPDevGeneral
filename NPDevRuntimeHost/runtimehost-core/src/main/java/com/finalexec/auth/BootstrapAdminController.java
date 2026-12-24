package com.finalexec.auth;

import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import com.finalexec.config.DefaultTenant;

/**
 * Creates the first admin user on a fresh database, replacing manual SQL-shell seeding.
 * It serves the app's home tenant ({@link DefaultTenant}) only and only while {@code identity_users} is empty for it,
 * so an anonymous caller can neither escalate once the app has a user nor create a tenant: another tenant's first
 * administrator is created by the Super User ({@code POST /api/admin/tenant-admins}).
 *
 * <p>Like {@link LoginController}, the credential table/column names are configurable so this works
 * for any app bonding its own credential concept to {@code identity::User} the same way. Any
 * additional required columns on that app's credential table (beyond user id + password hash) are
 * out of scope here -- this only covers the identity pack + minimal credential row.</p>
 */
@RestController
@ConditionalOnProperty(name = "npdev.auth.mode", havingValue = "jwt")
public class BootstrapAdminController {

    private static final String ADMIN_ROLE_NAME = "ADMIN";

    private final DataSource dataSource;
    // REG-177 fix: graceful tryResolve, not the throwing resolve() -- this bean is only gated on
    // npdev.auth.mode=jwt, NOT on the identity pack being composed, so an app that sets jwt auth
    // mode without ever composing the identity pack must still boot (guarded per-request instead,
    // mirroring the ControlPanel controllers' fix for the same regression).
    // REG-208 (B28 lift): resolved fresh from modelHolder.get() on every request rather than cached
    // at construction, so a hot model reload is observed without needing a rebuild listener.
    private final ModelHolder modelHolder;
    private final String credentialTable;
    private final String credentialUserIdColumn;
    private final String credentialPasswordColumn;

    public BootstrapAdminController(
            DataSource dataSource,
            ModelHolder modelHolder,
            @Value("${npdev.auth.login.credential-table:usuarios}") String credentialTable,
            @Value("${npdev.auth.login.credential-user-id-column:user_id}") String credentialUserIdColumn,
            @Value("${npdev.auth.login.credential-password-column:senha_hash}") String credentialPasswordColumn
    ) {
        this.dataSource = dataSource;
        this.modelHolder = modelHolder;
        this.credentialTable = credentialTable;
        this.credentialUserIdColumn = credentialUserIdColumn;
        this.credentialPasswordColumn = credentialPasswordColumn;
    }

    public record BootstrapRequest(String username, String displayName, String password, String email, String tenantId) {
    }

    @PostMapping("/api/auth/bootstrap-admin")
    public ResponseEntity<Map<String, Object>> bootstrapAdmin(@RequestBody BootstrapRequest request) {
        String tenantId = DefaultTenant.orDefault(request.tenantId());
        String username = request.username() == null ? null : request.username().trim();
        String displayName = request.displayName() == null ? null : request.displayName().trim();
        String password = request.password();

        if (username == null || username.isBlank() || displayName == null || displayName.isBlank()
                || password == null || password.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "missing_required_field"));
        }
        if (!DefaultTenant.id().equals(tenantId)) {
            return ResponseEntity.status(403).body(Map.of("error", "tenant_not_bootstrappable"));
        }
        String policyViolation = PasswordPolicy.violation(password, username);
        if (policyViolation != null) {
            return ResponseEntity.badRequest().body(PasswordPolicy.errorBody(policyViolation));
        }
        Optional<IdentityPackTableNames> resolvedIdentityTables = IdentityPackTableNames.tryResolve(modelHolder.get());
        if (resolvedIdentityTables.isEmpty()) {
            return ResponseEntity.status(503).body(Map.of("error", "identity_pack_not_composed"));
        }
        IdentityPackTableNames identityTables = resolvedIdentityTables.get();

        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (IdentityProvisioning.countUsersInTenant(connection, identityTables, tenantId) > 0) {
                    connection.rollback();
                    return ResponseEntity.status(409).body(Map.of("error", "tenant_already_bootstrapped"));
                }

                UUID userId = UUID.randomUUID();
                IdentityProvisioning.insertIdentityUser(
                        connection, identityTables, userId, username, displayName, request.email(), tenantId);

                UUID roleId = IdentityProvisioning.findOrCreateRole(
                        connection, identityTables, tenantId, ADMIN_ROLE_NAME, "Bootstrapped administrator role");
                IdentityProvisioning.insertUserRole(connection, identityTables, userId, roleId, tenantId);

                IdentityProvisioning.insertCredential(
                        connection, credentialTable, credentialUserIdColumn, credentialPasswordColumn,
                        UUID.randomUUID(), userId, password, tenantId,
                        null, null, null, null);

                connection.commit();
                return ResponseEntity.status(201).body(Map.of("username", username, "tenantId", tenantId));
            } catch (Exception exception) {
                connection.rollback();
                return ResponseEntity.status(500).body(Map.of("error", "bootstrap_failed"));
            }
        } catch (Exception exception) {
            return ResponseEntity.status(500).body(Map.of("error", "bootstrap_failed"));
        }
    }
}
