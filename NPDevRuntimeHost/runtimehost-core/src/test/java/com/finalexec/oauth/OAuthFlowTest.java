package com.finalexec.oauth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.oauth.OAuthTestKit.FakeMinter;
import com.finalexec.oauth.OAuthTestKit.FakeSettings;
import com.finalexec.oauth.OAuthTestKit.FixedBaseUrl;
import com.finalexec.oauth.OAuthTestKit.HeaderCallers;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * SURF-8: the whole OAuth flow through the real controllers and a real {@link JdbcOAuthStore} on H2:
 * register, authorize, consent (claim, decide), code exchange, refresh with rotation, reuse detection,
 * and every negative the card lists. Collaborators that belong to the app (who is signed in, the JWT
 * minter) are fakes; their real counterparts are covered by their own tests.
 */
class OAuthFlowTest {

    private static final String CLAUDE = OAuthServerControllerTest.CLAUDE;
    private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    private static final String ANA = "acme/ana";
    private static final String BOB = "acme/bob";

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
        mvc = MockMvcBuilders.standaloneSetup(
                new OAuthServerController(settings, store, ephemeral, minter, audit, new FixedBaseUrl()),
                new OAuthConsentApiController(settings, store, ephemeral, audit, new HeaderCallers(), minter)).build();
    }

    @AfterEach
    void close() {
        ephemeral.close();
    }

    // ------------------------------------------------------------------ steps

    private JsonNode json(MvcResult result) throws Exception {
        return mapper.readTree(result.getResponse().getContentAsString());
    }

    private String register() throws Exception {
        MvcResult result = mvc.perform(post("/oauth/register").contentType(MediaType.APPLICATION_JSON)
                .content("{\"client_name\":\"Claude\",\"redirect_uris\":[\"" + CLAUDE + "\"],"
                        + "\"token_endpoint_auth_method\":\"none\"}")).andReturn();
        assertEquals(201, result.getResponse().getStatus());
        return json(result).get("client_id").asText();
    }

    /** authorize with the RFC 7636 challenge; returns the consent id from the 302. */
    private String authorize(String clientId) throws Exception {
        MvcResult result = mvc.perform(get("/oauth/authorize").param("response_type", "code")
                .param("client_id", clientId).param("redirect_uri", CLAUDE)
                .param("code_challenge", OAuthServerControllerTest.CHALLENGE).param("code_challenge_method", "S256")
                .param("state", "st-1").param("scope", "mcp offline_access")
                .param("resource", OAuthTestKit.BASE + "/api/mcp")).andReturn();
        assertEquals(302, result.getResponse().getStatus());
        String location = result.getResponse().getHeader("Location");
        assertTrue(location.startsWith("/oauth-consent.html?consent="), location);
        return location.substring(location.indexOf('=') + 1);
    }

    private MvcResult consentGet(String consentId, String user) throws Exception {
        MockHttpServletRequestBuilder request = get("/api/oauth/consent/" + consentId);
        if (user != null) {
            request.header(OAuthTestKit.USER_HEADER, user);
        }
        return mvc.perform(request).andReturn();
    }

    private MvcResult consentPost(String consentId, String user, String decision) throws Exception {
        MockHttpServletRequestBuilder request = post("/api/oauth/consent/" + consentId)
                .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"" + decision + "\"}");
        if (user != null) {
            request.header(OAuthTestKit.USER_HEADER, user);
        }
        return mvc.perform(request).andReturn();
    }

    private static Map<String, String> queryOf(String url) {
        Map<String, String> out = new LinkedHashMap<>();
        UriComponentsBuilder.fromUriString(url).build().getQueryParams().forEach((k, v) ->
                out.put(k, URLDecoder.decode(v.get(0), StandardCharsets.UTF_8)));
        return out;
    }

    /** The whole consent leg as {@code user}; returns the authorization code. */
    private String obtainCode(String clientId, String user) throws Exception {
        String consentId = authorize(clientId);
        assertEquals(200, consentGet(consentId, user).getResponse().getStatus());
        MvcResult decided = consentPost(consentId, user, "allow");
        assertEquals(200, decided.getResponse().getStatus());
        String redirectTo = json(decided).get("redirectTo").asText();
        assertTrue(redirectTo.startsWith(CLAUDE + "?code="), redirectTo);
        assertEquals("st-1", queryOf(redirectTo).get("state"));
        return queryOf(redirectTo).get("code");
    }

    private MvcResult token(String... params) throws Exception {
        MockHttpServletRequestBuilder request = post("/oauth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED);
        for (int i = 0; i + 1 < params.length; i += 2) {
            request.param(params[i], params[i + 1]);
        }
        return mvc.perform(request).andReturn();
    }

    private MvcResult exchange(String clientId, String code, String verifier, String redirectUri) throws Exception {
        return token("grant_type", "authorization_code", "code", code, "client_id", clientId,
                "redirect_uri", redirectUri, "code_verifier", verifier);
    }

    private MvcResult refresh(String clientId, String refreshToken) throws Exception {
        return token("grant_type", "refresh_token", "refresh_token", refreshToken, "client_id", clientId);
    }

    private void assertGrantError(MvcResult result, String error) throws Exception {
        assertEquals(400, result.getResponse().getStatus(), result.getResponse().getContentAsString());
        assertEquals(error, json(result).get("error").asText());
    }

    // ------------------------------------------------------------------ the happy path and reuse detection

    @Test
    void registerAuthorizeConsentTokenRefreshThenReuseKillsTheFamily() throws Exception {
        settings.accessMinutes = 45;
        String clientId = register();
        String consentId = authorize(clientId);

        // consent GET claims the request and shows what the user is about to allow
        MvcResult shown = consentGet(consentId, ANA);
        assertEquals(200, shown.getResponse().getStatus());
        JsonNode view = json(shown);
        assertEquals(List.of("clientName", "redirectHost", "loopbackOnly", "user", "tools"),
                List.copyOf(mapper.convertValue(view, Map.class).keySet()));
        assertEquals("Claude", view.get("clientName").asText());
        assertEquals("claude.ai", view.get("redirectHost").asText());
        assertFalse(view.get("loopbackOnly").asBoolean());
        assertEquals("ana", view.get("user").asText());
        assertEquals(HeaderCallers.TOOLS, mapper.convertValue(view.get("tools"), List.class));

        // consent POST allow -> redirectTo carries the code and the client's state
        MvcResult decided = consentPost(consentId, ANA, "allow");
        assertEquals(200, decided.getResponse().getStatus());
        Map<String, String> back = queryOf(json(decided).get("redirectTo").asText());
        String code = back.get("code");
        assertNotNull(code);
        assertEquals("st-1", back.get("state"));
        assertEquals(1, audit.of("oauth.consent.granted").size());

        // code exchange
        MvcResult issued = exchange(clientId, code, VERIFIER, CLAUDE);
        assertEquals(200, issued.getResponse().getStatus(), issued.getResponse().getContentAsString());
        assertTrue(issued.getResponse().getHeader("Cache-Control").contains("no-store"));
        assertEquals("no-cache", issued.getResponse().getHeader("Pragma"));
        JsonNode tokens = json(issued);
        assertEquals(List.of("access_token", "token_type", "expires_in", "refresh_token", "scope"),
                List.copyOf(mapper.convertValue(tokens, Map.class).keySet()));
        assertEquals("access.acme.ana.1.45", tokens.get("access_token").asText(), "minted for the consenting user, 45 minutes");
        assertEquals("Bearer", tokens.get("token_type").asText());
        assertEquals(2700, tokens.get("expires_in").asInt());
        assertEquals("mcp offline_access", tokens.get("scope").asText());
        String refresh1 = tokens.get("refresh_token").asText();
        assertEquals(43, refresh1.length());
        // the database holds the hash, never the token
        OAuthStore.RefreshRow row1 = store.findRefresh(Pkce.sha256Hex(refresh1)).orElseThrow();
        assertEquals("ana", row1.username());
        assertEquals("acme", row1.tenantId());
        assertEquals(OAuthTestKit.T0.plus(Duration.ofDays(30)), row1.expiresAt());
        assertTrue(store.findRefresh(refresh1).isEmpty(), "the plain token is not a key");

        // refresh rotates
        clock.advance(Duration.ofMinutes(50));
        MvcResult rotated = refresh(clientId, refresh1);
        assertEquals(200, rotated.getResponse().getStatus(), rotated.getResponse().getContentAsString());
        String refresh2 = json(rotated).get("refresh_token").asText();
        assertEquals("access.acme.ana.2.45", json(rotated).get("access_token").asText());
        assertTrue(!refresh2.equals(refresh1));
        assertNotNull(store.findRefresh(Pkce.sha256Hex(refresh1)).orElseThrow().replacedBy());
        assertEquals(row1.familyId(), store.findRefresh(Pkce.sha256Hex(refresh2)).orElseThrow().familyId(),
                "rotation stays in one family");
        List<OAuthStore.ClientConnection> connections = store.connectionsOf("acme", "ana", 0, clock.instant());
        assertEquals(1, connections.size());
        assertEquals(OAuthTestKit.T0, connections.get(0).connectedAt(), "connected since the first consent, not the last refresh");
        assertEquals(OAuthTestKit.T0.plus(Duration.ofMinutes(50)), connections.get(0).lastUsedAt(), "last used = the last refresh");

        // the OLD refresh token is replayed: reuse -> invalid_grant, whole family revoked
        assertGrantError(refresh(clientId, refresh1), "invalid_grant");
        assertEquals(1, audit.of("oauth.refresh.reuse_detected").size());
        assertEquals("ana", audit.of("oauth.refresh.reuse_detected").get(0).user());
        // ... so the NEW refresh token is dead too
        assertGrantError(refresh(clientId, refresh2), "invalid_grant");
        assertNotNull(store.findRefresh(Pkce.sha256Hex(refresh2)).orElseThrow().revokedAt());
        assertTrue(store.connectionsOf("acme", "ana", 0, clock.instant()).isEmpty());
        assertEquals(List.of("authorization_code", "refresh_token"),
                audit.of("oauth.token.issued").stream().map(e -> e.details().get("grant")).toList());
    }

    @Test
    void theRefreshTokenLifetimeFollowsTheModelSetting() throws Exception {
        settings.refreshDays = 7;
        String clientId = register();
        String refresh = json(exchange(clientId, obtainCode(clientId, ANA), VERIFIER, CLAUDE)).get("refresh_token").asText();
        assertEquals(OAuthTestKit.T0.plus(Duration.ofDays(7)),
                store.findRefresh(Pkce.sha256Hex(refresh)).orElseThrow().expiresAt());
        clock.advance(Duration.ofDays(7).plusSeconds(1));
        assertGrantError(refresh(clientId, refresh), "invalid_grant");
    }

    // ------------------------------------------------------------------ code exchange negatives

    @Test
    void aWrongVerifierIsInvalidGrantAndTheCodeIsGone() throws Exception {
        String clientId = register();
        String code = obtainCode(clientId, ANA);
        assertGrantError(exchange(clientId, code, "x".repeat(43), CLAUDE), "invalid_grant");
        assertGrantError(exchange(clientId, code, VERIFIER, CLAUDE), "invalid_grant");
        assertEquals(0, audit.of("oauth.token.issued").size());
    }

    @Test
    void aMalformedVerifierIsInvalidGrant() throws Exception {
        String clientId = register();
        assertGrantError(exchange(clientId, obtainCode(clientId, ANA), "short", CLAUDE), "invalid_grant");
        assertGrantError(exchange(clientId, obtainCode(clientId, ANA), "", CLAUDE), "invalid_grant");
    }

    @Test
    void aCodeIsBoundToItsClientAndRedirectUri() throws Exception {
        String clientId = register();
        String other = register();
        assertGrantError(exchange(other, obtainCode(clientId, ANA), VERIFIER, CLAUDE), "invalid_grant");
        assertGrantError(exchange(clientId, obtainCode(clientId, ANA), VERIFIER, "https://evil.example.com/cb"),
                "invalid_grant");
        assertGrantError(exchange(clientId, obtainCode(clientId, ANA), VERIFIER, CLAUDE + "/"), "invalid_grant");
    }

    @Test
    void anExpiredCodeIsInvalidGrant() throws Exception {
        String clientId = register();
        String code = obtainCode(clientId, ANA);
        clock.advance(OAuthEphemeralStore.CODE_TTL.plusSeconds(1));
        assertGrantError(exchange(clientId, code, VERIFIER, CLAUDE), "invalid_grant");
    }

    @Test
    void aCodeWorksOnceOnly() throws Exception {
        String clientId = register();
        String code = obtainCode(clientId, ANA);
        assertEquals(200, exchange(clientId, code, VERIFIER, CLAUDE).getResponse().getStatus());
        assertGrantError(exchange(clientId, code, VERIFIER, CLAUDE), "invalid_grant");
        assertGrantError(token("grant_type", "authorization_code", "code", "never-issued", "client_id", clientId,
                "redirect_uri", CLAUDE, "code_verifier", VERIFIER), "invalid_grant");
    }

    @Test
    void theResourceParameterMustBeTheMcpUrlWhenSent() throws Exception {
        String clientId = register();
        MvcResult wrong = token("grant_type", "authorization_code", "code", obtainCode(clientId, ANA),
                "client_id", clientId, "redirect_uri", CLAUDE, "code_verifier", VERIFIER,
                "resource", "https://other.example.com/api/mcp");
        assertGrantError(wrong, "invalid_target");
        MvcResult right = token("grant_type", "authorization_code", "code", obtainCode(clientId, ANA),
                "client_id", clientId, "redirect_uri", CLAUDE, "code_verifier", VERIFIER,
                "resource", OAuthTestKit.BASE + "/api/mcp");
        assertEquals(200, right.getResponse().getStatus());
    }

    @Test
    void aUserWhoVanishedBetweenConsentAndExchangeGetsNoTokenAndNoRefreshRow() throws Exception {
        String clientId = register();
        String code = obtainCode(clientId, ANA);
        minter.gone.add(ANA);
        assertGrantError(exchange(clientId, code, VERIFIER, CLAUDE), "invalid_grant");
        assertTrue(store.connectionsOf("acme", "ana", 0, clock.instant()).isEmpty());
    }

    @Test
    void signingOutEverywhereKillsTheGrantAndAPendingCode() throws Exception {
        String clientId = register();
        String refresh = json(exchange(clientId, obtainCode(clientId, ANA), VERIFIER, CLAUDE)).get("refresh_token").asText();
        String bob = json(exchange(clientId, obtainCode(clientId, BOB), VERIFIER, CLAUDE)).get("refresh_token").asText();
        String pending = obtainCode(clientId, ANA);

        minter.signOutEverywhere(ANA);

        assertEquals("{\"connections\":[]}", mvc.perform(get("/api/oauth/connections")
                .header(OAuthTestKit.USER_HEADER, ANA)).andReturn().getResponse().getContentAsString(),
                "a dead grant is not listed as connected");
        assertGrantError(exchange(clientId, pending, VERIFIER, CLAUDE), "invalid_grant");
        assertGrantError(refresh(clientId, refresh), "invalid_grant");
        assertNotNull(store.findRefresh(Pkce.sha256Hex(refresh)).orElseThrow().revokedAt(), "and it is revoked");
        assertEquals(200, refresh(clientId, bob).getResponse().getStatus(), "bob was not signed out");
        // Connecting again is a new grant under the new version.
        String again = json(exchange(clientId, obtainCode(clientId, ANA), VERIFIER, CLAUDE)).get("refresh_token").asText();
        assertEquals(200, refresh(clientId, again).getResponse().getStatus());
    }

    // ------------------------------------------------------------------ refresh negatives

    @Test
    void aRefreshTokenOfAnotherClientIsInvalidGrant() throws Exception {
        String clientId = register();
        String other = register();
        String refresh = json(exchange(clientId, obtainCode(clientId, ANA), VERIFIER, CLAUDE)).get("refresh_token").asText();
        assertGrantError(refresh(other, refresh), "invalid_grant");
        assertGrantError(refresh(clientId, "not-a-token"), "invalid_grant");
        assertEquals(200, refresh(clientId, refresh).getResponse().getStatus(), "the right client still can");
    }

    @Test
    void aRefreshForAUserWhoIsGoneOrDisabledEndsTheFamily() throws Exception {
        String clientId = register();
        String refresh = json(exchange(clientId, obtainCode(clientId, ANA), VERIFIER, CLAUDE)).get("refresh_token").asText();
        minter.gone.add(ANA);
        assertGrantError(refresh(clientId, refresh), "invalid_grant");
        assertNotNull(store.findRefresh(Pkce.sha256Hex(refresh)).orElseThrow().revokedAt());
        minter.gone.clear();
        assertGrantError(refresh(clientId, refresh), "invalid_grant");
    }

    @Test
    void twoRefreshesRacingOnOneTokenYieldExactlyOneWinner() throws Exception {
        String clientId = register();
        String refresh = json(exchange(clientId, obtainCode(clientId, ANA), VERIFIER, CLAUDE)).get("refresh_token").asText();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                Callable<Integer> call = () -> {
                    go.await();
                    return refresh(clientId, refresh).getResponse().getStatus();
                };
                results.add(pool.submit(call));
            }
            go.countDown();
            List<Integer> statuses = List.of(results.get(0).get(), results.get(1).get());
            assertEquals(1, statuses.stream().filter(s -> s == 200).count(), statuses.toString());
            assertEquals(1, statuses.stream().filter(s -> s == 400).count(), statuses.toString());
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ consent

    @Test
    void aSecondUserCannotClaimOrDecideAConsentTheFirstUserReadFirst() throws Exception {
        String clientId = register();
        String consentId = authorize(clientId);
        assertEquals(200, consentGet(consentId, ANA).getResponse().getStatus());
        assertEquals(404, consentGet(consentId, BOB).getResponse().getStatus());
        assertEquals(404, consentPost(consentId, BOB, "allow").getResponse().getStatus());
        assertEquals(200, consentGet(consentId, ANA).getResponse().getStatus(), "the claimer can read again");
        MvcResult decided = consentPost(consentId, ANA, "allow");
        assertEquals(200, decided.getResponse().getStatus());
        String code = queryOf(json(decided).get("redirectTo").asText()).get("code");
        assertEquals("access.acme.ana.1.60", json(exchange(clientId, code, VERIFIER, CLAUDE)).get("access_token").asText(),
                "the token is for the claimer, never for the user who tried to take over");
        assertEquals(0, audit.of("oauth.consent.denied").size());
    }

    @Test
    void aConsentCannotBeDecidedWithoutHavingBeenClaimedFirst() throws Exception {
        String consentId = authorize(register());
        assertEquals(404, consentPost(consentId, ANA, "allow").getResponse().getStatus());
        assertEquals(200, consentGet(consentId, ANA).getResponse().getStatus(), "still pending, nothing was consumed");
    }

    @Test
    void denyRedirectsWithAccessDeniedAndConsumesTheConsent() throws Exception {
        String clientId = register();
        String consentId = authorize(clientId);
        consentGet(consentId, ANA);
        MvcResult denied = consentPost(consentId, ANA, "deny");
        assertEquals(200, denied.getResponse().getStatus());
        Map<String, String> back = queryOf(json(denied).get("redirectTo").asText());
        assertEquals(CLAUDE, json(denied).get("redirectTo").asText().split("\\?")[0]);
        assertEquals("access_denied", back.get("error"));
        assertEquals("st-1", back.get("state"));
        assertFalse(back.containsKey("code"));
        assertEquals(1, audit.of("oauth.consent.denied").size());
        assertEquals(0, audit.of("oauth.consent.granted").size());
        assertEquals(404, consentPost(consentId, ANA, "allow").getResponse().getStatus(), "decided once");
    }

    @Test
    void anAllowedConsentCannotBeReplayed() throws Exception {
        String clientId = register();
        String consentId = authorize(clientId);
        consentGet(consentId, ANA);
        assertEquals(200, consentPost(consentId, ANA, "allow").getResponse().getStatus());
        assertEquals(404, consentPost(consentId, ANA, "allow").getResponse().getStatus());
        assertEquals(404, consentGet(consentId, ANA).getResponse().getStatus());
    }

    @Test
    void anExpiredConsentIsGone() throws Exception {
        String consentId = authorize(register());
        clock.advance(OAuthEphemeralStore.CONSENT_TTL.plusSeconds(1));
        assertEquals(404, consentGet(consentId, ANA).getResponse().getStatus());
        assertEquals(404, consentPost(consentId, ANA, "allow").getResponse().getStatus());
    }

    @Test
    void anUnknownConsentIsGone() throws Exception {
        assertEquals(404, consentGet("nope", ANA).getResponse().getStatus());
        assertEquals(404, consentPost("nope", ANA, "allow").getResponse().getStatus());
    }

    @Test
    void aDecisionThatIsNeitherAllowNorDenyIs400AndConsumesNothing() throws Exception {
        String consentId = authorize(register());
        consentGet(consentId, ANA);
        assertEquals(400, consentPost(consentId, ANA, "maybe").getResponse().getStatus());
        assertEquals(400, mvc.perform(post("/api/oauth/consent/" + consentId).header(OAuthTestKit.USER_HEADER, ANA)
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn().getResponse().getStatus());
        assertEquals(200, consentPost(consentId, ANA, "allow").getResponse().getStatus());
    }

    @Test
    void nobodySignedInSeesNothingOfTheApiAndNobodyWhenOAuthIsOff() throws Exception {
        String consentId = authorize(register());
        assertEquals(404, consentGet(consentId, null).getResponse().getStatus());
        assertEquals(404, consentPost(consentId, null, "allow").getResponse().getStatus());
        assertEquals(404, mvc.perform(get("/api/oauth/connections")).andReturn().getResponse().getStatus());
        assertEquals(404, mvc.perform(delete("/api/oauth/connections/x")).andReturn().getResponse().getStatus());

        settings.enabled = false;
        assertEquals(404, consentGet(consentId, ANA).getResponse().getStatus());
        assertEquals(404, mvc.perform(get("/api/oauth/connections").header(OAuthTestKit.USER_HEADER, ANA))
                .andReturn().getResponse().getStatus());
    }

    // ------------------------------------------------------------------ connections

    @Test
    void connectionsListsOnlyTheSignedInUsersClientsInTheShapeThePageExpects() throws Exception {
        String clientId = register();
        exchange(clientId, obtainCode(clientId, ANA), VERIFIER, CLAUDE);
        clock.advance(Duration.ofMinutes(5));
        String bobClient = register();
        exchange(bobClient, obtainCode(bobClient, BOB), VERIFIER, CLAUDE);

        MvcResult mine = mvc.perform(get("/api/oauth/connections").header(OAuthTestKit.USER_HEADER, ANA)).andReturn();
        assertEquals(200, mine.getResponse().getStatus());
        JsonNode body = json(mine);
        assertEquals(List.of("connections"), List.copyOf(mapper.convertValue(body, Map.class).keySet()));
        assertEquals(1, body.get("connections").size());
        JsonNode connection = body.get("connections").get(0);
        assertEquals(List.of("clientId", "clientName", "connectedAt", "lastUsedAt"),
                List.copyOf(mapper.convertValue(connection, Map.class).keySet()));
        assertEquals(clientId, connection.get("clientId").asText());
        assertEquals("Claude", connection.get("clientName").asText());
        assertEquals(OAuthTestKit.T0, java.time.Instant.parse(connection.get("connectedAt").asText()),
                "ISO-8601 UTC");
        assertTrue(connection.get("lastUsedAt").asText().endsWith("Z"));
        assertTrue(mvc.perform(get("/api/oauth/connections").header(OAuthTestKit.USER_HEADER, "acme/carol")).andReturn()
                .getResponse().getContentAsString().contains("\"connections\":[]"));
    }

    @Test
    void disconnectRevokesEveryTokenOfTheUsersForThatClientAndNobodyElses() throws Exception {
        String clientId = register();
        String ana = json(exchange(clientId, obtainCode(clientId, ANA), VERIFIER, CLAUDE)).get("refresh_token").asText();
        String bob = json(exchange(clientId, obtainCode(clientId, BOB), VERIFIER, CLAUDE)).get("refresh_token").asText();

        MvcResult result = mvc.perform(delete("/api/oauth/connections/" + clientId)
                .header(OAuthTestKit.USER_HEADER, ANA)).andReturn();
        assertEquals(200, result.getResponse().getStatus());
        assertEquals(1, json(result).get("revoked").asInt());
        assertEquals(1, audit.of("oauth.revoked").size());
        assertGrantError(refresh(clientId, ana), "invalid_grant");
        assertEquals(200, refresh(clientId, bob).getResponse().getStatus(), "bob's connection is untouched");

        MvcResult again = mvc.perform(delete("/api/oauth/connections/" + clientId)
                .header(OAuthTestKit.USER_HEADER, ANA)).andReturn();
        assertEquals(0, json(again).get("revoked").asInt());
        assertEquals(1, audit.of("oauth.revoked").size(), "nothing revoked, nothing audited");
    }

    // ------------------------------------------------------------------ audit hygiene

    @Test
    void noAuditDetailEverCarriesATokenACodeOrAVerifier() throws Exception {
        String clientId = register();
        String consentId = authorize(clientId);
        consentGet(consentId, ANA);
        String code = queryOf(json(consentPost(consentId, ANA, "allow")).get("redirectTo").asText()).get("code");
        JsonNode issued = json(exchange(clientId, code, VERIFIER, CLAUDE));
        String refresh1 = issued.get("refresh_token").asText();
        JsonNode rotated = json(refresh(clientId, refresh1));
        refresh(clientId, refresh1); // reuse
        mvc.perform(post("/oauth/revoke").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("token", rotated.get("refresh_token").asText()));

        List<String> secrets = List.of(code, VERIFIER, refresh1, issued.get("access_token").asText(),
                rotated.get("refresh_token").asText(), rotated.get("access_token").asText(), consentId,
                OAuthServerControllerTest.CHALLENGE);
        assertTrue(audit.entries.size() >= 5, "client.registered, granted, issued, reuse_detected, revoked");
        for (OAuthTestKit.AuditEntry entry : audit.entries) {
            String everything = entry.action() + entry.tenant() + entry.user() + entry.details();
            for (String secret : secrets) {
                assertFalse(everything.contains(secret), entry.action() + " leaks a secret");
            }
        }
        assertNull(audit.of("oauth.client.registered").get(0).user());
    }
}
