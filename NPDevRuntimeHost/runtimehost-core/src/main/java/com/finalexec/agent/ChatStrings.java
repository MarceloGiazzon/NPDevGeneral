package com.finalexec.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;

import java.io.IOException;
import java.io.InputStream;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The chat engine's text in the app's language (REG-349: English and Portuguese). Ids live in the {@code chat}
 * fragment of the platform catalogue ({@code npdev-i18n/chat.<lang>.json}, carried by the generator jar, the same
 * way {@link McpUiResources} reads {@code mcpapps}); every call also passes its English text, so a missing catalogue
 * degrades to English, never to an id. A model's own {@code backOffice.strings} override wins.
 */
final class ChatStrings {

    static final String CATALOGUE_PATH = "npdev-i18n/chat."; // + "en.json" / "pt.json"

    /** Where catalogues are read from; a test points it at the repository's own files. */
    static volatile Function<String, InputStream> source =
            path -> ChatStrings.class.getClassLoader().getResourceAsStream(path);

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z0-9_]+)\\}");

    private final String language;
    private final Map<String, String> texts;
    private final ZoneId zone;

    private ChatStrings(String language, Map<String, String> texts, ZoneId zone) {
        this.language = language;
        this.texts = texts;
        this.zone = zone;
    }

    static ChatStrings english() {
        return new ChatStrings("en", Map.of(), ZoneOffset.UTC);
    }

    /** {@code agentAccess.assistant.language} wins, else the app's {@code backOffice.locale}, else English. */
    static ChatStrings forModel(CompiledModel model) {
        if (model == null) {
            return english();
        }
        var access = model.getAgentAccess();
        String declared = access != null && access.getAssistant() != null ? access.getAssistant().getLanguage() : null;
        if (declared == null || declared.isBlank()) {
            declared = model.getSettings() == null ? null : model.getSettings().getLocale();
        }
        String language = declared != null && declared.trim().toLowerCase(Locale.ROOT).startsWith("pt") ? "pt" : "en";
        Map<String, String> texts = new HashMap<>(read(language));
        ZoneId zone = ZoneOffset.UTC;
        if (model.getSettings() != null) {
            zone = model.getSettings().zoneId();
            model.getSettings().getStrings().forEach((id, text) -> {
                if (id.startsWith("chat.")) {
                    texts.put(id, text);
                }
            });
        }
        return new ChatStrings(language, texts, zone);
    }

    private static Map<String, String> read(String language) {
        try (InputStream in = source.apply(CATALOGUE_PATH + language + ".json")) {
            return in == null ? Map.of() : MAPPER.readValue(in, new TypeReference<Map<String, String>>() { });
        } catch (IOException unreadable) {
            return Map.of();
        }
    }

    /** "en" or "pt". */
    String language() {
        return language;
    }

    Locale locale() {
        return "pt".equals(language) ? Locale.forLanguageTag("pt-BR") : Locale.US;
    }

    ZoneId zone() {
        return zone;
    }

    /** The text for {@code id}; {@code namesAndValues} fill its {@code {name}} placeholders. */
    String t(String id, String english, Object... namesAndValues) {
        String text = texts.getOrDefault(id, english);
        Map<String, String> values = new HashMap<>();
        for (int i = 0; i + 1 < namesAndValues.length; i += 2) {
            values.put(String.valueOf(namesAndValues[i]), String.valueOf(namesAndValues[i + 1]));
        }
        // one pass: a record name that itself contains "{count}" is never re-filled
        return PLACEHOLDER.matcher(text).replaceAll(match ->
                Matcher.quoteReplacement(values.getOrDefault(match.group(1), match.group())));
    }
}
