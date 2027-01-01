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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A record whose lifecycle state is {@code terminal} is closed: only an administrator and the platform change or delete
 * it. Everyone else is told so, in their language; who may not write the row at all is still told only that.
 */
class DefaultConceptGatewayClosedRecordTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"closedrecord.test","version":"1.0","concepts":[
              {"name":"Request","access":{"write":"ownerId == $user.id || $user.roles.contains('ADMIN')"},
               "lifecycle":{"statusField":"status",
                 "states":[{"value":"OPEN","initial":true},{"value":"CLOSED","terminal":true}],
                 "transitions":[{"from":"OPEN","to":"CLOSED"}]},
               "fields":[
                 {"name":"id","type":"string","id":true,"required":true},
                 {"name":"ownerId","type":"string"},
                 {"name":"note","type":"string"},
                 {"name":"status","type":"enum","enumValues":["OPEN","CLOSED"]}]}]}""";

    private static final String TENANT = "tenant-a";
    private static final ExecutionContext ALICE = ExecutionContext.of(TENANT, "alice");
    private static final ExecutionContext ALICE_PT =
            new ExecutionContext(TENANT, "alice", Map.of("locale", "pt"), Set.of("USER"));
    private static final ExecutionContext BOB = ExecutionContext.of(TENANT, "bob");
    private static final ExecutionContext ADMIN = new ExecutionContext(TENANT, "ada", Map.of(), Set.of("ADMIN"));

    private DefaultConceptGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        CompiledModel model = new ModelCompiler().compile(
                new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        InMemoryConceptStore store = new InMemoryConceptStore(model);
        gateway = DefaultConceptGateway.governedBy(store, model);
        store.save(new ConceptRecord("Request", "open", TENANT, row("open", "OPEN")));
        store.save(new ConceptRecord("Request", "done", TENANT, row("done", "CLOSED")));
    }

    private static Map<String, Object> row(String id, String status) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("ownerId", "alice");
        data.put("note", "first");
        data.put("status", status);
        return data;
    }

    private void edit(String id, String note, ExecutionContext context) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("note", note);
        gateway.save(new ConceptWriteRequest("Request", id, TENANT, data), context);
    }

    private void delete(String id, ExecutionContext context) {
        gateway.delete(new ConceptReadRequest("Request", id, TENANT), context);
    }

    private String note(String id) {
        return String.valueOf(gateway.read(new ConceptReadRequest("Request", id, TENANT), ADMIN)
                .orElseThrow().data().get("note"));
    }

    @Test
    void theOwnerChangesAnOpenRecordAndClosesIt() {
        assertDoesNotThrow(() -> edit("open", "second", ALICE));
        Map<String, Object> close = new LinkedHashMap<>();
        close.put("id", "open");
        close.put("status", "CLOSED");
        assertDoesNotThrow(() -> gateway.save(new ConceptWriteRequest("Request", "open", TENANT, close), ALICE));
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> edit("open", "third", ALICE));
    }

    @Test
    void theOperationThatClosesARecordFinishesItsOwnWorkOnIt() {
        // A cancel flow stores the final state, then stamps the record: one operation, so the stamp is allowed.
        try (ClosingWrites.Scope operation = ClosingWrites.open()) {
            Map<String, Object> close = new LinkedHashMap<>();
            close.put("id", "open");
            close.put("status", "CLOSED");
            gateway.save(new ConceptWriteRequest("Request", "open", TENANT, close), ALICE);
            try (ClosingWrites.Scope calledFlow = ClosingWrites.open()) {
                assertDoesNotThrow(() -> edit("open", "closed by alice", ALICE));
            }
            assertDoesNotThrow(() -> edit("open", "closed by alice, again", ALICE));
            // A record already closed when the operation first reaches it stays closed inside it.
            assertThrows(ConceptGatewayAccessDeniedException.class, () -> edit("done", "second", ALICE));
        }
        assertEquals("closed by alice, again", note("open"));
        // The next operation finds it closed.
        assertThrows(ConceptGatewayAccessDeniedException.class, () -> edit("open", "later", ALICE));
        try (ClosingWrites.Scope next = ClosingWrites.open()) {
            assertThrows(ConceptGatewayAccessDeniedException.class, () -> edit("open", "later", ALICE));
        }
    }

    @Test
    void theOwnerNeitherChangesNorDeletesAClosedRecord() {
        ConceptGatewayAccessDeniedException change =
                assertThrows(ConceptGatewayAccessDeniedException.class, () -> edit("done", "second", ALICE));
        assertEquals("RECORD_CLOSED", change.code());
        assertTrue(change.getMessage().contains("only an administrator"), change.getMessage());
        assertTrue(change.getMessage().contains("CLOSED"), change.getMessage());
        ConceptGatewayAccessDeniedException removal =
                assertThrows(ConceptGatewayAccessDeniedException.class, () -> delete("done", ALICE));
        assertEquals("RECORD_CLOSED", removal.code());
        assertEquals("first", note("done"));
    }

    @Test
    void theRefusalIsInPortugueseForAPortugueseCaller() {
        ConceptGatewayAccessDeniedException refused =
                assertThrows(ConceptGatewayAccessDeniedException.class, () -> edit("done", "second", ALICE_PT));
        assertTrue(refused.getMessage().contains("só um administrador"), refused.getMessage());
    }

    @Test
    void whoMayNotWriteTheRowIsNotToldItIsClosed() {
        ConceptGatewayAccessDeniedException refused =
                assertThrows(ConceptGatewayAccessDeniedException.class, () -> edit("done", "second", BOB));
        assertEquals("ROW_SCOPE_DENIED", refused.code());
    }

    @Test
    void anAdministratorAndThePlatformStillChangeAndDeleteIt() {
        assertDoesNotThrow(() -> edit("done", "by admin", ADMIN));
        assertEquals("by admin", note("done"));
        assertDoesNotThrow(() -> edit("done", "by platform", ExecutionContext.system(TENANT)));
        assertDoesNotThrow(() -> delete("done", ADMIN));
    }

    @Test
    void aWriteThatChangesNothingIsNotRefused() {
        assertDoesNotThrow(() -> edit("done", "first", ALICE));
    }
}
