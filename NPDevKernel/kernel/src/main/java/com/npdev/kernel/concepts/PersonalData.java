package com.npdev.kernel.concepts;

import com.npdev.dsl.v1.compiled.CompiledField;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The value an anonymised record holds where a {@code personal} string was required or unique: {@code removed-<8 hex>},
 * or the 8 hex characters alone when the field's {@code maxLength} is too short for the prefix. The hex comes from the
 * concept and the record id, so two anonymised records never collide and a later edit of the record can tell its own
 * marker from a typed value (which is why a format rule such as a tax-number check accepts it).
 */
public final class PersonalData {

    private static final String PREFIX = "removed-";
    private static final int HEX_LENGTH = 8;
    private static final Pattern SHAPE = Pattern.compile("^(removed-)?[0-9a-f]{8}$");

    private PersonalData() {
    }

    /** The marker of one record; {@code maxLength} may be null. */
    public static String marker(String conceptName, String recordId, Integer maxLength) {
        String hex = hex(conceptName, recordId);
        return maxLength != null && maxLength < PREFIX.length() + HEX_LENGTH ? hex : PREFIX + hex;
    }

    /** True when {@code value} is the marker of this record on this personal field. */
    public static boolean isMarkerOf(CompiledField field, String conceptName, String recordId, Object value) {
        if (field == null || !field.isPersonal() || recordId == null || recordId.isBlank()
                || !(value instanceof CharSequence text)) {
            return false;
        }
        String hex = hex(conceptName, recordId);
        String candidate = text.toString();
        return candidate.equals(hex) || candidate.equals(PREFIX + hex);
    }

    /** True when a value on a personal field has the marker's shape, so text normalization must leave it alone. */
    static boolean looksLikeMarker(CompiledField field, Object value) {
        return field != null && field.isPersonal() && value instanceof CharSequence text && SHAPE.matcher(text).matches();
    }

    private static String hex(String conceptName, String recordId) {
        String subject = conceptName.trim().toLowerCase(Locale.ROOT) + "\n" + recordId.trim().toLowerCase(Locale.ROOT);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(subject.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, HEX_LENGTH / 2);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is not available", impossible);
        }
    }
}
