package com.finalexec.npdev.service;

import com.finalexec.config.ModelHolder;
import com.npdev.dsl.v1.compiled.CompiledActionMetadata;
import com.npdev.dsl.v1.compiled.CompiledFlow;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledPanel;
import com.npdev.dsl.v1.compiled.CompiledPanelSlot;
import com.npdev.dsl.v1.compiled.CompiledPanelWidget;
import com.npdev.dsl.v1.compiled.CompiledPanelAction;
import com.npdev.dsl.v1.compiled.CompiledPanelDataSource;
import com.npdev.dsl.v1.compiled.CompiledPanelFieldBinding;
import com.npdev.dsl.v1.compiled.CompiledQuery;
import com.npdev.dsl.v1.compiled.CompiledQueryParameter;
import com.npdev.dsl.v1.expr.ComputedExpression;
import com.npdev.generated.runtime.service.KernelFacade;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.ExecutionResult;
import com.npdev.kernel.ports.PermissionEvaluator;
import com.npdev.kernel.i18n.LabelResolver;
import com.finalexec.api.NamedQueryBinding;
import com.finalexec.api.NamedQueryPermissions;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException;
import com.npdev.kernel.concepts.ConceptGatewayTraceRecord;
import com.npdev.kernel.concepts.ConceptPage;
import com.npdev.kernel.concepts.ConceptQuery;
import com.npdev.kernel.concepts.ConceptQueryPredicateCompiler;
import com.npdev.kernel.concepts.ConceptQueryRequest;
import com.npdev.kernel.concepts.ConceptReadRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptWriteRequest;
import com.npdev.kernel.ports.CapabilityDispatcher;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.procedures.ProcedureExecutionResult;
import com.npdev.runtime.support.GeneratedCrudRuntimeSupport;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

@Service
public class PanelRuntime {
    private static final String ENDPOINT_VERSION = "1.0.0";
    /** LC-P0 scale half (MASTER_AI_PLATFORM_PROGRAMME_v2.md Wave 0): soft cap applied to a
     * declared-Panel dataSource's rows when its bound query declares no explicit {@code limit}, so a
     * Panel is never handed an unbounded list. Equal to {@link ConceptQuery#MAX_LIMIT}, the same
     * ceiling {@code DefaultProcedureExecutor}'s {@code runQuery} step applies. */
    private static final int PANEL_ROW_CAP = ConceptQuery.MAX_LIMIT;

    private final RuntimeMetadataService runtimeMetadataService;
    private final PermissionAwareUiMetadataService permissionAwareUiMetadataService;
    // REG-208 (B28 lift): a live ModelHolder, not a directly-injected CompiledModel snapshot -- every
    // use below (requirePanel, resolveQueryForDataSource) is a fresh per-call lookup, never a cached
    // derivation, so modelHolder.get() alone observes a reload; no ModelReloadListener needed.
    private final ModelHolder modelHolder;
    private final ConceptGateway conceptGateway;
    private final CapabilityDispatcher capabilityDispatcher;
    private final EventBus eventBus;
    private final AggregateRuntime aggregateRuntime;
    private final ProcedureRunner procedureRunner;
    private final KernelFacade kernelFacade;
    // REG-301: a dataSource naming a query is gated by that query's permissionRequirements[],
    // exactly as GET /api/queries/{name} is. Null outside production wiring -- which only matters
    // for a query that declares requirements, and then fails closed.
    private final PermissionEvaluator permissionEvaluator;
    // A panel gives no more than the role has: every row it reads or writes by itself passes the check the CRUD
    // routes apply (the gateway's own permission evaluator is allow-all). Flows and procedures keep flow rules.
    private final Function<ExecutionContext, AggregateRuntime.RoleGate> roleGates;

    /** For callers built without a signed-in person (tests): no role is asked. Production never gets this. */
    private static final Function<ExecutionContext, AggregateRuntime.RoleGate> UNGATED =
            context -> (concept, operation) -> { };

    public PanelRuntime(
            RuntimeMetadataService runtimeMetadataService,
            PermissionAwareUiMetadataService permissionAwareUiMetadataService
    ) {
        this(
                runtimeMetadataService,
                permissionAwareUiMetadataService,
                (CompiledModel) null,
                null,
                null,
                null,
                null
        );
    }

    @Autowired
    public PanelRuntime(
            RuntimeMetadataService runtimeMetadataService,
            PermissionAwareUiMetadataService permissionAwareUiMetadataService,
            ModelHolder modelHolder,
            ObjectProvider<ConceptGateway> conceptGateway,
            ObjectProvider<CapabilityDispatcher> capabilityDispatcher,
            ObjectProvider<EventBus> eventBus,
            ObjectProvider<AggregateRuntime> aggregateRuntime,
            ObjectProvider<KernelFacade> kernelFacade,
            ObjectProvider<PermissionEvaluator> permissionEvaluator,
            ObjectProvider<GeneratedCrudRuntimeSupport> crudSupport
    ) {
        this(
                runtimeMetadataService,
                permissionAwareUiMetadataService,
                modelHolder,
                conceptGateway == null ? null : conceptGateway.getIfAvailable(),
                capabilityDispatcher == null ? null : capabilityDispatcher.getIfAvailable(),
                eventBus == null ? null : eventBus.getIfAvailable(),
                aggregateRuntime == null ? null : aggregateRuntime.getIfAvailable(),
                kernelFacade == null ? null : kernelFacade.getIfAvailable(),
                permissionEvaluator == null ? null : permissionEvaluator.getIfAvailable(),
                crudGates(crudSupport == null ? null : crudSupport.getIfAvailable())
        );
    }

    /** {@link CrudRoleGate}: the CRUD routes' decision for the CRUD routes' caller. */
    private static Function<ExecutionContext, AggregateRuntime.RoleGate> crudGates(
            GeneratedCrudRuntimeSupport crudSupport) {
        return context -> new AggregateRuntime.RoleGate() {
            @Override
            public void require(String concept, String operation) {
                try {
                    CrudRoleGate.require(crudSupport, concept, operation);
                } catch (ResponseStatusException refused) {
                    if (refused.getStatusCode().value() != HttpStatus.FORBIDDEN.value()) {
                        throw refused;
                    }
                    // the shape ConceptAccessDeniedAdvice answers with, so the person reads why
                    throw new ConceptGatewayAccessDeniedException("forbidden", refused.getReason());
                }
            }

            @Override
            public boolean permits(String concept, String operation) {
                return CrudRoleGate.permits(crudSupport, concept, operation);
            }
        };
    }

    public PanelRuntime(
            RuntimeMetadataService runtimeMetadataService,
            PermissionAwareUiMetadataService permissionAwareUiMetadataService,
            CompiledModel compiledModel,
            ConceptGateway conceptGateway,
            CapabilityDispatcher capabilityDispatcher,
            EventBus eventBus
    ) {
        this(runtimeMetadataService, permissionAwareUiMetadataService, compiledModel, conceptGateway,
                capabilityDispatcher, eventBus, null, null);
    }

    /**
     * Move 6 Move C: accepts an already-built {@link ProcedureRunner} directly instead of having
     * this class build its own from {@code capabilityDispatcher}/{@code eventBus} -- mirrors
     * {@link AggregateRuntime}'s equivalent constructor. Lets a test inject a stubbed {@code
     * ProcedureRunner} to exercise {@code onRowLoad}'s enforcement logic (the batch guarantee)
     * directly, independent of the real DSL step engine.
     */
    public PanelRuntime(
            RuntimeMetadataService runtimeMetadataService,
            PermissionAwareUiMetadataService permissionAwareUiMetadataService,
            CompiledModel compiledModel,
            ConceptGateway conceptGateway,
            ProcedureRunner procedureRunner
    ) {
        this.runtimeMetadataService = runtimeMetadataService;
        this.permissionAwareUiMetadataService = permissionAwareUiMetadataService;
        this.modelHolder = new ModelHolder(compiledModel);
        this.conceptGateway = conceptGateway;
        this.capabilityDispatcher = null;
        this.eventBus = null;
        this.aggregateRuntime = null;
        this.procedureRunner = procedureRunner;
        this.kernelFacade = null;
        this.permissionEvaluator = null;
        this.roleGates = UNGATED;
    }

    public PanelRuntime(
            RuntimeMetadataService runtimeMetadataService,
            PermissionAwareUiMetadataService permissionAwareUiMetadataService,
            CompiledModel compiledModel,
            ConceptGateway conceptGateway,
            CapabilityDispatcher capabilityDispatcher,
            EventBus eventBus,
            AggregateRuntime aggregateRuntime
    ) {
        this(runtimeMetadataService, permissionAwareUiMetadataService, compiledModel, conceptGateway,
                capabilityDispatcher, eventBus, aggregateRuntime, null);
    }

