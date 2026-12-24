package com.finalexec.oauth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * SURF-7: in-memory, expiring, single-use storage for pending consents (10 min) and authorization
 * codes (60 s). Accepted boundary: a code must be redeemed on the instance that issued it
 * ({@code ledger/boundaries/} and {@code docs/ACCEPTED_BOUNDARIES.md}). Entries expire on read and a
 * daemon thread sweeps the expired ones every 60 s.
 */
public final class OAuthEphemeralStore implements AutoCloseable {

    public static final Duration CONSENT_TTL = Duration.ofMinutes(10);
    public static final Duration CODE_TTL = Duration.ofSeconds(60);
    static final int MAX_PENDING = 10_000;

    /** Parked authorize request. {@code claimedBy} = "tenant/username" of the first reader, or null. */
    public record PendingConsent(String consentId, String clientId, String clientName, String redirectUri,
                                 String codeChallenge, String state, String scope, String resource,
                                 String claimedBy, Instant expiresAt) {
        PendingConsent claim(String who) {
            return new PendingConsent(consentId, clientId, clientName, redirectUri, codeChallenge, state, scope,
                    resource, who, expiresAt);
        }
    }

    /** {@code tokenVersion} is the person's when they said "Allow": a code from before a sign-out is dead. */
    public record AuthCode(String code, String clientId, String redirectUri, String codeChallenge,
                           String tenantId, String username, String scope, String resource, Instant expiresAt,
                           int tokenVersion) { }

    private final Map<String, PendingConsent> consents = new ConcurrentHashMap<>();
    private final Map<String, AuthCode> codes = new ConcurrentHashMap<>();
    private final Clock clock;
    private final ScheduledExecutorService sweeper;

    public OAuthEphemeralStore(Clock clock) {
        this.clock = clock;
        this.sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "npdev-oauth-sweep");
            t.setDaemon(true);
            return t;
        });
        sweeper.scheduleAtFixedRate(this::sweep, 60, 60, TimeUnit.SECONDS);
    }

    public Instant now() {
        return clock.instant();
    }

    /** False when too many requests are pending (caller answers 503). */
    public boolean park(PendingConsent p) {
        if (consents.size() >= MAX_PENDING) {
            sweep();
            if (consents.size() >= MAX_PENDING) {
                return false;
            }
        }
        consents.put(p.consentId(), p);
        return true;
    }

    /**
     * Read a pending consent as {@code who}. The first reader claims it; anyone else gets empty
     * (the API answers 404). Expired entries are removed and read as empty.
     */
    public Optional<PendingConsent> claim(String consentId, String who) {
        PendingConsent result = consents.computeIfPresent(consentId, (id, p) -> {
            if (!p.expiresAt().isAfter(now())) {
                return null;
            }
            return p.claimedBy() == null ? p.claim(who) : p;
        });
        return result != null && who.equals(result.claimedBy()) ? Optional.of(result) : Optional.empty();
    }

    /** Remove and return, only for the claimer (the POST deletes the consent on first use). */
    public Optional<PendingConsent> takeConsent(String consentId, String who) {
        PendingConsent p = consents.get(consentId);
        if (p == null || !who.equals(p.claimedBy()) || !consents.remove(consentId, p)) {
            return Optional.empty();
        }
        return p.expiresAt().isAfter(now()) ? Optional.of(p) : Optional.empty();
    }

    public void putCode(AuthCode c) {
        codes.put(c.code(), c);
    }

    /** Single use: removed on first call, whatever happens next. */
    public Optional<AuthCode> takeCode(String code) {
        if (code == null) {
            return Optional.empty();
        }
        AuthCode c = codes.remove(code);
        return c != null && c.expiresAt().isAfter(now()) ? Optional.of(c) : Optional.empty();
    }

    void sweep() {
        Instant n = now();
        consents.values().removeIf(p -> !p.expiresAt().isAfter(n));
        codes.values().removeIf(c -> !c.expiresAt().isAfter(n));
    }

    /** Entries currently held, expired or not (for the sweep test). */
    int size() {
        return consents.size() + codes.size();
    }

    @Override
    public void close() {
        sweeper.shutdownNow();
    }
}
