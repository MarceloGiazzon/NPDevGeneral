package com.npdev.kernel.inproc;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledReferenceSemantics;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ReferentialIntegrityException;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A soft delete honours {@code onDelete} as a hard delete does: {@code restrict} refuses, {@code cascade} takes the
 * referencing rows with it (and a restore brings exactly those back), {@code nullify} empties the field. A cascade
 * into a concept that cannot be restored is refused: a delete the person can undo must not destroy rows.
 */
class InMemoryConceptStoreSoftDeleteBondsTest {

    private static final String T = "dev";

    private static CompiledField id() {
        return new CompiledField("id", "uuid", "String", true, true, false);
    }

    private static CompiledField text(String name) {
        return new CompiledField(name, "string", "String", false, false, false);
    }

    private static CompiledField reference(String name, String target, String onDelete, String via) {
        CompiledReferenceSemantics semantics = new CompiledReferenceSemantics(
                target, false, null, List.of(), List.of(), null, null, List.of(), null, null, via, onDelete);
        return new CompiledField(name, "reference", "String", false, false, false,
                List.of(), target, semantics, null, null, List.of(), null);
    }

    private static CompiledConcept concept(String name, boolean softDelete, CompiledField... fields) {
        return new CompiledConcept(name, name, name.toLowerCase() + "s", List.of(fields),
                List.of(), List.of(), null, null, null, null, List.of(), null, null, null, null, softDelete);
    }

    /** Customer - Order (restrict) - Line (cascade, soft) - Note (cascade, soft); Order - Draft (cascade, hard). */
    private static InMemoryConceptStore store(boolean draftIsSoft) {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        for (CompiledConcept concept : List.of(
                concept("Customer", true, id(), text("code")),
                concept("Product", true, id()),
                concept("Order", true, id(), reference("customer", "Customer", "restrict", null)),
                concept("Line", true, id(), reference("order", "Order", "cascade", null),
                        reference("product", "Product", "restrict", null)),
                concept("Note", true, id(), reference("line", "Line", "cascade", null)),
                concept("Draft", draftIsSoft, id(), reference("order", "Order", "cascade", null)),
                concept("Tag", true, id(), reference("order", "Order", "nullify", null)),
                concept("Visit", true, id(), reference("customerCode", "Customer", "restrict", "code")))) {
            concepts.put(concept.getName(), concept);
        }
        return new InMemoryConceptStore(new CompiledModel("soft", "1.0.0", "1.0.0", concepts));
    }

    private static void save(InMemoryConceptStore store, String concept, String id, Object... pairs) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        for (int i = 0; i < pairs.length; i += 2) {
            data.put((String) pairs[i], pairs[i + 1]);
        }
        store.save(new ConceptRecord(concept, id, T, data));
    }

    private static boolean live(InMemoryConceptStore store, String concept, String id) {
        return store.findById(T, concept, id).isPresent();
    }

    @Test
    void restrictRefusesASoftDelete() {
        InMemoryConceptStore store = store(true);
        save(store, "Customer", "c1");
        save(store, "Order", "o1", "customer", "c1");

        assertThrows(ReferentialIntegrityException.class, () -> store.deleteById(T, "Customer", "c1"));
        assertTrue(live(store, "Customer", "c1"));

        store.deleteById(T, "Order", "o1");
        store.deleteById(T, "Customer", "c1");
        assertFalse(live(store, "Customer", "c1"), "a row in the trash does not hold its parent");
    }

    @Test
    void restrictByANaturalKeyRefusesASoftDelete() {
        InMemoryConceptStore store = store(true);
        save(store, "Customer", "c1", "code", "ACME");
        save(store, "Visit", "v1", "customerCode", "ACME");

        assertThrows(ReferentialIntegrityException.class, () -> store.deleteById(T, "Customer", "c1"));
        assertTrue(live(store, "Customer", "c1"));
    }

    @Test
    void restoreBringsBackExactlyWhatTheCascadeTook() {
        InMemoryConceptStore store = store(true);
        save(store, "Order", "o1");
        save(store, "Line", "kept", "order", "o1");
        save(store, "Line", "gone-before", "order", "o1");
        save(store, "Note", "n1", "line", "kept");
        store.deleteById(T, "Line", "gone-before");

        store.deleteById(T, "Order", "o1");
        assertFalse(live(store, "Line", "kept"));
        assertFalse(live(store, "Note", "n1"), "the cascade reaches the rows under the rows");

        assertTrue(store.restore(T, "Order", "o1"));
        assertTrue(live(store, "Line", "kept"));
        assertTrue(live(store, "Note", "n1"));
        assertFalse(live(store, "Line", "gone-before"), "deleted by the person before, so it stays in the trash");
    }

    @Test
    void cascadeIntoAConceptWithoutSoftDeleteIsRefused() {
        InMemoryConceptStore store = store(false);
        save(store, "Order", "o1");
        save(store, "Line", "l1", "order", "o1");
        save(store, "Draft", "d1", "order", "o1");

        assertThrows(ReferentialIntegrityException.class, () -> store.deleteById(T, "Order", "o1"));
        assertTrue(live(store, "Order", "o1"));
        assertTrue(live(store, "Line", "l1"), "a refused delete changes nothing");
        assertTrue(live(store, "Draft", "d1"));
    }

    @Test
    void nullifyEmptiesTheFieldAndRestoreDoesNotLinkAgain() {
        InMemoryConceptStore store = store(true);
        save(store, "Order", "o1");
        save(store, "Tag", "t1", "order", "o1");

        store.deleteById(T, "Order", "o1");
        assertNull(store.findById(T, "Tag", "t1").orElseThrow().data().get("order"));

        assertTrue(store.restore(T, "Order", "o1"));
        assertNull(store.findById(T, "Tag", "t1").orElseThrow().data().get("order"));
    }

    @Test
    void restoreIsRefusedWhileACascadedRowPointsAtATrashedRecord() {
        InMemoryConceptStore store = store(true);
        save(store, "Product", "p1");
        save(store, "Order", "o1");
        save(store, "Line", "l1", "order", "o1", "product", "p1");
        store.deleteById(T, "Order", "o1");
        store.deleteById(T, "Product", "p1");

        ReferentialIntegrityException refused =
                assertThrows(ReferentialIntegrityException.class, () -> store.restore(T, "Order", "o1"));
        assertEquals("product", refused.getFieldName());
        assertFalse(live(store, "Order", "o1"), "a refused restore changes nothing");

        assertTrue(store.restore(T, "Product", "p1"));
        assertTrue(store.restore(T, "Order", "o1"));
        assertTrue(live(store, "Line", "l1"));
    }
}
