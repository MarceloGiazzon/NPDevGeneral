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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A stored file belongs to the records that hold it: a person who can read none of them does not attach it to another
 * record (which would serve it to them), and a file field takes a file descriptor and nothing else.
 */
class DefaultConceptGatewayFileReuseTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"filereuse.test","version":"1.0","concepts":[
              {"name":"Dossier","access":{"read":"ownerId == $user.id || $user.roles.contains('ADMIN')",
                                           "write":"ownerId == $user.id || $user.roles.contains('ADMIN')"},
               "fields":[
                 {"name":"id","type":"string","id":true,"required":true},
                 {"name":"ownerId","type":"string"},
                 {"name":"contract","type":"file"}]},
              {"name":"Note","fields":[
                 {"name":"id","type":"string","id":true,"required":true},
                 {"name":"ownerId","type":"string"},
                 {"name":"paper","type":"file"}]}]}""";

    private static final String TENANT = "tenant-a";
    private static final ExecutionContext ALICE = ExecutionContext.of(TENANT, "alice");
    private static final ExecutionContext BOB = ExecutionContext.of(TENANT, "bob");
    private static final ExecutionContext ADMIN = new ExecutionContext(TENANT, "ada", Map.of(), Set.of("ADMIN"));

    private DefaultConceptGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        CompiledModel model = new ModelCompiler().compile(
                new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        InMemoryConceptStore store = new InMemoryConceptStore(model);
        gateway = DefaultConceptGateway.governedBy(store, model);
        store.save(new ConceptRecord("Dossier", "d1", TENANT,
                new LinkedHashMap<>(Map.of("id", "d1", "ownerId", "alice", "contract", file("tenant-a/secret-1")))));
    }

    private static Map<String, Object> file(String key) {
        return new LinkedHashMap<>(Map.of("storeId", "files", "key", key, "originalName", "c.txt"));
    }

    private void note(String id, ExecutionContext context, Object paper) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("ownerId", context.actorId());
        data.put("paper", paper);
        gateway.save(new ConceptWriteRequest("Note", id, TENANT, data), context);
    }

    @Test
    void whoCannotReadTheRecordHoldingAFileCannotAttachIt() {
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> note("n1", BOB, file("tenant-a/secret-1")));
    }

    @Test
    void whoReadsItCanAndANewUploadIsAttached() {
        assertDoesNotThrow(() -> note("n1", ALICE, file("tenant-a/secret-1")));
        assertDoesNotThrow(() -> note("n2", ADMIN, file("tenant-a/secret-1")));
        assertDoesNotThrow(() -> note("n3", BOB, file("tenant-a/bobs-own-upload")));
        assertDoesNotThrow(() -> note("n4", ExecutionContext.system(TENANT), file("tenant-a/secret-1")));
        // Sending back what the record already holds attaches nothing.
        assertDoesNotThrow(() -> note("n3", BOB, file("tenant-a/bobs-own-upload")));
    }

    @Test
    void aFileFieldTakesAFileDescriptorOnly() {
        assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> note("n5", BOB, Map.of("a", java.util.List.of("b"))));
        assertDoesNotThrow(() -> note("n6", BOB, null));
    }
}
