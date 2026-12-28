package com.finalexec.npdev.service;

import com.npdev.dsl.v1.compiled.CompiledAggregate;
import com.npdev.dsl.v1.compiled.CompiledAggregateCollection;
import com.npdev.dsl.v1.compiled.CompiledAggregateCollectionLookupField;
import com.npdev.dsl.v1.compiled.CompiledFlow;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledQuery;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptListRequest;
import com.npdev.kernel.concepts.ConceptReadRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptWriteRequest;
import com.npdev.kernel.procedures.ProcedureExecutionResult;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The gateway's own permission evaluator is allow-all, so the aggregate routes pass a role gate: a commit needs
 * CREATE, UPDATE or DELETE on the concept of every row it creates, rewrites or removes, asked before the first write.
 */
class AggregateRuntimeRoleGateTest {

    private final List<ConceptRecord> data = new ArrayList<>();
    private int writes;

    private AggregateRuntime runtime() {
        CompiledAggregate order = new CompiledAggregate("Order", "Order",
                List.of(new CompiledAggregateCollection("lines", "Line", "orderId", "owned", null, List.of())),
                null, Map.of(), null);
        CompiledModel model = new CompiledModel("demo.orders", "1.0.0", "1.0", Map.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(),
                List.of(order));
        data.add(new ConceptRecord("Order", "O1", "default", Map.of("title", "First")));
        data.add(new ConceptRecord("Line", "L1", "default", Map.of("orderId", "O1", "quantity", 1)));
        return new AggregateRuntime(model, gateway());
    }

    private ConceptGateway gateway() {
        return new ConceptGateway() {
            @Override
            public Optional<ConceptRecord> read(ConceptReadRequest request, ExecutionContext context) {
                return data.stream()
                        .filter(r -> r.conceptName().equals(request.conceptName()) && r.id().equals(request.id()))
                        .findFirst();
            }

            @Override
            public List<ConceptRecord> list(ConceptListRequest request, ExecutionContext context) {
                return data.stream()
                        .filter(r -> r.conceptName().equals(request.conceptName()))
                        .filter(r -> request.filterField() == null
                                || String.valueOf(r.data().get(request.filterField())).equals(request.filterValue()))
                        .toList();
            }

            @Override
            public ConceptRecord save(ConceptWriteRequest request, ExecutionContext context) {
                writes++;
                data.removeIf(r -> r.conceptName().equals(request.conceptName()) && r.id().equals(request.id()));
                ConceptRecord saved = new ConceptRecord(request.conceptName(), request.id(), "default", request.data());
                data.add(saved);
                return saved;
            }

            @Override
            public void delete(ConceptReadRequest request, ExecutionContext context) {
                writes++;
                data.removeIf(r -> r.conceptName().equals(request.conceptName()) && r.id().equals(request.id()));
            }
        };
    }

    /** Allows exactly {@code granted} ({@code OPERATION:Concept}). */
    private static AggregateRuntime.RoleGate only(Set<String> granted) {
        return (concept, operation) -> {
            if (!granted.contains(operation + ":" + concept)) {
                throw new SecurityException(operation + ":" + concept);
            }
        };
    }

    private static final Set<String> CLERK = Set.of("READ:Order", "LIST:Line",
            "CREATE:Order", "UPDATE:Order", "CREATE:Line", "UPDATE:Line");

    private static Map<String, Object> line(String id, int quantity) {
        return id == null ? Map.of("quantity", quantity) : Map.of("id", id, "quantity", quantity);
    }

    private void assertRefused(String expected, Set<String> granted, Map<String, Object> draft) {
        AggregateRuntime runtime = runtime();
        SecurityException refused = assertThrows(SecurityException.class,
                () -> runtime.commit("Order", draft, ExecutionContext.anonymous(), only(granted)));
        assertEquals(expected, refused.getMessage());
        assertEquals(0, writes, "nothing is written for a refused caller");
    }

    @Test
    void removingALineNeedsDelete() {
        assertRefused("DELETE:Line", CLERK, Map.of("id", "O1", "title", "First", "lines", List.of()));
    }

    @Test
    void leavingTheCollectionOutRemovesItsRowsSoItNeedsDeleteToo() {
        assertRefused("DELETE:Line", CLERK, Map.of("id", "O1", "title", "First"));
    }

