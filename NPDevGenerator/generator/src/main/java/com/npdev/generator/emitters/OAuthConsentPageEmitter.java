package com.npdev.generator.emitters;

import com.npdev.dsl.v1.compiled.CompiledAgentAccessChannel;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.templates.TemplateEngine;

import java.util.Map;

/**
 * SURF-8: emits {@code static/oauth-consent.html} -- the screen {@code GET /oauth/authorize} sends the browser
 * to so a signed-in user can allow or deny a connector (Claude) acting as them. Only emitted when the MCP
 * channel is enabled WITH {@code oauth.enabled} and the app is in jwt mode: the page signs the user in through
 * the app's own login screen ({@code auth.loginPath}, {@code next=} brings the browser back with the consent
 * id) and calls {@code /api/oauth/consent/*} with the user's own token and the CSRF header, like every
 * first-party page. {@code AgentAccessChannelCheck} refuses to generate an app that enables OAuth without
 * jwt mode and the identity pack, so this page is never emitted for an app that could not sign anyone in.
 *
 * <p>Fixed content apart from the app name and the page's own i18n ids ({@code pages.oauthConsent.*} plus
 * {@code pages.chrome.*}), so deterministic generation is unaffected.
 */
public final class OAuthConsentPageEmitter extends AbstractEmitter {

    public static final String RELATIVE_PATH = "src/main/resources/static/oauth-consent.html";
    /** What the shell and the login-page emitter use when the model does not choose a login path. */
    static final String DEFAULT_LOGIN_PATH = "/login.html";

    public OAuthConsentPageEmitter(TemplateEngine templates, GeneratedSourceWriter writer) {
        super(templates, writer);
    }

    /**
     * @param loginPath {@code auth.loginPath} as resolved for the app; blank means the platform's own
     *                  {@code /login.html}
     */
    public void emit(CompiledModel model, boolean jwtMode, String loginPath) {
        if (!jwtMode || model == null || !oauthEnabled(model)) {
            return;
        }
        String appName = model.getNamespace() == null || model.getNamespace().isBlank()
                ? "NPDev Generated App" : model.getNamespace().trim();
        String login = loginPath == null || loginPath.isBlank() ? DEFAULT_LOGIN_PATH : loginPath.trim();
        writer.writeRelative(RELATIVE_PATH, templates.render("oauth-consent-page.html.mustache", Map.of(
                "appName", appName,
                "loginPath", login,
                "i18nJson", PageI18n.inlineJson(model, "pages.oauthConsent.", "pages.chrome."))));
    }

    /** {@code agentAccess.channels.mcp.enabled && agentAccess.channels.mcp.oauth.enabled}. */
    static boolean oauthEnabled(CompiledModel model) {
        if (model.getAgentAccess() == null || model.getAgentAccess().getChannels() == null) {
            return false;
        }
        CompiledAgentAccessChannel mcp = model.getAgentAccess().getChannels().getMcp();
        return mcp != null && mcp.isEnabled() && mcp.getMcpOptions().isOauthEnabled();
    }
}
