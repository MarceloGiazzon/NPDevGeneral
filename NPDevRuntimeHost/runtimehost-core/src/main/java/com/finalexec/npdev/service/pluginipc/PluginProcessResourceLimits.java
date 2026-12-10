package com.finalexec.npdev.service.pluginipc;

import java.util.Objects;

/**
 * Config-driven ceilings for one plugin child process (SEC-3 Model B step 4, design doc section 3).
 * Either numeric field may be {@code null}, meaning that dimension is unbounded -- there is no
 * principled platform-wide default without real usage data (design section 3), so callers must opt
 * in explicitly.
 *
 * <p>{@code sandboxMode} (SEC-10, B30 lift; rung 4 / S2) is a SEPARATE axis, not a third resource ceiling: it
 * says what to do about the OS-level network/filesystem sandbox {@link PluginLinuxCgroupResourceLimiter} applies
 * through bubblewrap ({@link PluginBwrapSandbox}), independent of whether a memory/CPU ceiling is
 * configured at all. {@link PluginSandboxMode#OFF} applies none, {@link PluginSandboxMode#AUTO} applies it where it
 * can be proven and degrades loudly where it cannot, {@link PluginSandboxMode#REQUIRED} refuses to boot (and refuses
 * to spawn) without it. {@link #NONE} and the two-argument constructor therefore mean "sandbox AUTO": a test fixture
 * that must not be sandboxed passes {@link PluginSandboxMode#OFF} explicitly.</p>
 */
public record PluginProcessResourceLimits(Integer memoryLimitMb, Integer cpuRatePercent, PluginSandboxMode sandboxMode) {

    public static final PluginProcessResourceLimits NONE = new PluginProcessResourceLimits(null, null, PluginSandboxMode.AUTO);

    public PluginProcessResourceLimits {
        Objects.requireNonNull(sandboxMode, "sandboxMode");
    }

    /** Convenience for existing 2-arg call sites -- sandbox mode {@link PluginSandboxMode#AUTO}. */
    public PluginProcessResourceLimits(Integer memoryLimitMb, Integer cpuRatePercent) {
        this(memoryLimitMb, cpuRatePercent, PluginSandboxMode.AUTO);
    }

    /** True unless the mode is {@link PluginSandboxMode#OFF}: the sandbox is to be applied where it can be. */
    public boolean sandboxEnabled() {
        return sandboxMode != PluginSandboxMode.OFF;
    }

    public boolean isEmpty() {
        return memoryLimitMb == null && cpuRatePercent == null;
    }
}
