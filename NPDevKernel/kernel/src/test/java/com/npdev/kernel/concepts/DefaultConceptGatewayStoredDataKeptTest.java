package com.npdev.kernel.concepts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What a write does not carry stays stored, and a write over a row is seen by the next person who saves it: the
 * in-process store keeps the fields a writer left out (as the database keeps the columns it does not update), the
 * platform's {@code version} moves on every write, and a read that leaves a field out still names the row version.
 */
class DefaultConceptGatewayStoredDataKeptTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"kept.test","version":"1.0","concepts":[
              {"name":"Person","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"name","type":"string"},
                {"name":"note","type":"string"},
                {"name":"salary","type":"decimal","access":{"read":"$user.roles.contains('ADMIN')"}},
                {"name":"secret","type":"string","sensitive":true}]},
              {"name":"Plain","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"name","type":"string"}]}]}""";

    private static final String TENANT = "tenant-a";
    private static final ExecutionContext CLERK = new ExecutionContext(TENANT, "clerk", Map.of(), Set.of("USER"));

    private InMemoryConceptStore store;
    private DefaultConceptGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        CompiledModel model = new ModelCompiler().compile(
                new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        store = new InMemoryConceptStore(model);
        gateway = DefaultConceptGateway.governedBy(store, model);
    }

    private static Map<String, Object> data(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    private void storedPerson() {
        store.save(new ConceptRecord("Person", "p1", TENANT, data("id", "p1", "name", "Ana", "note", "first",
                "salary", "5000.25", "secret", "S3CR3T", "version", 0L)));
    }

    private Map<String, Object> stored() {
        return store.findById(TENANT, "Person", "p1").orElseThrow().data();
    }

    private ConceptRecord write(Map<String, Object> written) {
        return gateway.save(new ConceptWriteRequest("Person", "p1", TENANT, written), CLERK);
    }

    @Test
    void whatAWriteLeavesOutStaysStored() {
        storedPerson();

        ConceptRecord answered = write(data("id", "p1", "name", "Ana B"));

        assertEquals("Ana B", stored().get("name"));
        assertEquals("first", stored().get("note"));
        assertEquals("5000.25", stored().get("salary"));
        assertEquals("S3CR3T", stored().get("secret"));
        assertFalse(answered.data().containsKey("secret"), "the answer holds what was written: " + answered.data());
        assertFalse(answered.data().containsKey("salary"), "the answer holds what was written: " + answered.data());
    }

    @Test
    void aFieldCarriedWithNoValueIsEmptied() {
        storedPerson();

        write(data("id", "p1", "name", "Ana", "note", null));

        assertNull(stored().get("note"));
        assertEquals("S3CR3T", stored().get("secret"));
    }

    @Test
    void aFieldNamedInAnotherCaseIsTheSameField() {
        storedPerson();

        store.save(new ConceptRecord("Person", "p1", TENANT, data("NOTE", "second")));

        assertEquals("second", stored().get("NOTE"));
        assertFalse(stored().containsKey("note"), stored().toString());
    }

    @Test
    void everyWriteOverARowMovesItsVersionWhateverTheWriteSaid() {
        storedPerson();

        ConceptRecord answered = write(data("id", "p1", "name", "Ana B"));
        assertEquals(1L, stored().get("version"));
        assertEquals(1L, answered.data().get("version"));

        // a screen sends back the row it loaded before that write, its old version included
        write(data("id", "p1", "name", "Ana C", "version", 0L));
        assertEquals(2L, stored().get("version"));
    }

    @Test
    void aCreateKeepsNoVersionOfItsOwnMaking() {
        gateway.save(new ConceptWriteRequest("Plain", "x1", TENANT, data("id", "x1", "name", "n")), CLERK);

        assertFalse(store.findById(TENANT, "Plain", "x1").orElseThrow().data().containsKey("version"));
    }

    @Test
    void aReadThatLeavesAFieldOutStillNamesTheRowVersion() {
        storedPerson();

        ConceptRecord read = gateway.read(new ConceptReadRequest("Person", "p1", TENANT), CLERK).orElseThrow();

        assertFalse(read.data().containsKey("secret"));
        assertNotNull(read.rowVersion());
        write(data("id", "p1", "name", "somebody else"));
        assertThrows(ConceptGatewayOptimisticLockException.class, () -> gateway.save(new ConceptWriteRequest(
                "Person", "p1", TENANT, data("id", "p1", "name", "stale"), read.rowVersion(), false), CLERK));
        assertEquals("somebody else", stored().get("name"));
    }
}
