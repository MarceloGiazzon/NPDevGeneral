package com.npdev.kernel.concepts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * REG-397: {@code save} keeps a transition's requiredPayload and a guard over the row's own values, which only the REST
 * update kept, and not only a guard that names the acting user.
 */
class DefaultConceptGatewayLifecycleRuleTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"lifecycle.test","version":"1.0","concepts":[
              {"name":"Visit","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"status","type":"string"},
                {"name":"arrivedAt","type":"string"},
                {"name":"mode","type":"string"}],
               "lifecycle":{"statusField":"status",
                 "states":[{"value":"BOOKED","initial":true},{"value":"HERE"},{"value":"SEEN","terminal":true}],
                 "transitions":[
                   {"from":"BOOKED","to":"HERE","requiredPayload":["arrivedAt"]},
                   {"from":"HERE","to":"SEEN","guard":"mode == 'manual'"}]}}]}""";

    private static final ExecutionContext ACTOR = ExecutionContext.of("t1", "ada");

    private DefaultConceptGateway gateway;

    @Test
    void aStatusChangeNeedsItsValuesAndItsGuard() throws Exception {
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        gateway = DefaultConceptGateway.governedBy(new InMemoryConceptStore(model), model);
        save(Map.of());

        assertEquals("CONCEPT_LIFECYCLE_PAYLOAD_REQUIRED", refusal(Map.of("status", "HERE", "arrivedAt", " ")));
        // What is already stored counts: the row is judged as it will be stored.
        save(Map.of("arrivedAt", "09:00"));
        save(Map.of("status", "HERE"));

        assertEquals("CONCEPT_LIFECYCLE_GUARD_FAILED", refusal(Map.of("status", "SEEN", "mode", "auto")));
        save(Map.of("status", "SEEN", "mode", "manual"));
    }

    private void save(Map<String, Object> changes) {
        Map<String, Object> data = new LinkedHashMap<>(gateway
                .read(new ConceptReadRequest("Visit", "v-1", "t1"), ACTOR)
                .map(ConceptRecord::data)
                .orElse(Map.of("id", "v-1")));
        data.putAll(changes);
        gateway.save(new ConceptWriteRequest("Visit", "v-1", "t1", data), ACTOR);
    }

    private String refusal(Map<String, Object> changes) {
        return assertThrows(ConceptGatewaySemanticException.class, () -> save(changes)).code();
    }
}
