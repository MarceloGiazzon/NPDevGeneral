package com.finalexec.npdev.service.pluginipc;

import java.util.Locale;

/**
 * Rung 4 / S2: what the host does when the OS sandbox ({@link PluginBwrapSandbox}) or the OS resource ceilings cannot
 * be provided on this machine. Read from {@code npdev.runtime.plugin-ipc-pool.sandbox}.
 *
 * <ul>
 *   <li>{@link #OFF} -- no OS sandbox is applied at all (a developer's own machine, a test fixture that must not be
 *       sandboxed).</li>
 *   <li>{@link #AUTO} -- apply the sandbox where it can be proven; where it cannot, degrade LOUDLY (a WARNING and the
 *       boot containment line) and keep running. The default outside {@code prod}.</li>
 *   <li>{@link #REQUIRED} -- fail closed: the app refuses to boot ({@code B30:plugin_sandbox_required_unavailable}),
 *       and a child JVM is never spawned unwrapped. The default, and the only accepted value, in {@code prod}.</li>
 * </ul>
 *
 * <p>The pre-S2 value {@code on} is gone: it silently meant {@link #AUTO} while reading like a promise. An unknown
 * value is refused rather than guessed, because a typo of {@code off} or {@code required} that is quietly read as
 * something else is exactly how the old sandbox claim went unnoticed.</p>
 */
public enum PluginSandboxMode {
    OFF,
    AUTO,
    REQUIRED;

    /** The property that selects the mode (Spring relaxed binding applies, as for every other property). */
    public static final String PROPERTY = "npdev.runtime.plugin-ipc-pool.sandbox";

    /**
     * @param raw the configured text; {@code null} or blank means "not configured"
     * @param whenUnset the mode for "not configured" (the caller decides: {@code REQUIRED} in {@code prod}, else {@code AUTO})
     * @throws IllegalArgumentException for any text that is not exactly {@code off}, {@code auto} or {@code required}
     *                                  (case and surrounding blanks ignored); the message names the old {@code on}
     */
    public static PluginSandboxMode parse(String raw, PluginSandboxMode whenUnset) {
        if (raw == null || raw.isBlank()) {
            return whenUnset;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "off" -> OFF;
            case "auto" -> AUTO;
            case "required" -> REQUIRED;
            default -> throw new IllegalArgumentException(PROPERTY + "='" + raw.trim()
                    + "' is not one of off|auto|required ('on' was renamed to 'auto'; 'required' refuses to boot "
                    + "without a working sandbox)");
        };
    }
}
