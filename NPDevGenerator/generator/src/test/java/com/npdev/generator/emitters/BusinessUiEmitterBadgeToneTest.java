package com.npdev.generator.emitters;

import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UI review 2026-12-08, C2 and C3: a status badge takes its tone (positive / warning / negative / info / neutral) from the
 * enum option's {@code badgeHint} in BOTH generated layers -- the back office and the experience client -- with one colour
 * pair per tone built from the theme tokens, and the shell/back-office stylesheets share one fallback accent, one
 * {@code :focus-visible} outline and {@code 100dvh} for full-height layouts.
 *
 * <p>Template-source assertions, like {@link ResponsiveShellGridFormWorkbenchTest}: they fail the moment an edit drops
 * the tone mapping or reintroduces a hard-coded colour; the rendered contrast is proved by the browser routines (axe) and
 * by the contrast arithmetic recorded with the change.
 */
public class BusinessUiEmitterBadgeToneTest {

    private static final TemplateEngine TEMPLATES = new TemplateEngine("npdev-templates/");
    private static final Pattern TONES_LITERAL = Pattern.compile("const BADGE_TONES = (\\{[^}]*\\});");
    private static final List<String> TONES = List.of("positive", "warning", "negative", "info", "neutral");

    private static String resource(String path) throws IOException {
        try (InputStream in = BusinessUiEmitterBadgeToneTest.class.getClassLoader().getResourceAsStream("npdev-templates/" + path)) {
            assertTrue(in != null, "missing template resource " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }

    private static String render(String template) {
        return TEMPLATES.render(template, Map.of()).replace("\r\n", "\n");
    }

    private static String tonesLiteral(String source, String where) {
        Matcher m = TONES_LITERAL.matcher(source);
        assertTrue(m.find(), where + " must declare `const BADGE_TONES = {...};` on one line");
        return m.group(1);
    }

    @Test
    @DisplayName("business-ui-app: renderEnumBadge adds a tone class folded from the badge hint; an unknown hint is neutral")
    void backOfficeFoldsTheHintIntoAToneClass() {
        String app = render("business-ui-app.mustache");

        String literal = tonesLiteral(app, "business-ui-app.mustache");
        assertTrue(literal.contains("success: \"positive\"") && literal.contains("danger: \"negative\"")
                        && literal.contains("progress: \"info\"") && literal.contains("muted: \"neutral\"")
                        && literal.contains("warning: \"warning\""),
                "the hints the models use today (success, warning, danger, info, progress, muted) must each fold into a tone: " + literal);
        assertTrue(app.contains("hasOwnProperty.call(BADGE_TONES, key) ? BADGE_TONES[key] : \"neutral\""),
                "an unknown hint must read as neutral, and a hint like `constructor` must not hit the prototype");
        assertTrue(app.contains("span.classList.add(\"enum-badge\", \"enum-badge--\" + badgeTone(option.badgeHint), \"badge-\" + slugify(option.badgeHint))"),
                "renderEnumBadge must add the tone class and keep the legacy badge-<hint> class");
        assertTrue(app.contains("if (option.badgeHint) {"), "no hint -> no badge, as before");
    }

    @Test
    @DisplayName("business-ui-style: one theme-token colour pair per tone, no hard-coded badge colour")
    void backOfficeStylesheetHasOneColourPairPerTone() {
        String css = render("business-ui-style.mustache");

        for (String tone : TONES) {
            assertTrue(css.contains(".enum-badge--" + tone + ",") || css.contains(".enum-badge--" + tone + " {"),
                    "missing the .enum-badge--" + tone + " rule");
        }
        assertTrue(css.contains("--badge-tone: var(--np-positive, #1e7a34);"));
        assertTrue(css.contains("--badge-tone: var(--np-warning, #95620a);"));
        assertTrue(css.contains("--badge-tone: var(--np-negative, #b42323);"));
        assertTrue(css.contains("--badge-tone: var(--np-accent, #0b5fff);"));
        assertTrue(css.contains("--badge-tone: var(--np-text-muted, #5f6673);"));
        assertTrue(css.contains("background: color-mix(in srgb, var(--badge-tone) 14%, var(--np-surface, #ffffff));"),
                "the .npp-badge--* mould: the tone colour at 14% over the surface");
        assertTrue(css.contains("color: color-mix(in srgb, var(--badge-tone) 70%, var(--np-text, #1c2333));"),
                "the text is the tone pulled 30% toward the body text: >= 4.5:1 in light, dark and high contrast");
        // The admin panels and the bulk bar still use the legacy names directly: they share the pair.
        for (String legacy : List.of(".badge-success", ".badge-warning", ".badge-danger", ".badge-info", ".badge-progress", ".badge-neutral")) {
            assertTrue(css.contains(legacy + ",") || css.contains(legacy + " {"), "legacy " + legacy + " must keep a rule");
        }
        assertFalse(css.contains("#5b3aa0"), "the old hard-coded purple of .badge-progress is gone");

        int from = css.indexOf("C2 (UI review 2026-12-08)");
        int to = css.indexOf(".pack-detail-cell {");
        assertTrue(from > 0 && to > from, "the C2 badge section must be present");
        String section = css.substring(from, to)
                .replaceAll("var\\(--np-[a-z-]+, #[0-9a-fA-F]{3,8}\\)", "var()");
        assertFalse(Pattern.compile("#[0-9a-fA-F]{3,8}\\b").matcher(section.substring(section.indexOf("*/"))).find(),
                "badge rules must use theme tokens, not hex colours (fallbacks inside var() excepted): " + section);
    }

    @Test
    @DisplayName("experience client: core.js tones a badge from the enum hint, style.css has the same pair; both tables are identical")
    void experienceClientTonesItsBadges() throws IOException {
        String core = resource("experience/core.js");
        String style = resource("experience/style.css");
        String app = render("business-ui-app.mustache");

        assertTrue(core.contains("export function badgeTone(hint)"));
        assertTrue(core.contains("column.badges") && core.contains("kind: \"badge\", tone }"),
                "formatValue must carry the tone of a hinted badge");
        assertTrue(core.contains("\"badge badge--\" + f.tone"), "valueNode must put the tone class on the badge");
        assertTrue(core.contains("info.badges"), "normColumn must hand the manifest's badges to the column");
        for (String tone : TONES) {
            assertTrue(style.contains(".badge--" + tone), "experience/style.css misses .badge--" + tone);
        }
        assertTrue(style.contains("background: color-mix(in srgb, var(--badge-tone) 14%, var(--np-surface, #fff));"));
        assertTrue(style.contains("color: color-mix(in srgb, var(--badge-tone) 70%, var(--np-text, #1c2333));"));
        // One colour per tone, the same token and fallback as the back office. `contains(".badge--<tone>")` alone is met by the
        // grouped selector above, so a tone rule that lost or changed its own colour would read as a plain chip unseen.
        assertTrue(style.contains(".badge--positive { --badge-tone: var(--np-positive, #1e7a34); }"), "experience: the positive tone colour");
        assertTrue(style.contains(".badge--warning { --badge-tone: var(--np-warning, #95620a); }"), "experience: the warning tone colour");
        assertTrue(style.contains(".badge--negative { --badge-tone: var(--np-negative, #b42323); }"), "experience: the negative tone colour");
        assertTrue(style.contains(".badge--info { --badge-tone: var(--np-accent, #0b5fff); }"), "experience: the info tone colour");
        assertTrue(style.contains(".badge--neutral { --badge-tone: var(--np-text-muted, #5f6673); }"), "experience: the neutral tone colour");
        assertTrue(core.contains("return tone ? { text: enumText(value), kind: \"badge\", tone } : { text: enumText(value), kind: \"badge\" };"),
                "a hinted badge carries its tone; an option with no hint stays the plain chip (no tone)");

        assertEquals(tonesLiteral(app, "business-ui-app.mustache"), tonesLiteral(core, "experience/core.js"),
                "the two clients must fold badge hints into tones identically");
    }

    @Test
    @DisplayName("C3: one fallback blue, one :focus-visible outline on the token, 100dvh for full-height layouts")
    void shellAndBackOfficeShareOneAccentOneFocusRingAndDvh() throws IOException {
        String css = render("business-ui-style.mustache");
        String shell = render("shell.css.mustache");
        String views = resource("static-assets/business-ui/views/views.css");

        for (String sheet : List.of(css, views)) {
            assertFalse(sheet.contains("#1769aa"), "the back office has one fallback accent (#0b5fff, the shell default)");
            assertFalse(sheet.contains("outline: 2px solid var(--np-focus-ring"),
                    "--np-focus-ring is a box-shadow value: as an outline it is an invalid declaration");
        }
        assertFalse(css.contains("#3f6fd1"), "the escape-hatch link follows the accent token");
        assertTrue(shell.contains("body.npdev-shell-active *:focus-visible { outline: 2px solid var(--np-focus, var(--np-accent)); outline-offset: 2px; }"),
                "the shell's one focus-ring mechanism is an outline in the --np-focus colour");
        assertFalse(shell.contains("outline: none; box-shadow: var(--np-focus-ring); }"), "the box-shadow ring is gone");
        assertTrue(css.contains("height: 100vh;\n  height: 100dvh;"), "body keeps 100vh as the fallback and gains 100dvh");
        assertTrue(css.contains("body.frame-none .layout {\n  height: 100vh;\n  height: 100dvh;"));
        assertTrue(shell.contains("min-height: 100vh; min-height: 100dvh;"));
        // A font-size that equals a --np-text-* token follows the token.
        assertTrue(css.contains("font-size: var(--np-text-sm, 12.5px);"));
        assertTrue(shell.contains("font-size: var(--np-text-xs, 11px);"));

        for (String page : List.of("login-page.html.mustache", "change-password-page.html.mustache", "invite-user-page.html.mustache",
                "reset-password-page.html.mustache", "security-page.html.mustache", "agent-link-page.html.mustache")) {
            String source = resource(page);
            assertFalse(source.contains("#2563eb"), page + " must use the same fallback accent as the shell");
            // C5: the five sign-in/password/security pages hold no colour of their own any more -- the accent comes from
            // the shell token block that /np-page.css carries; a page with its own CSS (agent-link) keeps the fallback.
            assertTrue(source.contains("#0b5fff") || source.contains("href=\"/np-page.css\""),
                    page + " must carry the shell's fallback accent or take the accent token from /np-page.css");
        }
    }
}
