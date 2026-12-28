package com.finalexec.api;

import com.finalexec.npdev.service.AggregateActionNotAllowedException;
import com.finalexec.npdev.service.AggregateCommitVetoException;
import com.finalexec.npdev.service.AggregateRuntime;
import com.finalexec.npdev.service.CrudRoleGate;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGatewaySemanticException;
import com.npdev.kernel.concepts.ConceptStoreUniqueViolationException;
import com.npdev.runtime.support.GeneratedCrudRuntimeSupport;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Read and commit a declared aggregate as a nested tree.
 * {@code GET /api/runtime/aggregate/{name}/{rootId}} loads;
 * {@code POST /api/runtime/aggregate/{name}} commits a draft tree. See ADR-0004 / P0 / P4.
 */
@RestController
@RequestMapping({"/api/v1/runtime/aggregate", "/api/runtime/aggregate"})
public class AggregateApiController {

    private final RuntimeContextService runtimeContextService;
    private final AggregateRuntime aggregateRuntime;
    // The gateway's own evaluator is allow-all: the role gate of the generated CRUD routes is applied here, or a role
    // those routes refuse could read, create, change or delete the same rows through the aggregate.
    private final GeneratedCrudRuntimeSupport crudSupport;

    /** No aggregate runtime: every route answers 503. */
    public AggregateApiController(RuntimeContextService runtimeContextService) {
        this(runtimeContextService, null, null);
    }

    /** No shorter constructor with a runtime on purpose: every caller states its role gate. */
    @Autowired
    public AggregateApiController(
            RuntimeContextService runtimeContextService,
            AggregateRuntime aggregateRuntime,
            GeneratedCrudRuntimeSupport crudSupport
    ) {
        this.runtimeContextService = runtimeContextService;
        this.aggregateRuntime = aggregateRuntime;
        this.crudSupport = crudSupport;
    }

    @GetMapping("/{aggregateName}/{rootId}")
    public ResponseEntity<Map<String, Object>> load(
            HttpServletRequest request,
            @PathVariable String aggregateName,
            @PathVariable String rootId
    ) {
        try {
            ExecutionContext context = currentContext(request);
            return ResponseEntity.ok(
                    requireAggregateRuntime().load(aggregateName, rootId, context, roleGate()));
        } catch (ResponseStatusException ex) {
            return refused(ex);
        } catch (IllegalArgumentException ex) {
            return errorBody(HttpStatus.NOT_FOUND, ex.getMessage());
        } catch (IllegalStateException ex) {
            return errorBody(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
        }
    }

    @PostMapping("/{aggregateName}")
    public ResponseEntity<Map<String, Object>> commit(
            HttpServletRequest request,
            @PathVariable String aggregateName,
            @RequestBody(required = false) Map<String, Object> draft
    ) {
        try {
            ExecutionContext context = currentContext(request);
            return ResponseEntity.ok(
                    requireAggregateRuntime().commit(aggregateName, draft, context, roleGate()));
        } catch (ResponseStatusException ex) {
            return refused(ex);
        } catch (IllegalArgumentException ex) {
            return errorBody(HttpStatus.BAD_REQUEST, ex.getMessage());
        } catch (AggregateCommitVetoException ex) {
            // REG-265: the draft breaks an invariant/balance the aggregate declares -- a client error.
            return errorBody(HttpStatus.UNPROCESSABLE_ENTITY, ex.getMessage());
        } catch (ConceptGatewaySemanticException ex) {
            // REG-266: a row of the tree is refused by its concept's governed rules (illegal lifecycle
            // transition, invariant, ...) -- the same 422 + code the single-record endpoints answer,
            // not a bare 500.
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(Map.of(
                    "code", ex.code(),
                    "message", ex.getMessage() == null ? "" : ex.getMessage()));
        } catch (ConceptStoreUniqueViolationException ex) {
            // REG-257: a row of the tree collides with a declared unique index.
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "code", "unique_integrity_failed",
                    "message", ex.getMessage() == null ? "" : ex.getMessage()));
        } catch (IllegalStateException ex) {
            return errorBody(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
        }
    }

