package com.finalexec.npdev.service.pluginipc;

import com.finalexec.boundary.BoundaryBootException;
import com.finalexec.boundary.BoundaryViolation;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Rung 4 / S2: the boot-time decision that makes {@code sandbox=required} fail closed (boundary B30). Plain Java with
 * no Spring and no I/O of its own -- the limiter it asks has already probed the host -- so every branch is a unit test.
 *
 * <p>Two refusals, each carrying a stable code in its message (the same {@code B30:<slug>} convention as
 * {@code PluginBytecodeBootGate}; {@code FinalExecApplication} turns a {@link BoundaryBootException} into exit code 4):</p>
 * <ul>
 *   <li>{@value #CODE_NOT_REQUIRED_IN_PROD} -- the {@code prod} profile with anything but {@code required};</li>
 *   <li>{@value #CODE_REQUIRED_UNAVAILABLE} -- {@code required} on a host that cannot supply the OS sandbox, the
 *       ceiling mechanism, or has no ceilings configured. Every missing piece is named with its remedy.</li>
 * </ul>
 * {@code off} and {@code auto} never fail outside {@code prod}: they keep today's loud degrade.
 */
public final class PluginSandboxBootGate {

    public static final String CODE_REQUIRED_UNAVAILABLE = "B30:plugin_sandbox_required_unavailable:";
    public static final String CODE_NOT_REQUIRED_IN_PROD = "B30:plugin_sandbox_not_required_in_prod:";
    public static final String CODE_MODE_INVALID = "B30:plugin_sandbox_mode_invalid:";

    private PluginSandboxBootGate() {
    }

    /** Turns {@link PluginSandboxMode#parse} failures into the boot refusal an operator can act on. */
    public static PluginSandboxMode parseMode(String raw, boolean prodProfile) {
        try {
            return PluginSandboxMode.parse(raw, prodProfile ? PluginSandboxMode.REQUIRED : PluginSandboxMode.AUTO);
        } catch (IllegalArgumentException invalid) {
            throw refuse(CODE_MODE_INVALID + " " + invalid.getMessage(), invalid);
        }
    }

    /**
     * @param limits the limits the pool will use ({@link PluginProcessResourceLimits#sandboxMode()} is the mode)
     * @param limiter the limiter the pool will use; its answers are the host truth
     * @param prodProfile whether the {@code prod} Spring profile is active
     * @throws BoundaryBootException when the combination must not boot
     */
    public static void check(PluginProcessResourceLimits limits, PluginProcessResourceLimiter limiter, boolean prodProfile) {
        PluginSandboxMode mode = limits.sandboxMode();
        if (prodProfile && mode != PluginSandboxMode.REQUIRED) {
            throw refuse(CODE_NOT_REQUIRED_IN_PROD + " in the prod profile plugin code may only run with "
                    + PluginSandboxMode.PROPERTY + "=required (it is '" + mode.name().toLowerCase(java.util.Locale.ROOT)
                    + "'). Set it to required -- or remove the plugin:java-source / plugin:java-controller mounts "
                    + "from the model so the app has no plugin code to isolate.", null);
        }
        if (mode != PluginSandboxMode.REQUIRED) {
            return;
        }
        List<String> missing = new ArrayList<>();
        if (!limiter.networkFilesystemSandboxActive(limits)) {
            missing.add("the OS sandbox is not available (Linux only: install bubblewrap -- 'apt install bubblewrap' -- and "
                    + "make sure unprivileged user namespaces are allowed; the WARNING logged just before this says why "
                    + "the probe failed. A Docker container normally cannot do either, so a prod Docker app with "
                    + "plugin code refuses to boot until a container sandbox exists -- run it on a Linux host or VM)");
        }
        if (!limiter.isAvailable()) {
            missing.add("no OS resource-ceiling mechanism is available (needs a systemd --user session where "
                    + "'systemd-run --user --scope' applies memory and CPU limits, or a writable delegated cgroup)");
        }
        if (limits.memoryLimitMb() == null || limits.cpuRatePercent() == null) {
            missing.add("no memory/CPU ceiling is configured (set npdev.runtime.plugin-ipc-pool.memory-limit-mb and "
                    + "npdev.runtime.plugin-ipc-pool.cpu-rate-percent to values above 0)");
        }
        if (!missing.isEmpty()) {
            throw refuse(CODE_REQUIRED_UNAVAILABLE + " " + PluginSandboxMode.PROPERTY + "=required but "
                    + String.join("; and ", missing) + ". Use auto/off only outside prod.", null);
        }
    }

    private static BoundaryBootException refuse(String message, Throwable cause) {
        BoundaryViolation violation = new BoundaryViolation("B30", "boot", message, Instant.now());
        return cause == null ? new BoundaryBootException(violation) : new BoundaryBootException(violation, cause);
    }
}
