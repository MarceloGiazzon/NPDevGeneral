package com.finalexec.config;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.npdev.adapters.runtime.validation.RuntimeSettings;
import com.npdev.generated.controllers.GeneratedBusinessUiRouteController;
import com.npdev.generated.controllers.GeneratedConceptCrudController;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * A generated CRUD route answers only a request for which an authentication filter established a caller. Without
 * the guard the generated service would treat a claim-less request as an anonymous caller with the role USER. No
 * authentication filter runs here, which stands for one that did not apply to the path.
 */
class GeneratedRouteCallerGuardTest {

    private static final String ROUTE = "/api/concepts/anything";

    private static GeneratedRouteCallerGuard guard(boolean authEnabled) {
        return new GeneratedRouteCallerGuard(new RuntimeSettings(
                "inproc", false, 1, 1000, authEnabled, 1000, 10, null, null, null, 5, 30, 10, 1000, null, false));
    }

    private static MockMvc api(boolean authEnabled) {
        return MockMvcBuilders.standaloneSetup(Mockito.mock(GeneratedConceptCrudController.class))
                .addInterceptors(guard(authEnabled))
                .build();
    }

    @Test
    void aRequestWithoutClaimsIsRefusedWhenAuthenticationIsOn() throws Exception {
        api(true).perform(get(ROUTE)).andExpect(status().isUnauthorized());
        api(true).perform(get(ROUTE).requestAttr(GeneratedRouteCallerGuard.CLAIMS_ATTRIBUTE, Map.of()))
                .andExpect(status().isUnauthorized());
    }

    /** A browser opens the app's screen with no key: the page asks for one. Refusing it closes every app. */
    @Test
    void theBusinessUiPageOpensWithoutClaims() throws Exception {
        MockMvc pages = MockMvcBuilders.standaloneSetup(new GeneratedBusinessUiRouteController())
                .addInterceptors(guard(true))
                .build();

        pages.perform(get("/npdev-business-ui/"))
                .andExpect(status().isOk())
                .andExpect(forwardedUrl("/npdev-business-ui/index.html"));
        pages.perform(get("/npdev-business-ui"))
                .andExpect(redirectedUrl("/npdev-business-ui/"));
    }

    @Test
    void aRequestWithClaimsOrWithAuthenticationOffPasses() throws Exception {
        api(true).perform(get(ROUTE)
                        .requestAttr(GeneratedRouteCallerGuard.CLAIMS_ATTRIBUTE, Map.of("sub", "someone")))
                .andExpect(status().isOk());
        api(false).perform(get(ROUTE)).andExpect(status().isOk());
    }
}
