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
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException;
import com.npdev.kernel.concepts.ConceptGatewaySemanticPolicy;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptWriteRequest;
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
 * REG-366: {@code GET /api/concepts/_can} -- which rows the caller could update and delete right now, so a screen can
 * hide an Edit or Delete the server would refuse. Through the REAL gateway (production semantic-policy bridge, in-memory
 * store), so the answer is the row rule's own; only the role gate is a stub. The route is a hint: it never writes, never
 * discloses a row the caller cannot read, and leaves an unjudgeable id out so the screen keeps its button.
 */
class ConceptDeleteHintTest {

    private static final String T1 = "t1";
    private static final String DELETE_RULE = "ownerId == $user.id && status != 'POSTED'";

    private InMemoryConceptStore store;
    private DefaultConceptGateway gateway;
    private RuntimeContextService contextService;
    private GeneratedCrudRuntimeSupport crud;
    private ModelHolder modelHolder;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        CompiledModel model = model();
        store = new InMemoryConceptStore(model);
        ConceptGatewaySemanticPolicy policy = RuntimeConceptGatewaySemanticPolicies.fromCompiledModel(model);
        gateway = new DefaultConceptGateway(store, PermissionEvaluator.allowAll(),
                TenantIsolationPolicy.STRICT_EQUALS, AuditLogStore.noop(), policy,
                com.npdev.kernel.concepts.ConceptGatewayTraceSink.noop());
        contextService = Mockito.mock(RuntimeContextService.class);
        crud = Mockito.mock(GeneratedCrudRuntimeSupport.class);
        // Role gate: a CLERK may read Slot; nobody may read Vault.
        when(crud.isCrudPermitted(anyString(), anyString(), any())).thenReturn(false);
        when(crud.isCrudPermitted(eq("Slot"), eq("READ"), any())).thenAnswer(invocation -> {
            ExecutionContext ctx = invocation.getArgument(2);
            return ctx.roles().contains("CLERK");
        });
        modelHolder = new ModelHolder(model);
        mvc = MockMvcBuilders.standaloneSetup(new ConceptQueryController(contextService, gateway, modelHolder, crud)).build();

