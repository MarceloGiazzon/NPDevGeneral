package com.finalexec.notify.webpush;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.collab.RecordCommentService;
import com.finalexec.notify.InMemoryNotificationStore;
import com.finalexec.notify.MentionNotificationNotifier;
import com.finalexec.notify.NotificationStore;
import com.finalexec.notify.NotifyCapabilityHandler;
import com.finalexec.testsupport.ProofDatabase;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.dbschema.InternalColumnDefinition;
import com.npdev.kernel.dbschema.InternalIndexDefinition;
import com.npdev.kernel.dbschema.InternalTableDefinition;
import com.npdev.kernel.dbschema.NpdevPushSubscriptionTable;
import com.npdev.kernel.storage.sql.SqlDialect;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Web push end to end on a real database (H2, or through {@link ProofDatabase} the server engine CI points it at),
 * with a fake push service on loopback that records what arrives and a {@link PushTestDevice} that decrypts it as a
 * browser would.
 */
class WebPushServiceH2Test {

    private static final String TENANT = "t1";
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Received(String path, Map<String, List<String>> headers, byte[] body) {
    }

    @TempDir
    Path folder;

    private final List<Received> received = new CopyOnWriteArrayList<>();
    /** path to the statuses still to answer; then 201 */
    private final Map<String, List<Integer>> answers = new ConcurrentHashMap<>();
    private final AtomicLong clock = new AtomicLong(1_700_000_000_000L);
    private HttpServer pushService;
    private ProofDatabase proof;
    private DataSource dataSource;
    private WebPushService push;
    private NotificationStore bell;

    @BeforeEach
    void setUp() throws Exception {
        pushService = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        pushService.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            received.add(new Received(path, Map.copyOf(exchange.getRequestHeaders()),
                    exchange.getRequestBody().readAllBytes()));
            List<Integer> queued = answers.get(path);
            int status = queued == null || queued.isEmpty() ? 201 : queued.remove(0);
            if (status == 302) {
                exchange.getResponseHeaders().add("Location", "/redirected");
            }
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        pushService.start();

        proof = ProofDatabase.open();
        dataSource = proof.dataSource();
        create(NpdevPushSubscriptionTable.definition());
        SqlDialect dialect = proof.dialect();
        execute("CREATE TABLE app_users (username VARCHAR(120), tenant_id VARCHAR(120), active "
                + dialect.portableColumnType("BOOLEAN") + ", token_version INTEGER)");
        execute("CREATE TABLE app_sessions (session_id VARCHAR(120), tenant_id VARCHAR(120), revoked_at "
                + dialect.portableColumnType("TIMESTAMP") + ")");
        for (String user : new String[] {"ana", "bob"}) {
            addUser(user);
        }

        IdentityPackTableNames tables = new IdentityPackTableNames("app_users", "r", "ur", "urp", "app_sessions");
        push = new WebPushService(VapidKeys.load(null, null, folder.resolve("vapid.properties")),
                new JdbcPushSubscriptionStore(dataSource),
                SubscriberGate.overUserTables(dataSource, () -> Optional.of(tables)),
                new PushEndpointPolicy(List.of("127.0.0.1"), null), "mailto:owner@example.com", clock::get,
                new long[] {10, 10});
        bell = push.wrap(new InMemoryNotificationStore());
    }

    @AfterEach
    void tearDown() throws SQLException {
        push.close();
        pushService.stop(0);
        proof.close();
    }

