package com.finalexec.api;

import com.finalexec.auth.InvitationController;
import com.finalexec.auth.mfa.MfaTables;
import com.finalexec.config.ModelHolder;
import com.finalexec.controlpanel.TenantUserDirectory;
import com.finalexec.controlpanel.TenantUserDirectory.Account;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledRole;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.audit.AuditRecord;
import com.npdev.kernel.auth.RolePermissions;
import com.npdev.kernel.ports.AuditLogStore;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The tenant administrator's Users screen ({@code static/users.html}): list the people of the caller's OWN
 * workspace, invite them, change their roles, deactivate and reactivate them, reset two-step sign-in and end
 * their sessions. The platform operator's cross-tenant counterpart is
 * {@code com.finalexec.controlpanel.ControlPanelTenantUsersController} (SUPERUSER only).
 *
 * <p>Authorization rules, all enforced here and pinned by {@code AppUsersControllerTest}:</p>
 * <ul>
 *   <li>The tenant is the caller's own. No request names a tenant, and a user id of another tenant is "not found".</li>
 *   <li>The caller must be an ACTIVE identity user who holds ADMIN <em>in the database</em>. Token claims are
 *       not enough: they stay in force after a role is removed or an account is switched off.</li>
 *   <li>SUPERUSER is never offered or granted. A stored SUPERUSER role row grants nothing (the platform operator
 *       signs in with a credential, not with an identity user), so it protects nothing either: an account that
 *       carries one is managed like any other.</li>
 *   <li>Nobody deactivates themselves, removes their own ADMIN, resets their own two-step sign-in (that
 *       requires password and code, on the Security page) or ends their own sessions here. One active
 *       administrator therefore always remains; concurrent changes are serialized
 *       ({@link TenantUserDirectory#lockAdministrators}).</li>
 *   <li>Every change, and every change refused by one of these rules, is written to the audit log.</li>
 * </ul>
 * <p>CSRF: a cookie-carried credential needs {@code X-NPDev-Request} on every state-changing method
 * ({@code JwtBearerAuthFilter}). Available only with {@code npdev.auth.mode=jwt}: without sign-in there are
 * no users to manage, and an app with authentication off treats every caller as ADMIN.</p>
 */
@RestController
@RequestMapping("/api/app-users")
public class AppUsersController {

    private static final Logger LOG = Logger.getLogger(AppUsersController.class.getName());
    private static final String ADMIN = TenantUserDirectory.ADMIN_ROLE;
    /** Platform roles: never offered, never granted, and a stored row of one counts for nothing. */
    private static final Set<String> PLATFORM_ROLES = Set.of("SUPERUSER");
    private static final int PAGE_LIMIT = 200;

    private final ObjectProvider<DataSource> dataSourceProvider;
    private final RuntimeContextService runtimeContextService;
    private final ModelHolder modelHolder;
    private final AuditLogStore auditLogStore;
    private final ObjectProvider<InvitationController> invitations;
    private final String authMode;

    public AppUsersController(
            ObjectProvider<DataSource> dataSourceProvider,
            RuntimeContextService runtimeContextService,
            ModelHolder modelHolder,
            AuditLogStore auditLogStore,
            ObjectProvider<InvitationController> invitations,
            @Value("${npdev.auth.mode:apikey}") String authMode
    ) {
        this.dataSourceProvider = dataSourceProvider;
        this.runtimeContextService = runtimeContextService;
        this.modelHolder = modelHolder;
        this.auditLogStore = auditLogStore;
        this.invitations = invitations;
        this.authMode = authMode;
    }

    /**
     * {@code roleNames} and {@code roleName} are what {@code /api/auth/*} calls the same list; they are read only so that
     * a caller who sends one here is told, instead of the roles silently being none.
     */
    public record RolesRequest(List<String> roles, Object roleNames, Object roleName) {
        public RolesRequest(List<String> roles) {
            this(roles, null, null);
        }
    }

    public record InvitationRequest(
            String email, String displayName, List<String> roles, Object roleNames, Object roleName) {
        public InvitationRequest(String email, String displayName, List<String> roles) {
            this(email, displayName, roles, null, null);
        }
    }

    @GetMapping
    public Map<String, Object> list(
            @RequestParam(name = "q", required = false) String search, HttpServletRequest httpRequest) {
        Session session = session(httpRequest);
        String tenantId = session.tenantId();
        try (Connection connection = session.dataSource().getConnection()) {
            Account me = requireAdministrator(connection, session);
            TenantUserDirectory directory = session.directory();
            List<Account> accounts = directory.list(connection, tenantId, search, PAGE_LIMIT);
            boolean truncated = accounts.size() > PAGE_LIMIT;
            Map<UUID, Instant> signIns = directory.lastSignIns(connection, tenantId);
            Set<UUID> twoStep = directory.twoStepUsers(connection, tenantId);
            List<Map<String, Object>> users = new ArrayList<>();
            for (Account account : truncated ? accounts.subList(0, PAGE_LIMIT) : accounts) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("userId", account.id().toString());
                row.put("username", account.username());
                row.put("displayName", account.displayName());
                row.put("email", account.email());
                row.put("active", account.active());
                row.put("roles", account.roles());
                Instant lastSignIn = signIns.get(account.id());
                row.put("lastSignInAt", lastSignIn == null ? null : lastSignIn.toString());
                row.put("twoStep", twoStep.contains(account.id()));
                row.put("self", account.id().equals(me.id()));
                users.add(row);
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("users", users);
            body.put("truncated", truncated);
            body.put("assignableRoles", assignableRoles());
            body.put("twoStepAvailable", directory.twoStepAvailable());
            return body;
        } catch (Refusal refusal) {
            throw new ResponseStatusException(refusal.status, refusal.code);
        } catch (SQLException exception) {
            LOG.log(Level.WARNING, "Listing users failed", exception);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "users_list_failed");
        }
    }

    @PostMapping("/invitations")
    public ResponseEntity<Map<String, Object>> invite(
            @RequestBody InvitationRequest request, HttpServletRequest httpRequest) {
        Session session = session(httpRequest);
        if (request != null) {
            ResponseEntity<Map<String, Object>> misnamed = misnamedRoles(request.roleNames(), request.roleName());
            if (misnamed != null) {
                return misnamed;
            }
        }
        String email = request == null || request.email() == null ? "" : request.email().trim();
        List<String> requested = request == null ? null : request.roles();
        List<String> roles;
        try (Connection connection = session.dataSource().getConnection()) {
            requireAdministrator(connection, session);
            roles = assignable(requested);
        } catch (Refusal refusal) {
            audit(session, "invite", email, "DENY", refusal.code, Map.of("roles", String.valueOf(requested)));
            return refusal.response();
        } catch (SQLException exception) {
            LOG.log(Level.WARNING, "Invitation failed", exception);
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "invite_failed");
        }
        InvitationController invitation = invitations.getIfAvailable();
        if (invitation == null) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "invite_unavailable");
        }
        ResponseEntity<Map<String, Object>> response = invitation.invite(
                new InvitationController.InviteRequest(
                        email, null, request == null ? null : request.displayName(), roles, null, null),
                httpRequest);
        if (response.getStatusCode().is2xxSuccessful()) {
            audit(session, "invite", email, "OK", null, Map.of("roles", String.join(",", roles)));
        }
        return response;
    }

    /** A new link for someone who has not signed in yet (a pending invitation), never for a working account. */
    @PostMapping("/{userId}/invitation")
    public ResponseEntity<Map<String, Object>> inviteAgain(
            @PathVariable String userId, HttpServletRequest httpRequest) {
        Session session = session(httpRequest);
        Account target = null;
        try (Connection connection = session.dataSource().getConnection()) {
            requireAdministrator(connection, session);
            target = target(connection, session, userId);
            if (!target.active()) {
                throw new Refusal(HttpStatus.CONFLICT, "account_inactive");
            }
            Optional<String> pending = session.directory()
                    .invitationRefusal(connection, modelHolder.get(), session.tenantId(), target.id());
            if (pending.isPresent()) {
                throw new Refusal(HttpStatus.CONFLICT, pending.get());
            }
        } catch (Refusal refusal) {
            audit(session, "invite_again", target == null ? userId : target.username(), "DENY", refusal.code, Map.of());
            return refusal.response();
        } catch (SQLException exception) {
            LOG.log(Level.WARNING, "Invitation failed", exception);
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "invite_failed");
        }
        InvitationController invitation = invitations.getIfAvailable();
        if (invitation == null) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "invite_unavailable");
        }
        ResponseEntity<Map<String, Object>> response = invitation.resend(target.username(), httpRequest);
        if (response.getStatusCode().is2xxSuccessful()) {
            audit(session, "invite_again", target.username(), "OK", null, Map.of());
        }
        return response;
    }

    /** Replaces the roles this screen manages; roles it does not offer (an old, undeclared one) stay as they are. */
    @PutMapping("/{userId}/roles")
    public ResponseEntity<Map<String, Object>> changeRoles(
            @PathVariable String userId, @RequestBody RolesRequest request, HttpServletRequest httpRequest) {
        if (request != null) {
            ResponseEntity<Map<String, Object>> misnamed = misnamedRoles(request.roleNames(), request.roleName());
            if (misnamed != null) {
                return misnamed;
            }
        }
        return change(httpRequest, userId, "roles", (connection, session, me, target, outcome) -> {
            outcome.detail.put("requested", String.valueOf(request == null ? null : request.roles()));
            List<String> wanted = assignable(request == null ? null : request.roles());
            List<String> offered = assignableRoles();
            List<String> remove = target.roles().stream()
                    .filter(role -> containsIgnoringCase(offered, role) && !containsIgnoringCase(wanted, role))
                    .toList();
            List<String> add = wanted.stream().filter(role -> !target.holds(role)).toList();
            List<String> after = new ArrayList<>(target.roles());
            after.removeAll(remove);
            after.addAll(add);
            // This screen always leaves a user one explicit role that grants something.
            if (after.stream().allMatch(AppUsersController::isPlatformRole)) {
                throw new Refusal(HttpStatus.BAD_REQUEST, "role_required");
            }
            if (target.holds(ADMIN) && !containsIgnoringCase(after, ADMIN)) {
                requireAnotherAdministrator(connection, session, target);
                if (target.id().equals(me.id())) {
                    throw new Refusal(HttpStatus.CONFLICT, "cannot_remove_own_admin");
                }
            }
            session.directory().changeRoles(connection, session.tenantId(), target.id(), remove, add);
            outcome.detail.put("before", String.join(",", target.roles()));
            outcome.detail.put("after", String.join(",", after));
        });
    }

    @PostMapping("/{userId}/deactivate")
    public ResponseEntity<Map<String, Object>> deactivate(
            @PathVariable String userId, HttpServletRequest httpRequest) {
        return change(httpRequest, userId, "deactivate", (connection, session, me, target, outcome) -> {
            if (target.holds(ADMIN)) {
                requireAnotherAdministrator(connection, session, target);
            }
            if (target.id().equals(me.id())) {
                throw new Refusal(HttpStatus.CONFLICT, "cannot_deactivate_self");
            }
            session.directory().setActive(connection, session.tenantId(), target.id(), false);
            outcome.endedSessions = session.directory().endSessions(connection, session.tenantId(), target.id());
        });
    }

    @PostMapping("/{userId}/reactivate")
    public ResponseEntity<Map<String, Object>> reactivate(
            @PathVariable String userId, HttpServletRequest httpRequest) {
        return change(httpRequest, userId, "reactivate", (connection, session, me, target, outcome) ->
                session.directory().setActive(connection, session.tenantId(), target.id(), true));
    }

    @PostMapping("/{userId}/reset-two-step")
    public ResponseEntity<Map<String, Object>> resetTwoStep(
            @PathVariable String userId, HttpServletRequest httpRequest) {
        return change(httpRequest, userId, "reset_two_step", (connection, session, me, target, outcome) -> {
            if (!session.directory().twoStepAvailable()) {
                throw new Refusal(HttpStatus.CONFLICT, "two_step_unavailable");
            }
            if (target.id().equals(me.id())) {
                throw new Refusal(HttpStatus.CONFLICT, "cannot_reset_own_two_step");
            }
            session.directory().removeTwoStep(connection, session.tenantId(), target.id());
        });
    }

    @PostMapping("/{userId}/end-sessions")
    public ResponseEntity<Map<String, Object>> endSessions(
            @PathVariable String userId, HttpServletRequest httpRequest) {
        return change(httpRequest, userId, "end_sessions", (connection, session, me, target, outcome) -> {
            if (target.id().equals(me.id())) {
                throw new Refusal(HttpStatus.CONFLICT, "cannot_end_own_sessions");
            }
            outcome.endedSessions = session.directory().endSessions(connection, session.tenantId(), target.id());
        });
    }

    // ------------------------------------------------------------------------------------------ plumbing

    /** One change to one user, inside a transaction that holds the tenant's administrator lock. */
    private interface Change {
        void apply(Connection connection, Session session, Account me, Account target, Outcome outcome)
                throws Exception;
    }

    /** What a change leaves behind: audit details, and the sessions to forget after the commit. */
    private static final class Outcome {
        private final Map<String, String> detail = new LinkedHashMap<>();
        private List<String> endedSessions = List.of();
    }

    private record Session(ExecutionContext context, DataSource dataSource, TenantUserDirectory directory) {
        private String tenantId() {
            return context.tenantId();
        }
    }

    private static final class Refusal extends RuntimeException {
        private final HttpStatus status;
        private final String code;

        private Refusal(HttpStatus status, String code) {
            super(code, null, false, false);
            this.status = status;
            this.code = code;
        }

        private ResponseEntity<Map<String, Object>> response() {
            return error(status, code);
        }
    }

    private ResponseEntity<Map<String, Object>> change(
            HttpServletRequest httpRequest, String userId, String action, Change change) {
        Session session = session(httpRequest);
        Outcome outcome = new Outcome();
        String username = null;
        try (Connection connection = session.dataSource().getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                // Lock first, then read: the caller may have lost ADMIN while waiting.
                session.directory().lockAdministrators(connection, session.tenantId());
                Account me = requireAdministrator(connection, session);
                Account target = target(connection, session, userId);
                username = target.username();
                change.apply(connection, session, me, target, outcome);
                connection.commit();
            } catch (Exception exception) {
                connection.rollback();
                throw exception;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (Refusal refusal) {
            audit(session, action, username == null ? userId : username, "DENY", refusal.code, outcome.detail);
            return refusal.response();
        } catch (Exception exception) {
            LOG.log(Level.WARNING, "User change '" + action + "' failed", exception);
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "user_change_failed");
        }
        TenantUserDirectory.forgetSessions(session.tenantId(), outcome.endedSessions);
        audit(session, action, username, "OK", null, outcome.detail);
        return ResponseEntity.ok(Map.of("ok", true, "username", username));
    }

    /** Everything that needs no database read; {@link #requireAdministrator} finishes the authorization. */
    private Session session(HttpServletRequest httpRequest) {
        if (!"jwt".equalsIgnoreCase(authMode == null ? "" : authMode.trim())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "not_available");
        }
        ExecutionContext context = runtimeContextService.currentContext(httpRequest);
        if (!context.hasRole(ADMIN)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden");
        }
        DataSource dataSource = dataSourceProvider.getIfAvailable();
        if (dataSource == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "database_unavailable");
        }
        CompiledModel model = modelHolder.get();
        IdentityPackTableNames tables = IdentityPackTableNames.tryResolve(model).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "identity_pack_not_composed"));
        return new Session(context, dataSource, new TenantUserDirectory(tables, MfaTables.userMfaTable(model)));
    }

    private static Account requireAdministrator(Connection connection, Session session) throws SQLException {
        return session.directory()
                .findByUsername(connection, session.tenantId(), session.context().actorId())
                .filter(account -> account.active() && account.holds(ADMIN))
                .orElseThrow(() -> new Refusal(HttpStatus.FORBIDDEN, "forbidden"));
    }

    private static Account target(Connection connection, Session session, String userId) throws SQLException {
        UUID id;
        try {
            id = UUID.fromString(userId);
        } catch (IllegalArgumentException notAnId) {
            throw new Refusal(HttpStatus.NOT_FOUND, "user_not_found");
        }
        return session.directory().find(connection, session.tenantId(), id)
                .orElseThrow(() -> new Refusal(HttpStatus.NOT_FOUND, "user_not_found"));
    }

    private static boolean isPlatformRole(String role) {
        String key = RolePermissions.normalizeRoleName(role);
        return key != null && PLATFORM_ROLES.contains(key);
    }

    private static void requireAnotherAdministrator(Connection connection, Session session, Account target)
            throws SQLException {
        if (target.active()
                && session.directory().activeAdministratorsBesides(connection, session.tenantId(), target.id()) == 0) {
            throw new Refusal(HttpStatus.CONFLICT, "last_admin");
        }
    }

    /** The roles the app declares plus USER and ADMIN, never a platform role. */
    private List<String> assignableRoles() {
        Map<String, String> roles = new LinkedHashMap<>();
        for (CompiledRole role : modelHolder.get().getRoles()) {
            String key = RolePermissions.normalizeRoleName(role.name());
            if (key != null && !PLATFORM_ROLES.contains(key)) {
                roles.putIfAbsent(key, role.name());
            }
        }
        roles.putIfAbsent("USER", "USER");
        roles.putIfAbsent(ADMIN, ADMIN);
        return List.copyOf(roles.values());
    }

    /** The requested names in the app's own spelling; anything else refuses the whole request. */
    private List<String> assignable(List<String> requested) {
        List<String> offered = assignableRoles();
        List<String> roles = new ArrayList<>();
        for (String raw : requested == null ? List.<String>of() : requested) {
            String role = offered.stream()
                    .filter(name -> raw != null && name.equalsIgnoreCase(raw.trim()))
                    .findFirst()
                    .orElseThrow(() -> new Refusal(HttpStatus.BAD_REQUEST, "role_not_allowed"));
            if (!roles.contains(role)) {
                roles.add(role);
            }
        }
        return roles;
    }

    private static boolean containsIgnoringCase(List<String> roles, String role) {
        return roles.stream().anyMatch(role::equalsIgnoreCase);
    }

    private void audit(Session session, String action, String username, String outcome, String reason,
                       Map<String, String> detail) {
        Map<String, String> tags = new LinkedHashMap<>(detail);
        tags.put("targetUser", username);
        try {
            auditLogStore.append(AuditRecord.create(
                    session.tenantId(), session.context().actorId(), session.context().roles(),
                    "tenant_user." + action, "identity_user", username, outcome, reason, tags, Map.of()));
        } catch (RuntimeException exception) {
            // The change is already committed: answering 500 here would invite a second, different change.
            LOG.log(Level.SEVERE, "AUDIT RECORD LOST: tenant_user." + action + " " + outcome + " tenant="
                    + session.tenantId() + " actor=" + session.context().actorId() + " target=" + username, exception);
        }
    }

    /** The page reads a refusal's code from the body; a bare {@code ResponseStatusException} carries none. */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> refused(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).body(Map.of("error", String.valueOf(exception.getReason())));
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String code) {
        return ResponseEntity.status(status).body(Map.of("error", code));
    }

    /** 400 for a role list sent under the name {@code /api/auth/*} uses; {@code null} when neither name was sent. */
    private static ResponseEntity<Map<String, Object>> misnamedRoles(Object roleNames, Object roleName) {
        if (roleNames == null && roleName == null) {
            return null;
        }
        return ResponseEntity.badRequest().body(Map.of(
                "error", "unknown_field", "field", roleNames != null ? "roleNames" : "roleName",
                "expected", "roles"));
    }
}
