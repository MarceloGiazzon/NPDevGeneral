package com.npdev.validator.portable;

/** What the generated copies of the Java entry points call where the originals call {@code System.exit}. */
public final class Exit {
    private Exit() {
    }

    /** An Error, so that no {@code catch (Exception)} on the way out swallows it. */
    public static final class Signal extends Error {
        final int code;

        Signal(int code) {
            this.code = code;
        }
    }

    public static void with(int code) {
        throw new Signal(code);
    }
}
