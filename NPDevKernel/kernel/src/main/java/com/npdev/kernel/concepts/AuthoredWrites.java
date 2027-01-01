package com.npdev.kernel.concepts;

import java.util.function.Supplier;

/**
 * Marks work the application itself authors -- a procedure, a trusted action, a data import, a seed run, a public page
 * -- as opposed to what a caller typed (form, REST, panel, aggregate). Such a write may create a record in any declared
 * lifecycle state, and such a query may search, filter and sort on fields the caller is not shown.
 *
 * <p>The mark is this thread's, for the length of one call. Nothing a caller sends can set it.
 */
public final class AuthoredWrites {

    private static final ThreadLocal<Boolean> ACTIVE = new ThreadLocal<>();

    private AuthoredWrites() {
    }

    public static <T> T run(Supplier<T> write) {
        Boolean outer = ACTIVE.get();
        ACTIVE.set(Boolean.TRUE);
        try {
            return write.get();
        } finally {
            if (outer == null) {
                ACTIVE.remove();
            }
        }
    }

    public static boolean active() {
        return ACTIVE.get() != null;
    }
}
