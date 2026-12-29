package com.finalexec.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.adapters.events.inproc.InProcEventBus;
import com.npdev.adapters.events.inproc.InProcEventStore;
import com.npdev.runtime.support.CelInvariantEngine;
import com.npdev.adapters.flowcompiled.CompiledModelFlowDefinitionProvider;
import com.npdev.adapters.json.jackson.JacksonJsonCodec;
import com.npdev.adapters.schema.validator.DefaultSchemaValidator;
import com.npdev.dsl.v1.compiled.CompiledCapability;
import com.npdev.dsl.v1.compiled.CompiledCapabilityBinding;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.adapters.messaging.http.HttpMessagingCapabilityAdapter;
import com.npdev.adapters.messaging.http.MessagingPeerProfile;
import com.npdev.adapters.messaging.inproc.InProcMessagingCapabilityAdapter;
import com.npdev.generated.runtime.config.GeneratedBindingManifestLoader;
import com.npdev.generated.runtime.config.GeneratedPermissionManifestLoader;
import com.npdev.generated.runtime.config.GeneratedRuntimeOverridesLoader;
import com.npdev.generated.runtime.model.NPDevModelProvider;
import com.npdev.kernel.CapabilityRegistry;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.RegistryCapabilityDispatcher;
import com.npdev.kernel.capabilities.CapabilityBindingManifest;
import com.npdev.kernel.capabilities.CapabilityBindingResolver;
import com.npdev.kernel.capabilities.RuntimeOverrideCapabilityBindingResolver;
import com.npdev.kernel.capabilities.RuntimeOverridesManifest;
import com.npdev.kernel.capability.CapabilityPolicyOverrides;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.concepts.InMemoryConceptGatewayTraceSink;
import com.npdev.kernel.concepts.LiveConceptGatewaySemanticPolicy;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.BulkheadStore;
import com.npdev.kernel.ports.CapabilityDispatcher;
import com.npdev.kernel.ports.CircuitBreakerStateStore;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.ports.CorrelationOwnershipStore;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.EventStore;
import com.npdev.kernel.ports.ExecutionTracer;
import com.npdev.kernel.ports.FlowInstanceStore;
import com.npdev.kernel.ports.IdempotencyStore;
import com.npdev.kernel.ports.InvariantEngine;
import com.npdev.kernel.ports.InvariantScopeProvider;
import com.npdev.kernel.ports.JsonCodec;
import com.npdev.kernel.ports.MetricsSink;
import com.npdev.kernel.ports.PermissionEvaluator;
import com.npdev.kernel.ports.RuntimeInvariantEngineFactory;
import com.npdev.kernel.ports.SchemaValidator;
import com.npdev.kernel.procedures.ProcedureExecutor;
import com.npdev.kernel.security.PermissionGrant;
import com.finalexec.ai.ExternalAiPromptRunner;
import com.finalexec.db.LiveConceptPermissionEvaluator;
import com.finalexec.filestore.FileStoreCapabilityHandler;
import com.finalexec.npdev.service.ProcedureRunner;
import com.npdev.runtime.support.GeneratedCrudRuntimeSupport;
import com.npdev.runtime.support.ReloadableInvariantEngine;
import com.npdev.runtime.support.RuntimeClock;
import com.npdev.runtime.support.SystemRuntimeClock;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@Configuration
public class NpdevCapabilityBindingConfig {

    /**
     * REG-208 (B28 lift): the ONE place a {@link CompiledModel} is ever built -- {@link ModelHolder}
     * wraps it and is the ONLY bean of either type this class exposes. Every other {@code @Bean}
     * method below takes {@code ModelHolder}, never {@code CompiledModel}, directly: a 23rd direct
     * injection now fails to wire at startup (no such bean exists) instead of silently going stale
     * at reload time -- the structural guarantee this lift is built around.
     */
    @Bean
    public ModelHolder modelHolder(NPDevModelProvider modelProvider) {
        return new ModelHolder(modelProvider.compiledModel());
    }

    /**
     * D1 Phase 2 fix (REG-236; was: "REG-208 (B28 lift): CelInvariantEngine.fromCompiledModel builds
     * its rule set ONCE... a hot reload changing declared invariants is NOT observed here without a
     * restart"): {@code CelInvariantEngine} itself stays immutable and untouched -- rebuilding its
     * whole rule map on every invariant check would be a perf regression, unlike the cheap per-call
     * lookups {@link #generatedCrudRuntimeSupport} reads live. Instead {@link ReloadableInvariantEngine}
     * holds a {@code volatile} delegate rebuilt via a {@link ModelHolder} reload listener -- same
     * "build once, rebuild-in-place on reload" idiom as {@link #capabilityRegistry}. Remaining
     * residuals (see docs/ACCEPTED_BOUNDARIES.md B28): {@link #kernelRunner}'s flow-definition
     * provider observes new lookups live as of REG-237, but resume-shape safety is a separate,
     * open follow-up (REG-238); the kernel-side {@code DefaultExecutionAuthorizationPolicy}'s
     * app-declared-role cache (REG-239, open).
     */
    @Bean
    public InvariantEngine invariantEngine(ModelHolder modelHolder, ConceptStore conceptStore) {
        // REG-283: flow checks look up in the flow's own tenant; before, a unique/scope rule passed unlooked.
        ReloadableInvariantEngine engine = new ReloadableInvariantEngine(
                modelHolder.get(),
                (tenantId, conceptName) -> CelInvariantEngine.Lookups.fromConceptStore(conceptStore, tenantId, conceptName));
        modelHolder.addReloadListener((before, after) -> engine.setModel(after));
        return engine;
    }

