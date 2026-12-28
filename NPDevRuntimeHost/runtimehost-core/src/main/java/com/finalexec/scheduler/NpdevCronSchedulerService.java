package com.finalexec.scheduler;

import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.CompiledFlow;
import com.npdev.dsl.v1.compiled.CompiledFlowSchedule;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CronSchedules;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.ExecutionResult;
import com.npdev.kernel.ExecutionStatus;
import com.npdev.kernel.KernelRunner;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * LNCH-12: runs every flow that declares a {@code schedule} (cron + tenant scope), one
 * {@link CronTrigger} registration per (flow, tenant) pair, invoking {@link KernelRunner#execute}
 * exactly the way an HTTP-triggered run would -- same authorization (a system principal, see
 * {@link ExecutionContext#system}, never the ControlPanel superuser key), same event emission, so a
 * scheduled run is indistinguishable from an invoked one in the event store except for its actorId.
 *
 * <p>v1 missed-window policy: skip, don't catch up. This falls out of {@link CronTrigger}'s own
 * semantics for free -- it always computes the next fire time from "now", it never queues up
 * missed firings from while the app was down. That is deliberate (see
 * {@code docs/LAUNCH_READINESS_GAPS.md#LNCH-12}), not an oversight: inventing catch-up semantics
 * is exactly the kind of undocumented behavior that corrupts data quietly.</p>
 *
 * <p><b>R2.7:</b> scale this service to two replicas against one database and, without the claim
 * below, EVERY tick double-fires -- each JVM registers its own independent {@link CronTrigger} and
 * calls {@link KernelRunner#execute} with no coordination whatsoever. {@link CronFireClaimStore}
 * closes that gap by reusing RUN-2's proven claim mechanism: before running, this service computes
 * a deterministic {@code scheduledFireTime} for the tick (via {@link #advanceFireTime}, calendar
 * math off the SAME cron expression -- never observed wall-clock "now", which would let scheduler
 * jitter split one logical tick into two different claim keys) and claims exclusive firing rights
 * for (flowName, tenantId, scheduledFireTime) before calling {@link KernelRunner#execute}. Losing
 * the claim means another instance already has this tick -- fall through without running.</p>
 */
@Component
@ConditionalOnProperty(name = "npdev.cronScheduler.enabled", havingValue = "true", matchIfMissing = true)
public class NpdevCronSchedulerService {

    private static final Logger LOG = Logger.getLogger(NpdevCronSchedulerService.class.getName());

    /** A schedule with no tenantScope runs as a caller that names no tenant does (the home tenant without sign-in). */
    private static String unnamedTenant() {
        return ExecutionContext.anonymous().tenantId();
    }

    /** One per JVM, mirroring {@code ResumeCoordinator.RESUMER_ID} exactly. */
    private static final String CLAIMANT_ID = UUID.randomUUID().toString();

    // REG-208 (B28 lift): a live ModelHolder -- start() re-reads modelHolder.get().getFlows() on
    // every (re)registration, and a ModelReloadListener (registered in both constructors below)
    // stops and re-registers every schedule whenever the model swaps, so a reloaded flow's NEW
    // schedule (or a removed flow's absence) takes effect without a restart.
    private final ModelHolder modelHolder;
    private final KernelRunner kernelRunner;
    private final ScheduleOutcomeTracker tracker;
    private final int poolSize;
    private final CronFireClaimStore claimStore;

    private ThreadPoolTaskScheduler taskScheduler;
    private final List<ScheduledFuture<?>> scheduledFutures = new ArrayList<>();

    /**
     * S-3: the zone every cron expression is evaluated in -- the app's {@code admin.timeZone}, UTC when the model
     * declares none (it used to be the server's own default zone, so "0 9 * * *" meant 09:00 wherever the box happened
     * to be). Read from the model on every (re)registration, so a reload that changes the zone moves the schedules too.
     */
    private volatile ZoneId scheduleZone = ZoneOffset.UTC;

    /**
     * R2.7: the deterministic fire-time chain for each (flow, tenant) schedule, keyed by
     * {@link #scheduleKey}. Seeded at registration to "now" and advanced ONLY via
     * {@link CronExpression#next}, so the sequence tracks purely off the cron's own calendar grid --
     * see {@link #advanceFireTime}.
     */
    private final Map<String, CronExpression> cronExpressionsByKey = new ConcurrentHashMap<>();
    private final Map<String, AtomicReference<Instant>> fireAnchorByKey = new ConcurrentHashMap<>();

    /**
     * QUAL-22: {@code dataSource} is resolved through an {@link ObjectProvider} and is OPTIONAL.
     *
     * <p>R2.7 introduced it as a hard constructor dependency, which made this {@code @Component} --
     * enabled by default via {@code matchIfMissing = true} -- unsatisfiable in any context with no
     * DataSource bean. That is not a hypothetical configuration: InMemory mode has no DataSource at
     * all, which is exactly why {@code NpdevCapabilityBindingConfig} resolves its own transaction
     * manager and sequence allocator the same optional way (B18 / R5.3), and why
     * {@code AggregateRuntime} takes an {@code ObjectProvider<PlatformTransactionManager>}. It was
     * caught by {@code NonDefaultRuntimeSurfaceProfileIntegrationTest} failing to load its context
     * with {@code No qualifying bean of type 'javax.sql.DataSource'} on constructor parameter 4.</p>
     *
     * <p>Absent a DataSource the scheduler still runs; what it loses is the multi-instance fire
     * claim, degrading to the single-instance behaviour it had before R2.7. That is the correct
     * degradation: without shared storage there is no second instance to coordinate with.</p>
     */
    /**
     * QUAL-22: kept so every direct caller that predates the ObjectProvider form -- notably
     * {@code NpdevCronSchedulerServiceTest}, which hands in a real DataSource -- compiles and
     * behaves unchanged. Spring uses the ObjectProvider constructor below; this one is for callers
     * that already hold the DataSource. Passing a bare {@code null} here is ambiguous between the
     * two overloads and will not compile; cast it, or use the ObjectProvider form.
     *
     * <p>Adding this second public constructor is exactly why the ObjectProvider one below carries
     * an explicit {@code @Autowired}: with a single public constructor Spring picks it implicitly,
     * but with two and no annotation it falls back to looking for a no-arg constructor and fails
     * with "No default constructor found" -- measured, not assumed.</p>
     */
    /** Convenience overload for existing direct callers (tests) with a plain {@link CompiledModel}
     * and no live {@link ModelHolder} -- wraps it in a non-reloading holder. */
    public NpdevCronSchedulerService(
            CompiledModel compiledModel,
            KernelRunner kernelRunner,
            ScheduleOutcomeTracker tracker,
            int poolSize,
            DataSource dataSource
    ) {
        this(new ModelHolder(compiledModel), kernelRunner, tracker, poolSize, dataSource);
    }

    public NpdevCronSchedulerService(
            ModelHolder modelHolder,
            KernelRunner kernelRunner,
            ScheduleOutcomeTracker tracker,
            int poolSize,
            DataSource dataSource
    ) {
        this.modelHolder = modelHolder;
        this.kernelRunner = kernelRunner;
        this.tracker = tracker;
        this.poolSize = poolSize;
        this.claimStore = dataSource == null ? null : new CronFireClaimStore(dataSource);
        registerReloadListener();
    }

    /** No storage-mode flag known: the DataSource alone decides, as before REG-378 (tests, embedders). */
    public NpdevCronSchedulerService(
            ModelHolder modelHolder,
            KernelRunner kernelRunner,
            ScheduleOutcomeTracker tracker,
            int poolSize,
            ObjectProvider<DataSource> dataSource
    ) {
        this(modelHolder, kernelRunner, tracker, poolSize, dataSource, null);
    }

    /**
     * REG-378: fire claiming needs the durable {@code npdev_cron_fire_claim} table, which exists only when the host
     * runs a JDBC storage mode AND a DataSource exists. The step0/trial sandbox gives an InMemory-engine app a
     * DataSource over an empty H2 with no internal tables, so a claim store built from the DataSource alone made every
     * scheduled fire fail ("Failed seeding cron fire claim row") and no scheduled flow ever ran. The mode is read the
     * way REG-374 reads it: {@code npdev.storage.mode}, default in-memory, trimmed, case-insensitive.
     */
    @Autowired
    public NpdevCronSchedulerService(
            ModelHolder modelHolder,
            KernelRunner kernelRunner,
            ScheduleOutcomeTracker tracker,
            @Value("${npdev.cronScheduler.poolSize:4}") int poolSize,
            ObjectProvider<DataSource> dataSource,
            @Value("${npdev.storage.mode:in-memory}") String storageMode
    ) {
        this.modelHolder = modelHolder;
        this.kernelRunner = kernelRunner;
        this.tracker = tracker;
        this.poolSize = poolSize;
        DataSource resolved = dataSource == null ? null : dataSource.getIfAvailable();
        boolean inMemoryStorage = storageMode != null && "in-memory".equalsIgnoreCase(storageMode.trim());
        this.claimStore = resolved == null || inMemoryStorage ? null : new CronFireClaimStore(resolved);
        if (this.claimStore == null) {
            LOG.info("No durable cron claim table (" + (resolved == null ? "no DataSource" : "in-memory storage mode")
                    + ") -- cron fire claiming is disabled, so this instance "
                    + "fires every scheduled flow itself (single-instance behaviour).");
        }
        registerReloadListener();
    }

    /** REG-208 (B28 lift): stop every currently-registered schedule and re-register from the newly
     * reloaded model -- see the {@code modelHolder} field's own javadoc. Registered from both
     * constructors (rather than once in a shared init method) since {@code modelHolder} must be
     * assigned first; a no-op {@link ModelHolder} (the convenience constructor tests use) never
     * calls listeners at all, so this costs nothing outside production wiring. */
    private void registerReloadListener() {
        if (modelHolder != null) {
            modelHolder.addReloadListener((before, after) -> restart());
        }
    }

    private synchronized void restart() {
        stopScheduling();
        start();
    }

    @PostConstruct
    void start() {
        CompiledModel model = modelHolder.get();
        scheduleZone = model.getSettings() == null ? ZoneOffset.UTC : model.getSettings().zoneId();
        List<CompiledFlow> scheduledFlows = model.getFlows().stream()
                .filter(flow -> flow.getSchedule() != null)
                .toList();
        if (scheduledFlows.isEmpty()) {
            return;
        }

        taskScheduler = new ThreadPoolTaskScheduler();
        taskScheduler.setPoolSize(Math.max(1, poolSize));
        taskScheduler.setThreadNamePrefix("npdev-cron-");
        taskScheduler.initialize();

        for (CompiledFlow flow : scheduledFlows) {
            CompiledFlowSchedule schedule = flow.getSchedule();
            List<String> tenants = schedule.getTenantScope().isEmpty()
                    ? List.of(unnamedTenant())
                    : schedule.getTenantScope();
            String cron = CronSchedules.normalize(schedule.getCron());
            CronTrigger trigger;
            CronExpression cronExpression;
            try {
                trigger = new CronTrigger(cron, scheduleZone);
                cronExpression = CronExpression.parse(cron);
            } catch (IllegalArgumentException malformedCron) {
                LOG.log(Level.SEVERE, "Flow " + flow.getName() + " has an invalid schedule.cron '"
                        + cron + "' -- not registered", malformedCron);
                for (String tenantId : tenants) {
                    String failedTenant = tenantId == null || tenantId.isBlank() ? unnamedTenant() : tenantId.trim();
                    tracker.registerPending(flow.getName(), failedTenant, cron);
                    tracker.recordFailure(flow.getName(), failedTenant,
                            "invalid schedule.cron '" + cron + "': " + malformedCron.getMessage());
                }
                continue;
            }
            for (String tenantId : tenants) {
                String normalizedTenant = tenantId == null || tenantId.isBlank() ? unnamedTenant() : tenantId.trim();
                String key = scheduleKey(flow.getName(), normalizedTenant);
                cronExpressionsByKey.put(key, cronExpression);
                fireAnchorByKey.put(key, new AtomicReference<>(Instant.now()));
                tracker.registerPending(flow.getName(), normalizedTenant, cron);
                ScheduledFuture<?> future = taskScheduler.schedule(
                        () -> runScheduledFlow(flow.getName(), normalizedTenant, key), trigger);
                scheduledFutures.add(future);
            }
        }
    }

    private static String scheduleKey(String flowName, String tenantId) {
        return flowName + "::" + tenantId;
    }

    /**
     * R2.7: the deterministic scheduledFireTime for THIS invocation, computed off the cron's own
     * calendar grid rather than observed wall-clock "now" -- {@link CronExpression#next} always
     * returns the earliest match strictly after the given instant, so a chain that starts at
     * registration and is advanced ONLY by feeding each result back in as the next anchor lands on
     * the SAME sequence of absolute instants regardless of which JVM computes it or how much
     * scheduler-thread jitter delayed the actual callback -- two instances registering within the
     * same cron granularity converge on identical claim keys. {@code updateAndGet} makes the
     * read-compute-write atomic, so two overlapping invocations for the same key (a slow run still
     * executing when the next tick fires) can never both advance from the same anchor.
     *
     * @return null only if the cron expression has no further matches (a fixed-date expression whose
     *         date has passed) or if this key was never registered -- callers must not block firing
     *         on that, since it means "no coordinated claim was possible", not "someone else has it".
     */
    private Instant advanceFireTime(String key) {
        CronExpression cronExpression = cronExpressionsByKey.get(key);
        AtomicReference<Instant> anchor = fireAnchorByKey.get(key);
        if (cronExpression == null || anchor == null) {
            return null;
        }
        return anchor.updateAndGet(previous -> {
            Instant next = nextFire(cronExpression, previous, scheduleZone);
            return next == null ? previous : next;
        });
    }

    /** S-3: the first match of the cron strictly after {@code after}, read as wall-clock time in {@code zone}. */
    static Instant nextFire(CronExpression cronExpression, Instant after, ZoneId zone) {
        ZonedDateTime next = cronExpression.next(after.atZone(zone));
        return next == null ? null : next.toInstant();
    }

    private void runScheduledFlow(String flowName, String tenantId, String scheduleKey) {
        Instant scheduledFireTime = advanceFireTime(scheduleKey);
        if (claimStore != null
                && scheduledFireTime != null
                && !claimStore.tryClaim(flowName, tenantId, scheduledFireTime, CLAIMANT_ID, 0L)) {
            LOG.fine(() -> "Scheduled flow " + flowName + " (tenant " + tenantId + ") skipped at "
                    + scheduledFireTime + " -- another instance already claimed this fire window");
            return;
        }
        ExecutionContext context = ExecutionContext.system(tenantId);
        try {
            ExecutionResult result = kernelRunner.execute(flowName, Map.of(), context);
            if (result != null && result.getStatus() == ExecutionStatus.OK) {
                tracker.recordSuccess(flowName, tenantId);
            } else {
                String error = result == null ? "null_result" : result.getStatus() + " " + result.getError();
                LOG.warning("Scheduled flow " + flowName + " (tenant " + tenantId + ") did not complete successfully: " + error);
                tracker.recordFailure(flowName, tenantId, error);
            }
        } catch (Exception exception) {
            LOG.log(Level.WARNING, "Scheduled flow " + flowName + " (tenant " + tenantId + ") threw", exception);
            tracker.recordFailure(flowName, tenantId, String.valueOf(exception.getMessage()));
        }
    }

    @PreDestroy
    void stop() {
        stopScheduling();
    }

    private void stopScheduling() {
        for (ScheduledFuture<?> future : scheduledFutures) {
            future.cancel(false);
        }
        scheduledFutures.clear();
        cronExpressionsByKey.clear();
        fireAnchorByKey.clear();
        if (taskScheduler != null) {
            taskScheduler.shutdown();
            taskScheduler = null;
        }
    }
}
