package com.finalexec;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.config.ModelHolder;
import com.finalexec.npdev.service.AggregateRuntime;
import com.finalexec.npdev.service.BetaSecurityRoleEvaluator;
import com.finalexec.npdev.service.PanelRuntime;
import com.finalexec.npdev.service.PermissionAwareUiMetadataService;
import com.finalexec.npdev.service.RuntimeMetadataService;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledPanel;
import com.npdev.dsl.v1.compiled.CompiledPanelAction;
import com.npdev.dsl.v1.compiled.CompiledPanelDataSource;
import com.npdev.dsl.v1.compiled.CompiledPanelLayout;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException;
import com.npdev.kernel.concepts.ConceptGatewaySemanticPolicy;
import com.npdev.kernel.concepts.ConceptGatewayTraceSink;
import com.npdev.kernel.concepts.ConceptListRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptWriteRequest;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.AuditLogStore;
import com.npdev.kernel.ports.PermissionEvaluator;
import com.npdev.kernel.ports.TenantIsolationPolicy;
import com.npdev.runtime.support.GeneratedCrudRuntimeSupport;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A panel gives no more than the role has: the gateway's own permission evaluator is allow-all, so every row a panel
 * reads or writes by itself is asked about first, as the CRUD routes would ask.
 */
class PanelRuntimeRoleGateTest {

    private static final ExecutionContext CALLER = ExecutionContext.of("dev", "operator");

    private final RuntimeMetadataService metadataService = new RuntimeMetadataService(new ObjectMapper());
    private final DefaultConceptGateway gateway = new DefaultConceptGateway(
            new InMemoryConceptStore(), PermissionEvaluator.allowAll(), TenantIsolationPolicy.STRICT_EQUALS,
            AuditLogStore.noop(), ConceptGatewaySemanticPolicy.noop(), ConceptGatewayTraceSink.noop());

    private static AggregateRuntime.RoleGate gate(Set<String> granted) {
        return (concept, operation) -> {
            if (!granted.contains(operation + ":" + concept)) {
                throw new ConceptGatewayAccessDeniedException("forbidden", operation + ":" + concept);
            }
        };
    }

    /** Allows exactly {@code granted} ({@code OPERATION:Concept}). */
    private PanelRuntime runtime(Set<String> granted) {
        AggregateRuntime.RoleGate gate = gate(granted);
        Function<ExecutionContext, AggregateRuntime.RoleGate> gates = context -> gate;
        return new PanelRuntime(metadataService, uiMetadata(), new ModelHolder(model()), gateway,
                null, null, null, null, null, gates);
    }

    /** Every concept operation allowed; the action also declares {@code permissionRequirements: ["Curator"]}. */
    private PanelRuntime runtimeWithRestrictedAction() {
        PermissionEvaluator nobody = (subject, requirement) ->
                com.npdev.kernel.security.PermissionDecision.deny("NO_GRANT", "no grant");
        CompiledPanelAction open = action("listOrders", "conceptQuery", null, null, null);
        CompiledPanelAction restricted = new CompiledPanelAction("approve", "approve", "conceptQuery", "Order", null,
                null, null, null, null, List.of("Curator"), Map.of(), Map.of(), null, null, List.of(), null, null, null);
        return new PanelRuntime(metadataService, uiMetadata(), new ModelHolder(model(List.of(open, restricted))),
                gateway, null, null, null, null, nobody, context -> (concept, operation) -> { });
    }

    @Test
    void anActionsOwnRequirementIsCheckedByTheServer() {
        storedOrder();
        PanelRuntime runtime = runtimeWithRestrictedAction();
        assertRefused("Action 'approve' requires permission 'Curator'.",
                () -> runtime.executeAction("OrderPanel", "approve", Map.of(), CALLER));
        assertEquals(List.of("listOrders"), ((List<?>) offered(runtime).get(1)));

        ExecutionContext curator = CALLER.withRoles(Set.of("Curator"));
        assertEquals("approve", runtime.executeAction("OrderPanel", "approve", Map.of(), curator).get("actionName"));
    }

