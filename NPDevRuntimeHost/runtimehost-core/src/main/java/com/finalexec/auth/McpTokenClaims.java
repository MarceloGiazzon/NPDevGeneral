package com.finalexec.auth;

/**
 * The claims that mark a token as an AI assistant's. Such a token opens the MCP endpoint ({@code /api/mcp}) and
 * nothing else; the sign-in filter refuses it everywhere else. Any {@link #USE} value means "not a sign-in token".
 */
public final class McpTokenClaims {

    /** What the token is for. Absent on an ordinary sign-in token. */
    public static final String USE = "npdev_use";
    /** The {@link #USE} value of an AI assistant's token. */
    public static final String USE_MCP = "mcp";
    /** The connected app the token was issued to. */
    public static final String CLIENT = "client_id";
    /** The connection (one "Allow") the token came from: removing the connection ends the token at once. */
    public static final String GRANT = "npdev_grant";

    private McpTokenClaims() {
    }
}
