package com.npdev.kernel.dbschema;

import static com.npdev.kernel.dbschema.InternalColumnType.INTEGER;
import static com.npdev.kernel.dbschema.InternalColumnType.LARGE_TEXT;
import static com.npdev.kernel.dbschema.InternalColumnType.TEXT;
import static com.npdev.kernel.dbschema.InternalColumnType.TIMESTAMP;

import java.util.List;

/**
 * Web push: one row per browser that asked to be notified. {@code endpoint} is the push service's capability URL
 * (never logged); {@code endpoint_hash} is its SHA-256, so one endpoint has exactly one owner. {@code p256dh} and
 * {@code auth} are the browser's public encryption key and secret. {@code token_version} and {@code session_id} are
 * the sign-in that registered it (NULL when the actor is not an identity user), checked again before every send.
 */
public final class NpdevPushSubscriptionTable {
    public static final String NAME = "npdev_push_subscription";

    private NpdevPushSubscriptionTable() {
    }

    public static InternalTableDefinition definition() {
        return new InternalTableDefinition(
                NAME,
                List.of(
                        InternalColumnDefinition.required("subscription_id", TEXT),
                        InternalColumnDefinition.required("tenant_id", TEXT),
                        InternalColumnDefinition.required("actor_id", TEXT),
                        InternalColumnDefinition.required("endpoint_hash", TEXT),
                        InternalColumnDefinition.required("endpoint", LARGE_TEXT),
                        InternalColumnDefinition.required("p256dh", TEXT),
                        InternalColumnDefinition.required("auth", TEXT),
                        InternalColumnDefinition.optional("token_version", INTEGER),
                        InternalColumnDefinition.optional("session_id", TEXT),
                        InternalColumnDefinition.required("key_id", TEXT),
                        InternalColumnDefinition.optional("home_path", TEXT),
                        InternalColumnDefinition.required("created_at", TIMESTAMP),
                        InternalColumnDefinition.required("last_seen_at", TIMESTAMP)
                ),
                InternalPrimaryKeyDefinition.of("subscription_id"),
                List.of(
                        InternalIndexDefinition.unique("ux_npdev_push_endpoint", "endpoint_hash"),
                        InternalIndexDefinition.index("idx_npdev_push_actor", "tenant_id", "actor_id")
                )
        );
    }
}
