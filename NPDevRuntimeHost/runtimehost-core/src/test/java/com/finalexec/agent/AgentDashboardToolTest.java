package com.finalexec.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SURF-5: {@code agentAccess.expose[].dashboard} -- the catalog offers {@code get_dashboard_<snake name>}
 * (role filtered, never a write), and the executor answers it by asking the app's own {@code /api/x/eval}
 * AS THE CALLER (chunks of at most 25), turning the answers into an {@code npdev-widget-feed.v1} object.
 */
class AgentDashboardToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AgentApiExecutor.Credentials CREDS =
            new AgentApiExecutor.Credentials("Authorization", "Bearer caller-jwt", "mcp");

    private record Call(String method, String path, String authorization, JsonNode body) { }

    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private volatile Function<JsonNode, String> evalAnswer = body -> "{\"values\":{}}";
    private volatile int evalStatus = 200;
    private HttpServer app;

    private static final String SCREENS = """
            "screens": [
              { "name": "dispatch-board", "title": "Today", "kind": "dashboard", "widgets": [
                  { "kind": "tile", "title": "Waiting for a driver", "value": "count('Ride', status == 'REQUESTED')" },
                  { "kind": "tile", "title": "On the road", "value": "count('Ride', status == 'IN_PROGRESS')" },
                  { "kind": "table", "title": "Latest rides", "screen": "rides-all" } ] },
              { "name": "rides-all", "kind": "list", "concept": "Ride" } ],
            "experiences": [
              { "name": "rider", "title": "Ride", "for": ["Rider"], "home": "rides-all",
                "navigation": [ { "screen": "rides-all", "label": "Rides", "icon": "list" } ] },
              { "name": "dispatch", "title": "Dispatch", "for": ["Dispatcher"], "home": "dispatch-board",
                "navigation": [ { "screen": "dispatch-board", "label": "Today", "icon": "chart" } ] } ],
            """;

    static CompiledModel model(String expose) throws Exception {
        String json = """
            {
              "dslVersion": "3.0.0", "namespace": "sample.ridehailing", "version": "1.0",
              "concepts": [ { "name": "Ride", "fields": [
                { "name": "id", "type": "uuid", "id": true, "required": true },
                { "name": "status", "type": "string" } ] } ],
              %s
              "agentAccess": { "channels": { "mcp": { "enabled": true } }, "expose": %s }
            }
            """.formatted(SCREENS, expose);
        return new ModelCompiler().compile(new JsonModelParser().parse(MAPPER.readTree(json)));
    }

    @BeforeEach
    void startFakeApp() throws Exception {
        app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        app.createContext("/", exchange -> {
            byte[] in = exchange.getRequestBody().readAllBytes();
            JsonNode body = in.length == 0 ? null : MAPPER.readTree(in);
            calls.add(new Call(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"), body));
            String answer = evalStatus / 100 == 2 ? evalAnswer.apply(body) : "{\"error\":\"denied\"}";
            byte[] out = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(evalStatus, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        app.start();
    }

    @AfterEach
    void stopFakeApp() {
        app.stop(0);
    }

    private AgentApiExecutor executor() {
        return new AgentApiExecutor(MAPPER, () -> app.getAddress().getPort());
    }

    // ---- catalog ------------------------------------------------------------------------------------------

    @Test
    void offersOneReadOnlyToolNamedAfterTheScreenWithAnEmptyInputSchema() throws Exception {
        CompiledModel model = model("[ { \"dashboard\": \"dispatch-board\", \"roles\": [\"Dispatcher\"],"
                + " \"description\": \"Today's ride numbers.\" } ]");

        List<AgentToolCatalog.AgentTool> tools = AgentToolCatalog.toolsFor(model, Set.of("Dispatcher"));

        assertEquals(1, tools.size());
        AgentToolCatalog.AgentTool tool = tools.get(0);
        assertEquals("get_dashboard_dispatch_board", tool.name());
        assertEquals("Dashboard: Today", tool.title());
        assertEquals("Today's ride numbers. Current values of the dashboard's tiles and charts, as you would see"
                + " them in the app.", tool.description());
        assertEquals(AgentToolCatalog.Kind.DASHBOARD, tool.kind());
        assertEquals("dispatch-board", tool.route());
        assertEquals("get", tool.operation());
        assertFalse(tool.write());
        assertFalse(tool.confirmWrites());
        assertEquals(MAPPER.readTree("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}"),
                MAPPER.valueToTree(tool.inputSchema()));
        assertTrue(tool.plan() instanceof DashboardFeedPlan, "the plan travels with the tool to the executor");
    }

    @Test
    void theToolIsOfferedOnlyToACallerWithTheRole() throws Exception {
        CompiledModel model = model("[ { \"dashboard\": \"dispatch-board\", \"roles\": [\"Dispatcher\"] } ]");

        assertEquals(List.of(), AgentToolCatalog.toolsFor(model, Set.of("Rider")));
        assertEquals(List.of("get_dashboard_dispatch_board"),
                AgentToolCatalog.toolsFor(model, Set.of("dispatcher")).stream().map(AgentToolCatalog.AgentTool::name).toList());
    }

    @Test
    void withoutADescriptionTheFixedSentenceStandsAlone() throws Exception {
        AgentToolCatalog.AgentTool tool = AgentToolCatalog
                .toolsFor(model("[ { \"dashboard\": \"dispatch-board\" } ]"), Set.of()).get(0);

        assertEquals("Current values of the dashboard's tiles and charts, as you would see them in the app.",
                tool.description());
    }

    @Test
    void theFeedCarriesTheTitleOfTheExperienceThatReachesTheScreen() throws Exception {
        AgentToolCatalog.AgentTool tool = AgentToolCatalog
                .toolsFor(model("[ { \"dashboard\": \"dispatch-board\" } ]"), Set.of()).get(0);

        JsonNode feed = MAPPER.valueToTree(((DashboardFeedPlan) tool.plan()).toFeed(Map.of(), java.time.Instant.now()));
        assertEquals("Dispatch", feed.at("/app/title").asText());
        assertEquals("sample.ridehailing", feed.at("/app/namespace").asText());
    }

    @Test
    void aScreenThatIsMissingOrNotADashboardOrHasNothingToReadIsSkippedSilently() throws Exception {
        assertEquals(List.of(), AgentToolCatalog.toolsFor(model("[ { \"dashboard\": \"nope\" } ]"), Set.of()));
        assertEquals(List.of(), AgentToolCatalog.toolsFor(model("[ { \"dashboard\": \"rides-all\" } ]"), Set.of()));
        String json = """
            { "dslVersion": "3.0.0", "namespace": "n", "version": "1",
              "concepts": [ { "name": "Ride", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] } ],
              "screens": [
                { "name": "tables", "kind": "dashboard", "widgets": [ { "kind": "table", "screen": "rides-all" } ] },
                { "name": "rides-all", "kind": "list", "concept": "Ride" } ],
              "agentAccess": { "channels": { "mcp": { "enabled": true } }, "expose": [ { "dashboard": "tables" } ] } }
            """;
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(MAPPER.readTree(json)));
        assertEquals(List.of(), AgentToolCatalog.toolsFor(model, Set.of()), "V-6: nothing the feed can carry, no tool");
    }

    @Test
    void theOtherExposureKindsAreUntouchedByTheNewComponent() throws Exception {
        AgentToolCatalog.AgentTool tool = AgentToolCatalog.toolsFor(
                model("[ { \"concept\": \"Ride\" } ]"), Set.of()).get(0);

        assertEquals("list_Ride", tool.name());
        assertNull(tool.plan(), "the 12-component constructor leaves the plan null");
    }

    // ---- executor -----------------------------------------------------------------------------------------

    @Test
    void theExecutorAsksEvalAsTheCallerAndBuildsTheFeed() throws Exception {
        evalAnswer = body -> "{\"values\":{\"w0\":3,\"w1\":12}}";
        AgentToolCatalog.AgentTool tool = AgentToolCatalog
                .toolsFor(model("[ { \"dashboard\": \"dispatch-board\" } ]"), Set.of()).get(0);

        AgentApiExecutor.Outcome outcome = executor().execute(tool, Map.of(), CREDS);

        assertEquals(200, outcome.status());
        assertEquals(1, calls.size(), "one eval call for two expressions");
        Call call = calls.get(0);
        assertEquals("POST", call.method());
        assertEquals("/api/x/eval", call.path());
        assertEquals("Bearer caller-jwt", call.authorization(), "the caller's own credential, never a server identity");
        assertEquals(MAPPER.readTree("{\"expressions\":{\"w0\":\"count('Ride', status == 'REQUESTED')\","
                + "\"w1\":\"count('Ride', status == 'IN_PROGRESS')\"}}"), call.body());

        JsonNode feed = MAPPER.readTree(outcome.body());
        assertEquals("npdev-widget-feed.v1", feed.get("schema").asText());
        assertEquals(3, feed.at("/tiles/0/value").asInt());
        assertEquals(12, feed.at("/tiles/1/value").asInt());
        assertEquals("w2", feed.at("/omitted/0/key").asText());
        assertEquals("embeds_a_screen", feed.at("/omitted/0/reason").asText());
        assertTrue(feed.get("generatedAt").asText().endsWith("Z"));
    }

    @Test
    void aValueTheEvaluatorLeftOutComesBackNullNotAsAnError() throws Exception {
        evalAnswer = body -> "{\"values\":{\"w0\":null}}";
        AgentToolCatalog.AgentTool tool = AgentToolCatalog
                .toolsFor(model("[ { \"dashboard\": \"dispatch-board\" } ]"), Set.of()).get(0);

        AgentApiExecutor.Outcome outcome = executor().execute(tool, Map.of(), CREDS);

        assertTrue(outcome.ok());
        JsonNode feed = MAPPER.readTree(outcome.body());
        assertTrue(feed.at("/tiles/0/value").isNull());
        assertTrue(feed.at("/tiles/1/value").isNull());
    }

    @Test
    void aNon2xxEvalAnswerIsReturnedUnchangedSoTheCallerSeesTheAppsOwnError() throws Exception {
        evalStatus = 403;
        AgentToolCatalog.AgentTool tool = AgentToolCatalog
                .toolsFor(model("[ { \"dashboard\": \"dispatch-board\" } ]"), Set.of()).get(0);

        AgentApiExecutor.Outcome outcome = executor().execute(tool, Map.of(), CREDS);

        assertEquals(403, outcome.status());
        assertEquals("{\"error\":\"denied\"}", outcome.body());
    }

    @Test
    void moreThanTwentyFiveExpressionsAreSplitIntoSeveralEvalCallsAndMerged() throws Exception {
        StringBuilder widgets = new StringBuilder();
        for (int i = 0; i < 27; i++) {
            widgets.append(i == 0 ? "" : ",")
                    .append("{ \"kind\": \"tile\", \"title\": \"T").append(i).append("\", \"value\": \"count('Ride')\" }");
        }
        String json = """
            { "dslVersion": "3.0.0", "namespace": "n", "version": "1",
              "concepts": [ { "name": "Ride", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] } ],
              "screens": [ { "name": "big", "kind": "dashboard", "widgets": [ %s ] } ],
              "agentAccess": { "channels": { "mcp": { "enabled": true } }, "expose": [ { "dashboard": "big" } ] } }
            """.formatted(widgets);
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(MAPPER.readTree(json)));
        evalAnswer = body -> {
            StringBuilder values = new StringBuilder();
            body.get("expressions").fieldNames().forEachRemaining(key ->
                    values.append(values.length() == 0 ? "" : ",").append('"').append(key).append("\":").append(key.substring(1)));
            return "{\"values\":{" + values + "}}";
        };
        AgentToolCatalog.AgentTool tool = AgentToolCatalog.toolsFor(model, Set.of()).get(0);

        AgentApiExecutor.Outcome outcome = executor().execute(tool, Map.of(), CREDS);

        assertEquals(2, calls.size());
        assertEquals(25, calls.get(0).body().get("expressions").size());
        assertEquals(2, calls.get(1).body().get("expressions").size());
        JsonNode feed = MAPPER.readTree(outcome.body());
        assertEquals(27, feed.get("tiles").size());
        assertEquals(0, feed.at("/tiles/0/value").asInt());
        assertEquals(26, feed.at("/tiles/26/value").asInt(), "values of every chunk are merged");
    }
}
