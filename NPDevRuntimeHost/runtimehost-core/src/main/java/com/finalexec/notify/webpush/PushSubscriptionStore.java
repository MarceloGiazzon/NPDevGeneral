package com.finalexec.notify.webpush;

import java.util.List;
import java.util.Optional;

/** Storage of push subscriptions. Everything a person can trigger is scoped by tenant AND actor. */
interface PushSubscriptionStore {

    /** Across users on purpose: an endpoint belongs to one row only, and the caller checks who owns it. */
    Optional<PushSubscription> findByEndpointHash(String endpointHash);

    Optional<PushSubscription> findById(String id);

    /** Replaces any row with the same endpoint. */
    void save(PushSubscription subscription);

    /** This user's rows, most recently seen first. */
    List<PushSubscription> listByActor(String tenantId, String actorId);

    /** Removes the row only when it is this user's; anything else is left alone, silently. */
    void delete(String tenantId, String actorId, String endpointHash);

    void deleteById(String id);
}