    /**
     * Invoke a declared procedure over an in-flight draft and return the patched draft (no persistence).
     * {@code POST /api/runtime/aggregate/{name}/invoke/{procedure}} with the draft tree as the body.
     * See ADR-0004 / P6 — procedure-over-aggregate (e.g. "Gerar Demanda"/recompute).
     */
    @PostMapping("/{aggregateName}/invoke/{procedureName}")
    public ResponseEntity<Map<String, Object>> invoke(
            HttpServletRequest request,
            @PathVariable String aggregateName,
            @PathVariable String procedureName,
            @RequestBody(required = false) Map<String, Object> draft
    ) {
        try {
            ExecutionContext context = currentContext(request);
            return ResponseEntity.ok(requireAggregateRuntime()
                    .invoke(aggregateName, procedureName, draft, context, roleGate()));
        } catch (ResponseStatusException ex) {
            return refused(ex);
        } catch (IllegalArgumentException ex) {
            return errorBody(HttpStatus.BAD_REQUEST, ex.getMessage());
        } catch (AggregateActionNotAllowedException ex) {
            // ENF-1: the root's current lifecycle state does not allow this workbench action -- a client error.
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(Map.of(
                    "code", "action_not_allowed_in_state",
                    "message", ex.getMessage() == null ? "" : ex.getMessage()));
        } catch (IllegalStateException ex) {
            return errorBody(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
        }
    }

    /**
     * Session 1 (NPDEV_MEGA_ROADMAP.md, 2026-09-14): the on-demand "Recalcular Saldos" affordance --
     * evaluates the named, comma-separated {@code balances[]} rules against the draft in the body
     * and returns it merged with a {@code __balances} report, WITHOUT persisting -- the same
     * "sends the whole unsaved draft, gets a patched draft back" shape {@link #invoke} already uses.
     * {@code POST /api/runtime/aggregate/{name}/check-balances/{balanceNames}} (comma-separated).
     */
    @PostMapping("/{aggregateName}/check-balances/{balanceNames}")
    public ResponseEntity<Map<String, Object>> checkBalances(
            HttpServletRequest request,
            @PathVariable String aggregateName,
            @PathVariable String balanceNames,
            @RequestBody(required = false) Map<String, Object> draft
    ) {
        try {
            List<String> names = Arrays.stream(balanceNames.split(","))
                    .map(String::trim)
                    .filter(name -> !name.isEmpty())
                    .toList();
            return ResponseEntity.ok(requireAggregateRuntime().checkBalances(aggregateName, names, draft));
        } catch (IllegalArgumentException ex) {
            return errorBody(HttpStatus.BAD_REQUEST, ex.getMessage());
        } catch (IllegalStateException ex) {
            return errorBody(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
        }
    }

    /**
     * A bare {@code ResponseStatusException} loses its reason under Spring Boot's default
     * {@code server.error.include-message=never} -- the client (see workbench-page.html.mustache's
     * {@code res.b.message} read) never sees the business-language text the underlying
     * {@code IllegalArgumentException}/{@code IllegalStateException} actually carried, only the
     * bare status code. Every other controller in this codebase builds its own {@code "message"}
     * body for this reason (see e.g. {@code AgentProxyController}); this controller must match.
     */
    private ResponseEntity<Map<String, Object>> errorBody(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("message", message == null ? "" : message));
    }

    private ExecutionContext currentContext(HttpServletRequest request) {
        return runtimeContextService.currentContext(request);
    }

    /** {@link CrudRoleGate}: 403 and an audit row for a refusal. No gate bean is a refusal too (503). */
    private AggregateRuntime.RoleGate roleGate() {
        return (concept, operation) -> CrudRoleGate.require(crudSupport, concept, operation);
    }

    private ResponseEntity<Map<String, Object>> refused(ResponseStatusException ex) {
        String reason = ex.getReason() == null ? "" : ex.getReason();
        return ResponseEntity.status(ex.getStatusCode()).body(Map.of("code", "forbidden", "message", reason));
    }

    private AggregateRuntime requireAggregateRuntime() {
        if (aggregateRuntime == null) {
            throw new IllegalStateException("Aggregate runtime is not configured.");
        }
        return aggregateRuntime;
    }
}
