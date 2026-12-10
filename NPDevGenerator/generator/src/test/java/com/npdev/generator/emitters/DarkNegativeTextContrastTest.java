package com.npdev.generator.emitters;

import com.fasterxml.jackson.databind.JsonNode;
import com.npdev.generator.templates.TemplateEngine;
import com.npdev.generator.themes.ThemeCatalog;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UI close-out 2026-12-09 (A11Y, item 2): at 390 px in dark mode the first Product row's Delete button (red text,
 * {@code button.row-action.danger}) measured 4.47:1 in a real browser (axe, WCAG AA wants 4.5:1) as soon as the row was
 * hovered (a tap leaves {@code :hover} on a phone): the row paints {@code --np-row-hover} on top of the surface and the
 * old dark {@code --np-negative} (#e06c6c) was not light enough for that tint. The token is now #ea7a7a.
 *
 * <p>The guard recomputes the WCAG ratio of the dark {@code --np-negative} against the lightest backgrounds a row can sit
 * on (surface, striped, hovered, striped and hovered, raised, raised and hovered) from the token values themselves, in
 * both dark blocks and in npdev-default.json, so lowering the token again - or raising the hover tint - fails here
 * before a browser sees it.</p>
 */
class DarkNegativeTextContrastTest {

    private static final double AA = 4.5;

    private static String tokens() {
        String shell = new TemplateEngine("npdev-templates/").raw("shell.css.mustache").replace("\r\n", "\n");
        return PeripheralPageAssetsEmitter.tokenBlock(shell);
    }

    private static String block(String css, String opener) {
        int at = css.indexOf(opener);
        assertTrue(at >= 0, "missing `" + opener + "`");
        int open = css.indexOf('{', at + opener.length() - 1);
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

    private static String declared(String body, String property) {
        Matcher m = Pattern.compile("(?m)^\\s*" + Pattern.quote(property) + ":\\s*([^;]+);").matcher(body);
        assertTrue(m.find(), "missing " + property);
        return m.group(1).trim();
    }

    /** {r, g, b, a} of "#rrggbb" or "rgba(r, g, b, a)". */
    private static double[] color(String css) {
        if (css.startsWith("#")) {
            return new double[] {Integer.parseInt(css.substring(1, 3), 16), Integer.parseInt(css.substring(3, 5), 16),
                    Integer.parseInt(css.substring(5, 7), 16), 1};
        }
        Matcher m = Pattern.compile("rgba\\(\\s*(\\d+),\\s*(\\d+),\\s*(\\d+),\\s*([0-9.]+)\\s*\\)").matcher(css);
        assertTrue(m.matches(), "unsupported colour " + css);
        return new double[] {Double.parseDouble(m.group(1)), Double.parseDouble(m.group(2)), Double.parseDouble(m.group(3)),
                Double.parseDouble(m.group(4))};
    }

    private static double[] over(double[] top, double[] base) {
        double a = top[3];
        return new double[] {top[0] * a + base[0] * (1 - a), top[1] * a + base[1] * (1 - a), top[2] * a + base[2] * (1 - a), 1};
    }

    private static double lin(double c) {
        c /= 255;
        return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    private static double lum(double[] c) {
        return 0.2126 * lin(c[0]) + 0.7152 * lin(c[1]) + 0.0722 * lin(c[2]);
    }

    private static double ratio(double[] a, double[] b) {
        double x = lum(a), y = lum(b);
        return (Math.max(x, y) + 0.05) / (Math.min(x, y) + 0.05);
    }

    private static void assertNegativeReadable(String dark, String where) {
        double[] negative = color(declared(dark, "--np-negative"));
        double[] surface = color(declared(dark, "--np-surface"));
        double[] raised = color(declared(dark, "--np-surface-raised"));
        double[] stripe = color(declared(dark, "--np-row-stripe"));
        double[] hover = color(declared(dark, "--np-row-hover"));
        double[] striped = over(stripe, surface);
        double[][] grounds = {surface, striped, over(hover, surface), over(hover, striped), raised, over(hover, raised)};
        String[] names = {"surface", "striped row", "hovered row", "striped + hovered row", "raised surface", "raised + hovered"};
        for (int i = 0; i < grounds.length; i++) {
            double r = ratio(negative, grounds[i]);
            assertTrue(r >= AA, where + ": dark --np-negative on the " + names[i] + " is " + String.format("%.2f", r)
                    + ":1, below the " + AA + ":1 a red action label needs");
        }
    }

    @Test
    @DisplayName("dark --np-negative keeps 4.5:1 on every row ground, in the attribute block and the prefers-color-scheme block")
    void darkNegativeIsReadableOnEveryRowGround() {
        String tokens = tokens();
        assertNegativeReadable(block(tokens, "\n:root[data-np-theme=\"dark\"] {"), "data-np-theme=dark");
        String media = block(tokens, "\n@media (prefers-color-scheme: dark) {");
        assertNegativeReadable(block(media, ":root:not([data-np-theme=\"light\"]) {"), "prefers-color-scheme: dark");
    }

    @Test
    @DisplayName("npdev-default.json's dark negative is the shell block's value, so the engine never lowers it again")
    void themeJsonMatchesTheShellToken() {
        JsonNode theme = ThemeCatalog.builtIns().get("npdev-default");
        assertNotNull(theme);
        String css = declared(block(tokens(), "\n:root[data-np-theme=\"dark\"] {"), "--np-negative");
        assertEquals(css, theme.path("darkColors").path("negative").asText(), "npdev-default.json darkColors.negative");
    }

    @Test
    @DisplayName("positive control: the old value #e06c6c really is below 4.5:1 on the hovered row (the measure is not vacuous)")
    void theOldValueFailsTheSameMeasure() {
        double[] surface = color("#1b1e24");
        double[] hovered = over(color("rgba(111, 168, 255, .09)"), surface);
        assertTrue(ratio(color("#e06c6c"), hovered) < AA, "the measure must catch the value that axe flagged at 4.47:1");
    }
}
