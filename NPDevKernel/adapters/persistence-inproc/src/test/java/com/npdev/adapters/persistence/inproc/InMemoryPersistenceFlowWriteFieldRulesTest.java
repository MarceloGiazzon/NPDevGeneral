package com.npdev.adapters.persistence.inproc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.concepts.LiveConceptGatewaySemanticPolicy;
import com.npdev.kernel.ports.PersistenceCapabilityContract;
import com.npdev.kernel.ports.SequenceAllocator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A flow's createConcept/updateConcept step goes straight to the persistence adapter, so the declared
 * field rules have to hold there too, on a create and on a partial update.
 */
class InMemoryPersistenceFlowWriteFieldRulesTest {

    private static final String MODEL = "{"
            + "\"dslVersion\":\"3.0.0\",\"namespace\":\"flowrules.test\",\"version\":\"1.0\","
            + "\"domainTypes\":[{\"name\":\"Sku\",\"baseType\":\"string\",\"normalization\":[\"uppercase\"],"
            + "\"validation\":{\"type\":\"string\",\"regex\":\"^[A-Z]{3}$\"}}],"
            + "\"concepts\":[{\"name\":\"Line\",\"fields\":["
            + "{\"name\":\"id\",\"type\":\"string\",\"id\":true,\"required\":true},"
            + "{\"name\":\"sku\",\"type\":\"string\",\"domainType\":\"Sku\"},"
            + "{\"name\":\"quantity\",\"type\":\"integer\",\"max\":10},"
            + "{\"name\":\"title\",\"type\":\"string\",\"required\":true}]}]}";

    private InMemoryPersistenceCapabilityAdapter adapter;

    @BeforeEach
    void setUp() throws Exception {
        CompiledModel model = new ModelCompiler().compile(
                new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        adapter = new InMemoryPersistenceCapabilityAdapter(model);
        adapter.setSemanticPolicy(new LiveConceptGatewaySemanticPolicy(() -> model, SequenceAllocator.inMemory()));
    }

    @Test
    void aFlowCreateIsNormalizedAndABadValueRefused() {
        Map<?, ?> saved = (Map<?, ?>) adapter.save("Line", Map.of("id", "l-1", "sku", "abc", "quantity", 2));
        assertEquals("ABC", saved.get("sku"));

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> adapter.save("Line", Map.of("id", "l-2", "sku", "too-long")));
        assertTrue(refused.getMessage().startsWith("CONCEPT_FIELD_CONSTRAINT: "), refused.getMessage());
        assertEquals(null, adapter.findById("Line", "l-2"));
    }

    @Test
    void aFlowWriteCannotBlankARequiredField() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> adapter.save("Line", Map.of("id", "l-3", "title", " ")));

        assertTrue(refused.getMessage().contains("required field 'title'"), refused.getMessage());
    }

    @Test
    void aPartialFlowUpdateIsCheckedAndARefusedOneChangesNothing() {
        adapter.save("Line", Map.of("id", "l-1", "sku", "ABC", "quantity", 2));

        assertThrows(IllegalArgumentException.class, () -> adapter.save("Line", Map.of(
                "id", "l-1", "quantity", 11,
                PersistenceCapabilityContract.WRITE_MODE_KEY, PersistenceCapabilityContract.WRITE_MODE_UPDATE)));

        assertEquals(2, ((Map<?, ?>) adapter.findById("Line", "l-1")).get("quantity"));
    }
}
