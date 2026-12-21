package com.npdev.kernel.dbschema;

import static com.npdev.kernel.dbschema.InternalColumnType.JSON_DOCUMENT;
import static com.npdev.kernel.dbschema.InternalColumnType.TEXT;
import static com.npdev.kernel.dbschema.InternalColumnType.TIMESTAMP;

import java.util.List;

/**
 * SURF-7: the OAuth clients a generated app's own authorization server has registered (RFC 7591
 * dynamic client registration, as claude.ai's custom connector performs it). One row per
 * {@code client_id}; {@code redirect_uris} holds the registered URIs as a JSON array. Instants are
 * UTC. A client with no live {@link NpdevOAuthRefreshTokenTable} row is stale and is swept.
 *
 * <p>Authorization codes and pending consents are NOT stored here: they live in memory
 * ({@code OAuthEphemeralStore}) -- see accepted boundary "OAuth authorization codes are in-memory".
 */
public final class NpdevOAuthClientTable {
    public static final String NAME = "npdev_oauth_client";

    private NpdevOAuthClientTable() {
    }

    public static InternalTableDefinition definition() {
        return new InternalTableDefinition(
                NAME,
                List.of(
                        InternalColumnDefinition.required("client_id", TEXT),
                        InternalColumnDefinition.optional("tenant_id", TEXT),
                        InternalColumnDefinition.required("client_name", TEXT),
                        InternalColumnDefinition.required("redirect_uris", JSON_DOCUMENT),
                        InternalColumnDefinition.required("created_at", TIMESTAMP),
                        InternalColumnDefinition.optional("last_used_at", TIMESTAMP)
                ),
                InternalPrimaryKeyDefinition.of("client_id"),
                List.of()
        );
    }
}
