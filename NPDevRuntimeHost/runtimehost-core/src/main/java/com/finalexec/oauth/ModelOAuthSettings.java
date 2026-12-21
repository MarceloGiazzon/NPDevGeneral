package com.finalexec.oauth;

import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.CompiledAgentAccess;
import com.npdev.dsl.v1.compiled.CompiledAgentAccessChannel;
import com.npdev.dsl.v1.compiled.CompiledAgentAccessMcpOptions;
import com.npdev.dsl.v1.compiled.CompiledModel;

import java.util.List;

/**
 * SURF-8: {@link OAuthServerController.Settings} read from the compiled model on every call, so a model
 * hot reload that flips {@code agentAccess.channels.mcp.oauth.enabled} takes effect at once.
 */
public final class ModelOAuthSettings implements OAuthServerController.Settings {

    private final ModelHolder modelHolder;

    public ModelOAuthSettings(ModelHolder modelHolder) {
        this.modelHolder = modelHolder;
    }

    private CompiledAgentAccessChannel mcp() {
        CompiledModel model = modelHolder.get();
        CompiledAgentAccess access = model == null ? null : model.getAgentAccess();
        return access == null || access.getChannels() == null ? null : access.getChannels().getMcp();
    }

    private CompiledAgentAccessMcpOptions options() {
        CompiledAgentAccessChannel mcp = mcp();
        return mcp == null ? CompiledAgentAccessMcpOptions.defaults() : mcp.getMcpOptions();
    }

    @Override
    public boolean enabled() {
        CompiledAgentAccessChannel mcp = mcp();
        return mcp != null && mcp.isEnabled() && mcp.getMcpOptions().isOauthEnabled();
    }

    @Override
    public int accessTokenMinutes() {
        return options().getAccessTokenMinutes();
    }

    @Override
    public int refreshTokenDays() {
        return options().getRefreshTokenDays();
    }

    @Override
    public List<String> extraRedirectUris() {
        return options().getExtraRedirectUris();
    }

    @Override
    public String resourceName() {
        CompiledModel model = modelHolder.get();
        String namespace = model == null ? null : model.getNamespace();
        return namespace == null || namespace.isBlank() ? "NPDev app" : namespace;
    }

    @Override
    public boolean cimdEnabled() {
        return false;
    }
}
