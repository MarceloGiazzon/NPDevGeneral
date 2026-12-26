package com.finalexec.notify.webpush;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Used when the application keeps nothing on disk ({@code npdev.storage.mode=in-memory}). */
final class InMemoryPushSubscriptionStore implements PushSubscriptionStore {

    private final Map<String, PushSubscription> byHash = new LinkedHashMap<>();

    @Override
    public synchronized Optional<PushSubscription> findByEndpointHash(String endpointHash) {
        return Optional.ofNullable(byHash.get(endpointHash));
    }

    @Override
    public synchronized Optional<PushSubscription> findById(String id) {
        return byHash.values().stream().filter(s -> s.id().equals(id)).findFirst();
    }

    @Override
    public synchronized void save(PushSubscription subscription) {
        byHash.put(subscription.endpointHash(), subscription);
    }

    @Override
    public synchronized List<PushSubscription> listByActor(String tenantId, String actorId) {
        List<PushSubscription> out = new ArrayList<>();
        for (PushSubscription s : byHash.values()) {
            if (s.tenantId().equals(tenantId) && s.actorId().equals(actorId)) {
                out.add(s);
            }
        }
        out.sort(Comparator.comparingLong(PushSubscription::lastSeenAtEpochMs).reversed());
        return out;
    }

    @Override
    public synchronized void delete(String tenantId, String actorId, String endpointHash) {
        PushSubscription s = byHash.get(endpointHash);
        if (s != null && s.tenantId().equals(tenantId) && s.actorId().equals(actorId)) {
            byHash.remove(endpointHash);
        }
    }

    @Override
    public synchronized void deleteById(String id) {
        byHash.values().removeIf(s -> s.id().equals(id));
    }
}