    private PermissionAwareUiMetadataService uiMetadata() {
        return new PermissionAwareUiMetadataService(metadataService, new ObjectMapper(),
                PermissionEvaluator.allowAll(), new BetaSecurityRoleEvaluator());
    }

    private void storedOrder() {
        gateway.save(new ConceptWriteRequest("Order", "o-1", "dev", Map.of("id", "o-1", "sku", "A")), CALLER);
    }

    private List<ConceptRecord> orders() {
        return gateway.list(new ConceptListRequest("Order", null), CALLER);
    }

    private static void assertRefused(String expected, org.junit.jupiter.api.function.Executable action) {
        ConceptGatewayAccessDeniedException refused =
                assertThrows(ConceptGatewayAccessDeniedException.class, action);
        assertEquals(expected, refused.getMessage());
    }

    @Test
    void addingARowNeedsCreate() {
        PanelRuntime runtime = runtime(Set.of("LIST:Order"));
        assertRefused("CREATE:Order",
                () -> runtime.createRow("OrderPanel", "orders", Map.of("data", Map.of("sku", "B")), CALLER));
        assertEquals(0, orders().size());

        runtime(Set.of("CREATE:Order")).createRow("OrderPanel", "orders", Map.of("data", Map.of("sku", "B")), CALLER);
        assertEquals(1, orders().size());
    }

    @Test
    void deletingARowNeedsDelete() {
        storedOrder();
        PanelRuntime runtime = runtime(Set.of("LIST:Order", "READ:Order", "CREATE:Order", "UPDATE:Order"));
        assertRefused("DELETE:Order", () -> runtime.deleteRow("OrderPanel", "orders", "o-1", CALLER));
        assertEquals(1, orders().size());

        runtime(Set.of("DELETE:Order")).deleteRow("OrderPanel", "orders", "o-1", CALLER);
        assertEquals(0, orders().size());
    }

    @Test
    void openingAPanelNeedsListOnWhatItReads() {
        storedOrder();
        assertRefused("LIST:Order", () -> runtime(Set.of("CREATE:Order")).loadPanel("OrderPanel", Map.of(), CALLER));
    }

    @Test
    void aPanelDoesNotOfferWhatItWouldRefuse() {
        storedOrder();
        assertEquals(List.of(List.of(), List.of("listOrders")), offered(runtime(Set.of("LIST:Order"))));
        assertEquals(List.of(List.of("add"), List.of("saveOrder", "listOrders")),
                offered(runtime(Set.of("LIST:Order", "CREATE:Order"))));
        assertEquals(List.of(List.of("delete"), List.of("removeOrder", "listOrders")),
                offered(runtime(Set.of("LIST:Order", "DELETE:Order"))));
    }

    /** The row operations and the action names the loaded panel offers. */
    @SuppressWarnings("unchecked")
    private static List<Object> offered(PanelRuntime runtime) {
        Map<String, Object> panel = runtime.loadPanel("OrderPanel", Map.of(), CALLER);
        List<Map<String, Object>> dataSources = (List<Map<String, Object>>) panel.get("dataSources");
        List<Map<String, Object>> actions = (List<Map<String, Object>>) panel.get("actions");
        return List.of(dataSources.get(0).get("rowOps"), actions.stream().map(a -> a.get("name")).toList());
    }

    @Test
    void aDeleteActionNeedsDelete() {
        storedOrder();
        PanelRuntime runtime = runtime(Set.of("LIST:Order", "READ:Order", "UPDATE:Order"));
        assertRefused("DELETE:Order",
                () -> runtime.executeAction("OrderPanel", "removeOrder", Map.of("id", "o-1"), CALLER));
        assertEquals(1, orders().size());
    }

