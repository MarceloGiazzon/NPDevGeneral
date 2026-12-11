package com.finalexec.npdev.service.pluginipc;

import java.util.Objects;

/**
 * Rung 4 / S3.3 + S4: the host's rules for ONE sandboxed flow invocation.
 *
 * @param maxCallbacksPerInvocation how many {@code flow-ctx} callbacks one run may make before the host refuses the rest
 *                                  (a loop that saves forever is stopped by this long before the hard deadline)
 * @param maxRecordsPerInvocation   how many records one run may ask the host to save, summed over all its callbacks: one
 *                                  callback can carry a huge list, so the callback count alone does not bound the writes
 * @param conceptAllowlistMode      what to do when the flow saves a concept outside its {@code affectedConcepts} (declared in
 *                                  the flow's metadata; without it the list is one name derived from the flow's id):
 *                                  {@link ConceptAllowlistMode#ENFORCE} is the default (owner decision G8, REG-385: the
 *                                  author declares what the class may write); {@link ConceptAllowlistMode#WARN} only logs
 */
public record FlowCodeHostSettings(int maxCallbacksPerInvocation, int maxRecordsPerInvocation, ConceptAllowlistMode conceptAllowlistMode) {

    public static final int DEFAULT_MAX_CALLBACKS = 1000;
    public static final int DEFAULT_MAX_RECORDS = 10_000;

    public FlowCodeHostSettings {
        if (maxCallbacksPerInvocation < 1) {
            throw new IllegalArgumentException("maxCallbacksPerInvocation must be >= 1, got " + maxCallbacksPerInvocation);
        }
        if (maxRecordsPerInvocation < 1) {
            throw new IllegalArgumentException("maxRecordsPerInvocation must be >= 1, got " + maxRecordsPerInvocation);
        }
        Objects.requireNonNull(conceptAllowlistMode, "conceptAllowlistMode");
    }

    /** The record ceiling at its default; for callers that only tune the callback count and the allowlist. */
    public FlowCodeHostSettings(int maxCallbacksPerInvocation, ConceptAllowlistMode conceptAllowlistMode) {
        this(maxCallbacksPerInvocation, DEFAULT_MAX_RECORDS, conceptAllowlistMode);
    }

    public static FlowCodeHostSettings defaults() {
        return new FlowCodeHostSettings(DEFAULT_MAX_CALLBACKS, DEFAULT_MAX_RECORDS, ConceptAllowlistMode.ENFORCE);
    }

    public enum ConceptAllowlistMode {
        /** A save outside the allowlist is served and logged. */
        WARN,
        /** A save outside the allowlist is refused; the author's code sees an exception. */
        ENFORCE
    }
}
