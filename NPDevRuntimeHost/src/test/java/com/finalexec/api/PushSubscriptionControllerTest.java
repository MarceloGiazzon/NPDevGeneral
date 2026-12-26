package com.finalexec.api;

import com.finalexec.notify.webpush.WebPushService;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Web push routes: the user and tenant come from the request, never from the body, and anonymous is refused. */
class PushSubscriptionControllerTest {

    private final WebPushService push = Mockito.mock(WebPushService.class);
    private final RuntimeContextService runtimeContextService = Mockito.mock(RuntimeContextService.class);
    private final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
    private final PushSubscriptionController controller = new PushSubscriptionController(push, runtimeContextService);

    private void signedInAs(String actor) {
        when(runtimeContextService.currentContext(any())).thenReturn(ExecutionContext.of("acme", actor));
    }

    @Test
    void anonymousCallersGetNothingAndReachNothing() {
        when(push.enabled()).thenReturn(true);
        when(runtimeContextService.currentContext(any())).thenReturn(ExecutionContext.of("acme", null));

        assertEquals(401, controller.config(request).getStatusCode().value());
        assertEquals(401, controller.subscribe(request,
                new PushSubscriptionController.SubscribeRequest("https://x", null, "/")).getStatusCode().value());
        assertEquals(401, controller.remove(request,
                new PushSubscriptionController.EndpointRequest("https://x")).getStatusCode().value());
        assertEquals(401, controller.test(request, null).getStatusCode().value());
        Mockito.verify(push, Mockito.never()).subscribe(any(), any(), any(), any(), any(), any(), any());
        Mockito.verify(push, Mockito.never()).unsubscribe(any(), any(), any());
    }

    @Test
    void theOwnerIsAlwaysTheSignedInUserOfTheRequestsTenant() {
        signedInAs("ana");
        when(request.getAttribute("npdev.auth.claims")).thenReturn(Map.of("sid", "s-1"));

        controller.subscribe(request, new PushSubscriptionController.SubscribeRequest("https://e",
                new PushSubscriptionController.Keys("p", "a"), "/x/customer/"));
        controller.remove(request, new PushSubscriptionController.EndpointRequest("https://e"));

        verify(push).subscribe("acme", "ana", "s-1", "https://e", "p", "a", "/x/customer/");
        verify(push).unsubscribe("acme", "ana", "https://e");
    }

    @Test
    void offSaysSoWithoutAKeyAndOnGivesOnlyThePublicKey() {
        signedInAs("ana");
        assertEquals(Map.of("enabled", false), controller.config(request).getBody());

        when(push.enabled()).thenReturn(true);
        when(push.publicKey()).thenReturn("PUBLIC");
        when(push.ownerTag("acme", "ana")).thenReturn("tag");
        ResponseEntity<?> on = controller.config(request);

        assertEquals(Map.of("enabled", true, "publicKey", "PUBLIC", "owner", "tag"), on.getBody());
    }
}