    /**
     * The ONE governed semantic policy -- shared by {@link #conceptGateway} and
     * {@link #generatedCrudRuntimeSupport} (field defaults, incl. nextNumber() sequence allocation),
     * so both write paths allocate from the same counters. R5.3: degrades to an in-memory allocator
     * when the app runs the in-memory storage mode or has no DataSource; only a JDBC storage mode WITH a
     * DataSource allocates through the database, and then the allocation SQL runs on the SAME ambient
     * connection the write's transaction opened, so a nextNumber() default and its row commit or roll
     * back together -- see JdbcSequenceAllocator's javadoc.
     * REG-378: the storage mode decides, never the mere presence of a DataSource. The step0/trial sandbox
     * boots JPA over an EMPTY H2 for an InMemory-engine model (a DataSource exists, npdev_sequence_counter
     * does not), so choosing by {@code dataSource == null} made every create of a concept with a
     * nextNumber() default answer 500 "Failed seeding sequence counter row".
     */
    @Bean
    public LiveConceptGatewaySemanticPolicy conceptGatewaySemanticPolicy(
            ModelHolder modelHolder,
            ObjectProvider<DataSource> dataSourceProvider,
            ObjectProvider<com.finalexec.db.SideChannelPool> sideChannelProvider,
            @Value("${npdev.storage.mode:in-memory}") String storageMode) {
        com.finalexec.db.SideChannelPool sideChannel = sideChannelProvider.getIfAvailable();
        return new LiveConceptGatewaySemanticPolicy(modelHolder::get, sequenceAllocatorFor(
                dataSourceProvider.getIfAvailable(), sideChannel == null ? null : sideChannel.dataSource(),
                storageMode));
    }

    /**
     * The database allocator only when the host runs a JDBC storage mode and a DataSource exists; the in-memory
     * allocator otherwise. The mode is read the way {@link #generatedCrudRuntimeSupport} reads it (REG-374):
     * same property, same default, same comparison.
     */
    static com.npdev.kernel.ports.SequenceAllocator sequenceAllocatorFor(DataSource dataSource, String storageMode) {
        return sequenceAllocatorFor(dataSource, null, storageMode);
    }

    /** As above; {@code sideDataSource}, when there is one, is where the allocator seeds its rows. */
    static com.npdev.kernel.ports.SequenceAllocator sequenceAllocatorFor(
            DataSource dataSource, DataSource sideDataSource, String storageMode) {
        boolean inMemoryStorage = storageMode != null && "in-memory".equalsIgnoreCase(storageMode.trim());
        return dataSource == null || inMemoryStorage
                ? com.npdev.kernel.ports.SequenceAllocator.inMemory()
                : new com.finalexec.db.JdbcSequenceAllocator(dataSource,
                        sideDataSource == null ? dataSource : sideDataSource,
                        com.npdev.kernel.storage.sql.SqlDialects.active());
    }

    @Bean
    public ConceptGateway conceptGateway(
            LiveConceptGatewaySemanticPolicy conceptGatewaySemanticPolicy,
            ModelHolder modelHolder,
            ConceptStore conceptStore,
            AuditLogStore auditLogStore,
            ObjectProvider<org.springframework.transaction.PlatformTransactionManager> transactionManager,
            InvariantEngine invariantEngine,
            PermissionEvaluator rolePermissions,
            @Value("${npdev.auth.mode:apikey}") String authMode
    ) {
        // B18 (Move 9 A2, docs/ACCEPTED_BOUNDARIES.md): a real transaction manager (present against
        // any real DataSource-backed profile) closes the row-authz check-then-act race; its absence
        // (e.g. InMemory mode, no DataSource at all) degrades to today's behavior exactly, same as
        // AggregateRuntime's identical ObjectProvider<PlatformTransactionManager> precedent.
        var manager = transactionManager.getIfAvailable();
        com.npdev.kernel.ports.TransactionRunner transactionRunner = manager == null
                ? com.npdev.kernel.ports.TransactionRunner.none()
                : new SpringTransactionRunner(manager);
        // The sequence allocator is chosen by conceptGatewaySemanticPolicy (sequenceAllocatorFor); this bean
        // carried an unused second copy of that choice, removed with REG-378. Its allocation SQL runs on the
        // SAME ambient connection SpringTransactionRunner opens above, so a nextNumber() default and the
        // concept row it defaults onto commit or roll back together -- see JdbcSequenceAllocator's javadoc.
        // D1 Phase 2 fix (REG-236; was: "REG-208 (B28 lift): same named residual as invariantEngine
        // above -- the semantic policy is a snapshot built once from modelHolder.get() at
        // construction time"): LiveConceptGatewaySemanticPolicy re-derives the (expensive,
        // full-model-walk) policy only when modelHolder's CompiledModel reference actually changes,
        // an identity-compare cache mirroring ModelHolder's own AtomicReference idiom -- a request
        // between reloads pays one reference comparison, not a full model walk.
        ConceptGateway gateway = new DefaultConceptGateway(
                conceptStore,
                PermissionEvaluator.allowAll(),
                com.npdev.kernel.ports.TenantIsolationPolicy.STRICT_EQUALS,
                auditLogStore,
                conceptGatewaySemanticPolicy,
                new InMemoryConceptGatewayTraceSink(),
                transactionRunner
        // REG-397: a gateway save refuses what the concept's invariants refuse on REST, the store-reading ones too.
        // B33: the routes check roles; the gateway asks only before a default copies another concept's value.
        ).withInvariantEngine(invariantEngine).withRoleReadPermission(rolePermissions);
        // Secrets (system concepts) are never on the record surface; REG-389: with sign-in on, identity rows
        // are changed where the identity rules live, not here.
        return new com.finalexec.auth.IdentityRowGuardConceptGateway(
                gateway, modelHolder::get, auditLogStore, "jwt".equalsIgnoreCase(authMode));
    }

