package com.finalexec.oauth;

import jakarta.servlet.http.HttpServletRequest;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** Test support for SURF-8: the fakes behind the OAuth controllers' small interfaces. */
final class OAuthTestKit {

    static final String BASE = "https://rides.example.com";
    static final Instant T0 = Instant.parse("2026-12-21T10:00:00Z");
    /** Header the fake caller resolver reads: {@code tenant/username}. */
    static final String USER_HEADER = "X-Test-User";

    private OAuthTestKit() {
    }

    /** A clock the test moves by hand. */
    static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    static final class FakeSettings implements OAuthServerController.Settings {
        volatile boolean enabled = true;
        volatile int accessMinutes = 60;
        volatile int refreshDays = 30;
        volatile List<String> extras = List.of();
        volatile boolean cimd = false;

        @Override
        public boolean enabled() {
            return enabled;
        }

        @Override
        public int accessTokenMinutes() {
            return accessMinutes;
        }

        @Override
        public int refreshTokenDays() {
            return refreshDays;
        }

        @Override
        public List<String> extraRedirectUris() {
            return extras;
        }

        @Override
        public String resourceName() {
            return "ride.hailing";
        }

        @Override
        public boolean cimdEnabled() {
            return cimd;
        }
    }

    record AuditEntry(String action, String tenant, String user, Map<String, Object> details) {
    }

    static final class RecordingAudit implements OAuthServerController.Audit {
        final List<AuditEntry> entries = new CopyOnWriteArrayList<>();

        @Override
        public void record(String action, String tenantId, String username, Map<String, Object> details) {
            entries.add(new AuditEntry(action, tenantId, username, details));
        }

        List<AuditEntry> of(String action) {
            return entries.stream().filter(e -> e.action().equals(action)).toList();
        }
    }

    /**
     * Mints {@code access.<user>.<n>.<minutes>}; users in {@link #gone} are "deleted"; {@link #signOutEverywhere}
     * moves a user's token version on; {@link #failure} simulates a fault.
     */
    static final class FakeMinter implements OAuthServerController.AccessTokenMinter {
        final Set<String> gone = new HashSet<>();
        volatile RuntimeException failure;
        private final Map<String, Integer> versions = new ConcurrentHashMap<>();
        private final AtomicInteger issued = new AtomicInteger();

        void signOutEverywhere(String who) {
            versions.merge(who, 1, Integer::sum);
        }

        @Override
        public OptionalInt tokenVersion(String tenantId, String username) {
            if (failure != null) {
                throw failure;
            }
            String who = tenantId + "/" + username;
            return gone.contains(who) ? OptionalInt.empty() : OptionalInt.of(versions.getOrDefault(who, 0));
        }

        @Override
        public Optional<String> mint(String tenantId, String username, int grantVersion, Duration lifetime,
                                     String clientId, String grantId) {
            OptionalInt current = tokenVersion(tenantId, username);
            if (current.isEmpty() || current.getAsInt() != grantVersion) {
                return Optional.empty();
            }
            return Optional.of("access." + tenantId + "." + username + "." + issued.incrementAndGet() + "."
                    + lifetime.toMinutes());
        }
    }

    static final class FixedBaseUrl implements OAuthServerController.BaseUrl {
        @Override
        public String of(HttpServletRequest request) {
            return BASE;
        }
    }

    record TestCaller(String tenantId, String username, List<String> toolTitles)
            implements OAuthConsentApiController.Caller {
    }

    /** Reads {@value #USER_HEADER} ({@code tenant/username}); absent = nobody is signed in. */
    static final class HeaderCallers implements OAuthConsentApiController.CallerResolver {
        static final List<String> TOOLS = List.of("List my rides", "Get a ride", "Dashboard: Today");

        @Override
        public Optional<OAuthConsentApiController.Caller> current(HttpServletRequest request) {
            String value = request.getHeader(USER_HEADER);
            if (value == null || !value.contains("/")) {
                return Optional.empty();
            }
            int slash = value.indexOf('/');
            return Optional.of(new TestCaller(value.substring(0, slash), value.substring(slash + 1), TOOLS));
        }
    }
}
