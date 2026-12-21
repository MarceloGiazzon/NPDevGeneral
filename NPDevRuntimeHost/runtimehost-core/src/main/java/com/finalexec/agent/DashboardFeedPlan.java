package com.finalexec.agent;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SURF-5: what {@code get_dashboard_<screen>} computes for one {@code kind: "dashboard"} screen, and how
 * the evaluator's answers become an {@code npdev-widget-feed.v1} object.
 *
 * <p>Built once from the screen's raw JSON (the compiled model keeps screens as {@link JsonNode}). It
 * never evaluates anything itself: {@link #expressions()} are sent to {@code POST /api/x/eval} AS THE
 * CALLER by {@link AgentApiExecutor}, so permissions, tenant and row-level access apply exactly as in the
 * web UI, and an expression outside the caller's experience simply comes back {@code null}.
 *
 * <p>Keys are stable: a tile is {@code w<i>} and a chart point {@code w<i>.<j>}, where {@code i} is the
 * widget's index in {@code screen.widgets} and {@code j} the point's index. Widgets the feed cannot
 * carry (embedded screens, {@code groupBy} charts, a widget with more than
 * {@value #MAX_EXPRESSIONS_PER_WIDGET} points) are listed in {@code omitted} with a reason.
 */
public final class DashboardFeedPlan {

    /** Same bound as {@code ExperienceEvaluator.MAX_EXPRESSIONS}: one eval call can carry this many. */
    public static final int MAX_EXPRESSIONS_PER_CALL = 25;
    static final int MAX_EXPRESSIONS_PER_WIDGET = 25;

    private record Tile(String key, String title) { }

    private record Point(String key, String label) { }

    private record Chart(String key, String title, String chart, List<Point> points) { }

    private final String appNamespace;
    private final String appVersion;
    private final String appTitle;
    private final String dashboardName;
    private final String dashboardTitle;
    private final Map<String, String> expressions = new LinkedHashMap<>();
    private final List<Tile> tiles = new ArrayList<>();
    private final List<Chart> charts = new ArrayList<>();
    private final List<Map<String, Object>> omitted = new ArrayList<>();

    private DashboardFeedPlan(String appNamespace, String appVersion, String appTitle, JsonNode screen) {
        this.appNamespace = appNamespace;
        this.appVersion = appVersion;
        this.appTitle = appTitle;
        this.dashboardName = screen.path("name").asText();
        String title = screen.path("title").asText("");
        this.dashboardTitle = title.isBlank() ? dashboardName : title;
        JsonNode widgets = screen.path("widgets");
        for (int i = 0; i < widgets.size(); i++) {
            plan(i, widgets.get(i));
        }
    }

    /**
     * @param appTitle the title of the experience that reaches this dashboard, or null
     */
    public static DashboardFeedPlan of(String appNamespace, String appVersion, String appTitle, JsonNode screen) {
        return new DashboardFeedPlan(appNamespace, appVersion, appTitle, screen);
    }

    private void plan(int index, JsonNode widget) {
        String key = "w" + index;
        String kind = widget.path("kind").asText("");
        String title = widget.hasNonNull("title") ? widget.get("title").asText() : null;
        JsonNode value = widget.get("value");
        switch (kind) {
            case "tile" -> {
                if (value != null && value.isTextual() && !value.asText().isBlank()) {
                    expressions.put(key, value.asText());
                    tiles.add(new Tile(key, title != null ? title : value.asText()));
                } else {
                    omit(key, kind, title, "embeds_a_screen");
                }
            }
            case "chart" -> planChart(key, title, widget, value);
            case "table", "map", "list" -> omit(key, kind, title, "embeds_a_screen");
            default -> omit(key, "list", title, "embeds_a_screen");
        }
    }

    private void planChart(String key, String title, JsonNode widget, JsonNode value) {
        if (widget.hasNonNull("groupBy") || value == null || value.isNull() || value.isTextual()) {
            omit(key, "chart", title, "group_by_not_supported");
            return;
        }
        List<Point> points = new ArrayList<>();
        Map<String, String> pointExpressions = new LinkedHashMap<>();
        int j = 0;
        if (value.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = value.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String pointKey = key + "." + j++;
                points.add(new Point(pointKey, entry.getKey()));
                pointExpressions.put(pointKey, entry.getValue().asText());
            }
        } else if (value.isArray()) {
            for (JsonNode point : value) {
                String pointKey = key + "." + j++;
                points.add(new Point(pointKey, point.path("label").asText("")));
                pointExpressions.put(pointKey, point.path("value").asText(""));
            }
        }
        if (points.isEmpty()) {
            omit(key, "chart", title, "group_by_not_supported");
            return;
        }
        if (points.size() > MAX_EXPRESSIONS_PER_WIDGET) {
            omit(key, "chart", title, "too_many_expressions");
            return;
        }
        expressions.putAll(pointExpressions);
        String chartKind = widget.path("chart").asText("bar");
        if (!List.of("bar", "line", "donut").contains(chartKind)) {
            chartKind = "bar";
        }
        charts.add(new Chart(key, title != null ? title : dashboardTitle, chartKind, points));
    }

    private void omit(String key, String kind, String title, String reason) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("key", key);
        o.put("kind", kind);
        o.put("title", title);
        o.put("reason", reason);
        omitted.add(o);
    }

    /** Every expression to evaluate, key to text, in widget order. */
    public Map<String, String> expressions() {
        return Collections.unmodifiableMap(expressions);
    }

    /** {@link #expressions()} cut into eval-sized chunks, preserving order. */
    public List<Map<String, String>> chunks() {
        List<Map<String, String>> out = new ArrayList<>();
        Map<String, String> current = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : expressions.entrySet()) {
            if (current.size() == MAX_EXPRESSIONS_PER_CALL) {
                out.add(current);
                current = new LinkedHashMap<>();
            }
            current.put(e.getKey(), e.getValue());
        }
        if (!current.isEmpty()) {
            out.add(current);
        }
        return out;
    }

    public boolean hasAnything() {
        return !tiles.isEmpty() || !charts.isEmpty();
    }

    /**
     * The feed, from the merged {@code values} of every eval call (a missing key reads as null).
     * Chart point values that are not numbers become null.
     */
    public Map<String, Object> toFeed(Map<String, Object> values, Instant now) {
        Map<String, Object> feed = new LinkedHashMap<>();
        feed.put("schema", "npdev-widget-feed.v1");
        Map<String, Object> app = new LinkedHashMap<>();
        app.put("namespace", appNamespace);
        app.put("version", appVersion);
        app.put("title", appTitle);
        feed.put("app", app);
        Map<String, Object> dashboard = new LinkedHashMap<>();
        dashboard.put("name", dashboardName);
        dashboard.put("title", dashboardTitle);
        feed.put("dashboard", dashboard);
        feed.put("generatedAt", now.truncatedTo(ChronoUnit.SECONDS).toString());
        List<Map<String, Object>> tileOut = new ArrayList<>();
        for (Tile t : tiles) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", t.key());
            m.put("title", t.title());
            m.put("value", scalar(values.get(t.key())));
            tileOut.add(m);
        }
        feed.put("tiles", tileOut);
        List<Map<String, Object>> chartOut = new ArrayList<>();
        for (Chart c : charts) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", c.key());
            m.put("title", c.title());
            m.put("chart", c.chart());
            List<Map<String, Object>> pts = new ArrayList<>();
            for (Point p : c.points()) {
                Map<String, Object> pm = new LinkedHashMap<>();
                pm.put("label", p.label());
                Object v = values.get(p.key());
                pm.put("value", v instanceof Number ? v : null);
                pts.add(pm);
            }
            m.put("points", pts);
            chartOut.add(m);
        }
        feed.put("charts", chartOut);
        feed.put("omitted", omitted);
        return feed;
    }

    private static Object scalar(Object v) {
        return (v instanceof Number || v instanceof String || v instanceof Boolean) ? v : null;
    }
}
