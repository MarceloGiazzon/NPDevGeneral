package com.npdev.dsl.v1.compiled;

/** Compiled form of one agent channel's enablement (mcp / telegram / whatsapp). */
public final class CompiledAgentAccessChannel {
    private final boolean enabled;
    private final CompiledAgentAccessMcpOptions mcpOptions;

    public CompiledAgentAccessChannel(boolean enabled) {
        this(enabled, null);
    }

    /** SURF-3: {@code mcpOptions} is only ever set on the mcp channel; null when the model declares neither oauth nor apps. */
    public CompiledAgentAccessChannel(boolean enabled, CompiledAgentAccessMcpOptions mcpOptions) {
        this.enabled = enabled;
        this.mcpOptions = mcpOptions;
    }

    public boolean isEnabled() { return enabled; }

    /** SURF-3: true when the model declared {@code oauth} and/or {@code apps} on this (mcp) channel. */
    public boolean hasMcpOptions() { return mcpOptions != null; }

    /** SURF-3: the mcp options, never null -- a channel that declared none answers the defaults (everything off). */
    public CompiledAgentAccessMcpOptions getMcpOptions() {
        return mcpOptions == null ? CompiledAgentAccessMcpOptions.defaults() : mcpOptions;
    }
}
