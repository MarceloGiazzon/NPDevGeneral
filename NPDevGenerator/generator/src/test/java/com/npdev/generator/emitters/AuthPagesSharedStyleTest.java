package com.npdev.generator.emitters;

import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.strategy.RegenerationPolicy;
import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * C5 (beta 2026-12-08, UI review V1 / A11-1): the five authentication pages -- sign in, reset password, invite user,
 * change password, security -- take their look from the shared page stylesheet {@code /np-page.css} (its {@code .npa}
 * block) instead of carrying their own colours. So they follow the app theme, {@code /theme.css}, the visitor's Display
 * choice and, with Appearance "Auto", the operating system's dark mode; their links are themable; and the ids the browser
 * routines drive are untouched.
 */
class AuthPagesSharedStyleTest {

    private static final String STATIC = "src/main/resources/static/";
    private static final List<String> PAGES = List.of(
            "login.html", "reset-password.html", "invite-user.html", "change-password.html", "security.html");
    private static final Pattern STYLE = Pattern.compile("<style>(.*?)</style>", Pattern.DOTALL);
    private static final Pattern HEX_COLOUR = Pattern.compile("#[0-9a-fA-F]{3,8}\\b");

    private static Path out() throws Exception {
        Path out = Files.createTempDirectory("npdev-auth-style-out-");
        TemplateEngine engine = new TemplateEngine("npdev-templates/");
        GeneratedSourceWriter writer = new GeneratedSourceWriter(out, new RegenerationPolicy());
        new LoginPageEmitter(engine, writer).emit("Style Demo", true);
        new ResetPasswordPageEmitter(engine, writer).emit("Style Demo", true);
        new InviteUserPageEmitter(engine, writer).emit("Style Demo", true);
        new ChangePasswordPageEmitter(engine, writer).emit("Style Demo", true);
        new SecurityPageEmitter(engine, writer).emit("Style Demo", true);
        return out;
    }

