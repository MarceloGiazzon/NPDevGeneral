package com.finalexec.npdev.service.pluginipc;

import java.time.Duration;
import java.util.Objects;

/**
 * Rung 4 / S3.0: the two wall-clock bounds the plugin worker pool enforces itself, independent of any caller.
 *
 * <ul>
 *   <li>{@code invokeTimeout} -- the HARD cap on one invocation. When it expires the worker's process is killed (the
 *       blocked pipe read then ends), the call fails with {@code PLUGIN_EXECUTION_TIMEOUT}, and the pool replaces the
 *       worker. The engine's own, softer timeout ({@code TimeBoundedPluginExecutionEngine}) can only abandon the waiting
 *       thread -- it cannot interrupt a read on a pipe -- so before this a {@code while (true)} in plugin code held a worker
 *       and a host thread forever.</li>
 *   <li>{@code acquireTimeout} -- how long a caller waits for an idle worker. Past it the call fails fast with
 *       {@code PLUGIN_POOL_EXHAUSTED} instead of queueing without bound.</li>
 * </ul>
 */
public record PluginIpcPoolTimeouts(Duration invokeTimeout, Duration acquireTimeout) {

    public static final PluginIpcPoolTimeouts DEFAULT =
            new PluginIpcPoolTimeouts(Duration.ofSeconds(30), Duration.ofSeconds(5));

    public PluginIpcPoolTimeouts {
        Objects.requireNonNull(invokeTimeout, "invokeTimeout");
        Objects.requireNonNull(acquireTimeout, "acquireTimeout");
        if (invokeTimeout.isZero() || invokeTimeout.isNegative()) {
            throw new IllegalArgumentException("npdev.runtime.plugin-ipc-pool.invoke-timeout-ms must be > 0, got " + invokeTimeout.toMillis());
        }
        if (acquireTimeout.isZero() || acquireTimeout.isNegative()) {
            throw new IllegalArgumentException("npdev.runtime.plugin-ipc-pool.acquire-timeout-ms must be > 0, got " + acquireTimeout.toMillis());
        }
    }

    public static PluginIpcPoolTimeouts ofMillis(long invokeTimeoutMs, long acquireTimeoutMs) {
        return new PluginIpcPoolTimeouts(Duration.ofMillis(invokeTimeoutMs), Duration.ofMillis(acquireTimeoutMs));
    }
}
