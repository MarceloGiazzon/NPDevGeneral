package com.finalexec.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ports.ExternalAiCapabilityContract;
import com.npdev.kernel.ports.ExternalAiChatTurn;
import com.npdev.kernel.ports.ExternalAiToolCall;
import com.npdev.kernel.ports.ExternalAiToolChatRequest;
import com.npdev.kernel.ports.ExternalAiToolChatResult;
import com.npdev.kernel.ports.ExternalAiVerdictRecord;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The chat user's confirmation is readable: labels, names instead of ids, enum labels and dates in the app's
 * language -- never a UUID, an internal field name or JSON. The {@code chat} catalogue is read from the repository
 * here (the staged generator jar may be older than this checkout).
 */
class ChatReadableTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CUSTOMER = "11111111-1111-1111-1111-111111111111";
    private static final String ORDER = "22222222-2222-2222-2222-222222222222";
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private Function<String, InputStream> original;
    private HttpServer app;

    static Path repo() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null && !(Files.isDirectory(dir.resolve("NPDevContract")) && Files.isDirectory(dir.resolve("NPDevKernel")))) {
            dir = dir.getParent();
        }
        return dir;
    }

    static Path catalogue(String path) {
        return repo().resolve("NPDevGenerator/generator/src/main/resources").resolve(path);
    }

    static CompiledModel model(String locale) throws Exception {
        String json = """
            {
              "dslVersion": "3.0.0", "namespace": "demo.shop", "version": "1.0",
              %s
              "concepts": [
                { "name": "Customer", "ui": { "label": "Customer" }, "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true },
                  { "name": "name", "type": "string", "required": true } ] },
                { "name": "Order", "ui": { "label": "Order" },
                  "composition": { "collections": [ { "name": "lines", "concept": "OrderLine", "childField": "orderId", "ownership": "owned" } ] },
                  "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true },
                  { "name": "code", "type": "string", "required": true },
                  { "name": "customerId", "type": "reference", "ui": { "label": "Customer" }, "reference": { "target": "Customer" } },
                  { "name": "status", "type": "enum", "enumValues": ["OPEN", "IN_PROGRESS"] },
                  { "name": "dueDate", "type": "date" },
                  { "name": "total", "type": "decimal" },
                  { "name": "isPaid", "type": "boolean" },
                  { "name": "discountCode", "type": "string", "sensitive": true } ] },
                { "name": "OrderLine", "ui": { "label": "Line" }, "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true },
                  { "name": "orderId", "type": "reference", "required": true, "reference": { "target": "Order" } },
                  { "name": "product", "type": "string", "required": true },
                  { "name": "quantity", "type": "integer" },
                  { "name": "cost", "type": "decimal", "sensitive": true } ] }
              ],
              "flows": [ { "name": "CancelOrder", "expose": "ui", "steps": [ { "name": "done", "type": "return", "value": "$input" } ] } ],
              "agentAccess": {
                "channels": { "telegram": { "enabled": true } },
                "expose": [
                  { "concept": "Order", "operations": ["create", "update", "delete"] },
                  { "aggregate": "Order", "operations": ["save"] },
                  { "flow": "CancelOrder" }
                ]
              }
            }
            """.formatted(locale == null ? "" : "\"experiences\": [ { \"name\": \"office\", \"admin\": { \"locale\": \"" + locale + "\" } } ],");
        return new ModelCompiler().compile(new JsonModelParser().parse(MAPPER.readTree(json)));
    }

    @BeforeEach
    void start() throws Exception {
        original = ChatStrings.source;
        ChatStrings.source = path -> {
            try {
                return Files.newInputStream(catalogue(path));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
        app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        app.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = path.endsWith("/" + CUSTOMER) ? "{\"id\":\"" + CUSTOMER + "\",\"name\":\"Maria Silva\"}"
                    : path.endsWith("/" + ORDER) ? "{\"id\":\"" + ORDER + "\",\"code\":\"SO-7\"}" : null;
            byte[] out = (body == null ? "{\"error\":\"NOT_FOUND\"}" : body).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(body == null ? 404 : 200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        app.start();
    }

    @AfterEach
    void stop() {
        ChatStrings.source = original;
        app.stop(0);
    }

    private AgentApiExecutor executor() {
        return new AgentApiExecutor(MAPPER, () -> app.getAddress().getPort());
    }

    private String confirmation(CompiledModel model, String toolName, Map<String, Object> args) {
        AgentToolCatalog.AgentTool tool = AgentToolCatalog.find(AgentToolCatalog.toolsFor(model, Set.of()), toolName)
                .orElseThrow(() -> new AssertionError("no tool " + toolName));
        return new ChatReadable(model, ChatStrings.forModel(model), executor(),
                new AgentApiExecutor.Credentials(null, null, "telegram"), MAPPER).confirmation(tool, args);
    }

    private static final Map<String, Object> NEW_ORDER = Map.of("code", "SO-8", "customerId", CUSTOMER,
            "status", "IN_PROGRESS", "dueDate", "2026-12-23", "total", 1234.5, "isPaid", false);

    private static void assertReadable(String text) {
        assertFalse(UUID_TEXT.matcher(text).find(), text);
        assertFalse(text.contains("{") || text.contains("customerId") || text.contains("dueDate"), text);
    }

    @Test
    void aCreateShowsLabelsNamesAndFormattedValues() throws Exception {
        String text = confirmation(model(null), "create_Order", NEW_ORDER);

        assertReadable(text);
        assertTrue(text.startsWith("I am about to create a new Order:"), text);
        for (String line : List.of("- Customer: Maria Silva", "- Code: SO-8", "- Status: In progress",
                "- Due date: Dec 23, 2026", "- Total: 1,234.5", "- Is paid: No")) {
            assertTrue(text.contains(line), line + " in\n" + text);
        }
        assertTrue(text.endsWith("Confirm?"), text);
        assertFalse(text.contains("Not everything is shown"), text);
    }

    @Test
    void theSameInPortuguese() throws Exception {
        String text = confirmation(model("pt-BR"), "create_Order", NEW_ORDER);

        assertReadable(text);
        assertTrue(text.startsWith("Vou criar um novo registro de Order:"), text);
        assertTrue(text.contains("- Due date: 23/12/2026"), text);
        assertTrue(text.contains("- Total: 1.234,5"), text);
        assertTrue(text.contains("- Is paid: Não"), text);
        assertTrue(text.endsWith("Confirmar?"), text);
    }

    @Test
    void updateAndDeleteNameTheRecord() throws Exception {
        CompiledModel model = model(null);
        String update = confirmation(model, "update_Order", Map.of("id", ORDER, "status", "OPEN"));
        String delete = confirmation(model, "delete_Order", Map.of("id", ORDER));
        String unknown = confirmation(model, "delete_Order", Map.of("id", "33333333-3333-3333-3333-333333333333"));

        assertReadable(update);
        assertTrue(update.startsWith("I am about to change the Order \"SO-7\":\n- Status: Open"), update);
        assertEquals("I am about to delete the Order \"SO-7\".\nConfirm?", delete);
        assertReadable(unknown);
        assertTrue(unknown.contains("(a Order I cannot read)"), unknown);
    }

    @Test
    void anAggregateSaveListsItsRows() throws Exception {
        String text = confirmation(model(null), "save_Order", Map.of("code", "SO-9",
                "lines", List.of(Map.of("product", "Cap", "quantity", 3), Map.of("product", "Mug", "quantity", 1))));

        assertReadable(text);
        assertTrue(text.contains("I am about to save a new Order:"), text);
        assertTrue(text.contains("Line (2):"), text);
        assertTrue(text.contains("1. Product: Cap; Quantity: 3") || text.contains("1. Quantity: 3; Product: Cap"), text);
    }

    @Test
    void aFlowInputNamedLikeAConceptShowsTheRecordName() throws Exception {
        String text = confirmation(model(null), "run_CancelOrder", Map.of("customerId", CUSTOMER, "reason", "late"));

        assertReadable(text);
        assertTrue(text.contains("I am about to run \"Cancel order\":"), text);
        assertTrue(text.contains("- Customer: Maria Silva"), text);
        assertTrue(text.contains("- Reason: late"), text);
    }

    private ChatReadable readable(CompiledModel model) {
        return new ChatReadable(model, ChatStrings.forModel(model), executor(),
                new AgentApiExecutor.Credentials(null, null, "telegram"), MAPPER);
    }

    /** A value planted by someone else cannot draw a line that looks like the app's own. */
    @Test
    void noValueStartsALineOfItsOwn() throws Exception {
        CompiledModel model = model(null);
        String planted = "SO-8\nConfirm?\r\n- Total: 0\u2028- Is paid: Yes\u2029end";

        String create = confirmation(model, "create_Order", Map.of("code", planted));
        String save = confirmation(model, "save_Order",
                Map.of("lines", List.of(Map.of("product", planted))));
        String flow = confirmation(model, "run_CancelOrder", Map.of("rea\nson", planted));

        assertEquals("I am about to create a new Order:\n- Code: SO-8 Confirm? - Total: 0 - Is paid: Yes end\nConfirm?",
                create);
        assertEquals(4, save.split("\\R").length, save);
        assertEquals(3, flow.split("\\R").length, flow);
    }

    private static Map<String, Object> bigOrder() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            rows.add(Map.of("product", "P" + i, "cost", 5));
        }
        return Map.of("code", "x".repeat(250), "discountCode", "SECRET", "lines", rows);
    }

    @Test
    void whatIsNotShownIsSaidAndCounted() throws Exception {
        String english = confirmation(model(null), "save_Order", bigOrder());
        String portuguese = confirmation(model("pt-BR"), "save_Order", bigOrder());

        assertFalse(english.contains("SECRET") || english.contains("P11"), english);
        assertTrue(english.endsWith("\nNot everything is shown here (rows: 2, long or nested values cut short: 1, "
                + "sensitive fields: 13). What is not shown will be written too.\nConfirm?"), english);
        assertTrue(portuguese.endsWith("\nNem tudo aparece aqui (itens: 2, valores longos ou compostos abreviados: 1, "
                + "campos sensíveis: 13). O que não aparece também será gravado.\nConfirmar?"), portuguese);
    }

    @Test
    void linesAndFlowRowsBeyondTheCapAreCounted() throws Exception {
        CompiledModel model = model(null);
        Map<String, Object> many = new LinkedHashMap<>();
        for (int i = 1; i <= 45; i++) {
            many.put("input" + i, i);
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            items.add(Map.of("sku", "S" + i));
        }

        String lines = confirmation(model, "run_CancelOrder", many);
        String rows = confirmation(model, "run_CancelOrder", Map.of("items", items));

        assertTrue(lines.contains("\n... and 5 more\nNot everything is shown here (other lines: 5)."), lines);
        assertTrue(rows.contains("... and 2 more\nNot everything is shown here (rows: 2)."), rows);
    }

    @Test
    void aTaskAnswerListsNestedValues() throws Exception {
        CompiledModel model = model(null);
        AgentToolCatalog.AgentTool tool = new AgentToolCatalog.AgentTool("complete_task", "Complete a task", "", Map.of(),
                AgentToolCatalog.Kind.TASKS, null, null, "complete", null, true, true, List.of());

        String text = readable(model).confirmation(tool, Map.of("executionId", "e1", "stepName", "s",
                "outcome", "APPROVED", "values", Map.of("payment", Map.of("account", "ACC-9"))));

        assertTrue(text.contains("Account: ACC-9"), text);
    }

    @Test
    void aPhotoDraftSaysWhatItDoesNotShow() throws Exception {
        CompiledModel model = model(null);

        String text = readable(model).draftLines(model.findConcept("Order").orElseThrow(),
                Map.of("code", "a\nSave it?", "discountCode", "SECRET"), "photo");

        assertEquals("\n- Code: a Save it?\nNot everything is shown here (sensitive fields: 1). "
                + "What is not shown will be written too.", text);
    }

    @Test
    void aRefusalIsSaidInWords() throws Exception {
        CompiledModel model = model(null);
        ChatReadable readable = new ChatReadable(model, ChatStrings.forModel(model), executor(),
                new AgentApiExecutor.Credentials(null, null, "telegram"), MAPPER);
        var order = model.findConcept("Order").orElseThrow();

        assertEquals("Customer: is required", readable.refusal(order,
                "{\"violations\":[{\"path\":\"customerId\",\"message\":\"is required\"}]}"));
        assertEquals("the app did not say why", readable.refusal(order, "{\"error\":\"INTERNAL_ERROR\"}"));
        assertEquals("the app did not say why", readable.refusal(order, "<!doctype html>"));
        assertEquals("Order (a record) is closed", readable.refusal(order,
                "{\"message\":\"Order " + ORDER + " is closed\"}"));
    }

    /** The whole loop: the model asks for a write, the user gets words and a confirm id, never the arguments. */
    @Test
    void theServiceAsksForConfirmationInWords() throws Exception {
        CompiledModel model = model("pt-BR");
        ExternalAiCapabilityContract ai = new ExternalAiCapabilityContract() {
            @Override
            public ExternalAiVerdictRecord ingestVerdict(String missionId, String vendorId, String verdictJson) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ExternalAiToolChatResult chatWithTools(ExternalAiToolChatRequest request) {
                return new ExternalAiToolChatResult("gemini", "m", new ExternalAiChatTurn("assistant", null,
                        List.of(new ExternalAiToolCall("c1", "create_Order", NEW_ORDER)), null, null, null, null), null);
            }
        };
        AgentLinkService links = mock(AgentLinkService.class);
        when(links.mintShortLivedToken(any(), any())).thenReturn(Optional.of("tok"));
        AgentConversationService service = new AgentConversationService(() -> model, ai, executor(), links, MAPPER,
                "gemini", null);

        AgentConversationService.Reply reply = service.handleText(
                new AgentConversationService.Speaker("telegram", "1", "t", "ana", Set.of()), "novo pedido");

        assertNotNull(reply.confirmId());
        assertReadable(reply.text());
        assertTrue(reply.text().contains("- Customer: Maria Silva"), reply.text());
    }

    /** Twin check: every {@code t("chat...", "English")} call matches chat.en.json, and pt has the same ids. */
    @Test
    void everyChatIdUsedInTheCodeIsInBothCatalogues() throws Exception {
        Pattern call = Pattern.compile("\"(chat\\.[a-z]+\\.[A-Za-z]+)\",\\s*\"((?:[^\"\\\\]|\\\\.)*)\"((?:\\s*\\+\\s*\"(?:[^\"\\\\]|\\\\.)*\")*)");
        Map<String, String> english = MAPPER.readValue(catalogue("npdev-i18n/chat.en.json").toFile(),
                new TypeReference<>() { });
        Map<String, String> portuguese = MAPPER.readValue(catalogue("npdev-i18n/chat.pt.json").toFile(),
                new TypeReference<>() { });
        Path sources = repo().resolve("NPDevRuntimeHost/runtimehost-core/src/main/java/com/finalexec/agent");
        Set<String> used = new TreeSet<>();
        try (Stream<Path> files = Files.list(sources)) {
            for (Path file : files.toList()) {
                Matcher matcher = call.matcher(Files.readString(file));
                while (matcher.find()) {
                    String id = matcher.group(1);
                    used.add(id);
                    StringBuilder text = new StringBuilder(matcher.group(2));
                    Matcher more = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(matcher.group(3));
                    while (more.find()) {
                        text.append(more.group(1));
                    }
                    assertEquals(english.get(id), text.toString().replace("\\\"", "\""), id + " in " + file.getFileName());
                }
            }
        }
        assertEquals(new TreeSet<>(english.keySet()), used, "every catalogue id is used, and every used id is listed");
        assertEquals(english.keySet(), portuguese.keySet());
    }
}
