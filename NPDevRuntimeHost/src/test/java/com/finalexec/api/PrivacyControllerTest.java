package com.finalexec.api;

import com.finalexec.controlpanel.SuperUserCredentialAuthFilter;
import com.finalexec.privacy.PrivacyService;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Who may anonymise. In an app without sign-in everyone is ADMIN, so the Super User key is the only lock: the
 * generator writes just {@code npdev.auth.enabled=false} for such an app (no {@code npdev.auth.mode} line).
 */
class PrivacyControllerTest {

    private final PrivacyService privacy = mock(PrivacyService.class);
    private final RuntimeContextService contexts = mock(RuntimeContextService.class);
    private final ExecutionContext admin = ExecutionContext.of("dev", "developer").withRoles(Set.of("USER", "ADMIN"));
    private final PrivacyController.PreviewRequest preview = new PrivacyController.PreviewRequest("Patient", "p-1");
    private final PrivacyController.AnonymiseRequest run =
            new PrivacyController.AnonymiseRequest("Patient", "p-1", List.of(), true);

    @Test
    void withoutSignInNothingRunsWithoutTheSuperUserKey() {
        PrivacyController controller = controller(false, "apikey");
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(contexts.currentContext(request)).thenReturn(admin);

        assertForbidden(() -> controller.preview(request, preview));
        assertForbidden(() -> controller.anonymise(request, run));
        verifyNoInteractions(privacy);
    }

    @Test
    void withoutSignInTheSuperUserKeyRunsIt() {
        PrivacyController controller = controller(false, "apikey");
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(SuperUserCredentialAuthFilter.SUPER_USER_AUTHENTICATED_ATTRIBUTE, Boolean.TRUE);
        when(contexts.currentContext(request)).thenReturn(admin);

        controller.preview(request, preview);
        controller.anonymise(request, run);

        verify(privacy).preview(admin, "Patient", "p-1");
        verify(privacy).anonymise(admin, "Patient", "p-1", List.of());
    }

    @Test
    void withSignInTheRoleDecidesAndNoKeyIsAsked() {
        PrivacyController controller = controller(true, "jwt");
        MockHttpServletRequest owner = new MockHttpServletRequest();
        MockHttpServletRequest user = new MockHttpServletRequest();
        when(contexts.currentContext(owner)).thenReturn(admin);
        when(contexts.currentContext(user)).thenReturn(ExecutionContext.of("dev", "ana"));

        controller.preview(owner, preview);

        verify(privacy).preview(any(), any(), any());
        assertForbidden(() -> controller.preview(user, preview));
    }

    private PrivacyController controller(boolean authEnabled, String authMode) {
        return new PrivacyController(privacy, contexts, authEnabled, authMode);
    }

    private static void assertForbidden(org.junit.jupiter.api.function.Executable call) {
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class, call).getStatusCode());
    }
}
