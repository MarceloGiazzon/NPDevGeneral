package com.finalexec.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.dbschema.InternalColumnDefinition;
import com.npdev.kernel.dbschema.InternalTableDefinition;
import com.npdev.kernel.dbschema.NpdevAgentPendingActionTable;
import com.npdev.kernel.ports.ExternalAiCapabilityContract;
import com.npdev.kernel.ports.ExternalAiChatTurn;
import com.npdev.kernel.ports.ExternalAiToolCall;
import com.npdev.kernel.ports.ExternalAiToolChatRequest;
import com.npdev.kernel.ports.ExternalAiToolChatResult;
import com.npdev.kernel.ports.ExternalAiVerdictRecord;
import com.npdev.kernel.storage.sql.H2Dialect;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A write waiting for Confirm outlives a restart (a second service over the same database), stays bound to the
 * chat user and app user that asked, runs once, and is checked again when it is confirmed.
 */
class AgentPendingActionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String EXPIRED = "That confirmation has expired. Please ask again.";

    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private volatile int appStatus = 200;
    private HttpServer app;

    @BeforeEach
    void startFakeApp() throws Exception {
        app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        app.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            requests.add(exchange.getRequestMethod() + " " + path);
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String answer = path.startsWith("/api/files/") ? "{\"storeId\":\"s\",\"key\":\"dev/k\"}"
                    : appStatus == 200 ? "{\"id\":\"new\"}" : "{\"message\":\"The order book is closed\"}";
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(appStatus, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        app.start();
    }

    @AfterEach
    void stopFakeApp() {
        app.stop(0);
    }

    @Test
    void aConfirmationSurvivesARestartAndRunsOnce() throws Exception {
        DataSource database = database();
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("note", null);
        arguments.put("total", new BigDecimal("12345678901234567.89"));
        arguments.put("notExposed", "never stored");
        String id = ask(service(database, asking(arguments)), ana()).confirmId();
        assertFalse(stored(database).contains("never stored"), stored(database));

        AgentConversationService restarted = service(database, silent());
        AgentConversationService.Reply done = restarted.handleConfirmation(ana(), id, true);

        assertEquals("Done.", done.text());
        assertEquals(1, requests.size(), requests.toString());
        assertTrue(requests.get(0).startsWith("POST /api/concepts/"), requests.get(0));
        assertEquals("{\"note\":null,\"total\":12345678901234567.89}", bodies.get(0));
        assertEquals(EXPIRED, restarted.handleConfirmation(ana(), id, true).text(), "a button works once");
        assertEquals(1, requests.size(), requests.toString());
    }

    @Test
    void onlyTheSameChatUserLinkedToTheSameAccountMayAnswer() throws Exception {
        DataSource database = database();
        String id = ask(service(database, asking(Map.of("note", "x"))), ana()).confirmId();
        AgentConversationService restarted = service(database, silent());

        for (AgentConversationService.Speaker other : List.of(
                speaker("telegram", "2", "dev", "ana"), speaker("whatsapp", "1", "dev", "ana"),
                speaker("telegram", "1", "other", "ana"), speaker("telegram", "1", "dev", "bia"))) {
            assertEquals(EXPIRED, restarted.handleConfirmation(other, id, true).text(), other.toString());
            assertEquals(EXPIRED, restarted.handleConfirmation(other, id, false).text(), other.toString());
        }
        assertTrue(requests.isEmpty(), requests.toString());
        assertEquals("Done.", restarted.handleConfirmation(ana(), id, true).text());
    }

    @Test
    void anExpiredOrUnknownActionIsNotHandedOut() throws Exception {
        DataSource database = database();
        PendingActionStore store = new PendingActionStore(() -> database);
        store.put("p-old", ana(), "{}", Instant.now().minusSeconds(1));
        store.put("p-new", ana(), "{}", Instant.now().plusSeconds(60));

        assertEquals(Optional.empty(), store.claim("p-old", ana(), Instant.now()));
        assertEquals(Optional.empty(), store.claim("p-new", ana(), Instant.now().plusSeconds(61)));
        assertEquals(Optional.empty(), store.claim("p-none", ana(), Instant.now()));
        assertEquals("", stored(database), "an expired row does not stay");
    }

    @Test
    void theRightToTheToolIsCheckedAgainWhenConfirmed() throws Exception {
        DataSource database = database();
        String id = ask(service(database, asking(Map.of("note", "x"))), ana()).confirmId();
        AgentConversationService.Speaker demoted =
                new AgentConversationService.Speaker("telegram", "1", "dev", "ana", Set.of("GUEST"));

        assertEquals(EXPIRED, service(database, silent()).handleConfirmation(demoted, id, true).text());
        assertTrue(requests.isEmpty(), requests.toString());
    }

    @Test
    void twoPressesAtTheSameMomentWriteOnce() throws Exception {
        DataSource database = database();
        String id = ask(service(database, asking(Map.of("note", "x"))), ana()).confirmId();
        AgentConversationService restarted = service(bothReadBeforeEitherDeletes(database), silent());

        CompletableFuture<String> first = CompletableFuture.supplyAsync(
                () -> restarted.handleConfirmation(ana(), id, true).text());
        CompletableFuture<String> second = CompletableFuture.supplyAsync(
                () -> restarted.handleConfirmation(ana(), id, true).text());

        assertEquals(Set.of("Done.", EXPIRED), Set.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)));
        assertEquals(1, requests.size(), requests.toString());
    }

    @Test
    void afterARestartCancelWritesNothingAndARefusalIsSaid() throws Exception {
        DataSource database = database();
        String cancelled = ask(service(database, asking(Map.of("note", "x"))), ana()).confirmId();
        assertEquals("Cancelled -- nothing was changed.",
                service(database, silent()).handleConfirmation(ana(), cancelled, false).text());
        assertTrue(requests.isEmpty(), requests.toString());

        String refused = ask(service(database, asking(Map.of("note", "x"))), ana()).confirmId();
        appStatus = 403;
        assertEquals("I couldn't do it: The order book is closed",
                service(database, silent()).handleConfirmation(ana(), refused, true).text());
    }

    /** OpenAI and Anthropic refuse a request holding a tool call that no tool result answers. */
    @Test
    void typingInsteadOfPressingLeavesNoToolCallUnanswered() throws Exception {
        FakeAi ai = new FakeAi(call(Map.of("note", "x")), answer("Sure."));
        AgentConversationService service = service(database(), ai);
        String id = ask(service, ana()).confirmId();

        assertEquals("Sure.", service.handleText(ana(), "wait, what is in stock?").text());

        Set<String> open = new HashSet<>();
        for (ExternalAiChatTurn turn : ai.seen.get(1).turns()) {
            turn.toolCalls().forEach(call -> open.add(call.id()));
            if ("tool".equals(turn.role())) {
                open.remove(turn.toolCallId());
            }
            assertFalse("user".equals(turn.role()) && !open.isEmpty(), "unanswered " + open);
        }
        assertEquals("Done.", service.handleConfirmation(ana(), id, true).text(), "the button still works");
        assertEquals(2, ai.seen.size(), "and no result is sent for a call that already has one");
    }

    @Test
    void aConfirmAfterResetDoesNotGoBackToTheAssistant() throws Exception {
        FakeAi ai = new FakeAi(call(Map.of("note", "x")));
        AgentConversationService service = service(database(), ai);
        String id = ask(service, ana()).confirmId();
        service.handleText(ana(), "/reset");

        assertEquals("Done.", service.handleConfirmation(ana(), id, true).text());
        assertEquals(1, ai.seen.size());
    }

    @Test
    void aPhotoWaitingForConfirmSurvivesARestart() throws Exception {
        DataSource database = database();
        String id = service(database, silent())
                .handlePhoto(ana(), new byte[] {7, 7, 7}, "image/jpeg", "cap.jpg", "Lech").confirmId();
        assertNotNull(id);
        requests.clear();
        bodies.clear();

        AgentConversationService.Reply saved = service(database, silent()).handleConfirmation(ana(), id, true);

        assertTrue(saved.text().startsWith("Saved"), saved.text());
        assertTrue(requests.get(0).startsWith("POST /api/concepts/"), requests.toString());
        assertEquals("Lech", MAPPER.readTree(bodies.get(0)).path("note").asText());
        assertEquals("dev/k", MAPPER.readTree(bodies.get(0)).path("image").path("key").asText());
    }

    @Test
    void withoutTheTableTheActionIsKeptInMemory() throws Exception {
        DataSource empty = new DriverManagerDataSource("jdbc:h2:mem:none-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        AgentConversationService service = service(empty, new FakeAi(call(Map.of("note", "x")), answer("Created.")));

        String id = ask(service, ana()).confirmId();

        assertEquals("Created.", service.handleConfirmation(ana(), id, true).text());
        assertEquals(1, requests.size(), requests.toString());
    }

    // ------------------------------------------------------------------ helpers

    private static CompiledModel model() {
        String json = """
                {"dslVersion": "3.0.0", "namespace": "demo.pending", "version": "1.0",
                 "concepts": [{"name": "Order", "fields": [
                   {"name": "id", "type": "uuid", "id": true, "required": true},
                   {"name": "note", "type": "string"},
                   {"name": "total", "type": "decimal", "precision": 19, "scale": 2},
                   {"name": "image", "type": "file", "file": {"contentTypes": ["image/jpeg"], "maxSizeBytes": 204800}}]}],
                 "agentAccess": {"channels": {"telegram": {"enabled": true}},
                   "expose": [{"concept": "Order", "operations": ["create"], "confirmWrites": true, "roles": ["MEMBER"]}],
                   "photoIntake": {"concept": "Order", "imageField": "image", "captionField": "note"}}}
                """;
        try {
            return new ModelCompiler().compile(new JsonModelParser().parse(MAPPER.readTree(json)));
        } catch (Exception broken) {
            throw new IllegalStateException(broken);
        }
    }

    private AgentConversationService service(DataSource database, ExternalAiCapabilityContract ai) {
        CompiledModel model = model();
        AgentLinkService links = mock(AgentLinkService.class);
        when(links.mintShortLivedToken(any(), any())).thenReturn(Optional.of("tok"));
        return new AgentConversationService(() -> model, ai,
                new AgentApiExecutor(MAPPER, () -> app.getAddress().getPort()), links, MAPPER, "gemini", null, null,
                new PendingActionStore(() -> database));
    }

    private static AgentConversationService.Speaker speaker(String channel, String id, String tenant, String user) {
        return new AgentConversationService.Speaker(channel, id, tenant, user, Set.of("MEMBER"));
    }

    private static AgentConversationService.Speaker ana() {
        return speaker("telegram", "1", "dev", "ana");
    }

    private AgentConversationService.Reply ask(AgentConversationService service,
            AgentConversationService.Speaker who) {
        AgentConversationService.Reply reply = service.handleText(who, "new order");
        assertNotNull(reply.confirmId(), reply.text());
        assertTrue(requests.isEmpty() || !requests.get(requests.size() - 1).startsWith("POST"), "nothing written yet");
        requests.clear();
        bodies.clear();
        return reply;
    }

    private static ExternalAiChatTurn call(Map<String, Object> arguments) {
        return new ExternalAiChatTurn("assistant", null,
                List.of(new ExternalAiToolCall("c1", "create_Order", arguments)), null, null, null, null);
    }

    private static ExternalAiChatTurn answer(String text) {
        return new ExternalAiChatTurn("assistant", text, List.of(), null, null, null, null);
    }

    private static FakeAi asking(Map<String, Object> arguments) {
        return new FakeAi(call(arguments));
    }

    /** A restarted app has no conversation: nothing may be sent to the assistant. */
    private static FakeAi silent() {
        return new FakeAi();
    }

    private static final class FakeAi implements ExternalAiCapabilityContract {
        private final Deque<ExternalAiChatTurn> answers = new ArrayDeque<>();
        final List<ExternalAiToolChatRequest> seen = new ArrayList<>();

        FakeAi(ExternalAiChatTurn... turns) {
            answers.addAll(List.of(turns));
        }

        @Override
        public ExternalAiVerdictRecord ingestVerdict(String missionId, String vendorId, String verdictJson) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ExternalAiToolChatResult chatWithTools(ExternalAiToolChatRequest request) {
            seen.add(request);
            assertFalse(answers.isEmpty(), "the assistant was not expected to be called");
            return new ExternalAiToolChatResult("gemini", "m", answers.removeFirst(), null);
        }
    }

    /** The table as the registry declares it, typed the way the schema realization types it for H2. */
    private static DataSource database() throws SQLException {
        DataSource database = new DriverManagerDataSource(
                "jdbc:h2:mem:pending-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        InternalTableDefinition table = NpdevAgentPendingActionTable.definition();
        List<String> columns = new ArrayList<>();
        for (InternalColumnDefinition column : table.columns()) {
            String type = switch (column.type()) {
                case TEXT, LARGE_TEXT, JSON_DOCUMENT -> table.primaryKey().columns().contains(column.name())
                        ? H2Dialect.INSTANCE.keyableTextColumnType() : H2Dialect.INSTANCE.portableColumnType("TEXT");
                case TIMESTAMP -> H2Dialect.INSTANCE.portableColumnType("TIMESTAMP");
                case INTEGER -> H2Dialect.INSTANCE.portableColumnType("INTEGER");
                case BIGINT -> H2Dialect.INSTANCE.portableColumnType("BIGINT");
            };
            columns.add(column.name() + " " + type + (column.required() ? " NOT NULL" : ""));
        }
        columns.add("PRIMARY KEY (" + String.join(", ", table.primaryKey().columns()) + ")");
        try (Connection connection = database.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE " + table.name() + " (" + String.join(", ", columns) + ")");
        }
        return database;
    }

    private static String stored(DataSource database) throws SQLException {
        StringBuilder out = new StringBuilder();
        try (Connection connection = database.getConnection(); Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT payload FROM " + NpdevAgentPendingActionTable.NAME)) {
            while (rows.next()) {
                out.append(rows.getString(1));
            }
        }
        return out.toString();
    }

    /** Holds each caller after it has read the row until the other has read it too: the race, every time. */
    private static DataSource bothReadBeforeEitherDeletes(DataSource real) {
        CyclicBarrier read = new CyclicBarrier(2);
        return proxy(DataSource.class, real, (connectionMethod, connection) -> !(connection instanceof Connection c)
                ? connection
                : proxy(Connection.class, c, (method, result) -> !(result instanceof PreparedStatement statement)
                        ? result
                        : proxy(PreparedStatement.class, statement, (execution, rows) -> {
                            if (execution.equals("executeQuery")) {
                                try {
                                    read.await(10, TimeUnit.SECONDS);
                                } catch (Exception alone) {
                                    throw new IllegalStateException(alone);
                                }
                            }
                            return rows;
                        })));
    }

    private interface After {
        Object apply(String method, Object result);
    }

    private static <T> T proxy(Class<T> type, T real, After after) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (self, method, args) -> {
            try {
                return after.apply(method.getName(), method.invoke(real, args));
            } catch (InvocationTargetException failed) {
                throw failed.getCause();
            }
        }));
    }
}
