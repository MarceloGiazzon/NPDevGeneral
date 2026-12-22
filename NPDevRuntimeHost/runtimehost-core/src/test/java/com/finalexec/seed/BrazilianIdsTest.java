package com.finalexec.seed;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CPF / CNPJ / CEP generators and check digits. The validators here are a SECOND, independently written
 * implementation (right-to-left weights 2..9 for CNPJ, {@code sum * 10 % 11} for CPF) so a generated value
 * is judged by code that shares nothing with the generator under test.
 */
class BrazilianIdsTest {

    // The regexes of the cpf-cnpj 1.1.0 and cep packs, character for character.
    private static final Pattern PACK_CPF = Pattern.compile("^[0-9]{11}$");
    private static final Pattern PACK_CNPJ = Pattern.compile("^[0-9A-Z]{12}[0-9]{2}$");
    private static final Pattern PACK_CPF_CNPJ = Pattern.compile("^([0-9]{11}|[0-9A-Z]{12}[0-9]{2})$");
    private static final Pattern PACK_CEP = Pattern.compile("^[0-9]{8}$");

    // ---------------------------------------------------------------------------------------
    // published examples, with the arithmetic written out
    // ---------------------------------------------------------------------------------------

    /**
     * CPF 529.982.247-25. Base 529982247, weights 10..2: 50+18+72+63+48+10+8+12+14 = 295, 295 % 11 = 9,
     * digit 11 - 9 = 2. Then 5299822472 with weights 11..2: 55+20+81+72+56+12+10+16+21+4 = 347,
     * 347 % 11 = 6, digit 11 - 6 = 5. So "25".
     */
    @Test
    void publishedCpfExampleIsValid() {
        assertEquals("25", BrazilianIds.cpfCheckDigits("529982247"));
        assertTrue(BrazilianIds.isValidCpf("52998224725"));
        assertTrue(referenceCpfValid("52998224725"));
    }

    /**
     * CNPJ 11.222.333/0001-81 (the cpf-cnpj pack's own example). Base 112223330001, weights
     * 5,4,3,2,9,8,7,6,5,4,3,2: 5+4+6+4+18+24+21+18+0+0+0+2 = 102, 102 % 11 = 3, digit 11 - 3 = 8.
     * Then 1122233300018 with weights 6,5,4,3,2,9,8,7,6,5,4,3,2: 6+5+8+6+4+27+24+21+0+0+0+3+16 = 120,
     * 120 % 11 = 10, digit 11 - 10 = 1. So "81".
     */
    @Test
    void numericCnpjExampleIsValid() {
        assertEquals("81", BrazilianIds.cnpjCheckDigits("112223330001"));
        assertTrue(BrazilianIds.isValidCnpj("11222333000181"));
        assertTrue(referenceCnpjValid("11222333000181"));
    }

    /**
     * The Receita Federal's alphanumeric CNPJ example: "12ABC34501DE" + "35". A character's value is its
     * ASCII code minus 48 ('1' = 1, 'A' = 17, 'B' = 18, 'C' = 19, 'D' = 20, 'E' = 21). Weights
     * 5,4,3,2,9,8,7,6,5,4,3,2 over 1,2,17,18,19,3,4,5,0,1,20,21: 5+8+51+36+171+24+28+30+0+4+60+42 = 459,
     * 459 % 11 = 8, digit 11 - 8 = 3. Then ...,3 with weights 6,5,4,3,2,9,8,7,6,5,4,3,2:
     * 6+10+68+54+38+27+32+35+0+5+80+63+6 = 424, 424 % 11 = 6, digit 11 - 6 = 5. So "35".
     */
    @Test
    void receitaFederalAlphanumericCnpjExampleIsValid() {
        assertEquals("35", BrazilianIds.cnpjCheckDigits("12ABC34501DE"));
        assertTrue(BrazilianIds.isValidCnpj("12ABC34501DE35"));
        assertTrue(referenceCnpjValid("12ABC34501DE35"));
    }

    @Test
    void wrongCheckDigitsAndMalformedValuesAreRejected() {
        assertFalse(BrazilianIds.isValidCpf("52998224724"));          // last digit off by one
        assertFalse(BrazilianIds.isValidCpf("11111111111"));          // all equal
        assertFalse(BrazilianIds.isValidCpf("5299822472"));           // 10 digits
        assertFalse(BrazilianIds.isValidCpf("529.982.247-25"));       // formatted: the pack strips it before this
        assertFalse(BrazilianIds.isValidCpf(null));
        assertFalse(BrazilianIds.isValidCnpj("11222333000182"));
        assertFalse(BrazilianIds.isValidCnpj("00000000000000"));      // all equal
        assertFalse(BrazilianIds.isValidCnpj("12ABC34501DE36"));
        assertFalse(BrazilianIds.isValidCnpj("12abc34501de35"));      // lower case: the pack upper-cases first
        assertFalse(BrazilianIds.isValidCnpj("12ABC34501D035"));      // one base character changed (E -> 0): first digit would be 1, not 3
        assertFalse(BrazilianIds.isValidCnpj("12ABC34501DEA5"));      // letter in a check-digit position
        assertFalse(BrazilianIds.isValidCnpj(null));
        assertThrows(IllegalArgumentException.class, () -> BrazilianIds.cpfCheckDigits("12345678"));
        assertThrows(IllegalArgumentException.class, () -> BrazilianIds.cnpjCheckDigits("12abc34501de"));
    }

