package com.finalexec.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

/** The anonymous bootstrap creates the home tenant's first administrator and nothing else. */
class BootstrapAdminControllerTest {

    /** Refused before any database access, so no DataSource or model is needed. */
    private final BootstrapAdminController controller =
            new BootstrapAdminController(null, null, "usuarios", "user_id", "senha_hash");

    @Test
    void anotherTenantIsNotBootstrappableAnonymously() {
        for (String tenant : new String[] {"beta", "__system__", "dev2"}) {
            ResponseEntity<Map<String, Object>> response = controller.bootstrapAdmin(
                    new BootstrapAdminController.BootstrapRequest("admin", "Admin", "Correct-Horse-9-Battery", null, tenant));
            assertEquals(403, response.getStatusCode().value(), tenant);
            assertEquals("tenant_not_bootstrappable", response.getBody().get("error"));
        }
    }
}
