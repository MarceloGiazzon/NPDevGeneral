package com.finalexec.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.finalexec.config.ModelHolder;
import com.finalexec.config.RuntimeConceptGatewaySemanticPolicies;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledRollup;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.concepts.ConceptGatewaySemanticPolicy;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.InvariantEngine;
import com.npdev.kernel.ports.PermissionEvaluator;
import com.npdev.kernel.ports.TenantIsolationPolicy;
import com.npdev.runtime.support.GeneratedCrudRuntimeSupport;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * REG-371, the batch route: {@code PATCH /api/concepts/{concept}/batch} merged the client's {@code fields} over the stored
 * row and saved through the gateway, so a client's value for a {@code rollups[]} target (a stale {@code lineCount} it was
 * once answered, or a forged one) reached the gateway's invariant and lifecycle rules as if it were the truth. The platform
 * keeps a rollup; the stored value goes back into the merge, and every other field of the same op still updates. The store
 * here is the plain in-memory one (no RollupConceptStoreDecorator), so what it holds after the batch is exactly what the
 * gateway was asked to save.
 */
class ConceptBatchRollupTargetTest {

    private static final String T1 = "t1";

    private InMemoryConceptStore store;
    private RuntimeContextService contextService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        CompiledModel model = model();
        store = new InMemoryConceptStore(model);
        ConceptGatewaySemanticPolicy policy = RuntimeConceptGatewaySemanticPolicies.fromCompiledModel(model);
        DefaultConceptGateway gateway = new DefaultConceptGateway(store, PermissionEvaluator.allowAll(),
                TenantIsolationPolicy.STRICT_EQUALS, AuditLogStore.noop(), policy,
                com.npdev.kernel.concepts.ConceptGatewayTraceSink.noop());
        contextService = Mockito.mock(RuntimeContextService.class);
        KernelRunner kernelRunner = new KernelRunner((EventBus) event -> { }, new InvariantEngine() {
            @Override
            public List<String> evaluate(String entityName, Object payload) {
                return List.of();
            }
        });
        GeneratedCrudRuntimeSupport crud = Mockito.spy(
                new GeneratedCrudRuntimeSupport(() -> model, kernelRunner, null, null, null, null)
                        .withConceptGateway(gateway).withFieldDefaults(policy));
        Mockito.doNothing().when(crud).checkCrudPermission(anyString(), anyString(), any());
        mvc = MockMvcBuilders.standaloneSetup(
                new ConceptQueryController(contextService, gateway, new ModelHolder(model), crud)).build();
        when(contextService.currentContext(any())).thenReturn(ExecutionContext.of(T1, "alice").withRoles(Set.of("CLERK")));

        store.save(new ConceptRecord("Invoice", "i1", T1, Map.of("id", "i1", "note", "old", "lineCount", 2)));
        store.save(new ConceptRecord("Invoice", "i2", T1, Map.of("id", "i2", "note", "old")));
    }

    private void batch(String body) throws Exception {
        mvc.perform(patch("/api/concepts/Invoice/batch").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].status").value("updated"));
    }

    @Test
    void aClientsRollupValueDoesNotReplaceTheStoredOneButTheOtherFieldsStillUpdate() throws Exception {
        batch("[{\"id\":\"i1\",\"fields\":{\"note\":\"edited\",\"lineCount\":99}}]");
        Map<String, Object> saved = store.findById(T1, "Invoice", "i1").orElseThrow().data();
        assertEquals("edited", saved.get("note"), "an ordinary field of the same op still takes the client's value");
        assertEquals(2, ((Number) saved.get("lineCount")).intValue(), "the stored rollup value is what the gateway saw");
    }

    @Test
    void aRollupValueForARowThatHasNoneYetIsNotPlanted() throws Exception {
        batch("[{\"id\":\"i2\",\"fields\":{\"note\":\"edited\",\"lineCount\":5}}]");
        Map<String, Object> saved = store.findById(T1, "Invoice", "i2").orElseThrow().data();
        assertEquals("edited", saved.get("note"));
        assertFalse(saved.containsKey("lineCount"), "no stored value, so none is written from the client");
    }

    private static CompiledModel model() {
        CompiledConcept invoice = new CompiledConcept("Invoice", "Invoice", "invoices",
                List.of(new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("note", "string", "String", false, false, false),
                        new CompiledField("lineCount", "integer", "Integer", false, false, false)),
                List.of(), List.of(), null, null, null, null, List.of(), null, null, null, null,
                false, false, null, List.of(new CompiledRollup("lineCount", "Line", "invoice", "count", null)));
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put(invoice.getName(), invoice);
        return new CompiledModel("demo", "1.0.0", "v1", concepts);
    }
}