    @Test
    void aSaveActionNeedsCreateForANewRowAndUpdateForAStoredOne() {
        storedOrder();
        Set<String> createOnly = Set.of("LIST:Order", "CREATE:Order");
        assertRefused("UPDATE:Order", () -> runtime(createOnly)
                .executeAction("OrderPanel", "saveOrder", Map.of("id", "o-1", "sku", "Z"), CALLER));
        assertEquals("A", orders().get(0).data().get("sku"));

        Set<String> updateOnly = Set.of("LIST:Order", "UPDATE:Order");
        assertRefused("CREATE:Order",
                () -> runtime(updateOnly).executeAction("OrderPanel", "saveOrder", Map.of("sku", "Z"), CALLER));
        // an id nobody stored is a new row too
        assertRefused("CREATE:Order", () -> runtime(updateOnly)
                .executeAction("OrderPanel", "saveOrder", Map.of("id", "o-new", "sku", "Z"), CALLER));
        assertEquals(1, orders().size());

        runtime(updateOnly).executeAction("OrderPanel", "saveOrder", Map.of("id", "o-1", "sku", "Z"), CALLER);
        assertEquals("Z", orders().get(0).data().get("sku"));
    }

    /** The copy keeps the row's id: the first time it is a new record there, after that a stored one. */
    @Test
    void copyingARowIntoAnotherConceptNeedsCreateAndThenUpdate() {
        storedOrder();
        Set<String> createOnly = Set.of("LIST:Order", "READ:Order", "CREATE:Archive");
        assertRefused("CREATE:Archive", () -> copying(Set.of("READ:Order", "UPDATE:Archive"), gateway)
                .executeAction("OrderPanel", "archive", Map.of("id", "o-1"), CALLER));

        copying(createOnly, gateway).executeAction("OrderPanel", "archive", Map.of("id", "o-1"), CALLER);
        assertEquals("A", archived("o-1").data().get("sku"));

        assertRefused("UPDATE:Archive", () -> copying(createOnly, gateway)
                .executeAction("OrderPanel", "archive", Map.of("id", "o-1", "sku", "Z"), CALLER));
        assertEquals("A", archived("o-1").data().get("sku"));
        assertRefused("READ:Order", () -> copying(Set.of("CREATE:Archive"), gateway)
                .executeAction("OrderPanel", "archive", Map.of("id", "o-1"), CALLER));
    }

    /** A record its read rule keeps from the caller is still there to be overwritten. */
    @Test
    void aStoredRecordTheCallerCannotSeeStillNeedsUpdate() {
        InMemoryConceptStore store = new InMemoryConceptStore();
        DefaultConceptGateway hiding = new DefaultConceptGateway(
                store, PermissionEvaluator.allowAll(), TenantIsolationPolicy.STRICT_EQUALS, AuditLogStore.noop(),
                new ConceptGatewaySemanticPolicy() {
                    @Override
                    public boolean isRowReadable(
                            ConceptRecord record, com.npdev.kernel.concepts.ConceptGatewayRequestContext request) {
                        return !"Archive".equals(record.conceptName());
                    }
                }, ConceptGatewayTraceSink.noop());
        hiding.save(new ConceptWriteRequest("Order", "o-1", "dev", Map.of("id", "o-1", "sku", "A")), CALLER);
        hiding.save(new ConceptWriteRequest("Archive", "o-1", "dev", Map.of("id", "o-1", "sku", "kept")), CALLER);

        assertRefused("UPDATE:Archive", () -> copying(Set.of("READ:Order", "CREATE:Archive"), hiding)
                .executeAction("OrderPanel", "archive", Map.of("id", "o-1"), CALLER));
        assertEquals("kept", store.findById("dev", "Archive", "o-1").orElseThrow().data().get("sku"));
    }

    @Test
    void aCopyIsOfferedToWhoMayCreateOrUpdateTheOther() {
        storedOrder();
        for (String granted : List.of("CREATE:Archive", "UPDATE:Archive")) {
            assertEquals(List.of("archive"), offered(copying(Set.of("LIST:Order", granted), gateway)).get(1));
        }
        assertEquals(List.of(), offered(copying(Set.of("LIST:Order", "DELETE:Archive"), gateway)).get(1));
    }

    private ConceptRecord archived(String id) {
        return gateway.read(new com.npdev.kernel.concepts.ConceptReadRequest("Archive", id, "dev"), CALLER).orElseThrow();
    }

