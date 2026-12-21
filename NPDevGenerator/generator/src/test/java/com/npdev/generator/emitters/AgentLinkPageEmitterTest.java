package com.npdev.generator.emitters;

import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.compiled.CompiledAgentAccess;
import com.npdev.dsl.v1.compiled.CompiledAgentAccessChannel;
import com.npdev.dsl.v1.compiled.CompiledAgentAccessChannels;
import com.npdev.dsl.v1.compiled.CompiledAgentAccessMcpOptions;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SURF-9: the agent-link page's "Connect to Claude" section. The connect steps and the Connected apps
 * list exist only when the MCP channel has OAuth on; with OAuth off the page shows the static-token
 * instructions instead, and with the MCP channel off neither appears.
 */
class AgentLinkPageEmitterTest {

    private static final String CONNECT_SECTION = "id=\"claudeConnectSection\"";
    private static final String APPS_SECTION = "id=\"connectedAppsSection\"";
    private static final String STATIC_SECTION = "id=\"claudeStaticSection\"";

    @Test
    void oauthOnEmitsConnectToClaudeAndConnectedApps(@TempDir Path tempDir) throws Exception {
        String html = emitPage(tempDir, mcpChannel(true, true));
        assertTrue(html.contains(CONNECT_SECTION), "OAuth on: the Connect to Claude section must render");
        assertTrue(html.contains(APPS_SECTION), "OAuth on: the Connected apps section must render");
        assertFalse(html.contains(STATIC_SECTION), "OAuth on: the static-token instructions must not render");
    }

    @Test
    void oauthOffEmitsStaticTokenInstructionsOnly(@TempDir Path tempDir) throws Exception {
        String html = emitPage(tempDir, mcpChannel(true, false));
        assertFalse(html.contains(CONNECT_SECTION), "OAuth off: the Connect to Claude section must not render");
        assertFalse(html.contains(APPS_SECTION), "OAuth off: the Connected apps section must not render");
        assertTrue(html.contains(STATIC_SECTION), "OAuth off: the static-token instructions must render");
    }

    @Test
    void mcpOffEmitsNeitherSection(@TempDir Path tempDir) throws Exception {
        String html = emitPage(tempDir, mcpChannel(false, false));
        assertFalse(html.contains(CONNECT_SECTION));
        assertFalse(html.contains(APPS_SECTION));
        assertFalse(html.contains(STATIC_SECTION));
    }

    private static CompiledAgentAccessChannel mcpChannel(boolean enabled, boolean oauth) {
        return new CompiledAgentAccessChannel(enabled, new CompiledAgentAccessMcpOptions(
                oauth, CompiledAgentAccessMcpOptions.DEFAULT_ACCESS_TOKEN_MINUTES,
                CompiledAgentAccessMcpOptions.DEFAULT_REFRESH_TOKEN_DAYS, List.of(), false));
    }

    private static String emitPage(Path tempDir, CompiledAgentAccessChannel mcp) throws Exception {
        CompiledAgentAccess agentAccess = new CompiledAgentAccess(null,
                new CompiledAgentAccessChannels(mcp, null, null), List.of());
        // Only the agentAccess block matters to this emitter; every other model part is empty.
        CompiledModel model = new CompiledModel("agent-link-demo", ModelAst.DEFAULT_DSL_VERSION, "1.0.0", Map.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), null, null,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                null, agentAccess);
        Path out = Files.createTempDirectory(tempDir, "agent-link-page-out-");
        new AgentLinkPageEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(model, true);
        return Files.readString(out.resolve(AgentLinkPageEmitter.RELATIVE_PATH));
    }
}
