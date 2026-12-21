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
 * SURF-8: the consent screen ({@code /oauth-consent.html}) exists only for an app whose MCP channel has OAuth on
 * AND runs in jwt mode; every other combination emits nothing, so an app without OAuth carries no dead page.
 */
class OAuthConsentPageEmitterTest {

    @Test
    void mcpWithOauthInJwtModeEmitsTheConsentPage(@TempDir Path tempDir) throws Exception {
        String html = emit(tempDir, model(mcp(true, true)), true, "/login.html");
        assertTrue(html != null, "mcp + oauth + jwt must emit the page");
        assertTrue(html.contains("data-login-path=\"/login.html\""), "the page reads the login path from its body");
        assertTrue(html.contains("data-app-name=\"consent-demo\""), "the page shows the app name");
        assertTrue(html.contains("pages.oauthConsent.allow"), "the page's own i18n ids are carried inline");
        assertTrue(html.contains("/api/oauth/consent/"), "the page talks to the consent API");
    }

    @Test
    void theInlineCatalogueCarriesBothLanguagesOfTheConsentIds(@TempDir Path tempDir) throws Exception {
        String html = emit(tempDir, model(mcp(true, true)), true, "/login.html");
        assertTrue(html.contains("\"stringsByLocale\""), "the per-language catalogue is inline");
        assertTrue(html.contains("Allow {client} to use {appName} as you?"), "English heading text");
        assertTrue(html.contains("Permitir que {client} use {appName} em seu nome?"), "Portuguese heading text");
        assertTrue(html.contains("Só permita se foi você quem iniciou a conexão neste computador."),
                "Portuguese text keeps its accents");
    }

    @Test
    void aCustomLoginPathIsUsedAndABlankOneFallsBackToTheDefault(@TempDir Path tempDir) throws Exception {
        String custom = emit(tempDir, model(mcp(true, true)), true, "/sign-in.html");
        assertTrue(custom.contains("data-login-path=\"/sign-in.html\""));
        String blank = emit(tempDir, model(mcp(true, true)), true, "  ");
        assertTrue(blank.contains("data-login-path=\"/login.html\""));
        String none = emit(tempDir, model(mcp(true, true)), true, null);
        assertTrue(none.contains("data-login-path=\"/login.html\""));
    }

    @Test
    void oauthOffEmitsNothing(@TempDir Path tempDir) throws Exception {
        assertFalse(emitted(tempDir, model(mcp(true, false)), true));
    }

    @Test
    void mcpOffEmitsNothingEvenWithTheOauthFlagSet(@TempDir Path tempDir) throws Exception {
        assertFalse(emitted(tempDir, model(mcp(false, true)), true));
    }

    @Test
    void anAppNotInJwtModeEmitsNothing(@TempDir Path tempDir) throws Exception {
        assertFalse(emitted(tempDir, model(mcp(true, true)), false));
    }

    @Test
    void aModelWithoutAgentAccessEmitsNothing(@TempDir Path tempDir) throws Exception {
        assertFalse(emitted(tempDir, modelWith(null), true));
        assertFalse(emitted(tempDir, null, true));
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private static CompiledAgentAccessChannel mcp(boolean enabled, boolean oauth) {
        return new CompiledAgentAccessChannel(enabled, new CompiledAgentAccessMcpOptions(
                oauth, CompiledAgentAccessMcpOptions.DEFAULT_ACCESS_TOKEN_MINUTES,
                CompiledAgentAccessMcpOptions.DEFAULT_REFRESH_TOKEN_DAYS, List.of(), false));
    }

    private static CompiledModel model(CompiledAgentAccessChannel mcp) {
        return modelWith(new CompiledAgentAccess(null, new CompiledAgentAccessChannels(mcp, null, null), List.of()));
    }

    private static CompiledModel modelWith(CompiledAgentAccess agentAccess) {
        // Only the agentAccess block matters to this emitter; every other model part is empty.
        return new CompiledModel("consent-demo", ModelAst.DEFAULT_DSL_VERSION, "1.0.0", Map.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), null, null,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                null, agentAccess);
    }

    private static boolean emitted(Path tempDir, CompiledModel model, boolean jwtMode) throws Exception {
        return emit(tempDir, model, jwtMode, "/login.html") != null;
    }

    /** The emitted page, or null when the emitter wrote nothing. */
    private static String emit(Path tempDir, CompiledModel model, boolean jwtMode, String loginPath) throws Exception {
        Path out = Files.createTempDirectory(tempDir, "oauth-consent-out-");
        new OAuthConsentPageEmitter(new TemplateEngine("npdev-templates/"),
                new GeneratedSourceWriter(out, new RegenerationPolicy())).emit(model, jwtMode, loginPath);
        Path page = out.resolve(OAuthConsentPageEmitter.RELATIVE_PATH);
        return Files.exists(page) ? Files.readString(page) : null;
    }
}
