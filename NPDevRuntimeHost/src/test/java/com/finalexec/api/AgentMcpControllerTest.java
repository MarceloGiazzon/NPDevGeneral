package com.finalexec.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.agent.AgentApiExecutor;
import com.finalexec.agent.AgentToolCatalog;
import com.finalexec.agent.McpUiResources;
import com.finalexec.config.ModelHolder;
import com.finalexec.oauth.PublicBaseUrl;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AGENT-1 (A5): the MCP endpoint's JSON-RPC surface against a REAL compiled model with an
 * {@code agentAccess} block -- protocol negotiation, the per-caller tool list (role-filtered), the
 * tool call forwarding the caller's OWN credentials, and every refusal (MCP disabled, a foreign
 * Origin, bad JSON, batching, unknown method/tool). The loopback REST call itself is
 * {@link AgentApiExecutor}'s job; here it is a mock that records what it was asked to forward.
 */
class AgentMcpControllerTest {

    private static final String MODEL = """
            {
              "namespace": "mcp.demo",
              "dslVersion": "3.0.0",
              "version": "1.0",
              "agentAccess": {
                "assistant": { "name": "Shop Assistant", "instructions": "Answer briefly." },
                "channels": { "mcp": { "enabled": true } },
                "expose": [
                  { "concept": "Pigment", "operations": ["list", "get"], "description": "Pigments for sale." },
                  { "concept": "StockEntry", "operations": ["list", "update"], "roles": ["Staff"] }
                ]
              },
              "concepts": [
                {
                  "name": "Pigment",
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "name", "type": "string", "required": true }
                  ]
                },
                {
                  "name": "StockEntry",
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "kg", "type": "decimal", "precision": 10, "scale": 2 }
                  ]
                }
              ]
            }
            """;

    private final ObjectMapper mapper = new ObjectMapper();
    private final RuntimeContextService runtimeContextService = Mockito.mock(RuntimeContextService.class);
    private final AgentApiExecutor executor = Mockito.mock(AgentApiExecutor.class);

    private AgentMcpController controller(String modelJson, String... roles) throws Exception {
        when(runtimeContextService.currentContext(any()))
                .thenReturn(ExecutionContext.of("acme", "ann").withRoles(Set.of(roles)));
        return new AgentMcpController(runtimeContextService, new ModelHolder(compile(modelJson)), executor, mapper,
                new McpUiResources(), new PublicBaseUrl("https://shop.example"));
    }

    private JsonNode post(AgentMcpController controller, MockHttpServletRequest request, String body) {
        ResponseEntity<?> response = controller.handle(request, body);
        assertEquals(200, response.getStatusCode().value(), "JSON-RPC answers ride on HTTP 200");
        return mapper.valueToTree(response.getBody());
    }

