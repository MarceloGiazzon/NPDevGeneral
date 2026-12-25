package com.finalexec.config;

import com.npdev.adapters.audit.inproc.InProcAuditLogStore;
import com.npdev.adapters.audit.jdbc.JdbcAuditLogStore;
import com.npdev.adapters.bulkhead.inproc.InProcBulkheadStore;
import com.npdev.adapters.bulkhead.postgres.PostgresAdvisoryBulkheadStore;
import com.npdev.adapters.circuit.inproc.InProcCircuitBreakerStateStore;
import com.npdev.adapters.circuit.jdbc.JdbcCircuitBreakerStateStore;
import com.npdev.adapters.eventstore.jdbc.JdbcEventStore;
import com.npdev.adapters.events.inproc.InProcEventStore;
import com.npdev.adapters.flowinstance.inproc.InProcCorrelationOwnershipStore;
import com.npdev.adapters.flowinstance.inproc.InProcFlowInstanceStore;
import com.npdev.adapters.flowinstance.jdbc.JdbcCorrelationOwnershipStore;
import com.npdev.adapters.flowinstance.jdbc.JdbcFlowInstanceStore;
import com.npdev.adapters.idempotency.inproc.InProcIdempotencyStore;
import com.npdev.adapters.idempotency.jdbc.JdbcIdempotencyStore;
import com.npdev.adapters.runtime.validation.RuntimeSettings;
import com.npdev.adapters.tracestore.PersistentExecutionTracer;
import com.npdev.adapters.tracestore.jdbc.JdbcTraceStore;
import com.npdev.adapters.tracing.inproc.InProcExecutionTracer;
import com.finalexec.db.JdbcBusinessConceptStore;
import com.finalexec.db.SideChannelPool;
import com.finalexec.tracing.ChainedExecutionTracer;
import com.finalexec.tracing.TracingPackBridge;
import com.npdev.kernel.capability.CapabilityPolicyOverrides;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.BulkheadStore;
import com.npdev.kernel.ports.CircuitBreakerStateStore;
import com.npdev.kernel.ports.ConceptStore;
import com.npdev.kernel.ports.CorrelationOwnershipStore;
import com.npdev.kernel.ports.EventStore;
import com.npdev.kernel.ports.ExecutionTracer;
import com.npdev.kernel.ports.FlowInstanceStore;
import com.npdev.kernel.ports.IdempotencyStore;
import com.npdev.kernel.ports.JsonCodec;
import com.npdev.kernel.ports.TraceQuery;
import com.npdev.kernel.ports.TraceStore;
import com.npdev.kernel.trace.FlowTrace;
import com.npdev.kernel.trace.TraceSummary;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import javax.sql.DataSource;

import java.util.List;
import java.util.Optional;

