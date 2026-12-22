package com.npdev.dsl.v1.compiled;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * D-H: {@code schemaObject.checksum} is enforced next to the regex, in the same message shape, and only on a value
 * that already passed the pattern (the value arrives normalised).
 */
class FieldValueConstraintsChecksumTest {

    private static CompiledSchema schema(String type, String regex, String checksum) {
        return new CompiledSchema(type, Map.of(), null, List.of(), List.of(), null, null, null,
                "", null, null, null, null, null, null, null, null, null, null, null, regex, checksum);
    }

    private static List<String> check(CompiledSchema schema, Object value) {
        return FieldValueConstraints.violations("Person", "taxId", "string", schema, value);
    }

    @Test
    void aWrongCheckDigitGivesOneFieldErrorInTheShapeTheRegexErrorUses() {
        CompiledSchema cpf = schema("string", "^[0-9]{11}$", "cpf");

        assertTrue(check(cpf, "52998224725").isEmpty());
        List<String> bad = check(cpf, "52998224724");
        assertEquals(1, bad.size(), bad.toString());
        assertEquals("Entity Person: field 'taxId' has wrong check digits (checksum cpf)", bad.get(0));
    }

    @Test
    void cnpjAcceptsTheNumericAndTheAlphanumericForm() {
        CompiledSchema cnpj = schema("string", "^[0-9A-Z]{12}[0-9]{2}$", "cnpj");

        assertTrue(check(cnpj, "11222333000181").isEmpty());
        assertTrue(check(cnpj, "12ABC34501DE35").isEmpty());
        assertEquals(1, check(cnpj, "11222333000182").size());
        assertEquals(1, check(cnpj, "12ABC34501DE36").size());
        assertEquals(1, check(cnpj, "00000000000000").size(), "all-equal digits are refused");
    }

    @Test
    void cpfCnpjChecksAnElevenCharacterValueAsCpfAndAFourteenCharacterOneAsCnpj() {
        CompiledSchema either = schema("string", "^([0-9]{11}|[0-9A-Z]{12}[0-9]{2})$", "cpfCnpj");

        assertTrue(check(either, "52998224725").isEmpty());
        assertTrue(check(either, "12ABC34501DE35").isEmpty());
        assertEquals(1, check(either, "52998224724").size());
        assertEquals(1, check(either, "11222333000182").size());
    }

    @Test
    void aValueThePatternAlreadyRefusedIsNotRefusedAgainForItsDigits() {
        CompiledSchema cpf = schema("string", "^[0-9]{11}$", "cpf");

        List<String> bad = check(cpf, "529.982.247-25"); // formatted, no normalisation ran in this unit test
        assertEquals(1, bad.size(), bad.toString());
        assertTrue(bad.get(0).contains("does not match the pattern"), bad.get(0));
    }

    @Test
    void withoutARegexTheChecksumAloneDecides() {
        CompiledSchema cpf = schema("string", null, "cpf");

        assertTrue(check(cpf, "52998224725").isEmpty());
        assertEquals(1, check(cpf, "abc").size());
    }

    @Test
    void noChecksumMeansNoCheck() {
        assertTrue(check(schema("string", "^[0-9]{11}$", null), "11111111111").isEmpty());
        assertTrue(FieldValueConstraints.violations("Person", "taxId", "string", schema("string", null, ""), "x").isEmpty());
        assertTrue(FieldValueConstraints.violations("Person", "taxId", "string", schema("string", null, "cpf"), "").isEmpty(),
                "an empty optional value is not a wrong check digit");
    }

    @Test
    void anUnknownChecksumAtRuntimeFailsClosed() {
        assertEquals(1, check(schema("string", null, "luhn"), "52998224725").size());
    }

    @Test
    void aNonTextTypeIsNotChecked() {
        assertTrue(FieldValueConstraints.violations("Person", "taxId", "enum", schema("enum", null, "cpf"), "xyz").isEmpty());
    }
}
