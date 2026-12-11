package com.finalexec.npdev.service.pluginipc;

import com.finalexec.boundary.BoundaryBootException;
import com.finalexec.boundary.BoundaryViolation;

import java.time.Instant;
import java.util.Locale;

/**
 * Rung 4 / S6: the boot decision for the flow-code setting, in the same {@code B30:<slug>} refusal convention as
 * {@link PluginSandboxBootGate} ({@code FinalExecApplication} turns a {@link BoundaryBootException} into exit code 4).
 *
 * <p>A flow's trusted-source code now runs ONLY in a sandboxed worker; there is no in-process mode. The old property
 * {@value #PROPERTY} (which once chose {@code off|child}) is therefore either blank, or {@code child} (what every app does
 * anyway), and nothing else boots:
 * <ul>
 *   <li>{@value #CODE_IN_PROCESS_REMOVED} -- the property still says {@code off}: an old configuration asking for the code to
 *       run in the app's JVM. That choice no longer exists, and silently ignoring it would let an operator believe they had
 *       picked something;</li>
 *   <li>{@value #CODE_MODE_INVALID} -- any other text.</li>
 * </ul>
 * Plain Java with no Spring and no I/O, so every branch is a unit test. The sandbox the worker then runs in is enforced by the
 * pool's own gate ({@link PluginSandboxBootGate}), which is why this one does not repeat it.
 */
public final class FlowCodeBootGate {

    /** The retired selector. Kept only so a stale value is refused by name instead of being ignored. */
    public static final String PROPERTY = "npdev.runtime.flow-code.isolation";

    public static final String CODE_MODE_INVALID = "B30:flow_code_isolation_mode_invalid:";
    public static final String CODE_IN_PROCESS_REMOVED = "B30:flow_code_in_process_removed:";

    private FlowCodeBootGate() {
    }

    /**
     * @param raw the configured text of {@value #PROPERTY}; {@code null} or blank means "not configured"
     * @throws BoundaryBootException for {@code off} (removed) and for any text that is not {@code child}
     */
    public static void check(String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        String text = raw.trim().toLowerCase(Locale.ROOT);
        if ("child".equals(text)) {
            return;
        }
        if ("off".equals(text)) {
            throw refuse(CODE_IN_PROCESS_REMOVED + " " + PROPERTY + "=off asks for a flow's trusted-source code to run in the app's "
                    + "own JVM, and that no longer exists: the code always runs in a sandboxed worker. Remove the setting.");
        }
        throw refuse(CODE_MODE_INVALID + " " + PROPERTY + "='" + raw.trim() + "' is not 'child' (or unset). Remove the setting.");
    }

    private static BoundaryBootException refuse(String message) {
        return new BoundaryBootException(new BoundaryViolation("B30", "boot", message, Instant.now()));
    }
}
