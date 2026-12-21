package com.finalexec.oauth;

import com.finalexec.agent.AgentToolCatalog;
import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SURF-8: the bindings between the OAuth controllers and the compiled model -- the switch
 * ({@link ModelOAuthSettings}), the signed-in user and the tool titles the consent page lists
 * ({@link AuthenticatedCallerResolver}) -- against REAL compiled models.
 */
class OAuthModelBindingsTest {

    private static final String MODEL_TEMPLATE = """
            {
              "namespace": "ride.hailing",
              "dslVersion": "3.0.0",
              "version": "1.0",
              "agentAccess": {
                "assistant": { "name": "Rides", "instructions": "Answer briefly." },
                "channels": { "mcp": { "enabled": %s %s } },
                "expose": [
                  { "concept": "Pigment", "operations": ["list", "get"], "description": "Pigments for sale." },
                  { "concept": "StockEntry", "operations": ["list", "update"], "roles": ["Staff"] }
                ]
              },
              "concepts": [
                { "name": "Pigment", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "name", "type": "string", "required": true } ] },
                { "name": "StockEntry", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "kg", "type": "decimal", "precision": 10, "scale": 2 } ] }
              ]
            }
            """;

    private static final String OAUTH_ON = ", \"oauth\": { \"enabled\": true, \"accessTokenMinutes\": 45,"
            + " \"refreshTokenDays\": 14, \"extraRedirectUris\": [\"https://mcp-client.example.com/oauth/callback\"] }";

    private static CompiledModel model(boolean mcpEnabled, String oauthBlock) throws Exception {
        Path path = Files.createTempFile("oauth-bindings-", ".json");
        Files.writeString(path, MODEL_TEMPLATE.formatted(mcpEnabled, oauthBlock));
        return new ModelCompiler().compile(new JsonModelParser().parse(path));
    }

    // ------------------------------------------------------------------ the switch

    @Test
    void oauthIsOnOnlyWhenTheMcpChannelAndItsOAuthBlockAreBothEnabled() throws Exception {
        assertTrue(new ModelOAuthSettings(new ModelHolder(model(true, OAUTH_ON))).enabled());
        assertFalse(new ModelOAuthSettings(new ModelHolder(model(true, ""))).enabled(), "no oauth block");
        assertFalse(new ModelOAuthSettings(new ModelHolder(model(false, OAUTH_ON))).enabled(), "mcp channel off");
        assertFalse(new ModelOAuthSettings(new ModelHolder(model(true,
                ", \"oauth\": { \"enabled\": false }"))).enabled());
    }

    @Test
    void theSettingsComeFromTheModelWithTheDocumentedDefaults() throws Exception {
        ModelOAuthSettings on = new ModelOAuthSettings(new ModelHolder(model(true, OAUTH_ON)));
        assertEquals(45, on.accessTokenMinutes());
        assertEquals(14, on.refreshTokenDays());
        assertEquals(List.of("https://mcp-client.example.com/oauth/callback"), on.extraRedirectUris());
        assertEquals("ride.hailing", on.resourceName());
        assertFalse(on.cimdEnabled());

        ModelOAuthSettings defaults = new ModelOAuthSettings(new ModelHolder(model(true,
                ", \"oauth\": { \"enabled\": true }")));
        assertEquals(60, defaults.accessTokenMinutes());
        assertEquals(30, defaults.refreshTokenDays());
        assertEquals(List.of(), defaults.extraRedirectUris());
    }

    @Test
    void aModelReloadFlipsTheSwitchWithoutRebuildingAnything() throws Exception {
        ModelHolder holder = new ModelHolder(model(true, ""));
        ModelOAuthSettings settings = new ModelOAuthSettings(holder);
        assertFalse(settings.enabled());
        holder.swap(model(true, OAUTH_ON));
        assertTrue(settings.enabled());
        holder.swap(model(false, OAUTH_ON));
        assertFalse(settings.enabled());
    }

    // ------------------------------------------------------------------ the signed-in user

    private static MockHttpServletRequest signedIn() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/oauth/consent/x");
        request.setAttribute(AuthenticatedCallerResolver.CLAIMS_ATTRIBUTE, Map.of("sub", "ana", "tenant_id", "acme"));
        return request;
    }

    private static AuthenticatedCallerResolver resolverFor(CompiledModel model, Set<String> roles) {
        return new AuthenticatedCallerResolver(
                () -> (claims, headers) -> ExecutionContext.of(String.valueOf(claims.get("tenant_id")),
                        String.valueOf(claims.get("sub"))).withRoles(roles),
                new ModelHolder(model));
    }

    @Test
    void theCallerIsTheUserTheJwtFilterAuthenticatedAndSeesOnlyTheToolsHisRolesAllow() throws Exception {
        CompiledModel model = model(true, OAUTH_ON);
        OAuthConsentApiController.Caller plain = resolverFor(model, Set.of("USER")).current(signedIn()).orElseThrow();
        assertEquals("acme", plain.tenantId());
        assertEquals("ana", plain.username());
        List<String> plainTitles = plain.toolTitles();
        assertEquals(AgentToolCatalog.toolsFor(model, Set.of("USER")).stream().map(AgentToolCatalog.AgentTool::title).toList(),
                plainTitles);
        assertFalse(plainTitles.isEmpty());

        List<String> staffTitles = resolverFor(model, Set.of("Staff")).current(signedIn()).orElseThrow().toolTitles();
        assertTrue(staffTitles.size() > plainTitles.size(), "Staff is offered the StockEntry tools too");
        assertNotEquals(plainTitles, staffTitles);
    }

    @Test
    void noClaimsAnAnonymousContextOrNoResolverMeansNobodyIsSignedIn() throws Exception {
        CompiledModel model = model(true, OAUTH_ON);
        AuthenticatedCallerResolver resolver = resolverFor(model, Set.of("USER"));
        assertEquals(Optional.empty(), resolver.current(new MockHttpServletRequest("GET", "/api/oauth/connections")));
        MockHttpServletRequest empty = new MockHttpServletRequest("GET", "/api/oauth/connections");
        empty.setAttribute(AuthenticatedCallerResolver.CLAIMS_ATTRIBUTE, Map.of());
        assertEquals(Optional.empty(), resolver.current(empty));
        MockHttpServletRequest notAMap = new MockHttpServletRequest("GET", "/api/oauth/connections");
        notAMap.setAttribute(AuthenticatedCallerResolver.CLAIMS_ATTRIBUTE, "ana");
        assertEquals(Optional.empty(), resolver.current(notAMap));

        AuthenticatedCallerResolver anonymous = new AuthenticatedCallerResolver(
                () -> (claims, headers) -> ExecutionContext.anonymous(), new ModelHolder(model));
        assertEquals(Optional.empty(), anonymous.current(signedIn()), "a context with no actor is nobody");
        AuthenticatedCallerResolver none = new AuthenticatedCallerResolver(() -> null, new ModelHolder(model));
        assertEquals(Optional.empty(), none.current(signedIn()));
    }
}
