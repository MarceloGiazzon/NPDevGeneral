package com.npdev.adapters.persistence.inproc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.LiveConceptGatewaySemanticPolicy;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.PersistenceCapabilityContract;
import com.npdev.kernel.ports.SequenceAllocator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The in-process twin of PostgresPersistenceExistingRowTest: development must refuse what production refuses. */
class InMemoryPersistenceExistingRowTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"existing.test","version":"1.0","concepts":[
              {"name":"Ticket","softDelete":true,"fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"note","type":"string"}]}]}""";

    private InMemoryConceptStore store;
    private InMemoryPersistenceCapabilityAdapter adapter;

    @BeforeEach
    void setUp() throws Exception {
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        store = new InMemoryConceptStore(model);
        store.save(new ConceptRecord("Ticket", "live", "a", Map.of("id", "live", "note", "original")));
        store.save(new ConceptRecord("Ticket", "gone", "a", Map.of("id", "gone", "note", "original")));
        store.deleteById("a", "Ticket", "gone");
        adapter = new InMemoryPersistenceCapabilityAdapter(model, store);
        adapter.setSemanticPolicy(new LiveConceptGatewaySemanticPolicy(() -> model, SequenceAllocator.inMemory()));
    }

    private static Map<String, Object> entity(String mode, Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        out.put("tenantId", "a");
        if (mode != null) {
            out.put(PersistenceCapabilityContract.WRITE_MODE_KEY, mode);
        }
        return out;
    }

    private String refusal(Map<String, Object> entity) {
        return assertThrows(IllegalArgumentException.class, () -> adapter.save("Ticket", entity)).getMessage();
    }

    @Test
    void anInsertOnlySaveNeverWritesOverARow() {
        for (String id : new String[] {"live", "gone"}) {
            String message = refusal(entity(PersistenceCapabilityContract.WRITE_MODE_INSERT, "id", id, "note", "x"));
            assertTrue(message.toLowerCase(Locale.ROOT).contains("unique constraint"), message);
        }
        assertEquals("original", store.findById("a", "Ticket", "live").orElseThrow().data().get("note"));
        assertEquals("original", store.findDeletedById("a", "Ticket", "gone").orElseThrow().data().get("note"));

        InMemoryPersistenceCapabilityAdapter bare = new InMemoryPersistenceCapabilityAdapter();
        bare.save("Ticket", entity(null, "id", "live", "note", "original"));
        assertThrows(IllegalArgumentException.class, () -> bare.save("Ticket",
                entity(PersistenceCapabilityContract.WRITE_MODE_INSERT, "id", "live", "note", "x")));
    }

    /** A form opened before a flow saved the row must be refused, whatever write mode the step used. */
    @Test
    void aPlainSaveOverARowMovesItsVersionPastWhatItHeld() {
        store.save(new ConceptRecord("Ticket", "v", "a", Map.of("id", "v", "note", "original", "version", 4L)));

        adapter.save("Ticket", entity(null, "id", "v", "note", "second"));
        assertEquals(5L, ((Number) store.findById("a", "Ticket", "v").orElseThrow().data().get("version")).longValue());

        // The version a step carries along from before (a copy of what it read) never moves the row back.
        adapter.save("Ticket", entity(null, "id", "v", "note", "third", "version", 4L));
        assertEquals(6L, ((Number) store.findById("a", "Ticket", "v").orElseThrow().data().get("version")).longValue());
    }

    @Test
    void aCreateWithTheIdOfADeletedRowIsRefusedAndTheRowStaysDeleted() {
        assertTrue(refusal(entity(null, "id", "gone", "note", "x")).contains("PERSISTENCE_RECORD_DELETED"));

        assertTrue(store.findById("a", "Ticket", "gone").isEmpty());
        assertEquals("original", store.findDeletedById("a", "Ticket", "gone").orElseThrow().data().get("note"));
    }

    @Test
    void aBlankIdIsNoIdAsOnADatabase() {
        Map<?, ?> first = (Map<?, ?>) adapter.save("Ticket", entity(null, "id", "", "note", "one"));
        Map<?, ?> second = (Map<?, ?>) adapter.save("Ticket", entity(null, "id", " ", "ticketId", "live", "note", "two"));

        assertFalse(String.valueOf(first.get("id")).isBlank());
        assertFalse(String.valueOf(second.get("id")).isBlank());
        assertEquals("original", store.findById("a", "Ticket", "live").orElseThrow().data().get("note"));
        assertEquals("one", store.findById("a", "Ticket", String.valueOf(first.get("id"))).orElseThrow().data().get("note"));
    }

    @Test
    void anotherSpellingOfAFieldChangesThatFieldAsOnADatabase() {
        adapter.save("Ticket", entity(PersistenceCapabilityContract.WRITE_MODE_UPDATE, "id", "live", "NOTE", "new"));

        Map<String, Object> stored = store.findById("a", "Ticket", "live").orElseThrow().data();
        assertEquals("new", stored.get("note"));
        assertFalse(stored.containsKey("NOTE"));
    }
}
