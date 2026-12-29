package com.npdev.runtime.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptListRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.InvariantEngine;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** B35: conflicts() on the store-backed REST path judges against rows the caller is not allowed to read. */
class ConflictLookupSeesEveryRowTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"visits.test","version":"1.0","concepts":[
              {"name":"Booking","access":{"read":"owner == $user.id","write":"true"},"fields":[
                {"name":"id","type":"uuid","id":true,"required":true},
                {"name":"owner","type":"string"},
                {"name":"room","type":"string"},
                {"name":"startsAt","type":"datetime"},
                {"name":"minutes","type":"int"}]}]}""";

    @Test
    void aBookingTheCallerMayNotReadStillTakesTheSlot() throws Exception {
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        InMemoryConceptStore store = new InMemoryConceptStore();
        String id = UUID.randomUUID().toString();
        store.save(new ConceptRecord("Booking", id, "default", Map.of("id", id, "owner", "someone-else",
                "room", "A1", "startsAt", "2030-01-07T10:00:00Z", "minutes", 60)));
        ConceptGateway gateway = DefaultConceptGateway.governedBy(store, model);
        assertTrue(gateway.list(new ConceptListRequest("Booking", "default"), ExecutionContext.of("default", "caller"))
                .isEmpty(), "the caller cannot see the row");

        GeneratedCrudRuntimeSupport support = new GeneratedCrudRuntimeSupport(() -> model, kernelRunner(), null)
                .withConceptGateway(gateway)
                .withRuleRows(store)
                .withInMemoryStorage(true);
        CrudReferenceLookupSupport lookups = new CrudReferenceLookupSupport(support, null);
        lookups.setConceptGateway(gateway);

        assertTrue(lookups.resourceHasConflict(
                "Booking", "room", "a1", "startsAt", "2030-01-07T10:30:00Z", "minutes", 60, null, Map.of()));
        assertFalse(lookups.resourceHasConflict(
                "Booking", "room", "A1", "startsAt", "2030-01-07T11:00:00Z", "minutes", 60, null, Map.of()));
        assertTrue(lookups.scopeExists("Booking", "room", "A1"));
    }

    private static KernelRunner kernelRunner() {
        return new KernelRunner((EventBus) event -> {
        }, new InvariantEngine() {
            @Override
            public List<String> evaluate(String entityName, Object payload) {
                return List.of();
            }
        });
    }
}
