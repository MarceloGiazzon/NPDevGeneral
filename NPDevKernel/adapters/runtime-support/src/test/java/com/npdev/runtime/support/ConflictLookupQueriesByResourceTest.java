package com.npdev.runtime.support;

import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.ConceptStore;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-397: {@code conflicts()} now runs on every save of the concept, so its lookup asks the store for the rows of the
 * one resource instead of reading them all.
 */
class ConflictLookupQueriesByResourceTest {

    @Test
    void theOverlapIsFoundWithoutReadingEveryRow() {
        InMemoryConceptStore rows = new InMemoryConceptStore();
        String room = UUID.randomUUID().toString();
        String other = UUID.randomUUID().toString();
        // More rows of the resource than one page of a store query holds; the last one saved is the one that overlaps.
        for (int i = 0; i < 1_005; i++) {
            save(rows, String.format("b-%04d", i), room, "2030-01-01T08:00:00Z");
        }
        save(rows, "z-last", room.toUpperCase(java.util.Locale.ROOT), "2030-01-07T10:00:00Z");
        save(rows, "other", other, "2030-01-07T12:00:00Z");

        CelInvariantEngine.ConflictChecker conflict = CelInvariantEngine.Lookups
                .fromConceptStore(withoutFindAll(rows), "t1", "Booking").conflict();

        assertTrue(conflict.conflicts(
                "roomId", room, "startsAt", "2030-01-07T10:30:00Z", "minutes", 30, null, Map.of()));
        assertFalse(conflict.conflicts(
                "roomId", room, "startsAt", "2030-01-07T12:00:00Z", "minutes", 30, null, Map.of()),
                "another room's booking");
        assertFalse(conflict.conflicts(
                "roomId", room, "startsAt", "2030-01-07T10:30:00Z", "minutes", 30, "z-last", Map.of()),
                "the row being written");
    }

    private static void save(ConceptStore store, String id, String room, String startsAt) {
        store.save(new ConceptRecord("Booking", id, "t1", Map.of("roomId", room, "startsAt", startsAt, "minutes", 60)));
    }

    /** {@code store}, refusing to hand out every row of a concept; its own queries still run. */
    private static ConceptStore withoutFindAll(ConceptStore store) {
        return (ConceptStore) Proxy.newProxyInstance(
                ConceptStore.class.getClassLoader(), new Class<?>[]{ConceptStore.class}, (proxy, method, args) -> {
                    if ("findAll".equals(method.getName())) {
                        throw new AssertionError("the conflict lookup read every row");
                    }
                    try {
                        return method.invoke(store, args);
                    } catch (InvocationTargetException failed) {
                        throw failed.getCause();
                    }
                });
    }
}
