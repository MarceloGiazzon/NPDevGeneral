package com.npdev.kernel.dbschema;

import static com.npdev.kernel.dbschema.InternalColumnType.TEXT;
import static com.npdev.kernel.dbschema.InternalColumnType.TIMESTAMP;

import java.util.List;

/**
 * SURF-7: the refresh tokens issued by a generated app's own OAuth authorization server. Like
 * {@link NpdevApiCredentialTable}, only a SHA-256 hash of the token is stored ({@code token_hash},
 * lower-case hex) -- the raw token is shown to the client once and is then unrecoverable.
 *
 * <p>Rotation: a refresh stamps the old row's {@code replaced_by} with the new hash (one conditional
 * UPDATE, so exactly one concurrent caller wins) and inserts the successor in the same
 * {@code family_id}. Presenting an already-rotated token means reuse: the whole family is revoked
 * ({@code revoked_at}). Instants are UTC.
 */
public final class NpdevOAuthRefreshTokenTable {
    public static final String NAME = "npdev_oauth_refresh_token";

    private NpdevOAuthRefreshTokenTable() {
    }

    public static InternalTableDefinition definition() {
        return new InternalTableDefinition(
                NAME,
                List.of(
                        InternalColumnDefinition.required("token_hash", TEXT),
                        InternalColumnDefinition.required("family_id", TEXT),
                        InternalColumnDefinition.required("client_id", TEXT),
                        InternalColumnDefinition.required("tenant_id", TEXT),
                        InternalColumnDefinition.required("username", TEXT),
                        InternalColumnDefinition.required("scope", TEXT),
                        InternalColumnDefinition.required("created_at", TIMESTAMP),
                        InternalColumnDefinition.required("expires_at", TIMESTAMP),
                        InternalColumnDefinition.optional("last_used_at", TIMESTAMP),
                        InternalColumnDefinition.optional("replaced_by", TEXT),
                        InternalColumnDefinition.optional("revoked_at", TIMESTAMP)
                ),
                InternalPrimaryKeyDefinition.of("token_hash"),
                List.of(
                        InternalIndexDefinition.index("idx_npdev_oauth_refresh_family", "family_id"),
                        InternalIndexDefinition.index("idx_npdev_oauth_refresh_client", "client_id"),
                        InternalIndexDefinition.index("idx_npdev_oauth_refresh_user", "tenant_id", "username")
                )
        );
    }
}
