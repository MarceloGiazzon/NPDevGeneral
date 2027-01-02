package com.finalexec.oauth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.agent.AgentApiExecutor;
import com.finalexec.agent.LoopbackToolCall;
import com.finalexec.auth.JwtSigner;
import com.finalexec.config.JwtBearerAuthFilter;
import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.dbschema.InternalColumnDefinition;
import com.npdev.kernel.dbschema.InternalIndexDefinition;
import com.npdev.kernel.dbschema.InternalTableDefinition;
import com.npdev.kernel.dbschema.NpdevOAuthClientTable;
import com.npdev.kernel.dbschema.NpdevOAuthRefreshTokenTable;
import com.npdev.kernel.storage.sql.H2Dialect;
import com.npdev.kernel.storage.sql.SqlDialect;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

import javax.sql.DataSource;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * SURF-8, end to end through the REAL {@link JwtBearerAuthFilter}: an anonymous client discovers OAuth from
 * the 401 challenge, registers, is sent to the consent page, a signed-in user (login JWT, as the app's own
 * login issues) allows, the code is exchanged for an access token minted by the real
 * {@link OAuthAccessTokenMinter} against the identity tables, and THAT token is accepted by the filter on
 * {@code /api/mcp}. Also: the consent decision is CSRF-protected for a cookie session, refresh rotates, and a
 * replayed refresh token kills the family. The app-independent logic has its own tests in runtimehost-core;
 * this one proves the filter, the signer, the minter and the controllers agree with each other.
 */
class OAuthEndToEndTest {

    private static final String BASE = "https://rides.example.com";
    private static final String ISS = BASE;
    private static final String AUD = "rides-api";
    private static final String CLAUDE = "https://claude.ai/api/mcp/auth_callback";
    private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    private static final String CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
    private static final String METADATA_URL = BASE + "/.well-known/oauth-protected-resource/api/mcp";
    private static final IdentityPackTableNames TABLES =
            new IdentityPackTableNames("t_users", "t_roles", "t_user_roles", "t_perms");

    private static final String MODEL = """
            { "namespace": "ride.hailing", "dslVersion": "3.0.0", "version": "1.0",
              "agentAccess": { "assistant": { "name": "Rides", "instructions": "x" },
                "channels": { "mcp": { "enabled": true, "oauth": { "enabled": true } } },
                "expose": [ { "concept": "Ride", "operations": ["list", "get"] } ] },
              "concepts": [ { "name": "Ride", "fields": [
                { "name": "id", "type": "uuid", "id": true, "required": true },
                { "name": "city", "type": "string" } ] } ] }
            """;

    /** Stands in for AgentMcpController: answers with who the (real) filter authenticated. */
    @RestController
    static class McpStub {
        @RequestMapping("/api/mcp")
        public Map<String, Object> mcp(HttpServletRequest request) {
            Map<?, ?> claims = (Map<?, ?>) request.getAttribute("npdev.auth.claims");
            return Map.of("sub", claims.get("sub"), "tenant", claims.get("tenant_id"), "roles", claims.get("roles"));
        }
    }

    /** Stands in for the rest of the REST API: anything the filter lets through answers 200. */
    @RestController
    static class RestStub {
        @RequestMapping({"/api/concepts/{name}", "/api/auth/invite", "/api/admin/credentials", "/api/auth/sessions",
                "/api/agent/mcp-token"})
        public Map<String, Object> rest() {
            return Map.of("ok", true);
        }
    }

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> audit = new CopyOnWriteArrayList<>();
    private volatile boolean oauthEnabled = true;
    private KeyPair keys;
    private DataSource dataSource;
    private OAuthEphemeralStore ephemeral;
    private MockMvc mvc;
    private String loginJwt;

    @BeforeEach
    void setUp(@TempDir Path tempDir) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keys = generator.generateKeyPair();
        Path publicKey = tempDir.resolve("public.pem");
        Files.writeString(publicKey, "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(keys.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----\n");

