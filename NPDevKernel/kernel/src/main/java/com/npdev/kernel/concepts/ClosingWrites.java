package com.npdev.kernel.concepts;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * One operation a person started -- a screen's update with its update flow, or one flow run with the flows it calls.
 * A record in a {@code terminal} state is closed, but the operation that moves a record INTO that state may finish its
 * own work on it (a cancel flow stamping who cancelled, after the status was stored). So, inside one operation, the
 * closed-record rule judges a record by the state it had the first time this operation wrote it, not by the state the
 * operation itself just stored. A record already closed when the operation first reaches it stays closed.
 *
 * <p>The mark is this thread's, for the length of the outermost scope; nested scopes share it. Nothing a caller sends
 * can set it.
 */
public final class ClosingWrites {

    private static final Object NO_STATE = new Object();
    private static final ThreadLocal<Map<String, Object>> FIRST_SEEN = new ThreadLocal<>();
    private static final ThreadLocal<int[]> DEPTH = new ThreadLocal<>();

    private ClosingWrites() {
    }

    /** A scope to close in a {@code finally} (try-with-resources). */
    public static final class Scope implements AutoCloseable {
        private boolean closed;

        private Scope() {
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            int[] depth = DEPTH.get();
            if (depth == null || --depth[0] <= 0) {
                DEPTH.remove();
                FIRST_SEEN.remove();
            }
        }
    }

    public static Scope open() {
        int[] depth = DEPTH.get();
        if (depth == null) {
            DEPTH.set(new int[] {1});
            FIRST_SEEN.set(new HashMap<>());
        } else {
            depth[0]++;
        }
        return new Scope();
    }

    public static <T> T run(Supplier<T> operation) {
        try (Scope ignored = open()) {
            return operation.get();
        }
    }

    /**
     * The state to judge {@code concept}/{@code id} by: outside a scope, {@code current}; inside one, the state this
     * operation first saw the record in (remembered now when this is the first time).
     */
    static Object stateToJudge(String concept, String tenantId, String id, Object current) {
        Map<String, Object> seen = FIRST_SEEN.get();
        if (seen == null || id == null) {
            return current;
        }
        String key = String.valueOf(concept).toLowerCase(Locale.ROOT) + '\u0000' + tenantId + '\u0000' + id;
        Object first = seen.computeIfAbsent(key, ignored -> current == null ? NO_STATE : current);
        return first == NO_STATE ? null : first;
    }
}
