package com.finalexec.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.finalexec.auth.IdentityRowGuardConceptGateway;
import com.finalexec.config.ModelHolder;
import com.finalexec.config.RuntimeConceptGatewaySemanticPolicies;
import com.npdev.adapters.audit.inproc.InProcAuditLogStore;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException;
import com.npdev.kernel.concepts.ConceptGatewaySemanticPolicy;
import com.npdev.kernel.concepts.ConceptReadRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptWriteRequest;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.AuditQuery;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.InvariantEngine;
import com.npdev.kernel.ports.PermissionEvaluator;
import com.npdev.kernel.ports.TenantIsolationPolicy;
import com.npdev.runtime.support.GeneratedCrudRuntimeSupport;
import java.util.Arrays;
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
 * REG-389 and its neighbour: the generic record surface knows neither the last-administrator rule nor the role
 * audit of the Users screen, so a tenant administrator may not change identity rows through it, and nobody but the
 * platform may read or write the platform's secret records (password hashes, sessions) through it. The role gate is
 * stubbed open here (an administrator holds every generated permission), so what refuses is the gateway guard.
 */
class IdentityRowGuardTest {

    private static final String T1 = "t1";
    private static final String USER_ROLE = "identity::UserRole";
    private static final String CREDENTIAL = "identity::Credential";

    private final CompiledModel model = model();
    private InMemoryConceptStore store;
    private InProcAuditLogStore auditLogStore;
    private RuntimeContextService contextService;
    private GeneratedCrudRuntimeSupport crud;

    @BeforeEach
    void setUp() {
        store = new InMemoryConceptStore(model);
        auditLogStore = new InProcAuditLogStore();
        contextService = Mockito.mock(RuntimeContextService.class);
        store.save(new ConceptRecord(USER_ROLE, "r1", T1, Map.of("id", "r1", "roleId", "admin-role")));
        store.save(new ConceptRecord(CREDENTIAL, "c1", T1, Map.of("id", "c1", "passwordHash", "stored-hash")));
        store.save(new ConceptRecord("Invoice", "i1", T1, Map.of("id", "i1", "note", "old")));
    }

    private IdentityRowGuardConceptGateway guard(boolean signInOn) {
        ConceptGatewaySemanticPolicy policy = RuntimeConceptGatewaySemanticPolicies.fromCompiledModel(model);
        DefaultConceptGateway gateway = new DefaultConceptGateway(store, PermissionEvaluator.allowAll(),
                TenantIsolationPolicy.STRICT_EQUALS, AuditLogStore.noop(), policy,
                com.npdev.kernel.concepts.ConceptGatewayTraceSink.noop());
        return new IdentityRowGuardConceptGateway(gateway, () -> model, auditLogStore, signInOn);
    }

    private MockMvc api(boolean signInOn, String... roles) {
        ConceptGateway gateway = guard(signInOn);
        ConceptGatewaySemanticPolicy policy = RuntimeConceptGatewaySemanticPolicies.fromCompiledModel(model);
        KernelRunner kernelRunner = new KernelRunner((EventBus) event -> { }, new InvariantEngine() {
            @Override
            public List<String> evaluate(String entityName, Object payload) {
                return List.of();
            }
        });
        crud = Mockito.spy(new GeneratedCrudRuntimeSupport(() -> model, kernelRunner, null, null, null, null)
                .withConceptGateway(gateway).withFieldDefaults(policy));
        Mockito.doNothing().when(crud).checkCrudPermission(anyString(), anyString(), any());
        when(contextService.currentContext(any()))
                .thenReturn(ExecutionContext.of(T1, "alice").withRoles(Set.of(roles)));
        return MockMvcBuilders.standaloneSetup(new ConceptQueryController(contextService, gateway,
                        new ModelHolder(model), crud))
                .setControllerAdvice(new ConceptAccessDeniedAdvice())
                .build();
    }

    private Object stored(String concept, String id, String field) {
        return store.findById(T1, concept, id).orElseThrow().data().get(field);
    }

    @Test
    void aTenantAdminCannotChangeOrDeleteIdentityRowsThroughTheRecordApi() throws Exception {
        MockMvc api = api(true, "ADMIN");

        api.perform(patch("/api/concepts/{concept}/batch", USER_ROLE).contentType(MediaType.APPLICATION_JSON)
                        .content("[{\"id\":\"r1\",\"fields\":{\"roleId\":\"another-role\"}}]"))
                .andExpect(jsonPath("$.succeeded").value(0))
                .andExpect(jsonPath("$.results[0].status").value("failed"));
        api.perform(delete("/api/concepts/{concept}/batch", USER_ROLE).param("ids", "r1"))
                .andExpect(jsonPath("$.succeeded").value(0));

        assertEquals("admin-role", stored(USER_ROLE, "r1", "roleId"));
        assertEquals(2, auditLogStore.search(AuditQuery.emptyForTenant(T1)).stream()
                .filter(record -> "identity_row.write".equals(record.action()) && "DENY".equals(record.outcome()))
                .count(), "both refusals are audited");
    }

