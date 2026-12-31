package org.teavm.classlib.java.util;

/** The part of {@code java.util.HexFormat} the dsl uses; the converter's Java library does not have the class. */
public final class THexFormat {
    private static final THexFormat PLAIN = new THexFormat();

    public static THexFormat of() {
        return PLAIN;
    }

    public String formatHex(byte[] bytes) {
        return formatHex(bytes, 0, bytes.length);
    }

    public String formatHex(byte[] bytes, int from, int to) {
        StringBuilder out = new StringBuilder();
        for (int i = from; i < to; i++) {
            out.append(Character.forDigit(bytes[i] >> 4 & 15, 16)).append(Character.forDigit(bytes[i] & 15, 16));
        }
        return out.toString();
    }
}
