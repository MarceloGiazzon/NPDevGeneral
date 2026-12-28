package com.finalexec.api;

import com.finalexec.controlpanel.SuperUserCredentialAuthFilter;
import com.finalexec.privacy.PrivacyService;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/**
 * Anonymise a person's data (see {@link PrivacyService}): a preview that writes nothing, and the run.
 * Needs ADMIN or SUPERUSER and works on the caller's own tenant only. An app without authentication
 * answers only to the Super User key, since this cannot be undone. A refusal answers {@code {code}};
 * the screen puts it in the reader's language.
 */
@RestController
@RequestMapping("/api/admin/privacy")
public class PrivacyController {

    public record PreviewRequest(String concept, String id) {
    }

    public record AnonymiseRequest(String concept, String id, List<String> logins, Boolean confirm) {
    }

    private final PrivacyService privacy;
    private final RuntimeContextService runtimeContextService;
    private final boolean noSignIn;

    public PrivacyController(PrivacyService privacy, RuntimeContextService runtimeContextService,
                             @Value("${npdev.auth.enabled:true}") boolean authEnabled,
                             @Value("${npdev.auth.mode:apikey}") String authMode) {
        this.privacy = privacy;
        this.runtimeContextService = runtimeContextService;
        // For auth.mode=none the generator writes only npdev.auth.enabled=false, no mode line.
        this.noSignIn = !authEnabled || "none".equalsIgnoreCase(authMode.trim());
    }

    @PostMapping("/preview")
    public Map<String, Object> preview(HttpServletRequest request, @RequestBody PreviewRequest body) {
        ExecutionContext context = requireAdmin(request);
        return privacy.preview(context, body.concept(), body.id());
    }

    @PostMapping("/anonymise")
    public Map<String, Object> anonymise(HttpServletRequest request, @RequestBody AnonymiseRequest body) {
        ExecutionContext context = requireAdmin(request);
        if (!Boolean.TRUE.equals(body.confirm())) {
            throw new PrivacyRefusal(HttpStatus.BAD_REQUEST, "confirmationRequired");
        }
        return privacy.anonymise(context, body.concept(), body.id(), body.logins());
    }

    private ExecutionContext requireAdmin(HttpServletRequest request) {
        if (noSignIn && !Boolean.TRUE.equals(
                request.getAttribute(SuperUserCredentialAuthFilter.SUPER_USER_AUTHENTICATED_ATTRIBUTE))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "anonymising data needs the Super User key");
        }
        ExecutionContext context = runtimeContextService.currentContext(request);
        if (!context.roles().contains("ADMIN") && !context.roles().contains("SUPERUSER")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "anonymising data needs the ADMIN role");
        }
        return context;
    }

    private static final class PrivacyRefusal extends RuntimeException {
        private final HttpStatus status;

        private PrivacyRefusal(HttpStatus status, String code) {
            super(code);
            this.status = status;
        }
    }

    @ExceptionHandler(PrivacyService.Refused.class)
    public ResponseEntity<Map<String, Object>> refused(PrivacyService.Refused refusal) {
        return ResponseEntity.status(refusal.status()).body(Map.of("code", refusal.getMessage()));
    }

    @ExceptionHandler(PrivacyRefusal.class)
    public ResponseEntity<Map<String, Object>> incomplete(PrivacyRefusal refusal) {
        return ResponseEntity.status(refusal.status).body(Map.of("code", refusal.getMessage()));
    }
}
