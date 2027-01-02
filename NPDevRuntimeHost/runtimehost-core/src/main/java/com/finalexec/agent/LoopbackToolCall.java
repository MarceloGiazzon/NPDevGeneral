package com.finalexec.agent;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * How the app recognises its own tool execution. The MCP endpoint runs a tool by calling this app's REST API over
 * loopback with the caller's token, and an AI assistant's token is otherwise accepted on the MCP endpoint only.
 * The secret is made at start-up, lives in this process's memory and goes nowhere but to this same process.
 */
public final class LoopbackToolCall {

    public static final String HEADER = "X-NPDev-Tool-Call";

    private static final String SECRET = newSecret();

    private LoopbackToolCall() {
    }

    /** The value {@link AgentApiExecutor} sends with an MCP tool call. */
    static String secret() {
        return SECRET;
    }

    /**
     * @param presented     the {@link #HEADER} value of the request, may be null
     * @param remoteAddress the socket peer as the container writes it
     * @return whether this request is this process calling itself to run a tool
     */
    public static boolean proves(String presented, String remoteAddress) {
        if (presented == null || remoteAddress == null || remoteAddress.isBlank()
                || !MessageDigest.isEqual(SECRET.getBytes(StandardCharsets.US_ASCII),
                        presented.getBytes(StandardCharsets.US_ASCII))) {
            return false;
        }
        try {
            return InetAddress.getByName(remoteAddress).isLoopbackAddress();
        } catch (UnknownHostException unreadable) {
            return false;
        }
    }

    private static String newSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
