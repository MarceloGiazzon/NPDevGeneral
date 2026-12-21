package com.finalexec.oauth;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * SURF-7: persistence port for the OAuth clients and refresh tokens of the app's own authorization
 * server (the tables are {@code npdev_oauth_client} and {@code npdev_oauth_refresh_token}, defined
 * by the Kernel dbschema package; {@link JdbcOAuthStore} is the implementation). Authorization codes
 * and pending consents are NOT persisted -- see {@link OAuthEphemeralStore}.
 *
 * <p>A refresh token is only ever stored as the SHA-256 hex of its value ({@code tokenHash}); callers
 * hash before they call, and no method here sees or returns a raw token.
 */
public interface OAuthStore {

    /** A registered client (RFC 7591). {@code tenantId} and {@code lastUsedAt} may be null. */
    record OAuthClient(String clientId, String tenantId, String clientName, List<String> redirectUris,
                       Instant createdAt, Instant lastUsedAt) { }

    /** One refresh token row. {@code replacedBy} is set once rotated; {@code revokedAt} once revoked. */
    record RefreshRow(String tokenHash, String familyId, String clientId, String tenantId, String username,
                      String scope, Instant createdAt, Instant expiresAt, Instant lastUsedAt,
                      String replacedBy, Instant revokedAt) {
        /** Usable for a refresh right now: not revoked, not rotated, not expired. */
        public boolean live(Instant now) {
            return revokedAt == null && replacedBy == null && expiresAt.isAfter(now);
        }
    }

    /** One line of "Connected apps": a client the user has a live refresh token for. */
    record ClientConnection(String clientId, String clientName, Instant connectedAt, Instant lastUsedAt) { }

    OAuthClient register(OAuthClient client);

    Optional<OAuthClient> findClient(String clientId);

    void touchClient(String clientId, Instant at);

    void insertRefresh(RefreshRow row);

    Optional<RefreshRow> findRefresh(String tokenHash);

    /**
     * Atomically marks {@code oldHash} as replaced by {@code newHash}: ONE conditional UPDATE (only
     * a row that is neither rotated nor revoked), so of several concurrent callers exactly one gets
     * {@code true}. That is what makes refresh-token reuse detection race-free.
     */
    boolean markRotated(String oldHash, String newHash, Instant at);

    /** Revokes every still-unrevoked row of a token family; returns the number of rows revoked. */
    int revokeFamily(String familyId, Instant at);

    /** Revokes every unrevoked row of one user for one client ("Disconnect"); returns the rows revoked. */
    int revokeUserClient(String tenantId, String username, String clientId, Instant at);

    /** The clients this user has a live refresh token for, one entry per client (oldest connect, latest use). */
    List<ClientConnection> connectionsOf(String tenantId, String username, Instant now);

    /** Deletes clients created before {@code olderThan} that have no live refresh row; returns how many. */
    int deleteStaleClients(Instant olderThan, Instant now);

    long countClients();
}
