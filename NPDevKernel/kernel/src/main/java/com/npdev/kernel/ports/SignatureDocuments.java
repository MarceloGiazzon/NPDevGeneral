package com.npdev.kernel.ports;

import com.npdev.kernel.CapabilityErrorKind;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * REG-383: turns the "document" a model passes into the exact bytes that are hashed and signed, shared
 * by every {@link SignatureCapability} adapter so two adapters agree on what a document is.
 *
 * <ul>
 *   <li>text: a String, UTF-8 bytes;</li>
 *   <li>bytes: a map carrying {@code contentBase64} (the shape {@code documentRender} returns and a mail
 *       attachment uses) -- the decoded bytes, so a rendered PDF is signed as it is;</li>
 *   <li>json: any other map/list/number/boolean -- canonical JSON (keys sorted, no whitespace, numbers
 *       normalised), so field order and {@code 5} versus {@code 5.0} do not change the signature.</li>
 * </ul>
 *
 * The kind is part of what is signed, so the text {@code {"a":1}} never verifies as the map {@code {a:1}}.
 */
public final class SignatureDocuments {

    public static final int MAX_BYTES = 8 * 1024 * 1024;
    public static final String KIND_TEXT = "text";
    public static final String KIND_BYTES = "bytes";
    public static final String KIND_JSON = "json";
    static final int MAX_DEPTH = 64;
    static final int MAX_SIGNER_CHARS = 200;
    private static final String MESSAGE_PREFIX = "NPDEV-SIGNATURE-V1";
    private static final java.util.regex.Pattern UNRESOLVED_REFERENCE =
            java.util.regex.Pattern.compile("\\$[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+|\\[[0-9]+\\])*");

    private SignatureDocuments() {
    }

    /** The canonical form of one document. */
    public record Canonical(String kind, byte[] bytes) {
        public String digestHex() {
            return sha256Hex(bytes);
        }
    }

    public static Canonical canonicalize(Object document) {
        if (document == null || isUnresolvedReference(document)
                || (document instanceof CharSequence text && text.toString().isBlank())) {
            throw new SignatureException(
                    "SIGNATURE_DOCUMENT_REQUIRED", "there is no document to sign or verify", CapabilityErrorKind.CONTRACT);
        }
        Canonical canonical;
        if (document instanceof CharSequence text) {
            canonical = new Canonical(KIND_TEXT, text.toString().getBytes(StandardCharsets.UTF_8));
        } else if (document instanceof Map<?, ?> map && map.get("contentBase64") instanceof CharSequence base64) {
            try {
                canonical = new Canonical(KIND_BYTES, Base64.getDecoder().decode(base64.toString()));
            } catch (IllegalArgumentException e) {
                throw SignatureException.args("the document's 'contentBase64' is not valid base64");
            }
        } else {
            StringBuilder json = new StringBuilder();
            writeJson(document, json, 0);
            canonical = new Canonical(KIND_JSON, json.toString().getBytes(StandardCharsets.UTF_8));
        }
        if (canonical.bytes().length == 0) {
            throw new SignatureException(
                    "SIGNATURE_DOCUMENT_REQUIRED", "the document is empty", CapabilityErrorKind.CONTRACT);
        }
        if (canonical.bytes().length > MAX_BYTES) {
            throw new SignatureException(
                    "SIGNATURE_DOCUMENT_TOO_LARGE",
                    "the document is larger than " + MAX_BYTES + " bytes",
                    CapabilityErrorKind.CONTRACT,
                    Map.of("maxBytes", MAX_BYTES));
        }
        return canonical;
    }

    /**
     * A flow step whose {@code $ref} names something absent reaches an adapter as the reference TEXT itself
     * (for example {@code "$input.document"}), not as null. Signing that text would produce a perfectly valid
     * signature over nothing, so the capability treats it as "no value".
     */
    public static boolean isUnresolvedReference(Object value) {
        return value instanceof CharSequence text && UNRESOLVED_REFERENCE.matcher(text.toString().trim()).matches();
    }

    /** Validates the signer label (the only free text an author controls inside the signed message). */
    public static String checkSigner(String signer) {
        if (signer == null || signer.isBlank()) {
            throw new SignatureException(
                    "SIGNATURE_SIGNER_REQUIRED",
                    "no signer: pass one, or call it from an authenticated session",
                    CapabilityErrorKind.CONTRACT);
        }
        if (signer.length() > MAX_SIGNER_CHARS) {
            throw SignatureException.args("the signer is longer than " + MAX_SIGNER_CHARS + " characters");
        }
        return signer;
    }

    /**
     * The exact bytes a signature covers. Every field is length-prefixed, so no value can be mistaken
     * for the start of the next one.
     */
    public static byte[] signingMessage(
            String kind, String digest, String signer, String actor, String tenant, String signedAt, String keyId) {
        StringBuilder out = new StringBuilder(MESSAGE_PREFIX).append('\n');
        for (String field : List.of(kind, digest, signer, actor, tenant, signedAt, keyId)) {
            String value = field == null ? "" : field;
            out.append(value.length()).append(':').append(value).append('\n');
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is part of every JRE", e);
        }
    }

    private static void writeJson(Object value, StringBuilder out, int depth) {
        if (depth > MAX_DEPTH) {
            throw SignatureException.args("the document is nested deeper than " + MAX_DEPTH + " levels");
        }
        if (value == null) {
            out.append("null");
        } else if (value instanceof Boolean b) {
            out.append(b.booleanValue());
        } else if (value instanceof Number n) {
            out.append(number(n));
        } else if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            map.forEach((k, v) -> sorted.put(String.valueOf(k), v));
            out.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> entry : sorted.entrySet()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeString(entry.getKey(), out);
                out.append(':');
                writeJson(entry.getValue(), out, depth + 1);
            }
            out.append('}');
        } else if (value instanceof Iterable<?> items) {
            out.append('[');
            boolean first = true;
            for (Object item : items) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeJson(item, out, depth + 1);
            }
            out.append(']');
        } else {
            writeString(String.valueOf(value), out);
        }
    }

    private static String number(Number n) {
        try {
            BigDecimal decimal = n instanceof BigDecimal d ? d : new BigDecimal(n.toString());
            return decimal.signum() == 0 ? "0" : decimal.stripTrailingZeros().toPlainString();
        } catch (NumberFormatException e) {
            throw SignatureException.args("the document holds a number that is not finite: " + n);
        }
    }

    private static void writeString(String text, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }
}