    private static String inlineStyle(String html) {
        Matcher m = STYLE.matcher(html);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            sb.append(m.group(1));
        }
        return sb.toString();
    }

    @Test
    void everyAuthPageLinksTheSharedStylesheetAndCarriesNoColourOfItsOwn() throws Exception {
        Path out = out();
        for (String page : PAGES) {
            String html = Files.readString(out.resolve(STATIC + page));
            assertTrue(html.contains("<link rel=\"stylesheet\" href=\"/np-page.css\">"), page + " links /np-page.css");
            assertTrue(html.indexOf("/np-page.css") < html.indexOf("/theme.css"),
                    page + ": the app's /theme.css is read after the shared tokens, so it can override them");
            assertTrue(html.contains("<body class=\"npa\" data-app-name="), page + " takes the shared auth body class");
            String style = inlineStyle(html);
            assertFalse(HEX_COLOUR.matcher(style).find(), page + ": no hard-coded colour in the page's own CSS");
            assertFalse(style.contains("rgba(") || style.contains("rgb("), page + ": no rgb()/rgba() colour either");
            assertFalse(style.contains("system-ui"), page + ": the font is the --np-font token");
            assertFalse(style.contains("html[data-np-theme-name]"),
                    page + ": no per-page copy of the theme overrides, the tokens already carry them");
            assertFalse(style.contains("--bg:") || style.contains("--accent:") || style.contains("--line:"),
                    page + ": no page-local colour aliases of the --np-* tokens");
            assertFalse(html.contains("#2563eb"), page + ": the retired third blue is gone");
        }
    }

    @Test
    void theSharedBlockFollowsTheOperatingSystemInDarkModeWhenAppearanceIsAuto() throws Exception {
        String css = PeripheralPageAssetsEmitter.pageCss(new TemplateEngine("npdev-templates/"));
        // Auto == no data-np-theme attribute (npdev-display.js removes it): the media query must then flip the tokens.
        assertTrue(Pattern.compile("@media \\(prefers-color-scheme: dark\\)\\s*\\{\\s*:root:not\\(\\[data-np-theme=\"light\"\\]\\)\\s*\\{")
                        .matcher(css).find(),
                "an OS in dark mode flips the --np-* tokens unless the visitor chose Light");
        // np-page.css also carries a bare `color-scheme: dark` rule under the same query, which meets the check above on its
        // own: the block under the query must be the one that holds the dark palette (the first token is --np-bg).
        assertTrue(Pattern.compile("@media \\(prefers-color-scheme: dark\\)\\s*\\{\\s*:root:not\\(\\[data-np-theme=\"light\"\\]\\)\\s*\\{\\s*--np-bg:")
                        .matcher(css).find(),
                "with Appearance Auto an OS in dark mode must flip the --np-* palette itself, not only color-scheme");
        assertTrue(css.contains(":root[data-np-theme=\"dark\"]"), "an explicit Dark choice flips them too");
        int block = css.indexOf(".npa, .npa * {");
        assertTrue(block > css.indexOf("np-tokens:end"), "the auth block sits after the token block it reads");
        String auth = css.substring(block);
        assertTrue(auth.contains("background: var(--np-bg); color: var(--np-text); font-family: var(--np-font);"),
                "the page body is drawn with the tokens");
        assertTrue(auth.contains(".npa a { color: var(--np-accent); }"), "links follow the accent token, not the browser blue");
        assertTrue(auth.contains(".npa :focus-visible { outline: 2px solid var(--np-focus, var(--np-accent)); outline-offset: 2px; }"),
                "the shell's one focus mechanism");
        assertFalse(HEX_COLOUR.matcher(auth).find(), "the auth block holds no colour of its own, only var(--np-*)");
        assertFalse(auth.contains("rgba(") || auth.contains("rgb("), "nor an rgb()/rgba() colour");
        assertTrue(auth.contains(".npa .hidden { display: none; }"), "the .hidden toggle the pages' scripts use is kept");
        // The pure --np-negative text on its own 12% tint measured 4.45:1 in dark (axe color-contrast serious, 2026-12-09):
        // the banner text is pulled 30% toward --np-text, the recipe of the status badges (C2).
        assertTrue(auth.contains(".npa .banner.error { background: color-mix(in srgb, var(--np-negative) 12%, var(--np-surface)); "
                        + "color: color-mix(in srgb, var(--np-negative) 70%, var(--np-text)); }"),
                "the error banner text reaches 4.5:1 in dark");
        assertTrue(auth.contains("color: color-mix(in srgb, var(--np-positive) 70%, var(--np-text)); }"), "and so does the ok banner");
    }

    @Test
    void theIdsAndClassesTheBrowserRoutinesDriveAreUnchanged() throws Exception {
        Path out = out();
        Map<String, List<String>> expected = Map.of(
                "login.html", List.of("id=\"signinForm\"", "id=\"tabSignin\"", "id=\"tabSignup\"", "id=\"signupForm\" class=\"hidden\"",
                        "id=\"signupEmail\"", "id=\"signupName\"", "id=\"signupSent\"", "id=\"errorBanner\"", "id=\"username\"",
                        "id=\"password\"", "id=\"mfaForm\"", "id=\"oauthButtons\"", "class=\"primary\" type=\"submit\"",
                        "input.id + \"Toggle\""),
                "reset-password.html", List.of("id=\"requestForm\"", "id=\"requestBtn\"", "id=\"requestSent\"", "id=\"confirmForm\"",
                        "id=\"confirmBtn\"", "id=\"newPassword\"", "id=\"confirmPassword\"", "id=\"codeLabel\"", "id=\"okBanner\"",
                        "id=\"errorBanner\"", "id=\"username\""),
                "invite-user.html", List.of("id=\"inviteForm\"", "id=\"inviteBtn\"", "id=\"resendBtn\"", "id=\"copyBtn\"",
                        "class=\"linkrow\"", "row.className = \"role\""),
                "change-password.html", List.of("id=\"changeForm\"", "id=\"submitBtn\""),
                "security.html", List.of("id=\"turnOnBtn\"", "id=\"startForm\"", "id=\"confirmForm\"", "id=\"savedBox\"",
                        "id=\"turnOffBtn\"", "id=\"revokeOthersBtn\"", "button.className = \"danger\""));
        for (Map.Entry<String, List<String>> page : expected.entrySet()) {
            String html = Files.readString(out.resolve(STATIC + page.getKey()));
            for (String needle : page.getValue()) {
                assertTrue(html.contains(needle), page.getKey() + " still has " + needle);
            }
        }
        assertEquals(5, expected.size());
    }

    @Test
    void theProviderIconsFollowTheTextColourSoTheyShowInDarkMode() throws Exception {
        String html = Files.readString(out().resolve(STATIC + "login.html"));
        assertFalse(html.contains("#181717"), "the GitHub mark is not painted near-black on a dark card");
        assertTrue(html.contains("github: '<svg viewBox=\"0 0 24 24\" aria-hidden=\"true\"><path fill=\"currentColor\""),
                "the GitHub mark takes the button's colour");
    }
}
