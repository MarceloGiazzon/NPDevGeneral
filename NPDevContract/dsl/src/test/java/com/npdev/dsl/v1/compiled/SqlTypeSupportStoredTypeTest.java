package com.npdev.dsl.v1.compiled;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A reference column holds the value of the field it points at, whatever the reference is called. */
class SqlTypeSupportStoredTypeTest {

    private static final CompiledConcept TAG = new CompiledConcept("Tag", "Tag", "tags", List.of(
            new CompiledField("id", "uuid", "java.util.UUID", true, true, false)));
    private static final CompiledConcept PRODUCT = new CompiledConcept("Product", "Product", "products", List.of(
            new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
            new CompiledField("sku", "string", "String", false, true, true)));

    @Test
    void aReferenceTakesTheTypeOfTheFieldItPointsAt() {
        List<CompiledConcept> concepts = List.of(TAG, PRODUCT);

        assertEquals("uuid", SqlTypeSupport.storedDslType(reference("mainTag", "Tag", null), concepts));
        assertEquals("string", SqlTypeSupport.storedDslType(reference("productId", "Product", "sku"), concepts));
        assertEquals("reference", SqlTypeSupport.storedDslType(reference("other", "Elsewhere", null), concepts));
        assertEquals("string", SqlTypeSupport.storedDslType(PRODUCT.getFields().get(1), concepts));
    }

    @Test
    void onlyAnIdTypeIsAUuidColumn() {
        assertTrue(SqlTypeSupport.holdsUuid("uuid"));
        assertTrue(SqlTypeSupport.holdsUuid("reference"));
        assertFalse(SqlTypeSupport.holdsUuid("string"));
        assertFalse(SqlTypeSupport.holdsUuid(null));
    }

    private static CompiledField reference(String name, String target, String via) {
        CompiledReferenceSemantics semantics = new CompiledReferenceSemantics(target, false, null, List.of(),
                List.of(), null, null, List.of(), null, null, via, null);
        return new CompiledField(name, "reference", "java.util.UUID", false, false, false, List.of(), null,
                semantics, null, null, List.of(), null);
    }
}