    /** Convenience overload for existing call sites (tests) with a plain {@link CompiledModel} and
     * no live {@link ModelHolder} -- wraps it in a non-reloading holder. Production wiring (the
     * {@code @Autowired} constructor above) uses a real {@link ModelHolder} directly. */
    public PanelRuntime(
            RuntimeMetadataService runtimeMetadataService,
            PermissionAwareUiMetadataService permissionAwareUiMetadataService,
            CompiledModel compiledModel,
            ConceptGateway conceptGateway,
            CapabilityDispatcher capabilityDispatcher,
            EventBus eventBus,
            AggregateRuntime aggregateRuntime,
            KernelFacade kernelFacade
    ) {
        this(runtimeMetadataService, permissionAwareUiMetadataService, new ModelHolder(compiledModel),
                conceptGateway, capabilityDispatcher, eventBus, aggregateRuntime, kernelFacade);
    }

    public PanelRuntime(
            RuntimeMetadataService runtimeMetadataService,
            PermissionAwareUiMetadataService permissionAwareUiMetadataService,
            ModelHolder modelHolder,
            ConceptGateway conceptGateway,
            CapabilityDispatcher capabilityDispatcher,
            EventBus eventBus,
            AggregateRuntime aggregateRuntime,
            KernelFacade kernelFacade
    ) {
        this(runtimeMetadataService, permissionAwareUiMetadataService, modelHolder, conceptGateway,
                capabilityDispatcher, eventBus, aggregateRuntime, kernelFacade, null);
    }

    public PanelRuntime(
            RuntimeMetadataService runtimeMetadataService,
            PermissionAwareUiMetadataService permissionAwareUiMetadataService,
            ModelHolder modelHolder,
            ConceptGateway conceptGateway,
            CapabilityDispatcher capabilityDispatcher,
            EventBus eventBus,
            AggregateRuntime aggregateRuntime,
            KernelFacade kernelFacade,
            PermissionEvaluator permissionEvaluator
    ) {
        this(runtimeMetadataService, permissionAwareUiMetadataService, modelHolder, conceptGateway,
                capabilityDispatcher, eventBus, aggregateRuntime, kernelFacade, permissionEvaluator, UNGATED);
    }

    /** Production wiring's shape: {@code roleGates} answers the role check of one caller. */
    public PanelRuntime(
            RuntimeMetadataService runtimeMetadataService,
            PermissionAwareUiMetadataService permissionAwareUiMetadataService,
            ModelHolder modelHolder,
            ConceptGateway conceptGateway,
            CapabilityDispatcher capabilityDispatcher,
            EventBus eventBus,
            AggregateRuntime aggregateRuntime,
            KernelFacade kernelFacade,
            PermissionEvaluator permissionEvaluator,
            Function<ExecutionContext, AggregateRuntime.RoleGate> roleGates
    ) {
        this.roleGates = Objects.requireNonNull(roleGates, "roleGates");
        this.runtimeMetadataService = runtimeMetadataService;
        this.permissionAwareUiMetadataService = permissionAwareUiMetadataService;
        this.modelHolder = modelHolder;
        this.conceptGateway = conceptGateway;
        this.capabilityDispatcher = capabilityDispatcher;
        this.eventBus = eventBus;
        this.aggregateRuntime = aggregateRuntime;
        this.procedureRunner = new ProcedureRunner(modelHolder, conceptGateway);
        // FORM P3-T5c: a panel action/data source that names a procedure which became a flow runs the flow
        if (kernelFacade != null) {
            this.procedureRunner.setFlowInvoker(kernelFacade::executeFlow);
        }
        this.kernelFacade = kernelFacade;
        this.permissionEvaluator = permissionEvaluator;
    }

    public Map<String, Object> renderConceptPanel(String conceptName, ExecutionContext context) {
        String resolvedConceptName = requireConceptName(conceptName);
        ExecutionContext effectiveContext = context == null ? ExecutionContext.anonymous() : context;
        Map<String, Object> preview = permissionAwareUiMetadataService == null
                ? runtimeMetadataService.previewSupport(resolvedConceptName)
                : permissionAwareUiMetadataService.previewSupport(resolvedConceptName, effectiveContext);

        Map<String, Object> concept = castMap(preview.get("concept"));
        Map<String, Object> previewSupport = castMap(preview.get("previewSupport"));
        List<Map<String, Object>> fields = castItems(preview.get("fields"));
        List<Map<String, Object>> actions = castItems(preview.get("actions"));
        List<Map<String, Object>> validationHints = castItems(preview.get("validationHints"));

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("endpointVersion", ENDPOINT_VERSION);
        response.put("surfaceType", "panel-runtime");
        response.put("panelName", resolvedConceptName + "Panel");
        response.put("concept", concept);
        response.put("tenantId", effectiveContext.tenantId());
        response.put("actorId", effectiveContext.actorId());
        response.put("permissionAware", Boolean.TRUE.equals(preview.get("permissionAware")));
        response.put("governedDataAccess", "ConceptGateway");
        response.put("fields", fields);
        response.put("actions", actions);
        response.put("validationHints", validationHints);
        response.put("layout", buildLayout(previewSupport));
        response.put("counts", Map.of(
                "fields", fields.size(),
                "actions", actions.size(),
                "validationHints", validationHints.size()
        ));
        return response;
    }

    public Map<String, Object> loadPanel(String panelName, Map<String, Object> input, ExecutionContext context) {
        CompiledPanel panel = requirePanel(panelName);
        ExecutionContext effectiveContext = interactiveContext(context);
        Map<String, Object> safeInput = safeInput(input);

        // Aggregate Workbench (ADR-0005): the Transaction surface of an aggregate-bound AutoPanel.
        // Its data is the aggregate tree loaded by root id, not flat dataSources.
        if (panel.metadata() != null && "aggregate".equals(panel.metadata().get("dataVia"))) {
            return loadWorkbench(panel, safeInput, effectiveContext);
        }

        requireListRoles(panel, effectiveContext);

        int traceStart = traceStartIndex();
        Map<String, Object> data = new LinkedHashMap<>();
        List<Map<String, Object>> dataSourceSummaries = new ArrayList<>();

        // Pass 1: every dataSource with no declared parent, exactly as before this method grew nesting support.
        for (CompiledPanelDataSource dataSource : panel.dataSources()) {
            if (hasText(dataSource.parentDataSource())) {
                continue;
            }
            Object value = loadDataSource(dataSource, safeInput, effectiveContext, null, null);
            data.put(dataSource.name(), value);
            dataSourceSummaries.add(dataSourceSummary(dataSource, value, effectiveContext));
        }

        // Pass 2: each declared child dataSource is loaded once per already-loaded parent row, filtered by
        // childField == that row's parentField value, and nested under the parent record's "__children" map.
        // The flattened child list is still kept under data[childName] so the existing flat-array contract is
        // unchanged for any caller that only reads data[name] (backward compatibility for non-nested consumers).
        for (CompiledPanelDataSource dataSource : panel.dataSources()) {
            if (!hasText(dataSource.parentDataSource())) {
                continue;
            }
            Object parentValue = data.get(dataSource.parentDataSource());
            List<Map<String, Object>> flatChildren = new ArrayList<>();
            if (parentValue instanceof List<?> parentList) {
                String parentField = firstNonBlank(dataSource.parentField(), "id");
                for (Object parentItemObj : parentList) {
                    if (!(parentItemObj instanceof Map<?, ?> rawParentItem)) {
                        continue;
                    }
                    @SuppressWarnings("unchecked")
                    Map<String, Object> parentItem = (Map<String, Object>) rawParentItem;
                    String parentKeyValue = resolveRecordFieldValue(parentItem, parentField);
                    Object childValue = loadDataSource(dataSource, safeInput, effectiveContext,
                            dataSource.childField(), parentKeyValue);
                    List<Map<String, Object>> childList = List.of();
                    if (childValue instanceof List<?> list) {
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> castList = (List<Map<String, Object>>) (List<?>) list;
                        childList = castList;
                    }
                    @SuppressWarnings("unchecked")
                    Map<String, Object> children = (Map<String, Object>) parentItem.computeIfAbsent(
                            "__children", key -> new LinkedHashMap<String, Object>());
                    children.put(dataSource.name(), childList);
                    flatChildren.addAll(childList);
                }
            }
            data.put(dataSource.name(), flatChildren);
            dataSourceSummaries.add(dataSourceSummary(dataSource, flatChildren, effectiveContext));
        }

        // Tier-A computed columns: evaluate each declared expression per row and fold the value into
        // the row's data so it renders as a (derived) column. See ADR-0004 §L3 / AutoPanel expansion.
        applyComputedColumns(panel, data);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("endpointVersion", ENDPOINT_VERSION);
        response.put("surfaceType", "panel-runtime");
        response.put("operation", "loadPanel");
        response.put("panelName", panel.name());
        response.put("route", safe(panel.route()));
        response.put("title", safe(panel.title()));
        response.put("tenantId", effectiveContext.tenantId());
        response.put("actorId", effectiveContext.actorId());
        response.put("ruleProfile", "interactive");
        response.put("governedDataAccess", "ConceptGateway");
        response.put("dataSources", dataSourceSummaries);
        response.put("data", data);
        response.put("fields", panelFields(panel));
        response.put("fieldBindings", panelFieldBindings(panel, effectiveContext));
        response.put("actions", offeredActions(panel, effectiveContext));
        // AW-P2: echo the compiled panel's own metadata (e.g. a selectors[]-expanded panel's
        // multiSelect/returnMapping/filters) so a caller referencing this panel as a bandPicker
        // source can consume the selector's declared pick contract instead of guessing from columns.
        response.put("metadata", panel.metadata() == null ? Map.of() : panel.metadata());
        response.put("fallbackUi", dataSourceSummaries.stream().anyMatch(item -> Boolean.TRUE.equals(item.get("fallback"))));
        response.put("layout", panelLayoutResponse(panel));
        response.put("gatewayTrace", traceSince(traceStart));
        return response;
    }

