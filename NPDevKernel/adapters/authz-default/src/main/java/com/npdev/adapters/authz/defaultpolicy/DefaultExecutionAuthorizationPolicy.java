package com.npdev.adapters.authz.defaultpolicy;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledRole;
import com.npdev.dsl.v1.compiled.IdentityPackTableNames;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.auth.Permission;
import com.npdev.kernel.auth.RolePermissions;
import com.npdev.kernel.execution.FlowInstance;
import com.npdev.kernel.ports.ExecutionAuthorizationPolicy;
import com.npdev.kernel.ports.TenantIsolationPolicy;
import com.npdev.kernel.ports.TraceQuery;
import com.npdev.kernel.trace.FlowTrace;

import javax.sql.DataSource;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class DefaultExecutionAuthorizationPolicy implements ExecutionAuthorizationPolicy {
    private static final Logger LOG = Logger.getLogger(DefaultExecutionAuthorizationPolicy.class.getName());

    private final TenantIsolationPolicy tenantIsolationPolicy;
    private final Supplier<DataSource> dataSourceSupplier;

    /**
     * REG-239 (B28 lift): everything this policy derives from the compiled model, held as ONE
     * immutable unit. Both pieces are still computed once per model (never per request) -- the
     * change is only that "once per model" now means once per LIVE model rather than once per
     * process. Grouping them means a permission check running concurrently with a hot reload can
     * never observe the new model's roles paired with the old model's identity tables.
     *
     * <p>{@code identityTables} (REG-177) is empty when {@code compiledModel} is null (several
     * constructors here allow that, see the two-arg ctor's own doc) or this app doesn't compose
     * the identity pack at all (internal.tables=false is a normal, supported configuration).
     */
    private record ModelDerivedState(
            Map<String, Set<Permission>> appDeclaredRoles,
            Optional<IdentityPackTableNames> identityTables
    ) {
    }

    private volatile ModelDerivedState modelState;

    public DefaultExecutionAuthorizationPolicy() {
        this(new DefaultTenantIsolationPolicy());
    }

    public DefaultExecutionAuthorizationPolicy(TenantIsolationPolicy tenantIsolationPolicy) {
        this(tenantIsolationPolicy, null);
    }

    /**
     * Wave 3 (RC-B1, {@code MOVE11_RUNTIME_CONFIGURATION_PLAN} Part B.1): {@code compiledModel} may
     * be null (no app-declared roles -- behaves exactly as before this constructor existed). When
     * present, every {@link CompiledRole#grants()} name is resolved against the real
     * {@link Permission} enum HERE, at construction (boot) time, so a typo'd/renamed grant name
     * fails loudly during app startup instead of silently granting nothing the first time a user
     * with that role makes a request (the same "an input the evaluator cannot handle is an error"
     * rule X0 established for every other evaluator in the platform).
     */
    public DefaultExecutionAuthorizationPolicy(TenantIsolationPolicy tenantIsolationPolicy, CompiledModel compiledModel) {
        this(tenantIsolationPolicy, compiledModel, () -> null);
    }

    /**
     * Move 14 Phase C item C2 (RC-B3): {@code dataSourceSupplier} is consulted FRESH on every
     * {@link #hasPermission(ExecutionContext, Permission)} call, never cached -- the same
     * "re-derive every request" contract {@code IdentityRoleLookup}/{@code token_version} already
     * established, so a runtime permission-subset revoke takes effect on the actor's very next
     * request. A {@code Supplier} (not a bare {@link DataSource}) because this module has no
     * dependency on Spring's {@code ObjectProvider}, and the caller (RuntimeHost's
     * {@code NpdevAuthConfig}) already holds one whose {@code getIfAvailable()} this can wrap
     * directly. {@code () -> null} (this class's own default, and every pre-existing caller that
     * still uses the two-arg constructor) means "no override ever configured" -- identical to
     * behavior before this constructor existed.
     */
    public DefaultExecutionAuthorizationPolicy(
            TenantIsolationPolicy tenantIsolationPolicy, CompiledModel compiledModel,
            Supplier<DataSource> dataSourceSupplier) {
        this.tenantIsolationPolicy = Objects.requireNonNull(tenantIsolationPolicy, "tenantIsolationPolicy");
        this.dataSourceSupplier = dataSourceSupplier == null ? () -> null : dataSourceSupplier;
        this.modelState = deriveFrom(compiledModel);
    }

    /**
     * REG-239 (B28 lift): rebuilds this policy's model-derived state in place after a hot model
     * reload, so a role added/removed/regranted by the reloaded model takes effect on the very next
     * permission check -- the SAME instance keeps being used by every existing holder of the
     * {@link ExecutionAuthorizationPolicy} interface reference. The same "build once, rebuild in
     * place on reload" idiom {@code ReloadableInvariantEngine} and {@code capabilityRegistry} use,
     * rather than re-deriving per request: this is on the permission-check hot path, and per-request
     * re-derivation would also move {@link #toPermission}'s fail-loud grant-name validation off the
     * startup path, which is exactly what the three-arg constructor's own doc says must not happen.
     *
     * <p>Deliberately allowed to throw: the caller is a {@code ModelHolder.ModelReloadListener},
     * and {@code ModelHolder.swap} notifies listeners inside its write lock specifically so a
     * throwing listener surfaces as the RELOAD's failure. A reloaded model whose {@code roles[]}
     * declares an unrecognized grant therefore fails the reload loudly, exactly as it fails startup
     * loudly today, instead of either degrading every subsequent request or silently keeping the
     * pre-reload permission set.
     */
    public void setModel(CompiledModel model) {
        this.modelState = deriveFrom(model);
    }

    private static ModelDerivedState deriveFrom(CompiledModel compiledModel) {
        return new ModelDerivedState(
                toAppDeclaredRoles(compiledModel),
                compiledModel == null
                        ? Optional.empty()
                        : IdentityPackTableNames.tryResolve(compiledModel));
    }

    private static Map<String, Set<Permission>> toAppDeclaredRoles(CompiledModel compiledModel) {
        if (compiledModel == null) {
            return Map.of();
        }
        Map<String, Set<Permission>> byName = new LinkedHashMap<>();
        for (CompiledRole role : compiledModel.getRoles()) {
            String normalizedName = RolePermissions.normalizeRoleName(role.name());
            if (normalizedName == null) {
                continue;
            }
            Set<Permission> permissions = new LinkedHashSet<>();
            for (String grant : role.grants()) {
                permissions.add(toPermission(role.name(), grant));
            }
            byName.put(normalizedName, permissions);
        }
        return Map.copyOf(byName);
    }

    private static Permission toPermission(String roleName, String grant) {
        String normalized = grant == null ? "" : grant.trim().toUpperCase(Locale.ROOT);
        try {
            return Permission.valueOf(normalized);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException(
                    "Role \"" + roleName + "\" declares grant \"" + grant + "\", which is not a "
                            + "recognized platform permission (" + java.util.Arrays.toString(Permission.values())
                            + "). Fix the app model's roles[] declaration.",
                    exception);
        }
    }

    @Override
    public boolean canExecuteFlow(ExecutionContext requester, String flowName) {
        return isRequesterAuthorized(requester)
                && hasPermission(requester, Permission.EXECUTE_FLOW)
                && flowName != null
                && !flowName.isBlank();
    }

    @Override
    public boolean canReadFlowDefinitions(ExecutionContext requester) {
        return isRequesterAuthorized(requester) && hasPermission(requester, Permission.READ_FLOW_DEFINITIONS);
    }

    @Override
    public boolean canReadTrace(ExecutionContext requester, FlowTrace trace) {
        if (!isRequesterAuthorized(requester)
                || !hasPermission(requester, Permission.READ_TRACES)
                || trace == null
                || trace.meta() == null) {
            return false;
        }
        return tenantIsolationPolicy.sameTenant(requester.tenantId(), trace.meta().tenantId());
    }

    @Override
    public boolean canSearchTraces(ExecutionContext requester, TraceQuery query) {
        if (!isRequesterAuthorized(requester)
                || !hasPermission(requester, Permission.READ_TRACES)
                || query == null) {
            return false;
        }
        if (query.tenantId() == null || query.tenantId().isBlank()) {
            return false;
        }
        return tenantIsolationPolicy.sameTenant(requester.tenantId(), query.tenantId());
    }

    /**
     * REG-45: resuming a suspended flow requires the same tenant <b>and the originating actor</b>.
     *
     * <p>Tenant scoping alone was not enough. {@code resumeExecution} returns the resulting
     * {@code ExecutionResult}, which carries the flow's accumulated state — records the flow read
     * under the <em>original</em> actor's row-level {@code access.read} scope. So any holder of
     * {@code RESUME_EXECUTIONS} could resume a colleague's suspended flow and be handed data they
     * could not have read directly. The row-level scoping LNCH-13 enforces on the concept surface had
     * no equivalent on the execution surface; this is it.</p>
     *
     * <p><b>An instance with no recorded actor stays tenant-scoped only.</b> {@code FlowInstance}
     * normalises a blank {@code actorId} to null, which is what a flow started anonymously, by the
     * cron scheduler, or before this field was populated looks like. Requiring equality against null
     * would make every one of those permanently unresumable — turning a data-scoping fix into an
     * availability regression for exactly the stuck flows an operator most needs to recover. Where
     * there is no owner to protect, there is nothing for actor-scoping to add.</p>
     *
     * <p>Only the HTTP resume endpoint consults this policy. The kernel's event-driven and scheduler
     * resume paths do not, so background recovery is unaffected — verified before tightening it.</p>
     */
    @Override
    public boolean canResumeExecution(ExecutionContext requester, FlowInstance instance) {
        if (!isRequesterAuthorized(requester)
                || !hasPermission(requester, Permission.RESUME_EXECUTIONS)
                || instance == null) {
            return false;
        }
        if (!tenantIsolationPolicy.sameTenant(requester.tenantId(), instance.tenantId())) {
            return false;
        }
        String owner = instance.actorId();
        if (owner == null || owner.isBlank()) {
            return true;
        }
        return owner.equals(requester.actorId());
    }

    @Override
    public boolean canPublishEvent(ExecutionContext requester, String eventName, String correlationId) {
        if (!isRequesterAuthorized(requester) || !hasPermission(requester, Permission.PUBLISH_EVENTS)) {
            return false;
        }
        if (eventName == null || eventName.isBlank()) {
            return false;
        }
        return correlationId != null && !correlationId.isBlank();
    }

    @Override
    public boolean canReadExecution(ExecutionContext requester, FlowInstance instance) {
        if (!isRequesterAuthorized(requester)
                || instance == null
                || !tenantIsolationPolicy.sameTenant(requester.tenantId(), instance.tenantId())) {
            return false;
        }
        // The person who started a run follows it (the screen's progress notice reads it) without being able to
        // read anyone else's; listing runs, traces and events still takes the permission.
        return startedBy(instance, requester) || hasPermission(requester, Permission.READ_EXECUTIONS);
    }

    private static boolean startedBy(FlowInstance instance, ExecutionContext requester) {
        return requester.hasActor() && requester.actorId().equals(instance.actorId());
    }

    @Override
    public boolean canListExecutions(ExecutionContext requester, String tenantId) {
        if (!isRequesterAuthorized(requester)
                || !hasPermission(requester, Permission.READ_EXECUTIONS)
                || tenantId == null
                || tenantId.isBlank()) {
            return false;
        }
        return tenantIsolationPolicy.sameTenant(requester.tenantId(), tenantId);
    }

    @Override
    public boolean canReadEvents(ExecutionContext requester, String tenantId) {
        if (!isRequesterAuthorized(requester)
                || !hasPermission(requester, Permission.READ_EVENTS)
                || tenantId == null
                || tenantId.isBlank()) {
            return false;
        }
        return tenantIsolationPolicy.sameTenant(requester.tenantId(), tenantId);
    }

    @Override
    public boolean canUseDebugView(ExecutionContext requester) {
        return isRequesterAuthorized(requester) && hasPermission(requester, Permission.READ_ADMIN_HEALTH);
    }

    @Override
    public boolean canReadAudit(ExecutionContext requester) {
        return isRequesterAuthorized(requester) && hasPermission(requester, Permission.READ_AUDIT);
    }

    @Override
    public boolean canReadFailures(ExecutionContext requester) {
        return isRequesterAuthorized(requester) && hasPermission(requester, Permission.READ_FAILURES);
    }

    @Override
    public boolean canReadAdminOps(ExecutionContext requester) {
        return isRequesterAuthorized(requester) && hasPermission(requester, Permission.READ_ADMIN_HEALTH);
    }

    private static boolean isRequesterAuthorized(ExecutionContext requester) {
        if (requester == null) {
            return false;
        }
        String tenantId = requester.tenantId();
        if (tenantId == null || tenantId.isBlank()) {
            return false;
        }
        if ("default".equalsIgnoreCase(tenantId)) {
            LOG.log(Level.WARNING, "Denying flow/event/execution authorization for reserved sentinel "
                    + "tenantId \"default\" -- \"default\" is not a usable tenant identity; register a "
                    + "real tenant (POST /api/admin/tenants) and use it instead.");
            return false;
        }
        return true;
    }

    private boolean hasPermission(ExecutionContext requester, Permission permission) {
        // REG-239: read the volatile ONCE -- a reload landing mid-check must not let this call see
        // one model's identity tables and another model's roles.
        ModelDerivedState state = this.modelState;
        Map<String, Set<String>> overrides;
        try {
            overrides = requester == null || state.identityTables().isEmpty()
                    ? Map.of()
                    : IdentityPermissionOverrideLookup.overridesFor(
                            dataSourceSupplier.get(), state.identityTables().get(),
                            requester.tenantId(), requester.actorId());
        } catch (IdentityPermissionOverrideLookup.OverrideLookupUnavailable unknown) {
            return false; // SEC-15: unknown overrides fail closed; the lookup already logged why
        }
        return RolePermissions.hasPermission(requester, permission, state.appDeclaredRoles(), overrides);
    }
}
