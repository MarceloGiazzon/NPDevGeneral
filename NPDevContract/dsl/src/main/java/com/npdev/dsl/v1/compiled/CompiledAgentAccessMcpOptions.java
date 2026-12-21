package com.npdev.dsl.v1.compiled;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * SURF-3: compiled MCP-only options of {@code agentAccess.channels.mcp} -- {@code oauth} (per-user sign-in for MCP
 * clients such as claude.ai) and {@code apps} (interactive views). The defaults live here and nowhere else.
 */
public final class CompiledAgentAccessMcpOptions {
    /** Default lifetime of the access token (the app's own JWT), in minutes. */
    public static final int DEFAULT_ACCESS_TOKEN_MINUTES = 60;
    /** Default lifetime of a refresh token since the user consented, in days. */
    public static final int DEFAULT_REFRESH_TOKEN_DAYS = 30;

    private static final CompiledAgentAccessMcpOptions DEFAULTS =
            new CompiledAgentAccessMcpOptions(false, DEFAULT_ACCESS_TOKEN_MINUTES, DEFAULT_REFRESH_TOKEN_DAYS,
                    List.of(), false);

    private final boolean oauthEnabled;
    private final int accessTokenMinutes;
    private final int refreshTokenDays;
    private final List<String> extraRedirectUris;
    private final boolean appsEnabled;

    public CompiledAgentAccessMcpOptions(boolean oauthEnabled, int accessTokenMinutes, int refreshTokenDays,
            List<String> extraRedirectUris, boolean appsEnabled) {
        this.oauthEnabled = oauthEnabled;
        this.accessTokenMinutes = accessTokenMinutes;
        this.refreshTokenDays = refreshTokenDays;
        this.extraRedirectUris = extraRedirectUris == null ? new ArrayList<>() : new ArrayList<>(extraRedirectUris);
        this.appsEnabled = appsEnabled;
    }

    /** The options of an mcp channel that declares neither {@code oauth} nor {@code apps}: everything off, default lifetimes. */
    public static CompiledAgentAccessMcpOptions defaults() { return DEFAULTS; }

    public boolean isOauthEnabled() { return oauthEnabled; }

    public int getAccessTokenMinutes() { return accessTokenMinutes; }

    public int getRefreshTokenDays() { return refreshTokenDays; }

    public List<String> getExtraRedirectUris() { return Collections.unmodifiableList(extraRedirectUris); }

    public boolean hasApps() { return appsEnabled; }
}
