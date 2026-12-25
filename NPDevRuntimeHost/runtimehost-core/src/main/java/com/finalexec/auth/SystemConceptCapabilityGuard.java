package com.finalexec.auth;

import com.npdev.dsl.v1.compiled.CompiledCapability;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.SqlIdentifierSupport;
import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityErrorKind;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ports.CapabilityDispatcher;
import com.npdev.kernel.ports.TenantScope;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The persistence capability goes to the database directly, not through the {@code ConceptGateway}, so
 * {@link IdentityRowGuardConceptGateway} never sees it. A flow step that names its concept from the request
 * ({@code $input.x}) would otherwise let whoever runs the flow read or write password hashes, reset tokens, two-step
 * secrets, sign-in sessions and the platform's own {@code npdev_} tables.
 *
 * <p>A {@code system} concept is kept by the platform alone, so it is refused here for every caller. The adapters
 * derive a table name from a name they do not know, so every rule here is judged on the concept whose name or table
 * the call reaches, however it is spelled, and a name that reaches no declared concept is refused.
 */
public final class SystemConceptCapabilityGuard implements CapabilityDispatcher {

    private static final String PERSISTENCE = "persistence";
    /**
     * REG-389 follow-up: the DSL's real type string for a persistence capability -- what
     * {@code ModelCompiler#addImplicitDeploymentDefaults} actually emits, and what every compiled
     * flow step's {@code capabilityType} carries, regardless of what the model calls the capability
     * itself ({@code persistence}, a second store, a pack-qualified one, ...). Comparing against the
     * bare {@code "persistence"} here (as this guard once did) never matched that real string, so a
     * persistence capability under any other name reached a system concept or a platform table with
     * no refusal at all -- proved live: a flow calling a capability named {@code repo} read
     * {@code identity::Credential} rows an identically-shaped call on the capability literally named
     * {@code persistence} was correctly refused for.
     */
    private static final String PERSISTENCE_TYPE = "PersistenceCapability";
    private static final String PLATFORM_TABLE_PREFIX = "npdev";
    static final String UNDECLARED_CODE = "UNDECLARED_CONCEPT";

    private final CapabilityDispatcher delegate;
    private final Supplier<CompiledModel> model;
    private final boolean guardIdentityWrites;

    public SystemConceptCapabilityGuard(CapabilityDispatcher delegate, Supplier<CompiledModel> model) {
        this(delegate, model, false);
    }

    /**
     * REG-389 follow-up: {@code guardIdentityWrites} (true only with {@code npdev.auth.mode=jwt}, same flag
     * {@link IdentityRowGuardConceptGateway} takes) extends that SAME rule to a flow's raw persistence
     * capability -- a save/delete that names {@code identity::User}/{@code identity::Role}/
     * {@code identity::UserRole} (identity-pack, but not {@code system}) never reaches the record-API gateway
     * at all, so without this it had no check: proved live, an ordinary signed-in user inserted its own
     * {@code identity::UserRole} row and signed back in with the granted role.
     */
    public SystemConceptCapabilityGuard(CapabilityDispatcher delegate, Supplier<CompiledModel> model,
                                        boolean guardIdentityWrites) {
        this.delegate = delegate;
        this.model = model;
        this.guardIdentityWrites = guardIdentityWrites;
    }

    @Override
    public CapabilityResult invoke(CapabilityCall call, Map<String, Object> contextState) {
        String target = call == null ? null : persistenceTarget(call, contextState);
        CompiledModel compiled = target == null ? null : model.get();
        if (target != null) {
            List<CompiledConcept> reached = conceptsReached(compiled, target);
            if (reached.stream().anyMatch(CompiledConcept::isSystem)
                    || (reached.isEmpty() && key(target).startsWith(PLATFORM_TABLE_PREFIX))) {
                return refusal(call, IdentityRowGuardConceptGateway.SYSTEM_CODE,
                        "These records are kept by the platform and are not available to flows");
            }
            if (guardIdentityWrites && isWrite(call) && !isOperatorOrPlatform(contextState)
                    && reached.stream().anyMatch(IdentityRowGuardConceptGateway::isIdentityConcept)) {
                return refusal(call, IdentityRowGuardConceptGateway.MANAGED_CODE,
                        "Users and roles are changed on the Users screen, not through a flow");
            }
            if (compiled != null && reached.isEmpty() && !isFlowsOwnEntity(target, contextState)) {
                return refusal(call, UNDECLARED_CODE,
                        "A flow can only store and read the concepts the model declares");
            }
        }
        return delegate.invoke(call, contextState);
    }