    /** A panel whose one action saves the order's row as an Archive. */
    private PanelRuntime copying(Set<String> granted, DefaultConceptGateway rows) {
        CompiledPanelAction archive = new CompiledPanelAction("archive", "archive", "conceptMutation", "Archive", "save",
                null, null, null, null, List.of(), Map.of(), Map.of(), "row", "orders", List.of(), null, null, null);
        AggregateRuntime.RoleGate gate = gate(granted);
        return new PanelRuntime(metadataService, uiMetadata(), new ModelHolder(model(List.of(archive))), rows,
                null, null, null, null, null, context -> gate);
    }

    @Test
    void aQueryActionNeedsList() {
        storedOrder();
        assertRefused("LIST:Order",
                () -> runtime(Set.of("READ:Order")).executeAction("OrderPanel", "listOrders", Map.of(), CALLER));
    }

    /**
     * The production wiring asks about the caller the CRUD routes resolve from the request, not the context the
     * panel's controller built (with auth off that one is a developer with ADMIN), and no gate bean is a refusal.
     */
    @Test
    @SuppressWarnings("unchecked")
    void theWiredPanelAsksAboutTheCallerOfTheCrudRoutes() {
        storedOrder();
        ExecutionContext crudCaller = ExecutionContext.anonymous();
        ExecutionContext screen = ExecutionContext.of("dev", "developer").withRoles(Set.of("USER", "ADMIN"));
        GeneratedCrudRuntimeSupport crud = Mockito.mock(GeneratedCrudRuntimeSupport.class);
        Mockito.when(crud.resolveCurrentCrudContext()).thenReturn(crudCaller);
        Mockito.doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden: Order.DELETE"))
                .when(crud).checkCrudPermission("Order", "DELETE", crudCaller);

        assertRefused("forbidden: Order.DELETE",
                () -> wired(crud).deleteRow("OrderPanel", "orders", "o-1", screen));
        assertEquals(1, orders().size());

        ResponseStatusException missing = assertThrows(ResponseStatusException.class,
                () -> wired(null).deleteRow("OrderPanel", "orders", "o-1", screen));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, missing.getStatusCode());
        assertEquals(1, orders().size());
    }

    @SuppressWarnings("unchecked")
    private PanelRuntime wired(GeneratedCrudRuntimeSupport crud) {
        ObjectProvider<com.npdev.kernel.concepts.ConceptGateway> gateways = Mockito.mock(ObjectProvider.class);
        Mockito.when(gateways.getIfAvailable()).thenReturn(gateway);
        ObjectProvider<GeneratedCrudRuntimeSupport> cruds = Mockito.mock(ObjectProvider.class);
        Mockito.when(cruds.getIfAvailable()).thenReturn(crud);
        return new PanelRuntime(metadataService, uiMetadata(), new ModelHolder(model()), gateways,
                null, null, null, null, null, cruds);
    }

    private static CompiledModel model() {
        return model(List.of(action("saveOrder", "conceptMutation", "save", null, null),
                action("removeOrder", "conceptMutation", "delete", "row", "orders"),
                action("listOrders", "conceptQuery", null, null, null)));
    }

    private static CompiledModel model(List<CompiledPanelAction> actions) {
        CompiledPanel panel = new CompiledPanel(
                "OrderPanel", "/orders", "Orders",
                List.of(new CompiledPanelDataSource("orders", "Order", null, null, Map.of(), null, null, null,
                        List.of("add", "delete"), List.of("sku"))),
                new CompiledPanelLayout("table", List.of(), List.of("sku"), Map.of()),
                List.of(), null, null,
                actions, Map.of(), Map.of(), null);
        return new CompiledModel("panel.runtime.rolegate", "1.0.0", "1.0.0", Map.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(panel));
    }

    private static CompiledPanelAction action(
            String name, String binding, String operation, String scope, String dataSource) {
        return new CompiledPanelAction(name, name, binding, "Order", operation, null, null, null, null, List.of(),
                Map.of(), Map.of(), scope, dataSource, List.of(), null, null, null);
    }
}
