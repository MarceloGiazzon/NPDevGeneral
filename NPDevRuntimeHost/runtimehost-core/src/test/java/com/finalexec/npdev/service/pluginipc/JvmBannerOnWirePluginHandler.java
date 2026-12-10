package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ports.CapabilityAdapter;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Fixture: what a worker JVM does when it cannot commit memory under an OS ceiling -- HotSpot prints its fatal-error banner
 * to STDOUT (which is the wire) and the process dies. Writes that banner to the real stdout and halts, like the JVM does.
 * Test tree of runtimehost-core only.
 */
public final class JvmBannerOnWirePluginHandler implements CapabilityAdapter {

    static final String BANNER = "#\n# There is insufficient memory for the Java Runtime Environment to continue.\n"
            + "# Native memory allocation (mmap) failed to map 71303168 bytes for committing reserved memory.\n";

    public JvmBannerOnWirePluginHandler(PluginIpcCallbackClient callbackClient) {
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
            FileOutputStream wire = new FileOutputStream(FileDescriptor.out);
            wire.write(BANNER.getBytes(StandardCharsets.US_ASCII));
            wire.flush();
        } catch (IOException ignored) {
            // the host closing its end first is fine: the process is about to die anyway
        }
        Runtime.getRuntime().halt(1);
        return CapabilityResult.success(Map.of("unexpected", "returned"));
    }
}