    /**
     * RC-A3 (Move 14 Phase B item B2/B3, REG-114): resolves the scoped-property cascade against
     * {@code workspace::PropertyValue} through the SAME {@code conceptGateway} bean above -- tenant
     * isolation/permissions/audit for the underlying rows come from there, exactly like every other
     * consumer of this gateway.
     *
     * <p>D1 Phase 2 fix (REG-236; was: "REG-208 (B28 lift): same named residual as
     * {@link #invariantEngine} -- DefaultPropertyResolver takes the model once at construction"):
     * {@code DefaultPropertyResolver} now takes {@code modelHolder::get} and re-derives its
     * cached {@code PropertyExplanation} entries whenever the underlying model reference changes
     * (a reload alone would otherwise leave stale cached explanations served indefinitely).
     */
    @Bean
    public com.npdev.kernel.properties.PropertyResolver propertyResolver(
            ConceptGateway conceptGateway, AuditLogStore auditLogStore, ModelHolder modelHolder) {
        return new com.npdev.kernel.properties.DefaultPropertyResolver(conceptGateway, auditLogStore, modelHolder::get);
    }

    /**
     * REG-208 (B28 lift): unlike {@link #invariantEngine}, this factory's {@code create(...)}
     * methods run PER REQUEST (each call builds a fresh {@code CelInvariantEngine} bound to that
     * call's own lookups) -- capturing {@code modelHolder} instead of a resolved {@code
     * CompiledModel} and calling {@link ModelHolder#get()} fresh inside {@code create(...)} means
     * every invocation after a reload genuinely observes the new model's invariants, with no
     * listener needed.
     */
    @Bean
    public RuntimeInvariantEngineFactory runtimeInvariantEngineFactory(ModelHolder modelHolder) {
        return new RuntimeInvariantEngineFactory() {
            @Override
            public InvariantEngine create(
                    UniqueValueLookup uniqueValueLookup,
                    ConflictLookup conflictLookup
            ) {
                return create(uniqueValueLookup, conflictLookup, InvariantScopeProvider.noop());
            }

            @Override
            public InvariantEngine create(
                    UniqueValueLookup uniqueValueLookup,
                    ConflictLookup conflictLookup,
                    InvariantScopeProvider invariantScopeProvider
            ) {
                return create(uniqueValueLookup, conflictLookup, invariantScopeProvider, null);
            }

            // REG-283 (a): without this override the port's default dropped the compound lookup, so
            // GeneratedCrudRuntimeSupport.validateEntityDetailed never ran existsUniqueCompoundInConceptStore.
            @Override
            public InvariantEngine create(
                    UniqueValueLookup uniqueValueLookup,
                    ConflictLookup conflictLookup,
                    InvariantScopeProvider invariantScopeProvider,
                    CompoundUniqueValueLookup compoundUniqueValueLookup
            ) {
                return CelInvariantEngine.fromCompiledModel(
                        modelHolder.get(),
                        (requestedEntity, fieldName, value, rawPayload) -> uniqueValueLookup != null
                                && uniqueValueLookup.exists(requestedEntity, fieldName, value, rawPayload),
                        new CelInvariantEngine.ConflictChecker() {
                            @Override
                            public boolean conflicts(
                                    String resourceField,
                                    Object resourceId,
                                    String startsAtField,
                                    Object startsAt,
                                    String durationField,
                                    Object durationMinutes,
                                    Object excludeId,
                                    Object payload
                            ) {
                                return conflictLookup != null && conflictLookup.conflicts(
                                        resourceField,
                                        resourceId,
                                        startsAtField,
                                        startsAt,
                                        durationField,
                                        durationMinutes,
                                        excludeId,
                                        payload
                                );
                            }
                        },
                        (conceptName, fieldPath, expectedValue, state, payload) -> invariantScopeProvider != null
                                && invariantScopeProvider.exists(conceptName, fieldPath, expectedValue, state, payload),
                        (requestedEntity, fieldNames, values, rawPayload) -> compoundUniqueValueLookup != null
                                && compoundUniqueValueLookup.exists(requestedEntity, fieldNames, values, rawPayload)
                );
            }

            // B33: without this override the port's default returns the engine unchanged, and every parentField
            // invariant on the REST path is uncheckable (refused).
            @Override
            public InvariantEngine withReferencedRows(InvariantEngine engine, ReferencedRowLookup rows) {
                return engine instanceof CelInvariantEngine cel ? cel.withReferencedRows(rows) : engine;
            }
        };
    }