    private CapabilityResult refusal(CapabilityCall call, String code, String message) {
        return CapabilityResult.failure(
                code,
                message,
                CapabilityErrorKind.AUTH,
                Map.of("capability", call.capability(), "operation", call.operation()));
    }

    private static boolean isWrite(CapabilityCall call) {
        String operation = call.operation() == null ? "" : call.operation().trim();
        return "save".equalsIgnoreCase(operation) || "delete".equalsIgnoreCase(operation);
    }

    /** The entity the model gives the flow itself; the kernel sets it, never the caller. */
    private static boolean isFlowsOwnEntity(String target, Map<String, Object> contextState) {
        return contextState != null && target.equals(contextState.get("_npdevEntityName"));
    }

    /**
     * Mirrors {@code FlowActor}'s own keys ("actorRoles" / "actorSystem"), stamped into every flow's state at
     * {@code KernelRunner.execute()} and carried unchanged into {@code CapabilityDispatcher.invoke()}'s
     * contextState -- {@code FlowActor} itself is package-private to the kernel module, so this reads the same
     * contract by its known shape instead of importing it.
     */
    private static boolean isOperatorOrPlatform(Map<String, Object> contextState) {
        if (contextState == null) {
            return false;
        }
        if (Boolean.TRUE.equals(contextState.get("actorSystem"))) {
            return true;
        }
        Object roles = contextState.get("actorRoles");
        if (roles instanceof Iterable<?> iterable) {
            for (Object role : iterable) {
                if ("SUPERUSER".equalsIgnoreCase(String.valueOf(role))) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public boolean requiresBoundedAsyncDispatch(CapabilityCall call) {
        return delegate.requiresBoundedAsyncDispatch(call);
    }

    /** The concept or table a persistence call is aimed at, or {@code null} for any other call. */
    private String persistenceTarget(CapabilityCall call, Map<String, Object> contextState) {
        if (!isPersistence(call)) {
            return null;
        }
        List<Object> args = call.args();
        int first = !args.isEmpty() && args.get(0) instanceof TenantScope ? 1 : 0;
        if ("save".equalsIgnoreCase(call.operation().trim()) && args.size() - first == 1) {
            // save(entity) names no concept: the dispatcher takes it from the flow's own entity name.
            Object entity = contextState == null ? null : contextState.get("_npdevEntityName");
            return entity == null ? null : String.valueOf(entity);
        }
        Object concept = args.size() > first ? args.get(first) : null;
        return concept == null ? null : String.valueOf(concept);
    }

    /** By the call's own name or type, and by the type the model declares: a model may name the capability anything. */
    private boolean isPersistence(CapabilityCall call) {
        if (PERSISTENCE.equalsIgnoreCase(call.capability().trim())
                || (call.capabilityType() != null && PERSISTENCE_TYPE.equalsIgnoreCase(call.capabilityType().trim()))) {
            return true;
        }
        CompiledModel compiled = model.get();
        if (compiled == null) {
            return false;
        }
        for (CompiledCapability capability : compiled.getCapabilities()) {
            if (call.capability().trim().equalsIgnoreCase(capability.getName())
                    && PERSISTENCE_TYPE.equalsIgnoreCase(capability.getType())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The declared concepts a target reaches. A declared name reaches that concept alone, as it does in the adapters;
     * any other text reaches every concept whose name or table it folds into.
     */
    private static List<CompiledConcept> conceptsReached(CompiledModel compiled, String target) {
        if (compiled == null) {
            return List.of();
        }
        for (CompiledConcept concept : compiled.getConcepts()) {
            if (concept.getName().equalsIgnoreCase(target)) {
                return List.of(concept);
            }
        }
        String wanted = key(target);
        return compiled.getConcepts().stream()
                .filter(concept -> wanted.equals(key(concept.getName()))
                        || wanted.equals(key(SqlIdentifierSupport.tableName(concept))))
                .toList();
    }

    /**
     * Letters and digits only, lower case, no trailing {@code s}: every spelling the adapter's table derivation folds
     * into one table has one key.
     */
    private static String key(String name) {
        StringBuilder out = new StringBuilder(name.length());
        for (int index = 0; index < name.length(); index++) {
            char current = name.charAt(index);
            if (Character.isLetterOrDigit(current)) {
                out.append(Character.toLowerCase(current));
            }
        }
        while (out.length() > 0 && out.charAt(out.length() - 1) == 's') {
            out.setLength(out.length() - 1);
        }
        return out.toString();
    }
}
