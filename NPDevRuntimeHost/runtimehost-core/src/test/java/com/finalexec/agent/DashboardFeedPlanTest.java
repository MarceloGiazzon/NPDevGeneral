package com.finalexec.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SURF-5: {@link DashboardFeedPlan} turns one {@code kind: dashboard} screen into the eval expressions to ask
 * and the {@code npdev-widget-feed.v1} object to answer. The ride-hailing {@code dispatch-board} screen is the
 * normative example (contracts/examples/mcp-transcript.json).
 */
class DashboardFeedPlanTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");

    /** NPDevSamples/ride-hailing/Input/model.json, screens[name = dispatch-board]. */
    private static final String DISPATCH_BOARD = """
            {
              "name": "dispatch-board", "title": "Today", "kind": "dashboard", "live": true,
              "widgets": [
                { "kind": "tile", "title": "Waiting for a driver", "value": "count('Ride', status == 'REQUESTED')" },
                { "kind": "tile", "title": "On the road", "value": "count('Ride', status == 'IN_PROGRESS')" },
                { "kind": "tile", "title": "Drivers available", "value": "count('Driver', status == 'AVAILABLE')" },
                { "kind": "tile", "title": "No driver found today", "value": "count('Ride', status == 'NO_DRIVER' && createdAt >= today())" },
                { "kind": "map", "title": "Drivers", "screen": "drivers-map", "span": 2 },
                { "kind": "table", "title": "Latest rides", "screen": "rides-all", "span": 2 },
                { "kind": "chart", "chart": "donut", "title": "Rides by status", "screen": "rides-all", "groupBy": "status", "span": 2 }
              ]
            }
            """;

    private static JsonNode json(String text) throws Exception {
        return MAPPER.readTree(text);
    }

    private static DashboardFeedPlan plan(String screen) throws Exception {
        return DashboardFeedPlan.of("sample.ridehailing", "1.0", "Dispatch", json(screen));
    }

    @Test
    void theDispatchBoardAsksForFourTilesByStableKey() throws Exception {
        DashboardFeedPlan plan = plan(DISPATCH_BOARD);

        assertEquals(List.of("w0", "w1", "w2", "w3"), List.copyOf(plan.expressions().keySet()));
        assertEquals("count('Ride', status == 'REQUESTED')", plan.expressions().get("w0"));
        assertEquals("count('Driver', status == 'AVAILABLE')", plan.expressions().get("w2"));
        assertTrue(plan.hasAnything());
        assertEquals(1, plan.chunks().size());
    }

    @Test
    void theDispatchBoardFeedEqualsTheTranscriptsStructuredContent() throws Exception {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("w0", 3);
        values.put("w1", 12);
        values.put("w2", 7);
        values.put("w3", 1);

        JsonNode feed = MAPPER.valueToTree(plan(DISPATCH_BOARD).toFeed(values, NOW));

        JsonNode expected = json("""
                {
                  "schema": "npdev-widget-feed.v1",
                  "app": { "namespace": "sample.ridehailing", "version": "1.0", "title": "Dispatch" },
                  "dashboard": { "name": "dispatch-board", "title": "Today" },
                  "generatedAt": "2026-12-21T10:00:00Z",
                  "tiles": [
                    { "key": "w0", "title": "Waiting for a driver", "value": 3 },
                    { "key": "w1", "title": "On the road", "value": 12 },
                    { "key": "w2", "title": "Drivers available", "value": 7 },
                    { "key": "w3", "title": "No driver found today", "value": 1 }
                  ],
                  "charts": [],
                  "omitted": [
                    { "key": "w4", "kind": "map", "title": "Drivers", "reason": "embeds_a_screen" },
                    { "key": "w5", "kind": "table", "title": "Latest rides", "reason": "embeds_a_screen" },
                    { "key": "w6", "kind": "chart", "title": "Rides by status", "reason": "group_by_not_supported" }
                  ]
                }
                """);
        assertEquals(expected, feed);
        assertEquals("2026-12-21T10:00:00Z", feed.get("generatedAt").asText(), "UTC, seconds, with a Z");
    }

    @Test
    void aChartWithExpressionsInMapFormKeepsTheMapsOrderAndNumbersOnly() throws Exception {
        String screen = """
                { "name": "ops", "title": "Ops", "kind": "dashboard", "widgets": [
                  { "kind": "tile", "title": "Open", "value": "count('Order')" },
                  { "kind": "chart", "chart": "bar", "title": "By status",
                    "value": { "New": "count('Order', status == 'NEW')", "Shipped": "count('Order', status == 'SHIPPED')" } } ] }
                """;
        DashboardFeedPlan plan = plan(screen);

        assertEquals(List.of("w0", "w1.0", "w1.1"), List.copyOf(plan.expressions().keySet()));

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("w0", 5);
        values.put("w1.0", 2);
        values.put("w1.1", "not a number");
        JsonNode feed = MAPPER.valueToTree(plan.toFeed(values, NOW));
        JsonNode chart = feed.at("/charts/0");
        assertEquals("w1", chart.get("key").asText());
        assertEquals("bar", chart.get("chart").asText());
        assertEquals("By status", chart.get("title").asText());
        assertEquals("New", chart.at("/points/0/label").asText());
        assertEquals(2, chart.at("/points/0/value").asInt());
        assertEquals("Shipped", chart.at("/points/1/label").asText());
        assertTrue(chart.at("/points/1/value").isNull(), "a chart point that is not a number is null");
        assertEquals(0, feed.get("omitted").size());
    }

    @Test
    void aChartWithExpressionsInArrayFormIsPlannedTheSameWay() throws Exception {
        String screen = """
                { "name": "ops", "kind": "dashboard", "widgets": [
                  { "kind": "chart", "chart": "line", "title": "Trend",
                    "value": [ { "label": "Mon", "value": "count('Order')" }, { "label": "Tue", "value": "count('Order', status == 'NEW')" } ] } ] }
                """;
        DashboardFeedPlan plan = plan(screen);

        assertEquals(List.of("w0.0", "w0.1"), List.copyOf(plan.expressions().keySet()));
        Map<String, Object> values = Map.of("w0.0", 4, "w0.1", 9);
        JsonNode chart = MAPPER.valueToTree(plan.toFeed(values, NOW)).at("/charts/0");
        assertEquals("line", chart.get("chart").asText());
        assertEquals("Tue", chart.at("/points/1/label").asText());
        assertEquals(9, chart.at("/points/1/value").asInt());
    }

    @Test
    void aValueTheEvaluatorRefusedIsNullNeverAMissingKeyOrAnError() throws Exception {
        String screen = """
                { "name": "ops", "kind": "dashboard", "widgets": [
                  { "kind": "tile", "title": "Hidden", "value": "count('Secret')" },
                  { "kind": "tile", "value": "count('Order')" } ] }
                """;
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("w0", null);
        values.put("w1", true);

        JsonNode feed = MAPPER.valueToTree(plan(screen).toFeed(values, NOW));

        assertTrue(feed.at("/tiles/0/value").isNull());
        assertTrue(feed.at("/tiles/1/value").asBoolean(), "booleans and strings pass through as scalars");
        assertEquals("count('Order')", feed.at("/tiles/1/title").asText(), "no widget.title: the expression text");
        JsonNode missing = MAPPER.valueToTree(plan(screen).toFeed(Map.of(), NOW));
        assertTrue(missing.at("/tiles/0/value").isNull(), "a key the evaluator never answered reads as null");
        assertEquals("ops", missing.at("/dashboard/title").asText(), "no screen.title: the screen name");
    }

    @Test
    void moreThanTwentyFiveExpressionsAreCutIntoEvalSizedChunksInOrder() throws Exception {
        ObjectNode screen = MAPPER.createObjectNode();
        screen.put("name", "big").put("kind", "dashboard");
        var widgets = screen.putArray("widgets");
        for (int i = 0; i < 30; i++) {
            widgets.addObject().put("kind", "tile").put("value", "count('E" + i + "')");
        }
        DashboardFeedPlan plan = DashboardFeedPlan.of("n", "1", null, screen);

        List<Map<String, String>> chunks = plan.chunks();
        assertEquals(2, chunks.size());
        assertEquals(25, chunks.get(0).size());
        assertEquals(5, chunks.get(1).size());
        assertEquals("w0", chunks.get(0).keySet().iterator().next());
        assertEquals("w25", chunks.get(1).keySet().iterator().next());
        assertEquals(DashboardFeedPlan.MAX_EXPRESSIONS_PER_CALL, 25, "same bound as ExperienceEvaluator.MAX_EXPRESSIONS");
    }

    @Test
    void aChartWithMoreThanTwentyFivePointsIsOmittedNotCut() throws Exception {
        ObjectNode screen = MAPPER.createObjectNode();
        screen.put("name", "wide").put("kind", "dashboard");
        var widgets = screen.putArray("widgets");
        widgets.addObject().put("kind", "tile").put("value", "count('A')");
        ObjectNode chart = widgets.addObject();
        chart.put("kind", "chart").put("chart", "bar").put("title", "Too many");
        ObjectNode points = chart.putObject("value");
        for (int i = 0; i < 26; i++) {
            points.put("p" + i, "count('A')");
        }
        DashboardFeedPlan plan = DashboardFeedPlan.of("n", "1", null, screen);

        assertEquals(List.of("w0"), List.copyOf(plan.expressions().keySet()));
        JsonNode feed = MAPPER.valueToTree(plan.toFeed(Map.of("w0", 1), NOW));
        assertEquals("too_many_expressions", feed.at("/omitted/0/reason").asText());
        assertEquals("w1", feed.at("/omitted/0/key").asText());
        assertEquals(0, feed.get("charts").size());
    }

    @Test
    void aDashboardWithOnlyEmbeddedScreensHasNothingToAsk() throws Exception {
        String screen = """
                { "name": "tables", "kind": "dashboard", "widgets": [ { "kind": "table", "screen": "rides-all" } ] }
                """;
        DashboardFeedPlan plan = plan(screen);

        assertFalse(plan.hasAnything());
        assertTrue(plan.expressions().isEmpty());
        assertTrue(plan.chunks().isEmpty());
    }

    @Test
    void theAppTitleMayBeNullAndTheFeedKeepsTheKey() throws Exception {
        DashboardFeedPlan plan = DashboardFeedPlan.of("n", "2", null, json(DISPATCH_BOARD));

        JsonNode feed = MAPPER.valueToTree(plan.toFeed(Map.of(), NOW));
        assertTrue(feed.at("/app").has("title"));
        assertTrue(feed.at("/app/title").isNull());
        assertEquals("2", feed.at("/app/version").asText());
    }
}
