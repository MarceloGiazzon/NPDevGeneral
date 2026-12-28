package com.finalexec.auth;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The pre-credential auth-mode probe answers 200 with no credential and reports the configured mode. */
class AuthModeControllerTest {

    private static MockMvc mvc(MockEnvironment env) {
        return MockMvcBuilders.standaloneSetup(new AuthModeController(env)).build();
    }

    @Test
    void reportsEachConfiguredModeWithoutAnyCredential() throws Exception {
        for (String mode : new String[] {"apikey", "none", "jwt"}) {
            MockEnvironment env = new MockEnvironment().withProperty("npdev.auth.mode", mode);
            mvc(env).perform(get("/api/auth/mode")).andExpect(status().isOk()).andExpect(jsonPath("$.mode").value(mode));
            mvc(env).perform(get("/api/v1/auth/mode")).andExpect(status().isOk()).andExpect(jsonPath("$.mode").value(mode));
        }
    }

    @Test
    void missingPropertyIsApikeyAndCaseIsNormalised() throws Exception {
        mvc(new MockEnvironment()).perform(get("/api/auth/mode")).andExpect(jsonPath("$.mode").value("apikey"));
        mvc(new MockEnvironment().withProperty("npdev.auth.mode", " JWT "))
                .perform(get("/api/auth/mode")).andExpect(jsonPath("$.mode").value("jwt"));
    }

    @Test
    void authDisabledIsNoneWhateverTheModePropertySays() {
        // The generator writes only npdev.auth.enabled=false for auth.mode=none (no npdev.auth.mode line).
        MockEnvironment env = new MockEnvironment().withProperty("npdev.auth.enabled", "false");
        ResponseEntity<Map<String, String>> response = new AuthModeController(env).mode();
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("none", response.getBody().get("mode"));
        env.setProperty("npdev.auth.mode", "apikey");
        assertEquals("none", new AuthModeController(env).mode().getBody().get("mode"));
    }

    @Test
    void theOtherSpellingsSpringReadsAsOnDoNotReportNone() {
        for (String on : new String[] {"1", "yes", "on"}) {
            MockEnvironment env = new MockEnvironment().withProperty("npdev.auth.enabled", on)
                    .withProperty("npdev.auth.mode", "jwt");
            assertEquals("jwt", new AuthModeController(env).mode().getBody().get("mode"), on);
        }
    }
}