    @Bean
    public EventBus eventBus() {
        return new InProcEventBus();
    }

    @Bean
    public JsonCodec jsonCodec() {
        return new JacksonJsonCodec();
    }

    @Bean
    public SchemaValidator schemaValidator() {
        return new DefaultSchemaValidator();
    }

    @Bean
    public CapabilityBindingManifest capabilityBindingManifest(
            ObjectMapper objectMapper,
            com.finalexec.npdev.service.RuntimePluginProfileResolver.ResolvedRuntimePluginProfile runtimePluginProfile
    ) {
        return GeneratedBindingManifestLoader.load(objectMapper, runtimePluginProfile.bindingsManifestPath());
    }

    @Bean
    public RuntimeOverridesManifest runtimeOverridesManifest(ObjectMapper objectMapper) {
        return GeneratedRuntimeOverridesLoader.load(objectMapper);
    }

    @Bean
    public CapabilityBindingResolver capabilityBindingResolver(
            CapabilityBindingManifest manifest,
            RuntimeOverridesManifest runtimeOverridesManifest
    ) {
        return new RuntimeOverrideCapabilityBindingResolver(manifest, runtimeOverridesManifest);
    }

    @Bean
    public CapabilityAdapterResolver capabilityAdapterResolver(
            CapabilityBindingResolver capabilityBindingResolver,
            Environment environment,
            com.finalexec.npdev.service.RuntimePluginAdapterRegistry runtimePluginAdapterRegistry,
            com.finalexec.npdev.service.RuntimePluginPackageRealizationService runtimePluginPackageRealizationService,
            com.finalexec.npdev.service.TimeBoundedPluginExecutionEngine timeBoundedPluginExecutionEngine,
            com.finalexec.npdev.service.RuntimePluginProfileResolver.ResolvedRuntimePluginProfile runtimePluginProfile
    ) {
        return new CapabilityAdapterResolver(
                capabilityBindingResolver,
                environment,
                runtimePluginProfile.executionEnvironment(),
                runtimePluginAdapterRegistry,
                runtimePluginPackageRealizationService,
                timeBoundedPluginExecutionEngine
        );
    }

    @Bean
    public List<PermissionGrant> permissionGrants(ObjectMapper objectMapper) {
        return GeneratedPermissionManifestLoader.load(objectMapper);
    }

    /** The generated grants, and the same rule over the live model for a concept added after generation. */
    @Bean
    public PermissionEvaluator permissionEvaluator(
            List<PermissionGrant> permissionGrants,
            ModelHolder modelHolder,
            @Value("${npdev.security.super-user-role:ADMIN}") String superUserRole) {
        return new LiveConceptPermissionEvaluator(permissionGrants, modelHolder::get, superUserRole);
    }

    /**
     * R6.4 runtime wiring: the baseline, single-process half of the cross-app messaging bridge --
     * always available, zero configuration, no network dependency (see
     * {@code InProcMessagingCapabilityAdapter}'s javadoc). Cheap and stateless, so unlike
     * {@link #httpMessagingCapabilityAdapter}, this one is constructed unconditionally rather than
     * gated on whether a model binding actually requests it.
     */
    @Bean
    public InProcMessagingCapabilityAdapter inProcMessagingCapabilityAdapter() {
        return new InProcMessagingCapabilityAdapter();
    }

