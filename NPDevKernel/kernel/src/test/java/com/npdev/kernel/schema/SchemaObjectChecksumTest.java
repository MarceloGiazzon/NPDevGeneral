package com.npdev.kernel.schema;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** D-H: SchemaObject carries the check-digit rule and judges a value through the DSL's one implementation. */
class SchemaObjectChecksumTest {

    private static SchemaObject text(String checksum) {
        return new SchemaObject("string", Map.of(), List.of(), null, null, null, null, null, null, checksum);
    }

    @Test
    void aSchemaWithoutAChecksumAcceptsAnyValue() {
        SchemaObject plain = new SchemaObject("string", Map.of(), List.of(), null, null, null, null, null, null);

        assertNull(plain.getChecksum());
        assertNull(text("  ").getChecksum());
        assertTrue(plain.checksumHolds("anything"));
    }

    @Test
    void eachRuleRefusesWrongCheckDigits() {
        assertTrue(text("cpf").checksumHolds("52998224725"));
        assertFalse(text("cpf").checksumHolds("52998224724"));
        assertTrue(text("cnpj").checksumHolds("11222333000181"));
        assertFalse(text("cnpj").checksumHolds("11222333000180"));
        assertTrue(text("cpfCnpj").checksumHolds("52998224725"));
        assertTrue(text("cpfCnpj").checksumHolds("11222333000181"));
        assertFalse(text("cpfCnpj").checksumHolds("11222333000180"));
    }
}