        seed("Slot", "posted", "alice", "POSTED");
        seed("Slot", "draft", "alice", "DRAFT");
        seed("Slot", "bobs", "bob", "DRAFT");
        seed("Vault", "v1", "alice", "DRAFT");
    }

    private static CompiledModel model() {
        List<CompiledField> fields = List.of(
                new CompiledField("id", "string", "String", true, true, false),
                new CompiledField("ownerId", "string", "String", false, true, false),
                new CompiledField("status", "string", "String", false, true, false));
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put("Slot", new CompiledConcept("Slot", "Slot", "slots", fields, List.of(), List.of(), null, null, null, null,
                List.of(), new CompiledConceptAccess(null, "ownerId == $user.id", DELETE_RULE, null), null, null, null, false));
        concepts.put("Vault", new CompiledConcept("Vault", "Vault", "vaults", fields));
        return new CompiledModel("hint", "1.0.0", "1.0.0", concepts);
    }

    private void seed(String concept, String id, String owner, String status) {
        store.save(new ConceptRecord(concept, id, T1, Map.of("ownerId", owner, "status", status)));
    }

    private void caller(String actor, String... roles) {
        when(contextService.currentContext(any())).thenReturn(ExecutionContext.of(T1, actor).withRoles(Set.of(roles)));
    }

    @Test
    void theOwnerSeesNoForAPostedRowAndYesForADraftOne() throws Exception {
        caller("alice", "CLERK");
        mvc.perform(get("/api/concepts/_can").param("concept", "Slot").param("ids", "posted,draft"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.concept").value("Slot"))
                .andExpect(jsonPath("$.delete.posted").value(false))
                .andExpect(jsonPath("$.delete.draft").value(true));
        // The v1 alias serves the same literal route, and a repeated `ids` parameter is accepted.
        mvc.perform(get("/api/v1/concepts/_can").param("concept", "Slot").param("ids", "posted").param("ids", "draft"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delete.posted").value(false))
                .andExpect(jsonPath("$.delete.draft").value(true));
    }

    @Test
    void aRowOfSomeoneElseAndAMissingIdAnswerNo() throws Exception {
        caller("alice", "CLERK");
        mvc.perform(get("/api/concepts/_can").param("concept", "Slot").param("ids", "bobs,nope,not-a-uuid"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delete.bobs").value(false))
                .andExpect(jsonPath("$.delete.nope").value(false))
                .andExpect(jsonPath("$.delete['not-a-uuid']").value(false));
    }

    @Test
    void updateIsAnsweredPerRowByTheRoleAndTheWriteRuleTheSaveEnforces() throws Exception {
        caller("alice", "CLERK");
        when(crud.isCrudPermitted(eq("Slot"), eq("UPDATE"), any())).thenReturn(true);
        mvc.perform(get("/api/concepts/_can").param("concept", "Slot").param("ids", "draft,posted,bobs,nope"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.update.draft").value(true))
                .andExpect(jsonPath("$.update.posted").value(true)) // access.write is by owner; only delete minds POSTED
                .andExpect(jsonPath("$.delete.posted").value(false))
                .andExpect(jsonPath("$.update.bobs").value(false))
                .andExpect(jsonPath("$.update.nope").value(false));

        // The same rows, saved for real: the refused one is refused, even when the new values name the caller as owner.
        ExecutionContext alice = ExecutionContext.of(T1, "alice").withRoles(Set.of("CLERK"));
        gateway.save(new ConceptWriteRequest("Slot", "draft", T1,
                Map.of("id", "draft", "ownerId", "alice", "status", "DRAFT")), alice);
        org.junit.jupiter.api.Assertions.assertThrows(ConceptGatewayAccessDeniedException.class,
                () -> gateway.save(new ConceptWriteRequest("Slot", "bobs", T1,
                        Map.of("id", "bobs", "ownerId", "alice", "status", "DRAFT")), alice));

        // A role that may not UPDATE the concept is offered no update on any row.
        when(crud.isCrudPermitted(eq("Slot"), eq("UPDATE"), any())).thenReturn(false);
        mvc.perform(get("/api/concepts/_can").param("concept", "Slot").param("ids", "draft"))
                .andExpect(jsonPath("$.update.draft").value(false))
                .andExpect(jsonPath("$.delete.draft").value(true));
    }

    @Test
    void askingNeverDeletesAnything() throws Exception {
        caller("alice", "CLERK");
        mvc.perform(get("/api/concepts/_can").param("concept", "Slot").param("ids", "draft")).andExpect(status().isOk());
        org.junit.jupiter.api.Assertions.assertTrue(store.findById(T1, "Slot", "draft").isPresent(), "a hint must not delete");
    }

    @Test
    void aCallerWithoutReadOnTheConceptIsRefused() throws Exception {
        caller("alice", "VISITOR");
        mvc.perform(get("/api/concepts/_can").param("concept", "Slot").param("ids", "draft"))
                .andExpect(status().isForbidden());
        caller("alice", "CLERK");
        mvc.perform(get("/api/concepts/_can").param("concept", "Vault").param("ids", "v1"))
                .andExpect(status().isForbidden());
    }

    @Test
    void anUnauthenticatedCallerIsRefused() throws Exception {
        when(contextService.currentContext(any())).thenReturn(null);
        mvc.perform(get("/api/concepts/_can").param("concept", "Slot").param("ids", "draft"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void badInputIsA400OrA404() throws Exception {
        caller("alice", "CLERK");
        mvc.perform(get("/api/concepts/_can").param("concept", "Slot")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/concepts/_can").param("concept", "Slot").param("ids", " , ")).andExpect(status().isBadRequest());
        String tooMany = IntStream.rangeClosed(1, ConceptQueryController.MAX_CAN_IDS + 1)
                .mapToObj(i -> "id" + i).collect(Collectors.joining(","));
        mvc.perform(get("/api/concepts/_can").param("concept", "Slot").param("ids", tooMany))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/concepts/_can").param("concept", "NoSuchConcept").param("ids", "draft"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/concepts/_can").param("ids", "draft")).andExpect(status().isNotFound());
    }

    @Test
    void anIdTheGatewayCannotJudgeIsLeftOutSoTheScreenKeepsItsButton() throws Exception {
        ConceptGateway flaky = Mockito.mock(ConceptGateway.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doAnswer(invocation -> {
            if ("boom".equals(invocation.<com.npdev.kernel.concepts.ConceptReadRequest>getArgument(0).id())) {
                throw new IllegalStateException("store unavailable");
            }
            return true;
        }).when(flaky).canDelete(any(), any());
        MockMvc flakyMvc = MockMvcBuilders.standaloneSetup(
                new ConceptQueryController(contextService, flaky, modelHolder, crud)).build();
        caller("alice", "CLERK");

        flakyMvc.perform(get("/api/concepts/_can").param("concept", "Slot").param("ids", "ok,boom"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delete.ok").value(true))
                .andExpect(jsonPath("$.delete.boom").doesNotExist());
    }
}