    /**
     * R6.4 runtime wiring: the cross-app, at-least-once half of {@code MessagingCapability}
     * ({@code HttpMessagingCapabilityAdapter}, {@code NPDevKernel/adapters/messaging-http}).
     *
     * <p><b>Lazy, model-gated construction</b> -- same LNCH-11 posture as
     * {@code NpdevPluginConfig#mailSmtpRuntimePluginRealizationProvider}: this bean is constructed
     * only when the COMPILED MODEL actually binds {@code MessagingCapability} to adapter id
     * {@code messaging-http}. Returning {@code null} here
     * is the standard Spring idiom for "no bean" (an {@link ObjectProvider} injection point sees it
     * as absent) -- an app that never binds messaging-http never starts the receiver and never
     * requires {@code npdev.messaging.app-id} to be set.
     *
     * <p><b>Config surface</b> (deliberately mirrors {@code npdev.mail.smtp.*}'s secret-by-reference
     * posture, never a literal secret in the model or in this config):
     * <ul>
     *   <li>{@code npdev.messaging.app-id} -- this app's own identity, matched against the
     *       {@code X-Npdev-Messaging-Sender} header of an inbound delivery and stamped as
     *       {@code senderAppId} on an outbound one.</li>
     *   <li>{@code npdev.messaging.http.peers} -- {@code ;}-separated peer entries, each
     *       {@code peerAppId|baseUrl|hmacSecretEnvVar|topic1,topic2} ({@code topics} may be blank,
     *       meaning "every topic"). {@code hmacSecretEnvVar} is an ENVIRONMENT VARIABLE NAME, never a
     *       secret value -- resolved at call time via {@code System::getenv} inside the adapter
     *       itself, exactly {@code MessagingPeerProfile}'s own contract.</li>
     * </ul>
     *
     * <p><b>No second listening socket.</b> This app already has its own front door (Spring MVC), so
     * this bean is constructed with a null {@code inboundListenAddress} -- the adapter's embedded
     * {@code HttpServer} inbound receiver is never started here. Inbound delivery instead reaches this
     * SAME adapter instance through {@link com.finalexec.api.MessagingDeliveryController}, the one
     * public route this app exposes for cross-app delivery, which calls
     * {@link HttpMessagingCapabilityAdapter#receiveInboundDelivery} directly, in-process -- the exact
     * verify/dedupe/dispatch logic the embedded server would otherwise run, with no loopback hop.
     *
     * <p><b>Why this bypasses {@code CapabilityAdapterResolver}/{@code RuntimePluginAdapterRegistry}
     * entirely</b> -- unlike every other adapter this class wires (mail, webhook, persistence, ...),
     * this one is NOT constructed through the generic plugin-manifest-driven path. That path requires
     * a contribution entry in {@code npdev/plugins/*.plugin-manifest.json} (and, for a binding with no
     * explicit adapter id, a default entry in {@code npdev/bindings/*.bindings.json}) -- both owned by
     * {@code NPDevGenerator/resources/**}, outside this module's surface for this round. Skipping
     * straight to a directly-constructed {@code @Bean}, selected in {@link #capabilityRegistry} the
     * same way {@code eventbus} bindings already skip the generic resolver, keeps the messaging
     * capability fully reachable from a model's own capability binding without requiring that
     * generator-owned change. If/when {@code messaging-inproc}/{@code messaging-http} contributions are
     * added to the generator's plugin manifest, the special case in {@link #capabilityRegistry} can be
     * retired in favor of the generic path -- this bean itself would not need to change.
     */
    /**
     * REG-208 (B28 lift): the model-gate check below is inherently a construction-time decision --
     * Spring beans cannot be added or removed after context startup, so a reload that newly binds
     * {@code messaging-http} still needs a restart for this bean to come into existence at all,
     * exactly like a change requiring newly generated code would.
     */
    @Bean(destroyMethod = "close")
    public HttpMessagingCapabilityAdapter httpMessagingCapabilityAdapter(
            ModelHolder modelHolder,
            IdempotencyStore idempotencyStore,
            @Value("${npdev.messaging.app-id:}") String appId,
            @Value("${npdev.messaging.http.peers:}") String peersConfig
    ) {
        boolean modelBindsHttpMessaging = modelHolder.get().getBindings().stream().anyMatch(binding ->
                "messaging".equalsIgnoreCase(binding.getCapability())
                        && "messaging-http".equalsIgnoreCase(binding.getAdapter()));
        if (!modelBindsHttpMessaging) {
            return null;
        }
        if (appId == null || appId.isBlank()) {
            throw new IllegalStateException(
                    "Model binds MessagingCapability to adapter 'messaging-http' but npdev.messaging.app-id "
                            + "is not configured -- set it to this app's own peer identity.");
        }
        List<MessagingPeerProfile> peers = parseMessagingPeers(peersConfig);
        // No inbound listen address: MessagingDeliveryController calls receiveInboundDelivery directly,
        // in-process, so this instance never starts (and this app never opens) a second HTTP server.
        return new HttpMessagingCapabilityAdapter(appId.trim(), peers, idempotencyStore);
    }

    private static List<MessagingPeerProfile> parseMessagingPeers(String rawConfig) {
        if (rawConfig == null || rawConfig.isBlank()) {
            return List.of();
        }
        List<MessagingPeerProfile> peers = new ArrayList<>();
        for (String entry : rawConfig.split(";")) {
            if (entry.isBlank()) {
                continue;
            }
            String[] fields = entry.split("\\|", -1);
            if (fields.length < 3) {
                throw new IllegalStateException(
                        "Malformed npdev.messaging.http.peers entry (expected "
                                + "'peerAppId|baseUrl|hmacSecretEnvVar[|topic1,topic2]'): '" + entry + "'");
            }
            String peerAppId = fields[0].trim();
            String baseUrl = fields[1].trim();
            String hmacSecretEnvVar = fields[2].trim();
            Set<String> topics = (fields.length > 3 && !fields[3].isBlank())
                    ? Arrays.stream(fields[3].split(","))
                            .map(String::trim)
                            .filter(topic -> !topic.isBlank())
                            .collect(Collectors.toCollection(LinkedHashSet::new))
                    : Set.of();
            peers.add(MessagingPeerProfile.of(peerAppId, baseUrl, hmacSecretEnvVar, topics));
        }
        return peers;
    }

    private static Object resolveMessagingAdapter(
            String adapterId,
            InProcMessagingCapabilityAdapter inProcAdapter,
            ObjectProvider<HttpMessagingCapabilityAdapter> httpAdapterProvider
    ) {
        String normalized = adapterId == null ? "" : adapterId.trim().toLowerCase(Locale.ROOT);
        if ("messaging-inproc".equals(normalized)) {
            return inProcAdapter;
        }
        if ("messaging-http".equals(normalized)) {
            HttpMessagingCapabilityAdapter httpAdapter = httpAdapterProvider.getIfAvailable();
            if (httpAdapter != null) {
                return httpAdapter;
            }
            throw new IllegalStateException(
                    "Binding requests messaging adapter 'messaging-http' but its bean was not constructed "
                            + "-- see NpdevCapabilityBindingConfig#httpMessagingCapabilityAdapter (usually "
                            + "npdev.messaging.app-id is not configured).");
        }
        throw new IllegalStateException(
                "Unknown messaging adapter id '" + adapterId + "' (expected 'messaging-inproc' or 'messaging-http')");
    }