    /** The panel's layout as served to the browser; {@code slots} (F6-1 layoutSlot) appear only when declared. */
    private static Map<String, Object> panelLayoutResponse(CompiledPanel panel) {
        if (panel.layout() == null) {
            return Map.of();
        }
        Map<String, Object> layout = new LinkedHashMap<>();
        layout.put("type", safe(panel.layout().type()));
        layout.put("fields", panel.layout().fields());
        if (!panel.layout().slots().isEmpty()) {
            List<Map<String, Object>> slots = new ArrayList<>();
            for (CompiledPanelSlot slot : panel.layout().slots()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("placement", slot.placement());
                entry.put("component", slot.component());
                if (slot.label() != null) {
                    entry.put("label", slot.label());
                }
                slots.add(entry);
            }
            layout.put("slots", slots);
        }
        if (!panel.layout().widgets().isEmpty()) {
            List<Map<String, Object>> widgets = new ArrayList<>();
            for (CompiledPanelWidget widget : panel.layout().widgets()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("kind", widget.kind());
                putIfPresent(entry, "title", widget.title());
                putIfPresent(entry, "dataSource", widget.dataSource());
                putIfPresent(entry, "aggregate", widget.aggregate());
                putIfPresent(entry, "field", widget.field());
                putIfPresent(entry, "groupBy", widget.groupBy());
                putIfPresent(entry, "chart", widget.chart());
                if (widget.filterField() != null) {
                    Map<String, Object> filter = new LinkedHashMap<>();
                    filter.put("field", widget.filterField());
                    filter.put("equals", widget.filterEquals() == null ? "" : widget.filterEquals());
                    entry.put("filter", filter);
                }
                if (widget.span() != null) {
                    entry.put("span", widget.span());
                }
                widgets.add(entry);
            }
            layout.put("widgets", widgets);
        }
        return layout;
    }

