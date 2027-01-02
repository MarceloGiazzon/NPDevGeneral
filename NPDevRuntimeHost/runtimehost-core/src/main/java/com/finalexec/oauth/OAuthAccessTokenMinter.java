package com.finalexec.oauth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.auth.JwtSigner;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.runtime.support.IdentityRoleLookup;

import javax.sql.DataSource;
import java.security.PrivateKey;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Supplier;

/**
 * SURF-8: mints the access token the token endpoint hands out -- an app JWT (same signer, claims and
 * verification as a login token) MARKED as an AI assistant's ({@link com.finalexec.auth.McpTokenClaims}), so
 * it opens the MCP endpoint only and ends with its connection; with the user's roles and token version read
 * fresh, and the OAuth-configured lifetime.
 *
 * <p>The signer's lifetime is fixed per instance, so one is built per call (a few microseconds; the
 * private key is parsed once). The user must still exist and be active in the identity pack, and still
 * have the token version the grant was given under: a refresh for a deleted or disabled user, or one
 * whose sessions were ended since, ends the family ({@link Optional#empty()}). A missing signing
 * key, a missing identity pack or a database fault is NOT "user gone": it throws, so the caller answers
 * 503 and revokes nothing.
 */
public final class OAuthAccessTokenMinter implements OAuthServerController.AccessTokenMinter {

    private final ObjectMapper objectMapper;
    private final Supplier<PrivateKey> privateKey;
    private final String issuer;
    private final String audience;
    private final Supplier<DataSource> dataSource;
    private final Supplier<Optional<IdentityPackTableNames>> identityTables;

    /**
     * @param privateKey     lazily loaded signing key; may return null when none is configured
     * @param dataSource     lazily resolved; may return null when the app has no JDBC DataSource
     * @param identityTables the identity pack's table names from the CURRENT model
     */
    public OAuthAccessTokenMinter(ObjectMapper objectMapper, Supplier<PrivateKey> privateKey, String issuer,
                                  String audience, Supplier<DataSource> dataSource,
                                  Supplier<Optional<IdentityPackTableNames>> identityTables) {
        this.objectMapper = objectMapper;
        this.privateKey = privateKey;
        this.issuer = issuer;
        this.audience = audience;
        this.dataSource = dataSource;
        this.identityTables = identityTables;
    }

    @Override
    public OptionalInt tokenVersion(String tenantId, String username) {
        return activeVersion(requireDataSource(), requireTables(), tenantId, username);
    }

    @Override
    public Optional<String> mint(String tenantId, String username, int grantVersion, Duration lifetime, String clientId,
                                 String grantId) {
        PrivateKey key = privateKey.get();
        if (key == null) {
            throw new IllegalStateException("oauth: npdev.auth.jwt.private-key-path is not configured");
        }
        IdentityPackTableNames tables = requireTables();
        DataSource ds = requireDataSource();
        OptionalInt current = activeVersion(ds, tables, tenantId, username);
        if (current.isEmpty() || current.getAsInt() != grantVersion) {
            return Optional.empty();
        }
        Set<String> roles = IdentityRoleLookup.rolesFor(ds, tables, tenantId, username);
        JwtSigner signer = new JwtSigner(objectMapper, key, issuer, audience, lifetime.toSeconds());
        // The version that was checked is the one signed: a sign-out from here on refuses this token too.
        return Optional.of(signer.signMcp(tenantId, username, roles, grantVersion, clientId, grantId));
    }

    private IdentityPackTableNames requireTables() {
        return identityTables.get().orElseThrow(
                () -> new IllegalStateException("oauth: the model has no identity pack"));
    }

    private DataSource requireDataSource() {
        DataSource ds = dataSource.get();
        if (ds == null) {
            throw new IllegalStateException("oauth: the app has no JDBC DataSource");
        }
        return ds;
    }

    /** The active user's token version, read in the same statement: a fault throws, it is never "version 0". */
    private static OptionalInt activeVersion(DataSource ds, IdentityPackTableNames tables, String tenantId,
                                             String username) {
        String sql = "SELECT token_version FROM " + tables.usersTable()
                + " WHERE username = ? AND tenant_id = ? AND active = ?";
        try (Connection connection = ds.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, username);
            statement.setString(2, tenantId == null || tenantId.isBlank() ? "default" : tenantId);
            statement.setBoolean(3, true);
            try (ResultSet rs = statement.executeQuery()) {
                // getInt answers 0 for a NULL column, the version of a user nobody has signed out yet.
                return rs.next() ? OptionalInt.of(rs.getInt(1)) : OptionalInt.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("oauth: user lookup failed (SQLState " + e.getSQLState() + ")", e);
        }
    }
}
