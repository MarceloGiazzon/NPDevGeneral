package com.npdev.dsl.v1;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledConceptAccess;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledReferenceSemantics;
import com.npdev.dsl.v1.compiled.ReferenceLabelSpec;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The one definition of how a reference is labelled, shared by the generator and the runtime's label-only lookup. */
class ReferenceLabelSpecTest {

    private static final CompiledConcept WAREHOUSE = concept("Warehouse", "warehouses", null, id(), text("name"), text("code"));
    private static final CompiledConcept ORG = concept("crm::Organization", "crm_organizations", null, id(), text("name"));
    private static final CompiledConcept CUSTOMER = concept("Customer", "customers", "crm::Organization",
            id(), text("code"), reference("orgId", "crm::Organization", null, null, null));
    private static final CompiledConcept NO_TEXT = concept("Counter", "counters", null, id(), new CompiledField("n", "integer", "Integer", false, false, false));

    private static Map<String, CompiledConcept> all() {
        Map<String, CompiledConcept> out = new LinkedHashMap<>();
        for (CompiledConcept c : List.of(WAREHOUSE, ORG, CUSTOMER, NO_TEXT)) {
            out.put(c.getName(), c);
        }
        return out;
    }

    @Test
    void builtInPackConceptsAreRecognisedByTheirAlias() {
        assertTrue(ReferenceLabelSpec.isBuiltinPackConcept("identity::User"));
        assertTrue(ReferenceLabelSpec.isBuiltinPackConcept("workspace::Menu"));
        assertTrue(ReferenceLabelSpec.isBuiltinPackConcept("tracing::Span"));
        assertFalse(ReferenceLabelSpec.isBuiltinPackConcept("crm::Organization"));
        assertFalse(ReferenceLabelSpec.isBuiltinPackConcept("Warehouse"));
        assertFalse(ReferenceLabelSpec.isBuiltinPackConcept(null));
    }

    @Test
    void persistedConceptsKeepOnlyThoseWithATableAndExactlyOneId() {
        CompiledConcept noTable = concept("Ghost", "", null, id());
        CompiledConcept twoIds = concept("Twin", "twins", null, id(), new CompiledField("id2", "string", "String", true, true, false));
        CompiledModel model = new CompiledModel("m", "3.0.0", "1.0.0",
                Map.of("Warehouse", WAREHOUSE, "Ghost", noTable, "Twin", twoIds));
        assertEquals(List.of("Warehouse"), List.copyOf(ReferenceLabelSpec.persistedConceptsByName(model).keySet()));
        assertTrue(ReferenceLabelSpec.persistedConceptsByName(null).isEmpty());
    }

    @Test
    void idFieldThrowsWhenTheConceptHasNone() {
        assertThrows(IllegalStateException.class, () -> ReferenceLabelSpec.idField(concept("Bare", "bares", null, text("x"))));
    }

    @Test
    void referenceTargetIsExplicitThenSemanticThenInferredFromAnIdFieldName() {
        assertEquals("Warehouse", ReferenceLabelSpec.referenceTarget(reference("w", "Warehouse", null, null, null), all()));
        CompiledConcept order = concept("Order", "orders", null, new CompiledField("orderId", "string", "String", true, true, false));
        Map<String, CompiledConcept> withOrder = new LinkedHashMap<>(all());
        withOrder.put("Order", order);
        assertEquals("Order", ReferenceLabelSpec.referenceTarget(text("orderId"), withOrder));
        assertNull(ReferenceLabelSpec.referenceTarget(text("name"), withOrder));
        assertNull(ReferenceLabelSpec.referenceTarget(text("Id"), withOrder));
    }

    @Test
    void displayFieldIsDeclaredThenPreferredNamesThenTheFirstTextThenTheId() {
        assertEquals("code", ReferenceLabelSpec.displayField(reference("w", "Warehouse", "code", null, null), WAREHOUSE));
        assertEquals("name", ReferenceLabelSpec.displayField(reference("w", "Warehouse", null, null, null), WAREHOUSE));
        // a declared field the target lacks is not replaced by the inferred one: the label falls back to the id, as the generator always did
        assertEquals("id", ReferenceLabelSpec.displayField(reference("w", "Warehouse", "nope", null, null), WAREHOUSE));
        CompiledConcept plain = concept("Plain", "plains", null, id(), text("note"));
        assertEquals("note", ReferenceLabelSpec.inferDisplayField(plain));
        assertEquals("id", ReferenceLabelSpec.displayField(reference("c", "Counter", null, null, null), NO_TEXT));
    }

    @Test
    void anchorFieldIsViaWhenItNamesAFieldElseTheId() {
        assertEquals("code", ReferenceLabelSpec.anchorField(reference("w", "Warehouse", null, null, "CODE"), WAREHOUSE));
        assertEquals("id", ReferenceLabelSpec.anchorField(reference("w", "Warehouse", null, null, "missing"), WAREHOUSE));
        assertEquals("id", ReferenceLabelSpec.anchorField(reference("w", "Warehouse", null, null, null), WAREHOUSE));
    }

    @Test
    void labelFieldsAreOnlyTheTemplatePlaceholdersOrTheSingleDisplayField() {
        assertEquals(List.of("name", "code"),
                ReferenceLabelSpec.labelFields(reference("w", "Warehouse", null, "{{name}} ({code}) {{name}} {{ghost}}", null), WAREHOUSE));
        assertEquals(List.of("name"),
                ReferenceLabelSpec.labelFields(reference("w", "Warehouse", null, "{{ghost}}", null), WAREHOUSE));
        assertEquals(List.of("name"), ReferenceLabelSpec.labelFields(reference("w", "Warehouse", null, null, null), WAREHOUSE));
        assertTrue(ReferenceLabelSpec.templateFields("  ", WAREHOUSE).isEmpty());
        assertNull(ReferenceLabelSpec.declaredDisplayTemplate(text("plain")));
        assertNull(ReferenceLabelSpec.declaredDisplayField(text("plain")));
    }

    @Test
    void aSatelliteLabelsThroughItsBaseRecordAndAnythingElseDoesNot() {
        ReferenceLabelSpec.LabelVia via = ReferenceLabelSpec.labelVia(CUSTOMER, all()).orElseThrow();
        assertEquals("orgId", via.linkField());
        assertEquals("crm::Organization", via.baseConcept());
        assertEquals("id", via.baseIdField());
        assertEquals("name", via.displayField());
        assertTrue(ReferenceLabelSpec.labelVia(WAREHOUSE, all()).isEmpty());
        assertTrue(ReferenceLabelSpec.labelVia(CUSTOMER, Map.of()).isEmpty());
    }

    private static CompiledConcept concept(String name, String table, String satelliteOf, CompiledField... fields) {
        return new CompiledConcept(name, name.replace("::", "_"), table, List.of(fields), List.of(), List.of(),
                null, null, null, null, List.of(), (CompiledConceptAccess) null, null, satelliteOf);
    }

    private static CompiledField id() {
        return new CompiledField("id", "string", "String", true, true, false);
    }

    private static CompiledField text(String name) {
        return new CompiledField(name, "string", "String", false, false, false);
    }

    private static CompiledField reference(String name, String target, String displayField, String template, String via) {
        CompiledReferenceSemantics semantics = new CompiledReferenceSemantics(target, false, displayField,
                List.of("code"), List.of(), null, template, List.of(), null, null, via, null);
        return new CompiledField(name, "reference", "String", false, false, false, List.of(), target, semantics,
                null, null, List.of());
    }
}