    @Test
    void aNotifySendReachesTheRecipientsDeviceEncryptedWithTheTitleAndLinkOnly() throws Exception {
        PushTestDevice ana = subscribe("ana", "a");
        subscribe("bob", "b");
        NotifyCapabilityHandler handler = new NotifyCapabilityHandler(bell, clock::get);

        handler.invoke(new CapabilityCall("notify", "NotifyCapability", "notify", "send",
                List.of("ana", "Order 7 approved", "Total R$ 900 for a private customer", Map.of(), "/orders/7")),
                Map.of("tenantId", TENANT));
        settle();

        assertEquals(1, received.size(), "only ana's device");
        Received request = received.get(0);
        assertEquals("/a", request.path());
        assertEquals("aes128gcm", header(request, "Content-encoding"));
        assertEquals("86400", header(request, "Ttl"));
        assertTrue(header(request, "Authorization").startsWith("vapid t="));
        JsonNode message = JSON.readTree(ana.open(request.body()));
        assertEquals("Order 7 approved", message.get("title").asText());
        assertEquals("/orders/7", message.get("link").asText());
        Set<String> names = new LinkedHashSet<>();
        message.fieldNames().forEachRemaining(names::add);
        assertEquals(Set.of("id", "title", "link"), names, "the body never leaves the app");
    }

    @Test
    void aMentionIsPushedTooAndALinklessNoticeOpensTheSubscribersHomePage() throws Exception {
        PushTestDevice ana = subscribe("ana", "a");

        new MentionNotificationNotifier(bell, clock::get).mentioned(new RecordCommentService.Mention(
                TENANT, "ana", "bob", "Order", "Order", "1", "@ana look", null, "comment"));
        settle();

        assertEquals(1, received.size());
        JsonNode message = JSON.readTree(ana.open(received.get(0).body()));
        assertEquals("bob mentioned you on a Order", message.get("title").asText());
        assertEquals("/x/customer/", message.get("link").asText());
    }

    @Test
    void aSubscriptionThePushServiceDroppedIsForgotten() throws Exception {
        subscribe("ana", "a");
        answers.put("/a", new ArrayList<>(List.of(410)));

        notice("ana");

        assertEquals(1, received.size());
        assertEquals(0, rows("ana"));
    }

    @Test
    void aBusyPushServiceIsTriedAgainAndARedirectIsNeverFollowed() throws Exception {
        subscribe("ana", "a");
        answers.put("/a", new ArrayList<>(List.of(503, 429)));
        notice("ana");
        assertEquals(3, received.size(), "two retries, then accepted");

        received.clear();
        answers.put("/a", new ArrayList<>(List.of(302)));
        notice("ana");
        assertEquals(List.of("/a"), received.stream().map(Received::path).toList());
        assertEquals(1, rows("ana"));
    }

    @Test
    void aDeactivatedUserASignOutEverywhereAndARevokedSessionReceiveNothing() throws Exception {
        for (Change change : new Change[] {
                // the boolean is a parameter: SQL Server has no TRUE or FALSE literal
                new Change("UPDATE app_users SET active = ? WHERE username = 'ana'", false),
                new Change("UPDATE app_users SET token_version = 1 WHERE username = 'ana'"),
                new Change("DELETE FROM app_users WHERE username = 'ana'"),
                new Change("UPDATE app_sessions SET revoked_at = CURRENT_TIMESTAMP")}) {
            execute("DELETE FROM app_users WHERE username = 'ana'");
            execute("DELETE FROM app_sessions");
            addUser("ana");
            execute("INSERT INTO app_sessions VALUES ('s-ana', '" + TENANT + "', NULL)");
            PushTestDevice device = new PushTestDevice();
            push.subscribe(TENANT, "ana", "s-ana", endpoint("gone"), device.p256dh(), device.auth(), "/x/customer/");
            notice("ana");
            assertEquals(1, received.size(), "positive control before: " + change.sql());
            received.clear();

            execute(change.sql(), change.values());
            notice("ana");

            assertEquals(0, received.size(), change.sql());
            assertEquals(0, rows("ana"), change.sql());
        }
    }

