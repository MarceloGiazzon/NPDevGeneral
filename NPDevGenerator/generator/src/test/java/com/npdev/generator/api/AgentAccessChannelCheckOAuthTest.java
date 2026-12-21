package com.npdev.generator.api;

import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.compiled.CompiledAgentAccess;
import com.npdev.dsl.v1.compiled.CompiledAgentAccessChannel;
import com.npdev.dsl.v1.compiled.CompiledAgentAccessChannels;
import com.npdev.dsl.v1.compiled.CompiledAgentAccessMcpOptions;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.settings.NpdevSettings;
import com.npdev.dsl.v1.settings.SettingResolver;
import com.npdev.dsl.v1.settings.SettingScope;
import com.npdev.dsl.v1.settings.SettingStore;
import com.npdev.dsl.v1.settings.SettingTarget;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SURF-8 (V-8): an app whose MCP channel has OAuth on needs people who can sign in to approve the connection --
 * {@code auth.mode=jwt} and the identity pack. The generator refuses to emit an app that enables OAuth without
 * them, with a message that says what to add. OAuth off, or MCP off, asks for nothing.
 */
class AgentAccessChannelCheckOAuthTest {

    @Test
    void oauthWithoutJwtModeIsRefused() {
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> AgentAccessChannelCheck.verify(model(true, true, true), resolver("apikey")));
        assertTrue(refused.getMessage().contains("agentAccess.channels.mcp.oauth"), refused.getMessage());
        assertTrue(refused.getMessage().contains("auth.mode=jwt"), refused.getMessage());
        assertTrue(refused.getMessage().contains("identity pack"), refused.getMessage());
        assertTrue(refused.getMessage().contains("config.json"), refused.getMessage());
    }

    @Test
    void oauthWithoutTheIdentityPackIsRefusedEvenInJwtMode() {
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> AgentAccessChannelCheck.verify(model(true, true, false), resolver("jwt")));
        assertTrue(refused.getMessage().contains("agentAccess.channels.mcp.oauth"), refused.getMessage());
    }

    @Test
    void oauthInJwtModeWithTheIdentityPackIsAccepted() {
        assertDoesNotThrow(() -> AgentAccessChannelCheck.verify(model(true, true, true), resolver("jwt")));
    }

    @Test
    void mcpWithoutOauthAsksForNothing() {
        assertDoesNotThrow(() -> AgentAccessChannelCheck.verify(model(true, false, false), resolver("apikey")));
    }

    @Test
    void aDisabledMcpChannelIgnoresTheOauthFlag() {
        assertDoesNotThrow(() -> AgentAccessChannelCheck.verify(model(false, true, false), resolver("apikey")));
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private static SettingResolver resolver(String authMode) {
        return new SettingResolver(SettingStore.builder()
                .layer(SettingScope.APP, SettingTarget.APP_SELECTOR,
                        Map.of(NpdevSettings.AUTH_MODE.id(), authMode), "test")
                .build());
    }

    private static CompiledModel model(boolean mcpEnabled, boolean oauth, boolean identityPack) {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        if (identityPack) {
            concepts.put("identity::User", concept("identity::User", "identity_users"));
            concepts.put("identity::Role", concept("identity::Role", "identity_roles"));
            concepts.put("identity::UserRole", concept("identity::UserRole", "identity_user_roles"));
            concepts.put("identity::UserRolePermission",
                    concept("identity::UserRolePermission", "identity_user_role_permissions"));
        }
        CompiledAgentAccessChannel mcp = new CompiledAgentAccessChannel(mcpEnabled, new CompiledAgentAccessMcpOptions(
                oauth, CompiledAgentAccessMcpOptions.DEFAULT_ACCESS_TOKEN_MINUTES,
                CompiledAgentAccessMcpOptions.DEFAULT_REFRESH_TOKEN_DAYS, List.of(), false));
        CompiledAgentAccess agentAccess = new CompiledAgentAccess(null,
                new CompiledAgentAccessChannels(mcp, null, null), List.of());
        return new CompiledModel("oauth-check-demo", ModelAst.DEFAULT_DSL_VERSION, "1.0.0", concepts,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), null, null,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                null, agentAccess);
    }

    private static CompiledConcept concept(String name, String tableName) {
        return new CompiledConcept(name, name.replace("::", "_"), tableName, List.of());
    }
}