    @Test
    void aNewOrderNeedsCreate() {
        assertRefused("CREATE:Order", Set.of("READ:Order", "LIST:Line"),
                Map.of("title", "Mine", "lines", List.of()));
    }

    @Test
    void rewritingAStoredRowNeedsUpdate() {
        Set<String> noLineUpdate = new LinkedHashSet<>(CLERK);
        noLineUpdate.remove("UPDATE:Line");
        assertRefused("UPDATE:Line", noLineUpdate,
                Map.of("id", "O1", "title", "First", "lines", List.of(line("L1", 9))));
    }

    @Test
    void aRowNamedFromOutsideThisOrderNeedsCreateAndUpdate() {
        Set<String> noLineCreate = new LinkedHashSet<>(CLERK);
        noLineCreate.remove("CREATE:Line");
        assertRefused("CREATE:Line", noLineCreate,
                Map.of("id", "O1", "title", "First", "lines", List.of(line("L1", 1), line("SOMEONE-ELSES", 2))));
    }

    /**
     * The commit reconciles the rows under whatever id the draft names, so naming a line that hangs under another order
     * removes that line's parts: the gate has to ask about them.
     */
    @Test
    void namingALineOfAnotherOrderNeedsDeleteForThePartsUnderIt() {
        CompiledAggregate order = new CompiledAggregate("Order", "Order",
                List.of(new CompiledAggregateCollection("lines", "Line", "orderId", "owned", null,
                        List.of(new CompiledAggregateCollection("parts", "Part", "lineId", "owned", null, List.of())))),
                null, Map.of(), null);
        CompiledModel model = new CompiledModel("demo.orders", "1.0.0", "1.0", Map.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(),
                List.of(order));
        data.add(new ConceptRecord("Order", "O1", "default", Map.of("title", "First")));
        data.add(new ConceptRecord("Order", "O2", "default", Map.of("title", "Other")));
        data.add(new ConceptRecord("Line", "L1", "default", Map.of("orderId", "O1")));
        data.add(new ConceptRecord("Line", "L9", "default", Map.of("orderId", "O2")));
        data.add(new ConceptRecord("Part", "P9", "default", Map.of("lineId", "L9")));
        AggregateRuntime runtime = new AggregateRuntime(model, gateway());
        Set<String> noDelete = new LinkedHashSet<>(CLERK);
        noDelete.addAll(Set.of("LIST:Part", "CREATE:Part", "UPDATE:Part"));

        SecurityException refused = assertThrows(SecurityException.class, () -> runtime.commit("Order",
                Map.of("id", "O1", "title", "First", "lines", List.of(Map.of("id", "L1"), Map.of("id", "L9"))),
                ExecutionContext.anonymous(), only(noDelete)));

        assertEquals("DELETE:Part", refused.getMessage());
        assertEquals(0, writes, "nothing is written for a refused caller");
    }

    @Test
    void whatTheRoleMayDoStillSaves() {
        AggregateRuntime runtime = runtime();
        Map<String, Object> saved = runtime.commit("Order",
                Map.of("id", "O1", "title", "Second", "lines", List.of(line("L1", 3), line(null, 4))),
                ExecutionContext.anonymous(), only(CLERK));
        assertEquals("Second", saved.get("title"));
        assertEquals(2, ((List<?>) saved.get("lines")).size());
    }

    /** The same model with one flow of each door, and a runner that says it can run any of them. */
    private AggregateRuntime invocable(ProcedureRunner runner) {
        CompiledAggregate order = new CompiledAggregate("Order", "Order",
                List.of(new CompiledAggregateCollection("lines", "Line", "orderId", "owned", null, List.of())),
                null, Map.of(), null);
        CompiledModel model = Mockito.spy(new CompiledModel("demo.orders", "1.0.0", "1.0", Map.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(),
                List.of(order)));
        CompiledFlow internal = Mockito.mock(CompiledFlow.class);
        Mockito.when(internal.getName()).thenReturn("SystemPurge");
        Mockito.when(internal.getExpose()).thenReturn("internal");
        CompiledFlow system = Mockito.mock(CompiledFlow.class);
        Mockito.when(system.getName()).thenReturn("NightlyPurge");
        Mockito.when(system.getRunAs()).thenReturn("system");
        Mockito.doReturn(List.of(internal, system)).when(model).getFlows();
        Mockito.when(runner.canRun(Mockito.anyString())).thenReturn(true);
        Mockito.when(runner.execute(Mockito.anyString(), Mockito.anyMap(), Mockito.any()))
                .thenReturn(ProcedureExecutionResult.success(Map.of("return", Map.of("title", "Computed")), List.of()));
        return new AggregateRuntime(model, gateway(), runner);
    }

