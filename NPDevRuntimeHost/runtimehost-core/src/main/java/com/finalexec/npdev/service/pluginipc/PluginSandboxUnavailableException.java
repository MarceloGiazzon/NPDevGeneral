package com.finalexec.npdev.service.pluginipc;

import java.io.IOException;

/**
 * Rung 4 / S2, defence in depth: thrown by {@code PluginIpcChildProcess.spawn} when the sandbox mode is
 * {@link PluginSandboxMode#REQUIRED} but the limiter that is about to wrap the child is not sandboxing. The boot gate
 * ({@link PluginSandboxBootGate}) should already have refused; this is the last line, so that a regression anywhere
 * between the gate and the spawn can never run plugin code outside the sandbox. It is an {@link IOException} so every
 * existing "could not start the child" path treats it as a failed invocation, never as a retry that spins.
 */
public final class PluginSandboxUnavailableException extends IOException {

    public PluginSandboxUnavailableException(String message) {
        super(message);
    }
}
