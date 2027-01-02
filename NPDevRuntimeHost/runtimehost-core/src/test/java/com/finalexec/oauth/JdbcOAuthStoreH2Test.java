package com.finalexec.oauth;

import com.finalexec.oauth.OAuthStore.ClientConnection;
import com.finalexec.oauth.OAuthStore.OAuthClient;
import com.finalexec.oauth.OAuthStore.RefreshRow;
import com.npdev.kernel.dbschema.InternalColumnDefinition;
import com.npdev.kernel.dbschema.InternalTableDefinition;
import com.npdev.kernel.dbschema.NpdevInternalTables;
import com.npdev.kernel.dbschema.NpdevOAuthRefreshTokenTable;
import com.npdev.kernel.storage.sql.H2Dialect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SURF-7: {@link JdbcOAuthStore} against a real H2. The two tables are created from the Kernel
 * dbschema definitions themselves (the same logical-to-dialect mapping the schema realization uses),
 * never from hand-written DDL, so the store's SQL is proven against the registry's columns, types,
 * nullability and indexes.
 */
class JdbcOAuthStoreH2Test {

    private static final Instant T0 = Instant.parse("2026-12-21T10:00:00Z");

    private DataSource dataSource;
    private JdbcOAuthStore store;
    private TimeZone originalZone;

