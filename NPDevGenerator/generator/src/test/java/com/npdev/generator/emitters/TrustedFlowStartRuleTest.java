package com.npdev.generator.emitters;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.npdev.dsl.v1.compiled.CompiledFlow;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.generator.emitters.trustedsource.model.TrustedFlow;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@code POST /generated/flows/<flow>/start} starts a flow by name, so it offers only what a screen may start. */
class TrustedFlowStartRuleTest {

    private static CompiledFlow flow(String name, String expose, String runAs) {
        return new CompiledFlow(name, null, null, List.of(), null, null, null, true, null, null, null,
                expose, runAs, null, Map.of());
    }

    @Test
    void anInternalOrSystemFlowIsNotOffered() {
        CompiledModel model = new CompiledModel("demo", "3.0.0", "1.0.0", Map.of(), List.of(), List.of(), List.of(),
                List.of(flow("Order", null, null), flow("FromScreen", "ui", null),
                        flow("Helper", "internal", null), flow("NightlyPurge", null, "system")));

        assertEquals(List.of("Order", "FromScreen"),
                UntrustedExtensionManifest.trustedFlowsFrom(model).stream().map(TrustedFlow::flowName).toList());
    }
}
