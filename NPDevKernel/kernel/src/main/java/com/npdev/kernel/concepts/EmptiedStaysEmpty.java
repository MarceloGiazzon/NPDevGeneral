package com.npdev.kernel.concepts;

import java.util.function.Supplier;

/**
 * Marks the gateway calls of a generated REST update. That update saves its own entity after the gateway's write, with
 * what the person emptied still empty, so the gateway puts no default there and the write rules judge the empty value.
 *
 * <p>The mark is this thread's, for the length of one call. Nothing a caller sends can set it.
 */
public final class EmptiedStaysEmpty {

    private static final ThreadLocal<Boolean> ACTIVE = new ThreadLocal<>();

    private EmptiedStaysEmpty() {
    }

    public static <T> T run(Supplier<T> call) {
        Boolean outer = ACTIVE.get();
        ACTIVE.set(Boolean.TRUE);
        try {
            return call.get();
        } finally {
            if (outer == null) {
                ACTIVE.remove();
            }
        }
    }

    static boolean active() {
        return ACTIVE.get() != null;
    }
}
