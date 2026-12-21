package com.finalexec.agent;

import com.npdev.dsl.v1.compiled.CompiledModel;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SURF-10: the MCP Apps views a generated app serves ({@code ui://npdev/task-card},
 * {@code ui://npdev/dashboard-card}). Generic -- the same two HTML files for every model; they read
 * everything from the tool result. UI strings are inlined per language from the {@code mcpapps} i18n
 * fragment (REG-349: English and Portuguese), replacing the placeholder {@value #I18N_PLACEHOLDER}.
 *
 * <p>The catalogues are read from the classpath at {@link #CATALOGUE_PATH}. They live in the generator
 * jar (NPDevGenerator {@code src/main/resources/npdev-i18n/}, the same root {@code UiStrings} reads),
 * and the generated app's runtime classpath carries that jar (the staged {@code runtimehost-libs} jars).
 */
@Component
public class McpUiResources {

    public static final String MIME = "text/html;profile=mcp-app";
    public static final String TASK_CARD = "ui://npdev/task-card";
    public static final String DASHBOARD_CARD = "ui://npdev/dashboard-card";
    static final String I18N_PLACEHOLDER = "/*__NPDEV_I18N__*/{}";
    static final String VIEW_PATH = "npdev-mcp-ui/";
    static final String CATALOGUE_PATH = "npdev-i18n/mcpapps."; // + "en.json" / "pt.json" (generator jar)

    private record View(String uri, String name, String title, String description, String file) { }

    private static final List<View> VIEWS = List.of(
            new View(TASK_CARD, "task-card", "Task card",
                    "Shows one task or a list of tasks with their outcome buttons.", "task-card.html"),
            new View(DASHBOARD_CARD, "dashboard-card", "Dashboard card",
                    "Shows a dashboard's tiles and charts.", "dashboard-card.html"));

    private final Map<String, String> cache = new ConcurrentHashMap<>();

    /**
     * "pt" when {@code agentAccess.assistant.language} starts with "pt"; otherwise "pt" when the request's
     * Accept-Language does; otherwise "en".
     */
    public static String languageFor(CompiledModel model, String acceptLanguage) {
        var access = model == null ? null : model.getAgentAccess();
        String declared = access != null && access.getAssistant() != null ? access.getAssistant().getLanguage() : null;
        return isPortuguese(declared) || isPortuguese(acceptLanguage) ? "pt" : "en";
    }

    private static boolean isPortuguese(String tag) {
        return tag != null && tag.trim().toLowerCase(Locale.ROOT).startsWith("pt");
    }

    /**
     * The view that renders {@code tool}'s result, or null when the tool has none: the dashboard card for
     * a {@code get_dashboard_*} tool, the task card for {@code list_my_tasks} and {@code get_task}.
     * {@code complete_task} has no view of its own (the task card calls it).
     */
    public static String resourceUriFor(AgentToolCatalog.AgentTool tool) {
        if (tool == null) {
            return null;
        }
        return switch (tool.kind()) {
            case DASHBOARD -> DASHBOARD_CARD;
            case TASKS -> "list".equals(tool.operation()) || "get".equals(tool.operation()) ? TASK_CARD : null;
            default -> null;
        };
    }

    public List<Map<String, Object>> list() {
        return VIEWS.stream().map(v -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("uri", v.uri());
            m.put("name", v.name());
            m.put("title", v.title());
            m.put("description", v.description());
            m.put("mimeType", MIME);
            return m;
        }).toList();
    }

    public Optional<Map<String, Object>> read(String uri, String language) {
        Optional<View> view = VIEWS.stream().filter(v -> v.uri().equals(uri)).findFirst();
        if (view.isEmpty()) {
            return Optional.empty();
        }
        String html = cache.computeIfAbsent(view.get().file() + "|" + language,
                k -> render(view.get().file(), language));
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("uri", uri);
        content.put("mimeType", MIME);
        content.put("text", html);
        content.put("_meta", Map.of("ui", Map.of("prefersBorder", true)));
        return Optional.of(content);
    }

    private String render(String file, String language) {
        String html = classpathText(VIEW_PATH + file);
        String strings = classpathTextOrNull(CATALOGUE_PATH + language + ".json");
        if (strings == null) {
            strings = classpathTextOrNull(CATALOGUE_PATH + "en.json");
        }
        if (strings == null) {
            strings = "{}";
        }
        // JSON inside a <script>: escape '<' so a string can never close the script element.
        String safe = strings.replace("<", "\\u003c");
        return html.replace(I18N_PLACEHOLDER, safe);
    }

    private static String classpathText(String path) {
        String text = classpathTextOrNull(path);
        if (text == null) {
            throw new IllegalStateException("missing classpath resource " + path);
        }
        return text;
    }

    private static String classpathTextOrNull(String path) {
        try (InputStream in = McpUiResources.class.getClassLoader().getResourceAsStream(path)) {
            return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }
}
