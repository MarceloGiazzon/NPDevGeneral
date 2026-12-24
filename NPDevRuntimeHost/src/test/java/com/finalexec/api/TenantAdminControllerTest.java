package com.finalexec.api;

import com.finalexec.npdev.service.TenantRegistryService;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Who may manage tenants: an ADMIN belongs to one tenant, so creating, suspending, reconfiguring and
 * even listing tenants is SUPERUSER only.
 */
class TenantAdminControllerTest {

    private final TenantRegistryService tenants = Mockito.mock(TenantRegistryService.class);
    private final RuntimeContextService runtimeContextService = Mockito.mock(RuntimeContextService.class);
    private final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
    private final TenantAdminController controller = new TenantAdminController(tenants, runtimeContextService);

    private void authenticateAs(String... roles) {
        when(runtimeContextService.currentContext(any()))
                .thenReturn(ExecutionContext.of("acme", "operator").withRoles(Set.of(roles)));
    }

    private List<Runnable> changes() {
        return List.of(
                () -> controller.create(request, new TenantAdminController.CreateRequest("other", "Other")),
                () -> controller.disable(request, "other"),
                () -> controller.enable(request, "other"),
                () -> controller.setPersistenceMode(
                        request, "other", new TenantAdminController.PersistenceModeRequest("audited")));
    }

    @Test
    void aTenantAdminCannotChangeTenants() {
        authenticateAs("ADMIN");

        for (Runnable change : changes()) {
            ResponseStatusException refused = assertThrows(ResponseStatusException.class, change::run);
            assertEquals(HttpStatus.FORBIDDEN, refused.getStatusCode());
        }
        verifyNoInteractions(tenants);
    }

    @Test
    void aSuperUserCanChangeTenants() {
        authenticateAs("SUPERUSER");

        for (Runnable change : changes()) {
            assertDoesNotThrow(change::run);
        }
        verify(tenants).create("other", "Other");
        verify(tenants).setStatus("other", TenantRegistryService.Status.DISABLED);
        verify(tenants).setStatus("other", TenantRegistryService.Status.ACTIVE);
        verify(tenants).setPersistenceMode("other", "audited");
    }

    @Test
    void aTenantAdminCannotListTheOtherTenants() {
        authenticateAs("ADMIN");

        ResponseStatusException refused =
                assertThrows(ResponseStatusException.class, () -> controller.list(request));
        assertEquals(HttpStatus.FORBIDDEN, refused.getStatusCode());
        verifyNoInteractions(tenants);
    }

    @Test
    void aSuperUserCanList() {
        authenticateAs("SUPERUSER");

        assertDoesNotThrow(() -> controller.list(request));
        verify(tenants).list();
    }
}
