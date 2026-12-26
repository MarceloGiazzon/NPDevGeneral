package com.finalexec.notify.webpush;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.notify.NotificationStore;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.kernel.ExecutionContext;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Web push: the application's notices reach a person's phone or computer while the app is closed. Off unless the
 * application turns it on, and then this object is the only door: every method takes the tenant and actor the caller
 * resolved from the REQUEST, and touches only that user's subscriptions.
 */
public final class WebPushService implements AutoCloseable {

    public static final int MAX_DEVICES_PER_USER = 10;
    private static final long TEST_EVERY_MS = 10_000;
    private static final int MAX_TITLE = 200;
    private static final int MAX_LINK = 1000;
    private static final Pattern HOME = Pattern.compile("/(x|npdev-business-ui)/[A-Za-z0-9_./-]{0,180}");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Logger LOG = Logger.getLogger(WebPushService.class.getName());

    /** What the application configured. {@code toString} leaves the private key out. */
    public record Settings(String vapidPublicKey, String vapidPrivateKey, String keyFile, String contact,
                           String allowedHosts) {
        @Override
        public String toString() {
            return "Settings[keyFile=" + keyFile + ", contact=" + contact + ", allowedHosts=" + allowedHosts + "]";
        }
    }

    /** A request this service will not serve; {@code code} is the machine-readable reason. */
    public static final class Refused extends RuntimeException {
        private final int status;
        private final String code;

        Refused(int status, String code) {
            super(code, null, false, false);
            this.status = status;
            this.code = code;
        }

        public int status() {
            return status;
        }

        public String code() {
            return code;
        }
    }

    private final VapidKeys keys;
    private final PushSubscriptionStore store;
    private final SubscriberGate gate;
    private final PushEndpointPolicy policy;
    private final LongSupplier clock;
    private final WebPushSender sender;
    private final Map<String, Long> lastTest = new ConcurrentHashMap<>();

    private WebPushService() {
        this.keys = null;
        this.store = null;
        this.gate = null;
        this.policy = null;
        this.clock = null;
        this.sender = null;
    }

    WebPushService(VapidKeys keys, PushSubscriptionStore store, SubscriberGate gate, PushEndpointPolicy policy,
                   String contact, LongSupplier clock, long[] retryDelaysMs) {
        this.keys = keys;
        this.store = store;
        this.gate = gate;
        this.policy = policy;
        this.clock = clock;
        this.sender = new WebPushSender(store, gate, policy, keys, contact, clock, retryDelaysMs);
    }

    public static WebPushService off() {
        return new WebPushService();
    }

    /**
     * The service of an application that turned web push on. {@code dataSource} is null when nothing is persisted.
     * Keys that cannot be loaded leave web push OFF with an error in the log; the application still starts.
     */
    public static WebPushService start(Settings settings, DataSource dataSource, Supplier<CompiledModel> model) {
        VapidKeys keys;
        try {
            keys = VapidKeys.load(settings.vapidPublicKey(), settings.vapidPrivateKey(), Path.of(settings.keyFile()));
        } catch (IOException | GeneralSecurityException | RuntimeException failed) {
            LOG.severe("web push is OFF: its keys could not be loaded: " + failed.getMessage());
            return off();
        }
        String contact = settings.contact() == null ? "" : settings.contact().trim();
        if (contact.isEmpty()) {
            LOG.warning("web push: no notify.webPush.contact is set; some push services refuse messages without one");
        }
        List<String> extraHosts = settings.allowedHosts() == null
                ? List.of() : Arrays.asList(settings.allowedHosts().split(","));
        PushSubscriptionStore store = dataSource == null
                ? new InMemoryPushSubscriptionStore() : new JdbcPushSubscriptionStore(dataSource);
        SubscriberGate gate = dataSource == null || model == null ? SubscriberGate.OPEN
                : SubscriberGate.overUserTables(dataSource, () -> IdentityPackTableNames.tryResolve(model.get()));
        return new WebPushService(keys, store, gate, new PushEndpointPolicy(extraHosts, null), contact,
                System::currentTimeMillis, new long[] {2_000, 30_000});
    }

    public boolean enabled() {
        return keys != null;
    }

    /** The key browsers subscribe with, or null when off. */
    public String publicKey() {
        return keys == null ? null : keys.publicKey();
    }

