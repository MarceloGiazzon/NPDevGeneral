package com.npdev.dsl.v1.validation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.compiled.AgentAccessNames;
import com.npdev.dsl.v1.compiled.CompiledAgentAccess;
import com.npdev.dsl.v1.compiled.CompiledAgentAccessExposure;
import com.npdev.dsl.v1.compiled.CompiledAgentAccessMcpOptions;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledModelCanonicalJson;
import com.npdev.dsl.v1.compiled.CompiledModelCanonicalJsonReader;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SURF-3: the new {@code agentAccess} keywords -- {@code channels.mcp.oauth}, {@code channels.mcp.apps},
 * {@code expose[].dashboard}, {@code expose[].tasks} and the {@code complete} operation. Parse, compile, canonical
 * JSON round trip, schema, and one test per negative fixture under {@code agent-access-surfaces/negative/}.
 */
class AgentAccessSurfacesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String NEGATIVE_DIR = "/agent-access-surfaces/negative";

    /** Every new keyword at once, on a model whose dashboard screen is valid. */
    private static final String FULL_MODEL = """
        {
          "dslVersion": "3.0.0", "namespace": "demo.surfaces", "version": "1.0",
          "concepts": [
            { "name": "WidgetOrder", "fields": [
              { "name": "id", "type": "uuid", "id": true, "required": true },
              { "name": "status", "type": "string" } ] }
          ],
          "screens": [
            { "name": "ops-dashboard", "title": "Operations today", "kind": "dashboard", "widgets": [
              { "kind": "tile", "title": "New orders", "value": "count('WidgetOrder', status == 'NEW')" },
              { "kind": "chart", "chart": "bar", "title": "By status",
                "value": { "New": "count('WidgetOrder', status == 'NEW')" } } ] }
          ],
          "agentAccess": {
            "channels": { "mcp": { "enabled": true,
              "oauth": { "enabled": true, "accessTokenMinutes": 45, "refreshTokenDays": 14,
                         "extraRedirectUris": ["https://mcp-client.example.com/oauth/callback"] },
              "apps": { "enabled": true } } },
            "expose": [
              { "concept": "WidgetOrder" },
              { "dashboard": "ops-dashboard", "roles": ["WarehouseManager"], "description": "Today's order numbers." },
              { "tasks": true, "description": "Approvals waiting for you." }
            ]
          }
        }
        """;

    private static ModelAst parse(String json) throws Exception {
        return new JsonModelParser().parse(MAPPER.readTree(json));
    }

    private static List<String> agentAccessErrors(String json) throws Exception {
        return new SemanticValidator().validate(parse(json)).stream()
                .filter(e -> e.startsWith("agentAccess")).toList();
    }

    private static JsonNode withoutMeta(Path fixture) throws Exception {
        ObjectNode root = (ObjectNode) MAPPER.readTree(Files.readString(fixture));
        root.remove("$expect");
        root.remove("$comment");
        return root;
    }

    /** File names (not absolute paths) so the test report names each fixture, not the machine it ran on. */
    private static List<String> fixtures(String prefix) throws Exception {
        Path dir = Path.of(AgentAccessSurfacesTest.class.getResource(NEGATIVE_DIR).toURI());
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString()).filter(name -> name.startsWith(prefix))
                    .sorted().collect(Collectors.toList());
        }
    }

    private static Path fixture(String fileName) throws Exception {
        return Path.of(AgentAccessSurfacesTest.class.getResource(NEGATIVE_DIR + "/" + fileName).toURI());
    }

    static Stream<String> semanticFixtures() throws Exception {
        return fixtures("V-").stream();
    }

    static Stream<String> schemaFixtures() throws Exception {
        return fixtures("S-").stream();
    }

    private static JsonSchema schema() throws Exception {
        try (InputStream in = AgentAccessSurfacesTest.class.getResourceAsStream("/schema/model.schema.json")) {
            return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(in);
        }
    }

    // ---- positive: parse + compile ----------------------------------------------------------------------------

    @Test
    void fullModelHasNoAgentAccessErrors() throws Exception {
        assertEquals(List.of(), agentAccessErrors(FULL_MODEL));
    }

    @Test
    void fullModelCompilesEveryNewField() throws Exception {
        CompiledAgentAccess access = new ModelCompiler().compile(parse(FULL_MODEL)).getAgentAccess();

        assertTrue(access.getChannels().getMcp().isEnabled());
        assertTrue(access.getChannels().getMcp().hasMcpOptions());
        CompiledAgentAccessMcpOptions options = access.getChannels().getMcp().getMcpOptions();
        assertTrue(options.isOauthEnabled());
        assertEquals(45, options.getAccessTokenMinutes());
        assertEquals(14, options.getRefreshTokenDays());
        assertEquals(List.of("https://mcp-client.example.com/oauth/callback"), options.getExtraRedirectUris());
        assertTrue(options.hasApps());
        assertFalse(access.getChannels().getTelegram().hasMcpOptions());

        CompiledAgentAccessExposure dashboard = access.getExpose().get(1);
        assertEquals("ops-dashboard", dashboard.getDashboard());
        assertFalse(dashboard.isTasks());
        assertEquals(List.of(), dashboard.getOperations());
        assertEquals(List.of("WarehouseManager"), dashboard.getRoles());
        assertNull(dashboard.getConcept());

        CompiledAgentAccessExposure tasks = access.getExpose().get(2);
        assertTrue(tasks.isTasks());
        assertNull(tasks.getDashboard());
        assertEquals(List.of("list", "get", "complete"), tasks.getOperations());

        // the pre-existing concept exposure is untouched
        assertEquals(List.of("list", "get"), access.getExpose().get(0).getOperations());
        assertFalse(access.getExpose().get(0).isTasks());
        assertNull(access.getExpose().get(0).getDashboard());
    }

    private static ObjectNode fullModelNode() throws Exception {
        return (ObjectNode) MAPPER.readTree(FULL_MODEL);
    }

    private static CompiledModel compile(JsonNode model) throws Exception {
        return new ModelCompiler().compile(new JsonModelParser().parse(model));
    }

    @Test
    void oauthDefaultsAreAppliedInOnePlace() throws Exception {
        ObjectNode model = fullModelNode();
        ((ObjectNode) model.at("/agentAccess/channels/mcp")).set("oauth", MAPPER.readTree("{ \"enabled\": true }"));
        CompiledAgentAccessMcpOptions options = compile(model)
                .getAgentAccess().getChannels().getMcp().getMcpOptions();
        assertTrue(options.isOauthEnabled());
        assertEquals(CompiledAgentAccessMcpOptions.DEFAULT_ACCESS_TOKEN_MINUTES, options.getAccessTokenMinutes());
        assertEquals(60, options.getAccessTokenMinutes());
        assertEquals(CompiledAgentAccessMcpOptions.DEFAULT_REFRESH_TOKEN_DAYS, options.getRefreshTokenDays());
        assertEquals(30, options.getRefreshTokenDays());
        assertEquals(List.of(), options.getExtraRedirectUris());
    }

    @Test
    void anMcpChannelWithoutOptionsAnswersDefaultsAndNeverNull() throws Exception {
        ObjectNode model = fullModelNode();
        ObjectNode mcp = (ObjectNode) model.at("/agentAccess/channels/mcp");
        mcp.remove("oauth");
        mcp.remove("apps");
        CompiledAgentAccess access = compile(model).getAgentAccess();
        assertFalse(access.getChannels().getMcp().hasMcpOptions());
        CompiledAgentAccessMcpOptions options = access.getChannels().getMcp().getMcpOptions();
        assertFalse(options.isOauthEnabled());
        assertFalse(options.hasApps());
        assertEquals(60, options.getAccessTokenMinutes());
        assertEquals(30, options.getRefreshTokenDays());
    }

    @Test
    void tasksWithExplicitOperationsKeepsThem() throws Exception {
        String json = FULL_MODEL.replace("{ \"tasks\": true,", "{ \"tasks\": true, \"operations\": [\"list\", \"get\"],");
        assertEquals(List.of(), agentAccessErrors(json));
        assertEquals(List.of("list", "get"),
                new ModelCompiler().compile(parse(json)).getAgentAccess().getExpose().get(2).getOperations());
    }

    // ---- canonical JSON round trip ----------------------------------------------------------------------------

    @Test
    void canonicalJsonRoundTripKeepsEveryNewField() throws Exception {
        CompiledModel compiled = new ModelCompiler().compile(parse(FULL_MODEL));
        CompiledAgentAccess back = CompiledModelCanonicalJsonReader
                .fromJson(CompiledModelCanonicalJson.toJson(compiled)).getAgentAccess();

        assertTrue(back.getChannels().getMcp().isEnabled());
        assertTrue(back.getChannels().getMcp().hasMcpOptions());
        CompiledAgentAccessMcpOptions options = back.getChannels().getMcp().getMcpOptions();
        assertTrue(options.isOauthEnabled());
        assertEquals(45, options.getAccessTokenMinutes());
        assertEquals(14, options.getRefreshTokenDays());
        assertEquals(List.of("https://mcp-client.example.com/oauth/callback"), options.getExtraRedirectUris());
        assertTrue(options.hasApps());
        assertFalse(back.getChannels().getTelegram().hasMcpOptions());

        CompiledAgentAccessExposure dashboard = back.getExpose().get(1);
        assertEquals("ops-dashboard", dashboard.getDashboard());
        assertFalse(dashboard.isTasks());
        assertEquals(List.of(), dashboard.getOperations());
        CompiledAgentAccessExposure tasks = back.getExpose().get(2);
        assertTrue(tasks.isTasks());
        assertNull(tasks.getDashboard());
        assertEquals(List.of("list", "get", "complete"), tasks.getOperations());
    }

    @Test
    void canonicalJsonOfAModelWithoutTheNewKeywordsDoesNotMentionThem() throws Exception {
        ObjectNode model = fullModelNode();
        ObjectNode mcp = (ObjectNode) model.at("/agentAccess/channels/mcp");
        mcp.remove("oauth");
        mcp.remove("apps");
        ArrayNode expose = (ArrayNode) model.at("/agentAccess/expose");
        expose.remove(2);
        expose.remove(1);
        JsonNode canonical = MAPPER.readTree(CompiledModelCanonicalJson.toJson(compile(model)));
        JsonNode mcpNode = canonical.at("/agentAccess/channels/mcp");
        assertTrue(mcpNode.has("enabled"));
        assertFalse(mcpNode.has("oauth"), "oauth must be absent when not declared");
        assertFalse(mcpNode.has("apps"), "apps must be absent when not declared");
        JsonNode exposure = canonical.at("/agentAccess/expose/0");
        assertTrue(exposure.has("concept"));
        assertFalse(exposure.has("dashboard"), "dashboard must be absent when not declared");
        assertFalse(exposure.has("tasks"), "tasks must be absent when not declared");
    }

    // ---- the one snake-case rule ------------------------------------------------------------------------------

    @Test
    void dashboardToolNameSnakeCasesTheScreenName() {
        assertEquals("get_dashboard_ops_dashboard", AgentAccessNames.dashboardToolName("ops-dashboard"));
        assertEquals("get_dashboard_board", AgentAccessNames.dashboardToolName("Board"));
        assertEquals("get_dashboard_a_b_c", AgentAccessNames.dashboardToolName("  A--b__c  "));
        assertEquals("get_dashboard_pack_my_board", AgentAccessNames.dashboardToolName("pack::My Board"));
        assertEquals("get_dashboard_v2_today", AgentAccessNames.dashboardToolName("-v2.today-"));
    }

    // ---- fixtures ---------------------------------------------------------------------------------------------

    @ParameterizedTest(name = "{0}")
    @MethodSource("semanticFixtures")
    void everySemanticNegativeFixtureFailsWithItsExpectedMessage(String fileName) throws Exception {
        Path fixture = fixture(fileName);
        String expect = MAPPER.readTree(Files.readString(fixture)).path("$expect").asText();
        assertFalse(expect.isBlank(), fileName + " has no $expect");
        List<String> errors = agentAccessErrors(MAPPER.writeValueAsString(withoutMeta(fixture)));
        assertTrue(errors.stream().anyMatch(e -> e.contains(expect)),
                fileName + ": expected an agentAccess error containing '" + expect + "', got " + errors);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("semanticFixtures")
    void everySemanticNegativeFixtureIsSchemaValid(String fileName) throws Exception {
        Set<ValidationMessage> violations = schema().validate(withoutMeta(fixture(fileName)));
        assertTrue(violations.isEmpty(), fileName + " must pass the JSON schema, got " + violations);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("schemaFixtures")
    void everySchemaNegativeFixtureFailsTheSchema(String fileName) throws Exception {
        Path fixture = fixture(fileName);
        String expect = MAPPER.readTree(Files.readString(fixture)).path("$expect").asText();
        assertTrue(expect.startsWith("SCHEMA "), fileName + " $expect must start with 'SCHEMA '");
        String keyword = expect.substring("SCHEMA ".length()).trim();
        Set<ValidationMessage> violations = schema().validate(withoutMeta(fixture));
        assertFalse(violations.isEmpty(), fileName + " must fail the JSON schema");
        assertTrue(violations.stream().anyMatch(v -> keyword.equals(v.getType())),
                fileName + ": expected a '" + keyword + "' violation, got "
                        + violations.stream().map(v -> v.getType() + ": " + v.getMessage()).toList());
    }

    @Test
    void fullModelIsSchemaValid() throws Exception {
        Set<ValidationMessage> violations = schema().validate(MAPPER.readTree(FULL_MODEL));
        assertTrue(violations.isEmpty(), "got " + violations);
    }

    @Test
    void fixtureFoldersAreNotEmpty() throws Exception {
        assertEquals(13, fixtures("V-").size());
        assertEquals(4, fixtures("S-").size());
    }
}
