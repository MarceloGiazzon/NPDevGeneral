package com.npdev.runtime.support;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.InvariantEngine;
import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * In an app without sign-in the record API must write and read the tenant every screen reads (the home tenant), in
 * and outside a request. It wrote "default" while privacy, comments, history, search and export read "dev".
 */
class CrudNoSignInTenantTest {

    private final GeneratedCrudRuntimeSupport support = new GeneratedCrudRuntimeSupport(
            () -> new CompiledModel("nosignin", "1.0.0", "v1", new LinkedHashMap<>()), kernelRunner(),
            null, null, null, null);

    @AfterEach
    void tearDown() {
        ExecutionContext.useNoSignInTenant(null);
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void outsideARequestAndInOneWithoutClaimsTheCallerIsInTheHomeTenant() {
        ExecutionContext.useNoSignInTenant("dev");

        assertEquals("dev", support.resolveCurrentCrudContext().tenantId());
        request(null);
        ExecutionContext context = support.resolveCurrentCrudContext();
        assertEquals("dev", context.tenantId());
        assertEquals("anonymous", context.actorId());
        assertEquals(Set.of("USER"), context.roles(), "no role an anonymous caller did not have");
    }

    @Test
    void theSuperUserKeyKeepsItsRoleButDoesNotMoveARecordOutOfTheHomeTenant() {
        ExecutionContext.useNoSignInTenant("dev");
        request(Map.of("tenant_id", "__system__", "actor_id", "super-user-bootstrap", "roles", List.of("SUPERUSER")));

        ExecutionContext context = support.resolveCurrentCrudContext();

        assertEquals("dev", context.tenantId());
        assertEquals("super-user-bootstrap", context.actorId());
        assertEquals(Set.of("SUPERUSER"), context.roles());
    }

    @Test
    void withSignInNothingChanges() {
        assertEquals("default", support.resolveCurrentCrudContext().tenantId());
        request(Map.of("tenant_id", "acme", "actor_id", "ana"));
        assertEquals("acme", support.resolveCurrentCrudContext().tenantId());
    }

    private static void request(Map<String, Object> claims) {
        HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAttribute" -> "npdev.auth.claims".equals(args[0]) ? claims : null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    private static KernelRunner kernelRunner() {
        return new KernelRunner((EventBus) event -> {
        }, new InvariantEngine() {
            @Override
            public List<String> evaluate(String entityName, Object payload) {
                return List.of();
            }
        });
    }
}
