package com.npdev.dsl.v1.compiled;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * D-H: the one implementation behind {@code schemaObject.checksum}. The vectors here are the same ones
 * {@code BrazilianIdsTest} (runtimehost-core) pins for the seed generators, which delegate to this class.
 */
class BrazilianIdChecksumsTest {

    @Test
    void theVocabularyIsClosedAndCaseExact() {
        assertEquals(java.util.List.of("cpf", "cnpj", "cpfCnpj"), BrazilianIdChecksums.VOCABULARY);
        assertTrue(BrazilianIdChecksums.isKnown("cpfCnpj"));
        assertFalse(BrazilianIdChecksums.isKnown("CPF"));
        assertFalse(BrazilianIdChecksums.isKnown("cnpj "));
        assertFalse(BrazilianIdChecksums.isKnown("luhn"));
        assertFalse(BrazilianIdChecksums.isKnown(null));
    }

    @Test
    void publishedExamplesAreValid() {
        assertTrue(BrazilianIdChecksums.isValidCpf("52998224725"));
        assertTrue(BrazilianIdChecksums.isValidCnpj("11222333000181"));
        assertTrue(BrazilianIdChecksums.isValidCnpj("12ABC34501DE35")); // the Receita Federal's alphanumeric example
    }

    @Test
    void oneWrongCheckDigitIsInvalidForEachKind() {
        assertFalse(BrazilianIdChecksums.isValidCpf("52998224724"));
        assertFalse(BrazilianIdChecksums.isValidCpf("52998224715"));
        assertFalse(BrazilianIdChecksums.isValidCnpj("11222333000182"));
        assertFalse(BrazilianIdChecksums.isValidCnpj("11222333000171"));
        assertFalse(BrazilianIdChecksums.isValidCnpj("12ABC34501DE36"));
        assertFalse(BrazilianIdChecksums.isValidCnpj("12ABC34501DE25"));
        assertFalse(BrazilianIdChecksums.isValidCnpj("12ABC34501D035")); // one base character changed
    }

    @Test
    void allEqualValuesAreInvalidEvenWhenTheArithmeticWouldPass() {
        assertFalse(BrazilianIdChecksums.isValidCpf("11111111111"));
        assertFalse(BrazilianIdChecksums.isValidCpf("00000000000"));
        assertFalse(BrazilianIdChecksums.isValidCnpj("00000000000000"));
        assertFalse(BrazilianIdChecksums.isValidCnpj("11111111111111"));
    }

    @Test
    void malformedValuesAreInvalid() {
        assertFalse(BrazilianIdChecksums.isValidCpf("5299822472"));        // 10 digits
        assertFalse(BrazilianIdChecksums.isValidCpf("529.982.247-25"));    // formatted: normalisation strips it first
        assertFalse(BrazilianIdChecksums.isValidCpf("5299822472A"));       // a letter is not a CPF digit
        assertFalse(BrazilianIdChecksums.isValidCpf(null));
        assertFalse(BrazilianIdChecksums.isValidCnpj("12abc34501de35"));   // lower case: normalisation upper-cases first
        assertFalse(BrazilianIdChecksums.isValidCnpj("12ABC34501DEA5"));   // letter in a check-digit position
        assertFalse(BrazilianIdChecksums.isValidCnpj("11.222.333/0001-81"));
        assertFalse(BrazilianIdChecksums.isValidCnpj("1122233300018"));    // 13 characters
        assertFalse(BrazilianIdChecksums.isValidCnpj(null));
    }

    @Test
    void cpfCnpjDispatchesOnLength() {
        assertTrue(BrazilianIdChecksums.isValid("cpfCnpj", "52998224725"));
        assertTrue(BrazilianIdChecksums.isValid("cpfCnpj", "11222333000181"));
        assertTrue(BrazilianIdChecksums.isValid("cpfCnpj", "12ABC34501DE35"));
        assertFalse(BrazilianIdChecksums.isValid("cpfCnpj", "52998224724"));
        assertFalse(BrazilianIdChecksums.isValid("cpfCnpj", "11222333000182"));
        assertFalse(BrazilianIdChecksums.isValid("cpfCnpj", "5299822472"));       // neither 11 nor 14
        assertFalse(BrazilianIdChecksums.isValid("cpfCnpj", "112223330001811"));  // 15
        assertFalse(BrazilianIdChecksums.isValid("cpfCnpj", ""));
    }

    @Test
    void aSingleKindDoesNotAcceptTheOther() {
        assertTrue(BrazilianIdChecksums.isValid("cpf", "52998224725"));
        assertFalse(BrazilianIdChecksums.isValid("cpf", "11222333000181"));
        assertTrue(BrazilianIdChecksums.isValid("cnpj", "11222333000181"));
        assertFalse(BrazilianIdChecksums.isValid("cnpj", "52998224725"));
    }

    @Test
    void anUnknownRuleIsNeverSatisfied() {
        assertFalse(BrazilianIdChecksums.isValid("luhn", "52998224725"));
        assertFalse(BrazilianIdChecksums.isValid(null, "52998224725"));
        assertFalse(BrazilianIdChecksums.isValid("cpf", null));
    }

    @Test
    void checkDigitHelpersRefuseAWrongSizedBase() {
        assertEquals("25", BrazilianIdChecksums.cpfCheckDigits("529982247"));
        assertEquals("81", BrazilianIdChecksums.cnpjCheckDigits("112223330001"));
        assertEquals("35", BrazilianIdChecksums.cnpjCheckDigits("12ABC34501DE"));
        assertThrows(IllegalArgumentException.class, () -> BrazilianIdChecksums.cpfCheckDigits("52998224"));
        assertThrows(IllegalArgumentException.class, () -> BrazilianIdChecksums.cnpjCheckDigits("12abc34501de"));
    }
}
