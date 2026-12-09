package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.npdev.generator.templates.TemplateEngine;
import com.npdev.generator.themes.ThemeCatalog;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * C4 (UI review 2026-12-09), the default-theme refresh: a calmer radius scale derived from the ONE theme radius, two
 * elevation levels whose dark values are visible, table-head and page-header colours DERIVED from the active theme, and
 * the REG-380 fix (the dark token values live on {@code :root} only, never on {@code <body>}).
 *
 * <p>Template-source assertions, like {@link BusinessUiEmitterBadgeToneTest}: they fail the moment an edit drops a value
 * of the scale, declares the dark tokens on {@code body} again, or lets {@code npdev-default.json} drift from the shell
 * token block (which is what the page shows before any script runs). The rendered look is proved in a real browser.
 */
class DefaultThemeRefreshTest {

    private static final TemplateEngine TEMPLATES = new TemplateEngine("npdev-templates/");

    static final String ELEV_SM_LIGHT = "--np-elev-sm: 0 1px 2px rgba(16, 24, 40, .06), 0 2px 8px rgba(16, 24, 40, .06);";
    static final String ELEV_LG_LIGHT = "--np-elev-lg: 0 2px 6px rgba(16, 24, 40, .08), 0 16px 40px -8px rgba(16, 24, 40, .22);";
    static final String ELEV_SM_DARK = "--np-elev-sm: 0 1px 2px rgba(0, 0, 0, .40), 0 2px 8px rgba(0, 0, 0, .30), inset 0 1px 0 rgba(255, 255, 255, .04);";
    static final String ELEV_LG_DARK = "--np-elev-lg: 0 2px 6px rgba(0, 0, 0, .40), 0 16px 40px -8px rgba(0, 0, 0, .65), 0 0 0 1px rgba(255, 255, 255, .05);";

    private static String raw(String template) {
        return TEMPLATES.raw(template).replace("\r\n", "\n");
    }

    private static String stripComments(String css) {
        return css.replaceAll("(?s)/\\*.*?\\*/", "");
    }