    // ---------------------------------------------------------------------------------------
    // generated values
    // ---------------------------------------------------------------------------------------

    @Test
    void generatedCpfsAreBareValidAndNeverRepeatedDigits() {
        Random random = new Random(7);
        for (int i = 0; i < 5000; i++) {
            String cpf = BrazilianIds.cpf(random);
            assertTrue(PACK_CPF.matcher(cpf).matches(), cpf);
            assertTrue(referenceCpfValid(cpf), cpf);
            assertTrue(BrazilianIds.isValidCpf(cpf), cpf);
            assertFalse(cpf.chars().allMatch(c -> c == cpf.charAt(0)), cpf);
        }
    }

    @Test
    void generatedNumericCnpjsAreBareValidAndNumeric() {
        Random random = new Random(7);
        for (int i = 0; i < 5000; i++) {
            String cnpj = BrazilianIds.cnpj(random);
            assertTrue(cnpj.matches("[0-9]{14}"), cnpj);
            assertTrue(PACK_CNPJ.matcher(cnpj).matches(), cnpj);          // numeric is a subset of the 1.1.0 regex
            assertTrue(referenceCnpjValid(cnpj), cnpj);
            assertTrue(BrazilianIds.isValidCnpj(cnpj), cnpj);
            assertEquals("0001", cnpj.substring(8, 12), cnpj);
        }
    }

    @Test
    void generatedAlphanumericCnpjsAreBareValidAndAlwaysHoldALetter() {
        Random random = new Random(7);
        for (int i = 0; i < 5000; i++) {
            String cnpj = BrazilianIds.cnpjAlphanumeric(random);
            assertTrue(PACK_CNPJ.matcher(cnpj).matches(), cnpj);
            assertTrue(cnpj.substring(0, 12).chars().anyMatch(Character::isLetter), cnpj);
            assertTrue(cnpj.substring(12).matches("[0-9]{2}"), cnpj);
            assertTrue(referenceCnpjValid(cnpj), cnpj);
            assertTrue(BrazilianIds.isValidCnpj(cnpj), cnpj);
        }
        // 8 symbols from 36 are all digits with probability (10/36)^8 ~ 3.5e-5: assert the repair branch
        // directly rather than hoping 5000 draws hit it.
        Random allDigits = new Random() {
            private int n;

            @Override
            public int nextInt(int bound) {
                return n++ % 8 == 0 ? 3 : 5;      // symbols '3' and '5': a digit-only root
            }
        };
        String repaired = BrazilianIds.cnpjAlphanumeric(allDigits);
        assertEquals('D', repaired.charAt(0), repaired);   // first '3' became 'A' + 3
        assertTrue(BrazilianIds.isValidCnpj(repaired), repaired);
    }

    @Test
    void generatedCpfCnpjValuesAreOneOfTheTwoAndBothShowUp() {
        Random random = new Random(11);
        boolean sawCpf = false;
        boolean sawCnpj = false;
        for (int i = 0; i < 400; i++) {
            String value = BrazilianIds.cpfOrCnpj(random);
            assertTrue(PACK_CPF_CNPJ.matcher(value).matches(), value);
            if (value.length() == 11) {
                sawCpf = true;
                assertTrue(referenceCpfValid(value), value);
            } else {
                sawCnpj = true;
                assertTrue(referenceCnpjValid(value), value);
            }
        }
        assertTrue(sawCpf && sawCnpj);
    }

    @Test
    void generatedCepsAreEightDigitsWithoutALeadingZero() {
        Random random = new Random(3);
        for (int i = 0; i < 2000; i++) {
            String cep = BrazilianIds.cep(random);
            assertTrue(PACK_CEP.matcher(cep).matches(), cep);
            assertTrue(cep.charAt(0) != '0', cep);
        }
    }

    @Test
    void generateDispatchesEveryKind() {
        for (BrazilianIds.Kind kind : BrazilianIds.Kind.values()) {
            String value = BrazilianIds.generate(kind, new Random(1));
            assertFalse(value.isEmpty(), kind.name());
            assertFalse(value.matches(".*[.\\-/ ].*"), kind + " must be unformatted: " + value);
        }
    }

    @Test
    void sameSeedGivesTheSameValuesAndAnotherSeedDoesNot() {
        List<String> first = sequence(new Random(42));
        List<String> again = sequence(new Random(42));
        List<String> other = sequence(new Random(43));
        assertEquals(first, again);
        assertFalse(first.equals(other));
    }

    // ---------------------------------------------------------------------------------------
    // which kind does a field ask for
    // ---------------------------------------------------------------------------------------

