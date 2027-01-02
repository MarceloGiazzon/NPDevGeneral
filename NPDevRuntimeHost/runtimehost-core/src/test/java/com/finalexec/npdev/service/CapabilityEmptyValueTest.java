package com.finalexec.npdev.service;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityResult;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Flow state and step arguments hold nulls (a lookup that found nothing); a plugin capability must take them. */
class CapabilityEmptyValueTest {

    @Test
    void theCustomProcedureTakesAFlowStateWithAnEmptyValue() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("found", null);
        state.put("executionId", "exec-1");

        CapabilityResult result = new GenericCustomProcedureCapabilityAdapter()
                .invoke(new CapabilityCall("customExtension", "run", Map.of("id", "r-1")), state);

        assertTrue(result.ok());
        Map<?, ?> seen = (Map<?, ?>) ((Map<?, ?>) result.value()).get("contextState");
        assertTrue(seen.containsKey("found"));
        assertNull(seen.get("found"));
    }

    @Test
    void theMountedCapabilityTakesAnEmptyArgument() {
        List<Object> arguments = Arrays.asList("r-1", null);

        CapabilityResult result = new GenericMountedCapabilityHandler().invoke(
                new CapabilityCall("customExtension", null, null, "run", arguments), Map.of());

        assertTrue(result.ok());
        assertEquals(arguments, ((Map<?, ?>) result.value()).get("args"));
    }
}
