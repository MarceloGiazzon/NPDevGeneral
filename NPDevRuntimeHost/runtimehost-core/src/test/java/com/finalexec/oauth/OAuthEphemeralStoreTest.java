package com.finalexec.oauth;

import com.finalexec.oauth.OAuthEphemeralStore.AuthCode;
import com.finalexec.oauth.OAuthEphemeralStore.PendingConsent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SURF-7: expiry, single use, first-reader claim and the sweep of the in-memory OAuth store. */
class OAuthEphemeralStoreTest {

    private static final Instant T0 = Instant.parse("2026-12-21T10:00:00Z");

    private MutableClock clock;
    private OAuthEphemeralStore store;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(T0);
        store = new OAuthEphemeralStore(clock);
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    private PendingConsent consent(String id) {
        return new PendingConsent(id, "client-1", "Claude", "https://claude.ai/cb", "challenge", "state-1",
                "mcp", null, null, T0.plus(OAuthEphemeralStore.CONSENT_TTL));
    }

    private AuthCode code(String value) {
        return new AuthCode(value, "client-1", "https://claude.ai/cb", "challenge", "acme", "ann", "mcp", null,
                T0.plus(OAuthEphemeralStore.CODE_TTL), 0);
    }

    @Test
    void anAuthorizationCodeIsSingleUse() {
        store.putCode(code("code-1"));

        assertEquals("ann", store.takeCode("code-1").orElseThrow().username());
        assertTrue(store.takeCode("code-1").isEmpty(), "a second redemption finds nothing");
        assertTrue(store.takeCode("never-issued").isEmpty());
        assertTrue(store.takeCode(null).isEmpty());
    }

    @Test
    void anExpiredCodeIsGoneAndStillConsumed() {
        store.putCode(code("code-1"));
        clock.advance(OAuthEphemeralStore.CODE_TTL.plusSeconds(1));

        assertTrue(store.takeCode("code-1").isEmpty(), "expired");
        assertEquals(0, store.size(), "the failed attempt removed it");
    }

    @Test
    void aCodeIsStillGoodJustBeforeItsExpiry() {
        store.putCode(code("code-1"));
        clock.advance(OAuthEphemeralStore.CODE_TTL.minusSeconds(1));

        assertTrue(store.takeCode("code-1").isPresent());
    }

    @Test
    void theFirstReaderClaimsAConsentAndNobodyElseCanSeeIt() {
        assertTrue(store.park(consent("consent-1")));

        assertEquals("acme/ann", store.claim("consent-1", "acme/ann").orElseThrow().claimedBy());
        assertTrue(store.claim("consent-1", "acme/ann").isPresent(), "the claimer may read it again");
        assertTrue(store.claim("consent-1", "acme/bob").isEmpty(), "another user gets nothing");
        assertTrue(store.claim("unknown", "acme/ann").isEmpty());
    }

    @Test
    void onlyTheClaimerCanTakeAConsentAndOnlyOnce() {
        store.park(consent("consent-1"));

        assertTrue(store.takeConsent("consent-1", "acme/ann").isEmpty(), "not claimed yet");
        store.claim("consent-1", "acme/ann");
        assertTrue(store.takeConsent("consent-1", "acme/bob").isEmpty(), "not the claimer");
        assertEquals("client-1", store.takeConsent("consent-1", "acme/ann").orElseThrow().clientId());
        assertTrue(store.takeConsent("consent-1", "acme/ann").isEmpty(), "single use");
        assertTrue(store.claim("consent-1", "acme/ann").isEmpty(), "gone after the POST");
    }

    @Test
    void anExpiredConsentCannotBeClaimedOrTaken() {
        store.park(consent("consent-1"));
        store.claim("consent-1", "acme/ann");
        clock.advance(OAuthEphemeralStore.CONSENT_TTL.plusSeconds(1));

        assertTrue(store.takeConsent("consent-1", "acme/ann").isEmpty());
        assertTrue(store.claim("consent-1", "acme/ann").isEmpty());
        assertEquals(0, store.size(), "reading an expired consent removes it");
    }

    @Test
    void theSweepRemovesExpiredEntriesAndKeepsLiveOnes() {
        store.park(consent("consent-1"));
        store.putCode(code("code-1"));
        clock.advance(OAuthEphemeralStore.CODE_TTL.plusSeconds(1));
        store.putCode(new AuthCode("code-2", "client-1", "https://claude.ai/cb", "challenge", "acme", "ann", "mcp",
                null, clock.instant().plus(OAuthEphemeralStore.CODE_TTL), 0));
        assertEquals(3, store.size());

        store.sweep();

        assertEquals(2, store.size(), "the 60 s code expired, the consent and the new code did not");
        assertTrue(store.takeCode("code-2").isPresent());
        assertTrue(store.claim("consent-1", "acme/ann").isPresent());
    }

    @Test
    void parkingIsRefusedWhenTooManyConsentsArePending() {
        for (int i = 0; i < OAuthEphemeralStore.MAX_PENDING; i++) {
            assertTrue(store.park(consent("c-" + i)));
        }
        assertFalse(store.park(consent("one-too-many")), "the caller answers 503");

        clock.advance(OAuthEphemeralStore.CONSENT_TTL.plus(Duration.ofSeconds(1)));
        assertTrue(store.park(consent("after-expiry")), "a full store sweeps expired entries before refusing");
    }

    /** A clock the test moves by hand. */
    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
