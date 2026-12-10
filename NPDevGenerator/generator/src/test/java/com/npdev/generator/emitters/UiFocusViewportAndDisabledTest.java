package com.npdev.generator.emitters;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * C3 and A11-3 (UI review 2026-12-08), the rest after C4: every page draws keyboard focus with the ONE outline ring in the
 * --np-focus colour (never the --np-focus-ring box-shadow, which a forced-colours mode or a clipped parent hides), every
 * full-height layout pairs 100vh with 100dvh (a phone's moving address bar otherwise hides the bottom), and a disabled
 * button is drawn with tokens, legible in light and dark, instead of fading the whole button.
 */
class UiFocusViewportAndDisabledTest {

    private static final List<String> PAGES = List.of(
            "business-ui-style.mustache", "shell.css.mustache", "shell.js.mustache", "npdev-ui-style.mustache",
            "widget-catalog.mustache", "agent-link-page.html.mustache", "experience/style.css",
            "static-assets/pages/np-page.css", "static-assets/display/npdev-display.js");

    private static String template(String path) throws IOException {
        try (InputStream in = UiFocusViewportAndDisabledTest.class.getResourceAsStream("/npdev-templates/" + path)) {
            assertTrue(in != null, path + " is on the classpath");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }

    private static int count(String text, String needle) {
        return text.split(java.util.regex.Pattern.quote(needle), -1).length - 1;
    }

    @Test
    void everyFullHeightLayoutPairs100vhWith100dvh() throws Exception {
        for (String page : PAGES) {
            String text = template(page);
            assertEquals(count(text, "100vh"), count(text, "100dvh"),
                    page + ": each 100vh is followed by its 100dvh twin (the vh line stays as the fallback for an old engine)");
        }
    }

    @Test
    void focusIsTheOneOutlineRingOnEveryPage() throws Exception {
        String catalogue = template("widget-catalog.mustache");
        assertFalse(catalogue.contains("box-shadow: var(--np-focus-ring)"), "the widget catalogue's toggle no longer rings by box-shadow");
        assertTrue(catalogue.contains(".toggle-switch input:focus-visible + .toggle-slider { outline: 2px solid var(--np-focus, var(--np-accent)); outline-offset: 2px; }"),
                "the toggle's visible slider carries the shell's outline ring for its hidden checkbox");
        String console = template("npdev-ui-style.mustache");
        assertTrue(console.contains(":focus-visible {\n  outline: 2px solid var(--np-focus, var(--np-accent));\n  outline-offset: 2px;\n}"),
                "the operator console draws the same ring instead of the browser default");
    }

    @Test
    void aDisabledButtonIsDrawnWithTokensNotFaded() throws Exception {
        String css = template("business-ui-style.mustache");
        int at = css.indexOf("button:disabled,\nbutton:disabled:hover,\nbutton.primary:disabled,");
        assertTrue(at > 0, "one rule covers the plain, primary and danger buttons, hover included");
        String rule = css.substring(at, css.indexOf("}", at));
        assertTrue(rule.contains("opacity: 1;"), "no fading: .55 opacity left the primary button's text unreadable in dark");
        assertTrue(rule.contains("color: var(--np-text-muted"), "muted text from the theme");
        assertTrue(rule.contains("background: color-mix(in srgb, var(--np-text, #18202a) 4%, var(--np-surface, #ffffff));"),
                "a sunken surface from the tokens, so dark mode follows");
        assertTrue(rule.contains("border-style: dashed;"), "a second, non-colour cue that the button is off");
        assertFalse(css.contains("button:disabled {\n  cursor: not-allowed;\n  opacity: .55;\n}"), "the faded rule is gone");
    }
}
