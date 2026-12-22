package com.finalexec.seed;

import com.npdev.dsl.v1.compiled.BrazilianIdChecksums;

import java.util.Locale;
import java.util.Optional;
import java.util.Random;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Brazilian identifier values for generated (seed) data: CPF, CNPJ (numeric and the alphanumeric form
 * of the Receita Federal) and CEP. Every value is returned <b>unformatted</b> (no dots, slashes or
 * dashes) because the {@code cpf-cnpj} / {@code cep} packs strip punctuation and their regexes expect
 * bare characters.
 *
 * <p>Pure and deterministic: every generator draws only from the {@link Random} it is handed, so a
 * caller that seeds that {@code Random} (as {@link SeedDataService} does, from the seed id) gets the
 * identical sequence of values on every run.
 *
 * <p><b>Check digits (mod 11).</b> The arithmetic lives in {@link BrazilianIdChecksums} (the DSL module), the one
 * implementation shared with {@code schemaObject.checksum} validation; the methods below delegate to it. Each of the two check digits is {@code r = sum(value[i] * weight[i]) % 11},
 * digit = {@code r < 2 ? 0 : 11 - r}.
 * <ul>
 *   <li>CPF: 9 base digits, weights {@code 10..2} for the first digit and {@code 11..2} (over the 9 base
 *       digits plus the first check digit) for the second. A CPF whose 11 digits are all equal is invalid
 *       by convention and is never generated.</li>
 *   <li>CNPJ: 12 base characters, weights {@code 5,4,3,2,9,8,7,6,5,4,3,2} for the first digit and
 *       {@code 6,5,4,3,2,9,8,7,6,5,4,3,2} (over the 12 base characters plus the first check digit) for
 *       the second. A character's value is its ASCII code minus 48, so {@code '0'..'9'} are {@code 0..9}
 *       and {@code 'A'} is 17 ... {@code 'Z'} is 42; that makes the numeric CNPJ the special case of the
 *       alphanumeric one. The two check digits are always numeric.</li>
 * </ul>
 * Worked examples (checked in {@code BrazilianIdsTest}): CPF {@code 52998224725}; CNPJ
 * {@code 11222333000181}; alphanumeric CNPJ {@code 12ABC34501DE35} (the Receita Federal's own example).
 */
public final class BrazilianIds {

    /** The kinds of value {@link #generate(Kind, Random)} can make. */
    public enum Kind {
        CPF,
        /** 14 characters, digits only. */
        CNPJ,
        /** 14 characters, the first 12 in {@code 0-9A-Z} with at least one letter, the last 2 digits. */
        CNPJ_ALPHANUMERIC,
        /** Either a CPF or a (numeric) CNPJ, one coin-flip per value. */
        CPF_CNPJ,
        CEP
    }

    private static final String CNPJ_SYMBOLS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    // One known-good sample of each shape, used only to recognise which kind a field's regex asks for.
    private static final String SAMPLE_CPF = "52998224725";
    private static final String SAMPLE_CNPJ = "11222333000181";
    private static final String SAMPLE_CNPJ_ALPHANUMERIC = "12ABC34501DE35";
    private static final String SAMPLE_CEP = "01310100";

    private BrazilianIds() {
    }

    // ---------------------------------------------------------------------------------------
    // generators
    // ---------------------------------------------------------------------------------------

    public static String generate(Kind kind, Random random) {
        return switch (kind) {
            case CPF -> cpf(random);
            case CNPJ -> cnpj(random);
            case CNPJ_ALPHANUMERIC -> cnpjAlphanumeric(random);
            case CPF_CNPJ -> cpfOrCnpj(random);
            case CEP -> cep(random);
        };
    }

    /** 11 digits, valid check digits, never 11 equal digits. */
    public static String cpf(Random random) {
        char[] base = new char[9];
        do {
            for (int i = 0; i < base.length; i++) {
                base[i] = (char) ('0' + random.nextInt(10));
            }
        } while (allEqual(base));
        String nine = new String(base);
        return nine + cpfCheckDigits(nine);
    }

    /** 14 digits: 8 random root digits, branch {@code 0001}, 2 valid check digits. */
    public static String cnpj(Random random) {
        StringBuilder base = new StringBuilder(12);
        for (int i = 0; i < 8; i++) {
            base.append((char) ('0' + random.nextInt(10)));
        }
        base.append("0001");
        String twelve = base.toString();
        return twelve + cnpjCheckDigits(twelve);
    }

    /**
     * 14 characters in the alphanumeric CNPJ form: 8 random root characters from {@code 0-9A-Z}, branch
     * {@code 0001}, 2 valid numeric check digits. The root always holds at least one letter (a root that
     * came out all digits has its first character turned into a letter), so the value is visibly
     * alphanumeric.
     */
    public static String cnpjAlphanumeric(Random random) {
        char[] root = new char[8];
        boolean hasLetter = false;
        for (int i = 0; i < root.length; i++) {
            root[i] = CNPJ_SYMBOLS.charAt(random.nextInt(CNPJ_SYMBOLS.length()));
            hasLetter |= root[i] >= 'A';
        }
        if (!hasLetter) {
            root[0] = (char) ('A' + (root[0] - '0'));
        }
        String twelve = new String(root) + "0001";
        return twelve + cnpjCheckDigits(twelve);
    }

    /** A CPF or a numeric CNPJ, chosen by one draw. */
    public static String cpfOrCnpj(Random random) {
        return random.nextBoolean() ? cpf(random) : cnpj(random);
    }

    /** 8 digits, the first one never 0 (CEP 00000-000 does not exist). */
    public static String cep(Random random) {
        StringBuilder value = new StringBuilder(8);
        value.append((char) ('1' + random.nextInt(9)));
        for (int i = 1; i < 8; i++) {
            value.append((char) ('0' + random.nextInt(10)));
        }
        return value.toString();
    }

    // ---------------------------------------------------------------------------------------
    // check digits and validators
    // ---------------------------------------------------------------------------------------

    /** The two CPF check digits for 9 base digits, as a 2-character string. */
    public static String cpfCheckDigits(String base9) {
        return BrazilianIdChecksums.cpfCheckDigits(base9);
    }

    /** The two CNPJ check digits for 12 base characters in {@code 0-9A-Z}, as a 2-character string. */
    public static String cnpjCheckDigits(String base12) {
        return BrazilianIdChecksums.cnpjCheckDigits(base12);
    }

    /** True for 11 digits with valid check digits that are not all the same digit. Unformatted input only. */
    public static boolean isValidCpf(String value) {
        return BrazilianIdChecksums.isValidCpf(value);
    }

    /**
     * True for 14 characters (first 12 in {@code 0-9A-Z}, last 2 digits) with valid check digits that are
     * not all the same character. Numeric and alphanumeric CNPJ alike. Unformatted, upper-case input only.
     */
    public static boolean isValidCnpj(String value) {
        return BrazilianIdChecksums.isValidCnpj(value);
    }

    private static boolean allEqual(char[] characters) {
        for (int i = 1; i < characters.length; i++) {
            if (characters[i] != characters[0]) {
                return false;
            }
        }
        return true;
    }

    // ---------------------------------------------------------------------------------------
    // which kind does a field ask for
    // ---------------------------------------------------------------------------------------

    /**
     * The kind a domain type name stands for, ignoring case, a {@code pack::} prefix and separators:
     * {@code Cpf}, {@code Cnpj}, {@code CpfCnpj} ({@code cpf-cnpj}, {@code cpf_cnpj}) and {@code Cep}.
     */
    public static Optional<Kind> kindForDomainType(String domainTypeName) {
        if (domainTypeName == null) {
            return Optional.empty();
        }
        String name = domainTypeName;
        int qualifier = name.lastIndexOf("::");
        if (qualifier >= 0) {
            name = name.substring(qualifier + 2);
        }
        name = name.replaceAll("[^A-Za-z]", "").toLowerCase(Locale.ROOT);
        return switch (name) {
            case "cpf" -> Optional.of(Kind.CPF);
            case "cnpj" -> Optional.of(Kind.CNPJ);
            case "cpfcnpj" -> Optional.of(Kind.CPF_CNPJ);
            case "cep" -> Optional.of(Kind.CEP);
            default -> Optional.empty();
        };
    }

    /**
     * Fallback when a field's domain type is not one of the known names: the kind whose sample value the
     * regex accepts. A regex that accepts a CPF and a CNPJ is {@link Kind#CPF_CNPJ}; one that accepts only
     * the alphanumeric sample is {@link Kind#CNPJ_ALPHANUMERIC}; one that accepts all four samples (a
     * regex that says nothing specific, such as {@code .*}) yields nothing, so a generic field is not
     * guessed at. Returns empty for a blank or invalid regex.
     */
    public static Optional<Kind> kindForRegex(String regex) {
        if (regex == null || regex.isBlank()) {
            return Optional.empty();
        }
        Pattern pattern;
        try {
            pattern = Pattern.compile(regex);
        } catch (PatternSyntaxException invalid) {
            return Optional.empty();
        }
        boolean cpf = pattern.matcher(SAMPLE_CPF).matches();
        boolean cnpj = pattern.matcher(SAMPLE_CNPJ).matches();
        boolean alphanumeric = pattern.matcher(SAMPLE_CNPJ_ALPHANUMERIC).matches();
        boolean cep = pattern.matcher(SAMPLE_CEP).matches();
        if (cpf && cnpj && alphanumeric && cep) {
            return Optional.empty();
        }
        if (cpf && cnpj) {
            return Optional.of(Kind.CPF_CNPJ);
        }
        if (cpf) {
            return Optional.of(Kind.CPF);
        }
        if (cnpj) {
            return Optional.of(Kind.CNPJ);
        }
        if (alphanumeric) {
            return Optional.of(Kind.CNPJ_ALPHANUMERIC);
        }
        if (cep) {
            return Optional.of(Kind.CEP);
        }
        return Optional.empty();
    }
}