    @Test
    void browsersSubscribingAtTheSameMomentAreAllKept() throws Exception {
        JdbcPushSubscriptionStore store = new JdbcPushSubscriptionStore(dataSource);
        int browsers = 8;
        int rounds = 6;
        ExecutorService together = Executors.newFixedThreadPool(browsers);
        try {
            for (int round = 0; round < rounds; round++) {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> saves = new ArrayList<>();
                for (int browser = 0; browser < browsers; browser++) {
                    String name = round + "-" + browser;
                    // two of them are one browser asking twice
                    String endpointHash = browser < 2 ? "twice-" + round : "new-" + name;
                    saves.add(together.submit(() -> {
                        start.await();
                        store.save(new PushSubscription("id-" + name, TENANT, "ana", endpointHash,
                                "https://push.example.test/" + name, "p", "a", 0, null, "k", "/", clock.get(),
                                clock.get()));
                        return null;
                    }));
                }
                start.countDown();
                for (Future<?> save : saves) {
                    save.get(60, TimeUnit.SECONDS);
                }
            }
        } finally {
            together.shutdownNow();
        }
        assertEquals((long) rounds * (browsers - 1), rows("ana"));
    }

    @Test
    void nobodyElseCanRemoveOrTakeOverASubscription() throws Exception {
        PushTestDevice ana = subscribe("ana", "a");

        push.unsubscribe(TENANT, "bob", endpoint("a"));
        push.unsubscribe("t2", "ana", endpoint("a"));
        assertEquals(1, rows("ana"), "only the owner removes it");

        PushTestDevice intruder = new PushTestDevice();
        WebPushService.Refused taken = assertThrows(WebPushService.Refused.class, () -> push.subscribe(TENANT, "bob",
                null, endpoint("a"), intruder.p256dh(), intruder.auth(), "/"));
        assertEquals("PUSH_ENDPOINT_TAKEN", taken.code());
        assertEquals(1, rows("ana"));

        // The same browser (it holds the same keys), with another person signed in: the row moves to them.
        push.subscribe(TENANT, "bob", null, endpoint("a"), ana.p256dh(), ana.auth(), "/");
        assertEquals(0, rows("ana"));
        assertEquals(1, rows("bob"));

        push.unsubscribe(TENANT, "bob", endpoint("a"));
        assertEquals(0, rows("bob"));
    }

    @Test
    void aHostThatIsNotAPushServiceAndBadKeysAreRefusedAndNothingIsStored() throws Exception {
        PushTestDevice device = new PushTestDevice();
        for (String endpoint : new String[] {"https://example.net/x", "http://localhost:1/x",
                "https://169.254.169.254/x"}) {
            assertEquals("PUSH_ENDPOINT_REFUSED", assertThrows(WebPushService.Refused.class, () -> push.subscribe(
                    TENANT, "ana", null, endpoint, device.p256dh(), device.auth(), "/")).code(), endpoint);
        }
        assertEquals("PUSH_KEYS_INVALID", assertThrows(WebPushService.Refused.class, () -> push.subscribe(
                TENANT, "ana", null, endpoint("a"), "AAAA", device.auth(), "/")).code());
        assertEquals("PUSH_KEYS_INVALID", assertThrows(WebPushService.Refused.class, () -> push.subscribe(
                TENANT, "ana", null, endpoint("a"), device.p256dh(), "AAAA", "/")).code());
        assertEquals("PUSH_KEYS_INVALID", assertThrows(WebPushService.Refused.class, () -> push.subscribe(
                TENANT, "ana", null, endpoint("a"), null, null, "/")).code());
        assertEquals(0, rows("ana"));
    }

    @Test
    void oneUserKeepsAtMostTenDevicesTheOldestGoesFirst() throws Exception {
        for (int i = 0; i <= WebPushService.MAX_DEVICES_PER_USER; i++) {
            clock.addAndGet(1_000);
            subscribe("ana", "d" + i);
        }
        assertEquals(WebPushService.MAX_DEVICES_PER_USER, rows("ana"));

        notice("ana");

        assertEquals(WebPushService.MAX_DEVICES_PER_USER, received.size());
        assertFalse(received.stream().anyMatch(r -> r.path().equals("/d0")), "the oldest was dropped");
    }