    @Test
    void domainTypeNamesMapToKindsIgnoringCaseAndPackPrefix() {
        assertEquals(Optional.of(BrazilianIds.Kind.CPF), BrazilianIds.kindForDomainType("Cpf"));
        assertEquals(Optional.of(BrazilianIds.Kind.CNPJ), BrazilianIds.kindForDomainType("cnpj"));
        assertEquals(Optional.of(BrazilianIds.Kind.CPF_CNPJ), BrazilianIds.kindForDomainType("CpfCnpj"));
        assertEquals(Optional.of(BrazilianIds.Kind.CPF_CNPJ), BrazilianIds.kindForDomainType("cpf-cnpj::CpfCnpj"));
        assertEquals(Optional.of(BrazilianIds.Kind.CPF_CNPJ), BrazilianIds.kindForDomainType("cpf_cnpj"));
        assertEquals(Optional.of(BrazilianIds.Kind.CEP), BrazilianIds.kindForDomainType("cep::Cep"));
        assertEquals(Optional.empty(), BrazilianIds.kindForDomainType("MRN"));
        assertEquals(Optional.empty(), BrazilianIds.kindForDomainType(""));
        assertEquals(Optional.empty(), BrazilianIds.kindForDomainType(null));
    }

    @Test
    void regexFallbackRecognisesThePackRegexes() {
        assertEquals(Optional.of(BrazilianIds.Kind.CPF), BrazilianIds.kindForRegex("^[0-9]{11}$"));
        assertEquals(Optional.of(BrazilianIds.Kind.CNPJ), BrazilianIds.kindForRegex("^[0-9]{14}$"));         // cpf-cnpj 1.0.1
        assertEquals(Optional.of(BrazilianIds.Kind.CNPJ), BrazilianIds.kindForRegex("^[0-9A-Z]{12}[0-9]{2}$")); // 1.1.0
        assertEquals(Optional.of(BrazilianIds.Kind.CPF_CNPJ),
                BrazilianIds.kindForRegex("^([0-9]{11}|[0-9A-Z]{12}[0-9]{2})$"));
        assertEquals(Optional.of(BrazilianIds.Kind.CPF_CNPJ), BrazilianIds.kindForRegex("^([0-9]{11}|[0-9]{14})$"));
        assertEquals(Optional.of(BrazilianIds.Kind.CEP), BrazilianIds.kindForRegex("^[0-9]{8}$"));
        assertEquals(Optional.of(BrazilianIds.Kind.CNPJ_ALPHANUMERIC),
                BrazilianIds.kindForRegex("^(?=.*[A-Z])[0-9A-Z]{12}[0-9]{2}$"));
    }

    @Test
    void regexFallbackRefusesToGuessForGenericOrBrokenRegexes() {
        assertEquals(Optional.empty(), BrazilianIds.kindForRegex(".*"));
        assertEquals(Optional.empty(), BrazilianIds.kindForRegex("^[A-Za-z0-9]+$"));
        assertEquals(Optional.empty(), BrazilianIds.kindForRegex("^[A-Z]{3}$"));
        assertEquals(Optional.empty(), BrazilianIds.kindForRegex("([unclosed"));
        assertEquals(Optional.empty(), BrazilianIds.kindForRegex(" "));
        assertEquals(Optional.empty(), BrazilianIds.kindForRegex(null));
    }

    // ---------------------------------------------------------------------------------------
    // the independent validators
    // ---------------------------------------------------------------------------------------

    private static List<String> sequence(Random random) {
        List<String> values = new ArrayList<>();
        for (BrazilianIds.Kind kind : BrazilianIds.Kind.values()) {
            for (int i = 0; i < 20; i++) {
                values.add(BrazilianIds.generate(kind, random));
            }
        }
        return values;
    }

    /** CPF the textbook way: digit = (sum of d[i] * (n + 1 - i)) * 10 % 11, with 10 read as 0. */
    private static boolean referenceCpfValid(String cpf) {
        if (!cpf.matches("[0-9]{11}") || cpf.chars().distinct().count() == 1) {
            return false;
        }
        for (int position = 9; position <= 10; position++) {
            int sum = 0;
            for (int i = 0; i < position; i++) {
                sum += (cpf.charAt(i) - '0') * (position + 1 - i);
            }
            int digit = sum * 10 % 11 % 10;
            if (digit != cpf.charAt(position) - '0') {
                return false;
            }
        }
        return true;
    }

    /**
     * CNPJ the "modulo 11, base 9" way: weights run 2,3,...,9,2,3,... from the RIGHT of the part being
     * checked; value = ASCII code - 48; digit = remainder < 2 ? 0 : 11 - remainder.
     */
    private static boolean referenceCnpjValid(String cnpj) {
        if (!cnpj.matches("[0-9A-Z]{12}[0-9]{2}") || cnpj.chars().distinct().count() == 1) {
            return false;
        }
        for (int length = 12; length <= 13; length++) {
            int sum = 0;
            int weight = 2;
            for (int i = length - 1; i >= 0; i--) {
                sum += (cnpj.charAt(i) - 48) * weight;
                weight = weight == 9 ? 2 : weight + 1;
            }
            int remainder = sum % 11;
            int digit = remainder < 2 ? 0 : 11 - remainder;
            if (digit != cnpj.charAt(length) - '0') {
                return false;
            }
        }
        return true;
    }
}
