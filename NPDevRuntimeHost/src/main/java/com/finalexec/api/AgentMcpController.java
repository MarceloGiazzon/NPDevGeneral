package com.finalexec.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.agent.AgentApiExecutor;
import com.finalexec.agent.AgentToolCatalog;
import com.finalexec.agent.McpUiResources;
import com.finalexec.config.ModelHolder;
import com.finalexec.oauth.PublicBaseUrl;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * AGENT-1 (A5): a standard MCP endpoint (Streamable HTTP, protocol version {@code 2025-06-18}) at
 * {@code /api/mcp}, so Claude Code / Claude Desktop / any MCP client can use this app's data as
 * tools -- as the caller's own user. Stateless (no {@code Mcp-Session-Id}), one JSON response per
 * request (no server-initiated SSE stream). Auth is the app's normal
 * {@code Authorization: Bearer <jwt>} / {@code X-Api-Key}, enforced the same way every other
 * {@code /api/*} route already is; this controller forwards those same credentials to the loopback
 * call, so an MCP caller can never do more than that user could do in the web UI. See
 * {@code helpers/agent/wire-formats.md} section 2 for the exact wire shapes this implements.
 */
@RestController
@RequestMapping("/api/mcp")
public class AgentMcpController {

    private static final Set<String> SUPPORTED_VERSIONS = Set.of("2025-06-18", "2025-03-26", "2024-11-05");
    private static final String LATEST = "2025-06-18";

    private final RuntimeContextService runtimeContextService;
    private final ModelHolder modelHolder;
    private final AgentApiExecutor executor;
    private final ObjectMapper mapper;
    private final McpUiResources uiResources;
    private final PublicBaseUrl publicBaseUrl;

    public AgentMcpController(RuntimeContextService runtimeContextService, ModelHolder modelHolder,
            AgentApiExecutor executor, ObjectMapper mapper, McpUiResources uiResources, PublicBaseUrl publicBaseUrl) {
        this.publicBaseUrl = publicBaseUrl;
        this.runtimeContextService = runtimeContextService;
        this.modelHolder = modelHolder;
        this.executor = executor;
        this.mapper = mapper;
        this.uiResources = uiResources;
    }

    @GetMapping
    public ResponseEntity<Void> noStream() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).build();
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> handle(HttpServletRequest request, @RequestBody String rawBody) {
        if (!mcpEnabled()) {
            return ResponseEntity.notFound().build();
        }
        if (!originAllowed(request)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        ExecutionContext context = runtimeContextService.currentContext(request);

        JsonNode message;
        try {
            message = mapper.readTree(rawBody);
        } catch (Exception parse) {
            return ResponseEntity.ok(error(null, -32700, "Parse error"));
        }
        if (message.isArray()) {
            return ResponseEntity.ok(error(null, -32600, "Batching is not supported"));
        }
        if (!message.has("id") || message.get("id").isNull()) {
            return ResponseEntity.accepted().build();
        }
        JsonNode id = message.get("id");
        String method = message.path("method").asText("");
        JsonNode params = message.path("params");
        return ResponseEntity.ok(switch (method) {
            case "initialize" -> result(id, initialize(params));
            case "ping" -> result(id, Map.of());
            case "tools/list" -> result(id, Map.of("tools", toolList(context)));
            case "tools/call" -> callTool(id, params, context, request);
            case "resources/list" -> appsEnabled() ? result(id, Map.of("resources", uiResources.list()))
                    : error(id, -32601, "Method not found: " + method);
            case "resources/read" -> appsEnabled() ? readResource(id, params, request)
                    : error(id, -32601, "Method not found: " + method);
            default -> error(id, -32601, "Method not found: " + method);
        });
    }

    private Map<String, Object> initialize(JsonNode params) {
        String asked = params.path("protocolVersion").asText(LATEST);
        var model = modelHolder.get();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("protocolVersion", SUPPORTED_VERSIONS.contains(asked) ? asked : LATEST);
        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("tools", Map.of("listChanged", false));
        if (appsEnabled()) {
            // SURF-10: MCP Apps -- the two ui:// views this app serves, and the extension id clients look for.
            capabilities.put("resources", Map.of("listChanged", false));
            capabilities.put("extensions", Map.of("io.modelcontextprotocol/ui", Map.of()));
        }
        out.put("capabilities", capabilities);
        out.put("serverInfo", Map.of("name", model.getNamespace(), "version", String.valueOf(model.getVersion())));
        var access = model.getAgentAccess();
        if (access != null && access.getAssistant() != null && access.getAssistant().getInstructions() != null) {
            out.put("instructions", access.getAssistant().getInstructions());
        }
        return out;
    }

    private List<Map<String, Object>> toolList(ExecutionContext context) {
        boolean apps = appsEnabled();
        return AgentToolCatalog.toolsFor(modelHolder.get(), context.roles()).stream()
                .map(tool -> {
                    Map<String, Object> t = new LinkedHashMap<>();
                    t.put("name", tool.name());
                    t.put("title", tool.title());
                    t.put("description", tool.description());
                    t.put("inputSchema", tool.inputSchema());
                    t.put("annotations", annotationsFor(tool));
                    if (apps) {
                        // SURF-10: the view that renders this tool's result; null (no _meta) for tools without one.
                        String uri = McpUiResources.resourceUriFor(tool);
                        if (uri != null) {
                            t.put("_meta", Map.of("ui", Map.of("resourceUri", uri)));
                        }
                    }
                    return t;
                }).toList();
    }

    /**
     * MCP tool {@code annotations}: what a client (the claude.ai connector, Claude Code's plan mode) needs to know
     * before it calls a tool. The catalog already keeps readers and writers apart -- {@code list_}, {@code get_},
     * the dashboard and {@code list_my_tasks}/{@code get_task} never write; {@code create_}, {@code update_},
     * {@code delete_}, {@code save_}, {@code run_} and {@code complete_task} always do -- so this only mirrors
     * {@link AgentToolCatalog.AgentTool#write()}; no tool both reads and writes. {@code title} repeats the
     * top-level title, where older clients and the connector checklist look for it.
     *
     * <ul>
     *   <li>reader: {@code readOnlyHint} true, {@code openWorldHint} false (it only reads this app's own data);</li>
     *   <li>writer: {@code readOnlyHint} false; {@code destructiveHint} true unless the tool only ever adds
     *       ({@code create}); {@code idempotentHint} true for {@code update} and {@code delete} (the same call
     *       again leaves the same data); {@code save} replaces whole lists and, without an id, adds a new root
     *       each time, {@code run} and {@code complete} start model-defined process steps, so none of those
     *       is idempotent;</li>
     *   <li>{@code openWorldHint} is true only for {@code run_} (a flow) and {@code complete_task}: a flow step may
     *       call outside the app (mail, a webhook, an AI adapter); plain data tools never do.</li>
     * </ul>
     * Hints are advisory -- the loopback call still runs as the caller, and the app's own access rules decide.
     */
    static Map<String, Object> annotationsFor(AgentToolCatalog.AgentTool tool) {
        Map<String, Object> hints = new LinkedHashMap<>();
        hints.put("title", tool.title());
        if (!tool.write()) {
            hints.put("readOnlyHint", true);
            hints.put("openWorldHint", false);
            return hints;
        }
        String operation = tool.operation() == null ? "" : tool.operation();
        hints.put("readOnlyHint", false);
        hints.put("destructiveHint", !"create".equals(operation));
        hints.put("idempotentHint", "update".equals(operation) || "delete".equals(operation));
        hints.put("openWorldHint",
                tool.kind() == AgentToolCatalog.Kind.FLOW || "complete".equals(operation));
        return hints;
    }

    /** SURF-10: {@code resources/read} for one of the app's own {@code ui://npdev/*} views, in the model's language
     *  (assistant.language), else the caller's Accept-Language, else English. */
    private Map<String, Object> readResource(JsonNode id, JsonNode params, HttpServletRequest request) {
        String uri = params.path("uri").asText("");
        String language = McpUiResources.languageFor(modelHolder.get(), request.getHeader("Accept-Language"));
        return uiResources.read(uri, language)
                .<Map<String, Object>>map(content -> result(id, Map.of("contents", List.of(content))))
                .orElseGet(() -> error(id, -32002, "Resource not found: " + uri));
    }

    private Map<String, Object> callTool(
            JsonNode id, JsonNode params, ExecutionContext context, HttpServletRequest request) {
        String name = params.path("name").asText("");
        List<AgentToolCatalog.AgentTool> tools = AgentToolCatalog.toolsFor(modelHolder.get(), context.roles());
        var tool = AgentToolCatalog.find(tools, name);
        if (tool.isEmpty()) {
            return error(id, -32602, "Unknown tool: " + name);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> args = params.has("arguments")
                ? mapper.convertValue(params.get("arguments"), Map.class) : Map.of();
        AgentApiExecutor.Outcome outcome = executor.execute(tool.get(), args, forwardedCredentials(request));
        Map<String, Object> body = new LinkedHashMap<>();
        String text = outcome.body() == null ? "" : outcome.body();
        body.put("content", List.of(Map.of("type", "text", "text", text)));
        structured(text).ifPresent(value -> body.put("structuredContent", value));
        body.put("isError", !outcome.ok());
        return result(id, body);
    }

    /**
     * SURF-4: the loopback body as MCP {@code structuredContent}, so an MCP Apps view or an artifact
     * page reads data without parsing the text block. A JSON object goes as it is; a JSON array is
     * wrapped as {@code {"items": [...]}} because structuredContent must be an object; anything else
     * (empty, a scalar, not JSON) has none and the key is left out. The text block is never changed.
     */
    private Optional<Object> structured(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode node = mapper.readTree(text);
            if (node != null && node.isObject()) {
                return Optional.of(mapper.convertValue(node, Map.class));
            }
            if (node != null && node.isArray()) {
                return Optional.of(Map.of("items", mapper.convertValue(node, List.class)));
            }
        } catch (Exception notJson) {
            // not JSON: no structuredContent, the text block still carries the body
        }
        return Optional.empty();
    }

    /** The MCP client's own credentials, forwarded to the loopback call -- the agent acts exactly
     *  as that user. */
    private static AgentApiExecutor.Credentials forwardedCredentials(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization != null && !authorization.isBlank()) {
            return new AgentApiExecutor.Credentials("Authorization", authorization, "mcp");
        }
        String apiKey = request.getHeader("X-Api-Key");
        if (apiKey != null && !apiKey.isBlank()) {
            return new AgentApiExecutor.Credentials("X-Api-Key", apiKey, "mcp");
        }
        return new AgentApiExecutor.Credentials(null, null, "mcp");
    }

    private boolean mcpEnabled() {
        var access = modelHolder.get().getAgentAccess();
        return access != null && access.getChannels() != null && access.getChannels().getMcp().isEnabled();
    }

    /** SURF-10: {@code channels.mcp.apps.enabled} (only meaningful while MCP itself is on). */
    private boolean appsEnabled() {
        var access = modelHolder.get().getAgentAccess();
        return access != null && access.getChannels() != null
                && access.getChannels().getMcp().isEnabled()
                && access.getChannels().getMcp().getMcpOptions().hasApps();
    }

    /**
     * MCP spec: validate Origin to stop DNS-rebinding attacks from a browser page. B38: judged against the app's
     * public address or loopback, never the request's Host header -- a rebound name sends both alike.
     */
    private boolean originAllowed(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        if (origin == null || origin.isBlank()) {
            return true;
        }
        try {
            String host = URI.create(origin).getHost();
            return host != null && (PublicBaseUrl.isLoopback(host) || publicBaseUrl.fixed()
                    .map(address -> host.equalsIgnoreCase(URI.create(address).getHost()))
                    .orElse(false));
        } catch (IllegalArgumentException bad) {
            return false;
        }
    }

    private static Map<String, Object> result(JsonNode id, Object result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("result", result);
        return out;
    }

    private static Map<String, Object> error(JsonNode id, int code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("error", Map.of("code", code, "message", message));
        return out;
    }
}
