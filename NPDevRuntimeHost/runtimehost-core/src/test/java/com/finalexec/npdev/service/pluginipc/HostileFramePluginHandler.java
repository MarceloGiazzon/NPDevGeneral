package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ports.CapabilityAdapter;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Map;

/**
 * Rung 4 / S3.0 fixture: a hostile child. It bypasses the (capped) frame writer and puts a raw length of {@code
 * Integer.MAX_VALUE} on the wire -- what a malicious plugin could do from its own process -- then goes quiet. The host
 * must refuse the frame before reading or allocating anything and kill the worker. Test tree of runtimehost-core only.
 */
public final class HostileFramePluginHandler implements CapabilityAdapter {

    public HostileFramePluginHandler(PluginIpcCallbackClient callbackClient) {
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
        try (FileOutputStream wire = new FileOutputStream(FileDescriptor.out)) {
            wire.write(new byte[] {0x7f, (byte) 0xff, (byte) 0xff, (byte) 0xff});
            wire.flush();
            Thread.sleep(Long.MAX_VALUE);
        } catch (IOException | InterruptedException ignored) {
            // The host is expected to kill this process long before either happens.
        }
        return CapabilityResult.success(Map.of("unexpected", "returned"));
    }
}
