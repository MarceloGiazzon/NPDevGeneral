package com.finalexec.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.finalexec.config.ModelHolder;
import com.finalexec.config.RuntimeConceptGatewaySemanticPolicies;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledConceptAccess;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledReferenceSemantics;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGatewaySemanticPolicy;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.PermissionEvaluator;
import com.npdev.kernel.ports.TenantIsolationPolicy;
import com.npdev.runtime.support.GeneratedCrudRuntimeSupport;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Label-only reference lookup ({@code GET /api/concepts/_labels}): whoever may read a source record sees ONLY the
 * display label of the record its reference points at -- through the REAL gateway (production semantic-policy bridge,
 * in-memory store) so tenant isolation, row-level {@code access.read} and {@code sensitive} field hiding are the
 * production ones; only the role gate ({@code GeneratedCrudRuntimeSupport.isCrudPermitted}) is a stub keyed on role.
 */
class ConceptLabelLookupTest {

    private static final String T1 = "t1";
    private static final String T2 = "t2";

    private InMemoryConceptStore store;
    private RuntimeContextService contextService;
    private MockMvc mvc;
    private DefaultConceptGateway gateway;

    @BeforeEach
    void setUp() {
        CompiledModel model = model();
        store = new InMemoryConceptStore(model);
        ConceptGatewaySemanticPolicy policy = RuntimeConceptGatewaySemanticPolicies.fromCompiledModel(model);
        gateway = new DefaultConceptGateway(store, PermissionEvaluator.allowAll(), TenantIsolationPolicy.STRICT_EQUALS,
                AuditLogStore.noop(), policy, com.npdev.kernel.concepts.ConceptGatewayTraceSink.noop());
        contextService = Mockito.mock(RuntimeContextService.class);
        GeneratedCrudRuntimeSupport crud = Mockito.mock(GeneratedCrudRuntimeSupport.class);
        // Role gate: CLERK may read Lot only -- never Warehouse, Vault, Customer, crm::Organization or identity::User.
        when(crud.isCrudPermitted(anyString(), anyString(), any())).thenReturn(false);
        when(crud.isCrudPermitted(eq("Lot"), eq("READ"), any())).thenAnswer(invocation -> {
            ExecutionContext ctx = invocation.getArgument(2);
            return ctx.roles().contains("CLERK");
        });
        // The same role gate for the page/export/batch routes: only a CLERK may touch Lot; every other concept is refused (403).
        Mockito.doAnswer(invocation -> {
            ExecutionContext ctx = invocation.getArgument(2);
            if (!"Lot".equals(invocation.getArgument(0)) || !ctx.roles().contains("CLERK")) {
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,
                        "forbidden: " + invocation.getArgument(0) + "." + invocation.getArgument(1));
            }
            return null;
        }).when(crud).checkCrudPermission(anyString(), anyString(), any());
        mvc = MockMvcBuilders.standaloneSetup(
                new ConceptQueryController(contextService, gateway, new ModelHolder(model), crud)).build();

        seed(T1, "Warehouse", "w1", Map.of("name", "Main", "code", "MAIN", "secret", "s3cr3t"));
        seed(T1, "Warehouse", "w2", Map.of("name", "Unreferenced", "code", "UNREF", "secret", "x"));
        seed(T1, "Warehouse", "w3", Map.of("name", "Bobs", "code", "BOB", "secret", "x"));
        seed(T2, "Warehouse", "w9", Map.of("name", "OtherTenant", "code", "OT", "secret", "x"));
        seed(T1, "Vault", "v1", Map.of("name", "Hidden vault"));
        seed(T1, "identity::User", "u1", Map.of("name", "Root"));
        seed(T1, "crm::Organization", "o1", Map.of("name", "Acme Corp"));
        seed(T1, "Customer", "c1", Map.of("code", "C-001", "orgId", "o1"));

