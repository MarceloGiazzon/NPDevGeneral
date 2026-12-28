package com.finalexec.npdev.service;

import com.npdev.runtime.support.GeneratedCrudRuntimeSupport;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * The role check of the CRUD routes, for every other route that reaches rows (the gateway's own permission
 * evaluator is allow-all). Same decision for the same caller: the one the CRUD routes resolve from the request,
 * not the context a screen's controller built -- with auth off those differ (anonymous USER against a developer
 * with ADMIN). No gate bean is a refusal too.
 */
public final class CrudRoleGate {

    private CrudRoleGate() {
    }

    /** 403 and an audit row for a refusal ({@code checkCrudPermission}); 503 with no gate bean. */
    public static void require(GeneratedCrudRuntimeSupport crud, String concept, String operation) {
        if (crud == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "permission check not configured");
        }
        crud.checkCrudPermission(concept, operation, crud.resolveCurrentCrudContext());
    }

    /** The same decision without the refusal, for a route that leaves a refused concept out. */
    public static boolean permits(GeneratedCrudRuntimeSupport crud, String concept, String operation) {
        return crud != null && crud.isCrudPermitted(concept, operation, crud.resolveCurrentCrudContext());
    }
}
