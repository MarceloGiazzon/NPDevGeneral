package com.npdev.adapters.runtime.validation;

import com.npdev.dsl.v1.compiled.CompiledCapabilityCall;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledFlow;
import com.npdev.dsl.v1.compiled.CompiledFlowStep;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.CapabilityRegistry;
import com.npdev.kernel.events.EventEnvelope;
import com.npdev.kernel.execution.FlowInstance;
import com.npdev.kernel.ports.EventStore;
import com.npdev.kernel.ports.FlowInstanceStore;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StartupValidatorTest {

    @Test
    void shouldFailWhenSchedulerConfigIsInvalid() {
        RuntimeSettings settings = new RuntimeSettings(
                "inproc",
                true,
                0,
                0,
                false,
                1024,
                64,
                null,
                null,
                null,
                5,
                30,
                10,
                4096,
                null,
                true
        );
        StartupValidator validator = new StartupValidator(
                settings,
                null,
                eventStore(),
                flowInstanceStore(),
                new MockEnvironment(),
                "apikey",
                "dev-key=tenant:actor:USER",
                null,
                null,
                null,
                null
        );

        assertThrows(IllegalStateException.class, validator::validate);
    }

    @Test
    void shouldFailWhenAuthEnabledAndMappingsMissing() {
        RuntimeSettings settings = new RuntimeSettings(
                "inproc",
                false,
                100,
                2000,
                true,
                1024,
                64,
                null,
                null,
                null,
                5,
                30,
                10,
                4096,
                null,
                true
        );
        StartupValidator validator = new StartupValidator(
                settings,
                null,
                eventStore(),
                flowInstanceStore(),
                new MockEnvironment(),
                "apikey",
                "",
                null,
                null,
                null,
                null
        );

        assertThrows(IllegalStateException.class, validator::validate);
    }

    /**
     * REG-319: {@code key=ADMIN} (the shape docs/CONFIGURATION.md used to describe) contains an '=' but
     * names no tenant and actor, so the filter drops it and every request 401s. The old check only
     * looked for the '='. The refusal must name the expected shape and must not echo the value: the
     * part before the '=' is the secret.
     */
    @Test
    void shouldFailWhenAuthEnabledAndNoMappingIsParseable() {
        for (String unparseable : new String[] {"s3cret-key=ADMIN", "s3cret-key=tenant", "s3cret-key=:actor", "s3cret-key=", "=t:a", " ; ;"}) {
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    authEnabledValidator(unparseable)::validate, unparseable);

            assertTrue(failure.getMessage().contains("apiKey=tenant:actor[:ROLE[|ROLE...]]"), failure.getMessage());
            assertTrue(failure.getMessage().contains("#authentication"), failure.getMessage());
            assertFalse(failure.getMessage().contains("s3cret-key"), "the error must not leak the key: " + failure.getMessage());
        }
    }

    @Test
    void shouldAcceptWhenAtLeastOneMappingIsParseable() {
        // a partly-broken value still boots (the filter logs how many entries it dropped); only a value
        // that locks every caller out is refused
        assertDoesNotThrow(authEnabledValidator("good=t:a:ADMIN;bad=ADMIN")::validate);
        assertDoesNotThrow(authEnabledValidator("plain=dev:plain")::validate);
        assertDoesNotThrow(authEnabledValidator("k=dev:developer:admin;")::validate);
    }

    /** A key everybody can read in an example file is no key, whatever the profile. */
    @Test
    void shouldRefuseAPlaceholderApiKeyInEveryProfile() {
        String[] placeholders = {"change-me", "CHANGE-ME", "Change-Me-please", "change-me-to-a-long-random-key-0123456789"};
        for (String profile : new String[] {null, "dev", "prod"}) {
            for (String key : placeholders) {
                IllegalStateException failure = assertThrows(IllegalStateException.class,
                        authEnabledValidator(key + "=prod:deploy:ADMIN", profile)::validate, profile + " " + key);

                assertTrue(failure.getMessage().contains("openssl rand -hex 32"), failure.getMessage());
                assertTrue(failure.getMessage().contains("#authentication"), failure.getMessage());
            }
            // one placeholder among good keys is still a way in
            assertThrows(IllegalStateException.class, authEnabledValidator(
                    "0123456789abcdef0123456789abcdef=t:a:ADMIN;change-me=t:b:USER", profile)::validate);
        }
    }

    @Test
    void shouldRefuseAShortApiKeyUnderTheProdProfileOnly() {
        String short23 = "s3cretKey-0123456789abc";
        String long24 = "s3cretKey-0123456789abcd";

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                authEnabledValidator(short23 + "=t:a:ADMIN", "prod")::validate);
        assertTrue(failure.getMessage().contains("24"), failure.getMessage());
        assertTrue(failure.getMessage().contains("openssl rand -hex 32"), failure.getMessage());
        assertFalse(failure.getMessage().contains(short23), "the error must not leak the key: " + failure.getMessage());

        assertDoesNotThrow(authEnabledValidator(long24 + "=t:a:ADMIN", "prod")::validate);
        assertThrows(IllegalStateException.class,
                authEnabledValidator(long24 + "=t:a:ADMIN;short=t:b:USER", "prod")::validate);
        // a local start keeps working with whatever short key it has
        assertDoesNotThrow(authEnabledValidator("dev-key=t:a:ADMIN", "dev")::validate);
        assertDoesNotThrow(authEnabledValidator("dev-key=t:a:ADMIN", null)::validate);
    }

    private StartupValidator authEnabledValidator(String apiKeyMappings) {
        return authEnabledValidator(apiKeyMappings, null);
    }

    private StartupValidator authEnabledValidator(String apiKeyMappings, String profile) {
        RuntimeSettings settings = new RuntimeSettings(
                "inproc", false, 100, 2000, true, 1024, 64, null, null, null, 5, 30, 10, 4096, null, true);
        MockEnvironment environment = new MockEnvironment();
        if (profile != null) {
            environment.setActiveProfiles(profile);
        }
        return new StartupValidator(
                settings,
                null,
                eventStore(),
                flowInstanceStore(),
                environment,
                "apikey",
                apiKeyMappings,
                null,
                null,
                null,
                null
        );
    }

    @Test
    void shouldFailWhenPostgresModeWithoutDatasourceProperties() {
        RuntimeSettings settings = new RuntimeSettings(
                "postgres",
                false,
                100,
                2000,
                false,
                1024,
                64,
                null,
                null,
                null,
                5,
                30,
                10,
                4096,
                null,
                true
        );
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("postgres");

        StartupValidator validator = new StartupValidator(
                settings,
                null,
                eventStore(),
                flowInstanceStore(),
                environment,
                "apikey",
                "dev-key=tenant:actor:USER",
                null,
                null,
                null,
                null
        );

        assertThrows(IllegalStateException.class, validator::validate);
    }

    @Test
    void shouldPointToConfigurationDocWhenValidationFails() {
        RuntimeSettings settings = new RuntimeSettings(
                "postgres",
                false,
                100,
                2000,
                true,
                1024,
                64,
                null,
                null,
                null,
                5,
                30,
                10,
                4096,
                null,
                true
        );
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("postgres");

        StartupValidator validator = new StartupValidator(
                settings,
                null,
                eventStore(),
                flowInstanceStore(),
                environment,
                "apikey",
                "admin-key=tenant:actor:ADMIN",
                null,
                null,
                null,
                null
        );

        IllegalStateException exception = assertThrows(IllegalStateException.class, validator::validate);
        assertTrue(
                exception.getMessage() != null
                        && exception.getMessage().contains("CONFIGURATION.md#postgres-mode-required-variables"),
                "Expected validation message to reference CONFIGURATION.md postgres section"
        );
    }

    @Test
    void shouldPassWithValidPostgresConnectivityAndFlywayHistory() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:runtime_validation;MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("sa");

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE flyway_schema_history (installed_rank INT PRIMARY KEY, version VARCHAR(50), description VARCHAR(200), success BOOLEAN)");
            statement.execute("INSERT INTO flyway_schema_history(installed_rank, version, description, success) VALUES (1, '1', 'init', TRUE)");
        }

        RuntimeSettings settings = new RuntimeSettings(
                "postgres",
                true,
                100,
                2000,
                true,
                1024,
                64,
                "jdbc:h2:mem:runtime_validation;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa",
                "sa",
                5,
                30,
                10,
                4096,
                null,
                true
        );

        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("postgres");

        StartupValidator validator = new StartupValidator(
                settings,
                dataSource,
                eventStore(),
                flowInstanceStore(),
                environment,
                "apikey",
                "dev-key=tenant:actor:ADMIN",
                null,
                null,
                null,
                null
        );

        assertDoesNotThrow(validator::validate);
    }

    @Test
    void shouldPassWithValidPostgresConnectivityWhenFlywayHistoryCheckIsNotRequired() throws Exception {
        // A schema-lifecycle-managed database (e.g. a profile forcing Postgres onto a model whose
        // db.definition.json declares schemaLifecycle.strategy=Ephemeral) never gets a real Flyway
        // migration, so flyway_schema_history legitimately never exists. No such table is created
        // here at all -- proving the flag genuinely skips the check rather than happening to pass.
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:runtime_validation_no_flyway;MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("sa");

        RuntimeSettings settings = new RuntimeSettings(
                "postgres",
                true,
                100,
                2000,
                true,
                1024,
                64,
                "jdbc:h2:mem:runtime_validation_no_flyway;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "sa",
                "sa",
                5,
                30,
                10,
                4096,
                null,
                false
        );

        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("postgres");

        StartupValidator validator = new StartupValidator(
                settings,
                dataSource,
                eventStore(),
                flowInstanceStore(),
                environment,
                "apikey",
                "dev-key=tenant:actor:ADMIN",
                null,
                null,
                null,
                null
        );

        assertDoesNotThrow(validator::validate);
    }

    @Test
    void shouldFailWhenJwtModeConfigurationIsMissing() {
        RuntimeSettings settings = new RuntimeSettings(
                "inproc",
                false,
                100,
                2000,
                true,
                1024,
                64,
                null,
                null,
                null,
                5,
                30,
                10,
                4096,
                null,
                true
        );

        StartupValidator validator = new StartupValidator(
                settings,
                null,
                eventStore(),
                flowInstanceStore(),
                new MockEnvironment(),
                "jwt",
                "",
                "",
                "",
                "",
                null
        );

        assertThrows(IllegalStateException.class, validator::validate);
    }

    @Test
    void shouldFailWhenJwtModeUsesPlaceholderIssuer() {
        RuntimeSettings settings = new RuntimeSettings(
                "inproc",
                false,
                100,
                2000,
                true,
                1024,
                64,
                null,
                null,
                null,
                5,
                30,
                10,
                4096,
                null,
                true
        );

        StartupValidator validator = new StartupValidator(
                settings,
                null,
                eventStore(),
                flowInstanceStore(),
                new MockEnvironment(),
                "jwt",
                "",
                "https://your-auth-provider.example.com",
                "npdev-runtime",
                "classpath:npdev/security/test-jwt-public.pem",
                null
        );

        assertThrows(IllegalStateException.class, validator::validate);
    }

    @Test
    void shouldAllowJwtModeWithExplicitSettings() {
        RuntimeSettings settings = new RuntimeSettings(
                "inproc",
                false,
                100,
                2000,
                true,
                1024,
                64,
                null,
                null,
                null,
                5,
                30,
                10,
                4096,
                null,
                true
        );

        StartupValidator validator = new StartupValidator(
                settings,
                null,
                eventStore(),
                flowInstanceStore(),
                new MockEnvironment(),
                "jwt",
                "",
                "https://issuer.npdev.test",
                "npdev-runtime",
                "classpath:npdev/security/test-jwt-public.pem",
                null
        );

        assertDoesNotThrow(validator::validate);
    }

    @Test
    void shouldAllowVerifyOnlyJwtWithNoPrivateKey() {
        // REG-9: a verify-only deployment (external-beta) validates externally-issued tokens with
        // the public key and never mints its own, so a blank private-key-path is legitimate and
        // must not fail startup.
        StartupValidator validator = new StartupValidator(
                jwtSettings(),
                null,
                eventStore(),
                flowInstanceStore(),
                new MockEnvironment(),
                "jwt",
                "",
                "https://issuer.npdev.test",
                "npdev-runtime",
                "classpath:npdev/security/test-jwt-public.pem",
                ""
        );

        assertDoesNotThrow(validator::validate);
    }

    @Test
    void shouldAllowFullJwtWithReadablePrivateKey() {
        StartupValidator validator = new StartupValidator(
                jwtSettings(),
                null,
                eventStore(),
                flowInstanceStore(),
                new MockEnvironment(),
                "jwt",
                "",
                "https://issuer.npdev.test",
                "npdev-runtime",
                "classpath:npdev/security/test-jwt-public.pem",
                "classpath:npdev/security/test-jwt-private.pem"
        );

        assertDoesNotThrow(validator::validate);
    }

    @Test
    void shouldFailWhenJwtPublicKeyPathIsUnreadable() {
        StartupValidator validator = new StartupValidator(
                jwtSettings(),
                null,
                eventStore(),
                flowInstanceStore(),
                new MockEnvironment(),
                "jwt",
                "",
                "https://issuer.npdev.test",
                "npdev-runtime",
                "classpath:npdev/security/does-not-exist.pem",
                ""
        );

        IllegalStateException ex = assertThrows(IllegalStateException.class, validator::validate);
        assertTrue(ex.getMessage() != null && ex.getMessage().contains("public-key-path"),
                "Expected the message to name the unreadable public-key-path");
        assertTrue(ex.getMessage().contains("CONFIGURATION.md#authentication"),
                "Expected the message to link the authentication config doc");
    }

    @Test
    void shouldFailWhenJwtPrivateKeyPathIsSetButUnreadable() {
        // A set-but-broken signing key must fail fast at startup with a clear message, not deep in
        // LoginController's bean creation with a raw NoSuchFileException.
        StartupValidator validator = new StartupValidator(
                jwtSettings(),
                null,
                eventStore(),
                flowInstanceStore(),
                new MockEnvironment(),
                "jwt",
                "",
                "https://issuer.npdev.test",
                "npdev-runtime",
                "classpath:npdev/security/test-jwt-public.pem",
                "classpath:npdev/security/does-not-exist.pem"
        );

        IllegalStateException ex = assertThrows(IllegalStateException.class, validator::validate);
        assertTrue(ex.getMessage() != null && ex.getMessage().contains("private-key-path"),
                "Expected the message to name the unreadable private-key-path");
    }

    @Test
    void shouldFailWhenFlowPersistsButNoPersistenceBindingRegistered() {
        // LEDGER-1: a flow with a persistence capabilityCall + an empty registry (no adapter bound
        // for "persistence") must refuse to boot instead of 500ing opaquely on first use.
        StartupValidator validator = new StartupValidator(
                inprocSettingsWithAuthAndSchedulerDisabled(),
                null,
                eventStore(),
                flowInstanceStore(),
                new MockEnvironment(),
                "apikey",
                "",
                null,
                null,
                null,
                null,
                modelWithPersistenceFlow(),
                new CapabilityRegistry()
        );

        IllegalStateException ex = assertThrows(IllegalStateException.class, validator::validate);
        assertTrue(ex.getMessage() != null && ex.getMessage().contains("CreateUser"),
                "Expected the message to name the offending flow");
        assertTrue(ex.getMessage().contains("persistence"),
                "Expected the message to name the missing capability");
        assertTrue(ex.getMessage().contains("CONFIGURATION.md#persistence-capability-binding"),
                "Expected the message to link the capability-binding config doc");
    }

    @Test
    void shouldPassWhenFlowPersistsAndPersistenceBindingIsRegistered() {
        CapabilityRegistry registry = new CapabilityRegistry();
        registry.register("persistence", new Object());

        StartupValidator validator = new StartupValidator(
                inprocSettingsWithAuthAndSchedulerDisabled(),
                null,
                eventStore(),
                flowInstanceStore(),
                new MockEnvironment(),
                "apikey",
                "",
                null,
                null,
                null,
                null,
                modelWithPersistenceFlow(),
                registry
        );

        assertDoesNotThrow(validator::validate);
    }

    @Test
    void shouldPassWhenCompiledModelAndCapabilityRegistryAreNotProvided() {
        // Backward compatibility: callers that don't wire compiledModel/capabilityRegistry (the
        // 11-arg constructor) must skip the persistence-binding check entirely, not fail on the
        // nulls.
        StartupValidator validator = new StartupValidator(
                inprocSettingsWithAuthAndSchedulerDisabled(),
                null,
                eventStore(),
                flowInstanceStore(),
                new MockEnvironment(),
                "apikey",
                "",
                null,
                null,
                null,
                null
        );

        assertDoesNotThrow(validator::validate);
    }

    @Test
    void shouldFailWhenIdentityPackCopyIsStaleMissingTokenVersion() {
        // REG-39: a "identity::User" concept with no tokenVersion field is exactly WmsOffice's stale
        // pack-copy symptom -- must refuse to boot instead of letting it surface later as a misleading
        // invalid_credentials error.
        StartupValidator validator = new StartupValidator(
                inprocSettingsWithAuthAndSchedulerDisabled(),
                null,
                eventStore(),
                flowInstanceStore(),
                new MockEnvironment(),
                "apikey",
                "",
                null,
                null,
                null,
                null,
                modelWithIdentityUser(false),
                new CapabilityRegistry()
        );

        IllegalStateException ex = assertThrows(IllegalStateException.class, validator::validate);
        assertTrue(ex.getMessage() != null && ex.getMessage().contains("STALE"), ex.getMessage());
        assertTrue(ex.getMessage().contains("identity::User"), ex.getMessage());
        assertTrue(ex.getMessage().contains("tokenVersion"), ex.getMessage());
        assertTrue(ex.getMessage().contains("CONFIGURATION.md#identity-pack-freshness-checked-at-boot"),
                "Expected the message to link the new config doc anchor: " + ex.getMessage());
    }

    @Test
    void shouldPassWhenIdentityPackCopyHasTokenVersion() {
        StartupValidator validator = new StartupValidator(
                inprocSettingsWithAuthAndSchedulerDisabled(),
                null,
                eventStore(),
                flowInstanceStore(),
                new MockEnvironment(),
                "apikey",
                "",
                null,
                null,
                null,
                null,
                modelWithIdentityUser(true),
                new CapabilityRegistry()
        );

        assertDoesNotThrow(validator::validate);
    }

    @Test
    void shouldPassWhenModelHasNoIdentityPackAtAll() {
        // An app that doesn't use the built-in identity pack has no "identity::User" concept -- the
        // check must skip cleanly, not fail on its absence.
        StartupValidator validator = new StartupValidator(
                inprocSettingsWithAuthAndSchedulerDisabled(),
                null,
                eventStore(),
                flowInstanceStore(),
                new MockEnvironment(),
                "apikey",
                "",
                null,
                null,
                null,
                null,
                new CompiledModel("test", "1.0.0", "1.0", Map.of()),
                new CapabilityRegistry()
        );

        assertDoesNotThrow(validator::validate);
    }

    private static CompiledModel modelWithIdentityUser(boolean includeTokenVersion) {
        List<CompiledField> fields = includeTokenVersion
                ? List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("username", "string", "java.lang.String", false, true, true),
                        new CompiledField("tokenVersion", "integer", "int", false, false, false))
                : List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("username", "string", "java.lang.String", false, true, true));
        CompiledConcept identityUser = new CompiledConcept("identity::User", "IdentityUser", "identity_users", fields);
        return new CompiledModel("test", "1.0.0", "1.0", Map.of("identity::User", identityUser));
    }

    private static RuntimeSettings inprocSettingsWithAuthAndSchedulerDisabled() {
        return new RuntimeSettings(
                "inproc",
                false,
                0,
                0,
                false,
                1024,
                64,
                null,
                null,
                null,
                5,
                30,
                10,
                4096,
                null,
                true
        );
    }

    private static CompiledModel modelWithPersistenceFlow() {
        CompiledCapabilityCall capabilityCall = new CompiledCapabilityCall(
                "persistence", "PersistenceCapability", "save", List.of(), "$input", "$saved");
        CompiledFlowStep saveStep = new CompiledFlowStep(
                "save-user", "capabilityCall", null, null, List.of(), null, null, null, capabilityCall);
        CompiledFlow flow = new CompiledFlow("CreateUser", "User", List.of(saveStep));
        return new CompiledModel("test", "1.0.0", "1.0", Map.of(), List.of(), List.of(), List.of(), List.of(flow));
    }

    private static RuntimeSettings jwtSettings() {
        return new RuntimeSettings(
                "inproc",
                false,
                100,
                2000,
                true,
                1024,
                64,
                null,
                null,
                null,
                5,
                30,
                10,
                4096,
                null,
                true
        );
    }

    private static EventStore eventStore() {
        return new EventStore() {
            @Override
            public void append(EventEnvelope event) {
            }

            @Override
            public List<EventEnvelope> readByCorrelation(String correlationId) {
                return List.of();
            }

            @Override
            public List<EventEnvelope> readByEventName(String eventName) {
                return List.of();
            }
        };
    }

    private static FlowInstanceStore flowInstanceStore() {
        return new FlowInstanceStore() {
            @Override
            public void save(FlowInstance instance) {
            }

            @Override
            public void update(FlowInstance instance) {
            }

            @Override
            public Optional<FlowInstance> findByExecutionId(String executionId) {
                return Optional.empty();
            }

            @Override
            public List<FlowInstance> findWaitingByCorrelation(String correlationId) {
                return List.of();
            }

            @Override
            public List<FlowInstance> findWaitingByEvent(String eventName) {
                return List.of();
            }

            @Override
            public List<FlowInstance> findAllWaiting(int limit) {
                return List.of();
            }

            @Override
            public List<FlowInstance> findWaitingEligibleToResume(String tenantId, long nowEpochMs, int limit) {
                return List.of();
            }

            @Override
            public List<FlowInstance> findStaleWaiting(String tenantId, long olderThanEpochMs, int limit, int offset) {
                return List.of();
            }

            @Override
            public List<com.npdev.kernel.execution.FlowInstance> findRecent(String tenantId, int limit, int offset) {
                return List.of();
            }

            @Override
            public List<com.npdev.kernel.execution.FlowInstance> findWaiting(String tenantId, int limit, int offset) {
                return List.of();
            }

            @Override
            public List<com.npdev.kernel.execution.FlowInstance> findByCorrelationId(String tenantId, String correlationId) {
                return List.of();
            }
        };
    }
}
