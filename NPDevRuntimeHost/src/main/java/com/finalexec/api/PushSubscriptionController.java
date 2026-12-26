package com.finalexec.api;

import com.finalexec.notify.webpush.WebPushService;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * Web push: a signed-in person registers the browser they are using. The actor and the tenant are ALWAYS the
 * request's -- no body field names a user -- and no route lists subscriptions, so a caller can neither see nor remove
 * anybody else's. The private key is never part of an answer.
 *
 * <pre>
 *   GET  /api/push/config                                             -> {enabled} or {enabled, publicKey, owner}
 *   POST /api/push/subscriptions        {endpoint, keys{p256dh,auth}, home} -> 204
 *   POST /api/push/subscriptions/remove {endpoint}                    -> 204
 *   POST /api/push/test                 {title}                       -> {devices}
 * </pre>
 *
 * Off (the default) answers {@code {"enabled":false}} and 404 {@code PUSH_OFF}. Under {@code /api/}, so the JWT /
 * api-key filters already require a credential.
 */
@RestController
@RequestMapping({"/api/push", "/api/v1/push"})
public class PushSubscriptionController {

    private final WebPushService push;
    private final RuntimeContextService runtimeContextService;

    public PushSubscriptionController(WebPushService push, RuntimeContextService runtimeContextService) {
        this.push = push;
        this.runtimeContextService = runtimeContextService;
    }

    public record Keys(String p256dh, String auth) {
    }

    public record SubscribeRequest(String endpoint, Keys keys, String home) {
    }

    public record EndpointRequest(String endpoint) {
    }

    public record TestRequest(String title) {
    }

    @GetMapping("/config")
    public ResponseEntity<?> config(HttpServletRequest request) {
        if (!push.enabled()) {
            return ResponseEntity.ok(Map.of("enabled", false));
        }
        return as(request, context -> {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("enabled", true);
            body.put("publicKey", push.publicKey());
            body.put("owner", push.ownerTag(context.tenantId(), context.actorId()));
            return ResponseEntity.ok(body);
        });
    }

    @PostMapping("/subscriptions")
    public ResponseEntity<?> subscribe(HttpServletRequest request, @RequestBody SubscribeRequest body) {
        return as(request, context -> {
            push.subscribe(context.tenantId(), context.actorId(), sessionId(request), body.endpoint(),
                    body.keys() == null ? null : body.keys().p256dh(),
                    body.keys() == null ? null : body.keys().auth(), body.home());
            return ResponseEntity.noContent().build();
        });
    }

    @PostMapping("/subscriptions/remove")
    public ResponseEntity<?> remove(HttpServletRequest request, @RequestBody EndpointRequest body) {
        return as(request, context -> {
            push.unsubscribe(context.tenantId(), context.actorId(), body.endpoint());
            return ResponseEntity.noContent().build();
        });
    }

    @PostMapping("/test")
    public ResponseEntity<?> test(HttpServletRequest request, @RequestBody(required = false) TestRequest body) {
        return as(request, context -> ResponseEntity.ok(Map.of("devices",
                push.sendTest(context.tenantId(), context.actorId(), body == null ? null : body.title()))));
    }

    private ResponseEntity<?> as(HttpServletRequest request, Function<ExecutionContext, ResponseEntity<?>> action) {
        ExecutionContext context = runtimeContextService.currentContext(request);
        if (!context.hasActor()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "PUSH_UNAUTHENTICATED", "message", "Sign in to receive notifications"));
        }
        try {
            return action.apply(context);
        } catch (WebPushService.Refused refused) {
            return ResponseEntity.status(refused.status()).body(Map.of("error", refused.code()));
        }
    }

    /** The sign-in this request came with, so that revoking it also ends the device's notices. */
    private static String sessionId(HttpServletRequest request) {
        Object claims = request.getAttribute("npdev.auth.claims");
        Object sid = claims instanceof Map<?, ?> map ? map.get("sid") : null;
        return sid == null ? null : String.valueOf(sid);
    }
}
