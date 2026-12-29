package com.finalexec.oauth;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SURF-8: the two discovery documents of {@code contracts/oauth.md} §2 -- RFC 9728 protected-resource
 * metadata (path-suffixed form and the root fallback) and RFC 8414 authorization-server metadata.
 * Public, cacheable for 5 minutes, and a 404 unless OAuth is enabled for the MCP channel.
 */
@RestController
public class OAuthMetadataController {

    private final OAuthServerController.Settings settings;
    private final OAuthServerController.BaseUrl baseUrl;

    public OAuthMetadataController(OAuthServerController.Settings settings, OAuthServerController.BaseUrl baseUrl) {
        this.settings = settings;
        this.baseUrl = baseUrl;
    }

    @GetMapping(path = {"/.well-known/oauth-protected-resource/api/mcp", "/.well-known/oauth-protected-resource"},
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> protectedResource(HttpServletRequest request) {
        if (!settings.enabled()) {
            return ResponseEntity.notFound().build();
        }
        String base = baseUrl.of(request);
        if (base == null) {
            return noAddress();
        }
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("resource", base + "/api/mcp");
        doc.put("authorization_servers", List.of(base));
        doc.put("scopes_supported", List.of("mcp", "offline_access"));
        doc.put("bearer_methods_supported", List.of("header"));
        doc.put("resource_name", settings.resourceName());
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofSeconds(300))).header("Vary", "Host").body(doc);
    }

    @GetMapping(path = "/.well-known/oauth-authorization-server", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> authorizationServer(HttpServletRequest request) {
        if (!settings.enabled()) {
            return ResponseEntity.notFound().build();
        }
        String base = baseUrl.of(request);
        if (base == null) {
            return noAddress();
        }
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("issuer", base);
        doc.put("authorization_endpoint", base + "/oauth/authorize");
        doc.put("token_endpoint", base + "/oauth/token");
        doc.put("registration_endpoint", base + "/oauth/register");
        doc.put("revocation_endpoint", base + "/oauth/revoke");
        doc.put("response_types_supported", List.of("code"));
        doc.put("grant_types_supported", List.of("authorization_code", "refresh_token"));
        doc.put("code_challenge_methods_supported", List.of("S256"));
        doc.put("token_endpoint_auth_methods_supported", List.of("none"));
        doc.put("scopes_supported", List.of("mcp", "offline_access"));
        if (settings.cimdEnabled()) {
            doc.put("client_id_metadata_document_supported", true);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofSeconds(300))).header("Vary", "Host").body(doc);
    }

    /** B38: a document that would have to name the request's own Host header is not served at all. */
    private static ResponseEntity<Map<String, Object>> noAddress() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "temporarily_unavailable");
        body.put("error_description", PublicBaseUrl.UNKNOWN_MESSAGE);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore()).body(body);
    }
}
