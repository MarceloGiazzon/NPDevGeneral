package com.npdev.generator.emitters;

import com.npdev.dsl.v1.compiled.CompiledModel;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REG-349: the text catalogue the standalone sign-in pages (login, reset password, change password, security,
 * invite user, agent link) carry inline. These pages have no generated-ui-manifest, so each one hands
 * {@code NPDevI18n.use({{{i18nJson}}})} the same {@code strings} / {@code stringsByLocale} /
 * {@code defaultLanguage} triple the manifest holds. The visitor's language comes from
 * {@code localStorage npdev.ui.locale}, else the app's default language.
 */
final class PageI18n {

    private PageI18n() {
    }

    /** The JSON object for {@code NPDevI18n.use(...)}, safe to place inside a {@code <script>} element. */
    static String inlineJson(CompiledModel model) {
        // LinkedHashMap, never Map.of: Map.of iterates in a per-JVM random order and would break deterministic generation.
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("strings", UiStrings.appStrings(model));
        payload.put("stringsByLocale", UiStrings.byLocale(model));
        payload.put("defaultLanguage", UiStrings.appLanguage(model));
        // "</" inside a string must not be able to close the script element.
        return UiStrings.json(payload).replace("</", "<\\/");
    }

    /**
     * LOTE 3: the same triple limited to the ids under {@code prefixes} (a peripheral page carries only its own ids
     * plus {@code pages.chrome.*}, not the whole catalogue). Insertion order is kept, so the output is deterministic.
     */
    static String inlineJson(CompiledModel model, String... prefixes) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("strings", only(UiStrings.appStrings(model), prefixes));
        Map<String, Map<String, String>> byLocale = new LinkedHashMap<>();
        UiStrings.byLocale(model).forEach((language, texts) -> byLocale.put(language, only(texts, prefixes)));
        payload.put("stringsByLocale", byLocale);
        payload.put("defaultLanguage", UiStrings.appLanguage(model));
        return UiStrings.json(payload).replace("</", "<\\/");
    }

    private static Map<String, String> only(Map<String, String> texts, String... prefixes) {
        Map<String, String> kept = new LinkedHashMap<>();
        texts.forEach((id, text) -> {
            for (String prefix : prefixes) {
                if (id.startsWith(prefix)) {
                    kept.put(id, text);
                    return;
                }
            }
        });
        return kept;
    }
}