    /** The generated create, update, delete and restore all ask the gateway before they touch the store. */
    @Test
    void everyWayTheGeneratedCrudWritesIsRefused() {
        IdentityRowGuardConceptGateway gateway = guard(true);
        ExecutionContext admin = ExecutionContext.of(T1, "alice").withRoles(Set.of("ADMIN"));
        ConceptReadRequest row = new ConceptReadRequest(USER_ROLE, "r1", T1);
        ConceptWriteRequest write = new ConceptWriteRequest(" IDENTITY::userrole ", "r1", T1, Map.of("id", "r1"),
                null, false);

        for (Runnable attempt : List.<Runnable>of(
                () -> gateway.save(write, admin),
                () -> gateway.authorizeCreate(write, admin),
                () -> gateway.authorizeWrite(row, admin),
                () -> gateway.authorizeFlowWrite(USER_ROLE, "r1", Map.of("id", "r1"), true, admin),
                () -> gateway.delete(row, admin),
                () -> gateway.restore(row, admin))) {
            ConceptGatewayAccessDeniedException refused =
                    assertThrows(ConceptGatewayAccessDeniedException.class, attempt::run);
            assertEquals(IdentityRowGuardConceptGateway.MANAGED_CODE, refused.code());
        }
        assertEquals("admin-role", stored(USER_ROLE, "r1", "roleId"));
    }

    @Test
    void passwordHashesAreNotReadableOrWritableByATenantAdmin() throws Exception {
        for (boolean signInOn : new boolean[] {true, false}) {
            MockMvc api = api(signInOn, "ADMIN");

            api.perform(get("/api/concepts/{concept}/page", CREDENTIAL)).andExpect(status().isForbidden());
            api.perform(get("/api/concepts/{concept}/export.csv", CREDENTIAL)).andExpect(status().isForbidden());
            api.perform(patch("/api/concepts/{concept}/batch", CREDENTIAL).contentType(MediaType.APPLICATION_JSON)
                            .content("[{\"id\":\"c1\",\"fields\":{\"passwordHash\":\"chosen\"}}]"))
                    .andExpect(jsonPath("$.succeeded").value(0));
            api.perform(delete("/api/concepts/{concept}/batch", CREDENTIAL).param("ids", "c1"))
                    .andExpect(jsonPath("$.succeeded").value(0));
        }
        assertEquals("stored-hash", stored(CREDENTIAL, "c1", "passwordHash"));
    }

    @Test
    void thePlatformOperatorAndOrdinaryRecordsAreNotAffected() throws Exception {
        api(true, "ADMIN").perform(patch("/api/concepts/Invoice/batch").contentType(MediaType.APPLICATION_JSON)
                        .content("[{\"id\":\"i1\",\"fields\":{\"note\":\"edited\"}}]"))
                .andExpect(jsonPath("$.succeeded").value(1));
        api(true, "SUPERUSER").perform(patch("/api/concepts/{concept}/batch", USER_ROLE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[{\"id\":\"r1\",\"fields\":{\"roleId\":\"another-role\"}}]"))
                .andExpect(jsonPath("$.succeeded").value(1));
        api(true, "SUPERUSER").perform(get("/api/concepts/{concept}/page", CREDENTIAL)).andExpect(status().isOk());

        assertEquals("edited", stored("Invoice", "i1", "note"));
        assertEquals("another-role", stored(USER_ROLE, "r1", "roleId"));
    }

    /** Without sign-in there is no Users screen: the record API stays the way such an app keeps its people. */
    @Test
    void withoutSignInIdentityRowsStayEditable() throws Exception {
        api(false, "ADMIN").perform(patch("/api/concepts/{concept}/batch", USER_ROLE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[{\"id\":\"r1\",\"fields\":{\"roleId\":\"another-role\"}}]"))
                .andExpect(jsonPath("$.succeeded").value(1));
    }

    /** The screen asks before it draws Delete; an answer it could never act on would offer a button that only fails. */
    @Test
    void theDeleteHintSaysNoForARowThatCannotBeDeletedHere() {
        ExecutionContext admin = ExecutionContext.of(T1, "alice").withRoles(Set.of("ADMIN"));
        ExecutionContext operator = ExecutionContext.of(T1, "root").withRoles(Set.of("SUPERUSER"));
        ConceptReadRequest row = new ConceptReadRequest(USER_ROLE, "r1", T1);

        assertFalse(guard(true).canDelete(row, admin));
        assertTrue(guard(true).canDelete(row, operator));
        assertTrue(guard(false).canDelete(row, admin));
    }

    /** A method the guard does not declare would fall to the interface default and slip past it. */
    @Test
    void theGuardDeclaresEveryGatewayMethod() {
        List<String> missing = Arrays.stream(ConceptGateway.class.getDeclaredMethods())
                .filter(method -> !method.isSynthetic())
                .filter(method -> {
                    try {
                        IdentityRowGuardConceptGateway.class.getDeclaredMethod(
                                method.getName(), method.getParameterTypes());
                        return false;
                    } catch (NoSuchMethodException absent) {
                        return true;
                    }
                })
                .map(java.lang.reflect.Method::getName)
                .toList();
        assertTrue(missing.isEmpty(), "not guarded or delegated: " + missing);
    }

    private static CompiledModel model() {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put(USER_ROLE, concept(USER_ROLE, "user_roles", "roleId", false));
        concepts.put(CREDENTIAL, concept(CREDENTIAL, "credentials", "passwordHash", true));
        concepts.put("Invoice", concept("Invoice", "invoices", "note", false));
        return new CompiledModel("demo", "1.0.0", "v1", concepts);
    }

    private static CompiledConcept concept(String name, String table, String field, boolean system) {
        return new CompiledConcept(name, name, table,
                List.of(new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField(field, "string", "String", false, false, false)),
                List.of(), List.of(), null, null, null, null, List.of(), null, null, null, null,
                false, false, null, List.of(), List.of(), null, system);
    }
}