        dataSource = new DriverManagerDataSource("jdbc:h2:mem:oauth-e2e-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            for (String ddl : ddlFor(NpdevOAuthClientTable.definition())) {
                s.execute(ddl);
            }
            for (String ddl : ddlFor(NpdevOAuthRefreshTokenTable.definition())) {
                s.execute(ddl);
            }
            s.execute("CREATE TABLE t_users (id VARCHAR(64) PRIMARY KEY, tenant_id VARCHAR(64), username VARCHAR(64),"
                    + " active BOOLEAN, token_version INT)");
            s.execute("CREATE TABLE t_roles (id VARCHAR(64) PRIMARY KEY, tenant_id VARCHAR(64), name VARCHAR(64))");
            s.execute("CREATE TABLE t_user_roles (user_id VARCHAR(64), role_id VARCHAR(64), tenant_id VARCHAR(64))");
            s.execute("INSERT INTO t_users VALUES ('u1','acme','ana',TRUE,3)");
            s.execute("INSERT INTO t_roles VALUES ('r1','acme','Driver')");
            s.execute("INSERT INTO t_user_roles VALUES ('u1','r1','acme')");
        }

        OAuthServerController.Settings settings = new OAuthServerController.Settings() {
            @Override public boolean enabled() { return oauthEnabled; }
            @Override public int accessTokenMinutes() { return 60; }
            @Override public int refreshTokenDays() { return 30; }
            @Override public List<String> extraRedirectUris() { return List.of(); }
            @Override public String resourceName() { return "ride.hailing"; }
            @Override public boolean cimdEnabled() { return false; }
        };
        PublicBaseUrl baseUrl = new PublicBaseUrl(BASE);
        OAuthServerController.Audit recorder = (action, tenant, user, details) -> audit.add(action);
        ephemeral = new OAuthEphemeralStore(Clock.systemUTC());
        JdbcOAuthStore store = new JdbcOAuthStore(dataSource);
        OAuthAccessTokenMinter minter = new OAuthAccessTokenMinter(mapper, () -> keys.getPrivate(), ISS, AUD,
                () -> dataSource, () -> Optional.of(TABLES));
        ModelHolder holder = new ModelHolder(compile(MODEL, tempDir));
        AuthenticatedCallerResolver callers = new AuthenticatedCallerResolver(
                () -> (claims, headers) -> ExecutionContext.of(String.valueOf(claims.get("tenant_id")),
                        String.valueOf(claims.get("sub"))), holder);

        JwtBearerAuthFilter filter = new JwtBearerAuthFilter(mapper, new DefaultResourceLoader(), ISS, AUD,
                publicKey.toString(),
                request -> settings.enabled() ? PublicBaseUrl.resourceMetadataUrl(baseUrl.of(request)) : null,
                grant -> settings.enabled() && store.isFamilyActive(grant, Clock.systemUTC().instant()));
        mvc = MockMvcBuilders.standaloneSetup(
                        new OAuthMetadataController(settings, baseUrl),
                        new OAuthServerController(settings, store, ephemeral, minter, recorder, baseUrl),
                        new OAuthConsentApiController(settings, store, ephemeral, recorder, callers, minter),
                        new McpStub(), new RestStub())
                .addFilters(filter).build();

        loginJwt = new JwtSigner(mapper, keys.getPrivate(), ISS, AUD, 3600).sign("acme", "ana", List.of("Driver"), 3);
    }

    @AfterEach
    void close() {
        ephemeral.close();
    }

    private static CompiledModel compile(String json, Path dir) throws Exception {
        Path path = dir.resolve("model.json");
        Files.writeString(path, json);
        return new ModelCompiler().compile(new JsonModelParser().parse(path));
    }

    private static List<String> ddlFor(InternalTableDefinition table) {
        SqlDialect dialect = H2Dialect.INSTANCE;
        Set<String> keyed = new LinkedHashSet<>(table.primaryKey().columns());
        for (InternalIndexDefinition index : table.indexes()) {
            keyed.addAll(index.columns());
        }
        List<String> columns = new ArrayList<>();
        for (InternalColumnDefinition column : table.columns()) {
            String type = switch (column.type()) {
                case TEXT, LARGE_TEXT, JSON_DOCUMENT -> keyed.contains(column.name())
                        ? dialect.keyableTextColumnType() : dialect.portableColumnType("TEXT");
                case TIMESTAMP -> dialect.portableColumnType("TIMESTAMP");
                case INTEGER -> dialect.portableColumnType("INTEGER");
                case BIGINT -> dialect.portableColumnType("BIGINT");
            };
            columns.add(column.name() + " " + type + (column.required() ? " NOT NULL" : ""));
        }
        columns.add("PRIMARY KEY (" + String.join(", ", table.primaryKey().columns()) + ")");
        List<String> statements = new ArrayList<>();
        statements.add("CREATE TABLE " + table.name() + " (" + String.join(", ", columns) + ")");
        for (InternalIndexDefinition index : table.indexes()) {
            statements.add("CREATE " + (index.unique() ? "UNIQUE " : "") + "INDEX " + index.name()
                    + " ON " + table.name() + " (" + String.join(", ", index.columns()) + ")");
        }
        return statements;
    }

    // ------------------------------------------------------------------ steps

    private JsonNode json(MvcResult result) throws Exception {
        return mapper.readTree(result.getResponse().getContentAsString());
    }

    private String registerClient() throws Exception {
        MvcResult result = mvc.perform(post("/oauth/register").contentType(MediaType.APPLICATION_JSON)
                .content("{\"client_name\":\"Claude\",\"redirect_uris\":[\"" + CLAUDE + "\"],"
                        + "\"token_endpoint_auth_method\":\"none\"}")).andReturn();
        assertEquals(201, result.getResponse().getStatus());
        return json(result).get("client_id").asText();
    }

    /** authorize as Claude's browser does -- carrying a STALE session cookie -- and return the consent id. */
    private String authorize(String clientId) throws Exception {
        MvcResult result = mvc.perform(get("/oauth/authorize").cookie(new Cookie("npdev_jwt", "stale.expired.cookie"))
                .param("response_type", "code").param("client_id", clientId).param("redirect_uri", CLAUDE)
                .param("code_challenge", CHALLENGE).param("code_challenge_method", "S256").param("state", "s1")
                .param("resource", BASE + "/api/mcp")).andReturn();
        assertEquals(302, result.getResponse().getStatus(), "a stale cookie must not turn /oauth/authorize into a 401");
        String location = result.getResponse().getHeader("Location");
        assertTrue(location.startsWith("/oauth-consent.html?consent="), location);
        return location.substring(location.indexOf('=') + 1);
    }

    private MockHttpServletRequestBuilder withBearer(MockHttpServletRequestBuilder request, String jwt) {
        return request.header("Authorization", "Bearer " + jwt);
    }

    private String allow(String consentId) throws Exception {
        MvcResult shown = mvc.perform(withBearer(get("/api/oauth/consent/" + consentId), loginJwt)).andReturn();
        assertEquals(200, shown.getResponse().getStatus(), shown.getResponse().getContentAsString());
        assertEquals("ana", json(shown).get("user").asText());
        assertTrue(json(shown).get("tools").size() > 0, "the page lists what the client will be able to do");
        MvcResult decided = mvc.perform(withBearer(post("/api/oauth/consent/" + consentId), loginJwt)
                .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"allow\"}")).andReturn();
        assertEquals(200, decided.getResponse().getStatus(), decided.getResponse().getContentAsString());
        String redirectTo = json(decided).get("redirectTo").asText();
        return URLDecoder.decode(UriComponentsBuilder.fromUriString(redirectTo).build().getQueryParams()
                .getFirst("code"), StandardCharsets.UTF_8);
    }

    private MvcResult token(String... params) throws Exception {
        MockHttpServletRequestBuilder request = post("/oauth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED);
        for (int i = 0; i + 1 < params.length; i += 2) {
            request.param(params[i], params[i + 1]);
        }
        return mvc.perform(request).andReturn();
    }

    private JsonNode exchange(String clientId, String code) throws Exception {
        MvcResult result = token("grant_type", "authorization_code", "code", code, "client_id", clientId,
                "redirect_uri", CLAUDE, "code_verifier", VERIFIER, "resource", BASE + "/api/mcp");
        assertEquals(200, result.getResponse().getStatus(), result.getResponse().getContentAsString());
        return json(result);
    }

    // ------------------------------------------------------------------ the tests

    @Test
    void claudeDiscoversOAuthConsentsAndTheIssuedAccessTokenIsAcceptedOnTheMcpEndpoint() throws Exception {
        // 1. no credential: the 401 that starts the flow, and the documents it points at are anonymous
        MvcResult challenge = mvc.perform(post("/api/mcp").contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn();
        assertEquals(401, challenge.getResponse().getStatus());
        assertEquals("Bearer resource_metadata=\"" + METADATA_URL + "\"",
                challenge.getResponse().getHeader("WWW-Authenticate"));
        MvcResult resourceDoc = mvc.perform(get("/.well-known/oauth-protected-resource/api/mcp")).andReturn();
        assertEquals(200, resourceDoc.getResponse().getStatus());
        assertEquals(BASE + "/api/mcp", json(resourceDoc).get("resource").asText());
        assertEquals(BASE, json(resourceDoc).get("authorization_servers").get(0).asText());
        assertEquals(200, mvc.perform(get("/.well-known/oauth-authorization-server")).andReturn().getResponse().getStatus());

        // 2. register, authorize, consent as the signed-in user, exchange
        String clientId = registerClient();
        JsonNode tokens = exchange(clientId, allow(authorize(clientId)));
        String access = tokens.get("access_token").asText();
        assertEquals(3600, tokens.get("expires_in").asInt());

        // 3. the access token is an ordinary app JWT: the real filter accepts it on /api/mcp
        MvcResult ok = mvc.perform(withBearer(post("/api/mcp").contentType(MediaType.APPLICATION_JSON).content("{}"), access))
                .andReturn();
        assertEquals(200, ok.getResponse().getStatus(), ok.getResponse().getContentAsString());
        assertEquals("ana", json(ok).get("sub").asText());
        assertEquals("acme", json(ok).get("tenant").asText());
        // the execution context upper-cases role names; the point is the role comes from the identity tables
        assertEquals("DRIVER", json(ok).get("roles").get(0).asText().toUpperCase(java.util.Locale.ROOT),
                "roles read fresh from the identity tables");

        // 4. a tampered token is invalid_token WITH the challenge
        String tampered = access.substring(0, access.length() - 4) + (access.endsWith("AAAA") ? "BBBB" : "AAAA");
        MvcResult bad = mvc.perform(withBearer(post("/api/mcp").contentType(MediaType.APPLICATION_JSON).content("{}"), tampered))
                .andReturn();
        assertEquals(401, bad.getResponse().getStatus());
        assertEquals("Bearer error=\"invalid_token\", resource_metadata=\"" + METADATA_URL + "\"",
                bad.getResponse().getHeader("WWW-Authenticate"));

        assertEquals(List.of("oauth.client.registered", "oauth.consent.granted", "oauth.token.issued"), audit);
    }

    private int status(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn()
                .getResponse().getStatus();
    }

    /** SEC-APPS-2: what an AI assistant holds opens the MCP endpoint and nothing else. */
    @Test
    void theAssistantsAccessTokenIsRefusedOutsideTheMcpEndpoint() throws Exception {
        String clientId = registerClient();
        String access = exchange(clientId, allow(authorize(clientId))).get("access_token").asText();

        assertEquals(200, status(withBearer(post("/api/mcp"), access)), "the MCP endpoint takes it");
        for (String path : new String[] {"/api/concepts/customers", "/api/auth/invite", "/api/admin/credentials",
                "/api/auth/sessions", "/api/agent/mcp-token", "/api/oauth/connections", "/api/oauth/consent/x"}) {
            assertEquals(401, status(withBearer(get(path), access)), path);
            assertEquals(401, status(get(path).cookie(new Cookie("npdev_jwt", access))), "as a cookie: " + path);
        }
        assertEquals(401, status(withBearer(post("/api/mcp/../concepts/customers"), access)), "no dot-segment walk");
        // The good case: an ordinary sign-in token keeps working on both.
        assertEquals(200, status(withBearer(get("/api/concepts/customers"), loginJwt)));
        assertEquals(200, status(withBearer(post("/api/mcp"), loginJwt)));
    }

    @Test
    void disconnectingTheAppRefusesItsAccessTokenAtOnce() throws Exception {
        String clientId = registerClient();
        String access = exchange(clientId, allow(authorize(clientId))).get("access_token").asText();
        String other = registerClient();
        String others = exchange(other, allow(authorize(other))).get("access_token").asText();
        assertEquals(200, status(withBearer(post("/api/mcp"), access)));

        assertEquals(200, mvc.perform(withBearer(delete("/api/oauth/connections/" + clientId), loginJwt)).andReturn()
                .getResponse().getStatus());

        MvcResult refused = mvc.perform(withBearer(post("/api/mcp").contentType(MediaType.APPLICATION_JSON)
                .content("{}"), access)).andReturn();
        assertEquals(401, refused.getResponse().getStatus(), "the connection was removed");
        assertTrue(refused.getResponse().getHeader("WWW-Authenticate").startsWith("Bearer error=\"invalid_token\""),
                "the client is told to connect again");
        assertEquals(200, status(withBearer(post("/api/mcp"), others)), "the other app stays connected");
    }

    /** The request headers an MCP tool call really sends to the app, captured on a loopback socket. */
    private Map<String, String> headersOfAToolCall(String access, String channel) throws Exception {
        Map<String, String> seen = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        HttpServer app = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        app.createContext("/", exchange -> {
            exchange.getRequestHeaders().forEach((name, values) -> seen.put(name, values.get(0)));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        app.start();
        try {
            new AgentApiExecutor(mapper, () -> app.getAddress().getPort()).getJson("/api/concepts/rides",
                    new AgentApiExecutor.Credentials("Authorization", "Bearer " + access, channel));
        } finally {
            app.stop(0);
        }
        return seen;
    }

    private int statusFrom(String address, MockHttpServletRequestBuilder request) throws Exception {
        return status(request.with(sent -> {
            sent.setRemoteAddr(address);
            return sent;
        }));
    }

    /** The MCP endpoint runs a tool by calling the app's own REST API with the assistant's token: that still works. */
    @Test
    void theAppsOwnToolCallStillReachesTheRestApiAndNobodyElseCanPoseAsIt() throws Exception {
        String clientId = registerClient();
        String access = exchange(clientId, allow(authorize(clientId))).get("access_token").asText();
        Map<String, String> toolCall = headersOfAToolCall(access, "mcp");
        String proof = toolCall.get(LoopbackToolCall.HEADER);
        assertNotNull(proof, "the executor says who it is: " + toolCall.keySet());
        assertNull(headersOfAToolCall(access, "telegram").get(LoopbackToolCall.HEADER), "only for MCP tools");

        MockHttpServletRequestBuilder rides = withBearer(get("/api/concepts/rides"), access)
                .header(LoopbackToolCall.HEADER, proof);
        assertEquals(200, statusFrom("127.0.0.1", rides));
        assertEquals(401, statusFrom("203.0.113.9", rides), "the secret counts only from this machine");
        assertEquals(401, statusFrom("127.0.0.1",
                withBearer(get("/api/concepts/rides"), access).header(LoopbackToolCall.HEADER, "guess")));

        assertEquals(200, mvc.perform(withBearer(delete("/api/oauth/connections/" + clientId), loginJwt)).andReturn()
                .getResponse().getStatus());
        assertEquals(401, statusFrom("127.0.0.1", rides), "a removed connection stops its tool calls too");
    }

    /** A claim of the same name from another issuer (Amazon Cognito has "token_use") restricts nothing. */
    @Test
    void aTokenWithoutNpdevsOwnMarkIsAnOrdinarySignInToken() throws Exception {
        assertEquals(200, status(withBearer(get("/api/concepts/customers"), loginJwt)));
        String manual = new JwtSigner(mapper, keys.getPrivate(), ISS, AUD, 3600)
                .signMcp("acme", "ana", List.of("Driver"), 3, null, null);
        assertEquals(200, status(withBearer(post("/api/mcp"), manual)), "a token made by hand opens the MCP endpoint");
        assertEquals(401, status(withBearer(get("/api/concepts/customers"), manual)), "and nothing else");
    }

    @Test
    void refreshRotatesAndAReplayedRefreshTokenKillsTheWholeFamily() throws Exception {
        String clientId = registerClient();
        JsonNode first = exchange(clientId, allow(authorize(clientId)));
        String refresh1 = first.get("refresh_token").asText();

        MvcResult rotated = token("grant_type", "refresh_token", "refresh_token", refresh1, "client_id", clientId);
        assertEquals(200, rotated.getResponse().getStatus());
        String refresh2 = json(rotated).get("refresh_token").asText();
        String access2 = json(rotated).get("access_token").asText();
        assertEquals(200, mvc.perform(withBearer(post("/api/mcp").contentType(MediaType.APPLICATION_JSON).content("{}"),
                access2)).andReturn().getResponse().getStatus(), "the refreshed access token works");

        MvcResult replay = token("grant_type", "refresh_token", "refresh_token", refresh1, "client_id", clientId);
        assertEquals(400, replay.getResponse().getStatus());
        assertEquals("invalid_grant", json(replay).get("error").asText());
        MvcResult dead = token("grant_type", "refresh_token", "refresh_token", refresh2, "client_id", clientId);
        assertEquals("invalid_grant", json(dead).get("error").asText(), "the newest token died with the family");
        assertTrue(audit.contains("oauth.refresh.reuse_detected"));
    }

    @Test
    void aRefreshForADisabledUserIsInvalidGrantAndNoNewTokenIsMinted() throws Exception {
        String clientId = registerClient();
        String refresh = exchange(clientId, allow(authorize(clientId))).get("refresh_token").asText();
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("UPDATE t_users SET active = FALSE");
        }
        MvcResult result = token("grant_type", "refresh_token", "refresh_token", refresh, "client_id", clientId);
        assertEquals(400, result.getResponse().getStatus());
        assertEquals("invalid_grant", json(result).get("error").asText());
    }

    @Test
    void endingTheUsersSessionsDisconnectsTheAppAndAPendingCode() throws Exception {
        String clientId = registerClient();
        String refresh = exchange(clientId, allow(authorize(clientId))).get("refresh_token").asText();
        String pending = allow(authorize(clientId));
        // What "Sign out everywhere", a password change and a password reset all do.
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("UPDATE t_users SET token_version = 4 WHERE username = 'ana'");
        }

        MvcResult code = token("grant_type", "authorization_code", "code", pending, "client_id", clientId,
                "redirect_uri", CLAUDE, "code_verifier", VERIFIER);
        assertEquals("invalid_grant", json(code).path("error").asText(), code.getResponse().getContentAsString());
        MvcResult after = token("grant_type", "refresh_token", "refresh_token", refresh, "client_id", clientId);
        assertEquals("invalid_grant", json(after).path("error").asText(), after.getResponse().getContentAsString());
    }

    @Test
    void theConsentDecisionOfACookieSessionNeedsTheCsrfHeader() throws Exception {
        String clientId = registerClient();
        String consentId = authorize(clientId);
        assertEquals(200, mvc.perform(get("/api/oauth/consent/" + consentId).cookie(new Cookie("npdev_jwt", loginJwt)))
                .andReturn().getResponse().getStatus());
        MockHttpServletRequestBuilder forged = post("/api/oauth/consent/" + consentId)
                .cookie(new Cookie("npdev_jwt", loginJwt)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"allow\"}");
        MvcResult refused = mvc.perform(forged).andReturn();
        assertEquals(403, refused.getResponse().getStatus(), "a forged cross-site POST cannot grant access");
        assertTrue(refused.getResponse().getContentAsString().contains("csrf_header_required"));
        assertTrue(audit.stream().noneMatch(a -> a.equals("oauth.consent.granted")));

        MvcResult allowed = mvc.perform(post("/api/oauth/consent/" + consentId)
                .cookie(new Cookie("npdev_jwt", loginJwt)).header("X-NPDev-Request", "1")
                .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"allow\"}")).andReturn();
        assertEquals(200, allowed.getResponse().getStatus());
    }

    @Test
    void theConsentApiNeedsASignedInUserAndAnotherUserCannotTakeTheConsentOver() throws Exception {
        String consentId = authorize(registerClient());
        assertEquals(401, mvc.perform(get("/api/oauth/consent/" + consentId)).andReturn().getResponse().getStatus());
        assertEquals(401, mvc.perform(post("/api/oauth/consent/" + consentId).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"allow\"}")).andReturn().getResponse().getStatus());
        assertEquals(401, mvc.perform(get("/api/oauth/connections")).andReturn().getResponse().getStatus());

        assertEquals(200, mvc.perform(withBearer(get("/api/oauth/consent/" + consentId), loginJwt)).andReturn()
                .getResponse().getStatus());
        String bob = new JwtSigner(mapper, keys.getPrivate(), ISS, AUD, 3600).sign("acme", "bob", List.of("Driver"), 0);
        assertEquals(404, mvc.perform(withBearer(get("/api/oauth/consent/" + consentId), bob)).andReturn()
                .getResponse().getStatus());
    }

    @Test
    void connectionsShowTheConnectedClientAndDisconnectingEndsItsRefreshToken() throws Exception {
        String clientId = registerClient();
        String refresh = exchange(clientId, allow(authorize(clientId))).get("refresh_token").asText();
        JsonNode list = json(mvc.perform(withBearer(get("/api/oauth/connections"), loginJwt)).andReturn());
        assertEquals(1, list.get("connections").size());
        assertEquals(clientId, list.get("connections").get(0).get("clientId").asText());

        assertEquals(200, mvc.perform(withBearer(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .delete("/api/oauth/connections/" + clientId).header("X-NPDev-Request", "1"), loginJwt))
                .andReturn().getResponse().getStatus());
        MvcResult after = token("grant_type", "refresh_token", "refresh_token", refresh, "client_id", clientId);
        assertEquals("invalid_grant", json(after).get("error").asText());
        assertEquals(0, json(mvc.perform(withBearer(get("/api/oauth/connections"), loginJwt)).andReturn())
                .get("connections").size());
    }

    @Test
    void whenOAuthIsOffThereIsNoChallengeAndEveryOAuthRouteIs404() throws Exception {
        oauthEnabled = false;
        MvcResult noCredential = mvc.perform(post("/api/mcp").contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn();
        assertEquals(401, noCredential.getResponse().getStatus());
        assertNull(noCredential.getResponse().getHeader("WWW-Authenticate"));
        assertEquals(404, mvc.perform(get("/.well-known/oauth-protected-resource/api/mcp")).andReturn().getResponse().getStatus());
        assertEquals(404, mvc.perform(get("/.well-known/oauth-authorization-server")).andReturn().getResponse().getStatus());
        assertEquals(404, mvc.perform(get("/oauth/authorize").param("client_id", "x")).andReturn().getResponse().getStatus());
        assertEquals(404, mvc.perform(withBearer(get("/api/oauth/connections"), loginJwt)).andReturn().getResponse().getStatus());
        assertNotNull(loginJwt);
    }
}
