package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.CapabilityResult;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Rung 4 / S3.4: what the generated flow adapter needs to know about one sandboxed flow run, in the three shapes it already
 * has for an in-process run -- so isolating a flow does not change what a caller of the flow sees.
 *
 * <ul>
 *   <li>{@link #output()} -- the author's method returned a map (the in-process {@code GeneratedActionCapabilityResult.ok}).</li>
 *   <li>{@link #authorError()} -- the author's own code failed. In-process that is a caught {@code RuntimeException} reported
 *       as a SUCCESSFUL capability call carrying {@code "<SimpleName>: <message>"}; the same text is rebuilt here from the
 *       child's {@code details.exceptionType} so the HTTP response is identical in {@code off} and {@code child} mode.
 *       A value the author produced that cannot cross the wire is the author's failure too.</li>
 *   <li>{@link #isolationFailure()} -- the isolation or the platform failed (worker died, deadline, pool exhausted, a
 *       broken manifest). Already classified by {@link FlowCodeHost} (retry-safe or {@code partialEffects}); the adapter
 *       returns it as the capability failure it is, never dressed up as an author error.</li>
 * </ul>
 * Exactly one of the three is set.
 */
public record FlowCodeOutcome(Map<String, Object> output, String authorError, CapabilityResult isolationFailure) {

    public FlowCodeOutcome {
        int set = (output != null ? 1 : 0) + (authorError != null ? 1 : 0) + (isolationFailure != null ? 1 : 0);
        if (set != 1) {
            throw new IllegalArgumentException("exactly one of output/authorError/isolationFailure must be set, got " + set);
        }
    }

    /** @param classified the result of {@link FlowCodeHost#run}, already through the retry rule */
    @SuppressWarnings("unchecked")
    public static FlowCodeOutcome of(CapabilityResult classified) {
        if (classified.ok()) {
            Object value = classified.value();
            if (value == null) {
                return new FlowCodeOutcome(Map.of(), null, null);
            }
            if (value instanceof Map<?, ?> map) {
                return new FlowCodeOutcome(
                        Collections.unmodifiableMap(new LinkedHashMap<>((Map<String, Object>) map)), null, null);
            }
            return new FlowCodeOutcome(null, null, CapabilityResult.failure(
                    ManifestDrivenFlowCodeHandler.RESULT_INVALID,
                    "The sandboxed flow answered with " + value.getClass().getName() + " instead of a map",
                    com.npdev.kernel.CapabilityErrorKind.CONTRACT, Map.of()));
        }
        String code = classified.error().code();
        String message = classified.error().message() == null ? "" : classified.error().message().trim();
        if (ManifestDrivenFlowCodeHandler.FAILED.equals(code)) {
            Object type = classified.error().details() == null ? null : classified.error().details().get("exceptionType");
            String exceptionType = type == null ? null : String.valueOf(type);
            String simpleName = exceptionType == null ? "RuntimeException" : simpleName(exceptionType);
            // The child reports the class name as the message when the author's exception had none; in-process that
            // reads "SimpleName: " with an empty message, so give back the same text.
            String shown = exceptionType != null && message.equals(exceptionType) ? "" : message;
            return new FlowCodeOutcome(null, simpleName + ": " + shown, null);
        }
        if (ManifestDrivenFlowCodeHandler.RESULT_INVALID.equals(code)
                || ManifestDrivenFlowCodeHandler.VALUE_NOT_WIRE_SAFE.equals(code)) {
            return new FlowCodeOutcome(null, code + ": " + message, null);
        }
        return new FlowCodeOutcome(null, null, classified);
    }

    /** {@code Class.getSimpleName()} of a binary name: {@code a.b.Outer$Inner} is {@code Inner}, as in-process. */
    static String simpleName(String binaryName) {
        String afterPackage = binaryName.substring(binaryName.lastIndexOf('.') + 1);
        return afterPackage.substring(afterPackage.lastIndexOf('$') + 1);
    }
}
