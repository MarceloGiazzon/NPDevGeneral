package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ports.CapabilityAdapter;

import java.util.Map;

/**
 * Rung 4 / S3.0 fixture: plugin code that never returns (a {@code while (true)}, here a sleep so it burns no CPU). Before the
 * hard deadline this held a pooled worker and a host thread forever. Lives only in runtimehost-core's test tree -- no twin.
 */
public final class SleepForeverPluginHandler implements CapabilityAdapter {

    public SleepForeverPluginHandler(PluginIpcCallbackClient callbackClient) {
        // Unused: never calls back into the host.
    }

    @Override
    public String adapterId() {
        return "auditlog-inproc";
    }

    @Override
    public String capability() {
        return "auditLog";
    }

    @Override
    public CapabilityResult invoke(CapabilityCall call, Map<String, Object> contextState) {
        try {
            Thread.sleep(Long.MAX_VALUE);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return CapabilityResult.success(Map.of("unexpected", "returned"));
    }
}