    @BeforeEach
    void setUp() throws Exception {
        originalZone = TimeZone.getDefault();
        dataSource = new UrlDataSource("jdbc:h2:mem:oauth-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        OAuthTestSchema.createOAuthTables(dataSource);
        store = new JdbcOAuthStore(dataSource);
    }

    @AfterEach
    void restoreZone() {
        TimeZone.setDefault(originalZone);
    }

    private static OAuthClient client(String id, Instant createdAt) {
        return new OAuthClient(id, null, "Claude", List.of("https://claude.ai/api/mcp/auth_callback"), createdAt, null);
    }

    private static RefreshRow refresh(String hash, String family, String clientId, String user, Instant created,
                                      Instant expires) {
        return new RefreshRow(hash, family, clientId, "acme", user, "mcp offline_access", created, expires,
                null, null, null);
    }

    @Test
    void bothTablesAreRegisteredInTheKernelRegistry() {
        List<String> names = NpdevInternalTables.all().stream().map(InternalTableDefinition::name).toList();
        assertTrue(names.contains("npdev_oauth_client"), names.toString());
        assertTrue(names.contains("npdev_oauth_refresh_token"), names.toString());
    }

    @Test
    void aRegisteredClientIsFoundWithEveryField() {
        OAuthClient registered = new OAuthClient("c-1", "acme", "Claude", List.of("https://a.example/cb", "https://b.example/cb"),
                T0, null);
        store.register(registered);

        OAuthClient found = store.findClient("c-1").orElseThrow();
        assertEquals(registered, found);
        assertEquals(1L, store.countClients());
        assertTrue(store.findClient("nope").isEmpty());
    }

    @Test
    void aClientWithNoTenantKeepsItNullAndAKnownIdCannotBeRegisteredTwice() {
        store.register(client("c-1", T0));
        assertNull(store.findClient("c-1").orElseThrow().tenantId());
        assertThrows(IllegalStateException.class, () -> store.register(client("c-1", T0)));
        assertEquals(1L, store.countClients());
    }

    @Test
    void touchClientStampsLastUsedAt() {
        store.register(client("c-1", T0));
        store.touchClient("c-1", T0.plusSeconds(90));
        assertEquals(T0.plusSeconds(90), store.findClient("c-1").orElseThrow().lastUsedAt());
    }

    @Test
    void aRefreshRowRoundTripsAndIsLiveUntilItExpires() {
        store.register(client("c-1", T0));
        RefreshRow row = refresh("h1", "fam-1", "c-1", "ann", T0, T0.plusSeconds(3600));
        store.insertRefresh(row);

        RefreshRow found = store.findRefresh("h1").orElseThrow();
        assertEquals(row, found);
        assertTrue(found.live(T0.plusSeconds(10)));
        assertFalse(found.live(T0.plusSeconds(3600)), "expired at expiresAt");
        assertTrue(store.findRefresh("missing").isEmpty());
        assertThrows(IllegalStateException.class, () -> store.insertRefresh(row), "token_hash is the primary key");
    }

    @Test
    void markRotatedSucceedsOnceAndThenNever() {
        store.register(client("c-1", T0));
        store.insertRefresh(refresh("h1", "fam-1", "c-1", "ann", T0, T0.plusSeconds(3600)));

        assertTrue(store.markRotated("h1", "h2", T0.plusSeconds(5)));
        assertFalse(store.markRotated("h1", "h3", T0.plusSeconds(6)), "second rotation of the same row is reuse");
        assertFalse(store.markRotated("unknown", "h4", T0), "an unknown hash rotates nothing");

        RefreshRow rotated = store.findRefresh("h1").orElseThrow();
        assertEquals("h2", rotated.replacedBy());
        assertEquals(T0.plusSeconds(5), rotated.lastUsedAt());
        assertFalse(rotated.live(T0.plusSeconds(10)), "a rotated row is no longer live");
    }

    @Test
    void aRevokedRowCannotBeRotated() {
        store.register(client("c-1", T0));
        store.insertRefresh(refresh("h1", "fam-1", "c-1", "ann", T0, T0.plusSeconds(3600)));
        store.revokeFamily("fam-1", T0.plusSeconds(1));

        assertFalse(store.markRotated("h1", "h2", T0.plusSeconds(2)));
        assertNull(store.findRefresh("h1").orElseThrow().replacedBy());
    }

    @Test
    void ofManyConcurrentRotationsExactlyOneWins() throws Exception {
        store.register(client("c-1", T0));
        store.insertRefresh(refresh("h1", "fam-1", "c-1", "ann", T0, T0.plusSeconds(3600)));
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                String successor = "next-" + i;
                Callable<Boolean> attempt = () -> {
                    start.await();
                    return store.markRotated("h1", successor, T0.plusSeconds(5));
                };
                results.add(pool.submit(attempt));
            }
            start.countDown();
            int winners = 0;
            for (Future<Boolean> result : results) {
                if (result.get()) {
                    winners++;
                }
            }
            assertEquals(1, winners, "the conditional UPDATE lets exactly one caller rotate the row");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aFamilyIsActiveUntilEveryRowOfItIsRevokedOrExpired() {
        store.register(client("c-1", T0));
        store.insertRefresh(refresh("a1", "fam-a", "c-1", "ann", T0, T0.plusSeconds(3600)));
        assertTrue(store.isFamilyActive("fam-a", T0.plusSeconds(10)));
        assertTrue(store.markRotated("a1", "a2", T0.plusSeconds(5)));
        store.insertRefresh(refresh("a2", "fam-a", "c-1", "ann", T0, T0.plusSeconds(3600)));
        assertTrue(store.isFamilyActive("fam-a", T0.plusSeconds(10)), "rotation keeps the connection");
        assertFalse(store.isFamilyActive("fam-a", T0.plusSeconds(3600)), "expired");
        assertFalse(store.isFamilyActive("fam-x", T0), "unknown");
        store.revokeUserClient("acme", "ann", "c-1", T0.plusSeconds(20));
        assertFalse(store.isFamilyActive("fam-a", T0.plusSeconds(21)));
    }

    @Test
    void revokeFamilyRevokesOnlyThatFamilyAndOnlyOnce() {
        store.register(client("c-1", T0));
        store.insertRefresh(refresh("a1", "fam-a", "c-1", "ann", T0, T0.plusSeconds(3600)));
        store.insertRefresh(refresh("a2", "fam-a", "c-1", "ann", T0, T0.plusSeconds(3600)));
        store.insertRefresh(refresh("b1", "fam-b", "c-1", "ann", T0, T0.plusSeconds(3600)));

        assertEquals(2, store.revokeFamily("fam-a", T0.plusSeconds(7)));
        assertEquals(0, store.revokeFamily("fam-a", T0.plusSeconds(8)), "already revoked rows are not touched again");
        assertEquals(T0.plusSeconds(7), store.findRefresh("a1").orElseThrow().revokedAt());
        assertNull(store.findRefresh("b1").orElseThrow().revokedAt());
    }

    @Test
    void revokeUserClientRevokesThatUsersRowsForThatClientOnly() {
        store.register(client("c-1", T0));
        store.register(client("c-2", T0));
        store.insertRefresh(refresh("ann-c1", "f1", "c-1", "ann", T0, T0.plusSeconds(3600)));
        store.insertRefresh(refresh("ann-c2", "f2", "c-2", "ann", T0, T0.plusSeconds(3600)));
        store.insertRefresh(refresh("bob-c1", "f3", "c-1", "bob", T0, T0.plusSeconds(3600)));

        assertEquals(1, store.revokeUserClient("acme", "ann", "c-1", T0.plusSeconds(3)));
        assertTrue(store.findRefresh("ann-c1").orElseThrow().revokedAt() != null);
        assertNull(store.findRefresh("ann-c2").orElseThrow().revokedAt());
        assertNull(store.findRefresh("bob-c1").orElseThrow().revokedAt());
    }

    @Test
    void connectionsOfGroupsLiveRowsByClientForOneUser() {
        store.register(new OAuthClient("c-1", null, "Claude", List.of("https://a.example/cb"), T0, null));
        store.register(new OAuthClient("c-2", null, "Other app", List.of("https://b.example/cb"), T0, null));
        Instant now = T0.plusSeconds(100);
        store.insertRefresh(new RefreshRow("r1", "f1.v1", "c-1", "acme", "ann", "mcp", T0.plusSeconds(10),
                T0.plusSeconds(3600), T0.plusSeconds(20), null, null));
        store.insertRefresh(new RefreshRow("r2", "f1.v1", "c-1", "acme", "ann", "mcp", T0.plusSeconds(30),
                T0.plusSeconds(3600), T0.plusSeconds(60), null, null));
        // not connections: rotated, revoked, expired, another user, another tenant
        store.insertRefresh(new RefreshRow("r3", "f1.v1", "c-1", "acme", "ann", "mcp", T0, T0.plusSeconds(3600),
                null, "r1", null));
        store.insertRefresh(new RefreshRow("r4", "f2.v1", "c-2", "acme", "ann", "mcp", T0, T0.plusSeconds(3600),
                null, null, T0.plusSeconds(1)));
        store.insertRefresh(new RefreshRow("r5", "f3.v1", "c-2", "acme", "ann", "mcp", T0, T0.plusSeconds(50),
                null, null, null));
        store.insertRefresh(new RefreshRow("r6", "f4.v1", "c-2", "acme", "bob", "mcp", T0, T0.plusSeconds(3600),
                null, null, null));
        store.insertRefresh(new RefreshRow("r7", "f5.v1", "c-2", "other", "ann", "mcp", T0, T0.plusSeconds(3600),
                null, null, null));
        // given before the user's sessions were ended (version 0), and under a version that only ends in "1"
        store.insertRefresh(new RefreshRow("r8", "f6.v0", "c-2", "acme", "ann", "mcp", T0, T0.plusSeconds(3600),
                null, null, null));
        store.insertRefresh(new RefreshRow("r9", "f7.v11", "c-2", "acme", "ann", "mcp", T0, T0.plusSeconds(3600),
                null, null, null));

        List<ClientConnection> connections = store.connectionsOf("acme", "ann", 1, now);

        assertEquals(1, connections.size(), connections.toString());
        ClientConnection claude = connections.get(0);
        assertEquals("c-1", claude.clientId());
        assertEquals("Claude", claude.clientName());
        assertEquals(T0.plusSeconds(10), claude.connectedAt(), "first created of the live rows");
        assertEquals(T0.plusSeconds(60), claude.lastUsedAt(), "latest use of the live rows");
        assertEquals(List.of(), store.connectionsOf("acme", "nobody", 1, now));
        assertEquals(11, store.findRefresh("r9").orElseThrow().tokenVersion());
        assertEquals(-1, refresh("x", "no-version", "c-1", "ann", T0, T0).tokenVersion(), "never a current version");
        assertEquals(7, refresh("x", OAuthStore.newFamilyId(7), "c-1", "ann", T0, T0).tokenVersion());
    }

    @Test
    void deleteStaleClientsKeepsClientsWithALiveRefreshRowOrCreatedRecently() {
        Instant now = T0.plusSeconds(10_000);
        Instant cutoff = T0.plusSeconds(1_000);
        store.register(client("old-unused", T0));
        store.register(client("old-live", T0));
        store.register(client("old-only-revoked", T0));
        store.register(client("old-only-expired", T0));
        store.register(client("old-only-rotated", T0));
        store.register(client("young-unused", T0.plusSeconds(5_000)));
        store.insertRefresh(refresh("live", "f1", "old-live", "ann", T0, now.plusSeconds(3600)));
        store.insertRefresh(new RefreshRow("revoked", "f2", "old-only-revoked", "acme", "ann", "mcp", T0,
                now.plusSeconds(3600), null, null, T0.plusSeconds(1)));
        store.insertRefresh(refresh("expired", "f3", "old-only-expired", "ann", T0, now.minusSeconds(1)));
        store.insertRefresh(new RefreshRow("rotated", "f4", "old-only-rotated", "acme", "ann", "mcp", T0,
                now.plusSeconds(3600), null, "next", null));

        assertEquals(4, store.deleteStaleClients(cutoff, now));

        assertTrue(store.findClient("old-live").isPresent());
        assertTrue(store.findClient("young-unused").isPresent());
        assertTrue(store.findClient("old-unused").isEmpty());
        assertTrue(store.findClient("old-only-revoked").isEmpty());
        assertTrue(store.findClient("old-only-expired").isEmpty());
        assertTrue(store.findClient("old-only-rotated").isEmpty());
        assertEquals(2L, store.countClients());
    }

    @Test
    void instantsAreStoredInUtcWhateverTheJvmZoneIs() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("America/Sao_Paulo"));
        store.register(client("c-1", T0));
        store.insertRefresh(refresh("h1", "fam-1", "c-1", "ann", T0, T0.plusSeconds(3600)));

        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT CAST(created_at AS VARCHAR(40)) FROM npdev_oauth_client")) {
            assertTrue(rs.next());
            assertTrue(rs.getString(1).startsWith("2026-12-21 10:00:00"), "UTC wall clock, was " + rs.getString(1));
        }
        assertEquals(T0, store.findClient("c-1").orElseThrow().createdAt());
        assertEquals(T0.plusSeconds(3600), store.findRefresh("h1").orElseThrow().expiresAt());
    }

    @Test
    void theRefreshTableHasNoColumnThatCouldHoldARawToken() {
        List<String> columns = NpdevOAuthRefreshTokenTable.definition().columns().stream()
                .map(InternalColumnDefinition::name).toList();
        assertTrue(columns.contains("token_hash"));
        assertFalse(columns.contains("token"), columns.toString());
        assertFalse(columns.contains("refresh_token"), columns.toString());
    }

    @Test
    void valuesLongerThanTheirBoundOrBlankAreRefusedBeforeTheDatabase() {
        String tooLongKey = "k".repeat(JdbcOAuthStore.MAX_KEY_LENGTH + 1);
        assertThrows(IllegalArgumentException.class, () -> store.register(client(tooLongKey, T0)));
        assertThrows(IllegalArgumentException.class, () -> store.register(
                new OAuthClient("c-1", null, "n".repeat(JdbcOAuthStore.MAX_CLIENT_NAME_LENGTH + 1),
                        List.of("https://a.example/cb"), T0, null)));
        assertThrows(IllegalArgumentException.class, () -> store.register(
                new OAuthClient("c-2", null, " ", List.of("https://a.example/cb"), T0, null)));
        assertThrows(IllegalArgumentException.class, () -> store.insertRefresh(new RefreshRow("h", "f", "c", "acme",
                "ann", "s".repeat(JdbcOAuthStore.MAX_SCOPE_LENGTH + 1), T0, T0.plusSeconds(1), null, null, null)));
        assertThrows(IllegalArgumentException.class, () -> store.insertRefresh(
                refresh("h", "f", "c", "u".repeat(JdbcOAuthStore.MAX_KEY_LENGTH + 1), T0, T0.plusSeconds(1))));
        assertEquals(0L, store.countClients());
        assertEquals(JdbcOAuthStore.MAX_KEY_LENGTH,
                Integer.parseInt(H2Dialect.INSTANCE.keyableTextColumnType().replaceAll("\\D", "")),
                "the key bound is the width the dialect realizes keyed text columns with");
    }

    /** The same minimal DataSource the other runtimehost-core H2 tests use. */
    private static final class UrlDataSource implements DataSource {
        private final String url;

        private UrlDataSource(String url) {
            this.url = url;
        }

        @Override public Connection getConnection() throws SQLException { return DriverManager.getConnection(url); }
        @Override public Connection getConnection(String u, String p) throws SQLException { return DriverManager.getConnection(url, u, p); }
        @Override public java.io.PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(java.io.PrintWriter out) { }
        @Override public void setLoginTimeout(int seconds) { }
        @Override public int getLoginTimeout() { return 0; }
        @Override public java.util.logging.Logger getParentLogger() { return java.util.logging.Logger.getLogger(getClass().getName()); }
        @Override public <T> T unwrap(Class<T> iface) { return null; }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }
}
