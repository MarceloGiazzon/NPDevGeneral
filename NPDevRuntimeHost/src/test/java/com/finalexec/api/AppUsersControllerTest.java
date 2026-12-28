package com.finalexec.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.auth.IdentityAwareContextResolver;
import com.finalexec.auth.InvitationController;
import com.finalexec.auth.JwtSigner;
import com.finalexec.config.JwtBearerAuthFilter;
import com.finalexec.config.ModelHolder;
import com.finalexec.controlpanel.DeactivatedUserAccessFilter;
import com.finalexec.controlpanel.SuperUserCredentialAuthFilter;
import com.npdev.adapters.audit.inproc.InProcAuditLogStore;
import com.npdev.adapters.authcontext.jwt.JwtAuthenticatedContextResolver;
import com.npdev.adapters.runtime.validation.RuntimeSettings;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledRole;
import com.npdev.generated.runtime.config.RuntimeApiKeyAuthFilter;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.audit.AuditRecord;
import com.npdev.kernel.ports.AuditQuery;
import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The tenant administrator's Users screen. Almost every test here is a refusal: what a tenant administrator, a
 * plain user, a stale token or another tenant must NOT be able to do.
 */
class AppUsersControllerTest {

    private static final String ACME = "acme";
    private static final String GLOBEX = "globex";

    private DataSource dataSource;
    private ObjectProvider<DataSource> dataSources;
    private InProcAuditLogStore auditLogStore;
    private final RuntimeContextService runtimeContextService = mock(RuntimeContextService.class);
    private final InvitationController invitation = mock(InvitationController.class);
    private UUID admin;
    private UUID worker;
    private UUID foreigner;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new DriverManagerDataSource("jdbc:h2:mem:appusers"
                + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000");
        dataSources = provider(dataSource);
        auditLogStore = new InProcAuditLogStore();
        createSchema();
        admin = user(ACME, "admin-one", true, "ADMIN");
        worker = user(ACME, "worker", true, "USER");
        foreigner = user(GLOBEX, "foreigner", true, "ADMIN");
        when(runtimeContextService.currentContext(any())).thenAnswer(call -> contextOf(call.getArgument(0)));
    }

    // ------------------------------------------------------------------------------------------ who may call

    @Test
    void listShowsOnlyTheCallersTenant() throws Exception {
        session(worker, ACME);

        Map<String, Object> body = controller().list(null, as("admin-one"));

        List<Map<String, Object>> users = rows(body);
        assertEquals(List.of("admin-one", "worker"), users.stream().map(row -> row.get("username")).toList());
        assertEquals(List.of("Manager", "USER", "ADMIN"), body.get("assignableRoles"),
                "the app's roles plus USER and ADMIN, never the platform role the model declares");
        assertEquals(true, users.get(0).get("self"));
        assertNull(users.get(0).get("lastSignInAt"));
        assertNotNull(users.get(1).get("lastSignInAt"));
        assertEquals(List.of("USER"), users.get(1).get("roles"));
        assertEquals(List.of("worker"),
                rows(controller().list("WORK", as("admin-one"))).stream().map(row -> row.get("username")).toList());
        assertTrue(rows(controller().list("%", as("admin-one"))).isEmpty(), "% is text, not a wildcard");
    }

    @Test
    void aCallerWithoutTheAdminRoleIsRefused() {
        ResponseStatusException list = assertThrows(ResponseStatusException.class,
                () -> controller().list(null, as("worker", "USER")));
        ResponseStatusException change = assertThrows(ResponseStatusException.class,
                () -> controller().deactivate(admin.toString(), as("worker", "USER")));

        assertEquals(403, list.getStatusCode().value());
        assertEquals(403, change.getStatusCode().value());
    }

