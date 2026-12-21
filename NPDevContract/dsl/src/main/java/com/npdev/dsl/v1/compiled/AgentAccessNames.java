package com.npdev.dsl.v1.compiled;

import java.util.Locale;

/**
 * SURF-3: the one place that turns an {@code agentAccess} exposure into the name an agent sees. The validator
 * (to refuse two dashboards that collapse to the same tool name) and the runtime (to offer and route the tool) both
 * call {@link #dashboardToolName(String)}, so the two can never disagree.
 */
public final class AgentAccessNames {
    /** Prefix of every dashboard tool: {@code get_dashboard_<snake_cased screen name>}. */
    public static final String DASHBOARD_TOOL_PREFIX = "get_dashboard_";

    private AgentAccessNames() {
    }

    /**
     * The tool name for the {@code screens[]} dashboard {@code screenName}: lower-cased, each run of characters
     * outside {@code [a-z0-9]} becomes one {@code _}, leading and trailing {@code _} trimmed, prefixed with
     * {@code get_dashboard_}. Example: {@code "ops-dashboard"} becomes {@code "get_dashboard_ops_dashboard"}.
     */
    public static String dashboardToolName(String screenName) {
        String lower = screenName == null ? "" : screenName.toLowerCase(Locale.ROOT);
        StringBuilder snake = new StringBuilder(lower.length());
        boolean pendingSeparator = false;
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            boolean keep = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
            if (keep) {
                if (pendingSeparator && snake.length() > 0) {
                    snake.append('_');
                }
                pendingSeparator = false;
                snake.append(c);
            } else {
                pendingSeparator = true;
            }
        }
        return DASHBOARD_TOOL_PREFIX + snake;
    }
}