    /** The body of the first block that opens with {@code opener} (up to its matching brace). */
    private static String block(String css, String opener) {
        int at = css.indexOf(opener);
        assertTrue(at >= 0, "missing `" + opener + "`");
        int open = css.indexOf('{', at);
        int depth = 0;
        for (int i = open; i < css.length(); i++) {
            char c = css.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return css.substring(open + 1, i);
            }
        }
        throw new AssertionError("unbalanced braces after `" + opener + "`");
    }

    /** The rule whose selector starts a line: {@code "\n" + selector + " {"}. */
    private static String rule(String css, String selector) {
        return block(css, "\n" + selector + " {\n");
    }

    private static String declared(String body, String property) {
        Matcher m = Pattern.compile("(?m)^\\s*" + Pattern.quote(property) + ":\\s*([^;]+);").matcher(body);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String tokenBlock() {
        return PeripheralPageAssetsEmitter.tokenBlock(raw("shell.css.mustache"));
    }

    @Test
    @DisplayName("token block: radius 8, -sm/-lg derived from it, two elevation levels, derived head/band colours (light)")
    void lightTokensHoldTheRefreshedScales() {
        String light = block(tokenBlock(), "\n:root {\n");
        assertEquals("8px", declared(light, "--np-radius"), "controls are 8px; the engine overrides it per theme");
        assertEquals("calc(var(--np-radius) * .5)", declared(light, "--np-radius-sm"), "-sm follows the theme radius");
        assertEquals("calc(var(--np-radius) * 1.25)", declared(light, "--np-radius-lg"), "-lg follows the theme radius");
        assertTrue(light.contains(ELEV_SM_LIGHT), "resting elevation (light)");
        assertTrue(light.contains(ELEV_LG_LIGHT), "floating elevation (light)");
        assertEquals("var(--np-shadow)", declared(light, "--np-elev-md"), "-md stays the chrome shadow the engine drives");
        assertEquals("color-mix(in srgb, var(--np-text) 6%, var(--np-surface))", declared(light, "--np-grid-head-bg"));
        assertEquals("color-mix(in srgb, var(--np-text) 80%, var(--np-surface))", declared(light, "--np-grid-head-text"));
        assertEquals("color-mix(in srgb, var(--np-accent) 6%, var(--np-surface))", declared(light, "--np-page-head-bg"));
    }

    @Test
    @DisplayName("token block: both dark blocks carry the dark elevation, declare nothing derived, and sit on :root only (REG-380)")
    void darkTokensAreOnRootOnlyInBothBlocks() {
        String tokens = tokenBlock();
        String darkAttribute = block(tokens, "\n:root[data-np-theme=\"dark\"] {\n");
        String darkMedia = block(block(tokens, "\n@media (prefers-color-scheme: dark) {\n"), ":root:not([data-np-theme=\"light\"]) {");
        for (String dark : new String[] {darkAttribute, darkMedia}) {
            assertTrue(dark.contains(ELEV_SM_DARK), "resting elevation (dark): a dark shadow must be visible");
            assertTrue(dark.contains(ELEV_LG_DARK), "floating elevation (dark): shadow plus a light edge ring");
            for (String derived : new String[] {"--np-grid-head-bg", "--np-grid-head-text", "--np-page-head-bg", "--np-radius"}) {
                assertTrue(declared(dark, derived) == null,
                        derived + " is declared once, in the light block: on :root the formula resolves against the dark values");
            }
        }
        // REG-380: a custom property declared on <body> beats the value the engine writes inline on <html>, so a built-in
        // theme's own dark set never reached the page content. The dark values apply on :root only.
        String css = stripComments(raw("shell.css.mustache"));
        assertFalse(css.contains("body[data-np-theme"), "no token block may be declared on body[data-np-theme=...] (REG-380)");
        assertFalse(css.contains("body[data-np-elevation"), "the elevation overrides are on :root too");
    }

    @Test
    @DisplayName("token block: flat and bevel themes lose the resting shadow, AFTER the dark blocks they would otherwise lose to")
    void flatAndBevelOverridesComeAfterTheDarkBlocks() {
        String tokens = tokenBlock();
        int media = tokens.indexOf("@media (prefers-color-scheme: dark)");
        int flat = tokens.indexOf(":root[data-np-elevation=\"flat\"],");
        assertTrue(media > 0 && flat > media, "same specificity as the dark blocks, so the override must come after them");
        String flatBevel = block(tokens, ":root[data-np-elevation=\"flat\"],\n:root[data-np-elevation=\"bevel\"] {");
        assertEquals("none", declared(flatBevel, "--np-elev-sm"));
        String flatOnly = block(tokens, "\n:root[data-np-elevation=\"flat\"] {");
        assertEquals("0 0 0 1px var(--np-border-strong)", declared(flatOnly, "--np-elev-lg"), "flat: a strong ring instead of a shadow");
    }

    @Test
    @DisplayName("npdev-default.json mirrors the shell token block (the CSS is what a page shows before any script runs)")
    void npdevDefaultJsonMirrorsTheShellTokenBlock() {
        JsonNode theme = ThemeCatalog.builtIns().get("npdev-default");
        assertNotNull(theme);
        String tokens = tokenBlock();
        String light = block(tokens, "\n:root {\n");
        String dark = block(tokens, "\n:root[data-np-theme=\"dark\"] {\n");

        Map<String, String> cssName = new LinkedHashMap<>();
        cssName.put("bg", "--np-bg");
        cssName.put("surface", "--np-surface");
        cssName.put("surfaceRaised", "--np-surface-raised");
        cssName.put("border", "--np-border");
        cssName.put("borderStrong", "--np-border-strong");
        cssName.put("text", "--np-text");
        cssName.put("textMuted", "--np-text-muted");
        cssName.put("accent", "--np-accent");
        cssName.put("onAccent", "--np-on-accent");
        cssName.put("positive", "--np-positive");
        cssName.put("negative", "--np-negative");
        cssName.put("warning", "--np-warning");
        cssName.forEach((key, property) -> {
            assertEquals(declared(light, property), theme.path("colors").path(key).asText(), "light " + key + " vs " + property);
            String darkValue = declared(dark, property);
            if (darkValue != null) {   // borderStrong has no dark override in the shell block (it inherits the light value)
                assertEquals(darkValue, theme.path("darkColors").path(key).asText(), "dark " + key + " vs " + property);
            }
        });
        assertEquals("var(--np-accent)", declared(light, "--np-info"), "the shell's info colour is the accent");
        assertEquals(theme.path("colors").path("accent").asText(), theme.path("colors").path("info").asText());
        assertEquals(theme.path("darkColors").path("accent").asText(), theme.path("darkColors").path("info").asText());

        String radius = declared(light, "--np-radius");
        assertEquals(radius, theme.path("shape").path("radius").asInt() + "px", "shape.radius is the shell's --np-radius");
        assertEquals("soft", theme.path("shape").path("elevation").asText());
        assertEquals(declared(light, "--np-font"), theme.path("typography").path("fontUi").asText(), "fontUi is the shell's --np-font");
    }

    @Test
    @DisplayName("business-ui-style: a concept panel is a card (theme-derived radius, resting elevation); dialogs and menus float")
    void conceptPanelIsACardAndDialogsFloat() {
        String css = raw("business-ui-style.mustache");
        String panel = rule(css, ".concept-panel");
        assertEquals("var(--np-radius-lg, 10px)", declared(panel, "border-radius"));
        assertEquals("var(--np-elev-sm)", declared(panel, "box-shadow"));
        assertFalse(panel.contains("border-radius: 8px"), "the literal 8px is gone");
        assertEquals("var(--np-radius-lg, 10px)", declared(rule(css, ".panel-card"), "border-radius"));

        String modal = rule(css, ".modal");
        assertEquals("var(--np-surface-raised, var(--np-surface))", declared(modal, "background"),
                "a dialog is a raised surface: in dark it must not be the colour of the panels behind it");
        assertEquals("var(--np-elev-lg, 0 24px 70px rgba(24, 32, 42, .25))", declared(modal, "box-shadow"));
        assertEquals("var(--np-surface-raised, var(--np-surface))", declared(rule(css, ".modal-header"), "background"),
                "the sticky header repaints the same raised surface as the dialog");
        assertEquals("var(--np-surface-raised, var(--np-surface))", declared(rule(css, ".modal .modal-actions"), "background"));
        assertEquals("var(--np-elev-lg)", declared(rule(css, ".toolbar-more-menu"), "box-shadow"));

        // the 390px row-as-card: same card language as the panel
        String phone = css.substring(css.indexOf("  .records tbody tr {\n    display: flex;"));
        String card = block(phone, "  .records tbody tr {\n");
        assertEquals("var(--np-radius-lg, 10px)", declared(card, "border-radius"));
        assertEquals("var(--np-elev-sm)", declared(card, "box-shadow"));
    }

    @Test
    @DisplayName("shell: right-rail gadgets are cards on the same two-level scale")
    void gadgetsUseTheRestingElevation() {
        String shell = raw("shell.css.mustache");
        String gadget = rule(shell, ".npdev-shell-gadget");
        assertTrue(gadget.contains("box-shadow: var(--np-elev-sm);"), gadget);
        assertTrue(gadget.contains("border-radius: var(--np-radius-lg);"), gadget);
    }

    private static String resource(String path) throws IOException {
        try (InputStream in = DefaultThemeRefreshTest.class.getClassLoader().getResourceAsStream("npdev-templates/" + path)) {
            assertNotNull(in, "missing template resource " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }

    @Test
    @DisplayName("C4 slice 3: no stray blue, the toggle's off state reaches 3:1, the experience cards follow the card scale")
    void leftoversFollowTheTokens() throws IOException {
        String css = raw("business-ui-style.mustache");
        assertFalse(css.contains("#2f6fed") || css.contains("rgba(47, 111, 237"), "the last extra blue is the accent token");
        assertFalse(css.contains("#c7ccd1"), "was 1.62:1 on the surface, under the 3:1 non-text floor (WCAG 1.4.11)");
        assertEquals("var(--np-border-strong, #7d8da1)", declared(rule(css, ".toggle-switch-input"), "background"));
        assertEquals("var(--np-border-strong, #7d8da1)", declared(rule(css, ".rating-star"), "color"));
        assertEquals("var(--np-accent, #0b5fff)", declared(rule(css, ".graph-node-header"), "background"));
        assertEquals("var(--np-text-xs, 11px)", declared(rule(css, ".column-filters-count"), "font-size"));

        String experience = resource("experience/style.css");
        for (String card : new String[] {".card", ".panel", ".widget"}) {
            Matcher m = Pattern.compile("(?m)^" + Pattern.quote(card) + " \\{[^}]*\\}").matcher(experience);
            assertTrue(m.find(), "missing the " + card + " rule");
            assertTrue(m.group().contains("border-radius: var(--np-radius-lg, 10px)") && m.group().contains("box-shadow: var(--np-elev-sm, none)"),
                    card + " is a card on the shell's scale: " + m.group());
        }
    }

    @Test
    @DisplayName("C4 slice 3: floating panels drawn by shell.js and the collab bell float on the -lg elevation and radius tokens")
    void floatingPanelsUseTheElevationTokens() throws IOException {
        // Every literal floating shadow is only the fallback of var(--np-elev-lg, ...): dark themes get the visible one.
        String shell = raw("shell.js.mustache");
        Matcher bare = Pattern.compile("box-shadow:\\s*0 12px 32px").matcher(shell);
        assertFalse(bare.find(), "a floating panel in shell.js still paints a bare light-only shadow");
        assertEquals(5, shell.split("box-shadow:var\\(--np-elev-lg,", -1).length - 1,
                "quick access, execution list, both mobile drawers and the recorder float on --np-elev-lg");
        assertFalse(shell.contains("border-radius:8px;box-shadow") || shell.contains("border-radius:10px;\" +"),
                "floating panel radii come from the radius scale");

        String collab = resource("static-assets/collab/collab.css");
        String bell = block(collab, ".npdev-shell-bell-panel {");
        assertTrue(bell.contains("box-shadow: var(--np-elev-lg, ") && bell.contains("border-radius: var(--np-radius-md, 8px)"), bell);
        assertTrue(block(collab, ".npdev-task {").contains("border-radius: var(--np-radius-md, 8px)"));
    }

    @Test
    @DisplayName("C4 slice 2: the page-header band is the panel's OWN header only, the title and table head have their type, numbers are tabular")
    void pageHeaderBandTypeAndTabularNumbers() throws IOException {
        String css = raw("business-ui-style.mustache");

        String band = rule(css, ".concept-panel > .panel-header");
        assertEquals("var(--np-page-head-bg, var(--np-surface))", declared(band, "background"), "the band is the tinted token, never a stripe");
        assertFalse(band.contains("border-left") || band.contains("box-shadow"), "no side stripe");
        // The base rule is SHARED with .filters and .pager: a background there would tint them too.
        String shared = block(css, "\n.panel-header,\n.filters,\n.pager {\n");
        assertFalse(shared.contains("background"), "the shared header/filters/pager rule stays untinted");
        assertTrue(declared(rule(css, ".panel-header"), "background") == null, ".panel-header itself keeps no background");

        String title = rule(css, ".panel-header h2");
        assertEquals("var(--np-text-xl, 20px)", declared(title, "font-size"));
        assertEquals("600", declared(title, "font-weight"));
        String head = rule(css, ".records th");
        assertEquals("var(--np-text-sm, 12.5px)", declared(head, "font-size"), "one step under the body text, not uppercase");
        assertFalse(head.contains("text-transform"), "long labels and table-layout: fixed: no uppercase table heads");

        String numbers = rule(css, ".records td,\n.records th,\n.pager,\n.details .detail-row > span,\ninput[type=\"number\"],\ntime,\n.enum-badge");
        assertEquals("tabular-nums", declared(numbers, "font-variant-numeric"));

        String shell = raw("shell.css.mustache");
        assertTrue(shell.contains(".npdev-shell-gadget-kpi, .npdev-shell-gadget-table, .npdev-shell-nav-badge, .npdev-shell-iconbtn-count { font-variant-numeric: tabular-nums; }"),
                "the rail's KPI/table and the top bar's counters line up by their digits");

        // axe color-contrast: the active link's label was the pure accent over an accent tint (4.19:1 default light, 4.29:1 warm)
        String active = rule(shell, ".npdev-shell-sidebar a.active");
        assertTrue(active.contains("; color: color-mix(in srgb, var(--np-accent) 80%, var(--np-text));"),
                "the label is pulled toward the body text: >= 5.1:1 on every built-in colour set (check-themes.py sweeps it): " + active);

        String page = resource("static-assets/pages/np-page.css");
        assertTrue(page.contains(".npp-table td { font-variant-numeric: tabular-nums; }"));
        assertTrue(page.contains("font-size: var(--np-text-xl); font-weight: 600; }"), ".npp-h1 is 600: 650 snaps unpredictably on static fonts");
        assertTrue(page.contains(".npp :focus-visible { outline: 2px solid var(--np-focus, var(--np-accent)); outline-offset: 2px; }"),
                "the peripheral pages use the shell's one focus mechanism");
    }
}