    @Test
    void theAdminClaimInATokenIsNotEnough() throws Exception {
        UUID formerAdmin = user(ACME, "former-admin", false, "ADMIN");

        // worker: an old token from before the role was removed. former-admin: deactivated since sign-in.
        for (String stale : List.of("worker", "former-admin", "nobody")) {
            ResponseStatusException list = assertThrows(ResponseStatusException.class,
                    () -> controller().list(null, as(stale)), stale);
            assertEquals(403, list.getStatusCode().value(), stale);
            refused(403, "forbidden", controller().deactivate(admin.toString(), as(stale)));
            refused(403, "forbidden", controller().changeRoles(worker.toString(), roles("ADMIN"), as(stale)));
            refused(403, "forbidden", controller().invite(invite("Manager"), as(stale)));
        }
        assertTrue(active(admin));
        assertFalse(active(formerAdmin));
        assertEquals(List.of("USER"), rolesOf(worker));
        verify(invitation, never()).invite(any(), any());
        assertTrue(audit().stream().allMatch(record -> "DENY".equals(record.outcome())));
        assertFalse(audit().isEmpty());
    }

    @Test
    void anotherTenantsUserDoesNotExist() throws Exception {
        for (String id : List.of(foreigner.toString(), "not-an-id", UUID.randomUUID().toString())) {
            refused(404, "user_not_found", controller().deactivate(id, as("admin-one")));
            refused(404, "user_not_found", controller().reactivate(id, as("admin-one")));
            refused(404, "user_not_found", controller().changeRoles(id, roles("USER"), as("admin-one")));
            refused(404, "user_not_found", controller().resetTwoStep(id, as("admin-one")));
            refused(404, "user_not_found", controller().endSessions(id, as("admin-one")));
            refused(404, "user_not_found", controller().inviteAgain(id, as("admin-one")));
        }
        assertTrue(active(foreigner));
        assertEquals(List.of("ADMIN"), rolesOf(foreigner));
        assertEquals(0, number("SELECT token_version FROM identity_users WHERE id = ?", foreigner));
    }

    @Test
    void theAdministratorOfOneTenantIsNobodyInAnother() {
        MockHttpServletRequest elsewhere = as("admin-one");
        elsewhere.removeHeader("T-Tenant");
        elsewhere.addHeader("T-Tenant", GLOBEX);

        refused(403, "forbidden", controller().deactivate(foreigner.toString(), elsewhere));
    }

