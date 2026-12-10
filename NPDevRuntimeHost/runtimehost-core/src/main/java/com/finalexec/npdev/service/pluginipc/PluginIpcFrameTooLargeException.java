package com.finalexec.npdev.service.pluginipc;

import java.io.IOException;

/**
 * Rung 4 / S3.0: a plugin IPC frame announced (or was about to carry) more bytes than
 * {@link PluginIpcFrameCodec#MAX_FRAME_BYTES}. Raised BEFORE any payload byte is read or allocated, so a child that
 * writes a length of 2^31 cannot make the host reserve gigabytes. The channel is out of step after this (the payload was
 * not consumed), so the worker that caused it must be killed, never reused.
 */
public final class PluginIpcFrameTooLargeException extends IOException {

    /** The stable wire/code name; also what the host reports to callers. */
    public static final String CODE = "PLUGIN_IPC_FRAME_TOO_LARGE";

    private final long announcedBytes;

    public PluginIpcFrameTooLargeException(long announcedBytes, int maxBytes) {
        super(CODE + ": a plugin IPC frame of " + announcedBytes + " bytes exceeds the " + maxBytes + " byte limit");
        this.announcedBytes = announcedBytes;
    }

    public long announcedBytes() {
        return announcedBytes;
    }
}