    /**
     * REG-208 (B28 lift): {@link CapabilityRegistry} is a mutable, thread-safe (ConcurrentHashMap-
     * backed) registry, not an immutable snapshot -- unlike {@link #invariantEngine}/{@link
     * #conceptGateway}, a rebuild genuinely works here: a {@link ModelHolder.ModelReloadListener}
     * re-runs the SAME population loop against the reloaded model into the SAME registry instance
     * (never a new one -- {@link #capabilityDispatcher} and every other consumer already hold a
     * reference to this exact object), so re-registering a capability's binding just overwrites its
     * adapter mapping in place.
     */
    @Bean
    public CapabilityRegistry capabilityRegistry(
            ModelHolder modelHolder,
            CapabilityAdapterResolver capabilityAdapterResolver,
            InProcMessagingCapabilityAdapter inProcMessagingCapabilityAdapter,
            ObjectProvider<HttpMessagingCapabilityAdapter> httpMessagingCapabilityAdapterProvider,
            ObjectProvider<ExternalAiPromptRunner> externalAiPromptRunnerProvider,
            ObjectProvider<FileStoreCapabilityHandler> fileStoreCapabilityHandlerProvider,
            ObjectProvider<com.finalexec.notify.NotifyCapabilityHandler> notifyCapabilityHandlerProvider,
            ObjectProvider<com.finalexec.connector.HttpConnectorCapabilityHandler> httpConnectorCapabilityHandlerProvider,
            ObjectProvider<com.finalexec.webhook.QueuedWebhookCapabilityHandler> queuedWebhookCapabilityHandlerProvider
    ) {
        CapabilityRegistry registry = new CapabilityRegistry();
        populateCapabilityRegistry(registry, modelHolder.get(), capabilityAdapterResolver,
                inProcMessagingCapabilityAdapter, httpMessagingCapabilityAdapterProvider,
                externalAiPromptRunnerProvider, fileStoreCapabilityHandlerProvider,
                notifyCapabilityHandlerProvider, httpConnectorCapabilityHandlerProvider,
                queuedWebhookCapabilityHandlerProvider);
        modelHolder.addReloadListener((before, after) -> populateCapabilityRegistry(
                registry, after, capabilityAdapterResolver,
                inProcMessagingCapabilityAdapter, httpMessagingCapabilityAdapterProvider,
                externalAiPromptRunnerProvider, fileStoreCapabilityHandlerProvider,
                notifyCapabilityHandlerProvider, httpConnectorCapabilityHandlerProvider,
                queuedWebhookCapabilityHandlerProvider));
        return registry;
    }

