package com.npdev.runtime.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptGatewaySemanticException;
import com.npdev.kernel.concepts.ConceptWriteRequest;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.ConceptStore;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * B35: {@code conflicts([nurseId, pharmacistId], ...)} -- the same person must not be a nurse in one visit and a
 * pharmacist in another at the same time.
 */
class ConflictsAcrossResourcesTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"visits.test","version":"1.0","concepts":[
              {"name":"Visit","fields":[
                {"name":"id","type":"uuid","id":true,"required":true},
                {"name":"nurseId","type":"string"},
                {"name":"pharmacistId","type":"string"},
                {"name":"startsAt","type":"datetime","required":true},
                {"name":"minutes","type":"int","required":true}],
               "invariants":[{"name":"NoDoubleBooking",
                 "expr":"!conflicts([nurseId, pharmacistId], startsAt, minutes, id)"}]}]}""";

    private static final String TENANT = "t1";

    private final CompiledModel model = model();
    private final InMemoryConceptStore rows = new InMemoryConceptStore();
    private final ConceptGateway gateway = gateway(rows);

    @Test
    void aValueTakenInOneFieldIsTakenInEveryField() {
        save(TENANT, "ana", null, "2030-01-07T10:00:00Z");

        refused(() -> save(TENANT, null, "ana", "2030-01-07T10:30:00Z"));
        refused(() -> save(TENANT, "ana", "bia", "2030-01-07T10:30:00Z"));
        refused(() -> save(TENANT, "cris", "ANA", "2030-01-07T09:30:00Z"));
        assertDoesNotThrow(() -> save(TENANT, null, "ana", "2030-01-07T11:00:00Z"), "starts when the other ends");
        assertDoesNotThrow(() -> save(TENANT, "bia", "cris", "2030-01-07T10:00:00Z"), "other people");
        assertDoesNotThrow(() -> save("t2", "ana", "ana", "2030-01-07T10:00:00Z"), "another tenant's calendar");
    }

    @Test
    void emptyResourceValuesAreNotAResource() {
        save(TENANT, null, "", "2030-01-07T10:00:00Z");

        assertDoesNotThrow(() -> save(TENANT, null, "", "2030-01-07T10:00:00Z"));
        assertDoesNotThrow(() -> save(TENANT, "", null, "2030-01-07T10:00:00Z"));
    }

    @Test
    void aRowDoesNotCollideWithItself() {
        String id = save(TENANT, "ana", "ana", "2030-01-07T10:00:00Z");

        assertDoesNotThrow(() -> write(TENANT, id, "ana", "bia", "2030-01-07T10:15:00Z"));
    }

    @Test
    void theRefusalNamesTheFieldOfThisRowThatHoldsTheTakenValue() {
        save(TENANT, "ana", null, "2030-01-07T10:00:00Z");

        ConceptGatewaySemanticException refusal = assertThrows(ConceptGatewaySemanticException.class,
                () -> save(TENANT, "bia", "ana", "2030-01-07T10:00:00Z"));
        assertEquals("Already booked at this time. Check: Pharmacist Id.", refusal.getMessage());
    }

    @Test
    void twoWritesAtOnceCannotPutOnePersonInBothColumns() throws Exception {
        // Each writer's overlap search waits for the other's, so without the serialization both find nothing.
        CyclicBarrier bothSearched = new CyclicBarrier(2);
        ConceptGateway racing = gateway(searchingTogether(rows, bothSearched));
        List<CompletableFuture<Boolean>> writers = new ArrayList<>();
        for (String[] who : new String[][] {{"ana", null}, {null, "ana"}}) {
            writers.add(CompletableFuture.supplyAsync(() -> {
                try {
                    racing.save(request(TENANT, UUID.randomUUID().toString(), who[0], who[1], "2030-01-07T10:00:00Z"),
                            ExecutionContext.of(TENANT, "writer"));
                    return true;
                } catch (ConceptGatewaySemanticException taken) {
                    return false;
                }
            }));
        }

        long saved = 0;
        for (CompletableFuture<Boolean> writer : writers) {
            saved += writer.get(30, TimeUnit.SECONDS) ? 1 : 0;
        }
        assertEquals(1, saved);
        assertEquals(1, rows.findAll(TENANT, "Visit").size());
    }

    private static void refused(Runnable write) {
        assertThrows(ConceptGatewaySemanticException.class, write::run);
    }

    private String save(String tenant, String nurse, String pharmacist, String startsAt) {
        return write(tenant, UUID.randomUUID().toString(), nurse, pharmacist, startsAt);
    }

    private String write(String tenant, String id, String nurse, String pharmacist, String startsAt) {
        gateway.save(request(tenant, id, nurse, pharmacist, startsAt), ExecutionContext.of(tenant, "writer"));
        return id;
    }

    private static ConceptWriteRequest request(String tenant, String id, String nurse, String pharmacist,
                                               String startsAt) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("nurseId", nurse);
        data.put("pharmacistId", pharmacist);
        data.put("startsAt", startsAt);
        data.put("minutes", 60);
        return new ConceptWriteRequest("Visit", id, tenant, data);
    }

    private ConceptGateway gateway(ConceptStore store) {
        return DefaultConceptGateway.governedBy(store, model).withInvariantEngine(new ReloadableInvariantEngine(
                model, (tenant, concept) -> CelInvariantEngine.Lookups.fromConceptStore(store, tenant, concept)));
    }

    /** {@code store}, whose every query waits (briefly) until another thread has queried too. */
    private static ConceptStore searchingTogether(ConceptStore store, CyclicBarrier together) {
        return (ConceptStore) Proxy.newProxyInstance(
                ConceptStore.class.getClassLoader(), new Class<?>[]{ConceptStore.class}, (proxy, method, args) -> {
                    try {
                        Object result = method.invoke(store, args);
                        if ("query".equals(method.getName())) {
                            try {
                                together.await(1, TimeUnit.SECONDS);
                            } catch (Exception alone) {
                                // The other writer is waiting its turn: go on by itself.
                            }
                        }
                        return result;
                    } catch (InvocationTargetException failed) {
                        throw failed.getCause();
                    }
                });
    }

    private static CompiledModel model() {
        try {
            return new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        } catch (Exception broken) {
            throw new IllegalStateException(broken);
        }
    }
}
