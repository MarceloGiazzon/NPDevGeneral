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

    @Test
    void withoutAConfiguredUrlTheRequestsOwnOriginIsUsedAndDefaultPortsAreOmitted() {
        PublicBaseUrl base = new PublicBaseUrl("");
        assertEquals("http://localhost:8080", base.of(request("http", "localhost", 8080)));
        assertEquals("https://rides.example.com", base.of(request("https", "rides.example.com", 443)));
        assertEquals("http://rides.example.com", base.of(request("http", "rides.example.com", 80)));
        assertEquals("https://rides.example.com:80", base.of(request("https", "rides.example.com", 80)));
        assertEquals("http://rides.example.com", base.of(request("http", "rides.example.com", 0)));
    }

    @Test
    void anInvalidConfiguredUrlIsIgnoredNotTrusted() {
        for (String bad : new String[]{null, "", "   ", "rides.example.com", "ftp://rides.example.com",
                "javascript:alert(1)", "https://", "https://rides.example.com/?x=1", "https://rides.example.com/#f",
                "https://user:pw@rides.example.com", "https://exa mple.com"}) {
            assertEquals("http://app.local:9000", new PublicBaseUrl(bad).of(request("http", "app.local", 9000)), bad);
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
            new PublicBaseUrl(null);
            new PublicBaseUrl("");
            new PublicBaseUrl("   ");
            new PublicBaseUrl("https://rides.example.com");
            assertEquals(0, events.list.size(), "blank or valid values must not warn");

            new PublicBaseUrl("https://user:secretpw@rides.example.com");
            assertEquals(1, events.list.size());
            String message = events.list.get(0).getFormattedMessage();
            assertEquals(ch.qos.logback.classic.Level.WARN, events.list.get(0).getLevel());
            assertTrue(message.contains("NPDEV_PUBLIC_BASE_URL") && message.contains("B38"), message);
            assertFalse(message.contains("secretpw") || message.contains("rides.example.com"),
                    "the rejected value must not be logged: " + message);
        } finally {
            logger.detachAppender(events);
        }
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
