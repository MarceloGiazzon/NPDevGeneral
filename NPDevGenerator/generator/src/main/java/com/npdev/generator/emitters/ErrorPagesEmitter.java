package com.npdev.generator.emitters;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.generator.output.GeneratedSourceWriter;
import com.npdev.generator.templates.TemplateEngine;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Beta 2026-12-08: emits the browser error pages {@code static/error/404.html}, {@code 4xx.html} and
 * {@code 5xx.html}. Spring Boot's {@code DefaultErrorViewResolver} serves {@code static/error/<status>.html}, then
 * {@code static/error/<series>xx.html}, for a failing HTML request before it falls back to the "Whitelabel Error
 * Page" -- so adding the files is the whole wiring; API clients (which ask for JSON) still get the JSON error body.
 *
 * <p>The pages are model-free apart from the app name and are unconditional, like {@link InfoPageEmitter}: any app can
 * answer a mistyped URL, with or without the business UI. They are self-contained (no shell.css / npdev-i18n.js, which
 * only the business UI emits) and carry their texts, English and Portuguese, as the {@code pages.error.*} catalogue
 * ids.
 */
public final class ErrorPagesEmitter extends AbstractEmitter {

    /** The catalogue ids the template draws; the page picks its language itself (see static-assets/error/error-page.html). */
    static final String ID_PREFIX = "pages.error.";

    private static final String SOURCE_ASSET = "static-assets/error/error-page.html";
    private static final String TARGET_DIR = "src/main/resources/static/error/";

    public ErrorPagesEmitter(TemplateEngine templates, GeneratedSourceWriter writer) {
        super(templates, writer);
    }

    public void emit(CompiledModel model) {
        String namespace = model == null ? null : model.getNamespace();
        String appName = namespace == null || namespace.isBlank() ? "NPDev Generated App" : namespace.trim();
        // "</" inside a string must not be able to close the script element.
        String textsJson = UiStrings.json(errorTexts()).replace("</", "<\\/");
        // The language a visitor with no stored choice sees: the app's own default, as on every other generated page
        // (a JSON string, so it can only ever be one of the shipped language tags).
        String defaultLanguageJson = UiStrings.json(UiStrings.appLanguage(model));
        writePage("404.html", "notFound", appName, textsJson, defaultLanguageJson);
        writePage("4xx.html", "client", appName, textsJson, defaultLanguageJson);
        writePage("5xx.html", "server", appName, textsJson, defaultLanguageJson);
    }

    /** {@code language -> id -> text} for every shipped language, limited to this page's own ids. */
    private static Map<String, Map<String, String>> errorTexts() {
        // LinkedHashMap, never Map.of: Map.of iterates in a per-JVM random order and would break deterministic generation.
        Map<String, Map<String, String>> byLanguage = new LinkedHashMap<>();
        for (String language : UiStrings.locales()) {
            Map<String, String> texts = new LinkedHashMap<>();
            UiStrings.catalogue(language).forEach((id, text) -> {
                if (id.startsWith(ID_PREFIX)) {
                    texts.put(id, text);
                }
            });
            byLanguage.put(language, texts);
        }
        return byLanguage;
    }

    /**
     * The page is a plain (non-Mustache) asset so check-ui-i18n.py scans its markup like every other page; the three
     * placeholders (variant, app name, texts table) and the default-language slot are swapped here.
     */
    private void writePage(String fileName, String variant, String appName, String textsJson, String defaultLanguageJson) {
        String page = templates.raw(SOURCE_ASSET)
                .replace("@variant@", variant)
                .replace("@appName@", escapeHtml(appName))
                .replace("/*@error-texts*/{}/*@end*/", textsJson)
                .replace("/*@error-default*/\"en\"/*@end*/", defaultLanguageJson);
        writer.writeRelative(TARGET_DIR + fileName, page);
    }

    private static String escapeHtml(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
