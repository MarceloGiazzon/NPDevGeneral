package com.finalexec.npdev.service;

import com.npdev.kernel.ExecutionContext;
import com.npdev.runtime.support.GeneratedCrudRuntimeSupport;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The gate every non-CRUD route shares. It must decide for the caller the CRUD routes decide for: with auth off that
 * is the anonymous USER, not the developer with ADMIN a screen's controller builds.
 */
class CrudRoleGateTest {

    @Test
    void noGateBeanRefuses() {
        ResponseStatusException refused = assertThrows(ResponseStatusException.class,
                () -> CrudRoleGate.require(null, "Order", "DELETE"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, refused.getStatusCode());
        assertFalse(CrudRoleGate.permits(null, "Order", "LIST"));
    }

    @Test
    void itAsksAboutTheCallerOfTheCrudRoutes() {
        GeneratedCrudRuntimeSupport crud = Mockito.mock(GeneratedCrudRuntimeSupport.class);
        ExecutionContext caller = ExecutionContext.anonymous();
        Mockito.when(crud.resolveCurrentCrudContext()).thenReturn(caller);
        Mockito.when(crud.isCrudPermitted("Order", "LIST", caller)).thenReturn(true);

        CrudRoleGate.require(crud, "Order", "DELETE");

        Mockito.verify(crud).checkCrudPermission("Order", "DELETE", caller);
        assertTrue(CrudRoleGate.permits(crud, "Order", "LIST"));
        assertFalse(CrudRoleGate.permits(crud, "Order", "DELETE"));
    }
}