    /**
     * An opaque mark of one user, so that a browser can tell that the person now signed in is not the one it
     * subscribed for, without keeping their name.
     */
    public String ownerTag(String tenantId, String actorId) {
        byte[] digest = sha256("npdev-push\n" + tenant(tenantId) + "\n" + actorId);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest).substring(0, 22);
    }

    /** Stores (or refreshes) one browser for the calling user. */
    public void subscribe(String tenantId, String actorId, String sessionId, String endpoint, String p256dh,
                          String auth, String home) {
        requireEnabled();
        String tenant = tenant(tenantId);
        if (policy.accept(endpoint).isEmpty()) {
            LOG.warning("web push: refused a subscription for host '" + hostForLog(endpoint) + "' (a push service "
                    + "that is not listed goes in npdev.notify.web-push.allowed-hosts)");
            throw new Refused(400, "PUSH_ENDPOINT_REFUSED");
        }
        try {
            WebPushCrypto.publicKey(WebPushCrypto.fromBase64Url(p256dh == null ? "" : p256dh));
            if (auth == null || WebPushCrypto.fromBase64Url(auth).length != WebPushCrypto.AUTH_BYTES) {
                throw new Refused(400, "PUSH_KEYS_INVALID");
            }
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw new Refused(400, "PUSH_KEYS_INVALID");
        }
        String hash = endpointHash(endpoint);
        Optional<PushSubscription> existing = store.findByEndpointHash(hash);
        boolean mine = existing.map(s -> s.tenantId().equals(tenant) && s.actorId().equals(actorId)).orElse(false);
        // Another user's row moves only to a caller who proves to be that same browser: it holds the same two keys.
        if (existing.isPresent() && !mine
                && !(existing.get().p256dh().equals(p256dh) && existing.get().auth().equals(auth))) {
            throw new Refused(409, "PUSH_ENDPOINT_TAKEN");
        }
        long now = clock.getAsLong();
        store.save(new PushSubscription(mine ? existing.get().id() : UUID.randomUUID().toString(), tenant, actorId,
                hash, endpoint, p256dh, auth, gate.tokenVersion(tenant, actorId), sessionId, keys.keyId(),
                safeHome(home), mine ? existing.get().createdAtEpochMs() : now, now));
        List<PushSubscription> devices = store.listByActor(tenant, actorId);
        for (int i = MAX_DEVICES_PER_USER; i < devices.size(); i++) {
            store.deleteById(devices.get(i).id());
        }
    }

    /** Removes the calling user's row for this endpoint; says nothing about anybody else's. */
    public void unsubscribe(String tenantId, String actorId, String endpoint) {
        requireEnabled();
        if (endpoint != null && endpoint.length() <= PushEndpointPolicy.MAX_LENGTH) {
            store.delete(tenant(tenantId), actorId, endpointHash(endpoint));
        }
    }

    /** A test notice to the caller's OWN devices, at most one every ten seconds. Returns how many there are. */
    public int sendTest(String tenantId, String actorId, String title) {
        requireEnabled();
        String tenant = tenant(tenantId);
        long now = clock.getAsLong();
        boolean[] allowed = {false};
        lastTest.compute(tenant + "\n" + actorId, (user, last) -> {
            allowed[0] = last == null || now - last >= TEST_EVERY_MS;
            return allowed[0] ? Long.valueOf(now) : last;
        });
        if (!allowed[0]) {
            throw new Refused(429, "PUSH_TEST_TOO_SOON");
        }
        int devices = store.listByActor(tenant, actorId).size();
        publish(tenant, actorId, UUID.randomUUID().toString(), title, null);
        return devices;
    }

    /**
     * Sends one notice to every device of one user: its title and where a tap leads, never its body (a lock screen is
     * not private). Returns at once; delivery happens in the background.
     */
    public void publish(String tenantId, String recipient, String notificationId, String title, String link) {
        if (!enabled() || recipient == null || recipient.isBlank()) {
            return;
        }
        String shown = shorten(title);
        sender.send(tenant(tenantId), recipient, subscription -> payload(notificationId, shown,
                isLocalLink(link) ? link : subscription.homePath()));
    }

    /** The store the rest of the application writes notices to; unchanged when web push is off. */
    public NotificationStore wrap(NotificationStore store) {
        return enabled() ? new PushingNotificationStore(store, this) : store;
    }

    @Override
    public void close() {
        if (sender != null) {
            sender.close();
        }
    }

    /** For tests. */
    boolean awaitIdle(long timeoutMs) throws InterruptedException {
        return sender.awaitIdle(timeoutMs);
    }

    static String endpointHash(String endpoint) {
        return HexFormat.of().formatHex(sha256(endpoint));
    }

    private void requireEnabled() {
        if (!enabled()) {
            throw new Refused(404, "PUSH_OFF");
        }
    }

    private static byte[] payload(String id, String title, String link) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("id", id);
        message.put("title", title);
        message.put("link", link);
        try {
            return JSON.writeValueAsBytes(message);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String shorten(String title) {
        if (title == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        title.codePoints().map(c -> Character.isISOControl(c) ? ' ' : c).limit(MAX_TITLE).forEach(out::appendCodePoint);
        return out.toString();
    }

    /** A path on this same application: one leading slash, no backslash, no control characters. */
    private static boolean isLocalLink(String link) {
        return link != null && link.length() <= MAX_LINK && link.startsWith("/") && !link.startsWith("//")
                && link.indexOf('\\') < 0 && link.chars().noneMatch(c -> Character.isISOControl(c));
    }

    private static String safeHome(String home) {
        return home != null && HOME.matcher(home).matches() && !home.contains("..") ? home : "/";
    }

    private static String tenant(String tenantId) {
        return ExecutionContext.of(tenantId, null).tenantId();
    }

    private static String hostForLog(String endpoint) {
        try {
            String host = java.net.URI.create(endpoint).getHost();
            return host == null ? "?" : host.substring(0, Math.min(host.length(), 100));
        } catch (RuntimeException notAnAddress) {
            return "?";
        }
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
