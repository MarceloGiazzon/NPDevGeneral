package com.npdev.kernel.concepts;

import java.util.Map;

/**
 * The key a stored file descriptor names: {@code {"storeId": "...", "key": "<tenant>/<uuid>", ...}} as a map, as its
 * JSON text, or as a map's {@code toString()}. Only the descriptor's own top-level {@code key} counts: a {@code key}
 * inside a nested object, or a key written into another property such as {@code name}, is not the file the record
 * holds. Deciding who may attach a file and who may download it both go through here, so the two cannot disagree
 * about which file a record holds.
 */
public final class FileDescriptorKey {

    private FileDescriptorKey() {
    }

    /** @return the descriptor's key, or null when {@code value} is not a file descriptor */
    public static String of(Object value) {
        if (value instanceof Map<?, ?> map) {
            return map.get("storeId") instanceof CharSequence && map.get("key") instanceof CharSequence key
                    && !key.toString().isBlank() ? key.toString() : null;
        }
        String text = value == null ? "" : String.valueOf(value).trim();
        if (!text.startsWith("{") || !text.endsWith("}")) {
            return null;
        }
        int first = skipSpace(text, 1);
        return first < text.length() && text.charAt(first) == '"' ? fromJson(text) : fromMapText(text);
    }

    /** True when {@code value} is a descriptor of exactly {@code key}, or is that key itself. */
    public static boolean holds(Object value, String key) {
        if (key == null || key.isBlank() || value == null) {
            return false;
        }
        return key.equals(of(value)) || key.equals(String.valueOf(value).trim());
    }

    /** Top-level string members of a JSON object; null on anything it does not understand. */
    private static String fromJson(String text) {
        String key = null;
        boolean store = false;
        int i = 1;
        int n = text.length() - 1;
        while (i < n) {
            i = skipSpace(text, i);
            if (i >= n) {
                break;
            }
            if (text.charAt(i) != '"') {
                return null;
            }
            int nameEnd = stringEnd(text, i);
            if (nameEnd < 0) {
                return null;
            }
            String name = text.substring(i + 1, nameEnd);
            i = skipSpace(text, nameEnd + 1);
            if (i >= n || text.charAt(i) != ':') {
                return null;
            }
            i = skipSpace(text, i + 1);
            if (i >= n) {
                return null;
            }
            int valueEnd;
            if (text.charAt(i) == '"') {
                valueEnd = stringEnd(text, i);
                if (valueEnd < 0) {
                    return null;
                }
                String raw = text.substring(i + 1, valueEnd);
                if ("key".equals(name)) {
                    if (raw.indexOf('\\') >= 0 || key != null) {
                        return null; // a platform key has no escapes, and a descriptor names one key
                    }
                    key = raw;
                } else if ("storeId".equals(name)) {
                    store = true;
                }
                i = valueEnd + 1;
            } else {
                if ("key".equals(name)) {
                    return null;
                }
                i = skipValue(text, i, n);
                if (i < 0) {
                    return null;
                }
            }
            i = skipSpace(text, i);
            if (i < n && text.charAt(i) == ',') {
                i++;
            } else if (i < n) {
                return null;
            }
        }
        return store && key != null && !key.isBlank() ? key : null;
    }

    /** A flat map's {@code toString()}: {@code {storeId=s, key=k, name=n}}; a nested map is not read. */
    private static String fromMapText(String text) {
        String body = text.substring(1, text.length() - 1);
        if (body.indexOf('{') >= 0 || body.indexOf('}') >= 0) {
            return null;
        }
        String key = null;
        boolean store = false;
        for (String part : body.split(", ")) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String name = part.substring(0, eq).trim();
            if ("key".equals(name)) {
                key = part.substring(eq + 1).trim();
            } else if ("storeId".equals(name)) {
                store = true;
            }
        }
        return store && key != null && !key.isBlank() ? key : null;
    }

    private static int skipSpace(String text, int i) {
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
            i++;
        }
        return i;
    }

    /** Index of the quote that closes the string opening at {@code start}, or -1. */
    private static int stringEnd(String text, int start) {
        for (int i = start + 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '"') {
                return i;
            }
        }
        return -1;
    }

    /** Skips a number, literal, object or array at {@code start}; returns the index after it, or -1. */
    private static int skipValue(String text, int start, int end) {
        char first = text.charAt(start);
        if (first != '{' && first != '[') {
            int i = start;
            while (i < end && text.charAt(i) != ',' && !Character.isWhitespace(text.charAt(i))) {
                i++;
            }
            return i;
        }
        int depth = 0;
        for (int i = start; i < end; i++) {
            char c = text.charAt(i);
            if (c == '"') {
                i = stringEnd(text, i);
                if (i < 0) {
                    return -1;
                }
            } else if (c == '{' || c == '[') {
                depth++;
            } else if (c == '}' || c == ']') {
                depth--;
                if (depth == 0) {
                    return i + 1;
                }
            }
        }
        return -1;
    }
}
