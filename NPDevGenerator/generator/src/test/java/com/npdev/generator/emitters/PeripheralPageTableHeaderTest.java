package com.npdev.generator.emitters;

import com.npdev.generator.templates.TemplateEngine;
import org.junit.jupiter.api.Test;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UI close-out 2026-12-09 (A11Y, item 2): the verification page at 1280 px showed its "Category" column header broken
 * mid-word ("CATEGOR / Y"). np-page.css gave every table cell {@code overflow-wrap: anywhere}, which also shrinks the
 * column's min-content width, so the auto table layout squeezed the header. A column header must keep its words whole
 * (cell text keeps {@code anywhere} for long ids and paths).
 *
 * <p>Same class, second guard: the status badge of the peripheral pages (a live verification run answers PASSED) coloured its
 * text with the bare tone on the tone's own 14% tint, which fell below 4.5:1 in several themes (3.9:1 in npdev-light). The
 * text is now the tone pulled 30% toward the body text, like the business UI's {@code .badge-*}.</p>
 */
class PeripheralPageTableHeaderTest {

    private static String css() {
        return new TemplateEngine("npdev-templates/").raw("static-assets/pages/np-page.css").replace("\r\n", "\n");
    }

    /** The declarations of the LAST rule whose selector list is exactly the given selector. */
    private static String lastRuleBody(String css, String selector) {
        Matcher m = Pattern.compile("(?m)^" + Pattern.quote(selector) + "\\s*\\{([^}]*)\\}").matcher(css);
        String body = null;
        while (m.find()) {
            body = m.group(1);
        }
        return body;
    }

    @Test
    void aColumnHeaderNeverBreaksMidWord() {
        String body = lastRuleBody(css(), ".npp-table th");
        assertTrue(body != null && body.replaceAll("\\s+", " ").contains("overflow-wrap: normal"),
                "np-page.css has a later `.npp-table th { overflow-wrap: normal }` rule that undoes `anywhere` for headers: " + body);
    }

    @Test
    void cellTextStillWrapsAnywhere() {
        assertTrue(css().replaceAll("\\s+", " ").contains(".npp-table th, .npp-table td {")
                        && css().replaceAll("\\s+", " ").contains("overflow-wrap: anywhere"),
                "long ids and paths in a cell still wrap anywhere instead of overflowing the page");
    }

    @Test
    void badgeTextIsTheToneMixedTowardsTheBodyText() {
        String css = css().replaceAll("\\s+", " ");
        Matcher m = Pattern.compile("\\.npp-badge--ok, \\.npp-badge--bad, \\.npp-badge--warn, \\.npp-badge--info \\{([^}]*)\\}").matcher(css);
        assertTrue(m.find(), "one shared rule paints the four badge tones");
        assertTrue(m.group(1).contains("color: color-mix(in srgb, var(--npp-tone) 70%, var(--np-text))"),
                "the text is the tone pulled toward --np-text: " + m.group(1));
        assertTrue(m.group(1).contains("background: color-mix(in srgb, var(--npp-tone) 14%, var(--np-surface))"), "the tint stays");
        assertTrue(css.contains(".npp-badge--ok { --npp-tone: var(--np-positive); }") && css.contains(".npp-badge--bad { --npp-tone: var(--np-negative); }")
                && css.contains(".npp-badge--warn { --npp-tone: var(--np-warning); }") && css.contains(".npp-badge--info { --npp-tone: var(--np-accent); }"),
                "each tone names its theme colour");
        assertFalse(Pattern.compile("\\.npp-badge--(ok|bad|warn|info) \\{[^}]*[^-]color: var\\(").matcher(css).find(),
                "no badge colours its text with the bare tone any more");
    }
}
