package com.npdev.kernel.ports;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LNCH-11: substitutes {@code ${varName}} placeholders in an email subject/body with values from
 * a flat vars map. Deliberately its own (tiny) implementation rather than reusing
 * {@code SeedDataService}'s {@code $varName} substitution -- that mechanism replaces a JSON node's
 * entire value when it equals a bare "$varName" token, which is a different shape of problem than
 * interpolating named placeholders inside a larger natural-language string.
 *
 * <p>{@link #renderHtml} is the variant for an HTML body: every substituted VALUE is HTML-escaped, so a
 * record value such as {@code <img src=x onerror=...>} arrives as text, never as markup. Markup belongs in
 * the template itself, which is never escaped.</p>
 */
public final class MailTemplateRenderer {
    private static final Pattern VAR = Pattern.compile("\\$\\{([a-zA-Z_][a-zA-Z0-9_.]*)\\}");

    private MailTemplateRenderer() {
    }

    /** Plain-text substitution (subject, text body): values are inserted as they are. */
    public static String render(String template, Map<String, Object> vars) {
        return substitute(template, vars, false);
    }

    /** HTML-body substitution: values are HTML-escaped; the template's own markup is kept. */
    public static String renderHtml(String template, Map<String, Object> vars) {
        return substitute(template, vars, true);
    }

    /** The HTML escape renderHtml applies to each value: {@code & < > " '}. */
    public static String escapeHtml(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    private static String substitute(String template, Map<String, Object> vars, boolean html) {
        if (template == null || template.isEmpty() || vars == null || vars.isEmpty()) {
            return template;
        }
        Matcher matcher = VAR.matcher(template);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            Object value = vars.get(matcher.group(1));
            String text = value == null ? "" : String.valueOf(value);
            matcher.appendReplacement(out, Matcher.quoteReplacement(html ? escapeHtml(text) : text));
        }
        matcher.appendTail(out);
        return out.toString();
    }
}