    @Test
    void anInternalOrSystemFlowCannotBeStartedThroughAnAggregate() {
        ProcedureRunner runner = Mockito.mock(ProcedureRunner.class);
        AggregateRuntime runtime = invocable(runner);
        for (String name : List.of("SystemPurge", "NightlyPurge", "NightlyPurge ")) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> runtime.invoke("Order", name, Map.of(), ExecutionContext.anonymous(), only(CLERK)));
            assertEquals("Procedure not found: " + name, refused.getMessage());
        }
        Mockito.verify(runner, Mockito.never()).execute(Mockito.anyString(), Mockito.anyMap(), Mockito.any());
    }

    @Test
    void invokingNeedsTheSameReadsAsLoading() {
        ProcedureRunner runner = Mockito.mock(ProcedureRunner.class);
        AggregateRuntime runtime = invocable(runner);
        assertThrows(SecurityException.class,
                () -> runtime.invoke("Order", "Recalculate", Map.of(), ExecutionContext.anonymous(),
                        only(Set.of("LIST:Line"))));
        Mockito.verify(runner, Mockito.never()).execute(Mockito.anyString(), Mockito.anyMap(), Mockito.any());
        assertEquals("Computed", runtime.invoke("Order", "Recalculate", Map.of(), ExecutionContext.anonymous(),
                only(CLERK)).get("title"));
    }

    @Test
    void aLookupFieldsQueryNeedsListOnItsConcept() {
        CompiledAggregate order = new CompiledAggregate("Order", "Order",
                List.of(new CompiledAggregateCollection("lines", "Line", "orderId", "owned", null, List.of(),
                        List.of(new CompiledAggregateCollectionLookupField("stock", "StockQuery", "id", "available")))),
                null, Map.of(), null);
        CompiledModel model = Mockito.spy(new CompiledModel("demo.orders", "1.0.0", "1.0", Map.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(),
                List.of(order)));
        Mockito.doReturn(List.of(new CompiledQuery("StockQuery", "Stock", null, List.of(), null, List.of(),
                List.of(), Map.of(), List.of(), List.of(), null))).when(model).getQueries();
        data.add(new ConceptRecord("Order", "O1", "default", Map.of("title", "First")));
        data.add(new ConceptRecord("Line", "L1", "default", Map.of("orderId", "O1")));
        data.add(new ConceptRecord("Stock", "L1", "default", Map.of("id", "L1", "available", 7)));
        AggregateRuntime runtime = new AggregateRuntime(model, gateway());

        SecurityException refused = assertThrows(SecurityException.class, () -> runtime.load(
                "Order", "O1", ExecutionContext.anonymous(), only(Set.of("READ:Order", "LIST:Line"))));

        assertEquals("LIST:Stock", refused.getMessage());
        assertEquals("O1", runtime.load("Order", "O1", ExecutionContext.anonymous(),
                only(Set.of("READ:Order", "LIST:Line", "LIST:Stock"))).get("id"));
    }

    @Test
    void loadingNeedsReadOnTheRootAndListOnItsRows() {
        AggregateRuntime runtime = runtime();
        assertThrows(SecurityException.class,
                () -> runtime.load("Order", "O1", ExecutionContext.anonymous(), only(Set.of("LIST:Line"))));
        assertThrows(SecurityException.class,
                () -> runtime.load("Order", "O1", ExecutionContext.anonymous(), only(Set.of("READ:Order"))));
        assertEquals("O1", runtime.load("Order", "O1", ExecutionContext.anonymous(),
                only(Set.of("READ:Order", "LIST:Line"))).get("id"));
    }
}
