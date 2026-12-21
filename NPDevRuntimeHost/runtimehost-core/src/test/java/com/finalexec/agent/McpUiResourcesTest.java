package com.finalexec.agent;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** SURF-10: the two MCP Apps views, served from the classpath with their mcpapps strings inlined. */
class McpUiResourcesTest {

    private final McpUiResources resources = new McpUiResources();

    private String text(String uri, String language) {
        Optional<Map<String, Object>> content = resources.read(uri, language);
        assertTrue(content.isPresent(), "expected a view for " + uri);
        return (String) content.get().get("text");
    }

    @Test
    void both_views_are_listed_with_the_mcp_app_mime_type() {
        List<Map<String, Object>> listed = resources.list();
        assertEquals(List.of(McpUiResources.TASK_CARD, McpUiResources.DASHBOARD_CARD),
                listed.stream().map(m -> (String) m.get("uri")).toList());
        listed.forEach(m -> assertEquals(McpUiResources.MIME, m.get("mimeType")));
    }

    @Test
    void both_views_are_read_with_their_placeholder_replaced() {
        for (String uri : List.of(McpUiResources.TASK_CARD, McpUiResources.DASHBOARD_CARD)) {
            String html = text(uri, "en");
            assertFalse(html.contains("__NPDEV_I18N__"), uri + " still has the placeholder");
            assertTrue(html.contains("\"mcpapps.common.loading\": \"Loading"), uri + " has no English catalogue");
        }
    }

    @Test
    void the_read_result_carries_uri_mime_and_the_border_hint() {
        Map<String, Object> content = resources.read(McpUiResources.TASK_CARD, "en").orElseThrow();
        assertEquals(McpUiResources.TASK_CARD, content.get("uri"));
        assertEquals(McpUiResources.MIME, content.get("mimeType"));
        assertEquals(Map.of("ui", Map.of("prefersBorder", true)), content.get("_meta"));
    }

    @Test
    void portuguese_strings_are_inlined_for_pt_and_accents_survive() {
        String task = text(McpUiResources.TASK_CARD, "pt");
        assertTrue(task.contains("\"mcpapps.task.listTitle\": \"Suas tarefas ({count})\""), "pt task strings missing");
        assertTrue(task.contains("Nenhuma tarefa aberta. Você está em dia."), "pt accents lost");
        String dashboard = text(McpUiResources.DASHBOARD_CARD, "pt");
        assertTrue(dashboard.contains("\"mcpapps.dashboard.reasonGroupBy\": \"gráfico agrupado\""));
    }

    @Test
    void an_unknown_language_falls_back_to_english() {
        String task = text(McpUiResources.TASK_CARD, "de");
        assertTrue(task.contains("\"mcpapps.task.listTitle\": \"Your tasks ({count})\""));
        assertFalse(task.contains("Suas tarefas"));
    }

    @Test
    void an_unknown_uri_is_empty() {
        assertTrue(resources.read("ui://npdev/not-a-view", "en").isEmpty());
        assertTrue(resources.read(null, "en").isEmpty());
    }

    @Test
    void the_language_is_pt_when_declared_or_asked_for_and_en_otherwise() {
        assertEquals("pt", McpUiResources.languageFor(null, "pt-BR,pt;q=0.9"));
        assertEquals("en", McpUiResources.languageFor(null, "de-DE"));
        assertEquals("en", McpUiResources.languageFor(null, null));
    }
}
