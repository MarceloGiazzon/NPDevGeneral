package com.npdev.dsl.v1.ast;

/** Which agent channels are enabled. Each channel absent/false by default. */
public final class AgentAccessChannelsAst {
    private final boolean mcp;
    private final boolean telegram;
    private final boolean whatsapp;
    private final AgentAccessMcpOptionsAst mcpOptions;

    public AgentAccessChannelsAst(boolean mcp, boolean telegram, boolean whatsapp) {
        this(mcp, telegram, whatsapp, null);
    }

    /** SURF-3: {@code mcpOptions} carries {@code channels.mcp.oauth} / {@code .apps}; null when the model declares neither. */
    public AgentAccessChannelsAst(boolean mcp, boolean telegram, boolean whatsapp, AgentAccessMcpOptionsAst mcpOptions) {
        this.mcp = mcp;
        this.telegram = telegram;
        this.whatsapp = whatsapp;
        this.mcpOptions = mcpOptions;
    }

    public boolean isMcp() { return mcp; }

    public boolean isTelegram() { return telegram; }

    public boolean isWhatsapp() { return whatsapp; }

    /** SURF-3: nullable. */
    public AgentAccessMcpOptionsAst getMcpOptions() { return mcpOptions; }
}