    private static void populateCapabilityRegistry(
            CapabilityRegistry registry,
            CompiledModel compiledModel,
            CapabilityAdapterResolver capabilityAdapterResolver,
            InProcMessagingCapabilityAdapter inProcMessagingCapabilityAdapter,
            ObjectProvider<HttpMessagingCapabilityAdapter> httpMessagingCapabilityAdapterProvider,
            ObjectProvider<ExternalAiPromptRunner> externalAiPromptRunnerProvider,
            ObjectProvider<FileStoreCapabilityHandler> fileStoreCapabilityHandlerProvider,
            ObjectProvider<com.finalexec.notify.NotifyCapabilityHandler> notifyCapabilityHandlerProvider,
            ObjectProvider<com.finalexec.connector.HttpConnectorCapabilityHandler> httpConnectorCapabilityHandlerProvider,
            ObjectProvider<com.finalexec.webhook.QueuedWebhookCapabilityHandler> queuedWebhookCapabilityHandlerProvider
    ) {
        Map<String, CompiledCapability> capabilitiesByName = compiledModel.getCapabilities().stream()
                .collect(Collectors.toMap(
                        CompiledCapability::getName,
                        Function.identity(),
                        (left, right) -> right,
                        LinkedHashMap::new
                ));

        for (CompiledCapabilityBinding binding : compiledModel.getBindings()) {
            if ("eventbus".equalsIgnoreCase(binding.getCapability())) {
                continue;
            }
            CompiledCapability capability = capabilitiesByName.get(binding.getCapability());
            if (capability == null) {
                throw new IllegalStateException("Binding references unknown capability: " + binding.getCapability());
            }

            // INT-2: every capability bound to adapter 'http-connector' is served by the ONE platform
            // handler (keyed on the ADAPTER id, since many capabilities share it); it reads each
            // connector's http blocks live from the model.
            if (com.finalexec.connector.HttpConnectorCapabilityHandler.ADAPTER_ID.equalsIgnoreCase(binding.getAdapter())) {
                com.finalexec.connector.HttpConnectorCapabilityHandler handler =
                        httpConnectorCapabilityHandlerProvider.getIfAvailable();
                if (handler == null) {
                    throw new IllegalStateException("Model binds capability '" + capability.getName()
                            + "' to adapter 'http-connector' but no HttpConnectorCapabilityHandler bean exists "
                            + "-- see NpdevConnectorConfig.");
                }
                registry.register(capability.getName(), capability.getType(), handler.adapterId(), handler);
                continue;
            }

            // INT-5: outbound webhooks -- post() only queues a durable row; WebhookDeliveryWorker sends it.
            if ("webhook-http".equalsIgnoreCase(binding.getAdapter())) {
                com.finalexec.webhook.QueuedWebhookCapabilityHandler handler =
                        queuedWebhookCapabilityHandlerProvider.getIfAvailable();
                if (handler == null) {
                    throw new IllegalStateException("Model binds webhook-http but no QueuedWebhookCapabilityHandler "
                            + "bean exists -- see NpdevWebhookConfig.");
                }
                registry.register(capability.getName(), capability.getType(), "webhook-http", handler);
                continue;
            }

            if ("messaging".equalsIgnoreCase(binding.getCapability())) {
                registry.register(
                        capability.getName(),
                        capability.getType(),
                        binding.getAdapter(),
                        resolveMessagingAdapter(
                                binding.getAdapter(), inProcMessagingCapabilityAdapter, httpMessagingCapabilityAdapterProvider)
                );
                continue;
            }

            // P4 (G3): externalAi is a platform capability (the runner owns egress, limits, schema
            // validation and audit around the vendor port), never a plugin contribution -- same
            // special-casing as messaging above.
            if ("externalai".equalsIgnoreCase(binding.getCapability())) {
                ExternalAiPromptRunner runner = externalAiPromptRunnerProvider.getIfAvailable();
                if (runner == null) {
                    throw new IllegalStateException("Model binds capability 'externalAi' but no "
                            + "ExternalAiPromptRunner bean exists -- see NpdevExternalAiConfig#externalAiPromptRunner.");
                }
                registry.register(capability.getName(), capability.getType(), runner.adapterId(), runner);
                continue;
            }

            // P5: fileStore.readImage hands a file field's bytes (tenant-checked) to a flow as a data:
            // URI, so a sandboxed customCapabilities plugin can decode an uploaded image -- platform-
            // served like externalAi above.
            if ("filestore".equalsIgnoreCase(binding.getCapability())) {
                FileStoreCapabilityHandler handler = fileStoreCapabilityHandlerProvider.getIfAvailable();
                if (handler == null) {
                    throw new IllegalStateException("Model binds capability 'fileStore' but no "
                            + "FileStoreCapabilityHandler bean exists -- see NpdevFileStoreConfig#fileStoreCapabilityHandler.");
                }
                registry.register(capability.getName(), capability.getType(), handler.adapterId(), handler);
                continue;
            }

            // PROC-4: notify.send writes a per-user in-app notification (the shell bell) -- platform-
            // served like fileStore above, never a plugin contribution.
            if ("notify".equalsIgnoreCase(binding.getCapability())) {
                com.finalexec.notify.NotifyCapabilityHandler handler = notifyCapabilityHandlerProvider.getIfAvailable();
                if (handler == null) {
                    throw new IllegalStateException("Model binds capability 'notify' but no "
                            + "NotifyCapabilityHandler bean exists -- see NpdevNotificationConfig.");
                }
                registry.register(capability.getName(), capability.getType(), handler.adapterId(), handler);
                continue;
            }

            CapabilityAdapterResolver.ResolvedCapabilityAdapter resolvedAdapter =
                    capabilityAdapterResolver.resolve(capability, binding);
            registry.register(
                    capability.getName(),
                    capability.getType(),
                    resolvedAdapter.adapterId(),
                    resolvedAdapter.handler()
            );
        }
    }

    @Bean
    public CapabilityDispatcher capabilityDispatcher(
            CapabilityRegistry capabilityRegistry,
            ModelHolder modelHolder,
            @Value("${npdev.auth.mode:apikey}") String authMode) {
        // A persistence call skips the record surface and its guard, so system concepts are refused here too.
        // REG-389 follow-up: with sign-in on, an identity-pack (but not system) write is also refused here,
        // the same rule conceptGateway's own IdentityRowGuardConceptGateway enforces for the record API.
        return new com.finalexec.auth.SystemConceptCapabilityGuard(
                new RegistryCapabilityDispatcher(capabilityRegistry), modelHolder::get,
                "jwt".equalsIgnoreCase(authMode));
    }