@Configuration
public class NpdevRuntimeModeConfig {

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "in-memory", matchIfMissing = true)
    public EventStore inProcEventStore() {
        return new InProcEventStore();
    }

    /** See {@link SideChannelPool}: bookkeeping stores get their own small pool so they cannot starve the request pool. */
    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "jdbc")
    public SideChannelPool sideChannelPool(DataSource dataSource,
                                           @Value("${npdev.datasource.side-channel.max-pool-size:10}") int maxPoolSize) {
        return new SideChannelPool(dataSource, maxPoolSize);
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "jdbc")
    public EventStore jdbcEventStore(SideChannelPool sideChannel) {
        return new JdbcEventStore(sideChannel.dataSource());
    }

    /**
     * The ONE in-memory trace recorder, shared by the tracer that writes traces and the TraceStore
     * that reads them back. Held in a neutral type so this bean is never itself an ExecutionTracer
     * or TraceStore autowire candidate (REG-229's NoUniqueBeanDefinitionException).
     */
    public static final class InProcTraceRecorder {
        private final InProcExecutionTracer tracer = new InProcExecutionTracer();

        public List<TraceSummary> searchSummaries(TraceQuery query) {
            return tracer.searchSummaries(query);
        }
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "in-memory", matchIfMissing = true)
    public InProcTraceRecorder inProcTraceRecorder() {
        return new InProcTraceRecorder();
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "in-memory", matchIfMissing = true)
    public ExecutionTracer inProcExecutionTracer(InProcTraceRecorder recorder,
                                                 ObjectProvider<TracingPackBridge> tracingBridge) {
        return chained(recorder.tracer, tracingBridge);
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "in-memory", matchIfMissing = true)
    public FlowInstanceStore inProcFlowInstanceStore() {
        return new InProcFlowInstanceStore();
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "in-memory", matchIfMissing = true)
    public CorrelationOwnershipStore inProcCorrelationOwnershipStore() {
        return new InProcCorrelationOwnershipStore();
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "jdbc")
    public FlowInstanceStore jdbcFlowInstanceStore(SideChannelPool sideChannel) {
        return new JdbcFlowInstanceStore(sideChannel.dataSource());
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "jdbc")
    public CorrelationOwnershipStore jdbcCorrelationOwnershipStore(SideChannelPool sideChannel) {
        return new JdbcCorrelationOwnershipStore(sideChannel.dataSource());
    }

    @Bean
    @Primary
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "in-memory", matchIfMissing = true)
    public TraceStore inProcTraceStore(InProcTraceRecorder recorder) {
        // Unlike its sibling ports (EventStore, FlowInstanceStore, ...), TraceStore never had an
        // in-memory bean -- only jdbcTraceStore below, gated on npdev.storage.mode=jdbc. Any app
        // booted with the default (unset/in-memory) storage mode failed at startup with
        // "No qualifying bean of type 'com.npdev.kernel.ports.TraceStore'" because KernelFacade
        // requires TraceStore unconditionally. TraceStore.noop() already existed for exactly this
        // case but was never wired into Spring config. Found booting NPDevSamples/dsl-conformance-max
        // (an InMemory-engine model) under the step0 trial profile.
        //
        // REG-229: @Primary because InProcExecutionTracer (wired below as inProcExecutionTracer's
        // ExecutionTracer instance) also `implements TraceStore` incidentally -- once that bean is
        // actually instantiated, Spring's type-based lookup sees it as a second TraceStore candidate
        // and throws NoUniqueBeanDefinitionException. This was masked until REG-229's DataSource fix
        // let the ExecutionTracer bean construct successfully in in-memory mode for the first time in
        // these particular contexts; this bean, not the tracer's incidental interface, is the one
        // real TraceStore for in-memory storage mode.
        //
        // It used to be TraceStore.noop(), which made GET /api/v1/traces/{executionId} a 404 for
        // EVERY in-memory-mode app: the tracer recorded each trace and nothing could read it back
        // (AsyncWaitResumeE2EIT, CI 2026-09-30: a COMPLETED execution's trace 404'd). It is now a
        // view over the same recorder the tracer writes to -- implementing only TraceStore, so it adds
        // no new ExecutionTracer/TraceSummaryStore candidate.
        InProcExecutionTracer traces = recorder.tracer;
        return new TraceStore() {
            @Override
            public void save(FlowTrace trace) {
                traces.save(trace);
            }

            @Override
            public Optional<FlowTrace> findByExecutionId(String executionId) {
                return traces.findByExecutionId(executionId);
            }

            @Override
            public List<FlowTrace> search(TraceQuery query) {
                return traces.search(query);
            }
        };
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "jdbc")
    public TraceStore jdbcTraceStore(SideChannelPool sideChannel) {
        return new JdbcTraceStore(sideChannel.dataSource());
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "in-memory", matchIfMissing = true)
    public AuditLogStore inProcAuditLogStore() {
        return new InProcAuditLogStore();
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "jdbc")
    public AuditLogStore jdbcAuditLogStore(SideChannelPool sideChannel) {
        return new JdbcAuditLogStore(sideChannel.dataSource());
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "in-memory", matchIfMissing = true)
    public CircuitBreakerStateStore inProcCircuitBreakerStateStore() {
        return new InProcCircuitBreakerStateStore();
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "jdbc")
    public CircuitBreakerStateStore jdbcCircuitBreakerStateStore(SideChannelPool sideChannel) {
        return new JdbcCircuitBreakerStateStore(sideChannel.dataSource());
    }

    @Bean
    public BulkheadStore bulkheadStore(
            @Value("${npdev.database.engine:InMemory}") String engine,
            @Value("${npdev.storage.mode:in-memory}") String storageMode,
            ObjectProvider<DataSource> dataSourceProvider
    ) {
        if ("jdbc".equalsIgnoreCase(storageMode) && "Postgres".equalsIgnoreCase(engine)) {
            DataSource dataSource = dataSourceProvider.getIfAvailable();
            if (dataSource == null) {
                throw new IllegalStateException("DataSource is required for Postgres bulkhead store.");
            }
            return new PostgresAdvisoryBulkheadStore(dataSource);
        }
        return new InProcBulkheadStore();
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "in-memory", matchIfMissing = true)
    public IdempotencyStore inProcIdempotencyStore() {
        return new InProcIdempotencyStore();
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "jdbc")
    public IdempotencyStore jdbcIdempotencyStore(SideChannelPool sideChannel) {
        return new JdbcIdempotencyStore(sideChannel.dataSource());
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "jdbc")
    public ExecutionTracer jdbcExecutionTracer(TraceStore traceStore, ObjectProvider<TracingPackBridge> tracingBridge) {
        return chained(new PersistentExecutionTracer(traceStore), tracingBridge);
    }

    /**
     * S4: composes the storage-mode tracer with the optional tracing-pack bridge into a single
     * {@link ExecutionTracer} bean, so the kernel binder's sole injection point never sees two
     * candidates. The bridge is registered separately (see {@link #tracingPackBridge}) but is NOT
     * itself an {@code ExecutionTracer} -- {@link #chained} wraps it into the chain only when
     * present.
     */
    private static ExecutionTracer chained(ExecutionTracer primary, ObjectProvider<TracingPackBridge> tracingBridge) {
        TracingPackBridge bridge = tracingBridge.getIfAvailable();
        return bridge == null ? primary : new ChainedExecutionTracer(primary, bridge);
    }

    /**
     * S4 (Tracing pack): bridges kernel execution traces into the tracing pack's
     * {@code trace_entries} business table so the trace viewer panel can display them.
     * Best-effort: a missing table (pack not composed) is silently ignored inside the bridge,
     * and the bean can be disabled entirely via {@code npdev.tracing.pack-bridge.enabled=false}.
     * REG-229: every consumer already treats this bean as optional (injected only through
     * {@code ObjectProvider<TracingPackBridge>#getIfAvailable()}), but unlike every other
     * JDBC-backed bean in this class it was missing the {@code npdev.storage.mode=jdbc} guard --
     * so Spring still tried to construct it, and failed with NoSuchBeanDefinitionException for
     * DataSource, whenever DataSourceAutoConfiguration is excluded (e.g. an InMemory-engine
     * generated app, which bakes that exclusion into application-npdev-db.properties). Gated on
     * storage mode the same way every sibling DataSource-consuming bean in this class is (not
     * {@code @ConditionalOnBean(DataSource.class)}: this is a plain user {@code @Configuration},
     * processed before deferred auto-configurations like DataSourceAutoConfiguration register
     * their bean, so a bean-presence condition here would be evaluation-order-dependent).
     */
    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "jdbc")
    @ConditionalOnExpression("${npdev.tracing.pack-bridge.enabled:true}")
    public TracingPackBridge tracingPackBridge(SideChannelPool sideChannel) {
        return new TracingPackBridge(sideChannel.dataSource());
    }

    /** FORM P5-T5: the tenant-keyed "row changed" hub behind GET /api/live (publishers: the store decorator below). */
    @Bean(destroyMethod = "shutdown")
    public com.finalexec.live.LiveChangeHub liveChangeHub() {
        return new com.finalexec.live.LiveChangeHub();
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "in-memory", matchIfMissing = true)
    public ConceptStore inMemoryConceptStore(ModelHolder modelHolder, com.finalexec.live.LiveChangeHub liveChangeHub) {
        InMemoryConceptStore store = new InMemoryConceptStore(modelHolder.get());
        // REG-208 (B28 lift): repoints the store at the reloaded model IN PLACE -- every already-
        // stored record survives (see InMemoryConceptStore.setModel's own javadoc); only the
        // delete-cascade rules a later delete enforces change.
        modelHolder.addReloadListener((before, after) -> store.setModel(after));
        return new com.finalexec.db.RollupConceptStoreDecorator(
                new com.finalexec.live.LiveChangeStoreDecorator(store, liveChangeHub), modelHolder::get);
    }

    @Bean
    @ConditionalOnProperty(name = "npdev.storage.mode", havingValue = "jdbc")
    public ConceptStore jdbcConceptStore(DataSource dataSource, ModelHolder modelHolder, com.finalexec.live.LiveChangeHub liveChangeHub,
            ObjectProvider<org.springframework.transaction.PlatformTransactionManager> transactionManager) {
        // P8 prelude: every ConceptStore write funnels through here, so concept rollups[] are
        // maintained once for CRUD, flows, aggregate commits and agent writes alike.
        // FORM P5-T5: the live decorator sits INSIDE the rollup one so a rollup's parent write is announced too.
        // The transaction is what lets a parent's rule undo the child write that would break it.
        var manager = transactionManager.getIfAvailable();
        return new com.finalexec.db.RollupConceptStoreDecorator(
                new com.finalexec.live.LiveChangeStoreDecorator(new JdbcBusinessConceptStore(dataSource, modelHolder), liveChangeHub),
                modelHolder::get,
                manager == null ? com.npdev.kernel.ports.TransactionRunner.none() : new SpringTransactionRunner(manager));
    }

    @Bean
    public RuntimeSettings runtimeSettings(
            @Value("${npdev.runtime.mode:inproc}") String mode,
            @Value("${npdev.scheduler.enabled:true}") boolean schedulerEnabled,
            @Value("${npdev.scheduler.batch-limit:${npdev.resume.limit:1000}}") int schedulerBatchLimit,
            @Value("${npdev.scheduler.tick-millis:${npdev.resume.pollMs:2000}}") int schedulerTickMillis,
            @Value("${npdev.auth.enabled:true}") boolean authEnabled,
            @Value("${npdev.api.max-body-bytes:262144}") int apiMaxBodyBytes,
            @Value("${npdev.api.max-json-depth:128}") int apiMaxJsonDepth,
            @Value("${spring.datasource.url:}") String datasourceUrl,
            @Value("${spring.datasource.username:}") String datasourceUser,
            @Value("${spring.datasource.password:}") String datasourcePassword,
            @Value("${npdev.capability.circuit.open-after-failures:5}") int circuitOpenAfterFailures,
            @Value("${npdev.capability.circuit.open-seconds:30}") int circuitOpenSeconds,
            @Value("${npdev.capability.bulkhead.max-concurrent-default:8}") int bulkheadMaxConcurrentDefault,
            @Value("${npdev.capability.idempotency.max-bytes:16384}") int idempotencyMaxBytes,
            @Value("${npdev.capability.policy-overrides-json:}") String capabilityPolicyOverridesJson,
            @Value("${npdev.trial.flyway-history-check-required:true}") boolean flywayHistoryCheckRequired
    ) {
        return new RuntimeSettings(
                mode,
                schedulerEnabled,
                schedulerBatchLimit,
                schedulerTickMillis,
                authEnabled,
                apiMaxBodyBytes,
                apiMaxJsonDepth,
                datasourceUrl,
                datasourceUser,
                datasourcePassword,
                circuitOpenAfterFailures,
                circuitOpenSeconds,
                bulkheadMaxConcurrentDefault,
                idempotencyMaxBytes,
                capabilityPolicyOverridesJson,
                flywayHistoryCheckRequired
        );
    }

    @Bean
    public CapabilityPolicyOverrides capabilityPolicyOverrides(RuntimeSettings runtimeSettings, JsonCodec jsonCodec) {
        return CapabilityPolicyOverrides.fromJson(runtimeSettings.capabilityPolicyOverridesJson(), jsonCodec);
    }
}
