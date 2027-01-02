package com.finalexec.oauth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SURF-8: the access token is an ordinary app JWT -- same signer and claims as a login token -- with the
 * user's CURRENT roles and token version, the OAuth lifetime, and only for a user who still exists.
 * Run against a real H2 holding the identity tables the roles/version lookups read.
 */
class OAuthAccessTokenMinterTest {

    private static final IdentityPackTableNames TABLES =
            new IdentityPackTableNames("t_users", "t_roles", "t_user_roles", "t_perms");

    private final ObjectMapper mapper = new ObjectMapper();
    private DataSource dataSource;
    private KeyPair keys;
    private OAuthAccessTokenMinter minter;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = OAuthTestSchema.freshH2();
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE t_users (id VARCHAR(64) PRIMARY KEY, tenant_id VARCHAR(64), username VARCHAR(64),"
                    + " active BOOLEAN, token_version INT)");
            s.execute("CREATE TABLE t_roles (id VARCHAR(64) PRIMARY KEY, tenant_id VARCHAR(64), name VARCHAR(64))");
            s.execute("CREATE TABLE t_user_roles (user_id VARCHAR(64), role_id VARCHAR(64), tenant_id VARCHAR(64))");
        }
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keys = generator.generateKeyPair();
        minter = new OAuthAccessTokenMinter(mapper, () -> keys.getPrivate(), "https://rides.example.com",
                "rides-api", () -> dataSource, () -> Optional.of(TABLES));
    }

    private void exec(String sql) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private void addUser(String tenant, String username, boolean active, int tokenVersion, String... roles) throws SQLException {
        String id = tenant + "-" + username;
        exec("INSERT INTO t_users VALUES ('" + id + "','" + tenant + "','" + username + "'," + active + "," + tokenVersion + ")");
        for (String role : roles) {
            String roleId = tenant + "-" + role;
            exec("MERGE INTO t_roles KEY(id) VALUES ('" + roleId + "','" + tenant + "','" + role + "')");
            exec("INSERT INTO t_user_roles VALUES ('" + id + "','" + roleId + "','" + tenant + "')");
        }
    }

    private JsonNode verifiedClaims(String jwt) throws Exception {
        String[] parts = jwt.split("\\.");
        assertEquals(3, parts.length);
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initVerify(keys.getPublic());
        signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8));
        assertTrue(signature.verify(Base64.getUrlDecoder().decode(parts[2])), "signed with the app's key");
        assertEquals("RS256", mapper.readTree(Base64.getUrlDecoder().decode(parts[0])).get("alg").asText());
        return mapper.readTree(Base64.getUrlDecoder().decode(parts[1]));
    }

    @Test
    void mintsAnOrdinaryAppJwtWithTheUsersCurrentRolesTokenVersionAndTheOAuthLifetime() throws Exception {
        addUser("acme", "ana", true, 7, "Driver", "Staff");
        String jwt = minter.mint("acme", "ana", 7, Duration.ofMinutes(45), "c-1", "g-1").orElseThrow();
        JsonNode claims = verifiedClaims(jwt);
        assertEquals("ana", claims.get("sub").asText());
        assertEquals("acme", claims.get("tenant_id").asText());
        assertEquals(Set.of("Driver", "Staff"), new TreeSet<>(mapper.convertValue(claims.get("roles"), List.class)));
        assertEquals(7, claims.get("tv").asInt());
        assertEquals("https://rides.example.com", claims.get("iss").asText());
        assertEquals("rides-api", claims.get("aud").asText());
        assertEquals(45 * 60, claims.get("exp").asLong() - claims.get("iat").asLong());
    }

    @Test
    void rolesAreReadFreshOnEveryMintAndAGrantFromBeforeASignOutGetsNothing() throws Exception {
        addUser("acme", "ana", true, 1, "Driver");
        JsonNode first = verifiedClaims(minter.mint("acme", "ana", 1, Duration.ofMinutes(5), "c-1", "g-1").orElseThrow());
        assertEquals(1, first.get("tv").asInt());
        exec("DELETE FROM t_user_roles");
        JsonNode second = verifiedClaims(minter.mint("acme", "ana", 1, Duration.ofMinutes(5), "c-1", "g-1").orElseThrow());
        assertEquals(List.of("USER"), mapper.convertValue(second.get("roles"), List.class),
                "a role taken away is gone from the next token; only the baseline every account has stays");
        // Ending the person's sessions (or a password change) bumps the version.
        exec("UPDATE t_users SET token_version = 2 WHERE username = 'ana'");
        assertTrue(minter.mint("acme", "ana", 1, Duration.ofMinutes(5), "c-1", "g-1").isEmpty(), "the old grant is dead");
        assertEquals(2, minter.tokenVersion("acme", "ana").orElseThrow());
        assertTrue(minter.mint("acme", "ana", 2, Duration.ofMinutes(5), "c-1", "g-1").isPresent(), "a new grant works");
    }

    @Test
    void aUnknownOrDisabledUserGetsNoToken() throws Exception {
        addUser("acme", "off", false, 0, "Driver");
        assertTrue(minter.mint("acme", "off", 0, Duration.ofMinutes(5), "c-1", "g-1").isEmpty());
        assertTrue(minter.mint("acme", "nobody", 0, Duration.ofMinutes(5), "c-1", "g-1").isEmpty());
        assertTrue(minter.tokenVersion("acme", "off").isEmpty());
        addUser("other", "ana", true, 0);
        assertTrue(minter.mint("acme", "ana", 0, Duration.ofMinutes(5), "c-1", "g-1").isEmpty(), "the tenant is part of the identity");
    }

    @Test
    void aMissingKeyTablesOrDataSourceIsAFaultNotAUserWhoIsGone() throws Exception {
        addUser("acme", "ana", true, 0);
        OAuthAccessTokenMinter noKey = new OAuthAccessTokenMinter(mapper, () -> null, "i", "a", () -> dataSource,
                () -> Optional.of(TABLES));
        assertThrows(IllegalStateException.class, () -> noKey.mint("acme", "ana", 0, Duration.ofMinutes(5), "c-1", "g-1"));
        OAuthAccessTokenMinter noPack = new OAuthAccessTokenMinter(mapper, () -> keys.getPrivate(), "i", "a",
                () -> dataSource, Optional::empty);
        assertThrows(IllegalStateException.class, () -> noPack.mint("acme", "ana", 0, Duration.ofMinutes(5), "c-1", "g-1"));
        OAuthAccessTokenMinter noDb = new OAuthAccessTokenMinter(mapper, () -> keys.getPrivate(), "i", "a",
                () -> null, () -> Optional.of(TABLES));
        assertThrows(IllegalStateException.class, () -> noDb.mint("acme", "ana", 0, Duration.ofMinutes(5), "c-1", "g-1"));
        OAuthAccessTokenMinter badTables = new OAuthAccessTokenMinter(mapper, () -> keys.getPrivate(), "i", "a",
                () -> dataSource, () -> Optional.of(new IdentityPackTableNames("missing", "r", "ur", "p")));
        IllegalStateException fault = assertThrows(IllegalStateException.class,
                () -> badTables.mint("acme", "ana", 0, Duration.ofMinutes(5), "c-1", "g-1"));
        assertFalse(fault.getMessage().contains("ana"), "no user data in the fault message");
    }

    @Test
    void theSigningKeyIsLoadedLazilyAndAMissingPathIsNullNotAnError() {
        assertEquals(null, OAuthWiring.lazyKey("").get());
        assertEquals(null, OAuthWiring.lazyKey(null).get());
        assertThrows(RuntimeException.class, () -> OAuthWiring.lazyKey("file:/no/such/key.pem").get());
    }
}
