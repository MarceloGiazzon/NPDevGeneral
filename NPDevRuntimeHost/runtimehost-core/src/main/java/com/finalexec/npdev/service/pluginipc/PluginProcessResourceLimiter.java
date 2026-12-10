package com.finalexec.npdev.service.pluginipc;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

/**
 * Applies OS-level resource ceilings to a plugin child process (SEC-3 Model B step 4, design doc
 * section 3 / section 6 step 4). Two real implementations -- there is no cross-platform JVM API for
 * hard memory/CPU caps on a child process -- selected once via {@link #forCurrentOs()}: {@link
 * LinuxCgroupResourceLimiter} and {@link WindowsJobObjectResourceLimiter}. A platform (or a probe
 * failure) with neither mechanism available degrades to {@link NoOpResourceLimiter}, which leaves the
 * wall-clock timeout as the only containment -- logged loudly, never silently.
 *
 * <p>Two attachment points, because the two real mechanisms attach at different points in a process's
 * lifecycle: Linux wraps the spawn COMMAND itself ({@code systemd-run --scope ...} execs into the real
 * child, so the limit exists before the child's first instruction runs); Windows assigns an
 * already-started process to a Job Object (there is no "start already inside a job" primitive on
 * Windows short of a suspended-process trick this design doesn't need). Both methods have permissive
 * defaults so an implementation only needs to override the one it actually uses.</p>
 */
public interface PluginProcessResourceLimiter {

    boolean isAvailable();

    /**
     * SEC-10 (B30 lift): true when this limiter is actually applying an OS-level network/filesystem
     * sandbox for the given limits (not merely a memory/CPU ceiling) -- used only for the boot-time
     * containment-tier log line. Default false; {@code LinuxCgroupResourceLimiter} overrides it to
     * report its own bubblewrap-proven-and-{@code sandboxEnabled} truth. Windows has no
     * network/filesystem sandbox mechanism at all (its own UI-restriction hardening is unconditional
     * and not reported here), so it never overrides this.
     */
    default boolean networkFilesystemSandboxActive(PluginProcessResourceLimits limits) {
        return false;
    }

    /**
     * Called before {@code ProcessBuilder.start()}; may wrap/prepend the command. Default: unchanged. Equivalent to
     * the three-argument form with {@link PluginSandboxPaths#NONE} -- fine for a limiter with no sandbox, and for a
     * fixture that runs {@code /bin/sh}; a real plugin child JVM must use the three-argument form or it cannot read
     * its own classpath once a sandbox is active.
     */
    default List<String> wrapCommand(List<String> command, PluginProcessResourceLimits limits) {
        return wrapCommand(command, limits, PluginSandboxPaths.NONE);
    }

    /**
     * Same, telling a sandboxing limiter which host paths the child must be able to READ (rung 4 / S1: a sandbox is an
     * allowlist, so the child's own JDK, classpath entries and {@code @argfile} have to be named).
     */
    default List<String> wrapCommand(List<String> command, PluginProcessResourceLimits limits, PluginSandboxPaths sandboxPaths) {
        return command;
    }

    /** Called immediately after the process is spawned; may attach it to an OS limiting construct. */
    default ResourceLimitAttachment attachAfterStart(Process process, PluginProcessResourceLimits limits) throws IOException {
        return ResourceLimitAttachment.NONE;
    }

    /** Live handle to whatever OS construct enforces the limit; closed alongside the process it guards. */
    interface ResourceLimitAttachment extends AutoCloseable {
        ResourceLimitAttachment NONE = () -> { };

        @Override
        void close();
    }

    /**
     * Picks (and caches, per classloading of this class -- effectively once per JVM) the real limiter for
     * the current OS, falling back to {@link NoOpResourceLimiter} the moment a real mechanism cannot be
     * proven available. Never throws: an unavailable mechanism is a degrade, not a startup failure.
     */
    static PluginProcessResourceLimiter forCurrentOs() {
        return Holder.INSTANCE;
    }

    final class Holder {
        private static final PluginProcessResourceLimiter INSTANCE = detect();

        private Holder() {
        }

        private static PluginProcessResourceLimiter detect() {
            String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            try {
                if (osName.contains("win")) {
                    PluginWindowsJobObjectResourceLimiter windows = new PluginWindowsJobObjectResourceLimiter();
                    return windows.isAvailable() ? windows : new PluginNoOpResourceLimiter();
                }
                if (osName.contains("linux")) {
                    PluginLinuxCgroupResourceLimiter linux = new PluginLinuxCgroupResourceLimiter();
                    // The ceilings and the sandbox are independent: a host with bubblewrap but no cgroup delegation
                    // (or the reverse) still gets the half it can prove.
                    return linux.isAvailable() || linux.sandboxProven() ? linux : new PluginNoOpResourceLimiter();
                }
            } catch (RuntimeException | LinkageError probeFailure) {
                // A probe failure (e.g. JNA native library missing/incompatible) must degrade, not crash
                // the host -- this is defence-in-depth on top of the wall-clock timeout, never the sole
                // containment mechanism.
                return new PluginNoOpResourceLimiter();
            }
            return new PluginNoOpResourceLimiter();
        }
    }
}
