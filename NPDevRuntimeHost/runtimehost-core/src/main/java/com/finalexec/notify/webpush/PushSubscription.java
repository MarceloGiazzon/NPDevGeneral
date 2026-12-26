package com.finalexec.notify.webpush;

/**
 * One browser's push subscription, owned by one user of one tenant. {@code endpoint}, {@code p256dh} and
 * {@code auth} come from the browser and are secrets of that browser: they are never listed by any API or logged.
 *
 * @param tokenVersion the user's identity {@code token_version} when subscribed, null when the actor has no identity
 *                     row; a later bump ("sign out everywhere", password reset) drops the subscription
 * @param sessionId    the sign-in that subscribed, when the app tracks sessions; revoking it drops the subscription
 * @param keyId        which VAPID key pair the browser subscribed with
 * @param homePath     the app page the person subscribed from, used when a notice has no link of its own
 */
record PushSubscription(String id, String tenantId, String actorId, String endpointHash, String endpoint,
                        String p256dh, String auth, Integer tokenVersion, String sessionId, String keyId,
                        String homePath, long createdAtEpochMs, long lastSeenAtEpochMs) {

    /** Keeps the secrets out of any accidental string rendering. */
    @Override
    public String toString() {
        return "PushSubscription[" + id + "]";
    }
}
