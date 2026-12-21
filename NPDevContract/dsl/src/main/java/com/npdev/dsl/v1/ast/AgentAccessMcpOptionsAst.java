package com.npdev.dsl.v1.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * SURF-3: the MCP-only options of {@code agentAccess.channels.mcp} -- {@code oauth} (per-user sign-in) and
 * {@code apps} (interactive views). {@code null} on a field means the model did not declare it; the defaults are
 * applied by the compiler (see {@code CompiledAgentAccessMcpOptions}), never here.
 */
public final class AgentAccessMcpOptionsAst {
    private final Boolean oauthEnabled;
    private final Integer accessTokenMinutes;
    private final Integer refreshTokenDays;
    private final List<String> extraRedirectUris;
    private final Boolean appsEnabled;

    public AgentAccessMcpOptionsAst(Boolean oauthEnabled, Integer accessTokenMinutes, Integer refreshTokenDays,
            List<String> extraRedirectUris, Boolean appsEnabled) {
        this.oauthEnabled = oauthEnabled;
        this.accessTokenMinutes = accessTokenMinutes;
        this.refreshTokenDays = refreshTokenDays;
        this.extraRedirectUris = extraRedirectUris == null ? new ArrayList<>() : new ArrayList<>(extraRedirectUris);
        this.appsEnabled = appsEnabled;
    }

    /** {@code oauth.enabled}; null when no {@code oauth} object was declared. */
    public Boolean getOauthEnabled() { return oauthEnabled; }

    public Integer getAccessTokenMinutes() { return accessTokenMinutes; }

    public Integer getRefreshTokenDays() { return refreshTokenDays; }

    public List<String> getExtraRedirectUris() { return Collections.unmodifiableList(extraRedirectUris); }

    /** {@code apps.enabled}; null when no {@code apps} object was declared. */
    public Boolean getAppsEnabled() { return appsEnabled; }
}
