package com.finalexec.api;

import com.finalexec.npdev.service.AggregateCommitVetoException;
import com.finalexec.npdev.service.AggregateRuntime;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGatewaySemanticException;
import com.npdev.kernel.concepts.ConceptStoreUniqueViolationException;
import com.npdev.runtime.support.GeneratedCrudRuntimeSupport;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Session 1 remediation (NPDEV_MEGA_ROADMAP.md, 2026-09-14): a bare
 * {@code ResponseStatusException}'s reason never reached the client under
 * {@code server.error.include-message=never} -- confirmed live via curl, whose body had no
 * "message" key at all. Every {@code errorBody(...)} branch below is the fix: each must produce a
 * body with the business-language "message" the underlying exception carried, not just a status code.
 */
class AggregateApiControllerTest {

    private final RuntimeContextService runtimeContextService = Mockito.mock(RuntimeContextService.class);
    private final AggregateRuntime aggregateRuntime = Mockito.mock(AggregateRuntime.class);
    private final GeneratedCrudRuntimeSupport crudSupport = Mockito.mock(GeneratedCrudRuntimeSupport.class);

    private MockMvc mockMvc() {
        when(runtimeContextService.currentContext(any()))
                .thenReturn(ExecutionContext.of("acme", "tester"));
        return MockMvcBuilders.standaloneSetup(
                new AggregateApiController(runtimeContextService, aggregateRuntime, crudSupport)).build();
    }