    @Test
    void theTestNoticeGoesToTheCallersOwnDevicesAndIsRateLimited() throws Exception {
        PushTestDevice ana = subscribe("ana", "a");
        subscribe("bob", "b");

        assertEquals(1, push.sendTest(TENANT, "ana", "Test notification"));
        settle();
        assertEquals(List.of("/a"), received.stream().map(Received::path).toList());
        assertEquals("Test notification", JSON.readTree(ana.open(received.get(0).body())).get("title").asText());

        assertEquals("PUSH_TEST_TOO_SOON", assertThrows(WebPushService.Refused.class,
                () -> push.sendTest(TENANT, "ana", "again")).code());
        clock.addAndGet(11_000);
        assertEquals(1, push.sendTest(TENANT, "ana", "again"));
    }

    @Test
    void offMeansNothingIsStoredWrappedOrSent() {
        WebPushService off = WebPushService.off();
        NotificationStore plain = new InMemoryNotificationStore();

        assertFalse(off.enabled());
        assertSame(plain, off.wrap(plain));
        off.publish(TENANT, "ana", "n1", "title", "/x");
        assertEquals("PUSH_OFF", assertThrows(WebPushService.Refused.class,
                () -> off.subscribe(TENANT, "ana", null, endpoint("a"), "k", "a", "/")).code());
        assertTrue(received.isEmpty());
    }

    private PushTestDevice subscribe(String user, String device) throws Exception {
        PushTestDevice browser = new PushTestDevice();
        push.subscribe(TENANT, user, null, endpoint(device), browser.p256dh(), browser.auth(), "/x/customer/");
        return browser;
    }

    private String endpoint(String device) {
        return "http://127.0.0.1:" + pushService.getAddress().getPort() + "/" + device;
    }

    private void notice(String user) throws InterruptedException {
        bell.insert(new NotificationStore.Notification("n" + clock.incrementAndGet(), TENANT, user, "Hello", null,
                "/", "test", clock.get(), null));
        settle();
    }

    private void settle() throws InterruptedException {
        assertTrue(push.awaitIdle(15_000), "delivery did not finish");
    }

    private static String header(Received request, String name) {
        return request.headers().entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name))
                .map(e -> e.getValue().get(0)).findFirst().orElse(null);
    }

    private long rows(String user) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM npdev_push_subscription WHERE actor_id = '"
                     + user + "'")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** The table as the platform realizes it, unique endpoint included. */
    private void create(InternalTableDefinition table) throws SQLException {
        SqlDialect dialect = proof.dialect();
        Set<String> keyed = new LinkedHashSet<>(table.primaryKey().columns());
        for (InternalIndexDefinition index : table.indexes()) {
            keyed.addAll(index.columns());
        }
        List<String> columns = new ArrayList<>();
        for (InternalColumnDefinition column : table.columns()) {
            String type = switch (column.type()) {
                case TEXT, LARGE_TEXT, JSON_DOCUMENT -> keyed.contains(column.name())
                        ? dialect.keyableTextColumnType() : dialect.portableColumnType("TEXT");
                case TIMESTAMP -> dialect.portableColumnType("TIMESTAMP");
                case INTEGER -> dialect.portableColumnType("INTEGER");
                case BIGINT -> dialect.portableColumnType("BIGINT");
            };
            columns.add(column.name() + " " + type);
        }
        columns.add("PRIMARY KEY (" + String.join(", ", table.primaryKey().columns()) + ")");
        columns.add("UNIQUE (endpoint_hash)");
        execute("CREATE TABLE " + table.name() + " (" + String.join(", ", columns) + ")");
    }

    private record Change(String sql, Object... values) {
    }

    private void addUser(String user) throws SQLException {
        execute("INSERT INTO app_users VALUES (?, ?, ?, 0)", user, TENANT, true);
    }

    private void execute(String sql, Object... values) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                statement.setObject(i + 1, values[i]);
            }
            statement.execute();
        }
    }
}
