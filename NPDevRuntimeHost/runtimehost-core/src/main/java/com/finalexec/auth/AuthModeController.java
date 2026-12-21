package com.finalexec.auth;

import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Pre-credential probe: which authentication mode this running app enforces, so a browser shell can
 * decide whether calling {@code /api/me} before sign-in is worth a guaranteed 401 (apikey/jwt) or not
 * (none). The generated manifest only says jwt or apiKey (it writes apiKey for none too); the real
 * mode is the runtime property.
 *
 * <p>Public by design and side-effect free: {@code JwtBearerAuthFilter} and the generated
 * {@code RuntimeApiKeyAuthFilter} exempt the exact paths {@code /api/auth/mode} and
 * {@code /api/v1/auth/mode}, nothing broader. It reveals nothing the static manifest does not.
 * Not conditional on the mode: it must exist in every mode.</p>
 *
 * <p>Value: {@code none} when {@code npdev.auth.enabled=false} (what the generator writes for
 * {@code auth.mode=none}) or {@code npdev.auth.mode=none}; otherwise {@code jwt} for
 * {@code npdev.auth.mode=jwt}; anything else, including a missing property, is {@code apikey}.</p>
 */
@RestController
public class AuthModeController {

    private final Environment environment;

    public AuthModeController(Environment environment) {
        this.environment = environment;
    }

    @GetMapping({"/api/auth/mode", "/api/v1/auth/mode"})
    public ResponseEntity<Map<String, String>> mode() {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(Map.of("mode", resolve()));
    }

    String resolve() {
        if (!Boolean.parseBoolean(environment.getProperty("npdev.auth.enabled", "true").trim())) {
            return "none";
        }
        String mode = environment.getProperty("npdev.auth.mode", "apikey").trim().toLowerCase(java.util.Locale.ROOT);
        return switch (mode) {
            case "none" -> "none";
            case "jwt" -> "jwt";
            default -> "apikey";
        };
    }
}
