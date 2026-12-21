package com.finalexec.oauth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.oauth.OAuthTestKit.FakeSettings;
import com.finalexec.oauth.OAuthTestKit.FixedBaseUrl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** SURF-8: the two discovery documents of contracts/oauth.md section 2, field by field. */
class OAuthMetadataControllerTest {

    private static final String B = OAuthTestKit.BASE;
    private final ObjectMapper mapper = new ObjectMapper();
    private FakeSettings settings;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        settings = new FakeSettings();
        mvc = MockMvcBuilders.standaloneSetup(new OAuthMetadataController(settings, new FixedBaseUrl())).build();
    }

    private JsonNode fetch(String path) throws Exception {
        MvcResult result = mvc.perform(get(path))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "max-age=300"))
                // the base can come from the Host header (no NPDEV_PUBLIC_BASE_URL): a shared cache must key on it
                .andExpect(header().string("Vary", "Host"))
                .andReturn();
        assertEquals("application/json", result.getResponse().getContentType().split(";")[0]);
        return mapper.readTree(result.getResponse().getContentAsString());
    }

    private static List<String> names(JsonNode object) {
        List<String> names = new ArrayList<>();
        object.fieldNames().forEachRemaining(names::add);
        return names;
    }

    @Test
    void protectedResourceMetadataIsExact() throws Exception {
        JsonNode doc = fetch("/.well-known/oauth-protected-resource/api/mcp");
        assertEquals(List.of("resource", "authorization_servers", "scopes_supported", "bearer_methods_supported",
                "resource_name"), names(doc));
        assertEquals(B + "/api/mcp", doc.get("resource").asText());
        assertEquals(List.of(B), mapper.convertValue(doc.get("authorization_servers"), List.class));
        assertEquals(List.of("mcp", "offline_access"), mapper.convertValue(doc.get("scopes_supported"), List.class));
        assertEquals(List.of("header"), mapper.convertValue(doc.get("bearer_methods_supported"), List.class));
        assertEquals("ride.hailing", doc.get("resource_name").asText());
    }

    @Test
    void theRootFormOfTheProtectedResourceDocumentIsTheSameDocument() throws Exception {
        assertEquals(fetch("/.well-known/oauth-protected-resource/api/mcp"),
                fetch("/.well-known/oauth-protected-resource"));
    }

    @Test
    void authorizationServerMetadataIsExact() throws Exception {
        JsonNode doc = fetch("/.well-known/oauth-authorization-server");
        assertEquals(List.of("issuer", "authorization_endpoint", "token_endpoint", "registration_endpoint",
                "revocation_endpoint", "response_types_supported", "grant_types_supported",
                "code_challenge_methods_supported", "token_endpoint_auth_methods_supported", "scopes_supported"),
                names(doc));
        assertEquals(B, doc.get("issuer").asText());
        assertEquals(B + "/oauth/authorize", doc.get("authorization_endpoint").asText());
        assertEquals(B + "/oauth/token", doc.get("token_endpoint").asText());
        assertEquals(B + "/oauth/register", doc.get("registration_endpoint").asText());
        assertEquals(B + "/oauth/revoke", doc.get("revocation_endpoint").asText());
        assertEquals(List.of("code"), mapper.convertValue(doc.get("response_types_supported"), List.class));
        assertEquals(List.of("authorization_code", "refresh_token"),
                mapper.convertValue(doc.get("grant_types_supported"), List.class));
        assertEquals(List.of("S256"), mapper.convertValue(doc.get("code_challenge_methods_supported"), List.class));
        assertEquals(List.of("none"), mapper.convertValue(doc.get("token_endpoint_auth_methods_supported"), List.class));
        assertEquals(List.of("mcp", "offline_access"), mapper.convertValue(doc.get("scopes_supported"), List.class));
        assertFalse(doc.has("client_id_metadata_document_supported"), "CIMD is WP-08b: not advertised yet");
    }

    @Test
    void cimdIsAdvertisedOnlyWhenTheSettingsSayItIsImplemented() throws Exception {
        settings.cimd = true;
        assertEquals(true, fetch("/.well-known/oauth-authorization-server")
                .get("client_id_metadata_document_supported").asBoolean());
    }

    @Test
    void everyDocumentIs404WhenOAuthIsOff() throws Exception {
        settings.enabled = false;
        for (String path : List.of("/.well-known/oauth-protected-resource/api/mcp",
                "/.well-known/oauth-protected-resource", "/.well-known/oauth-authorization-server")) {
            mvc.perform(get(path)).andExpect(status().isNotFound());
        }
    }
}