        seed(T1, "Lot", "l1", lot("alice", Map.of("warehouseId", "w1", "whCode", "MAIN", "whNamed", "w1", "vaultId", "v1",
                "userId", "u1", "customerId", "c1")));
        seed(T1, "Lot", "l2", lot("bob", Map.of("warehouseId", "w3")));
        seed(T1, "Lot", "l3", lot("alice", Map.of("warehouseId", "w9")));
    }

    private void caller(String actor, String... roles) {
        when(contextService.currentContext(any())).thenReturn(ExecutionContext.of(T1, actor).withRoles(Set.of(roles)));
    }

    @Test
    void sourceReaderGetsOnlyTheTargetsLabelWithoutReadOnTheTarget() throws Exception {
        caller("alice", "CLERK");
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot.warehouseId").param("ids", "w1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.displayField").value("name"))
                .andExpect(jsonPath("$.displayFields[0]").value("name"))
                .andExpect(jsonPath("$.displayFields.length()").value(1))
                .andExpect(jsonPath("$.displayTemplate").value(""))
                .andExpect(jsonPath("$.targetIdField").value("id"))
                .andExpect(jsonPath("$.anchorField").value("id"))
                .andExpect(jsonPath("$.rows.w1.id").value("w1"))
                .andExpect(jsonPath("$.rows.w1.name").value("Main"))
                // searchFields / previewFields / pickerColumns name `secret` and `code`: never projected.
                .andExpect(jsonPath("$.rows.w1.secret").doesNotExist())
                .andExpect(jsonPath("$.rows.w1.code").doesNotExist());
        // The v1 alias serves the same literal route.
        mvc.perform(get("/api/v1/concepts/_labels").param("from", "Lot.warehouseId").param("ids", "w1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.w1.name").value("Main"));
    }

    /** The case the first version missed (found on the real pharmacy-chain app): a target whose access.read is a ROLE rule. */
    @Test
    void aTargetWhoseReadRuleKeepsTheRoleOutStillGivesItsLabelButNeverItsRecord() throws Exception {
        caller("alice", "CLERK");
        ExecutionContext clerk = ExecutionContext.of(T1, "alice").withRoles(Set.of("CLERK"));
        com.npdev.kernel.concepts.ConceptReadRequest request = new com.npdev.kernel.concepts.ConceptReadRequest("Warehouse", "w1", T1);
        org.junit.jupiter.api.Assertions.assertTrue(gateway.read(request, clerk).isEmpty(), "the strict read still hides the record");
        org.junit.jupiter.api.Assertions.assertTrue(gateway.readForLabel(request, clerk).isPresent(), "the label read does not apply the target's row rule");
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot.warehouseId").param("ids", "w1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.w1.name").value("Main"))
                .andExpect(jsonPath("$.rows.w1.secret").doesNotExist());
        // a manager of the TARGET owns no more of it through this route than the label
        caller("alice", "CLERK", "MANAGER");
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot.warehouseId").param("ids", "w1"))
                .andExpect(jsonPath("$.rows.w1.code").doesNotExist());
    }

    @Test
    void aRoleWithoutSourceReadGetsNothing() throws Exception {
        caller("alice", "VISITOR");
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot.warehouseId").param("ids", "w1"))
                .andExpect(status().isForbidden());
    }

    @Test
    void anIdNoVisibleSourceRowReferencesIsAbsent() throws Exception {
        caller("alice", "CLERK");
        // w2 exists in the caller's tenant but no Lot points at it; w3 is referenced only by bob's Lot, which
        // alice's row-level access.read hides; w9 is referenced by alice's Lot but lives in another tenant; zz is
        // nothing at all. All four are indistinguishable: simply absent.
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot.warehouseId").param("ids", "w1,w2,w3,w9,zz"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.length()").value(1))
                .andExpect(jsonPath("$.rows.w1.name").value("Main"));
    }

    @Test
    void theRowLevelOwnerSeesTheirOwnReference() throws Exception {
        caller("bob", "CLERK");
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot.warehouseId").param("ids", "w1,w3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.length()").value(1))
                .andExpect(jsonPath("$.rows.w3.name").value("Bobs"));
    }

    @Test
    void anotherTenantsTargetIsAbsentEvenWhenTheValueIsReferenced() throws Exception {
        caller("alice", "CLERK");
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot.warehouseId").param("ids", "w9"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.length()").value(0));
    }

    @Test
    void aSensitiveDisplayFieldGivesNoLabel() throws Exception {
        caller("alice", "CLERK");
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot.vaultId").param("ids", "v1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.length()").value(0));
    }

    @Test
    void aBuiltinTargetIsRefused() throws Exception {
        caller("alice", "CLERK");
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot.userId").param("ids", "u1"))
                .andExpect(status().isForbidden());
    }

    @Test
    void malformedRequestsAreRefused() throws Exception {
        caller("alice", "CLERK");
        String fiftyOne = IntStream.range(0, 51).mapToObj(i -> "id" + i).collect(Collectors.joining(","));
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot.warehouseId").param("ids", fiftyOne))
                .andExpect(status().isBadRequest());
        String fifty = IntStream.range(0, 50).mapToObj(i -> "id" + i).collect(Collectors.joining(","));
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot.warehouseId").param("ids", fifty))
                .andExpect(status().isOk());
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot.warehouseId"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot").param("ids", "w1"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot.code").param("ids", "w1"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/concepts/_labels").param("from", "Nope.warehouseId").param("ids", "w1"))
                .andExpect(status().isNotFound());
    }

    @Test
    void aSatelliteTargetCarriesItsBaseRecordsLabelOnly() throws Exception {
        caller("alice", "CLERK");
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot.customerId").param("ids", "c1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.c1.id").value("c1"))
                .andExpect(jsonPath("$.rows.c1.code").value("C-001"))
                .andExpect(jsonPath("$.rows.c1.__viaLabel").value("Acme Corp"))
                .andExpect(jsonPath("$.rows.c1.orgId").doesNotExist());
    }

    @Test
    void aDisplayTemplateProjectsExactlyItsPlaceholderFields() throws Exception {
        caller("alice", "CLERK");
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot.whNamed").param("ids", "w1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.displayTemplate").value("{{name}} ({{code}})"))
                .andExpect(jsonPath("$.displayFields[0]").value("name"))
                .andExpect(jsonPath("$.displayFields[1]").value("code"))
                .andExpect(jsonPath("$.rows.w1.name").value("Main"))
                .andExpect(jsonPath("$.rows.w1.code").value("MAIN"))
                .andExpect(jsonPath("$.rows.w1.secret").doesNotExist());
    }

    /** A business-key anchor (`via`) is enumerable and need not be unique, so it never gets a label from this route. */
    @Test
    void aViaReferenceGetsNoLabel() throws Exception {
        caller("alice", "CLERK");
        mvc.perform(get("/api/concepts/_labels").param("from", "Lot.whCode").param("ids", "MAIN,UNREF"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.anchorField").value("code"))
                .andExpect(jsonPath("$.rows.length()").value(0));
    }

    // --- the role gate of page / export.csv / batch (found live 2026-11-30: a plain app role listed identity::Credential) ---

    /**
     * The routes talk to the gateway directly and the gateway's evaluator is allow-all, so before the fix a role the CRUD
     * layer denies {@code Customer} still listed it (Customer declares no role-bearing {@code access.read}; Warehouse's
     * role rule would hide its rows and mask the gap). Now {@code checkCrudPermission} runs first.
     */
    @Test
    void pageRefusesARoleTheCrudLayerDenies() throws Exception {
        caller("alice", "CLERK");
        mvc.perform(get("/api/concepts/Customer/page")).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/concepts/Customer/page")).andExpect(status().isForbidden());
    }

    @Test
    void pageStillServesARoleTheCrudLayerPermits() throws Exception {
        caller("alice", "CLERK");
        mvc.perform(get("/api/concepts/Lot/page")).andExpect(status().isOk());
    }

    @Test
    void exportCsvIsRefusedBeforeAnyHeaderLeaves() throws Exception {
        caller("alice", "CLERK");
        mvc.perform(get("/api/concepts/Customer/export.csv"))
                .andExpect(status().isForbidden())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().doesNotExist("Content-Disposition"));
    }

    @Test
    void batchUpdateAndDeleteAreRefusedAndWriteNothing() throws Exception {
        caller("alice", "CLERK");
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/api/concepts/Customer/batch")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("[{\"id\":\"c1\",\"fields\":{\"code\":\"HACKED\"}}]"))
                .andExpect(status().isForbidden());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/concepts/Customer/batch").param("ids", "c1"))
                .andExpect(status().isForbidden());
        ConceptRecord untouched = store.findById(T1, "Customer", "c1").orElseThrow();
        org.junit.jupiter.api.Assertions.assertEquals("C-001", untouched.data().get("code"), "the refused batch must not have written or deleted");
    }

    /**
     * REG-336 write-then-label oracle through the gateway batch route: a CLERK who may write Lot but not read Warehouse
     * must not point a Lot at another warehouse (it would then read that warehouse's label from /_labels); a refusal is
     * a failed row worded exactly like a missing id, re-sending the stored pointer still updates, and a role the
     * Warehouse read rule lets in may change it. Real GeneratedCrudRuntimeSupport over the same gateway (only the role
     * gate is stubbed).
     */
    @Test
    void batchUpdateCannotPlantAPointerAtATargetTheWriterCannotRead() throws Exception {
        CompiledModel model = model();
        ConceptGatewaySemanticPolicy policy = RuntimeConceptGatewaySemanticPolicies.fromCompiledModel(model);
        com.npdev.kernel.KernelRunner kernelRunner = new com.npdev.kernel.KernelRunner(
                (com.npdev.kernel.ports.EventBus) event -> { },
                new com.npdev.kernel.ports.InvariantEngine() {
                    @Override
                    public List<String> evaluate(String entityName, Object payload) {
                        return List.of();
                    }
                });
        GeneratedCrudRuntimeSupport real = new GeneratedCrudRuntimeSupport(() -> model, kernelRunner, null, null, null, null)
                .withConceptGateway(gateway).withFieldDefaults(policy);
        GeneratedCrudRuntimeSupport crud = Mockito.spy(real);
        Mockito.doNothing().when(crud).checkCrudPermission(anyString(), anyString(), any());
        MockMvc batch = MockMvcBuilders.standaloneSetup(
                new ConceptQueryController(contextService, gateway, new ModelHolder(model), crud)).build();
        org.springframework.test.web.servlet.ResultActions planted;

        caller("bob", "CLERK");
        planted = batch.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/api/concepts/Lot/batch")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("[{\"id\":\"l2\",\"fields\":{\"warehouseId\":\"w1\"}},{\"id\":\"l2\",\"fields\":{\"warehouseId\":\"nope\"}}]"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.succeeded").value(0))
                .andExpect(jsonPath("$.results[0].status").value("failed"))
                .andExpect(jsonPath("$.results[1].status").value("failed"));
        String body = planted.andReturn().getResponse().getContentAsString();
        com.fasterxml.jackson.databind.JsonNode results = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body).get("results");
        org.junit.jupiter.api.Assertions.assertEquals(results.get(1).get("reason").asText(), results.get(0).get("reason").asText(),
                "an unreadable target and a missing one must be refused in the same words");
        org.junit.jupiter.api.Assertions.assertEquals("w3", store.findById(T1, "Lot", "l2").orElseThrow().data().get("warehouseId"));

        batch.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/api/concepts/Lot/batch")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("[{\"id\":\"l2\",\"fields\":{\"code\":\"L2-EDITED\",\"warehouseId\":\"w3\"}}]"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].status").value("updated"));
        org.junit.jupiter.api.Assertions.assertEquals("L2-EDITED", store.findById(T1, "Lot", "l2").orElseThrow().data().get("code"));

        caller("bob", "CLERK", "MANAGER");
        batch.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/api/concepts/Lot/batch")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("[{\"id\":\"l2\",\"fields\":{\"warehouseId\":\"w1\"}}]"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].status").value("updated"));
        org.junit.jupiter.api.Assertions.assertEquals("w1", store.findById(T1, "Lot", "l2").orElseThrow().data().get("warehouseId"));
    }

    @Test
    void aMissingGateBeanFailsClosed() throws Exception {
        caller("alice", "CLERK");
        MockMvc ungated = MockMvcBuilders.standaloneSetup(
                new ConceptQueryController(contextService, gateway, new ModelHolder(model()), null)).build();
        ungated.perform(get("/api/concepts/Lot/page")).andExpect(status().isServiceUnavailable());
    }

    @Test
    void noSignedInContextIsUnauthorized() throws Exception {
        when(contextService.currentContext(any())).thenReturn(null);
        mvc.perform(get("/api/concepts/Lot/page")).andExpect(status().isUnauthorized());
    }

    // --- model ---------------------------------------------------------------------------------------------------

    private void seed(String tenant, String concept, String id, Map<String, Object> data) {
        Map<String, Object> row = new LinkedHashMap<>(data);
        row.put("id", id);
        store.save(new ConceptRecord(concept, id, tenant, row));
    }

    private static Map<String, Object> lot(String owner, Map<String, Object> refs) {
        Map<String, Object> row = new LinkedHashMap<>(refs);
        row.put("ownerId", owner);
        return row;
    }

    private static CompiledModel model() {
        // The real packs keep a role out of a concept with a ROLE expression in access.read (not an owner column): the
        // strict read and list answer "not found" to a CLERK, and the label route must serve the label all the same.
        CompiledConcept warehouse = concept("Warehouse", "warehouses",
                new CompiledConceptAccess("$user.roles.contains('MANAGER')", null), null,
                id(), text("name"), text("code"), sensitive("secret"));
        CompiledConcept vault = concept("Vault", "vaults", null, null, id(), sensitive("name"));
        CompiledConcept user = concept("identity::User", "identity_users", null, null, id(), text("name"));
        CompiledConcept org = concept("crm::Organization", "crm_organizations", null, null, id(), text("name"));
        CompiledConcept customer = concept("Customer", "customers", null, "crm::Organization",
                id(), text("code"), reference("orgId", "crm::Organization", null, null, null));
        CompiledConcept lot = concept("Lot", "lots", new CompiledConceptAccess("ownerId == $user.id", null), null,
                id(),
                text("code"),
                text("ownerId"),
                reference("warehouseId", "Warehouse", "name", null, null),
                reference("whCode", "Warehouse", null, "{{name}} ({{code}})", "code"),
                reference("whNamed", "Warehouse", null, "{{name}} ({{code}})", null),
                reference("vaultId", "Vault", "name", null, null),
                reference("userId", "identity::User", null, null, null),
                reference("customerId", "Customer", null, null, null));
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        for (CompiledConcept c : List.of(warehouse, vault, user, org, customer, lot)) {
            concepts.put(c.getName(), c);
        }
        return new CompiledModel("label.lookup", "3.0.0", "1.0.0", concepts);
    }

    private static CompiledConcept concept(String name, String table, CompiledConceptAccess access, String satelliteOf,
                                           CompiledField... fields) {
        return new CompiledConcept(name, name.replace("::", "_"), table, List.of(fields), List.of(), List.of(),
                null, null, null, null, List.of(), access, null, satelliteOf);
    }

    private static CompiledField id() {
        return new CompiledField("id", "string", "String", true, true, false);
    }

    private static CompiledField text(String name) {
        return new CompiledField(name, "string", "String", false, false, false);
    }

    private static CompiledField sensitive(String name) {
        return new CompiledField(name, "string", "String", false, false, false, List.of(), null, null, null, null,
                List.of(), null, null, null, null, true, null, null, null);
    }

    private static CompiledField reference(String name, String target, String displayField, String template, String via) {
        CompiledReferenceSemantics semantics = new CompiledReferenceSemantics(target, false, displayField,
                List.of("code", "secret"), List.of("secret"), null, template, List.of("secret"), null, null, via, null);
        return new CompiledField(name, "reference", "String", false, false, false, List.of(), target, semantics,
                null, null, List.of());
    }
}
