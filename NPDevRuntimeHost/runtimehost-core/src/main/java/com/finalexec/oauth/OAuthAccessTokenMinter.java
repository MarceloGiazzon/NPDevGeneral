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
import java.util.Set;
import java.util.function.Supplier;

/**
 * SURF-8: mints the access token the token endpoint hands out -- an ORDINARY app JWT (same signer,
 * claims and verification as a login token), with the user's roles and token version read fresh, and
 * the OAuth-configured lifetime.
 *
 * <p>The signer's lifetime is fixed per instance, so one is built per call (a few microseconds; the
 * private key is parsed once). The user must still exist and be active in the identity pack: a
 * refresh for a deleted or disabled user ends the family ({@link Optional#empty()}). A missing signing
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
    public Optional<String> mint(String tenantId, String username, Duration lifetime) {
        PrivateKey key = privateKey.get();
        if (key == null) {
            throw new IllegalStateException("oauth: npdev.auth.jwt.private-key-path is not configured");
        }
        DataSource ds = dataSource.get();
        IdentityPackTableNames tables = identityTables.get().orElseThrow(
                () -> new IllegalStateException("oauth: the model has no identity pack"));
        if (ds == null) {
            throw new IllegalStateException("oauth: the app has no JDBC DataSource");
        }
        if (!isActiveUser(ds, tables, tenantId, username)) {
            return Optional.empty();
        }
        Set<String> roles = IdentityRoleLookup.rolesFor(ds, tables, tenantId, username);
        int tokenVersion = IdentityRoleLookup.tokenVersion(ds, tables, tenantId, username);
        JwtSigner signer = new JwtSigner(objectMapper, key, issuer, audience, lifetime.toSeconds());
        return Optional.of(signer.sign(tenantId, username, roles, tokenVersion));
    }

    private static boolean isActiveUser(DataSource ds, IdentityPackTableNames tables, String tenantId, String username) {
        String sql = "SELECT 1 FROM " + tables.usersTable() + " WHERE username = ? AND tenant_id = ? AND active = TRUE";
        try (Connection connection = ds.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, username);
            statement.setString(2, tenantId == null || tenantId.isBlank() ? "default" : tenantId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("oauth: user lookup failed (SQLState " + e.getSQLState() + ")", e);
        }
    }
}
