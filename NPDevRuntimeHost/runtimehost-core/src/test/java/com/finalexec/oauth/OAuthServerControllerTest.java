package com.finalexec.oauth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.oauth.OAuthTestKit.FakeMinter;
import com.finalexec.oauth.OAuthTestKit.FakeSettings;
import com.finalexec.oauth.OAuthTestKit.FixedBaseUrl;
import com.finalexec.oauth.OAuthTestKit.MutableClock;
import com.finalexec.oauth.OAuthTestKit.RecordingAudit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.util.UriComponentsBuilder;

import javax.sql.DataSource;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SURF-8: registration, authorize, token and revoke of {@link OAuthServerController} -- the refusals
 * and wire details. The end-to-end happy path lives in {@link OAuthFlowTest}. The store is a real
 * {@link JdbcOAuthStore} on H2 so what the endpoints persist is proven against the registry's tables.
 */
class OAuthServerControllerTest {

    static final String CLAUDE = "https://claude.ai/api/mcp/auth_callback";
    /** RFC 7636 appendix B challenge. */
    static final String CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";

    private final ObjectMapper mapper = new ObjectMapper();
    private FakeSettings settings;
    private RecordingAudit audit;
    private FakeMinter minter;
    private MutableClock clock;
    private OAuthEphemeralStore ephemeral;
    private JdbcOAuthStore store;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        DataSource dataSource = OAuthTestSchema.freshH2();
        OAuthTestSchema.createOAuthTables(dataSource);
        settings = new FakeSettings();
        audit = new RecordingAudit();
        minter = new FakeMinter();
        clock = new MutableClock(OAuthTestKit.T0);
        ephemeral = new OAuthEphemeralStore(clock);
        store = new JdbcOAuthStore(dataSource);
        mvc = MockMvcBuilders.standaloneSetup(new OAuthServerController(settings, store, ephemeral, minter, audit,
                new FixedBaseUrl())).build();
    }

    @AfterEach
    void closeStore() {
        ephemeral.close();
    }

    // ------------------------------------------------------------------ helpers

    private MvcResult registerRaw(String json, String ip) throws Exception {
        return mvc.perform(post("/oauth/register").contentType(MediaType.APPLICATION_JSON).content(json)
                .with(req -> {
                    req.setRemoteAddr(ip);
                    return req;
                })).andReturn();
    }

    private String registerClient(String... redirectUris) throws Exception {
        String uris = String.join(",", java.util.Arrays.stream(redirectUris).map(u -> "\"" + u + "\"").toList());
        MvcResult result = registerRaw("{\"client_name\":\"Claude\",\"redirect_uris\":[" + uris + "],"
                + "\"token_endpoint_auth_method\":\"none\"}", "10.0.0.1");
        assertEquals(201, result.getResponse().getStatus(), result.getResponse().getContentAsString());
        return mapper.readTree(result.getResponse().getContentAsString()).get("client_id").asText();
    }

    /** A valid authorize request; {@code overrides} (name, value pairs) replace or add parameters. */
    private MockHttpServletRequestBuilder authorize(String clientId, String redirectUri, String... overrides) {
        Map<String, String> params = new java.util.LinkedHashMap<>();
        params.put("response_type", "code");
        params.put("client_id", clientId);
        params.put("redirect_uri", redirectUri);
        params.put("code_challenge", CHALLENGE);
        params.put("code_challenge_method", "S256");
        params.put("state", "st-1");
        for (int i = 0; i + 1 < overrides.length; i += 2) {
            params.put(overrides[i], overrides[i + 1]);
        }
        MockHttpServletRequestBuilder request = get("/oauth/authorize");
        params.forEach(request::param);
        return request;
    }

    private static Map<String, String> queryOf(String location) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        UriComponentsBuilder.fromUriString(location).build().getQueryParams().forEach((k, v) ->
                out.put(k, URLDecoder.decode(v.get(0), StandardCharsets.UTF_8)));
        return out;
    }

    private JsonNode json(MvcResult result) throws Exception {
        return mapper.readTree(result.getResponse().getContentAsString());
    }

    // ------------------------------------------------------------------ B38: no address to publish

    @Test
    void withoutATrustedAddressASpoofedHostGetsARefusalThatNamesTheVariable() throws Exception {
        MockMvc unaddressed = MockMvcBuilders.standaloneSetup(
                new OAuthServerController(settings, store, ephemeral, minter, audit,
                        new PublicBaseUrl("", name -> null)),
                new OAuthMetadataController(settings, new PublicBaseUrl("", name -> null))).build();

        for (MockHttpServletRequestBuilder call : List.of(
                get("http://evil.example/.well-known/oauth-authorization-server"),
                get("http://evil.example/.well-known/oauth-protected-resource/api/mcp"),
                get("http://evil.example/oauth/authorize").param("client_id", "x"),
                post("http://evil.example/oauth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"redirect_uris\":[\"" + CLAUDE + "\"]}"))) {
            MvcResult refused = unaddressed.perform(call).andReturn();
            String body = refused.getResponse().getContentAsString();
            assertEquals(503, refused.getResponse().getStatus(), body);
            assertTrue(body.contains("NPDEV_PUBLIC_BASE_URL"), body);
            assertFalse(body.contains("evil.example"), body);
        }
        unaddressed.perform(get("http://localhost:8080/.well-known/oauth-authorization-server"))
                .andExpect(status().isOk());
    }

    // ------------------------------------------------------------------ registration

    @Test
    void registrationReturns201WithTheContractFieldsAndStoresTheClient() throws Exception {
        MvcResult result = registerRaw("{\"client_name\":\"Claude\",\"redirect_uris\":[\"" + CLAUDE + "\"],"
                + "\"grant_types\":[\"authorization_code\",\"refresh_token\"],\"response_types\":[\"code\"],"
                + "\"token_endpoint_auth_method\":\"none\",\"scope\":\"mcp offline_access\"}", "10.0.0.1");
        assertEquals(201, result.getResponse().getStatus());
        assertTrue(result.getResponse().getHeader("Cache-Control").contains("no-store"));
        JsonNode body = json(result);
        assertEquals(List.of("client_id", "client_id_issued_at", "client_name", "redirect_uris", "grant_types",
                "response_types", "token_endpoint_auth_method"), List.copyOf(
                        mapper.convertValue(body, Map.class).keySet()));
        assertEquals(OAuthTestKit.T0.getEpochSecond(), body.get("client_id_issued_at").asLong());
        assertEquals("Claude", body.get("client_name").asText());
        assertEquals(List.of(CLAUDE), mapper.convertValue(body.get("redirect_uris"), List.class));
        assertEquals(List.of("authorization_code", "refresh_token"),
                mapper.convertValue(body.get("grant_types"), List.class));
        assertEquals(List.of("code"), mapper.convertValue(body.get("response_types"), List.class));
        assertEquals("none", body.get("token_endpoint_auth_method").asText());
        assertEquals(36, body.get("client_id").asText().length(), "a UUID");

        OAuthStore.OAuthClient stored = store.findClient(body.get("client_id").asText()).orElseThrow();
        assertEquals(List.of(CLAUDE), stored.redirectUris());
        assertEquals(1, audit.of("oauth.client.registered").size());
        assertEquals(body.get("client_id").asText(), audit.of("oauth.client.registered").get(0).details().get("clientId"));
    }

    @Test
    void registrationAcceptsLoopbackCallbacksAndTheModelsExtraRedirectUris() throws Exception {
        settings.extras = List.of("https://mcp-client.example.com/oauth/callback");
        MvcResult result = registerRaw("{\"redirect_uris\":[\"http://localhost:3118/callback\","
                + "\"http://127.0.0.1:9/callback\",\"https://mcp-client.example.com/oauth/callback\"]}", "10.0.0.1");
        assertEquals(201, result.getResponse().getStatus(), result.getResponse().getContentAsString());
        assertEquals("MCP client", json(result).get("client_name").asText(), "display fallback");
    }

    @Test
    void registrationRefusesEveryRedirectUriTheContractDoesNotList() throws Exception {
        for (String bad : List.of("http://claude.ai/api/mcp/auth_callback", "https://claude.ai.evil.com/api/mcp/auth_callback",
                "https://evil.example.com/cb", "http://localhost:1/callback/x", "http://localhost:1/callback#f",
                "javascript:alert(1)")) {
            MvcResult result = registerRaw("{\"redirect_uris\":[\"" + bad + "\"]}", "10.0.0.2");
            assertEquals(400, result.getResponse().getStatus(), bad);
            assertEquals("invalid_redirect_uri", json(result).get("error").asText(), bad);
        }
        // one good URI does not excuse a bad one next to it
        assertEquals(400, registerRaw("{\"redirect_uris\":[\"" + CLAUDE + "\",\"https://evil.example.com/cb\"]}",
                "10.0.0.2").getResponse().getStatus());
        // none at all, wrong type
        assertEquals(400, registerRaw("{}", "10.0.0.2").getResponse().getStatus());
        assertEquals(400, registerRaw("{\"redirect_uris\":\"" + CLAUDE + "\"}", "10.0.0.2").getResponse().getStatus());
        assertEquals(0L, store.countClients(), "nothing was stored by a refused registration");
    }

    @Test
    void registrationBoundsTheNumberAndLengthOfRedirectUris() throws Exception {
        settings.extras = java.util.stream.IntStream.range(0, 12)
                .mapToObj(i -> "https://e" + i + ".example.com/cb").toList();
        String many = String.join(",", settings.extras.stream().map(u -> "\"" + u + "\"").toList());
        assertEquals(400, registerRaw("{\"redirect_uris\":[" + many + "]}", "10.0.0.3").getResponse().getStatus());
        String longUri = "https://x.example.com/" + "a".repeat(OAuthServerController.MAX_REDIRECT_URI_LENGTH);
        settings.extras = List.of(longUri);
        assertEquals(400, registerRaw("{\"redirect_uris\":[\"" + longUri + "\"]}", "10.0.0.3").getResponse().getStatus());
    }

    @Test
    void registrationAcceptsOnlyThePublicClientAuthMethod() throws Exception {
        MvcResult result = registerRaw("{\"redirect_uris\":[\"" + CLAUDE + "\"],"
                + "\"token_endpoint_auth_method\":\"client_secret_basic\"}", "10.0.0.4");
        assertEquals(400, result.getResponse().getStatus());
        assertEquals("invalid_client_metadata", json(result).get("error").asText());
        assertEquals(201, registerRaw("{\"redirect_uris\":[\"" + CLAUDE + "\"]}", "10.0.0.4").getResponse().getStatus(),
                "an absent method means none");
    }

    @Test
    void theClientNameIsCleanedAndCapped() {
        assertEquals("MCP client", OAuthServerController.cleanName(null));
        assertEquals("MCP client", OAuthServerController.cleanName("  \u0007\u0000 \n"));
        assertEquals("Claude Code", OAuthServerController.cleanName("  Claude\u0007 Code\n"));
        assertEquals(100, OAuthServerController.cleanName("x".repeat(250)).length());
    }

    @Test
    void registrationIsRateLimitedPerIpAt20APerMinute() throws Exception {
        String body = "{\"redirect_uris\":[\"" + CLAUDE + "\"]}";
        for (int i = 0; i < OAuthServerController.REGISTRATIONS_PER_IP_PER_MINUTE; i++) {
            assertEquals(201, registerRaw(body, "10.9.9.9").getResponse().getStatus(), "call " + (i + 1));
        }
        MvcResult limited = registerRaw(body, "10.9.9.9");
        assertEquals(429, limited.getResponse().getStatus());
        assertEquals("slow_down", json(limited).get("error").asText());
        assertEquals(201, registerRaw(body, "10.8.8.8").getResponse().getStatus(), "another IP has its own budget");
        assertEquals(21L, store.countClients());
    }

    @Test
    void theClientTableIsCappedAndStaleClientsAreSweptFirst() throws Exception {
        // Fill to the cap with old clients; the next registration sweeps them (older than 7 days, no tokens).
        Instant old = OAuthTestKit.T0.minusSeconds(8L * 86_400);
        for (int i = 0; i < OAuthServerController.MAX_CLIENTS; i++) {
            store.register(new OAuthStore.OAuthClient("old-" + i, null, "Old", List.of(CLAUDE), old, null));
        }
        assertEquals(OAuthServerController.MAX_CLIENTS, store.countClients());
        assertEquals(201, registerRaw("{\"redirect_uris\":[\"" + CLAUDE + "\"]}", "10.1.1.1").getResponse().getStatus());
        assertEquals(1L, store.countClients(), "the stale clients were swept");

        // Fill with FRESH clients: nothing can be swept, so the answer is 503.
        for (int i = 0; i < OAuthServerController.MAX_CLIENTS - 1; i++) {
            store.register(new OAuthStore.OAuthClient("new-" + i, null, "New", List.of(CLAUDE), OAuthTestKit.T0, null));
        }
        MvcResult full = registerRaw("{\"redirect_uris\":[\"" + CLAUDE + "\"]}", "10.1.1.2");
        assertEquals(503, full.getResponse().getStatus());
        assertEquals("temporarily_unavailable", json(full).get("error").asText());
    }

    // ------------------------------------------------------------------ switch

    @Test
    void everyRouteIs404WhenOAuthIsOff() throws Exception {
        settings.enabled = false;
        mvc.perform(post("/oauth/register").contentType(MediaType.APPLICATION_JSON)
                .content("{\"redirect_uris\":[\"" + CLAUDE + "\"]}")).andExpect(status().isNotFound());
        mvc.perform(get("/oauth/authorize").param("client_id", "x")).andExpect(status().isNotFound());
        mvc.perform(post("/oauth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", "refresh_token")).andExpect(status().isNotFound());
        mvc.perform(post("/oauth/revoke").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("token", "x")).andExpect(status().isNotFound());
        assertEquals(0L, store.countClients());
    }

    // ------------------------------------------------------------------ authorize

    @Test
    void anUnknownClientGetsAnErrorPageAndNeverARedirect() throws Exception {
        MvcResult result = mvc.perform(authorize("no-such-client", CLAUDE)).andExpect(status().isBadRequest())
                .andExpect(header().doesNotExist("Location")).andReturn();
        assertTrue(result.getResponse().getContentType().startsWith("text/html"));
        String html = result.getResponse().getContentAsString();
        assertTrue(html.contains("Connection error"));
        assertFalse(html.contains("no-such-client"), "request parameters are never echoed into HTML");
        assertEquals(0, ephemeral.size());
    }

    @Test
    void theErrorPageSpeaksPortugueseWhenTheBrowserAsksForIt() throws Exception {
        String html = mvc.perform(authorize("no-such-client", CLAUDE).header("Accept-Language", "pt-BR,pt;q=0.9"))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertTrue(html.contains("Erro de conex&atilde;o"), html);
        assertTrue(html.contains("lang=\"pt\""));
    }

    @Test
    void aRedirectUriThatIsNotRegisteredForTheClientGetsAnErrorPageNotARedirect() throws Exception {
        String clientId = registerClient(CLAUDE);
        for (String bad : List.of("https://evil.example.com/cb", CLAUDE + "/", "http://localhost:1/callback")) {
            mvc.perform(authorize(clientId, bad)).andExpect(status().isBadRequest())
                    .andExpect(header().doesNotExist("Location"));
        }
        mvc.perform(get("/oauth/authorize").param("client_id", clientId).param("response_type", "code"))
                .andExpect(status().isBadRequest()).andExpect(header().doesNotExist("Location"));
        assertEquals(0, ephemeral.size());
    }

    @Test
    void aLoopbackClientMayChangeThePortAtAuthorizeTime() throws Exception {
        String clientId = registerClient("http://localhost:5000/callback");
        MvcResult result = mvc.perform(authorize(clientId, "http://localhost:6123/callback"))
                .andExpect(status().isFound()).andReturn();
        assertTrue(result.getResponse().getHeader("Location").startsWith("/oauth-consent.html?consent="));
        OAuthEphemeralStore.PendingConsent parked = ephemeral.claim(consentIdOf(result), "acme/ana").orElseThrow();
        assertEquals("http://localhost:6123/callback", parked.redirectUri(), "the code will be bound to the port used");
        // ... but not the host
        mvc.perform(authorize(clientId, "http://127.0.0.1:6123/callback")).andExpect(status().isBadRequest());
    }

    private static String consentIdOf(MvcResult result) {
        String location = result.getResponse().getHeader("Location");
        return location.substring(location.indexOf("consent=") + "consent=".length());
    }

    @Test
    void aValidRequestIsParkedAndTheBrowserGoesToTheGeneratedConsentPage() throws Exception {
        String clientId = registerClient(CLAUDE);
        MvcResult result = mvc.perform(authorize(clientId, CLAUDE, "scope", "mcp offline_access",
                "resource", OAuthTestKit.BASE + "/api/mcp")).andExpect(status().isFound()).andReturn();
        String location = result.getResponse().getHeader("Location");
        assertTrue(location.matches("/oauth-consent\\.html\\?consent=[A-Za-z0-9_-]{43}"), location);
        assertEquals(1, ephemeral.size());
        OAuthEphemeralStore.PendingConsent parked = ephemeral.claim(consentIdOf(result), "acme/ana").orElseThrow();
        assertEquals(clientId, parked.clientId());
        assertEquals("Claude", parked.clientName());
        assertEquals(CLAUDE, parked.redirectUri());
        assertEquals(CHALLENGE, parked.codeChallenge());
        assertEquals("st-1", parked.state());
        assertEquals("mcp offline_access", parked.scope());
        assertEquals(OAuthTestKit.BASE + "/api/mcp", parked.resource());
        assertEquals(OAuthTestKit.T0.plus(OAuthEphemeralStore.CONSENT_TTL), parked.expiresAt());
    }

    @Test
    void scopesWeDoNotKnowAreDroppedAndTheDefaultIsMcp() throws Exception {
        assertEquals("mcp", OAuthServerController.knownScopes(null));
        assertEquals("mcp", OAuthServerController.knownScopes("   "));
        assertEquals("mcp", OAuthServerController.knownScopes("admin superuser"));
        assertEquals("mcp offline_access", OAuthServerController.knownScopes("mcp admin offline_access mcp"));
        assertEquals("offline_access", OAuthServerController.knownScopes("offline_access"));
    }

    @Test
    void protocolErrorsGoBackToTheClientWithItsStateAfterTheRedirectUriWasVerified() throws Exception {
        String clientId = registerClient(CLAUDE);
        record Case(MockHttpServletRequestBuilder request, String error) {
        }
        List<Case> cases = List.of(
                new Case(authorize(clientId, CLAUDE, "response_type", "token"), "unsupported_response_type"),
                new Case(authorize(clientId, CLAUDE, "code_challenge_method", "plain"), "invalid_request"),
                new Case(authorize(clientId, CLAUDE, "code_challenge", "short"), "invalid_request"),
                new Case(authorize(clientId, CLAUDE, "resource", "https://other.example.com/api/mcp"), "invalid_target"),
                new Case(authorize(clientId, CLAUDE, "resource", OAuthTestKit.BASE + "/api/mcp/"), "invalid_target"));
        for (Case c : cases) {
            MvcResult result = mvc.perform(c.request()).andExpect(status().isFound()).andReturn();
            Map<String, String> query = queryOf(result.getResponse().getHeader("Location"));
            assertTrue(result.getResponse().getHeader("Location").startsWith(CLAUDE + "?"));
            assertEquals(c.error(), query.get("error"));
            assertEquals("st-1", query.get("state"));
        }
        assertEquals(0, ephemeral.size(), "nothing is parked for a refused request");
    }

    @Test
    void aMissingPkceChallengeIsInvalidRequest() throws Exception {
        String clientId = registerClient(CLAUDE);
        MvcResult result = mvc.perform(get("/oauth/authorize").param("response_type", "code")
                .param("client_id", clientId).param("redirect_uri", CLAUDE).param("code_challenge_method", "S256"))
                .andExpect(status().isFound()).andReturn();
        assertEquals("invalid_request", queryOf(result.getResponse().getHeader("Location")).get("error"));
    }

    @Test
    void aHostileStateIsEncodedAndCannotInjectParametersOrAFragment() throws Exception {
        String clientId = registerClient(CLAUDE);
        String hostile = "a&code=STOLEN#frag %7B{x}";
        MvcResult result = mvc.perform(authorize(clientId, CLAUDE, "response_type", "token", "state", hostile))
                .andExpect(status().isFound()).andReturn();
        String location = result.getResponse().getHeader("Location");
        assertFalse(location.contains("#"), location);
        assertFalse(location.contains("code=STOLEN"), location);
        Map<String, String> query = queryOf(location);
        assertEquals(hostile, query.get("state"));
        assertEquals(List.of("error", "state"), List.copyOf(query.keySet()));
    }

    @Test
    void withParamsEncodesNamesAndValuesAndRespectsAnExistingQuery() {
        assertEquals(CLAUDE + "?code=abc-_&state=s",
                OAuthServerController.withParams(CLAUDE, Map.of("code", "abc-_"), "s"));
        assertEquals("https://x.example/cb?q=1&error=access_denied",
                OAuthServerController.withParams("https://x.example/cb?q=1", Map.of("error", "access_denied"), null));
        assertEquals(CLAUDE + "?error=a+b%26c", OAuthServerController.withParams(CLAUDE, Map.of("error", "a b&c"), null));
    }

    // ------------------------------------------------------------------ token (wire level)

    private MvcResult tokenRaw(String ip, String... params) throws Exception {
        MockHttpServletRequestBuilder request = post("/oauth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .with(req -> {
                    req.setRemoteAddr(ip);
                    return req;
                });
        for (int i = 0; i + 1 < params.length; i += 2) {
            request.param(params[i], params[i + 1]);
        }
        return mvc.perform(request).andReturn();
    }

    @Test
    void theTokenEndpointRefusesAJsonBodyWith415() throws Exception {
        mvc.perform(post("/oauth/token").contentType(MediaType.APPLICATION_JSON)
                .content("{\"grant_type\":\"refresh_token\",\"refresh_token\":\"x\"}"))
                .andExpect(status().isUnsupportedMediaType());
    }

    @Test
    void tokenErrorsAreJsonAndNeverCacheable() throws Exception {
        MvcResult result = tokenRaw("10.2.2.2", "grant_type", "password");
        assertEquals(400, result.getResponse().getStatus());
        assertEquals("unsupported_grant_type", json(result).get("error").asText());
        assertTrue(result.getResponse().getHeader("Cache-Control").contains("no-store"));
        assertEquals("no-cache", result.getResponse().getHeader("Pragma"));

        MvcResult noGrant = tokenRaw("10.2.2.2");
        assertEquals("unsupported_grant_type", json(noGrant).get("error").asText());
        MvcResult noCode = tokenRaw("10.2.2.2", "grant_type", "authorization_code");
        assertEquals("invalid_grant", json(noCode).get("error").asText());
        MvcResult noRefresh = tokenRaw("10.2.2.2", "grant_type", "refresh_token");
        assertEquals("invalid_request", json(noRefresh).get("error").asText());
    }

    @Test
    void theTokenEndpointIsRateLimitedPerIpAt300APerMinute() throws Exception {
        for (int i = 0; i < OAuthServerController.TOKEN_CALLS_PER_IP_PER_MINUTE; i++) {
            assertEquals(400, tokenRaw("10.3.3.3", "grant_type", "password").getResponse().getStatus(), "call " + (i + 1));
        }
        MvcResult limited = tokenRaw("10.3.3.3", "grant_type", "password");
        assertEquals(429, limited.getResponse().getStatus());
        assertEquals("slow_down", json(limited).get("error").asText());
        assertEquals(400, tokenRaw("10.4.4.4", "grant_type", "password").getResponse().getStatus(),
                "another IP has its own budget");
    }

    @Test
    void aSigningOrDatabaseFaultIs503AndRevokesNothing() throws Exception {
        String hash = Pkce.sha256Hex("rt-live");
        store.register(new OAuthStore.OAuthClient("c-1", null, "Claude", List.of(CLAUDE), OAuthTestKit.T0, null));
        store.insertRefresh(new OAuthStore.RefreshRow(hash, "fam-1.v0", "c-1", "acme", "ana", "mcp",
                OAuthTestKit.T0, OAuthTestKit.T0.plusSeconds(3600), null, null, null));
        minter.failure = new IllegalStateException("oauth: npdev.auth.jwt.private-key-path is not configured");
        MvcResult result = tokenRaw("10.5.5.5", "grant_type", "refresh_token", "refresh_token", "rt-live",
                "client_id", "c-1");
        assertEquals(503, result.getResponse().getStatus());
        assertEquals("temporarily_unavailable", json(result).get("error").asText());
        OAuthStore.RefreshRow row = store.findRefresh(hash).orElseThrow();
        assertNull(row.revokedAt(), "a configuration fault is not a reason to end the user's connection");
        assertNull(row.replacedBy());
        minter.failure = null;
        assertEquals(200, tokenRaw("10.5.5.5", "grant_type", "refresh_token", "refresh_token", "rt-live",
                "client_id", "c-1").getResponse().getStatus(), "the same token works once the fault is gone");
    }

    @Test
    void aDisconnectInTheMiddleOfARefreshDoesNotReopenTheConnection() throws Exception {
        store.register(new OAuthStore.OAuthClient("c-1", null, "Claude", List.of(CLAUDE), OAuthTestKit.T0, null));
        store.insertRefresh(new OAuthStore.RefreshRow(Pkce.sha256Hex("rt-race"), "fam-1.v0", "c-1", "acme", "ana",
                "mcp", OAuthTestKit.T0, OAuthTestKit.T0.plusSeconds(3600), null, null, null));
        // The store the controller sees: the person presses Disconnect right after the old token is rotated.
        OAuthStore disconnectedMidway = (OAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                OAuthStore.class.getClassLoader(), new Class<?>[] {OAuthStore.class}, (proxy, method, args) -> {
                    Object result = method.invoke(store, args);
                    if ("markRotated".equals(method.getName())) {
                        store.revokeUserClient("acme", "ana", "c-1", OAuthTestKit.T0);
                    }
                    return result;
                });
        MockMvc racing = MockMvcBuilders.standaloneSetup(new OAuthServerController(settings, disconnectedMidway,
                ephemeral, minter, audit, new FixedBaseUrl())).build();

        racing.perform(post("/oauth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", "refresh_token").param("refresh_token", "rt-race").param("client_id", "c-1"))
                .andReturn();

        assertFalse(store.isFamilyActive("fam-1.v0", OAuthTestKit.T0), "no live row may survive the disconnect");
    }

    // ------------------------------------------------------------------ revoke

    @Test
    void revokeAlwaysAnswers200AndKillsTheFamilyOfAKnownToken() throws Exception {
        store.register(new OAuthStore.OAuthClient("c-1", null, "Claude", List.of(CLAUDE), OAuthTestKit.T0, null));
        String hash = Pkce.sha256Hex("rt-1");
        store.insertRefresh(new OAuthStore.RefreshRow(hash, "fam-1", "c-1", "acme", "ana", "mcp",
                OAuthTestKit.T0, OAuthTestKit.T0.plusSeconds(3600), null, null, null));

        for (String token : new String[]{"unknown", "", null}) {
            MockHttpServletRequestBuilder request = post("/oauth/revoke").contentType(MediaType.APPLICATION_FORM_URLENCODED);
            if (token != null) {
                request.param("token", token);
            }
            mvc.perform(request).andExpect(status().isOk());
        }
        assertNull(store.findRefresh(hash).orElseThrow().revokedAt(), "an unknown token revokes nothing");

        mvc.perform(post("/oauth/revoke").contentType(MediaType.APPLICATION_FORM_URLENCODED).param("token", "rt-1"))
                .andExpect(status().isOk());
        assertNotNull(store.findRefresh(hash).orElseThrow().revokedAt());
        assertEquals(1, audit.of("oauth.revoked").size());
        assertEquals("ana", audit.of("oauth.revoked").get(0).user());
    }
}
