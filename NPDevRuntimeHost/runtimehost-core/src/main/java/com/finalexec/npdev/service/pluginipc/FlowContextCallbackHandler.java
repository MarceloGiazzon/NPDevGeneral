package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityErrorKind;
import com.npdev.kernel.CapabilityResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Rung 4 / S3.3: the HOST end of a sandboxed flow's context -- answers every {@code flow-ctx} callback the child sends for ONE
 * invocation, from the host's own {@link FlowContextBridge} (never from anything the child says about tenant or actor).
 * One instance per invocation, used by the single thread that runs the session, so its counters need no locking.
 *
 * <p>Order of refusal, none of which touches data: the per-run callback ceiling, an operation the host does not serve, malformed
 * arguments, a concept outside the flow's {@code affectedConcepts} (when {@link FlowCodeHostSettings.ConceptAllowlistMode#ENFORCE}),
 * the per-run record ceiling (S4: summed over every callback, because one callback can carry a very long list).
 * Only a callback that reaches the bridge counts as an <em>effect</em> callback: it is what decides, if the run later dies,
 * whether a retry is safe ({@link FlowCodeHost}).</p>
 *
 * <p>What goes back to the child is wire-safe JSON: a stored row's date/time values become their ISO-8601 text, the same text the
 * HTTP layer would carry. (In-process the author gets the typed value; this is the one visible difference of the sandbox.)</p>
 */
final class FlowContextCallbackHandler {

    static final String CONCEPT_NOT_ALLOWED = "FLOW_CTX_CONCEPT_NOT_ALLOWED";
    static final String ARGS_INVALID = "FLOW_CTX_ARGS_INVALID";
    static final String UNKNOWN_OPERATION = "FLOW_CTX_UNKNOWN_OPERATION";
    static final String CALLBACK_LIMIT = "FLOW_CTX_CALLBACK_LIMIT";
    static final String RECORD_LIMIT = "FLOW_CTX_RECORD_LIMIT";
    static final String SAVE_FAILED = "FLOW_CTX_SAVE_FAILED";
    static final String SAVE_RESULT_NOT_WIRE_SAFE = "FLOW_CTX_SAVE_RESULT_NOT_WIRE_SAFE";

    private static final Logger LOG = Logger.getLogger(FlowContextCallbackHandler.class.getName());

    private final FlowContextBridge bridge;
    private final Set<String> affectedConcepts;
    private final FlowCodeHostSettings settings;
    private int callbacksServed;
    private int effectCallbacks;
    private int recordsRequested;

    FlowContextCallbackHandler(FlowContextBridge bridge, Set<String> affectedConcepts, FlowCodeHostSettings settings) {
        this.bridge = Objects.requireNonNull(bridge, "bridge");
        this.affectedConcepts = Set.copyOf(Objects.requireNonNull(affectedConcepts, "affectedConcepts"));
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /** Every callback received, refused or served. */
    int callbacksServed() {
        return callbacksServed;
    }

    /** Callbacks that reached the bridge -- the ones that may have changed data. */
    int effectCallbacks() {
        return effectCallbacks;
    }

    CapabilityResult handle(CapabilityCall call) {
        callbacksServed++;
        if (callbacksServed > settings.maxCallbacksPerInvocation()) {
            return refuse(CALLBACK_LIMIT, "A flow may make at most " + settings.maxCallbacksPerInvocation()
                    + " context calls per run");
        }
        if (!ManifestDrivenFlowCodeHandler.CALLBACK_CAPABILITY.equals(call.capability()) || !"saveMany".equals(call.operation())) {
            return refuse(UNKNOWN_OPERATION, "The flow context does not serve " + call.capability() + "." + call.operation());
        }
        return saveMany(call.args());
    }

    private CapabilityResult saveMany(List<Object> args) {
        if (args == null || args.size() != 2 || !(args.get(0) instanceof String concept) || concept.isBlank()) {
            return refuse(ARGS_INVALID, "saveMany takes (concept, records)");
        }
        List<Map<String, Object>> records = recordsOf(args.get(1));
        if (records == null) {
            return refuse(ARGS_INVALID, "saveMany records must be a list of objects");
        }
        if (records.isEmpty()) {
            return CapabilityResult.success(List.of());
        }
        if (!affectedConcepts.contains(concept)) {
            String message = "Concept '" + concept + "' is not one of this flow's affectedConcepts " + affectedConcepts;
            if (settings.conceptAllowlistMode() == FlowCodeHostSettings.ConceptAllowlistMode.ENFORCE) {
                return refuse(CONCEPT_NOT_ALLOWED, message
                        + "; declare it in the flow's metadata \"affectedConcepts\" (comma separated) to let the class write it");
            }
            LOG.log(Level.WARNING, "{0} (served: allowlist mode is WARN)", message);
        }
        if ((long) recordsRequested + records.size() > settings.maxRecordsPerInvocation()) {
            return refuse(RECORD_LIMIT, "A flow may save at most " + settings.maxRecordsPerInvocation()
                    + " records per run (" + recordsRequested + " already asked for, this call carries " + records.size() + ")");
        }
        recordsRequested += records.size();
        effectCallbacks++;
        List<Map<String, Object>> saved;
        try {
            saved = bridge.saveMany(concept, records);
        } catch (RuntimeException exception) {
            // A record may already be stored (saveMany is not atomic): this callback still counts as an effect.
            return CapabilityResult.failure(SAVE_FAILED,
                    exception.getClass().getSimpleName() + ": " + exception.getMessage(),
                    CapabilityErrorKind.PERMANENT, Map.of("concept", concept));
        }
        try {
            Object safe = PluginIpcJsonSafeValues.sanitizeForWire(saved == null ? List.of() : saved);
            PluginIpcJsonSafeValues.requireJsonSafe("flow-ctx.saveMany.result", safe);
            return CapabilityResult.success(safe);
        } catch (PluginIpcJsonSafeValues.NotJsonSafeException exception) {
            return CapabilityResult.failure(SAVE_RESULT_NOT_WIRE_SAFE, exception.getMessage(),
                    CapabilityErrorKind.PERMANENT, Map.of("concept", concept));
        }
    }

    private static List<Map<String, Object>> recordsOf(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            return null;
        }
        List<Map<String, Object>> records = new ArrayList<>(list.size());
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> map)) {
                return null;
            }
            Map<String, Object> record = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    return null;
                }
                record.put(key, entry.getValue());
            }
            records.add(record);
        }
        return records;
    }

    private static CapabilityResult refuse(String code, String message) {
        return CapabilityResult.failure(code, message, CapabilityErrorKind.PERMANENT, Map.of());
    }
}