    /** D1 Phase 2 fix (REG-237; was: "REG-208 (B28 lift): same named residual as
     * {@link #invariantEngine} -- CompiledModelFlowDefinitionProvider snapshots the model's flow
     * definitions once"): the provider now registers a {@link ModelHolder} reload listener that
     * swaps its internal snapshot atomically, so both new {@code execute()} calls and
     * {@code resumeExecution()} observe a live-reloaded flow shape. Scoped deliberately: this does
     * NOT add a shape/version guard for a durable {@code WAITING_EVENT} instance resuming across a
     * RESHAPED flow -- that gap is pre-existing (already reachable today via restart+redeploy, not
     * newly introduced here) and tracked separately as REG-238, open. */
    @Bean
    public KernelRunner kernelRunner(
            EventBus eventBus,
            InvariantEngine invariantEngine,
            ModelHolder modelHolder,
            CapabilityDispatcher capabilityDispatcher,
            ExecutionTracer executionTracer,
            EventStore eventStore,
            FlowInstanceStore flowInstanceStore,
            CorrelationOwnershipStore correlationOwnershipStore,
            CircuitBreakerStateStore circuitBreakerStateStore,
            BulkheadStore bulkheadStore,
            IdempotencyStore idempotencyStore,
            CapabilityPolicyOverrides capabilityPolicyOverrides,
            JsonCodec jsonCodec,
            SchemaValidator schemaValidator,
            MetricsSink metricsSink,
            PermissionEvaluator permissionEvaluator,
            ObjectProvider<ProcedureRunner> procedureRunnerProvider,
            ObjectProvider<ConceptGateway> conceptGatewayProvider
    ) {
        CompiledModelFlowDefinitionProvider flowDefinitionProvider =
                new CompiledModelFlowDefinitionProvider(modelHolder.get());
        modelHolder.addReloadListener((before, after) -> flowDefinitionProvider.reload(after));
        KernelRunner kernelRunner = new KernelRunner(
                eventBus,
                invariantEngine,
                flowDefinitionProvider,
                capabilityDispatcher,
                executionTracer,
                eventStore,
                flowInstanceStore,
                correlationOwnershipStore,
                circuitBreakerStateStore,
                bulkheadStore,
                idempotencyStore,
                capabilityPolicyOverrides,
                jsonCodec,
                schemaValidator,
                metricsSink
        );
        kernelRunner.withPermissionEvaluator(permissionEvaluator);
        // REG-338: a flow's createConcept / updateConcept step is checked against the concept's
        // row-level write rule as the flow's actor, the same gateway rule REST writes pass.
        kernelRunner.withConceptGateway(conceptGatewayProvider.getIfAvailable());
        // Move 5 (docs/MOVE5_CLOSE_ALL_OPEN_PLAN.md, Wave 1A): wires the new callProcedure flow
        // step to the SAME ProcedureRunner/procedure registry PanelRuntime/AggregateRuntime already
        // use, rather than a second, separate procedure-execution mechanism -- ProcedureRunner
        // takes a name and resolves+rebuilds its own DefaultProcedureExecutor per call (see its own
        // execute()); ProcedureExecutor takes an already-resolved ProcedureDefinition, so this
        // adapter just supplies the definition's own name back to it.
        ProcedureRunner procedureRunner = procedureRunnerProvider.getIfAvailable();
        if (procedureRunner != null) {
            // FORM P3-T5b/c: a flow's concept steps run through the runner's step executor, and callers that run a name
            // as a procedure (aggregate hooks, workbench actions) reach the flow of that name through this kernel runner.
            procedureRunner.attach(kernelRunner);
        }
        if (eventStore instanceof InProcEventStore inProcEventStore) {
            inProcEventStore.registerAppendListener(kernelRunner::onEventPersisted);
        }
        return kernelRunner;
    }

    /** D1 Phase 1 fix (was: "REG-208 (B28 lift): same named residual as {@link #invariantEngine}
     * -- GeneratedCrudRuntimeSupport builds its own concept-metadata caches once from the model it
     * is constructed with"): GeneratedCrudRuntimeSupport now takes a {@code Supplier<CompiledModel>}
     * and reads it fresh on every use instead of caching a snapshot -- pass {@code modelHolder::get}
     * rather than {@code modelHolder.get()} so a later {@link ModelHolder#swap} is actually observed.
     * A plain JDK Supplier, not ModelHolder itself, because :kernel adapters (where
     * GeneratedCrudRuntimeSupport lives) cannot depend on NPDevRuntimeHost.
     */
    @Bean
    public GeneratedCrudRuntimeSupport generatedCrudRuntimeSupport(
            ModelHolder modelHolder,
            KernelRunner kernelRunner,
            ObjectProvider<EntityManager> entityManagerProvider,
            CapabilityDispatcher capabilityDispatcher,
            CapabilityRegistry capabilityRegistry,
            ObjectProvider<DataSource> dataSourceProvider,
            RuntimeClock runtimeClock,
            RuntimeInvariantEngineFactory runtimeInvariantEngineFactory,
            AuditLogStore auditLogStore,
            PermissionEvaluator permissionEvaluator,
            IdempotencyStore idempotencyStore,
            ConceptGateway conceptGateway,
            LiveConceptGatewaySemanticPolicy conceptGatewaySemanticPolicy,
            ConceptStore conceptStore,
            // The same property that selects the in-memory ConceptStore (NpdevRuntimeModeConfig) and defaults the
            // same way. An EntityManager can exist while every business row lives in that store -- the step0/trial
            // sandbox boots JPA over an empty H2 for an InMemory-engine model -- so "no EntityManager" alone cannot
            // say where rows and many-to-many membership live.
            @Value("${npdev.storage.mode:in-memory}") String storageMode
    ) {
        GeneratedCrudRuntimeSupport support = new GeneratedCrudRuntimeSupport(
                modelHolder::get,
                kernelRunner,
                entityManagerProvider.getIfAvailable(),
                capabilityDispatcher,
                capabilityRegistry,
                dataSourceProvider.getIfAvailable(),
                runtimeClock,
                runtimeInvariantEngineFactory,
                auditLogStore,
                permissionEvaluator,
                idempotencyStore
        ).withConceptGateway(conceptGateway).withFieldDefaults(conceptGatewaySemanticPolicy)
                .withReferencedRows(conceptStore::findById)
                .withRuleRows(conceptStore)
                .withInMemoryStorage(storageMode != null && "in-memory".equalsIgnoreCase(storageMode.trim()));
        return support;
    }

    @Bean
    public RuntimeClock runtimeClock() {
        return new SystemRuntimeClock();
    }
}
