package com.npdev.dsl.v1.compiled;

import java.util.List;
import java.util.Locale;

/**
 * The check-digit rules behind {@code schemaObject.checksum} (owner decision D-H, 2026-12-22): CPF, CNPJ
 * (numeric and the alphanumeric form of the Receita Federal) and a value that is either. This is the ONE
 * implementation: the field-value validation ({@link FieldValueConstraints}) and the seed generators
 * ({@code com.finalexec.seed.BrazilianIds}) both call it, and so does the kernel's flow-input schema validation
 * ({@code SchemaObject.checksumHolds}). The generated browser UI does no client-side value checking, so it has no
 * port: it shows the server's refusal, translated through {@code common.server.checksum}.
 *
 * <p>Pure and allocation-light; it neither normalises nor formats. The caller hands over the value AFTER
 * normalisation ({@code trim}, {@code alphanumericOnly}, {@code uppercase}): bare characters, letters in
 * upper case. A formatted or lower-case value is simply "not valid" here.
 *
 * <p><b>Check digits (mod 11).</b> Each of the two check digits is {@code r = sum(value[i] * weight[i]) % 11},
 * digit = {@code r < 2 ? 0 : 11 - r}.
 * <ul>
 *   <li>CPF: 9 base digits, weights {@code 10..2} for the first digit and {@code 11..2} (over the 9 base
 *       digits plus the first check digit) for the second. A CPF whose 11 digits are all equal is invalid
 *       by convention.</li>
 *   <li>CNPJ: 12 base characters, weights {@code 5,4,3,2,9,8,7,6,5,4,3,2} for the first digit and
 *       {@code 6,5,4,3,2,9,8,7,6,5,4,3,2} (over the 12 base characters plus the first check digit) for the
 *       second. A character's value is its ASCII code minus 48, so {@code '0'..'9'} are {@code 0..9} and
 *       {@code 'A'} is 17 ... {@code 'Z'} is 42; that makes the numeric CNPJ the special case of the
 *       alphanumeric one. The two check digits are always numeric. A value of 14 equal characters is invalid
 *       by convention.</li>
 * </ul>
 * Worked examples (also in the tests of both languages): CPF {@code 52998224725}; CNPJ {@code 11222333000181};
 * alphanumeric CNPJ {@code 12ABC34501DE35} (the Receita Federal's own example).
 */
public final class BrazilianIdChecksums {

    /** {@code checksum: "cpf"}: 11 digits with valid CPF check digits. */
    public static final String CPF = "cpf";
    /** {@code checksum: "cnpj"}: 14 characters with valid CNPJ check digits (numeric or alphanumeric). */
    public static final String CNPJ = "cnpj";
    /** {@code checksum: "cpfCnpj"}: an 11-character value is checked as a CPF, a 14-character one as a CNPJ. */
    public static final String CPF_CNPJ = "cpfCnpj";
    /** The closed vocabulary of {@code schemaObject.checksum}. */
    public static final List<String> VOCABULARY = List.of(CPF, CNPJ, CPF_CNPJ);

    private static final int[] CPF_WEIGHTS_1 = {10, 9, 8, 7, 6, 5, 4, 3, 2};
    private static final int[] CPF_WEIGHTS_2 = {11, 10, 9, 8, 7, 6, 5, 4, 3, 2};
    private static final int[] CNPJ_WEIGHTS_1 = {5, 4, 3, 2, 9, 8, 7, 6, 5, 4, 3, 2};
    private static final int[] CNPJ_WEIGHTS_2 = {6, 5, 4, 3, 2, 9, 8, 7, 6, 5, 4, 3, 2};

    private BrazilianIdChecksums() {
    }

    /** True when {@code checksum} is exactly one of {@link #VOCABULARY}. */
    public static boolean isKnown(String checksum) {
        return checksum != null && VOCABULARY.contains(checksum);
    }

    /**
     * True when {@code value} satisfies the named rule. An unknown rule name is never satisfied (the
     * semantic validator refuses such a model; if one reaches the runtime anyway, a write fails closed).
     */
    public static boolean isValid(String checksum, String value) {
        if (checksum == null || value == null) {
            return false;
        }
        return switch (checksum.trim().toLowerCase(Locale.ROOT)) {
            case "cpf" -> isValidCpf(value);
            case "cnpj" -> isValidCnpj(value);
            case "cpfcnpj" -> value.length() == 11 ? isValidCpf(value) : isValidCnpj(value);
            default -> false;
        };
    }

    /** True for 11 digits with valid check digits that are not all the same digit. Unformatted input only. */
    public static boolean isValidCpf(String value) {
        if (value == null || !isDigits(value, 11) || allEqual(value)) {
            return false;
        }
        return value.endsWith(cpfCheckDigits(value.substring(0, 9)));
    }

    /**
     * True for 14 characters (first 12 in {@code 0-9A-Z}, last 2 digits) with valid check digits that are
     * not all the same character. Numeric and alphanumeric CNPJ alike. Unformatted, upper-case input only.
     */
    public static boolean isValidCnpj(String value) {
        if (value == null || value.length() != 14 || !isCnpjBase(value, 12) || !isDigit(value.charAt(12))
                || !isDigit(value.charAt(13)) || allEqual(value)) {
            return false;
        }
        return value.endsWith(cnpjCheckDigits(value.substring(0, 12)));
    }

    /** The two CPF check digits for 9 base digits, as a 2-character string. */
    public static String cpfCheckDigits(String base9) {
        if (base9 == null || !isDigits(base9, 9)) {
            throw new IllegalArgumentException("a CPF base is exactly 9 digits, got \"" + base9 + "\"");
        }
        int first = checkDigit(base9, CPF_WEIGHTS_1);
        int second = checkDigit(base9 + first, CPF_WEIGHTS_2);
        return "" + first + second;
    }

    /** The two CNPJ check digits for 12 base characters in {@code 0-9A-Z}, as a 2-character string. */
    public static String cnpjCheckDigits(String base12) {
        if (base12 == null || base12.length() != 12 || !isCnpjBase(base12, 12)) {
            throw new IllegalArgumentException("a CNPJ base is exactly 12 characters in 0-9A-Z, got \"" + base12 + "\"");
        }
        int first = checkDigit(base12, CNPJ_WEIGHTS_1);
        int second = checkDigit(base12 + first, CNPJ_WEIGHTS_2);
        return "" + first + second;
    }

    private static int checkDigit(String characters, int[] weights) {
        int sum = 0;
        for (int i = 0; i < weights.length; i++) {
            sum += (characters.charAt(i) - '0') * weights[i]; // ASCII code minus 48: 'A' -> 17
        }
        int remainder = sum % 11;
        return remainder < 2 ? 0 : 11 - remainder;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isDigits(String value, int length) {
        if (value.length() != length) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            if (!isDigit(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isCnpjBase(String value, int length) {
        for (int i = 0; i < length; i++) {
            char c = value.charAt(i);
            if (!isDigit(c) && !(c >= 'A' && c <= 'Z')) {
                return false;
            }
        }
        return true;
    }

    private static boolean allEqual(String value) {
        for (int i = 1; i < value.length(); i++) {
            if (value.charAt(i) != value.charAt(0)) {
                return false;
            }
        }
        return true;
    }
}
