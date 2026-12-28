package com.finalexec.controlpanel;

import com.finalexec.auth.IdentityProvisioning;
import com.finalexec.config.DefaultTenant;
import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * ControlPanel action: create an Admin User for ANY tenant (new or existing), at any time -- not
 * just at first-setup. Unlike {@code CreateUserController} (ADMIN-gated, scoped to the caller's own
 * tenant, repeatable), this is
 * SUPERUSER-ONLY and deliberately does not accept a caller-supplied role name (always creates
 * {@code ADMIN}), so this endpoint can never be used to mint a peer {@code SUPERUSER} credential --
 * that only ever happens via {@link SuperUserBootstrapper} / {@code CredentialRegistryService}. It is also the only way
 * to give any tenant its first administrator; no tenant named means the app's home tenant ({@link DefaultTenant}).
 */
@RestController
@RequestMapping("/api/admin/tenant-admins")
public class ControlPanelAdminUserController {

    private static final Logger LOG = Logger.getLogger(ControlPanelAdminUserController.class.getName());

    private final ObjectProvider<DataSource> dataSourceProvider;
    private final RuntimeContextService runtimeContextService;
    // REG-177/REG-179 fix: resolved with the GRACEFUL tryResolve (not resolve), and only unwrapped
    // per-request (see create() below) -- this bean is registered unconditionally in every
    // generated app regardless of whether it composes the identity pack, so the eager, throwing
    // IdentityPackTableNames.resolve(...) this used to call here crashed Spring context startup for
    // any app without one (confirmed live: BeanCreationException -> IllegalStateException on a
    // generated sample with no identity::User concept at all). REG-208 (B28 lift): resolved fresh
    // from modelHolder.get() on every request rather than cached at construction, so a hot model
    // reload is observed without needing a rebuild listener.
    private final ModelHolder modelHolder;
    private final String credentialTable;
    private final String credentialUserIdColumn;
    private final String credentialPasswordColumn;
    private final String superUserRole;

    public ControlPanelAdminUserController(
            ObjectProvider<DataSource> dataSourceProvider,
            RuntimeContextService runtimeContextService,
            ModelHolder modelHolder,
            @Value("${npdev.auth.login.credential-table:usuarios}") String credentialTable,
            @Value("${npdev.auth.login.credential-user-id-column:user_id}") String credentialUserIdColumn,
            @Value("${npdev.auth.login.credential-password-column:senha_hash}") String credentialPasswordColumn,
            @Value("${npdev.security.super-user-role:ADMIN}") String superUserRole
    ) {
        this.dataSourceProvider = dataSourceProvider;
        this.runtimeContextService = runtimeContextService;
        // REG-208 (B28 lift): resolved FRESH per request (below), not cached -- a bean that just
        // looks the model up needs no reload listener, only a live ModelHolder.
        this.modelHolder = modelHolder;
        this.credentialTable = credentialTable;
        this.credentialUserIdColumn = credentialUserIdColumn;
        this.credentialPasswordColumn = credentialPasswordColumn;
        this.superUserRole = superUserRole;
    }

    public record CreateTenantAdminRequest(String tenantId, String username, String displayName, String password, String email) {
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(
            @RequestBody CreateTenantAdminRequest request, HttpServletRequest httpRequest
    ) {
        ExecutionContext context = runtimeContextService.currentContext(httpRequest);
        if (!context.hasRole("SUPERUSER")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden");
        }

        DataSource dataSource = dataSourceProvider.getIfAvailable();
        if (dataSource == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "ControlPanel unavailable in InMemory mode -- requires a physical database "
                            + "(H2Local/H2Server/Postgres).");
        }
        Optional<IdentityPackTableNames> resolvedIdentityTables = IdentityPackTableNames.tryResolve(modelHolder.get());
        if (resolvedIdentityTables.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "ControlPanel unavailable -- this app does not compose the identity pack.");
        }
        IdentityPackTableNames identityTables = resolvedIdentityTables.get();

        String tenantId = DefaultTenant.orDefault(request.tenantId());
        String username = request.username() == null ? null : request.username().trim();
        String displayName = request.displayName() == null ? null : request.displayName().trim();
        String password = request.password();

        if (username == null || username.isBlank()
                || displayName == null || displayName.isBlank() || password == null || password.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "missing_required_field"));
        }
        String policyViolation = com.finalexec.auth.PasswordPolicy.violation(password, username);
        if (policyViolation != null) {
            return ResponseEntity.badRequest().body(com.finalexec.auth.PasswordPolicy.errorBody(policyViolation));
        }

        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (IdentityProvisioning.usernameTaken(connection, identityTables, tenantId, username)) {
                    connection.rollback();
                    return ResponseEntity.status(409).body(Map.of("error", "username_taken"));
                }

                UUID userId = IdentityProvisioning.createAdministrator(
                        connection, identityTables, credentialTable, credentialUserIdColumn, credentialPasswordColumn,
                        username, displayName, request.email(), password, tenantId,
                        "Created via ControlPanel /api/admin/tenant-admins", superUserRole);

                connection.commit();
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("userId", userId.toString());
                body.put("username", username);
                body.put("tenantId", tenantId);
                body.put("roleName", IdentityProvisioning.ADMIN_ROLE_NAME);
                return ResponseEntity.status(201).body(body);
            } catch (Exception exception) {
                connection.rollback();
                return creationFailed(tenantId, exception);
            }
        } catch (Exception exception) {
            return creationFailed(tenantId, exception);
        }
    }

    /** The caller gets a fixed code; why it failed goes to the log (never the password, which no SQL carries). */
    private static ResponseEntity<Map<String, Object>> creationFailed(String tenantId, Exception cause) {
        LOG.log(Level.WARNING, "create_tenant_admin_failed for tenant '" + tenantId + "'", cause);
        return ResponseEntity.status(500).body(Map.of("error", "create_tenant_admin_failed"));
    }
}
