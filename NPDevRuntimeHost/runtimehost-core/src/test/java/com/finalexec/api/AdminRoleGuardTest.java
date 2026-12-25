package com.finalexec.api;

import com.finalexec.npdev.service.RuntimeMetadataValidationService;
import com.npdev.adapters.runtime.validation.RuntimeSettings;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.ports.AuthenticatedContextResolver;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The schedule and model-check routes answer an ADMIN or SUPERUSER only. */
class AdminRoleGuardTest {

    private static final AuthenticatedContextResolver ROLES_FROM_CLAIMS = (claims, headers) -> {
        Set<String> roles = new LinkedHashSet<>();
        if (claims.get("roles") instanceof Collection<?> values) {
            values.forEach(value -> roles.add(String.valueOf(value)));
        }
        return ExecutionContext.of(String.valueOf(claims.get("tenant_id")), String.valueOf(claims.get("actor_id")))
                .withRoles(roles);
    };

    @Test
    void aUserWithoutTheRoleIsRefusedBeforeAnythingRuns() {
        MockHttpServletRequest request = requestWithRoles("USER");
        assertEquals(403, status(() -> schedules(true).listSchedules(100, 0, request)));
        assertEquals(403, status(() -> schedules(true).processDueSchedules(null, true, 100, request)));
        assertEquals(403, status(() -> metadata(true).validate("{}", request)));
    }

    @Test
    void aCallerWithoutClaimsIsUnauthorized() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        assertEquals(401, status(() -> schedules(true).listSchedules(100, 0, request)));
        assertEquals(401, status(() -> metadata(true).validate("{}", request)));
    }

    @Test
    void anAdminASuperuserAndAnAppWithoutSignInGetThrough() {
        assertDoesNotThrow(() -> guard(true).require(requestWithRoles("ADMIN")));
        assertDoesNotThrow(() -> guard(true).require(requestWithRoles("SUPERUSER")));
        assertDoesNotThrow(() -> metadata(true).validate("{}", requestWithRoles("ADMIN")));
        assertDoesNotThrow(() -> guard(false).require(new MockHttpServletRequest()));
    }

    private static int status(Runnable call) {
        return assertThrows(ResponseStatusException.class, call::run).getStatusCode().value();
    }

    /** Without the service behind it: a call that got past the guard would fail on that, not with a status. */
    private static RuntimeSchedulesController schedules(boolean authEnabled) {
        return new RuntimeSchedulesController(null, guard(authEnabled));
    }

    private static RuntimeMetadataValidationController metadata(boolean authEnabled) {
        return new RuntimeMetadataValidationController(new RuntimeMetadataValidationService(), guard(authEnabled));
    }

    private static AdminRoleGuard guard(boolean authEnabled) {
        RuntimeSettings settings = new RuntimeSettings("dev", false, 1, 1, authEnabled, 1, 1,
                null, null, null, 1, 1, 1, 1, null, false);
        return new AdminRoleGuard(provider(RuntimeSettings.class, settings),
                provider(AuthenticatedContextResolver.class, ROLES_FROM_CLAIMS));
    }

    private static MockHttpServletRequest requestWithRoles(String... roles) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(AdminRoleGuard.CLAIMS_ATTRIBUTE,
                Map.of("tenant_id", "tenant-a", "actor_id", "actor-a", "roles", List.of(roles)));
        return request;
    }

    private static <T> ObjectProvider<T> provider(Class<T> type, T bean) {
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        factory.addBean(type.getSimpleName(), bean);
        return factory.getBeanProvider(type);
    }
}
