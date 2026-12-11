package com.npdev.adapters.signature.x509;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-384 slice 2: the one class that opens a network connection, tested on its own against the fake publisher, so each limit is
 * seen directly and not only through a verdict that could be "unknown" for another reason.
 */
class RevocationFetcherTest {

    private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
    private static FakeRevocationServer server;
    private static FakeRevocationServer.Authority authority;

    @BeforeAll
    static void start() throws IOException {
        server = new FakeRevocationServer(NOW);
        authority = server.authority(TestPki.root("Fetcher Test Root", NOW.minusSeconds(86400), NOW.plusSeconds(86400)), "ca");
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    @BeforeEach
    void healthy() {
        authority.reset();
    }

    private static RevocationFetcher fetcher(int maxBytes, Duration timeout) {
        return new RevocationFetcher(timeout, maxBytes);
    }

    @Test
    void aSmallAnswerIsReturnedAndOneOverTheLimitIsRefused() throws Exception {
        byte[] crl = fetcher(1024 * 1024, Duration.ofSeconds(2)).get(URI.create(authority.crlUrl()));
        assertTrue(crl.length > 0 && crl.length < 1024 * 1024);
        authority.crl = FakeRevocationServer.Behaviour.HUGE;
        assertEquals(2 * 1024 * 1024, fetcher(4 * 1024 * 1024, Duration.ofSeconds(5)).get(URI.create(authority.crlUrl())).length,
                "control: with room for it the same answer is read in full");
        assertThrows(IOException.class, () -> fetcher(1024 * 1024, Duration.ofSeconds(5)).get(URI.create(authority.crlUrl())));
    }

    @Test
    void aRedirectIsAnErrorEvenWhenItPointsAtAGoodAnswer() throws Exception {
        assertTrue(fetcher(1024 * 1024, Duration.ofSeconds(2)).get(URI.create(authority.crlUrl() .replace(".crl", "-real.crl"))).length > 0,
                "control: the redirect target is a real CRL");
        authority.crl = FakeRevocationServer.Behaviour.REDIRECT;
        assertThrows(IOException.class, () -> fetcher(1024 * 1024, Duration.ofSeconds(2)).get(URI.create(authority.crlUrl())));
    }

    @Test
    void onlyHttpAndHttpsAddressesAreCallable() {
        assertTrue(RevocationFetcher.callable(URI.create("http://example.org/ocsp")));
        assertTrue(RevocationFetcher.callable(URI.create("HTTPS://example.org/crl")));
        for (String refused : new String[] {"file:///etc/passwd", "ldap://example.org/cn=x", "ftp://example.org/x.crl",
                "jar:file:///x.jar!/y", "http:///nohost", "/just/a/path"}) {
            assertFalse(RevocationFetcher.callable(URI.create(refused)), refused);
        }
        assertFalse(RevocationFetcher.callable(null));
        assertThrows(IOException.class, () -> fetcher(1024, Duration.ofSeconds(1)).get(URI.create("file:///etc/passwd")));
    }

    @Test
    void aServerThatNeverAnswersEndsAtTheTimeout() {
        authority.crl = FakeRevocationServer.Behaviour.HANG;
        long started = System.nanoTime();
        assertThrows(IOException.class, () -> fetcher(1024 * 1024, Duration.ofMillis(400)).get(URI.create(authority.crlUrl())));
        assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 3000);
    }
}
