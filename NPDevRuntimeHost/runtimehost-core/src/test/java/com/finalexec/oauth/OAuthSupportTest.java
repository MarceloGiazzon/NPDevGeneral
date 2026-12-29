package com.finalexec.oauth;

import com.npdev.kernel.audit.AuditRecord;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.AuditQuery;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.DestructionAwareBeanPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SURF-8: the base URL helper, the audit adapter and the wiring's failure modes. */
class OAuthSupportTest {

    // ------------------------------------------------------------------ PublicBaseUrl

    private static MockHttpServletRequest request(String scheme, String host, int port) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/");
        request.setScheme(scheme);
        request.setServerName(host);
        request.setServerPort(port);
        return request;
    }

    @Test
    void theConfiguredPublicBaseUrlWinsAndLosesItsTrailingSlash() {
        PublicBaseUrl base = new PublicBaseUrl("https://rides.example.com/");
        assertEquals("https://rides.example.com", base.of(request("http", "10.0.0.5", 8080)));
        assertEquals("https://rides.example.com:8443", new PublicBaseUrl(" https://rides.example.com:8443// ")
                .of(request("http", "10.0.0.5", 8080)));
    }

    /** An app with these environment variables and nothing else. */
    private static PublicBaseUrl hosted(String configured, Map<String, String> environment) {
        return new PublicBaseUrl(configured, environment::get);
    }

    @Test
    void withoutAConfiguredUrlOnlyALoopbackRequestNamesTheAddressAndDefaultPortsAreOmitted() {
        PublicBaseUrl base = hosted("", Map.of());
        assertEquals("http://localhost:8080", base.of(request("http", "localhost", 8080)));
        assertEquals("http://127.0.0.1:9000", base.of(request("http", "127.0.0.1", 9000)));
        assertEquals("http://[::1]:8080", base.of(request("http", "[::1]", 8080)));
        assertEquals("https://localhost", base.of(request("https", "localhost", 443)));
        assertEquals("http://localhost", base.of(request("http", "localhost", 80)));
        assertEquals("https://localhost:80", base.of(request("https", "localhost", 80)));
        assertTrue(base.fixed().isEmpty());
    }

    @Test
    void aHostHeaderThatIsNotLoopbackIsNeverPublished() {
        PublicBaseUrl base = hosted("", Map.of());
        for (String spoofed : new String[] {"evil.example", "localhost.evil.example", "127.0.0.1.evil.example",
                "10.0.0.5", "192.168.1.10", "0.0.0.0", "rides.example.com"}) {
            assertNull(base.of(request("https", spoofed, 443)), spoofed);
        }
    }

    @Test
    void theHostingProvidersOwnVariableNamesTheAddressWhateverTheHostHeaderSays() {
        Map<Map<String, String>, String> providers = new LinkedHashMap<>();
        providers.put(Map.of("RENDER_EXTERNAL_URL", "https://rides.onrender.com"), "https://rides.onrender.com");
        providers.put(Map.of("RAILWAY_PUBLIC_DOMAIN", "rides.up.railway.app"), "https://rides.up.railway.app");
        providers.put(Map.of("FLY_APP_NAME", "rides"), "https://rides.fly.dev");
        providers.put(Map.of("KOYEB_PUBLIC_DOMAIN", "rides-org-1a2b.koyeb.app"), "https://rides-org-1a2b.koyeb.app");
        providers.put(Map.of("WEBSITE_HOSTNAME", "rides.azurewebsites.net"), "https://rides.azurewebsites.net");
        providers.put(Map.of("CONTAINER_APP_NAME", "rides",
                "CONTAINER_APP_ENV_DNS_SUFFIX", "calm-1a2b.westeurope.azurecontainerapps.io"),
                "https://rides.calm-1a2b.westeurope.azurecontainerapps.io");
        providers.forEach((environment, expected) -> {
            assertEquals(expected, hosted("", environment).of(request("http", "evil.example", 8080)), expected);
            assertEquals(expected, hosted("", environment).fixed().orElse(null), expected);
            assertEquals("https://own.example.com",
                    hosted("https://own.example.com", environment).of(request("http", "evil.example", 8080)),
                    "the person's own setting wins");
        });
    }

    @Test
    void aProviderVariableThatIsNotAPlainNameIsNotAnAddress() {
        for (Map<String, String> environment : List.of(
                Map.of("RENDER_EXTERNAL_URL", "not a url"),
                Map.of("RAILWAY_PUBLIC_DOMAIN", "evil.example/path"),
                Map.of("WEBSITE_HOSTNAME", "evil.example?x=1"),
                Map.of("FLY_APP_NAME", "evil.example"),
                Map.of("CONTAINER_APP_NAME", "rides"),
                Map.of("KOYEB_PUBLIC_DOMAIN", "   "))) {
            assertNull(hosted("", environment).of(request("http", "evil.example", 8080)), environment.toString());
        }
    }

    @Test
    void anInvalidConfiguredUrlIsIgnoredNotTrusted() {
        for (String bad : new String[]{null, "", "   ", "rides.example.com", "ftp://rides.example.com",
                "javascript:alert(1)", "https://", "https://rides.example.com/?x=1", "https://rides.example.com/#f",
                "https://user:pw@rides.example.com", "https://exa mple.com"}) {
            assertNull(new PublicBaseUrl(bad).of(request("http", "app.local", 9000)), bad);
            assertEquals("http://localhost:9000", new PublicBaseUrl(bad).of(request("http", "localhost", 9000)), bad);
        }
    }

    @Test
    void aRejectedNonBlankUrlIsWarnedAboutWithoutLoggingItAndAcceptedOrBlankOnesAreSilent() {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(PublicBaseUrl.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> events =
                new ch.qos.logback.core.read.ListAppender<>();
        events.start();
        logger.addAppender(events);
        try {
            new PublicBaseUrl((String) null);
            new PublicBaseUrl("");
            new PublicBaseUrl("   ");
            new PublicBaseUrl("https://rides.example.com");
            assertEquals(List.of(), warnings(events.list), "blank or valid values must not warn");

            new PublicBaseUrl("https://user:secretpw@rides.example.com");
            assertEquals(1, warnings(events.list).size());
            String message = warnings(events.list).get(0);
            assertTrue(message.contains("NPDEV_PUBLIC_BASE_URL") && message.contains("B38"), message);
            assertFalse(message.contains("secretpw") || message.contains("rides.example.com"),
                    "the rejected value must not be logged: " + message);
        } finally {
            logger.detachAppender(events);
        }
    }

    private static List<String> warnings(List<ch.qos.logback.classic.spi.ILoggingEvent> events) {
        return events.stream().filter(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN)
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    void theChallengeUrlPointsAtThePathSuffixedProtectedResourceDocument() {
        assertEquals("https://rides.example.com/.well-known/oauth-protected-resource/api/mcp",
                PublicBaseUrl.resourceMetadataUrl("https://rides.example.com"));
        assertEquals("/api/mcp", PublicBaseUrl.MCP_PATH);
    }

    // ------------------------------------------------------------------ audit adapter

    private static final class CapturingStore implements AuditLogStore {
        final List<AuditRecord> records = new ArrayList<>();

        @Override
        public void append(AuditRecord record) {
            records.add(record);
        }

        @Override
        public List<AuditRecord> search(AuditQuery query) {
            return List.copyOf(records);
        }
    }

    @Test
    void auditRecordsCarryTheEventTheUserTheClientAndNeverASecret() {
        CapturingStore store = new CapturingStore();
        AuditLogOAuthAudit audit = new AuditLogOAuthAudit(() -> store);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("clientId", "client-1");
        details.put("grant", "authorization_code");
        details.put("code", "SECRET-CODE");
        details.put("refresh_token", "SECRET-REFRESH");
        details.put("Code_Verifier", "SECRET-VERIFIER");
        details.put("note", null);
        audit.record("oauth.token.issued", "acme", "ana", details);

        assertEquals(1, store.records.size());
        AuditRecord record = store.records.get(0);
        assertEquals("oauth.token.issued", record.action());
        assertEquals("acme", record.tenantId());
        assertEquals("ana", record.actorId());
        assertEquals("oauthClient", record.resourceType());
        assertEquals("client-1", record.resourceId());
        assertEquals("success", record.outcome());
        assertEquals(Map.of("clientId", "client-1", "grant", "authorization_code"), record.meta());
        assertTrue(!record.toString().contains("SECRET"));
    }

    @Test
    void deniedAndReuseEventsAreRecordedAsDeniedAndAnAnonymousRegistrationGetsDefaults() {
        CapturingStore store = new CapturingStore();
        AuditLogOAuthAudit audit = new AuditLogOAuthAudit(() -> store);
        audit.record("oauth.consent.denied", "acme", "ana", Map.of("clientId", "c"));
        audit.record("oauth.refresh.reuse_detected", "acme", "ana", Map.of("clientId", "c", "familyId", "f"));
        audit.record("oauth.client.registered", null, null, Map.of("clientId", "c", "clientName", "Claude"));
        assertEquals(List.of("denied", "denied", "success"), store.records.stream().map(AuditRecord::outcome).toList());
        assertEquals("default", store.records.get(2).tenantId());
        assertEquals("anonymous", store.records.get(2).actorId());
    }

    @Test
    void anAuditOutageOrAMissingStoreNeverBreaksAnOAuthStep() {
        AuditLogStore failing = new AuditLogStore() {
            @Override
            public void append(AuditRecord record) {
                throw new IllegalStateException("audit down");
            }

            @Override
            public List<AuditRecord> search(AuditQuery query) {
                return List.of();
            }
        };
        new AuditLogOAuthAudit(() -> failing).record("oauth.revoked", "acme", "ana", Map.of("clientId", "c"));
        new AuditLogOAuthAudit(() -> null).record("oauth.revoked", "acme", "ana", Map.of("clientId", "c"));
        new AuditLogOAuthAudit(() -> failing).record("oauth.revoked", "acme", "ana", null);
    }

    // ------------------------------------------------------------------ wiring

    @Test
    void anAppWithoutADataSourceStillBootsAndOnlyFailsWhenTheStoreIsUsed() {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        OAuthStore store = new OAuthWiring().oauthStore(factory.getBeanProvider(javax.sql.DataSource.class));
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> store.countClients());
        assertTrue(failure.getMessage().contains("DataSource"), failure.getMessage());
    }

    /**
     * CI 2026-12-21 (c0cc1d91a): seven RuntimeHost integration tests, all of them apps with no DataSource,
     * failed to load their context because the fallback store threw for EVERY call -- including the
     * toString/hashCode/equals the container makes on a bean -- so "the app still boots" was false.
     */
    @Test
    void theFallbackStoreAnswersObjectMethodsAndOnlyItsOwnMethodsFail() {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        OAuthStore store = new OAuthWiring().oauthStore(factory.getBeanProvider(javax.sql.DataSource.class));
        assertDoesNotThrow(store::toString);
        assertEquals(store.hashCode(), store.hashCode());
        assertTrue(store.equals(store));
        assertFalse(store.equals(new Object()));
        assertThrows(IllegalStateException.class, store::countClients);
    }

    @Test
    void aSpringContextWithNoDataSourceStartsWithTheFallbackStore() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(NoDataSourceConfig.class);
            context.refresh();
            assertThrows(IllegalStateException.class, context.getBean(StoreConsumer.class).store()::countClients);
        }
    }

    @Configuration
    static class NoDataSourceConfig {
        /** Stand-in for spring-orm's PersistenceAnnotationBeanPostProcessor.requiresDestruction: a map keyed by the bean. */
        @Bean
        static DestructionAwareBeanPostProcessor beanKeyedLookupProcessor() {
            ConcurrentHashMap<Object, Object> tracked = new ConcurrentHashMap<>();
            return new DestructionAwareBeanPostProcessor() {
                @Override
                public void postProcessBeforeDestruction(Object bean, String beanName) {
                }

                @Override
                public boolean requiresDestruction(Object bean) {
                    return tracked.containsKey(bean);
                }
            };
        }

        @Bean
        OAuthStore oauthStore(ObjectProvider<javax.sql.DataSource> dataSource) {
            return new OAuthWiring().oauthStore(dataSource);
        }

        @Bean
        StoreConsumer storeConsumer(OAuthStore store) {
            return new StoreConsumer(store);
        }
    }

    record StoreConsumer(OAuthStore store) {
    }
}
