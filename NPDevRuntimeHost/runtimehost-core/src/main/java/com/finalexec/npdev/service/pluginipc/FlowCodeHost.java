package com.finalexec.npdev.service.pluginipc;

import com.finalexec.npdev.service.RuntimePluginAdapterRegistry;
import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityErrorKind;
import com.npdev.kernel.CapabilityResult;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Rung 4 / S3.3: runs a flow's trusted-source code in a sandboxed pooled worker and tells the caller, honestly, what happened.
 * The one entry the generated flow adapter calls (S3.4) instead of invoking the author's class in the host JVM.
 *
 * <p><b>The retry rule -- the reason this class exists.</b> The kernel retries a TRANSIENT or TIMEOUT failure, and a flow's saves
 * are not idempotent and not atomic (each record is its own transaction). So a failure of the ISOLATION itself -- the worker
 * died, was killed at its deadline, broke the protocol, sent a frame that was too large -- is classified by what had already
 * happened, counted on the host, never reported by the child:</p>
 * <ul>
 *   <li><b>no save had reached the host</b>: nothing was written, a retry is safe -- a would-be PERMANENT failure becomes
 *       TRANSIENT (TIMEOUT and TRANSIENT stay as they are);</li>
 *   <li><b>at least one save had reached the host</b>: the failure is PERMANENT with {@code details.partialEffects=true} and the
 *       count, and the message says why it is not retried. Never TRANSIENT, never TIMEOUT: a retry could save the same
 *       records twice.</li>
 * </ul>
 * <p>A failure the AUTHOR's code produced ({@code FLOW_CODE_*}) is deterministic and stays PERMANENT, but when saves had already
 * happened it carries the same {@code partialEffects} detail so whoever reads it knows data was written.</p>
 */
public final class FlowCodeHost {

    private final PluginIpcChildProcessPool pool;
    private final FlowCodeHostSettings settings;

    public FlowCodeHost(PluginIpcChildProcessPool pool, FlowCodeHostSettings settings) {
        this.pool = Objects.requireNonNull(pool, "pool");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /**
     * @param capability       the generated action capability id (the key of the flow's {@code flow-code-refs.json} entry)
     * @param bridge           the host's real context; the child's tenant/actor are THIS bridge's, never the child's own claim
     * @param affectedConcepts the concepts the flow declares it changes (see {@link FlowCodeHostSettings#conceptAllowlistMode()})
     */
    public CapabilityResult run(String capability, FlowContextBridge bridge, Set<String> affectedConcepts) {
        Objects.requireNonNull(capability, "capability");
        FlowContextCallbackHandler callbacks = new FlowContextCallbackHandler(bridge, affectedConcepts, settings);
        PluginIpcHostSession session = PluginIpcHostSession.forFlowCode(
                ManifestDrivenFlowCodeHandler.CALLBACK_CAPABILITY, callbacks::handle);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("tenantId", bridge.tenantId());
        snapshot.put("actorId", bridge.actorId());
        CapabilityCall call = new CapabilityCall(
                capability, "generatedAction", ManifestDrivenFlowCodeHandler.ADAPTER_ID, "execute", List.of(snapshot));
        CapabilityResult result;
        try {
            result = pool.invoke(session, carrier(capability), call, Map.of(), ManifestDrivenFlowCodeHandler.class.getName());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            result = CapabilityResult.failure("PLUGIN_EXECUTION_INTERRUPTED", "The flow run was interrupted",
                    CapabilityErrorKind.PERMANENT, Map.of("capability", capability));
        } catch (RuntimeException exception) {
            result = CapabilityResult.failure("PLUGIN_EXECUTION_HOST_ERROR",
                    exception.getClass().getSimpleName() + ": " + exception.getMessage(),
                    CapabilityErrorKind.PERMANENT, Map.of("capability", capability));
        }
        return classify(result, callbacks.effectCallbacks());
    }

    /** {@link #run} in the shapes the generated flow adapter already returns for an in-process run (S3.4). */
    public FlowCodeOutcome runAction(String capability, FlowContextBridge bridge, Set<String> affectedConcepts) {
        return FlowCodeOutcome.of(run(capability, bridge, affectedConcepts));
    }

    /** Package-visible for the unit tests: the whole retry rule is this method. */
    static CapabilityResult classify(CapabilityResult result, int effectCallbacks) {
        if (result.ok()) {
            return result;
        }
        String code = result.error().code();
        boolean isolationFailure = code != null && (code.startsWith("PLUGIN_IPC_") || code.startsWith("PLUGIN_EXECUTION_")
                || PluginIpcChildProcessPool.POOL_EXHAUSTED_CODE.equals(code));
        Map<String, Object> details = new LinkedHashMap<>(result.error().details() == null ? Map.of() : result.error().details());
        details.put("effectCallbacks", effectCallbacks);
        String message = result.error().message();
        CapabilityErrorKind kind = result.error().kind();
        if (effectCallbacks > 0) {
            details.put("partialEffects", true);
            if (isolationFailure) {
                kind = CapabilityErrorKind.PERMANENT;
                message = message + " -- the flow had already made " + effectCallbacks
                        + " save call(s) before this, so it is NOT retried automatically: a retry could save the same records twice";
            }
        } else if (isolationFailure && kind == CapabilityErrorKind.PERMANENT) {
            kind = CapabilityErrorKind.TRANSIENT;
            details.put("retrySafe", true);
        }
        return CapabilityResult.failure(code, message, kind, details);
    }

    /** The pool wants a plugin contribution to hand its session; a flow session never reads it (it serves one capability). */
    private static RuntimePluginAdapterRegistry.RegisteredAdapterContribution carrier(String capability) {
        return new RuntimePluginAdapterRegistry.RegisteredAdapterContribution(
                "flow-code", "1", capability, "execute", ManifestDrivenFlowCodeHandler.ADAPTER_ID, capability, "flow-code", capability);
    }
}
