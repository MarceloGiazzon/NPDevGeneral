package com.finalexec.notify.webpush;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.logging.Logger;

/**
 * Delivery, off the caller's thread and best effort: the bell already holds the notice. One daemon thread, a bounded
 * queue, no redirects, two retries for a busy or failing push service. An endpoint is never written to the log, only
 * its host.
 */
final class WebPushSender implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(WebPushSender.class.getName());
    private static final int QUEUE_LIMIT = 1000;
    private static final long STALE_AFTER_MS = Duration.ofDays(60).toMillis();

    private final PushSubscriptionStore store;
    private final SubscriberGate gate;
    private final PushEndpointPolicy policy;
    private final VapidKeys keys;
    private final String contact;
    private final LongSupplier clock;
    private final long[] retryDelaysMs;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "npdev-webpush");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicInteger pending = new AtomicInteger();
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    WebPushSender(PushSubscriptionStore store, SubscriberGate gate, PushEndpointPolicy policy, VapidKeys keys,
                  String contact, LongSupplier clock, long[] retryDelaysMs) {
        this.store = store;
        this.gate = gate;
        this.policy = policy;
        this.keys = keys;
        this.contact = contact;
        this.clock = clock;
        this.retryDelaysMs = retryDelaysMs.clone();
    }

    /** Queues one notice for every live subscription of one user. Never blocks, never throws. */
    void send(String tenantId, String actorId, Function<PushSubscription, byte[]> payload) {
        queue(() -> {
            for (PushSubscription subscription : store.listByActor(tenantId, actorId)) {
                // A row made with an older key pair cannot be posted to; the browser renews it on its next visit.
                if (clock.getAsLong() - subscription.lastSeenAtEpochMs() > STALE_AFTER_MS) {
                    store.deleteById(subscription.id());
                } else if (subscription.keyId().equals(keys.keyId())) {
                    SubscriberGate.Verdict verdict = gate.verdict(subscription);
                    if (verdict == SubscriberGate.Verdict.DROP) {
                        store.deleteById(subscription.id());
                    } else if (verdict == SubscriberGate.Verdict.SEND) {
                        post(subscription, payload.apply(subscription), 0);
                    }
                }
            }
        }, 0);
    }

    private void post(PushSubscription subscription, byte[] payload, int attempt) {
        Optional<URI> accepted = policy.accept(subscription.endpoint());
        if (accepted.isEmpty()) {
            store.deleteById(subscription.id()); // the host is no longer allowed
            return;
        }
        URI endpoint = accepted.get();
        String host = endpoint.getHost();
        if (!policy.resolvesOutside(endpoint)) {
            warnOnce(host, "resolves to no public address; nothing was sent");
            return;
        }
        int status;
        try {
            byte[] body = WebPushCrypto.encrypt(payload, WebPushCrypto.fromBase64Url(subscription.p256dh()),
                    WebPushCrypto.fromBase64Url(subscription.auth()));
            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(10))
                    .header("TTL", "86400")
                    .header("Content-Type", "application/octet-stream")
                    .header("Content-Encoding", "aes128gcm")
                    .header("Authorization", keys.authorization(origin(endpoint), contact, clock.getAsLong() / 1000))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();
            status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (GeneralSecurityException | IllegalArgumentException badKeys) {
            store.deleteById(subscription.id());
            return;
        } catch (IOException unreachable) {
            retry(subscription.id(), host, payload, attempt, unreachable.getClass().getSimpleName());
            return;
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
            return;
        }
        if (status >= 200 && status < 300) {
            return;
        }
        if (status == 404 || status == 410) {
            store.deleteById(subscription.id()); // the browser dropped it
        } else if (status == 429 || status >= 500) {
            retry(subscription.id(), host, payload, attempt, "HTTP " + status);
        } else {
            warnOnce(host, "answered HTTP " + status + (status == 401 || status == 403
                    ? " (check notify.webPush.contact and the VAPID keys)" : ""));
        }
    }

    private void retry(String id, String host, byte[] payload, int attempt, String why) {
        if (attempt >= retryDelaysMs.length) {
            warnOnce(host, "could not be reached (" + why + ")");
            return;
        }
        queue(() -> store.findById(id).ifPresent(still -> post(still, payload, attempt + 1)), retryDelaysMs[attempt]);
    }

    private void queue(Runnable task, long delayMs) {
        if (pending.incrementAndGet() > QUEUE_LIMIT) {
            pending.decrementAndGet();
            warnOnce("queue", "is full; a push was not sent (the notice is in the bell)");
            return;
        }
        try {
            worker.schedule(() -> {
                try {
                    task.run();
                } catch (RuntimeException failed) {
                    LOG.warning("web push: delivery failed (" + failed.getClass().getSimpleName() + ")");
                } finally {
                    pending.decrementAndGet();
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException closed) {
            pending.decrementAndGet();
        }
    }

    private void warnOnce(String subject, String what) {
        if (warned.add(subject + " " + what)) {
            LOG.warning("web push: " + subject + " " + what);
        }
    }

    private static String origin(URI endpoint) {
        String scheme = endpoint.getScheme().toLowerCase(java.util.Locale.ROOT);
        int port = endpoint.getPort();
        boolean implied = port == -1 || (port == 443 && scheme.equals("https"));
        return scheme + "://" + endpoint.getHost().toLowerCase(java.util.Locale.ROOT) + (implied ? "" : ":" + port);
    }

    /** For tests: true once nothing is queued, sending or waiting to be retried. */
    boolean awaitIdle(long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (pending.get() > 0) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.sleep(10);
        }
        return true;
    }

    @Override
    public void close() {
        worker.shutdownNow();
    }
}
