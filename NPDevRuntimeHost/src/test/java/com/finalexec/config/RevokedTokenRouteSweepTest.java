package com.finalexec.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.auth.JwtSigner;
import com.finalexec.controlpanel.DeactivatedUserAccessFilter;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.generated.runtime.config.RuntimeApiKeyAuthFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.classreading.CachingMetadataReaderFactory;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import javax.sql.DataSource;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SEC-APPS-4: a token ended by a password change, a sign-out or "sign out everywhere" must not reach ANY handler as a
 * signed-in person. Many controllers, filters and guards read the claims attribute themselves instead of going through
 * the context resolver (which is what checks revocation), so the check has to hold before dispatch. This walks every
 * mapped route of every controller on the classpath through the real filters, so a new controller is covered the day
 * it is written.
 */
class RevokedTokenRouteSweepTest {

    private static final String TENANT = "acme";
    private static final String ISSUER = "npdev-test";

    private final ObjectMapper json = new ObjectMapper();
    private JwtBearerAuthFilter signIn;
    private DeactivatedUserAccessFilter accountGate;
    private String revokedByVersion;
    private String revokedBySession;
    private String current;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp(@TempDir Path keys) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        Path publicKey = Files.writeString(keys.resolve("public.pem"), "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(pair.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----\n");

        DataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:revoked-sweep-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE identity_users (id UUID PRIMARY KEY, tenant_id VARCHAR(64), username VARCHAR(64),"
                    + " active BOOLEAN, token_version INT)");
            s.execute("CREATE TABLE identity_user_sessions (id UUID PRIMARY KEY, tenant_id VARCHAR(64),"
                    + " session_id VARCHAR(64), user_id UUID, created_at TIMESTAMP, last_seen_at TIMESTAMP,"
                    + " user_agent VARCHAR(300), ip_address VARCHAR(64), revoked_at TIMESTAMP)");
            s.execute("INSERT INTO identity_users VALUES (RANDOM_UUID(), 'acme', 'ana', TRUE, 1)");
            s.execute("INSERT INTO identity_user_sessions VALUES (RANDOM_UUID(), 'acme', 'ended-device', RANDOM_UUID(),"
                    + " CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 'x', '10.0.0.1', CURRENT_TIMESTAMP)");
        }
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put("identity::User", new CompiledConcept("User", "User", "identity_users", List.of()));
        concepts.put("identity::Role", new CompiledConcept("Role", "Role", "identity_roles", List.of()));
        concepts.put("identity::UserRole", new CompiledConcept("UserRole", "UserRole", "identity_user_roles", List.of()));
        concepts.put("identity::UserRolePermission", new CompiledConcept(
                "UserRolePermission", "UserRolePermission", "identity_user_role_permissions", List.of()));
        concepts.put("identity::UserSession",
                new CompiledConcept("UserSession", "UserSession", "identity_user_sessions", List.of()));

        ObjectProvider<DataSource> dataSources = mock(ObjectProvider.class);
        when(dataSources.getIfAvailable()).thenReturn(dataSource);
        signIn = new JwtBearerAuthFilter(json, new DefaultResourceLoader(), ISSUER, ISSUER, publicKey.toString());
        accountGate = new DeactivatedUserAccessFilter(dataSources,
                new ModelHolder(new CompiledModel("test", "1.0.0", concepts)));

        JwtSigner signer = new JwtSigner(json, pair.getPrivate(), ISSUER, ISSUER, 600);
        revokedByVersion = signer.sign(TENANT, "ana", List.of("ADMIN"), 0);
        revokedBySession = signer.sign(TENANT, "ana", List.of("ADMIN"), 1, "ended-device");
        current = signer.sign(TENANT, "ana", List.of("ADMIN"), 1);
    }

    private record Route(String method, String path) {
    }

    /** What reached the handler: nothing (refused), an anonymous request, or a signed-in one. */
    private enum Reached { REFUSED, ANONYMOUS, SIGNED_IN }

    private Reached send(Route route, String token, boolean asCookie) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(route.method(), route.path());
        if (asCookie) {
            request.setCookies(new Cookie("npdev_jwt", token));
            request.addHeader("X-NPDev-Request", "1");
        } else {
            request.addHeader("Authorization", "Bearer " + token);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        Reached[] reached = {Reached.REFUSED};
        FilterChain handler = (req, res) -> reached[0] =
                req.getAttribute(RuntimeApiKeyAuthFilter.CLAIMS_ATTRIBUTE) == null ? Reached.ANONYMOUS : Reached.SIGNED_IN;
        signIn.doFilter(request, response, (req, res) -> accountGate.doFilter(req, res, handler));
        return reached[0];
    }

    private static List<Route> allRoutes() throws Exception {
        // Read from the class files, not through component scanning: a controller that is switched on only by a
        // property (sign-in mode, a feature) is still one this gate has to cover.
        PathMatchingResourcePatternResolver resources = new PathMatchingResourcePatternResolver();
        CachingMetadataReaderFactory metadata = new CachingMetadataReaderFactory(resources);
        Set<Route> routes = new LinkedHashSet<>();
        for (String basePackage : new String[] {"com/finalexec", "com/npdev/generated"}) {
            for (Resource candidate : resources.getResources("classpath*:" + basePackage + "/**/*.class")) {
                MetadataReader reader = metadata.getMetadataReader(candidate);
                if (!reader.getAnnotationMetadata().isAnnotated(Controller.class.getName())
                        || candidate.getURL().toString().contains("/test/")) {
                    continue;
                }
                Class<?> type = Class.forName(reader.getClassMetadata().getClassName(), false,
                        RevokedTokenRouteSweepTest.class.getClassLoader());
                RequestMapping onClass = AnnotatedElementUtils.findMergedAnnotation(type, RequestMapping.class);
                for (Method method : type.getDeclaredMethods()) {
                    RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                    if (mapping == null) {
                        continue;
                    }
                    for (String prefix : paths(onClass)) {
                        for (String suffix : paths(mapping)) {
                            String path = (prefix + "/" + suffix).replaceAll("\\{[^}]*}", "x").replaceAll("\\*+", "x")
                                    .replaceAll("/{2,}", "/");
                            path = path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
                            RequestMethod[] verbs = mapping.method().length > 0
                                    ? mapping.method() : new RequestMethod[] {RequestMethod.GET};
                            for (RequestMethod verb : verbs) {
                                routes.add(new Route(verb.name(), path));
                            }
                        }
                    }
                }
            }
        }
        return new ArrayList<>(routes);
    }

    private static String[] paths(RequestMapping mapping) {
        return mapping == null || mapping.path().length == 0 ? new String[] {""} : mapping.path();
    }

    @Test
    void noRouteTakesARevokedTokenAsASignedInPerson() throws Exception {
        List<Route> routes = allRoutes();
        assertTrue(routes.size() > 50, "the walk found the controllers: " + routes.size());
        for (String known : List.of("/api/auth/sessions", "/api/auth/sessions/x", "/api/auth/session-token",
                "/api/auth/change-password", "/api/oauth/connections")) {
            assertTrue(routes.stream().anyMatch(route -> route.path().equals(known)), "the walk covers " + known);
        }

        List<String> accepted = new ArrayList<>();
        for (Route route : routes) {
            for (String revoked : new String[] {revokedByVersion, revokedBySession}) {
                for (boolean asCookie : new boolean[] {false, true}) {
                    if (send(route, revoked, asCookie) == Reached.SIGNED_IN) {
                        accepted.add(route.method() + " " + route.path() + (asCookie ? " (cookie)" : ""));
                        break;
                    }
                }
            }
        }
        assertEquals(List.of(), accepted.stream().distinct().toList(),
                "these routes still take a revoked token as a signed-in person");
    }

    /** The good case: the gate refuses revoked tokens, not everybody. */
    @Test
    void aCurrentTokenStillReachesTheHandlersSignedIn() throws Exception {
        assertEquals(Reached.SIGNED_IN, send(new Route("GET", "/api/auth/sessions"), current, false));
        assertEquals(Reached.SIGNED_IN, send(new Route("GET", "/api/auth/sessions"), current, true));
        assertEquals(Reached.SIGNED_IN, send(new Route("POST", "/api/auth/change-password"), current, true));
    }

    /** A browser that still holds a revoked cookie can open pages (as a stranger), so it can reach the sign-in page. */
    @Test
    void aRevokedCookieDoesNotBlockTheSignInPage() throws Exception {
        assertEquals(Reached.ANONYMOUS, send(new Route("GET", "/login.html"), revokedByVersion, true));
        assertEquals(Reached.ANONYMOUS, send(new Route("GET", "/api/auth/oauth/google/authorize"), revokedByVersion, true));
        assertEquals(Reached.ANONYMOUS, send(new Route("POST", "/api/auth/logout"), revokedByVersion, true));
    }
}