    @Test
    void load_returnsOkWithBody() throws Exception {
        when(aggregateRuntime.load(eq("StockTransfer"), eq("r1"), any(), any())).thenReturn(Map.of("id", "r1"));
        mockMvc().perform(get("/api/runtime/aggregate/StockTransfer/r1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("r1"));
    }

    @Test
    void load_illegalArgument_returnsNotFoundWithMessage() throws Exception {
        when(aggregateRuntime.load(anyString(), anyString(), any(), any()))
                .thenThrow(new IllegalArgumentException("no such root"));
        mockMvc().perform(get("/api/runtime/aggregate/StockTransfer/missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("no such root"));
    }

    @Test
    void load_illegalState_returnsServiceUnavailableWithMessage() throws Exception {
        when(aggregateRuntime.load(anyString(), anyString(), any(), any()))
                .thenThrow(new IllegalStateException("runtime not ready"));
        mockMvc().perform(get("/api/runtime/aggregate/StockTransfer/r1"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("runtime not ready"));
    }

    @Test
    void commit_illegalArgument_returnsBadRequestWithMessage() throws Exception {
        when(aggregateRuntime.commit(anyString(), anyMap(), any(), any()))
                .thenThrow(new IllegalArgumentException("balance invariant failed"));
        mockMvc().perform(post("/api/runtime/aggregate/StockTransfer")
                        .contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("balance invariant failed"));
    }

    @Test
    void load_and_commit_askTheCrudRoleGate_andARefusalIsForbidden() throws Exception {
        Mockito.doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden: OrderLine.DELETE"))
                .when(crudSupport).checkCrudPermission(eq("OrderLine"), eq("DELETE"), any());
        org.mockito.stubbing.Answer<Map<String, Object>> asksTheGate = call -> {
            call.<AggregateRuntime.RoleGate>getArgument(3).require("OrderLine", "DELETE");
            return Map.of("id", "r1");
        };
        when(aggregateRuntime.load(anyString(), anyString(), any(), any())).thenAnswer(asksTheGate);
        when(aggregateRuntime.commit(anyString(), anyMap(), any(), any())).thenAnswer(asksTheGate);
        when(aggregateRuntime.invoke(anyString(), anyString(), anyMap(), any(), any())).thenAnswer(call -> {
            call.<AggregateRuntime.RoleGate>getArgument(4).require("OrderLine", "DELETE");
            return Map.of();
        });

        mockMvc().perform(get("/api/runtime/aggregate/Order/r1"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("forbidden: OrderLine.DELETE"));
        mockMvc().perform(post("/api/runtime/aggregate/Order").contentType("application/json").content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden"));
        mockMvc().perform(post("/api/runtime/aggregate/Order/invoke/Recompute")
                        .contentType("application/json").content("{}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void withAuthOff_theGateAsksForTheCallerTheCrudRoutesSee_notTheScreens() throws Exception {
        // auth.mode=none: the screen's context is a developer with ADMIN, the CRUD routes' caller is anonymous USER
        ExecutionContext crudCaller = ExecutionContext.anonymous();
        when(crudSupport.resolveCurrentCrudContext()).thenReturn(crudCaller);
        Mockito.doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden: Order.READ"))
                .when(crudSupport).checkCrudPermission("Order", "READ", crudCaller);
        when(aggregateRuntime.load(anyString(), anyString(), any(), any())).thenAnswer(call -> {
            call.<AggregateRuntime.RoleGate>getArgument(3).require("Order", "READ");
            return Map.of("id", "r1");
        });
        MockMvc mockMvc = mockMvc();
        when(runtimeContextService.currentContext(any()))
                .thenReturn(ExecutionContext.of("dev", "developer").withRoles(java.util.Set.of("USER", "ADMIN")));

        mockMvc.perform(get("/api/runtime/aggregate/Order/r1"))
                .andExpect(status().isForbidden());
        Mockito.verify(crudSupport).checkCrudPermission("Order", "READ", crudCaller);
    }

    @Test
    void invoke_illegalArgument_returnsBadRequestWithMessage() throws Exception {
        when(aggregateRuntime.invoke(anyString(), anyString(), anyMap(), any(), any()))
                .thenThrow(new IllegalArgumentException("unknown procedure"));
        mockMvc().perform(post("/api/runtime/aggregate/StockTransfer/invoke/Recompute")
                        .contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("unknown procedure"));
    }

    @Test
    void checkBalances_ok_splitsCommaSeparatedNames() throws Exception {
        when(aggregateRuntime.checkBalances(eq("StockTransfer"), eq(List.of("PositionWithinAvailable", "Other")), anyMap()))
                .thenReturn(Map.of("__balances", Map.of()));
        mockMvc().perform(post("/api/runtime/aggregate/StockTransfer/check-balances/PositionWithinAvailable, Other")
                        .contentType("application/json").content("{}"))
                .andExpect(status().isOk());
    }

    @Test
    void checkBalances_illegalState_returnsServiceUnavailableWithMessage() throws Exception {
        when(aggregateRuntime.checkBalances(anyString(), anyList(), anyMap()))
                .thenThrow(new IllegalStateException("balance rule not declared"));
        mockMvc().perform(post("/api/runtime/aggregate/StockTransfer/check-balances/PositionWithinAvailable")
                        .contentType("application/json").content("{}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("balance rule not declared"));
    }

    @Test
    void commit_invariantVeto_returnsUnprocessableEntityNotServiceUnavailable() throws Exception {
        when(aggregateRuntime.commit(anyString(), anyMap(), any(), any()))
                .thenThrow(new AggregateCommitVetoException("Aggregate StockTransferAggregate invariant(s) violated: X"));
        mockMvc().perform(post("/api/runtime/aggregate/StockTransfer")
                        .contentType("application/json").content("{}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("Aggregate StockTransferAggregate invariant(s) violated: X"));
    }

    @Test
    void commit_lifecycleRefusal_returnsUnprocessableEntityWithItsCode() throws Exception {
        when(aggregateRuntime.commit(anyString(), anyMap(), any(), any()))
                .thenThrow(new ConceptGatewaySemanticException(
                        "CONCEPT_LIFECYCLE_TRANSITION_INVALID", "Concept lifecycle transition is not allowed: Committed -> Draft"));
        mockMvc().perform(post("/api/runtime/aggregate/StockTransfer")
                        .contentType("application/json").content("{}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("CONCEPT_LIFECYCLE_TRANSITION_INVALID"));
    }

    @Test
    void commit_uniqueIndexCollision_returnsConflict() throws Exception {
        when(aggregateRuntime.commit(anyString(), anyMap(), any(), any()))
                .thenThrow(new ConceptStoreUniqueViolationException("StockLocation", "ux_stock_location_local_id", List.of("localId")));
        mockMvc().perform(post("/api/runtime/aggregate/StockTransfer")
                        .contentType("application/json").content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("unique_integrity_failed"));
    }

    @Test
    void commit_plainIllegalState_stillReturnsServiceUnavailable() throws Exception {
        when(aggregateRuntime.commit(anyString(), anyMap(), any(), any()))
                .thenThrow(new IllegalStateException("onCommit procedure X failed"));
        mockMvc().perform(post("/api/runtime/aggregate/StockTransfer")
                        .contentType("application/json").content("{}"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void load_withNoAggregateRuntimeConfigured_returnsServiceUnavailable() throws Exception {
        when(runtimeContextService.currentContext(any())).thenReturn(ExecutionContext.of("acme", "tester"));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new AggregateApiController(runtimeContextService)).build();
        mockMvc.perform(get("/api/runtime/aggregate/StockTransfer/r1"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("Aggregate runtime is not configured."));
    }
}
