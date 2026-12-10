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

    /**
     * True when the four bytes that were read as the length are all printable ASCII (or tab/CR/LF) -- no real frame length is,
     * and a dying JVM's output always is. A worker JVM that cannot commit memory (an OS memory ceiling, a starved host) dies
     * after printing its fatal-error banner ({@code "#\n# There is insufficient memory ..."}) to stdout, and stdout IS the wire:
     * those first four bytes read as a length of about 588 MB. That is a DEAD worker, not an oversized frame, and the host
     * reports it as the death it is (see {@code PluginIpcChildProcess}). Only the label depends on this; the worker is killed
     * either way, so a hostile child gains nothing by choosing a length made of printable bytes.
     */
    public boolean looksLikeText() {
        for (int shift = 24; shift >= 0; shift -= 8) {
            int octet = (int) ((announcedBytes >> shift) & 0xFF);
            boolean printable = (octet >= 0x20 && octet <= 0x7E) || octet == 0x09 || octet == 0x0A || octet == 0x0D;
            if (!printable) {
                return false;
            }
        }
        return true;
    }
}