    private static MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/mcp");
        request.setServerName("shop.example");
        return request;
    }

    @Test
    void initializeNegotiatesTheProtocolAndCarriesTheAssistantInstructions() throws Exception {
        AgentMcpController controller = controller(MODEL);

        JsonNode known = post(controller, request(),
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\"}}");
        assertEquals("2025-03-26", known.at("/result/protocolVersion").asText(), "a supported version is echoed");
        assertEquals("mcp.demo", known.at("/result/serverInfo/name").asText());
        assertEquals("Answer briefly.", known.at("/result/instructions").asText());
        assertFalse(known.at("/result/capabilities/tools/listChanged").asBoolean());

        JsonNode unknown = post(controller, request(),
                "{\"jsonrpc\":\"2.0\",\"id\":\"a\",\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"1999-01-01\"}}");
        assertEquals("2025-06-18", unknown.at("/result/protocolVersion").asText(), "otherwise the latest is offered");
        assertEquals("a", unknown.path("id").asText(), "a string id round-trips");

        JsonNode ping = post(controller, request(), "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}");
        assertTrue(ping.path("result").isObject());
    }

    @Test
    void theToolListIsFilteredByTheCallersOwnRoles() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}";

        List<String> customer = toolNames(post(controller(MODEL, "Customer"), request(), body));
        assertTrue(customer.stream().anyMatch(name -> name.startsWith("list_") && name.contains("Pigment")), customer.toString());
        assertTrue(customer.stream().noneMatch(name -> name.contains("Stock")), "StockEntry is Staff-only: " + customer);

        List<String> staff = toolNames(post(controller(MODEL, "staff"), request(), body));
        assertTrue(staff.stream().anyMatch(name -> name.startsWith("update_") && name.contains("Stock")),
                "role match is case-insensitive: " + staff);
        JsonNode first = post(controller(MODEL, "Staff"), request(), body).at("/result/tools/0");
        assertTrue(first.path("inputSchema").isObject());
        assertFalse(first.path("description").asText().isBlank());
    }

    @Test
    @SuppressWarnings("unchecked")
    void aToolCallForwardsTheCallersOwnCredentialsAndReportsTheOutcome() throws Exception {
        AgentMcpController controller = controller(MODEL, "Staff");
        String tool = toolNames(post(controller, request(), "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")).get(0);
        when(executor.execute(any(), any(), any()))
                .thenReturn(new AgentApiExecutor.Outcome(200, "{\"rows\":[]}"))
                .thenReturn(new AgentApiExecutor.Outcome(403, null));
        ArgumentCaptor<AgentApiExecutor.Credentials> credentials = ArgumentCaptor.forClass(AgentApiExecutor.Credentials.class);
        ArgumentCaptor<Map<String, Object>> arguments = ArgumentCaptor.forClass(Map.class);

        MockHttpServletRequest bearer = request();
        bearer.addHeader("Authorization", "Bearer user-jwt");
        JsonNode ok = post(controller, bearer, "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + tool + "\",\"arguments\":{\"limit\":5}}}");
        assertEquals("{\"rows\":[]}", ok.at("/result/content/0/text").asText());
        assertFalse(ok.at("/result/isError").asBoolean());

        MockHttpServletRequest apiKey = request();
        apiKey.addHeader("X-Api-Key", "key-123");
        JsonNode denied = post(controller, apiKey, "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + tool + "\"}}");
        assertTrue(denied.at("/result/isError").asBoolean(), "a non-2xx loopback answer is a tool error, not a crash");
        assertEquals("", denied.at("/result/content/0/text").asText());

        verify(executor, Mockito.times(2)).execute(any(), arguments.capture(), credentials.capture());
        List<AgentApiExecutor.Credentials> sent = new ArrayList<>(credentials.getAllValues());
        assertEquals(new AgentApiExecutor.Credentials("Authorization", "Bearer user-jwt", "mcp"), sent.get(0));
        assertEquals(new AgentApiExecutor.Credentials("X-Api-Key", "key-123", "mcp"), sent.get(1));
        assertEquals(5, arguments.getAllValues().get(0).get("limit"));
        assertTrue(arguments.getAllValues().get(1).isEmpty());

        when(executor.execute(any(), any(), any())).thenReturn(new AgentApiExecutor.Outcome(200, "{}"));
        post(controller, request(), "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\"}}");
        verify(executor, Mockito.times(3)).execute(any(), any(), credentials.capture());
        AgentApiExecutor.Credentials none = credentials.getValue();
        assertNull(none.headerName(), "no credentials in means none forwarded -- never a server-side identity");
    }

    /** SURF-4 (WP-04): a JSON object body is also handed over as {@code structuredContent}. */
    @Test
    void aJsonObjectBodyIsAlsoStructuredContentAndTheTextIsUnchanged() throws Exception {
        JsonNode result = callWith(new AgentApiExecutor.Outcome(200, "{\"id\":\"1\",\"name\":\"Red\"}"));

        assertEquals("{\"id\":\"1\",\"name\":\"Red\"}", result.at("/content/0/text").asText(), "the text block is unchanged");
        assertTrue(result.path("structuredContent").isObject(), result.toString());
        assertEquals("1", result.at("/structuredContent/id").asText());
        assertEquals("Red", result.at("/structuredContent/name").asText());
        assertFalse(result.path("isError").asBoolean());
    }

    /** SURF-4: an array body is wrapped as {@code {"items": [...]}} because structuredContent must be an object. */
    @Test
    void aJsonArrayBodyIsWrappedAsItems() throws Exception {
        JsonNode result = callWith(new AgentApiExecutor.Outcome(200, "[{\"id\":\"1\"}]"));

        assertEquals("[{\"id\":\"1\"}]", result.at("/content/0/text").asText());
        assertTrue(result.at("/structuredContent/items").isArray(), result.toString());
        assertEquals(1, result.at("/structuredContent/items").size());
        assertEquals("1", result.at("/structuredContent/items/0/id").asText());
    }

    /** SURF-4: anything that is not a JSON object or array carries no structuredContent key at all. */
    @Test
    void aBodyThatIsNotAnObjectOrArrayHasNoStructuredContentKey() throws Exception {
        for (AgentApiExecutor.Outcome outcome : List.of(
                new AgentApiExecutor.Outcome(200, "not json"),
                new AgentApiExecutor.Outcome(204, ""),
                new AgentApiExecutor.Outcome(200, "42"),
                new AgentApiExecutor.Outcome(200, null))) {
            JsonNode result = callWith(outcome);
            assertFalse(result.has("structuredContent"), "no structuredContent for body '" + outcome.body() + "': " + result);
            assertTrue(result.has("content"), result.toString());
        }
    }

    /** SURF-4: a failing call is still isError:true, and its JSON error body is structured too. */
    @Test
    void anErrorOutcomeKeepsIsErrorAndStillCarriesStructuredContent() throws Exception {
        JsonNode result = callWith(new AgentApiExecutor.Outcome(409, "{\"error\":\"TASK_NOT_OPEN\"}"));

        assertTrue(result.path("isError").asBoolean(), result.toString());
        assertEquals("TASK_NOT_OPEN", result.at("/structuredContent/error").asText());
        assertEquals("{\"error\":\"TASK_NOT_OPEN\"}", result.at("/content/0/text").asText());
    }

    /** SURF-4: the result keys keep the order content, structuredContent, isError. */
    @Test
    void theResultKeysAreContentThenStructuredContentThenIsError() throws Exception {
        JsonNode result = callWith(new AgentApiExecutor.Outcome(200, "{\"a\":1}"));

        List<String> keys = new ArrayList<>();
        result.fieldNames().forEachRemaining(keys::add);
        assertEquals(List.of("content", "structuredContent", "isError"), keys);
    }

    private JsonNode callWith(AgentApiExecutor.Outcome outcome) throws Exception {
        AgentMcpController controller = controller(MODEL, "Staff");
        String tool = toolNames(post(controller, request(), "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")).get(0);
        when(executor.execute(any(), any(), any())).thenReturn(outcome);
        return post(controller, request(), "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + tool + "\"}}").path("result");
    }

    @Test
    void refusalsAndProtocolErrors() throws Exception {
        AgentMcpController controller = controller(MODEL, "Customer");

        assertEquals(405, controller.noStream().getStatusCode().value(), "no server-initiated SSE stream");

        JsonNode unknownTool = post(controller, request(),
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"update_StockEntry\"}}");
        assertEquals(-32602, unknownTool.at("/error/code").asInt(), "a tool this caller is not offered is unknown");
        verify(executor, never()).execute(any(), any(), any());

        assertEquals(-32601, post(controller, request(), "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"resources/list\"}")
                .at("/error/code").asInt());
        assertEquals(-32700, post(controller, request(), "{not json").at("/error/code").asInt());
        assertEquals(-32600, post(controller, request(), "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}]")
                .at("/error/code").asInt());
        assertEquals(202, controller.handle(request(), "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")
                .getStatusCode().value(), "a notification (no id) is accepted with no body");

        MockHttpServletRequest local = request();
        local.addHeader("Origin", "http://localhost:3000");
        assertEquals(200, controller.handle(local, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}").getStatusCode().value());
        MockHttpServletRequest sameHost = request();
        sameHost.addHeader("Origin", "https://shop.example");
        assertEquals(200, controller.handle(sameHost, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ping\"}").getStatusCode().value());
        MockHttpServletRequest foreign = request();
        foreign.addHeader("Origin", "https://evil.example");
        assertEquals(403, controller.handle(foreign, "{}").getStatusCode().value(), "DNS-rebinding guard");
        // B38: a rebound name sends itself as Host too, so the Host header never vouches for an Origin.
        MockHttpServletRequest rebound = request();
        rebound.setServerName("evil.example");
        rebound.addHeader("Origin", "https://evil.example");
        assertEquals(403, controller.handle(rebound, "{}").getStatusCode().value());
        MockHttpServletRequest garbage = request();
        garbage.addHeader("Origin", "http://bad host");
        assertEquals(403, controller.handle(garbage, "{}").getStatusCode().value());

        String disabled = MODEL.replace("\"mcp\": { \"enabled\": true }", "\"mcp\": { \"enabled\": false }");
        assertEquals(404, controller(disabled).handle(request(), "{}").getStatusCode().value(),
                "an app whose model does not enable MCP has no MCP endpoint at all");
    }

    // ---- SURF-5 / SURF-6 / SURF-10: dashboard + task tools, MCP Apps ------------------------------------------

    private static final String SURFACES_MODEL = """
            {
              "namespace": "mcp.surfaces",
              "dslVersion": "3.0.0",
              "version": "1.0",
              "agentAccess": {
                "assistant": { "name": "Dispatch Assistant", "instructions": "Answer briefly."%s },
                "channels": { "mcp": { "enabled": true%s } },
                "expose": [
                  { "dashboard": "dispatch-board", "roles": ["Dispatcher"] },
                  { "tasks": true, "roles": ["Dispatcher"] },
                  { "concept": "Ride", "operations": ["list"] }
                ]
              },
              "concepts": [
                { "name": "Ride", "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true },
                  { "name": "status", "type": "string" } ] }
              ],
              "screens": [
                { "name": "dispatch-board", "title": "Today", "kind": "dashboard", "widgets": [
                    { "kind": "tile", "title": "Waiting for a driver", "value": "count('Ride', status == 'REQUESTED')" } ] }
              ]
            }
            """;

    private static String surfaces(boolean apps, String language) {
        return SURFACES_MODEL.formatted(language == null ? "" : ", \"language\": \"" + language + "\"",
                apps ? ", \"apps\": { \"enabled\": true }" : "");
    }

    private static final String APPS_ASKED = "\"" + McpUiResources.TASK_CARD + "\"";

    private JsonNode rpc(AgentMcpController controller, MockHttpServletRequest request, String method, String params)
            throws Exception {
        return post(controller, request, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\""
                + (params == null ? "" : ",\"params\":" + params) + "}");
    }

    /** SURF-5/6: the dashboard tool and the three task tools are offered to the role, and only to it. */
    @Test
    void theDashboardAndTaskToolsAreListedForTheRoleAndNotWithoutIt() throws Exception {
        List<String> dispatcher = toolNames(rpc(controller(surfaces(false, null), "Dispatcher"), request(), "tools/list", null));
        assertTrue(dispatcher.containsAll(List.of("get_dashboard_dispatch_board", "list_my_tasks", "get_task", "complete_task")),
                dispatcher.toString());
        assertTrue(dispatcher.stream().anyMatch(name -> name.startsWith("list_") && name.contains("Ride")), dispatcher.toString());

        List<String> rider = toolNames(rpc(controller(surfaces(false, null), "Rider"), request(), "tools/list", null));
        assertTrue(rider.stream().noneMatch(name -> name.startsWith("get_dashboard_") || name.endsWith("_task")
                || name.equals("list_my_tasks")), "both exposures are Dispatcher-only: " + rider);
        assertTrue(rider.stream().anyMatch(name -> name.contains("Ride")), "the open concept stays: " + rider);
    }

    /** SURF-6: complete_task forwards the caller's OWN credential and the arguments untouched. */
    @Test
    @SuppressWarnings("unchecked")
    void completeTaskForwardsTheCallersCredentialAndArguments() throws Exception {
        AgentMcpController controller = controller(surfaces(false, null), "Dispatcher");
        when(executor.execute(any(), any(), any()))
                .thenReturn(new AgentApiExecutor.Outcome(200, "{\"outcome\":\"APPROVED\",\"eventId\":\"e1\",\"executionStatus\":\"RUNNING\"}"));
        ArgumentCaptor<AgentToolCatalog.AgentTool> tool = ArgumentCaptor.forClass(AgentToolCatalog.AgentTool.class);
        ArgumentCaptor<Map<String, Object>> arguments = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<AgentApiExecutor.Credentials> credentials = ArgumentCaptor.forClass(AgentApiExecutor.Credentials.class);

        MockHttpServletRequest bearer = request();
        bearer.addHeader("Authorization", "Bearer dispatcher-jwt");
        JsonNode answer = rpc(controller, bearer, "tools/call", "{\"name\":\"complete_task\",\"arguments\":{"
                + "\"executionId\":\"8f1c\",\"stepName\":\"approve\",\"outcome\":\"APPROVED\",\"values\":{\"note\":\"ok\"}}}");

        verify(executor).execute(tool.capture(), arguments.capture(), credentials.capture());
        assertEquals("complete_task", tool.getValue().name());
        assertEquals(AgentToolCatalog.Kind.TASKS, tool.getValue().kind());
        assertTrue(tool.getValue().write(), "complete_task changes data");
        assertEquals(new AgentApiExecutor.Credentials("Authorization", "Bearer dispatcher-jwt", "mcp"), credentials.getValue());
        assertEquals("8f1c", arguments.getValue().get("executionId"));
        assertEquals("approve", arguments.getValue().get("stepName"));
        assertEquals("APPROVED", arguments.getValue().get("outcome"));
        assertEquals(Map.of("note", "ok"), arguments.getValue().get("values"));
        assertFalse(answer.at("/result/isError").asBoolean());
        assertEquals("APPROVED", answer.at("/result/structuredContent/outcome").asText());
    }

    /** SURF-5: the dashboard tool's feed object is also its structuredContent. */
    @Test
    void theDashboardFeedComesBackAsStructuredContent() throws Exception {
        AgentMcpController controller = controller(surfaces(false, null), "Dispatcher");
        when(executor.execute(any(), any(), any())).thenReturn(new AgentApiExecutor.Outcome(200,
                "{\"schema\":\"npdev-widget-feed.v1\",\"tiles\":[{\"key\":\"w0\",\"title\":\"Waiting\",\"value\":3}]}"));

        JsonNode result = rpc(controller, request(), "tools/call", "{\"name\":\"get_dashboard_dispatch_board\"}").path("result");

        assertEquals("npdev-widget-feed.v1", result.at("/structuredContent/schema").asText());
        assertEquals(3, result.at("/structuredContent/tiles/0/value").asInt());
    }

    /** SURF-10: with apps on, initialize advertises resources and the ui extension; with apps off it does not. */
    @Test
    void initializeAdvertisesResourcesAndTheUiExtensionOnlyWhenAppsAreOn() throws Exception {
        JsonNode on = rpc(controller(surfaces(true, null), "Dispatcher"), request(), "initialize", "{}").at("/result/capabilities");
        assertFalse(on.at("/tools/listChanged").asBoolean());
        assertTrue(on.at("/resources").isObject(), on.toString());
        assertFalse(on.at("/resources/listChanged").asBoolean());
        assertTrue(on.at("/extensions").has("io.modelcontextprotocol/ui"), on.toString());
        assertTrue(on.at("/extensions").get("io.modelcontextprotocol/ui").isObject());

        JsonNode off = rpc(controller(surfaces(false, null), "Dispatcher"), request(), "initialize", "{}").at("/result/capabilities");
        assertTrue(off.has("tools"));
        assertFalse(off.has("resources"), "no resources capability without apps: " + off);
        assertFalse(off.has("extensions"), "no ui extension without apps: " + off);

        JsonNode plain = rpc(controller(MODEL), request(), "initialize", "{}").at("/result/capabilities");
        assertFalse(plain.has("resources"), plain.toString());
        assertFalse(plain.has("extensions"), plain.toString());
    }

    /** SURF-10: _meta.ui.resourceUri sits on the task-reading and dashboard tools only. */
    @Test
    void theToolListCarriesTheViewUriOnTheRightToolsOnly() throws Exception {
        JsonNode tools = rpc(controller(surfaces(true, null), "Dispatcher"), request(), "tools/list", null).at("/result/tools");
        Map<String, String> uriByTool = new java.util.LinkedHashMap<>();
        tools.forEach(tool -> uriByTool.put(tool.path("name").asText(), tool.at("/_meta/ui/resourceUri").asText(null)));

        assertEquals(McpUiResources.TASK_CARD, uriByTool.get("list_my_tasks"));
        assertEquals(McpUiResources.TASK_CARD, uriByTool.get("get_task"));
        assertEquals(McpUiResources.DASHBOARD_CARD, uriByTool.get("get_dashboard_dispatch_board"));
        assertNull(uriByTool.get("complete_task"), "complete_task has no view of its own: " + uriByTool);
        uriByTool.forEach((name, uri) -> {
            if (name.contains("Ride")) {
                assertNull(uri, "a plain concept tool has no view: " + name);
            }
        });
        tools.forEach(tool -> {
            if (tool.path("name").asText().equals("complete_task")) {
                assertFalse(tool.has("_meta"), tool.toString());
            }
        });

        JsonNode withoutApps = rpc(controller(surfaces(false, null), "Dispatcher"), request(), "tools/list", null).at("/result/tools");
        withoutApps.forEach(tool -> assertFalse(tool.has("_meta"), "no _meta without apps: " + tool));
    }

    /** SURF-10: resources/list names both views with the mcp-app mime type. */
    @Test
    void resourcesListNamesBothViews() throws Exception {
        JsonNode resources = rpc(controller(surfaces(true, null), "Dispatcher"), request(), "resources/list", null).at("/result/resources");

        assertEquals(2, resources.size(), resources.toString());
        assertEquals(McpUiResources.TASK_CARD, resources.get(0).path("uri").asText());
        assertEquals(McpUiResources.DASHBOARD_CARD, resources.get(1).path("uri").asText());
        resources.forEach(resource -> {
            assertEquals("text/html;profile=mcp-app", resource.path("mimeType").asText());
            assertFalse(resource.path("name").asText().isBlank(), resource.toString());
        });
    }

    /** SURF-10: resources/read returns one content item; the i18n placeholder is gone; English by default. */
    @Test
    void resourcesReadReturnsTheViewWithItsStringsInlined() throws Exception {
        AgentMcpController controller = controller(surfaces(true, null), "Dispatcher");
        for (String uri : List.of(McpUiResources.TASK_CARD, McpUiResources.DASHBOARD_CARD)) {
            JsonNode contents = rpc(controller, request(), "resources/read", "{\"uri\":\"" + uri + "\"}").at("/result/contents");
            assertEquals(1, contents.size(), contents.toString());
            JsonNode content = contents.get(0);
            assertEquals(uri, content.path("uri").asText());
            assertEquals("text/html;profile=mcp-app", content.path("mimeType").asText());
            assertTrue(content.path("text").asText().contains("<"), "the text is the HTML view");
            assertFalse(content.path("text").asText().contains("__NPDEV_I18N__"), uri + " still has the placeholder");
            assertTrue(content.path("text").asText().contains("mcpapps.common.loading"), uri + " has no catalogue");
            assertFalse(content.path("text").asText().contains("Carregando"), "English by default");
            assertTrue(content.at("/_meta/ui/prefersBorder").asBoolean());
        }
    }

    /** SURF-10 / REG-349: Portuguese when the model's assistant.language says so, or the caller's Accept-Language does. */
    @Test
    void resourcesReadIsPortugueseWhenTheModelOrTheCallerAsksForIt() throws Exception {
        String readTask = "{\"uri\":\"" + McpUiResources.TASK_CARD + "\"}";

        JsonNode byModel = rpc(controller(surfaces(true, "pt-BR"), "Dispatcher"), request(), "resources/read", readTask);
        assertTrue(byModel.at("/result/contents/0/text").asText().contains("Nenhuma tarefa aberta. Você está em dia."),
                "assistant.language pt-BR");

        MockHttpServletRequest portuguese = request();
        portuguese.addHeader("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.5");
        JsonNode byHeader = rpc(controller(surfaces(true, null), "Dispatcher"), portuguese, "resources/read", readTask);
        assertTrue(byHeader.at("/result/contents/0/text").asText().contains("Nenhuma tarefa aberta. Você está em dia."),
                "Accept-Language pt");
        assertTrue(byHeader.at("/result/contents/0/text").asText().contains("\"mcpapps.task.listTitle\": \"Suas tarefas ({count})\""),
                "the pt catalogue is the one inlined (the view's own English fallbacks stay underneath it)");
    }

    /** SURF-10: an unknown uri is the MCP resource-not-found error, never a crash or an empty answer. */
    @Test
    void anUnknownResourceUriIsResourceNotFound() throws Exception {
        AgentMcpController controller = controller(surfaces(true, null), "Dispatcher");

        JsonNode unknown = rpc(controller, request(), "resources/read", "{\"uri\":\"ui://npdev/nope\"}");
        assertEquals(-32002, unknown.at("/error/code").asInt(), unknown.toString());
        assertEquals("Resource not found: ui://npdev/nope", unknown.at("/error/message").asText());

        JsonNode missing = rpc(controller, request(), "resources/read", "{}");
        assertEquals(-32002, missing.at("/error/code").asInt(), "no uri at all is also not found: " + missing);
    }

    /** SURF-10: with apps off (or never declared) both resource methods are plain "method not found". */
    @Test
    void resourceMethodsAreRefusedWhenAppsAreOff() throws Exception {
        for (String model : List.of(surfaces(false, null), MODEL)) {
            AgentMcpController controller = controller(model, "Dispatcher");
            assertEquals(-32601, rpc(controller, request(), "resources/list", null).at("/error/code").asInt());
            assertEquals(-32601, rpc(controller, request(), "resources/read", "{\"uri\":" + APPS_ASKED + "}")
                    .at("/error/code").asInt());
        }
    }

    // ---- tool annotations (title + read/write hints) ----------------------------------------------------------

    /** tools/list: every tool repeats its title in annotations; readers are readOnly, the one writer here is not. */
    @Test
    void everyListedToolCarriesItsTitleAndTheReadOrWriteHints() throws Exception {
        JsonNode tools = rpc(controller(MODEL, "Staff"), request(), "tools/list", null).at("/result/tools");
        assertTrue(tools.size() >= 4, tools.toString());
        Map<String, JsonNode> byName = new java.util.LinkedHashMap<>();
        tools.forEach(tool -> byName.put(tool.path("name").asText(), tool));

        tools.forEach(tool -> assertEquals(tool.path("title").asText(), tool.at("/annotations/title").asText(), tool.toString()));
        for (String reader : List.of("list_Pigment", "get_Pigment", "list_StockEntry")) {
            JsonNode annotations = byName.get(reader).path("annotations");
            assertTrue(annotations.path("readOnlyHint").asBoolean(), reader);
            assertFalse(annotations.path("openWorldHint").asBoolean(true), reader + ": a data tool never reaches outside the app");
            assertFalse(annotations.has("destructiveHint"), reader + ": meaningless for a reader, so not sent");
            assertFalse(annotations.has("idempotentHint"), reader);
        }
        JsonNode update = byName.get("update_StockEntry").path("annotations");
        assertTrue(update.has("readOnlyHint") && !update.get("readOnlyHint").asBoolean(), update.toString());
        assertTrue(update.path("destructiveHint").asBoolean(), "an update overwrites existing values");
        assertTrue(update.path("idempotentHint").asBoolean(), "the same update again leaves the same data");
        assertFalse(update.path("openWorldHint").asBoolean(true));
    }

    /** The catalog's own {@code write} flag and the annotation never disagree, for every tool of a richer model. */
    @Test
    void readOnlyHintIsExactlyTheCatalogsNotWrite() throws Exception {
        for (String model : List.of(MODEL, surfaces(false, null), surfaces(true, null))) {
            Map<String, Boolean> writes = new java.util.LinkedHashMap<>();
            AgentToolCatalog.toolsFor(compile(model), Set.of("Staff", "Dispatcher"))
                    .forEach(tool -> writes.put(tool.name(), tool.write()));
            JsonNode tools = rpc(controller(model, "Staff", "Dispatcher"), request(), "tools/list", null).at("/result/tools");

            assertEquals(writes.size(), tools.size(), "the list and the catalog offer the same tools");
            tools.forEach(tool -> {
                String name = tool.path("name").asText();
                assertEquals(!writes.get(name), tool.at("/annotations/readOnlyHint").asBoolean(), name);
            });
        }
        JsonNode tools = rpc(controller(surfaces(false, null), "Dispatcher"), request(), "tools/list", null).at("/result/tools");
        Map<String, JsonNode> byName = new java.util.LinkedHashMap<>();
        tools.forEach(tool -> byName.put(tool.path("name").asText(), tool.path("annotations")));
        for (String reader : List.of("get_dashboard_dispatch_board", "list_my_tasks", "get_task")) {
            assertTrue(byName.get(reader).path("readOnlyHint").asBoolean(), reader);
        }
        JsonNode complete = byName.get("complete_task");
        assertFalse(complete.path("readOnlyHint").asBoolean(true));
        assertTrue(complete.path("destructiveHint").asBoolean());
        assertFalse(complete.path("idempotentHint").asBoolean(true));
        assertTrue(complete.path("openWorldHint").asBoolean(), "completing a task resumes a flow, which may call outside");
    }

    private static AgentToolCatalog.AgentTool syntheticTool(AgentToolCatalog.Kind kind, String operation, boolean write) {
        return new AgentToolCatalog.AgentTool("t", "Title", "d", Map.of("type", "object"), kind, "C", "r", operation,
                kind == AgentToolCatalog.Kind.FLOW ? "F" : null, write, false, List.of());
    }

    /** Every operation the catalog can produce, mapped by {@code annotationsFor} alone. */
    @Test
    void annotationsForMapsEveryOperationTheCatalogProduces() {
        Map<String, Object> reader = Map.of("title", "Title", "readOnlyHint", true, "openWorldHint", false);
        assertEquals(reader, AgentMcpController.annotationsFor(syntheticTool(AgentToolCatalog.Kind.CONCEPT, "list", false)));
        assertEquals(reader, AgentMcpController.annotationsFor(syntheticTool(AgentToolCatalog.Kind.CONCEPT, "get", false)));
        assertEquals(reader, AgentMcpController.annotationsFor(syntheticTool(AgentToolCatalog.Kind.AGGREGATE, "get", false)));
        assertEquals(reader, AgentMcpController.annotationsFor(syntheticTool(AgentToolCatalog.Kind.DASHBOARD, "get", false)));
        assertEquals(reader, AgentMcpController.annotationsFor(syntheticTool(AgentToolCatalog.Kind.TASKS, "list", false)));

        assertEquals(writer(false, false, false),
                AgentMcpController.annotationsFor(syntheticTool(AgentToolCatalog.Kind.CONCEPT, "create", true)));
        assertEquals(writer(true, true, false),
                AgentMcpController.annotationsFor(syntheticTool(AgentToolCatalog.Kind.CONCEPT, "update", true)));
        assertEquals(writer(true, true, false),
                AgentMcpController.annotationsFor(syntheticTool(AgentToolCatalog.Kind.CONCEPT, "delete", true)));
        assertEquals(writer(true, false, false),
                AgentMcpController.annotationsFor(syntheticTool(AgentToolCatalog.Kind.AGGREGATE, "save", true)));
        assertEquals(writer(true, false, true),
                AgentMcpController.annotationsFor(syntheticTool(AgentToolCatalog.Kind.FLOW, "run", true)));
        assertEquals(writer(true, false, true),
                AgentMcpController.annotationsFor(syntheticTool(AgentToolCatalog.Kind.TASKS, "complete", true)));
    }

    private static Map<String, Object> writer(boolean destructive, boolean idempotent, boolean openWorld) {
        return Map.of("title", "Title", "readOnlyHint", false, "destructiveHint", destructive,
                "idempotentHint", idempotent, "openWorldHint", openWorld);
    }

    private static List<String> toolNames(JsonNode response) {
        List<String> names = new ArrayList<>();
        response.at("/result/tools").forEach(tool -> names.add(tool.path("name").asText()));
        return names;
    }

    private static CompiledModel compile(String json) throws Exception {
        Path modelPath = Files.createTempFile("npdev-mcp-controller-", ".json");
        Files.writeString(modelPath, json);
        return new ModelCompiler().compile(new JsonModelParser().parse(modelPath));
    }
}
