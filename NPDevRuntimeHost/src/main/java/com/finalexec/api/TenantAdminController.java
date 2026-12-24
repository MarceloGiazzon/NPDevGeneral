package com.finalexec.api;

import com.finalexec.npdev.service.TenantRegistryService;
import com.npdev.generated.runtime.service.RuntimeContextService;
import com.npdev.kernel.ExecutionContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/**
 * Admin surface for the runtime tenant lifecycle (create / list / enable / disable / persistence
 * mode). Changing a tenant is a platform operation and needs SUPERUSER: an ADMIN belongs to one
 * tenant and must not create, suspend or reconfigure others. Listing stays open to ADMIN.
 * Membership (who is in a tenant with which role) is managed separately through the identity-pack
 * CRUD; this controller manages the tenants themselves and their suspension status.
 */
@RestController
@RequestMapping("/api/admin/tenants")
public class TenantAdminController {

    private final TenantRegistryService tenantRegistryService;
    private final RuntimeContextService runtimeContextService;

    public TenantAdminController(
            TenantRegistryService tenantRegistryService,
            RuntimeContextService runtimeContextService
    ) {
        this.tenantRegistryService = tenantRegistryService;
        this.runtimeContextService = runtimeContextService;
    }

    @GetMapping
    public List<Map<String, Object>> list(HttpServletRequest request) {
        requireAdmin(request);
        return run(tenantRegistryService::list);
    }

    @PostMapping
    public Map<String, Object> create(HttpServletRequest request, @RequestBody CreateRequest body) {
        requireSuperUser(request);
        return run(() -> tenantRegistryService.create(
                body == null ? null : body.tenantId(),
                body == null ? null : body.displayName()));
    }

    @PostMapping("/{tenantId}/disable")
    public Map<String, Object> disable(HttpServletRequest request, @PathVariable String tenantId) {
        requireSuperUser(request);
        return run(() -> tenantRegistryService.setStatus(tenantId, TenantRegistryService.Status.DISABLED));
    }

    @PostMapping("/{tenantId}/enable")
    public Map<String, Object> enable(HttpServletRequest request, @PathVariable String tenantId) {
        requireSuperUser(request);
        return run(() -> tenantRegistryService.setStatus(tenantId, TenantRegistryService.Status.ACTIVE));
    }

    /**
     * Live per-request adapter switch (see {@code com.finalexec.db.TenantControlledConceptStoreDecorator}):
     * flips this tenant into/out of "audited" persistence mode for every concept generated with
     * {@code persistence.adapter="tenant"}, with no regenerate/reboot required.
     */
    @PutMapping("/{tenantId}/persistence-mode")
    public Map<String, Object> setPersistenceMode(
            HttpServletRequest request, @PathVariable String tenantId, @RequestBody PersistenceModeRequest body) {
        requireSuperUser(request);
        return run(() -> tenantRegistryService.setPersistenceMode(tenantId, body == null ? null : body.persistenceMode()));
    }

    private <T> T run(java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (TenantRegistryService.TenantAlreadyExistsException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, exception.getMessage());
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage());
        } catch (IllegalStateException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, exception.getMessage());
        }
    }

    private void requireAdmin(HttpServletRequest request) {
        ExecutionContext context = runtimeContextService.currentContext(request);
        if (!context.roles().contains("ADMIN") && !context.roles().contains("SUPERUSER")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden");
        }
    }

    private void requireSuperUser(HttpServletRequest request) {
        ExecutionContext context = runtimeContextService.currentContext(request);
        if (!context.hasRole("SUPERUSER")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden");
        }
    }

    public record CreateRequest(String tenantId, String displayName) {
    }

    public record PersistenceModeRequest(String persistenceMode) {
    }
}