    @Test
    void notAvailableWithoutSignInOrIdentity() {
        for (String mode : List.of("disabled", "apikey", "")) {
            ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                    () -> controller(mode, model()).list(null, as("admin-one")), mode);
            assertEquals(404, exception.getStatusCode().value(), mode);
            assertThrows(ResponseStatusException.class,
                    () -> controller(mode, model()).deactivate(worker.toString(), as("admin-one")), mode);
        }
        ResponseStatusException noPack = assertThrows(ResponseStatusException.class,
                () -> controller("jwt", new CompiledModel("test", "1.0.0", Map.of())).list(null, as("admin-one")));
        assertEquals(503, noPack.getStatusCode().value());
    }

    // ------------------------------------------------------------------------------------------ no escalation

    @Test
    void theSuperUserRoleCanNeitherBeGrantedNorInvited() throws Exception {
        for (String spelling : List.of("SUPERUSER", "superuser", " SuperUser ", "NOT_A_ROLE", "")) {
            refused(400, "role_not_allowed",
                    controller().changeRoles(worker.toString(), roles("USER", spelling), as("admin-one")));
            refused(400, "role_not_allowed", controller().invite(invite(spelling), as("admin-one")));
        }
        assertEquals(List.of("USER"), rolesOf(worker));
        assertEquals(0, number("SELECT COUNT(*) FROM identity_roles WHERE UPPER(name) = 'SUPERUSER'"));
        verify(invitation, never()).invite(any(), any());
    }

    /** A stored SUPERUSER row grants nothing, so nobody can use it to make an account untouchable. */
    @Test
    void aSuperUserRowDoesNotShieldAnAccount() throws Exception {
        UUID shielded = user(ACME, "shielded", true, "SUPERUSER", "ADMIN");
        String id = shielded.toString();

        assertEquals(200, controller().endSessions(id, as("admin-one")).getStatusCode().value());
        assertEquals(200, controller().changeRoles(id, roles("USER"), as("admin-one")).getStatusCode().value());
        assertEquals(List.of("SUPERUSER", "USER"), rolesOf(shielded));
        assertEquals(200, controller().deactivate(id, as("admin-one")).getStatusCode().value());
        assertFalse(active(shielded));
        refused(400, "role_required", controller().changeRoles(id, roles(), as("admin-one")));
        assertEquals(List.of("SUPERUSER", "USER"), rolesOf(shielded));
    }

    // ------------------------------------------------------------------------------------------ never locked out

    @Test
    void theOnlyAdministratorCannotBeRemoved() throws Exception {
        refused(409, "last_admin", controller().deactivate(admin.toString(), as("admin-one")));
        refused(409, "last_admin", controller().changeRoles(admin.toString(), roles("USER"), as("admin-one")));

        assertTrue(active(admin));
        assertEquals(List.of("ADMIN"), rolesOf(admin));
    }

    @Test
    void nobodyRemovesTheirOwnAccess() throws Exception {
        user(ACME, "admin-two", true, "ADMIN");
        String me = admin.toString();

        refused(409, "cannot_deactivate_self", controller().deactivate(me, as("admin-one")));
        refused(409, "cannot_remove_own_admin", controller().changeRoles(me, roles("USER"), as("admin-one")));
        refused(409, "cannot_reset_own_two_step", controller().resetTwoStep(me, as("admin-one")));
        refused(409, "cannot_end_own_sessions", controller().endSessions(me, as("admin-one")));
        assertTrue(active(admin));
        assertEquals(List.of("ADMIN"), rolesOf(admin));
        assertEquals(200, controller().changeRoles(me, roles("ADMIN", "manager"), as("admin-one"))
                .getStatusCode().value(), "adding a role to oneself takes nothing away");
    }

    @Test
    void aUserAlwaysKeepsAtLeastOneRole() throws Exception {
        refused(400, "role_required", controller().changeRoles(worker.toString(), roles(), as("admin-one")));
        refused(400, "role_required", controller().changeRoles(
                worker.toString(), new AppUsersController.RolesRequest(null), as("admin-one")));

        assertEquals(List.of("USER"), rolesOf(worker));
    }

    /** {@code roleNames} is what /api/auth/* calls the list: here it is refused, never read as "no roles". */
    @Test
    void aRoleListUnderTheOtherRoutesNameIsRefused() throws Exception {
        ObjectMapper json = new ObjectMapper();
        for (String field : List.of("roleNames", "roleName")) {
            AppUsersController.InvitationRequest invitationRequest = json.readValue(
                    "{\"email\":\"someone@example.test\",\"" + field + "\":[\"ADMIN\"]}",
                    AppUsersController.InvitationRequest.class);
            AppUsersController.RolesRequest rolesRequest = json.readValue(
                    "{\"" + field + "\":[\"manager\"]}", AppUsersController.RolesRequest.class);

            for (ResponseEntity<Map<String, Object>> response : List.of(
                    controller().invite(invitationRequest, as("admin-one")),
                    controller().changeRoles(worker.toString(), rolesRequest, as("admin-one")))) {
                refused(400, "unknown_field", response);
                assertEquals(field, response.getBody().get("field"));
                assertEquals("roles", response.getBody().get("expected"));
            }
        }
        verifyNoInteractions(invitation);
        assertEquals(List.of("USER"), rolesOf(worker));
    }

    @Test
    void twoAdministratorsCannotDeactivateEachOtherAtTheSameMoment() throws Exception {
        UUID second = user(ACME, "admin-two", true, "ADMIN");
        AppUsersController controller = controller();
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (Connection holder = dataSource.getConnection()) {
            // Hold the lock both changes must take, so both are under way before either can decide.
            holder.setAutoCommit(false);
            try (PreparedStatement ps = holder.prepareStatement(
                    "UPDATE identity_roles SET name = name WHERE tenant_id = 'acme' AND UPPER(name) = 'ADMIN'")) {
                assertEquals(1, ps.executeUpdate());
            }
            Future<ResponseEntity<Map<String, Object>>> first =
                    threads.submit(() -> controller.deactivate(second.toString(), as("admin-one")));
            Future<ResponseEntity<Map<String, Object>>> other =
                    threads.submit(() -> controller.deactivate(admin.toString(), as("admin-two")));
            Thread.sleep(500);
            assertFalse(first.isDone() || other.isDone(), "both wait for the administrators lock");
            holder.commit();

            List<Integer> statuses = new ArrayList<>(List.of(
                    first.get(30, TimeUnit.SECONDS).getStatusCode().value(),
                    other.get(30, TimeUnit.SECONDS).getStatusCode().value()));
            statuses.sort(Integer::compareTo);
            assertEquals(List.of(200, 403), statuses, "the loser is no longer an active administrator");
        } finally {
            threads.shutdownNow();
        }
        assertEquals(1, (active(admin) ? 1 : 0) + (active(second) ? 1 : 0));
    }

    // ------------------------------------------------------------------------------------------ what it does

    @Test
    void changingRolesLeavesUndeclaredOnesAndIsAudited() throws Exception {
        grant(ACME, worker, "Legacy");

        assertEquals(200, controller().changeRoles(worker.toString(), roles("manager"), as("admin-one"))
                .getStatusCode().value());

        assertEquals(List.of("Legacy", "Manager"), rolesOf(worker), "stored in the app's own spelling");
        AuditRecord record = audited("tenant_user.roles");
        assertEquals("OK", record.outcome());
        assertEquals("worker", record.resourceId());
        assertEquals("admin-one", record.actorId());
        assertEquals(ACME, record.tenantId());
        assertEquals("Legacy,Manager", record.tags().get("after"));
    }

    @Test
    void deactivateEndsEverySignInAndReactivateKeepsOldOnesDead() throws Exception {
        session(worker, ACME);

        assertEquals(200, controller().deactivate(worker.toString(), as("admin-one")).getStatusCode().value());

        assertFalse(active(worker));
        assertEquals(1, number("SELECT token_version FROM identity_users WHERE id = ?", worker));
        assertEquals(0, number("SELECT COUNT(*) FROM identity_user_sessions WHERE user_id = ? AND revoked_at IS NULL",
                worker));
        audited("tenant_user.deactivate");

        assertEquals(200, controller().reactivate(worker.toString(), as("admin-one")).getStatusCode().value());

        assertTrue(active(worker));
        assertEquals(1, number("SELECT token_version FROM identity_users WHERE id = ?", worker));
        audited("tenant_user.reactivate");
    }

    @Test
    void endingSessionsAndResettingTwoStepAffectOnlyThatUser() throws Exception {
        session(worker, ACME);
        session(admin, ACME);
        for (UUID id : List.of(worker, admin)) {
            execute("INSERT INTO identity_user_mfa (user_id, tenant_id, enabled_at) VALUES (?, ?, ?)",
                    id, ACME, Timestamp.from(Instant.now()));
        }
        assertEquals(true, rows(controller().list(null, as("admin-one"))).get(1).get("twoStep"));

        assertEquals(200, controller().endSessions(worker.toString(), as("admin-one")).getStatusCode().value());
        assertEquals(200, controller().resetTwoStep(worker.toString(), as("admin-one")).getStatusCode().value());

        assertEquals(0, number("SELECT COUNT(*) FROM identity_user_sessions WHERE user_id = ? AND revoked_at IS NULL",
                worker));
        assertEquals(1, number("SELECT COUNT(*) FROM identity_user_sessions WHERE user_id = ? AND revoked_at IS NULL",
                admin));
        assertEquals(0, number("SELECT COUNT(*) FROM identity_user_mfa WHERE user_id = ?", worker));
        assertEquals(1, number("SELECT COUNT(*) FROM identity_user_mfa WHERE user_id = ?", admin));
    }

    @Test
    void invitingUsesTheSignInInvitationAndASecondOneIsOnlyForSomeoneWhoNeverSignedIn() throws Exception {
        when(invitation.invite(any(), any())).thenReturn(ResponseEntity.status(201).body(Map.of("status", "invited")));
        when(invitation.resend(any(), any())).thenReturn(ResponseEntity.ok(Map.of("status", "invited")));
        UUID newcomer = user(ACME, "newcomer", true, "USER");
        invitationToken(newcomer, ACME, false);
        invitationToken(worker, ACME, false);
        session(worker, ACME);

        assertEquals(201, controller().invite(invite("manager"), as("admin-one")).getStatusCode().value());
        verify(invitation).invite(argThat(request -> List.of("Manager").equals(request.roleNames())), any());
        audited("tenant_user.invite");

        assertEquals(200, controller().inviteAgain(newcomer.toString(), as("admin-one")).getStatusCode().value());
        refused(409, "already_signed_in", controller().inviteAgain(worker.toString(), as("admin-one")));
        execute("UPDATE identity_users SET active = FALSE WHERE id = ?", newcomer);
        refused(409, "account_inactive", controller().inviteAgain(newcomer.toString(), as("admin-one")));
        verify(invitation, times(1)).resend(any(), any());
    }

    @Test
    void anAccountThatIsNotAPendingInvitationGetsNoNewLink() throws Exception {
        UUID accepted = user(ACME, "accepted", true, "USER");
        invitationToken(accepted, ACME, true);
        UUID byHand = user(ACME, "by-hand", true, "USER");

        refused(409, "already_signed_in", controller().inviteAgain(accepted.toString(), as("admin-one")));
        refused(409, "no_pending_invitation", controller().inviteAgain(byHand.toString(), as("admin-one")));
        verify(invitation, never()).resend(any(), any());
    }

    @Test
    void invitingAgainIsRefusedWhenTheSignInHistoryCannotBeRead() throws Exception {
        UUID newcomer = user(ACME, "newcomer", true, "USER");
        invitationToken(newcomer, ACME, false);
        execute("DROP TABLE identity_user_sessions");

        refused(500, "invite_failed", controller().inviteAgain(newcomer.toString(), as("admin-one")));
        verify(invitation, never()).resend(any(), any());
    }

    // ------------------------------------------------------------------------------------------ the real filters

    @Test
    void theSignInFilterRefusesAnonymousCrossSiteAndDeactivatedCallers(@TempDir Path keys) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        Path publicKey = Files.writeString(keys.resolve("public.pem"), "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(pair.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----\n");
        ObjectMapper json = new ObjectMapper();
        JwtSigner signer = new JwtSigner(json, pair.getPrivate(), "npdev-test", "npdev-test", 600);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller())
                .addFilters(
                        new JwtBearerAuthFilter(json, new DefaultResourceLoader(), "npdev-test", "npdev-test",
                                publicKey.toString()),
                        new DeactivatedUserAccessFilter(dataSources, new ModelHolder(model())))
                .build();
        UUID second = user(ACME, "admin-two", true, "ADMIN");
        Cookie cookie = new Cookie("npdev_jwt", signer.sign(ACME, "admin-one", List.of("ADMIN"), 0));
        // No session id and version 0, like a token minted for an agent or a connector.
        String theirs = "Bearer " + signer.sign(ACME, "admin-two", List.of("ADMIN"), 0);
        String deactivate = "/api/app-users/" + second + "/deactivate";

        mvc.perform(get("/api/app-users")).andExpect(status().isUnauthorized());
        mvc.perform(post(deactivate)).andExpect(status().isUnauthorized());
        mvc.perform(post(deactivate).cookie(cookie))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("csrf_header_required"));
        assertTrue(active(second), "a cross-site form cannot change anything");
        mvc.perform(get("/api/app-users").header("Authorization", theirs)).andExpect(status().isOk());

        mvc.perform(post(deactivate).cookie(cookie).header("X-NPDev-Request", "1")).andExpect(status().isOk());

        mvc.perform(get("/api/app-users").header("Authorization", theirs))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("account_disabled"));
        mvc.perform(post("/api/app-users/" + second + "/reactivate").cookie(cookie).header("X-NPDev-Request", "1"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/app-users").header("Authorization", theirs)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/app-users")
                        .header("Authorization", "Bearer " + signer.sign(ACME, "admin-two", List.of("ADMIN"), 1)))
                .andExpect(status().isOk());
    }

    /** A shared browser holding a deactivated person's cookie must still reach the sign-in page. */
    @Test
    void aDeactivatedPersonsBrowserStillGetsTheSignInPage() throws Exception {
        user(ACME, "operator", false, "USER");
        DeactivatedUserAccessFilter filter = new DeactivatedUserAccessFilter(dataSources, new ModelHolder(model()));
        MockHttpServletRequest page = new MockHttpServletRequest("GET", "/login.html");
        page.setCookies(new Cookie("npdev_jwt", "any"));
        page.setAttribute(RuntimeApiKeyAuthFilter.CLAIMS_ATTRIBUTE, Map.of("tenant_id", ACME, "actor_id", "operator"));
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(page, response, new MockFilterChain());

        assertEquals(200, response.getStatus());
        assertTrue(page.getAttribute(RuntimeApiKeyAuthFilter.CLAIMS_ATTRIBUTE) == null, "served as to a stranger");
        assertTrue(response.getHeader("Set-Cookie").startsWith("npdev_jwt=;"), response.getHeader("Set-Cookie"));
    }

    @Test
    void deactivatingANamesakeCannotLockOutTheSuperKey() throws Exception {
        user(ACME, "operator", false, "USER");
        DeactivatedUserAccessFilter filter = new DeactivatedUserAccessFilter(dataSources, new ModelHolder(model()));
        Map<String, Object> claims = Map.of("tenant_id", ACME, "actor_id", "operator");

        MockHttpServletRequest business = new MockHttpServletRequest("GET", "/api/anything");
        business.setAttribute(RuntimeApiKeyAuthFilter.CLAIMS_ATTRIBUTE, claims);
        MockHttpServletResponse refused = new MockHttpServletResponse();
        filter.doFilter(business, refused, new MockFilterChain());

        MockHttpServletRequest superKey = new MockHttpServletRequest("GET", "/api/anything");
        superKey.setAttribute(RuntimeApiKeyAuthFilter.CLAIMS_ATTRIBUTE, claims);
        superKey.setAttribute(SuperUserCredentialAuthFilter.SUPER_USER_AUTHENTICATED_ATTRIBUTE, Boolean.TRUE);
        MockHttpServletResponse passed = new MockHttpServletResponse();
        filter.doFilter(superKey, passed, new MockFilterChain());

        assertEquals(401, refused.getStatus());
        assertEquals(200, passed.getStatus());
    }

    /**
     * API keys work only in {@code apikey} mode (a {@code jwt} app does not accept {@code X-Api-Key} at all), so
     * that is where a key issued for a person has to stop working when the person is deactivated.
     */
    @Test
    void aDeactivatedPersonsApiKeyIsRefused() throws Exception {
        user(ACME, "gone", false, "USER");
        user(ACME, "here", true, "USER");
        RuntimeApiKeyAuthFilter keys = new RuntimeApiKeyAuthFilter("k1=acme:gone:USER;k2=acme:here:USER");
        for (String mode : List.of("apikey", "jwt")) {
            new ApplicationContextRunner()
                    .withPropertyValues("npdev.auth.mode=" + mode)
                    .withBean(DataSource.class, () -> dataSource)
                    .withBean(ModelHolder.class, () -> new ModelHolder(model()))
                    .withBean(RuntimeSettings.class, () -> new RuntimeSettings(
                            "inproc", false, 1, 1000, true, 1000, 10, null, null, null, 5, 30, 10, 1000, null, false))
                    .withUserConfiguration(DeactivatedUserAccessFilter.Registration.class)
                    .run(context -> {
                        FilterRegistrationBean<?> registration = context.getBean(FilterRegistrationBean.class);
                        assertTrue(registration.isEnabled(), mode);
                        assertEquals(401, throughBoth(keys, registration.getFilter(), "k1"), mode);
                        assertEquals(200, throughBoth(keys, registration.getFilter(), "k2"), mode);
                    });
        }
    }

    private static int throughBoth(Filter first, Filter second, String apiKey) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/anything");
        request.addHeader("X-Api-Key", apiKey);
        MockHttpServletResponse response = new MockHttpServletResponse();
        first.doFilter(request, response, (req, res) -> second.doFilter(req, res, new MockFilterChain()));
        return response.getStatus();
    }

    /** SEC-15: an unreadable database is not "active". A missing table or column passes, so nobody is locked out. */
    @Test
    void anUnknownAccountStateIsRefused() throws Exception {
        Map<String, Object> claims = Map.of("tenant_id", ACME, "actor_id", "operator");
        for (String[] fault : new String[][] {{"08001", "503"}, {null, "503"}, {"42S02", "200"}}) {
            DataSource down = mock(DataSource.class);
            when(down.getConnection()).thenThrow(new java.sql.SQLException("unavailable", fault[0]));
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/anything");
            request.setAttribute(RuntimeApiKeyAuthFilter.CLAIMS_ATTRIBUTE, claims);
            MockHttpServletResponse response = new MockHttpServletResponse();

            new DeactivatedUserAccessFilter(provider(down), new ModelHolder(model()))
                    .doFilter(request, response, new MockFilterChain());

            assertEquals(Integer.parseInt(fault[1]), response.getStatus(), String.valueOf(fault[0]));
        }
    }

    // ------------------------------------------------------------------------------------------ fixtures

    private AppUsersController controller() {
        return controller("jwt", model());
    }

    private AppUsersController controller(String authMode, CompiledModel model) {
        return new AppUsersController(dataSources, runtimeContextService, new ModelHolder(model), auditLogStore,
                provider(invitation), authMode);
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    /** A request with claims goes through the app's real resolver; a test request names its caller in headers. */
    @SuppressWarnings("unchecked")
    private ExecutionContext contextOf(HttpServletRequest request) {
        if (request.getAttribute(RuntimeApiKeyAuthFilter.CLAIMS_ATTRIBUTE) instanceof Map<?, ?> claims) {
            return new IdentityAwareContextResolver(new JwtAuthenticatedContextResolver(), dataSources, model())
                    .resolveFromPrincipal((Map<String, Object>) claims, Map.of());
        }
        return ExecutionContext.of(request.getHeader("T-Tenant"), request.getHeader("T-Actor"))
                .withRoles(Set.of(request.getHeader("T-Roles").split(",")));
    }

    /** A caller of tenant acme whose token claims {@code claimedRoles} (ADMIN when none is named). */
    private static MockHttpServletRequest as(String actor, String... claimedRoles) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("T-Tenant", ACME);
        request.addHeader("T-Actor", actor);
        request.addHeader("T-Roles", claimedRoles.length == 0 ? "ADMIN" : String.join(",", claimedRoles));
        return request;
    }

    private static AppUsersController.RolesRequest roles(String... roles) {
        return new AppUsersController.RolesRequest(List.of(roles));
    }

    private static AppUsersController.InvitationRequest invite(String role) {
        return new AppUsersController.InvitationRequest("someone@example.test", "Someone", List.of(role));
    }

    private static void refused(int status, String code, ResponseEntity<Map<String, Object>> response) {
        assertEquals(status, response.getStatusCode().value(), String.valueOf(response.getBody()));
        assertEquals(code, response.getBody().get("error"));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Map<String, Object> body) {
        return (List<Map<String, Object>>) body.get("users");
    }

    private List<AuditRecord> audit() {
        return auditLogStore.search(AuditQuery.emptyForTenant(ACME));
    }

    /** The record of that action. Two records of one test can share a millisecond, so "the latest" is not defined. */
    private AuditRecord audited(String action) {
        return audit().stream().filter(record -> action.equals(record.action())).findFirst()
                .orElseThrow(() -> new AssertionError("no audit record " + action));
    }

    private static CompiledModel model() {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put("identity::User", new CompiledConcept("User", "User", "identity_users",
                List.of(new CompiledField("lastLoginAt", "datetime", "java.time.Instant", false, false, false))));
        concept(concepts, "PasswordResetToken", "identity_password_reset_tokens");
        concept(concepts, "Role", "identity_roles");
        concept(concepts, "UserRole", "identity_user_roles");
        concept(concepts, "UserRolePermission", "identity_user_role_permissions");
        concept(concepts, "UserSession", "identity_user_sessions");
        concept(concepts, "UserMfa", "identity_user_mfa");
        return new CompiledModel(
                "test", "2.0", "1.0.0", concepts,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(),
                null, null,
                List.of(new CompiledRole("Manager", List.of()), new CompiledRole("SUPERUSER", List.of()))
        );
    }

    private static void concept(Map<String, CompiledConcept> concepts, String name, String table) {
        concepts.put("identity::" + name, new CompiledConcept(name, name, table, List.of()));
    }

    private void createSchema() throws Exception {
        execute("CREATE TABLE identity_users (id UUID PRIMARY KEY, username VARCHAR(120), display_name VARCHAR(200), "
                + "email VARCHAR(200), active BOOLEAN, tenant_id VARCHAR(120), token_version INT, "
                + "last_login_at TIMESTAMP)");
        execute("CREATE TABLE identity_roles (id UUID PRIMARY KEY, name VARCHAR(120), description VARCHAR(400), "
                + "tenant_id VARCHAR(120))");
        execute("CREATE TABLE identity_user_roles (id UUID PRIMARY KEY, user_id UUID, role_id UUID, "
                + "tenant_id VARCHAR(120))");
        execute("CREATE TABLE identity_user_role_permissions (id UUID PRIMARY KEY, user_role_id UUID, "
                + "permission VARCHAR(120), tenant_id VARCHAR(120))");
        execute("CREATE TABLE identity_user_sessions (session_id VARCHAR(120), user_id UUID, "
                + "tenant_id VARCHAR(120), created_at TIMESTAMP, last_seen_at TIMESTAMP, revoked_at TIMESTAMP)");
        execute("CREATE TABLE identity_user_mfa (user_id UUID, tenant_id VARCHAR(120), enabled_at TIMESTAMP)");
        execute("CREATE TABLE identity_password_reset_tokens (id UUID PRIMARY KEY, user_id UUID, "
                + "token_hash VARCHAR(64), expires_at TIMESTAMP, used_at TIMESTAMP, tenant_id VARCHAR(120))");
    }

    private void invitationToken(UUID userId, String tenant, boolean used) throws Exception {
        execute("INSERT INTO identity_password_reset_tokens (id, user_id, token_hash, expires_at, used_at, tenant_id) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                UUID.randomUUID(), userId, UUID.randomUUID().toString(), Timestamp.from(Instant.now()),
                used ? Timestamp.from(Instant.now()) : null, tenant);
    }

    private UUID user(String tenant, String username, boolean active, String... roles) throws Exception {
        UUID id = UUID.randomUUID();
        execute("INSERT INTO identity_users (id, username, display_name, email, active, tenant_id, token_version) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 0)",
                id, username, username, username + "@example.test", active, tenant);
        for (String role : roles) {
            grant(tenant, id, role);
        }
        return id;
    }

    private void grant(String tenant, UUID userId, String role) throws Exception {
        Object roleId = value("SELECT id FROM identity_roles WHERE tenant_id = ? AND name = ?", tenant, role);
        if (roleId == null) {
            roleId = UUID.randomUUID();
            execute("INSERT INTO identity_roles (id, name, tenant_id) VALUES (?, ?, ?)", roleId, role, tenant);
        }
        execute("INSERT INTO identity_user_roles (id, user_id, role_id, tenant_id) VALUES (?, ?, ?, ?)",
                UUID.randomUUID(), userId, roleId, tenant);
    }

    private void session(UUID userId, String tenant) throws Exception {
        execute("INSERT INTO identity_user_sessions (session_id, user_id, tenant_id, created_at, last_seen_at) "
                        + "VALUES (?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(), userId, tenant,
                Timestamp.from(Instant.now()), Timestamp.from(Instant.now()));
    }

    private boolean active(UUID userId) throws Exception {
        return (Boolean) value("SELECT active FROM identity_users WHERE id = ?", userId);
    }

    private long number(String sql, Object... args) throws Exception {
        return ((Number) value(sql, args)).longValue();
    }

    private List<String> rolesOf(UUID userId) throws Exception {
        List<String> names = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement("SELECT r.name FROM identity_user_roles ur "
                     + "JOIN identity_roles r ON r.id = ur.role_id WHERE ur.user_id = ? ORDER BY r.name")) {
            ps.setObject(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    names.add(rs.getString(1));
                }
            }
        }
        return names;
    }

    private Object value(String sql, Object... args) throws Exception {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getObject(1) : null;
            }
        }
    }

    private void execute(String sql, Object... args) throws Exception {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            ps.executeUpdate();
        }
    }
}