    private static void putIfPresent(Map<String, Object> target, String key, String value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    public Map<String, Object> executeAction(
            String panelName,
            String actionName,
            Map<String, Object> input,
            ExecutionContext context
    ) {
        CompiledPanel panel = requirePanel(panelName);
        CompiledPanelAction action = requireAction(panel, actionName);
        ExecutionContext effectiveContext = interactiveContext(context);
        Map<String, Object> safeInput = safeInput(input);
        String binding = normalize(firstNonBlank(action.binding(), action.procedure() == null ? null : "procedure"));
        // G2 (docs/MOVE2_PANEL_ACTIONS_PLAN.md): a scope="row" action's input starts from the target
        // row's OWN current data (freshly re-read, not whatever the client happens to have cached),
        // with the caller's body layered on top as overrides -- the same shape crossdocking.html's
        // hand-written Concluir/Cancelar used (`{...xd, situacao: 'Concluido'}`). Panel-scoped actions
        // (the default) are unaffected -- safeInput passes straight through. Covers conceptMutation
        // too (found live authoring G4's Cancelar/Confirmar actions): the real row button only ever
        // sends `{id}`, and conceptmutation's own save path treats a "data"-less body as the WHOLE
        // record to save -- without this merge, that would blank every other required field to null.
        // both before anything is read or written
        NamedQueryPermissions.denial(action, effectiveContext, permissionEvaluator).ifPresent(denied -> {
            throw new ConceptGatewayAccessDeniedException("PERMISSION_DENIED", denied);
        });
        requireActionRoles(panel, action, binding, safeInput, effectiveContext);
        Map<String, Object> effectiveInput =
                "flow".equals(binding) || "procedure".equals(binding) || "conceptmutation".equals(binding)
                        ? resolveRowScopedInput(panel, action, safeInput, effectiveContext)
                        : safeInput;
        int traceStart = traceStartIndex();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("endpointVersion", ENDPOINT_VERSION);
        response.put("surfaceType", "panel-runtime");
        response.put("operation", "executeAction");
        response.put("panelName", panel.name());
        response.put("actionName", action.name());
        response.put("binding", safe(action.binding()));
        response.put("tenantId", effectiveContext.tenantId());
        response.put("actorId", effectiveContext.actorId());
        response.put("ruleProfile", "interactive");
        response.put("governedDataAccess", "ConceptGateway");

        if ("procedure".equals(binding)) {
            ProcedureExecutionResult result = executeProcedure(action.procedure(), effectiveInput, effectiveContext);
            response.put("status", result.ok() ? "OK" : "FAILED");
            // Move 5 (docs/MOVE5_CLOSE_ALL_OPEN_PLAN.md, Wave 4 / Gap 7): resultAs="download" --
            // the procedure's own return value IS the file content (e.g. a generated CSV template),
            // "produce a file, stream it, persist nothing." RuntimeUiMetadataController inspects
            // resultAs/filename/contentType/result to build a real streamed file response instead of
            // the usual JSON envelope; a failed procedure still returns the normal JSON error shape
            // (there is no file to stream), matching every other binding's failure behavior.
            if (result.ok() && "download".equals(normalize(action.resultAs()))) {
                response.put("resultAs", "download");
                response.put("filename", safe(action.filename()));
                response.put("contentType", safe(action.contentType()));
                response.put("result", result.state().get("return"));
            } else {
                response.put("result", result);
            }
        } else if ("conceptquery".equals(binding)) {
            // REG-107 (Move 12 P1.5): mirrors loadDataSource's LC-P0 pushdown (:439-445) rather than
            // the unbounded ConceptGateway.list() this branch used before -- a declared-Panel ACTION
            // binding over a large concept was the one place that memory/scale fix didn't reach. This
            // binding declares no filter/query today (same "no declared filter" case a bare dataSource
            // hits), so the only difference from a raw list() is the pushed-down PANEL_ROW_CAP.
            String conceptName = firstNonBlank(action.concept(), primaryPanelConcept(panel));
            ConceptPage page = requireConceptGateway().query(
                    new ConceptQueryRequest(conceptName, new ConceptQuery(List.of(), List.of(), 0, PANEL_ROW_CAP)),
                    effectiveContext);
            response.put("status", "OK");
            response.put("result", page.items().stream().map(PanelRuntime::toRecordMap).toList());
        } else if ("conceptmutation".equals(binding)) {
            response.put("status", "OK");
            response.put("result", executeConceptMutation(action, panel, effectiveInput, effectiveContext));
        } else if ("flow".equals(binding)) {
            String flowName = action.flow();
            if (kernelFacade == null || !hasText(flowName)) {
                response.put("status", "UNSUPPORTED");
                response.put("result", Map.of(
                        "code", "PANEL_ACTION_BINDING_UNSUPPORTED",
                        "message", "Panel action binding is not executable by the supported runtime: flow"
                ));
            } else {
                // G1 (docs/MOVE1_PANEL_GAPS.md, REG-70): route through the same KernelFacade.executeFlow
                // the generated FlowExecutionController uses for /api/flows/{name}/execute, so row-level
                // authz/tenant isolation and async WAITING_EVENT semantics are identical -- not
                // re-implemented here. Do not synthesize a synchronous "OK" for a parked flow.
                ExecutionResult flowResult = kernelFacade.executeFlow(flowName, effectiveInput, effectiveContext);
                response.put("status", mapFlowStatus(flowResult));
                response.put("executionId", safe(flowResult.getExecutionId()));
                response.put("correlationId", safe(flowResult.getCorrelationId()));
                response.put("result", flowResultMap(flowResult));
            }
        } else {
            response.put("status", "UNSUPPORTED");
            response.put("result", Map.of(
                    "code", "PANEL_ACTION_BINDING_UNSUPPORTED",
                    "message", "Panel action binding is not executable by the supported runtime: " + action.binding()
            ));
        }
        response.put("gatewayTrace", traceSince(traceStart));
        return response;
    }

    private Map<String, Object> buildLayout(Map<String, Object> previewSupport) {
        Map<String, Object> layout = new LinkedHashMap<>();
        layout.put("tabs", previewSupport.getOrDefault("tabs", List.of()));
        layout.put("summaryFields", previewSupport.getOrDefault("summaryFields", List.of()));
        layout.put("listColumns", previewSupport.getOrDefault("listColumns", List.of()));
        layout.put("referencePickers", previewSupport.getOrDefault("referencePickers", List.of()));
        layout.put("defaultSort", stringValue(previewSupport.get("defaultSort")));
        layout.put("defaultGroup", stringValue(previewSupport.get("defaultGroup")));
        layout.put("displayMode", stringValue(previewSupport.get("displayMode")));
        return layout;
    }

    private Object loadDataSource(
            CompiledPanelDataSource dataSource,
            Map<String, Object> input,
            ExecutionContext context,
            String filterField,
            String filterValue
    ) {
        if (hasText(dataSource.procedure())) {
            try {
                ProcedureExecutionResult result = executeProcedure(dataSource.procedure(), input, context);
                return result.state().containsKey("return") ? result.state().get("return") : result.state();
            } catch (IllegalArgumentException | IllegalStateException ex) {
                return fallbackDataSource(
                        "PANEL_PROCEDURE_UNAVAILABLE",
                        "Panel procedure data source is unavailable; rendering fallback metadata instead.",
                        ex.getMessage()
                );
            }
        }
        String conceptName = resolveDataSourceConcept(dataSource);
        if (hasText(conceptName)) {
            if (conceptGateway == null) {
                return fallbackDataSource(
                        "CONCEPT_GATEWAY_UNAVAILABLE",
                        "Panel data source is unavailable; rendering fallback metadata instead.",
                        "ConceptGateway is required for executable panel data."
                );
            }
            Optional<CompiledQuery> query = resolveDataSourceQuery(dataSource);
            if (query.isPresent()) {
                Optional<String> denied = NamedQueryPermissions.denial(query.get(), context, permissionEvaluator);
                if (denied.isPresent()) {
                    throw new ConceptGatewayAccessDeniedException("PERMISSION_DENIED", denied.get());
                }
            }
            // LC-P0 scale half (MASTER_AI_PLATFORM_PROGRAMME_v2.md Wave 0): where/orderBy/limit are
            // pushed down through ConceptGateway.query -- the same pushdown DefaultProcedureExecutor's
            // runQuery step uses -- instead of fetching every row via list() and filtering in the JVM.
            // A declared Panel over a very large concept is no longer a memory event.
            List<ConceptQuery.Filter> filters = new ArrayList<>();
            if (hasText(filterField)) {
                filters.add(new ConceptQuery.Filter(filterField, ConceptQuery.Operator.EQ, filterValue));
            }
            // REG-357: the data source's declared params[] bind the query's own parameters[]. Before this the
            // query's where was compiled with no parameters at all, so every query using $params.x answered 500
            // when a panel read it, and panelDataSource.params was declared and carried but never acted on.
            List<CompiledQueryParameter> declaredParameters = query.map(CompiledQuery::parameters).orElse(List.of());
            filters.addAll(ConceptQueryPredicateCompiler.compile(
                    query.map(CompiledQuery::where).orElse(null),
                    declaredParameters,
                    bindPanelParameters(declaredParameters, dataSource.params())));
            List<ConceptQuery.Sort> sorts = ConceptQueryPredicateCompiler.compileOrderBy(
                    query.map(CompiledQuery::orderBy).orElse(List.of()));
            Integer declaredLimit = query.map(CompiledQuery::limit).orElse(null);
            int limit = declaredLimit != null && declaredLimit > 0 ? declaredLimit : PANEL_ROW_CAP;
            ConceptPage page = requireConceptGateway().query(
                    new ConceptQueryRequest(conceptName, new ConceptQuery(filters, sorts, 0, limit)), context);
            List<ConceptRecord> records = page.items();
            List<Map<String, Object>> rows = records.stream()
                    .map(PanelRuntime::toRecordMap)
                    .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
            return applyRowLoad(dataSource, rows, context);
        }
        return fallbackDataSource(
                "PANEL_DATASOURCE_UNBOUND",
                "Panel data source has no supported concept, query, or procedure binding.",
                ""
        );
    }

    /**
     * The values a panel data source supplies for its named query's declared parameters, coerced the way
     * {@code GET /api/queries/{name}} coerces them ({@link NamedQueryBinding}). A parameter the data source does
     * not supply and that has no {@code defaultExpression} is simply left unbound: {@code ConceptQueryPredicateCompiler}
     * then refuses it by name only when the query's {@code where} actually uses it, so a query that declares an
     * optional parameter the panel never fills keeps working exactly as before.
     */
    private static Map<String, Object> bindPanelParameters(
            List<CompiledQueryParameter> declared, Map<String, Object> supplied) {
        Map<String, Object> bound = new LinkedHashMap<>();
        for (CompiledQueryParameter parameter : declared) {
            try {
                bound.putAll(NamedQueryBinding.bind(name -> {
                    for (Map.Entry<String, Object> entry : supplied.entrySet()) {
                        if (entry.getKey().equalsIgnoreCase(name) && entry.getValue() != null) {
                            return String.valueOf(entry.getValue());
                        }
                    }
                    return null;
                }, List.of(parameter)));
            } catch (IllegalArgumentException notSupplied) {
                // left unbound on purpose: refused by name later, and only if the where uses it
            }
        }
        return bound;
    }

    /**
     * Move 6 Move C (docs/MOVE6_TYPED_SURFACE_PLAN.md §4): enriches rows via the data source's
     * declared {@code onRowLoad} procedure, if any -- distinct from {@code dataSource.procedure()}
     * above, which REPLACES the row source entirely; this ENRICHES rows the gateway already
     * produced. Enforces the batch guarantee in code, not review comments: the procedure's
     * returned {@code rows} must be the SAME length, in the SAME order, with the SAME id at every
     * index. A violation is a hard failure, never a silent truncation or reorder -- an onRowLoad
     * that quietly became N+1 or dropped a row would discredit the whole mechanism.
     *
     * <p>REG-377: the name is a flow (procedures became flows), so its answer reaches here as the result's
     * {@code return} -- the rows list itself, or the documented {@code {"rows": [...]}} object -- never as a
     * {@code rows} state key, which a flow's result does not have. Zero rows never run the flow at all: there is
     * nothing to enrich, and a page with no rows must be the empty list, not a flow instance and a failure.
     */
    private List<Map<String, Object>> applyRowLoad(
            CompiledPanelDataSource dataSource, List<Map<String, Object>> rows, ExecutionContext context) {
        if (!hasText(dataSource.onRowLoad()) || rows.isEmpty()) {
            return rows;
        }
        ProcedureExecutionResult result = executeProcedure(dataSource.onRowLoad(), Map.of("rows", rows), context);
        if (!result.ok()) {
            throw new IllegalStateException(
                    "Panel dataSource " + dataSource.name() + " onRowLoad procedure " + dataSource.onRowLoad()
                            + " failed: " + result.failureCode() + " " + result.failureMessage());
        }
        Object rawEnriched = result.state().get("return");
        if (rawEnriched instanceof Map<?, ?> rowsObject && rowsObject.containsKey("rows")) {
            rawEnriched = rowsObject.get("rows");
        }
        if (!(rawEnriched instanceof List<?> enrichedList)) {
            throw new IllegalStateException(
                    "Panel dataSource " + dataSource.name() + " onRowLoad procedure " + dataSource.onRowLoad()
                            + " must return a \"rows\" list; got: "
                            + (rawEnriched == null ? "nothing" : rawEnriched.getClass().getSimpleName()));
        }
        if (enrichedList.size() != rows.size()) {
            throw new IllegalStateException(
                    "Panel dataSource " + dataSource.name() + " onRowLoad procedure " + dataSource.onRowLoad()
                            + " violated the row-identity guarantee: expected " + rows.size() + " row(s), got "
                            + enrichedList.size() + " -- enrichment must add fields, never reorder/add/drop rows");
        }
        List<Map<String, Object>> enrichedRows = new ArrayList<>(enrichedList.size());
        for (int i = 0; i < rows.size(); i++) {
            Object originalId = rows.get(i).get("id");
            Object enrichedItem = enrichedList.get(i);
            if (!(enrichedItem instanceof Map<?, ?> enrichedMap)) {
                throw new IllegalStateException(
                        "Panel dataSource " + dataSource.name() + " onRowLoad procedure " + dataSource.onRowLoad()
                                + " row[" + i + "] is not an object");
            }
            Object enrichedId = enrichedMap.get("id");
            if (!java.util.Objects.equals(originalId, enrichedId)) {
                throw new IllegalStateException(
                        "Panel dataSource " + dataSource.name() + " onRowLoad procedure " + dataSource.onRowLoad()
                                + " violated the row-identity guarantee at row[" + i + "]: expected id "
                                + originalId + ", got " + enrichedId
                                + " -- enrichment must preserve row order and identity");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> enrichedRow = (Map<String, Object>) enrichedMap;
            enrichedRows.add(enrichedRow);
        }
        return enrichedRows;
    }

    /** {@link #panelActions} without what the caller would be refused: the screen offers none. */
    private List<Map<String, Object>> offeredActions(CompiledPanel panel, ExecutionContext context) {
        AggregateRuntime.RoleGate gate = roleGates.apply(context);
        List<Map<String, Object>> actions = new ArrayList<>(panelActions(panel, context, modelHolder.get()));
        Set<String> locked = panel.actions().stream()
                .filter(action -> NamedQueryPermissions.denial(action, context, permissionEvaluator).isPresent())
                .map(action -> safe(action.name()))
                .collect(java.util.stream.Collectors.toSet());
        actions.removeIf(action -> locked.contains(String.valueOf(action.get("name"))));
        Set<String> copiesRow = panel.actions().stream()
                .filter(action -> copiesRowIntoAnotherConcept(panel, action))
                .map(action -> safe(action.name()))
                .collect(java.util.stream.Collectors.toSet());
        actions.removeIf(action -> {
            if (!"conceptmutation".equals(normalize(String.valueOf(action.get("binding"))))) {
                return false;
            }
            String concept = firstNonBlank(String.valueOf(action.get("concept")), primaryPanelConcept(panel));
            if (!hasText(concept)) {
                return false;
            }
            if ("delete".equals(normalize(String.valueOf(action.get("operation"))))) {
                return !gate.permits(concept, "DELETE");
            }
            if (!"row".equalsIgnoreCase(String.valueOf(action.get("scope")))) {
                return !gate.permits(concept, "CREATE");
            }
            // a row copied into another concept is new there the first time, and rewritten after that
            boolean copied = copiesRow.contains(String.valueOf(action.get("name")));
            return !gate.permits(concept, "UPDATE") && !(copied && gate.permits(concept, "CREATE"));
        });
        return actions;
    }

    /** The concept a row action takes its row from; blank for any other action. */
    private String rowConcept(CompiledPanel panel, CompiledPanelAction action) {
        CompiledPanelDataSource source =
                "row".equalsIgnoreCase(action.scope()) ? findDataSource(panel, action.dataSource()) : null;
        return source == null ? "" : resolveDataSourceConcept(source);
    }

    private boolean copiesRowIntoAnotherConcept(CompiledPanel panel, CompiledPanelAction action) {
        String from = rowConcept(panel, action);
        return hasText(from) && !from.equalsIgnoreCase(firstNonBlank(action.concept(), primaryPanelConcept(panel)));
    }

    private Map<String, Object> dataSourceSummary(
            CompiledPanelDataSource dataSource, Object value, ExecutionContext context) {
        boolean fallback = isFallbackDataSource(value);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("name", safe(dataSource.name()));
        summary.put("concept", safe(resolveDataSourceConcept(dataSource)));
        summary.put("query", safe(dataSource.query()));
        summary.put("procedure", safe(dataSource.procedure()));
        summary.put("parentDataSource", safe(dataSource.parentDataSource()));
        summary.put("childField", safe(dataSource.childField()));
        // LIFT-ROWOPS-P2: the client add/delete-row UI is gated entirely off this declared list --
        // no rowOps means no add/delete control is rendered for this dataSource. An operation the role is refused
        // is left out of it.
        String rowConcept = resolveDataSourceConcept(dataSource);
        AggregateRuntime.RoleGate gate = roleGates.apply(context);
        summary.put("rowOps", dataSource.rowOps().stream()
                .filter(op -> !hasText(rowConcept)
                        || gate.permits(rowConcept, "delete".equalsIgnoreCase(op) ? "DELETE" : "CREATE"))
                .toList());
        summary.put("addFormFields", dataSource.addFormFields());
        // WMS-16: gates the client-side sum-and-render footer in renderDeclaredColumnsTable --
        // absent means no footer, same declared-or-nothing convention as rowOps/addFormFields above.
        summary.put("totalField", safe(dataSource.totalField()));
        summary.put("recordCount", value instanceof Collection<?> collection ? collection.size() : 0);
        summary.put("fallback", fallback);
        if (fallback && value instanceof Map<?, ?> fallbackMap) {
            summary.put("fallbackCode", safe(String.valueOf(fallbackMap.get("code"))));
        }
        return summary;
    }

    // Parent records have the toRecordMap shape {tenantId, concept, id, data}; "id" lives at the top level,
    // every other field lives one level down under "data".
    private static String resolveRecordFieldValue(Map<String, Object> record, String field) {
        Object value = "id".equals(field) ? record.get("id") : dataMap(record).get(field);
        return value == null ? null : String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dataMap(Map<String, Object> record) {
        Object data = record.get("data");
        return data instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    // Evaluate the panel's declared computed columns (metadata.computed = [{col, expr}]) against each
    // loaded row and fold the derived values into that row's data. Expressions are parsed once; a per-row
    // evaluation failure leaves the column absent rather than failing the whole page load.
    @SuppressWarnings("unchecked")
    private static void applyComputedColumns(CompiledPanel panel, Map<String, Object> data) {
        Object computedMeta = panel.metadata() == null ? null : panel.metadata().get("computed");
        if (!(computedMeta instanceof List<?> computedList) || computedList.isEmpty()) {
            return;
        }
        List<Map.Entry<String, ComputedExpression.Node>> compiled = new ArrayList<>();
        for (Object item : computedList) {
            if (!(item instanceof Map<?, ?> entry)) {
                continue;
            }
            Object col = entry.get("col");
            Object expr = entry.get("expr");
            if (col == null || expr == null) {
                continue;
            }
            try {
                compiled.add(Map.entry(col.toString(), ComputedExpression.parse(expr.toString())));
            } catch (ComputedExpression.ExpressionException ignored) {
                // invalid expression already surfaced by SemanticValidator; skip at runtime
            }
        }
        if (compiled.isEmpty()) {
            return;
        }
        for (Object value : data.values()) {
            if (!(value instanceof List<?> rows)) {
                continue;
            }
            for (Object rowObj : rows) {
                if (!(rowObj instanceof Map<?, ?> rawRow)) {
                    continue;
                }
                Map<String, Object> row = (Map<String, Object>) rawRow;
                Map<String, Object> fields = dataMap(row);
                Map<String, Object> vars = new LinkedHashMap<>(fields);
                vars.put("id", row.get("id"));
                Map<String, Object> augmented = new LinkedHashMap<>(fields);
                for (Map.Entry<String, ComputedExpression.Node> c : compiled) {
                    try {
                        augmented.put(c.getKey(), c.getValue().eval(vars));
                    } catch (RuntimeException ignored) {
                        // leave the computed column absent on evaluation failure
                    }
                }
                row.put("data", augmented);
            }
        }
    }

    private static String mapFlowStatus(ExecutionResult result) {
        if (result == null || result.getStatus() == null) {
            return "FAILED";
        }
        return switch (result.getStatus()) {
            case OK -> "OK";
            case WAITING_EVENT -> "WAITING";
            default -> "FAILED";
        };
    }

    private static Map<String, Object> flowResultMap(ExecutionResult result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("executionId", safe(result.getExecutionId()));
        out.put("correlationId", safe(result.getCorrelationId()));
        out.put("flowName", safe(result.getFlowName()));
        out.put("status", result.getStatus() == null ? "" : result.getStatus().name());
        out.put("output", result.getOutput());
        if (result.getError() != null) {
            out.put("error", result.getError());
        }
        if (result.getErrorCode() != null) {
            out.put("errorCode", result.getErrorCode());
        }
        return out;
    }

    private Object executeConceptMutation(
            CompiledPanelAction action,
            CompiledPanel panel,
            Map<String, Object> input,
            ExecutionContext context
    ) {
        String conceptName = firstNonBlank(action.concept(), primaryPanelConcept(panel));
        String operation = normalize(firstNonBlank(action.operation(), "save"));
        String id = stringValue(input.get("id"));
        if (id.isBlank()) {
            id = UUID.randomUUID().toString();
        }
        if ("delete".equals(operation)) {
            requireConceptGateway().delete(new ConceptReadRequest(conceptName, id, null), context);
            return Map.of("deleted", true, "concept", conceptName, "id", id);
        }
        Map<String, Object> data = castMap(input.get("data"));
        if (data.isEmpty()) {
            // G2/G4 (docs/MOVE2_PANEL_ACTIONS_PLAN.md): found live authoring InventarioHistoricoPanel's
            // Confirmar action -- ConceptGatewaySemanticPolicy validates every declared concept field,
            // including "id" itself (required:true on every concept), against this data map. Keeping
            // "id" out of it (as this branch used to) meant any flat, "data"-less body -- exactly what
            // resolveRowScopedInput now feeds this method for a scope="row" conceptMutation action --
            // failed with "Required concept field is missing: <Concept>.id" every time.
            data = new LinkedHashMap<>(input);
        } else {
            data = new LinkedHashMap<>(data);
        }
        // Found live verifying an aggregate root's auto-synthesized "new" action (AutoPanelExpander
        // .newRecordAction, binding conceptMutation/create) in a real browser: its client call sends a
        // genuinely empty body ({}), which is panel-scoped -- not row-scoped -- so resolveRowScopedInput
        // never runs and neither branch above ever puts anything in `data`. The `id` generated just
        // above stayed a constructor-only argument to ConceptWriteRequest, never joining `data` itself,
        // so ConceptGatewaySemanticPolicy's required-field check (which only ever looks at `data`, never
        // at the request's separate `id`) rejected every such create with "Required concept field is
        // missing: <Concept>.id" -- the same class of gap G2/G4 fixed for the row-scoped case, just
        // unreached until an aggregate-root Selection's "New" button was actually clicked. Setting it
        // unconditionally (not just when absent) also protects a data-carrying caller who reuses this
        // freshly-generated id as the record's own id.
        data.put("id", id);
        ConceptRecord saved = requireConceptGateway().save(new ConceptWriteRequest(conceptName, id, null, data), context);
        return toRecordMap(saved);
    }

    /** LIST on every concept the panel reads by itself (a procedure data source answers to flow rules). */
    private void requireListRoles(CompiledPanel panel, ExecutionContext context) {
        AggregateRuntime.RoleGate gate = roleGates.apply(context);
        for (CompiledPanelDataSource dataSource : panel.dataSources()) {
            String concept = hasText(dataSource.procedure()) ? "" : resolveDataSourceConcept(dataSource);
            if (hasText(concept)) {
                gate.require(concept, "LIST");
            }
        }
    }

    /**
     * What an action reads or writes itself, asked as the CRUD routes would ask it. A flow or procedure answers to
     * flow rules; what the panel reads to hand it a row does not.
     */
    private void requireActionRoles(
            CompiledPanel panel,
            CompiledPanelAction action,
            String binding,
            Map<String, Object> input,
            ExecutionContext context
    ) {
        AggregateRuntime.RoleGate gate = roleGates.apply(context);
        boolean rowRead = "row".equalsIgnoreCase(action.scope())
                && ("flow".equals(binding) || "procedure".equals(binding) || "conceptmutation".equals(binding));
        String rowConcept = rowRead ? rowConcept(panel, action) : "";
        String concept = "conceptquery".equals(binding) || "conceptmutation".equals(binding)
                ? firstNonBlank(action.concept(), primaryPanelConcept(panel))
                : "";
        // a row copied from one concept into another, or handed to a flow, is read
        if (hasText(rowConcept) && !rowConcept.equalsIgnoreCase(concept)) {
            gate.require(rowConcept, "READ");
        }
        if (!hasText(concept)) {
            return;
        }
        if ("conceptquery".equals(binding)) {
            gate.require(concept, "LIST");
        } else if ("delete".equals(normalize(firstNonBlank(action.operation(), "save")))) {
            gate.require(concept, "DELETE");
        } else {
            requireSaveRole(concept, stringValue(input.get("id")), context, gate);
        }
    }

    /**
     * {@link #executeConceptMutation}'s save: a stored record is rewritten, any other is new. A row copied from
     * another concept keeps its id, so a named id says nothing by itself. The record is looked for without its own
     * read rule: the save would overwrite one this caller cannot see, and that needs UPDATE.
     */
    private void requireSaveRole(
            String concept, String id, ExecutionContext context, AggregateRuntime.RoleGate gate) {
        boolean stored = !id.isBlank() && conceptGateway != null
                && conceptGateway.readForLabel(new ConceptReadRequest(concept, id, null), context).isPresent();
        gate.require(concept, stored ? "UPDATE" : "CREATE");
    }

    /**
     * LIFT-ROWOPS-P3: creates a row in a declared Panel dataSource that opted into
     * {@code rowOps: [add]}. For a nested (child) dataSource, {@code input.parentId} is required
     * and gets written into the child's FK ({@code childField}) automatically -- the same
     * parent-binding a Workbench child row gets from {@code AggregateRuntime.commitCollections},
     * just for a single row instead of a whole draft tree. Tenant scoping is enforced by
     * {@link ConceptGateway} itself (a null request tenantId falls back to the caller's own
     * context tenant), the same as every other panel/aggregate write in this class.
     */
    public Map<String, Object> createRow(
            String panelName,
            String dataSourceName,
            Map<String, Object> input,
            ExecutionContext context
    ) {
        CompiledPanel panel = requirePanel(panelName);
        CompiledPanelDataSource dataSource = requireDataSource(panel, dataSourceName);
        if (!dataSource.supportsAdd()) {
            throw new IllegalArgumentException(
                    "Panel " + panel.name() + " dataSource " + dataSource.name() + " does not support add");
        }
        String conceptName = resolveDataSourceConcept(dataSource);
        if (!hasText(conceptName)) {
            throw new IllegalStateException(
                    "Panel " + panel.name() + " dataSource " + dataSource.name() + " has no concept to create against");
        }
        ExecutionContext effectiveContext = interactiveContext(context);
        roleGates.apply(effectiveContext).require(conceptName, "CREATE");
        Map<String, Object> safeInput = safeInput(input);

        Map<String, Object> data = castMap(safeInput.get("data"));
        if (data.isEmpty()) {
            data = new LinkedHashMap<>(safeInput);
            data.remove("id");
            data.remove("parentId");
        } else {
            data = new LinkedHashMap<>(data);
        }

        if (hasText(dataSource.parentDataSource())) {
            String parentId = stringValue(safeInput.get("parentId"));
            if (parentId.isBlank()) {
                throw new IllegalArgumentException(
                        "Panel " + panel.name() + " dataSource " + dataSource.name()
                                + " is a child dataSource; parentId is required to create a row");
            }
            data.put(dataSource.childField(), parentId);
        }

        String id = UUID.randomUUID().toString();
        data.put("id", id); // the gateway requires the id field present in the write payload
        ConceptRecord saved = requireConceptGateway().save(new ConceptWriteRequest(conceptName, id, null, data), effectiveContext);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("endpointVersion", ENDPOINT_VERSION);
        response.put("surfaceType", "panel-runtime");
        response.put("operation", "createRow");
        response.put("panelName", panel.name());
        response.put("dataSourceName", dataSource.name());
        response.put("status", "OK");
        response.put("result", toRecordMap(saved));
        return response;
    }

    /**
     * LIFT-ROWOPS-P3: deletes a row from a declared Panel dataSource that opted into
     * {@code rowOps: [delete]}.
     */
    public Map<String, Object> deleteRow(
            String panelName,
            String dataSourceName,
            String id,
            ExecutionContext context
    ) {
        CompiledPanel panel = requirePanel(panelName);
        CompiledPanelDataSource dataSource = requireDataSource(panel, dataSourceName);
        if (!dataSource.supportsDelete()) {
            throw new IllegalArgumentException(
                    "Panel " + panel.name() + " dataSource " + dataSource.name() + " does not support delete");
        }
        String conceptName = resolveDataSourceConcept(dataSource);
        if (!hasText(conceptName)) {
            throw new IllegalStateException(
                    "Panel " + panel.name() + " dataSource " + dataSource.name() + " has no concept to delete against");
        }
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("id must be non-blank");
        }
        String rowId = id.trim();
        ExecutionContext effectiveContext = interactiveContext(context);
        roleGates.apply(effectiveContext).require(conceptName, "DELETE");
        ConceptGateway gateway = requireConceptGateway();
        // Confirm the row is visible in the caller's own tenant before deleting. Without this, a
        // delete for a row owned by another tenant scopes to the caller's (empty) tenant, deletes
        // nothing, yet still reports deleted:true -- a silent, misleading no-op. Reading first makes
        // the panel delete tenant-safe and truthful: a row the caller cannot see cannot be deleted,
        // and the caller is told so explicitly instead of receiving a false success.
        if (gateway.read(new ConceptReadRequest(conceptName, rowId, null), effectiveContext).isEmpty()) {
            throw new IllegalArgumentException(
                    "No " + conceptName + " row '" + rowId + "' is visible to this tenant to delete");
        }
        gateway.delete(new ConceptReadRequest(conceptName, rowId, null), effectiveContext);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("endpointVersion", ENDPOINT_VERSION);
        response.put("surfaceType", "panel-runtime");
        response.put("operation", "deleteRow");
        response.put("panelName", panel.name());
        response.put("dataSourceName", dataSource.name());
        response.put("status", "OK");
        response.put("result", Map.of("deleted", true, "concept", conceptName, "id", rowId));
        return response;
    }

    private static CompiledPanelDataSource requireDataSource(CompiledPanel panel, String dataSourceName) {
        if (dataSourceName == null || dataSourceName.isBlank()) {
            throw new IllegalArgumentException("dataSourceName must be non-blank");
        }
        for (CompiledPanelDataSource dataSource : panel.dataSources()) {
            if (dataSourceName.trim().equalsIgnoreCase(dataSource.name())) {
                return dataSource;
            }
        }
        throw new IllegalArgumentException("Panel dataSource not found: " + dataSourceName);
    }

    private ProcedureExecutionResult executeProcedure(
            String procedureName,
            Map<String, Object> input,
            ExecutionContext context
    ) {
        return procedureRunner.execute(procedureName, input, context);
    }

    // P5: the root concept's widget-relevant field types -- "boolean" (header renders a checkbox) and
    // "file" (thumbnail + upload button) -- so the workbench header is not a row of text boxes showing
    // "[object Object]" for a stored file handle. Read live from the model, never baked into metadata.
    private String rootConceptOf(String aggregateName) {
        CompiledModel model = modelHolder.get();
        if (model == null || aggregateName.isBlank()) {
            return "";
        }
        return model.getAggregates().stream()
                .filter(candidate -> aggregateName.equals(candidate.name()))
                .map(found -> found.root() == null ? "" : found.root())
                .findFirst()
                .orElse("");
    }

    private Map<String, Object> headerFieldTypes(String rootConcept) {
        Map<String, Object> types = new LinkedHashMap<>();
        CompiledModel model = modelHolder.get();
        if (model == null || rootConcept.isBlank()) {
            return types;
        }
        model.findConcept(rootConcept)
                .ifPresent(concept -> concept.getFields().forEach(field -> {
                    String type = field.getDslType() == null ? "" : field.getDslType();
                    if ("boolean".equals(type) || "file".equals(type)) {
                        types.put(field.getName(), type);
                    }
                }));
        return types;
    }

    // Serve an aggregate Workbench: the metadata.workbench descriptor (header/sections/bands) plus,
    // when a root id is supplied, the nested aggregate tree loaded via AggregateRuntime (P0). With no
    // id (e.g. the "new" route) only the descriptor is returned so the client can render an empty shell.
    private Map<String, Object> loadWorkbench(CompiledPanel panel, Map<String, Object> input, ExecutionContext context) {
        Map<String, Object> workbench = castMap(panel.metadata().get("workbench"));
        String aggregate = stringValue(workbench.get("aggregate"));
        String rootId = stringValue(input.get("id"));

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("endpointVersion", ENDPOINT_VERSION);
        response.put("surfaceType", "panel-runtime");
        response.put("operation", "loadWorkbench");
        response.put("panelName", panel.name());
        response.put("route", safe(panel.route()));
        response.put("title", safe(panel.title()));
        response.put("tenantId", context.tenantId());
        response.put("actorId", context.actorId());
        response.put("aggregate", aggregate);
        response.put("workbench", workbench);
        String rootConcept = rootConceptOf(aggregate);
        response.put("rootConcept", rootConcept);
        response.put("headerFieldTypes", headerFieldTypes(rootConcept));
        if (!rootConcept.isBlank()
                && !roleGates.apply(context).permits(rootConcept, rootId.isBlank() ? "CREATE" : "UPDATE")) {
            response.put("mayWrite", false); // the workbench opens read-only: Save would be refused
        }

        if (rootId.isBlank()) {
            response.put("data", Map.of());
        } else if (aggregateRuntime == null) {
            response.put("data", Map.of());
            response.put("dataError", "Aggregate runtime is not configured.");
        } else {
            try {
                response.put("data", aggregateRuntime.load(aggregate, rootId, context, roleGates.apply(context)));
            } catch (IllegalArgumentException ex) {
                response.put("data", Map.of());
                response.put("dataError", ex.getMessage());
            }
        }
        return response;
    }

    private CompiledPanel requirePanel(String panelName) {
        CompiledModel model = modelHolder.get();
        if (model == null) {
            throw new IllegalStateException("Compiled model is required for executable panels.");
        }
        String requested = requirePanelName(panelName);
        for (CompiledPanel panel : model.getPanels()) {
            if (requested.equalsIgnoreCase(panel.name()) || requested.equalsIgnoreCase(panel.route())) {
                return panel;
            }
        }
        throw new IllegalArgumentException("Panel not found: " + panelName);
    }

    private static CompiledPanelAction requireAction(CompiledPanel panel, String actionName) {
        if (actionName == null || actionName.isBlank()) {
            throw new IllegalArgumentException("actionName must be non-blank");
        }
        for (CompiledPanelAction action : panel.actions()) {
            if (actionName.trim().equalsIgnoreCase(action.name())) {
                return action;
            }
        }
        throw new IllegalArgumentException("Panel action not found: " + actionName);
    }

    private String resolveDataSourceConcept(CompiledPanelDataSource dataSource) {
        if (hasText(dataSource.concept())) {
            return dataSource.concept();
        }
        return resolveDataSourceQuery(dataSource).map(CompiledQuery::concept).orElse("");
    }

    private Optional<CompiledQuery> resolveDataSourceQuery(CompiledPanelDataSource dataSource) {
        CompiledModel model = modelHolder.get();
        if (model == null || !hasText(dataSource.query())) {
            return Optional.empty();
        }
        return model.getQueries().stream()
                .filter(item -> dataSource.query().equalsIgnoreCase(item.name()))
                .findFirst();
    }


    /**
     * G2 (docs/MOVE2_PANEL_ACTIONS_PLAN.md): resolves the effective flow/procedure input for a
     * panel action. {@code scope: "row"} re-reads the target row fresh from its declared dataSource
     * (by id) and layers the caller's body on top as overrides; {@code scope: "panel"} (the default)
     * passes the caller's body through unchanged, so every action declared before this existed
     * behaves exactly as before.
     */
    private Map<String, Object> resolveRowScopedInput(
            CompiledPanel panel,
            CompiledPanelAction action,
            Map<String, Object> safeInput,
            ExecutionContext context
    ) {
        if (!"row".equalsIgnoreCase(action.scope())) {
            return safeInput;
        }
        String id = stringValue(safeInput.get("id"));
        if (id.isBlank()) {
            throw new IllegalArgumentException(
                    "Panel action '" + action.name() + "' is scope=\"row\" and requires an 'id' in the request body.");
        }
        CompiledPanelDataSource dataSource = findDataSource(panel, action.dataSource());
        if (dataSource == null) {
            throw new IllegalStateException(
                    "Panel action '" + action.name() + "' declares dataSource '" + action.dataSource()
                            + "' which was not found on panel '" + panel.name() + "'.");
        }
        String conceptName = resolveDataSourceConcept(dataSource);
        Map<String, Object> merged = new LinkedHashMap<>();
        if (hasText(conceptName)) {
            requireConceptGateway().read(new ConceptReadRequest(conceptName, id, null), context)
                    .ifPresent(record -> merged.putAll(record.data()));
        }
        merged.putAll(safeInput);
        merged.put("id", id);
        return Collections.unmodifiableMap(merged);
    }

    private static CompiledPanelDataSource findDataSource(CompiledPanel panel, String dataSourceName) {
        if (!hasText(dataSourceName)) {
            return null;
        }
        for (CompiledPanelDataSource dataSource : panel.dataSources()) {
            if (dataSourceName.trim().equalsIgnoreCase(dataSource.name())) {
                return dataSource;
            }
        }
        return null;
    }

    private String primaryPanelConcept(CompiledPanel panel) {
        for (CompiledPanelDataSource dataSource : panel.dataSources()) {
            String concept = resolveDataSourceConcept(dataSource);
            if (hasText(concept)) {
                return concept;
            }
        }
        return "";
    }

    private ConceptGateway requireConceptGateway() {
        if (conceptGateway == null) {
            throw new IllegalStateException("ConceptGateway is required for executable panels.");
        }
        return conceptGateway;
    }

    private int traceStartIndex() {
        return conceptGateway == null ? 0 : conceptGateway.explain().size();
    }

    private List<ConceptGatewayTraceRecord> traceSince(int startIndex) {
        if (conceptGateway == null) {
            return List.of();
        }
        List<ConceptGatewayTraceRecord> traces = conceptGateway.explain();
        if (startIndex <= 0) {
            return List.copyOf(traces);
        }
        if (startIndex >= traces.size()) {
            return List.of();
        }
        return List.copyOf(traces.subList(startIndex, traces.size()));
    }

    private static List<Map<String, Object>> panelFields(CompiledPanel panel) {
        List<Map<String, Object>> fields = new ArrayList<>();
        if (panel.layout() != null) {
            for (String field : panel.layout().fields()) {
                fields.add(Map.of("field", field));
            }
        }
        return List.copyOf(fields);
    }

    /** R5.6: {@code binding.ui().getLabel()}/{@code getLabelLocales()} is one of the 12 compiled
     * AST/Compiled pairs R5.6 threaded a per-locale map through, resolved here (via {@code context})
     * because this is a TYPED read path -- unlike {@code RuntimeMetadataService}'s raw-JSON catalogs,
     * there is no {@code labelLocales} sibling key to strip; the map lives on the compiled object
     * itself and never reaches the response at all. {@code context == null} (the no-locale-requested
     * case, and every existing caller before this) resolves to {@code getLabel()} unchanged, since
     * {@link LabelResolver#resolve(String, java.util.Map, ExecutionContext)} returns the default text
     * verbatim for a null context -- so a plain-string-labeled model is unaffected. */
    private static List<Map<String, Object>> panelFieldBindings(CompiledPanel panel, ExecutionContext context) {
        List<Map<String, Object>> bindings = new ArrayList<>();
        for (CompiledPanelFieldBinding binding : panel.fieldBindings()) {
            String source = safe(binding.source());
            int dot = source.indexOf('.');
            String dataSource = dot > 0 ? source.substring(0, dot) : "";
            String sourceField = dot > 0 ? source.substring(dot + 1) : (source.isBlank() ? safe(binding.field()) : source);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("field", safe(binding.field()));
            item.put("dataSource", dataSource);
            item.put("sourceField", sourceField);
            item.put("editable", binding.editable());
            item.put("label", binding.ui() == null
                    ? ""
                    : LabelResolver.resolve(safe(binding.ui().getLabel()), binding.ui().getLabelLocales(), context));
            item.put("order", binding.ui() == null ? null : binding.ui().getOrder());
            bindings.add(item);
        }
        return List.copyOf(bindings);
    }

    /** R5.6: same locale-resolution contract as {@link #panelFieldBindings} above, for
     * {@code CompiledPanelAction.label()}/{@code labelLocales()} (a panel button's own label). */
    private static List<Map<String, Object>> panelActions(CompiledPanel panel, ExecutionContext context, CompiledModel model) {
        List<Map<String, Object>> actions = new ArrayList<>();
        for (CompiledPanelAction action : panel.actions()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", safe(action.name()));
            item.put("label", LabelResolver.resolve(safe(action.label()), action.labelLocales(), context));
            item.put("binding", safe(action.binding()));
            item.put("procedure", safe(action.procedure()));
            item.put("concept", safe(action.concept()));
            item.put("operation", safe(action.operation()));
            item.put("scope", safe(action.scope()));
            item.put("dataSource", safe(action.dataSource()));
            // G2: row-scoped buttons (rendered from THIS live response's entry.actions, not the
            // boot-time manifest) need visibleWhen/enabledWhen too, to gate per row -- e.g.
            // "situacao == 'Ativo'". Previously absent here because only the boot-time manifest
            // (BusinessUiEmitter) carried them, for the panel-header loop alone.
            item.put("visibleWhen", safe(action.visibleWhen()));
            item.put("enabledWhen", safe(action.enabledWhen()));
            item.put("inputFields", action.inputFields());
            // WMS-15: a binding:"flow" action inherits its client-side confirmation gate from the
            // invoked flow's own declared `action.confirmationText` (actionMetadata was already
            // parsed/compiled/round-tripped for flows -- see CompiledFlow.getAction -- but nothing
            // ever read it back out until now). Declared on the flow rather than the panel action so
            // any invoker (this panel button, a future one, a direct API caller's own UI) shares one
            // confirmation text instead of redeclaring it per binding site.
            String confirmationText = flowConfirmationText(model, action);
            if (confirmationText != null) {
                item.put("confirmationText", confirmationText);
            }
            actions.add(item);
        }
        return List.copyOf(actions);
    }

    private static String flowConfirmationText(CompiledModel model, CompiledPanelAction action) {
        if (model == null || !"flow".equalsIgnoreCase(safe(action.binding())) || action.flow() == null || action.flow().isBlank()) {
            return null;
        }
        for (CompiledFlow flow : model.getFlows()) {
            if (action.flow().equals(flow.getName())) {
                CompiledActionMetadata flowAction = flow.getAction();
                if (flowAction != null && flowAction.getConfirmationText() != null && !flowAction.getConfirmationText().isBlank()) {
                    return flowAction.getConfirmationText();
                }
                return null;
            }
        }
        return null;
    }

    private static String requireConceptName(String conceptName) {
        if (conceptName == null || conceptName.isBlank()) {
            throw new IllegalArgumentException("conceptName must be non-blank");
        }
        return conceptName.trim();
    }

    private static String requirePanelName(String panelName) {
        if (panelName == null || panelName.isBlank()) {
            throw new IllegalArgumentException("panelName must be non-blank");
        }
        return panelName.trim();
    }

    private static List<Map<String, Object>> castItems(Object value) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (value instanceof Collection<?> collection) {
            for (Object item : collection) {
                out.add(castMap(item));
            }
        }
        return List.copyOf(out);
    }

    private static Map<String, Object> castMap(Object value) {
        if (value instanceof Map<?, ?> rawMap) {
            Map<String, Object> normalized = new LinkedHashMap<>();
            rawMap.forEach((key, item) -> normalized.put(String.valueOf(key), item));
            return normalized;
        }
        return new LinkedHashMap<>();
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static Map<String, Object> safeInput(Map<String, Object> input) {
        return input == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(input));
    }

    private static Map<String, Object> fallbackDataSource(String code, String message, String detail) {
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("fallback", true);
        fallback.put("status", "UNAVAILABLE");
        fallback.put("code", safe(code));
        fallback.put("message", safe(message));
        fallback.put("detail", safe(detail));
        return Map.copyOf(fallback);
    }

    private static boolean isFallbackDataSource(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return false;
        }
        return Boolean.TRUE.equals(map.get("fallback"));
    }

    private static ExecutionContext interactiveContext(ExecutionContext context) {
        ExecutionContext effective = context == null ? ExecutionContext.anonymous() : context;
        return effective.withTag("executionMode", "interactive");
    }

    private static Map<String, Object> toRecordMap(ConceptRecord record) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantId", record.tenantId());
        out.put("concept", record.conceptName());
        out.put("id", record.id());
        out.put("data", record.data());
        return out;
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        return second == null ? "" : second.trim();
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase();
    }

    private static String normalized(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isBlank() ? null : trimmed;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }
}
