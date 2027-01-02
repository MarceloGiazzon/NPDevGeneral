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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SURF-6: {@code agentAccess.expose[].tasks} -- the caller's human-task inbox as {@code list_my_tasks},
 * {@code get_task} and {@code complete_task}. Only {@code complete_task} writes. Each tool is one call to
 * {@code /api/tasks...} as the caller; the app's own {@code HumanTaskService} decides what that caller may see.
 */
class AgentTaskToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AgentApiExecutor.Credentials CREDS =
            new AgentApiExecutor.Credentials("X-Api-Key", "key-123", "mcp");

    private record Call(String method, String rawPath, String apiKey, JsonNode body) { }

    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private HttpServer app;

    static CompiledModel model(String expose) throws Exception {
        String json = """
            {
              "dslVersion": "3.0.0", "namespace": "demo.trades", "version": "1.0",
              "concepts": [ { "name": "Trade", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] } ],
              "agentAccess": { "channels": { "mcp": { "enabled": true } }, "expose": %s }
            }
            """.formatted(expose);
        return new ModelCompiler().compile(new JsonModelParser().parse(MAPPER.readTree(json)));
    }

    @BeforeEach
    void startFakeApp() throws Exception {
        app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        app.createContext("/", exchange -> {
            byte[] in = exchange.getRequestBody().readAllBytes();
            calls.add(new Call(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                    exchange.getRequestHeaders().getFirst("X-Api-Key"), in.length == 0 ? null : MAPPER.readTree(in)));
            byte[] out = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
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

    private static AgentToolCatalog.AgentTool tool(String expose, String name) throws Exception {
        return AgentToolCatalog.find(AgentToolCatalog.toolsFor(model(expose), Set.of()), name).orElseThrow();
    }

    // ---- catalog (RED first) ------------------------------------------------------------------------------

    @Test
    void tasksTrueOffersTheThreeToolsInOrderAndOnlyCompleteWrites() throws Exception {
        List<AgentToolCatalog.AgentTool> tools = AgentToolCatalog.toolsFor(model("[ { \"tasks\": true } ]"), Set.of());

        assertEquals(List.of("list_my_tasks", "get_task", "complete_task"),
                tools.stream().map(AgentToolCatalog.AgentTool::name).toList());
        assertEquals(List.of(false, false, true), tools.stream().map(AgentToolCatalog.AgentTool::write).toList());
        assertEquals(List.of("list", "get", "complete"), tools.stream().map(AgentToolCatalog.AgentTool::operation).toList());
        assertTrue(tools.stream().allMatch(t -> t.kind() == AgentToolCatalog.Kind.TASKS));
        assertTrue(tools.get(2).confirmWrites(), "complete_task asks for confirmation on chat channels by default");
        assertFalse(tools.get(0).confirmWrites());
    }

    @Test
    void anIdThatNamesAnotherAddressIsRefusedAndNothingIsCalled() throws Exception {
        AgentToolCatalog.AgentTool get = tool("[ { \"tasks\": true } ]", "get_task");
        for (String id : List.of(".", "..")) {
            assertEquals(400, executor().execute(get, Map.of("executionId", id), CREDS).status(), id);
        }
        assertTrue(calls.isEmpty(), "nothing may be called: " + calls);
        assertEquals(200, executor().execute(get, Map.of("executionId", "a..b"), CREDS).status());
        assertEquals("/api/tasks/a..b", calls.get(0).rawPath());
    }

    @Test
    void operationsNarrowTheOffer() throws Exception {
        assertEquals(List.of("list_my_tasks"), AgentToolCatalog.toolsFor(
                model("[ { \"tasks\": true, \"operations\": [\"list\"] } ]"), Set.of())
                .stream().map(AgentToolCatalog.AgentTool::name).toList());
        assertEquals(List.of("list_my_tasks", "get_task"), AgentToolCatalog.toolsFor(
                model("[ { \"tasks\": true, \"operations\": [\"get\", \"list\"] } ]"), Set.of())
                .stream().map(AgentToolCatalog.AgentTool::name).toList(), "the order is list, get, complete");
    }

    @Test
    void confirmWritesFalseIsHonouredOnCompleteTask() throws Exception {
        assertFalse(tool("[ { \"tasks\": true, \"confirmWrites\": false } ]", "complete_task").confirmWrites());
    }

    @Test
    void theRoleFilterApplies() throws Exception {
        CompiledModel model = model("[ { \"tasks\": true, \"roles\": [\"Approver\"] } ]");

        assertEquals(List.of(), AgentToolCatalog.toolsFor(model, Set.of("Rider")));
        assertEquals(3, AgentToolCatalog.toolsFor(model, Set.of("approver")).size());
    }

    @Test
    void titlesAndDescriptionsAreThePrefixedFixedSentences() throws Exception {
        List<AgentToolCatalog.AgentTool> tools = AgentToolCatalog.toolsFor(
                model("[ { \"tasks\": true, \"description\": \"Your pending approvals.\" } ]"), Set.of());

        assertEquals("List my tasks", tools.get(0).title());
        assertEquals("Your pending approvals. The open human tasks you can answer, oldest first.", tools.get(0).description());
        assertEquals("Get a task", tools.get(1).title());
        assertEquals("Your pending approvals. One open task with its form: fields and the outcomes (buttons) you can choose.",
                tools.get(1).description());
        assertEquals("Complete a task", tools.get(2).title());
        assertEquals("Your pending approvals. Answer a task: choose one of its outcomes and fill its fields. This changes data.",
                tools.get(2).description());

        AgentToolCatalog.AgentTool bare = tool("[ { \"tasks\": true } ]", "list_my_tasks");
        assertEquals("The open human tasks you can answer, oldest first.", bare.description());
    }

    @Test
    void theInputSchemasMatchTheTranscript() throws Exception {
        assertEquals(MAPPER.readTree("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}"),
                MAPPER.valueToTree(tool("[ { \"tasks\": true } ]", "list_my_tasks").inputSchema()));
        assertEquals(MAPPER.readTree("""
                {"type":"object","properties":{"executionId":{"type":"string","description":"The task's executionId from list_my_tasks"}},
                 "required":["executionId"],"additionalProperties":false}"""),
                MAPPER.valueToTree(tool("[ { \"tasks\": true } ]", "get_task").inputSchema()));
        assertEquals(MAPPER.readTree("""
                {"type":"object","properties":{
                   "executionId":{"type":"string","description":"The task's executionId"},
                   "stepName":{"type":"string","description":"The task's stepName"},
                   "outcome":{"type":"string","description":"One of the task's outcome values"},
                   "values":{"type":"object","description":"The task's form fields, by name","additionalProperties":true}},
                 "required":["executionId","stepName","outcome"],"additionalProperties":false}"""),
                MAPPER.valueToTree(tool("[ { \"tasks\": true } ]", "complete_task").inputSchema()));
    }

    // ---- executor request shapes --------------------------------------------------------------------------

    @Test
    void listIsAGetOnApiTasksAsTheCaller() throws Exception {
        AgentApiExecutor.Outcome outcome = executor().execute(tool("[ { \"tasks\": true } ]", "list_my_tasks"), Map.of(), CREDS);

        assertEquals(200, outcome.status());
        assertEquals(1, calls.size());
        assertEquals("GET", calls.get(0).method());
        assertEquals("/api/tasks", calls.get(0).rawPath());
        assertEquals("key-123", calls.get(0).apiKey());
    }

    @Test
    void getIsAGetOnTheTaskWithTheExecutionIdUrlEncoded() throws Exception {
        executor().execute(tool("[ { \"tasks\": true } ]", "get_task"), Map.of("executionId", "8f1c0e2a/3b 7d?x"), CREDS);

        assertEquals("GET", calls.get(0).method());
        assertEquals("/api/tasks/8f1c0e2a%2F3b%207d%3Fx", calls.get(0).rawPath());
    }

    @Test
    void completeIsAPostWithAnExplicitBodyAndTheValuesCannotOverrideStepNameOrOutcome() throws Exception {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("comment", "ok");
        values.put("stepName", "evil");
        values.put("outcome", "EVIL");
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("executionId", "8f1c0e2a-3b7d");
        args.put("stepName", "await-answer");
        args.put("outcome", "ACCEPTED");
        args.put("values", values);
        args.put("extra", "ignored");

        executor().execute(tool("[ { \"tasks\": true } ]", "complete_task"), args, CREDS);

        Call call = calls.get(0);
        assertEquals("POST", call.method());
        assertEquals("/api/tasks/8f1c0e2a-3b7d/complete", call.rawPath());
        assertEquals(MAPPER.readTree("{\"stepName\":\"await-answer\",\"outcome\":\"ACCEPTED\","
                + "\"values\":{\"comment\":\"ok\",\"stepName\":\"evil\",\"outcome\":\"EVIL\"}}"), call.body());
    }

    @Test
    void completeWithoutValuesSendsAnEmptyObject() throws Exception {
        executor().execute(tool("[ { \"tasks\": true } ]", "complete_task"),
                Map.of("executionId", "e1", "stepName", "s", "outcome", "DECLINED"), CREDS);

        assertEquals(MAPPER.readTree("{\"stepName\":\"s\",\"outcome\":\"DECLINED\",\"values\":{}}"), calls.get(0).body());
    }

    @Test
    void aMissingRequiredArgumentIsA400OutcomeAndNothingIsSent() throws Exception {
        AgentApiExecutor.Outcome noId = executor().execute(tool("[ { \"tasks\": true } ]", "get_task"), Map.of(), CREDS);
        AgentApiExecutor.Outcome noOutcome = executor().execute(tool("[ { \"tasks\": true } ]", "complete_task"),
                Map.of("executionId", "e1", "stepName", "s"), CREDS);
        AgentApiExecutor.Outcome blank = executor().execute(tool("[ { \"tasks\": true } ]", "complete_task"),
                Map.of("executionId", " ", "stepName", "s", "outcome", "X"), CREDS);

        assertEquals(400, noId.status());
        assertTrue(noId.body().contains("executionId is required"), noId.body());
        assertEquals(400, noOutcome.status());
        assertTrue(noOutcome.body().contains("outcome is required"), noOutcome.body());
        assertEquals(400, blank.status());
        assertEquals(0, calls.size());
    }
}
