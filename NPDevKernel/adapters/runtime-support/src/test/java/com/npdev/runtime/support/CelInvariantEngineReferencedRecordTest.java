package com.npdev.runtime.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.FlowStepDefinition;
import com.npdev.kernel.ports.InvariantEngine;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B33: the kernel invariant engine (REST writes, flow steps, roll-up writes) enforces a {@code parentField} invariant,
 * and refuses when the referenced record cannot be read -- never a silent pass.
 */
class CelInvariantEngineReferencedRecordTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"referenced.cel","version":"1.0","concepts":[
              {"name":"Person","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"jobRole","type":"string"}]},
              {"name":"Visit","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"assigneeId","type":"reference","reference":{"target":"Person"}}],
               "invariants":[{"name":"NurseOnly","expr":"parentField('assigneeId','jobRole') == 'nurse'"}]}]}""";

    private static final String RULE = "NurseOnly";

    private static CompiledModel model() {
        try {
            return new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static List<InvariantEngine.Violation> evaluate(InvariantEngine engine, String assignee) {
        return engine.evaluate(new InvariantEngine.InvariantEvaluationRequest(
                "Visit",
                assignee == null ? Map.of() : Map.of("assigneeId", assignee),
                List.of(RULE),
                new InvariantEngine.EvaluationMetadata("f", "s", 0, FlowStepDefinition.InvariantCheckpoint.PRE, null),
                Map.of("tenantId", "tenant-a")
        )).violations();
    }

    private static Optional<Map<String, Object>> person(String concept, String id) {
        if (!"Person".equals(concept)) {
            return Optional.empty();
        }
        return switch (id) {
            case "nina" -> Optional.of(Map.of("jobRole", "nurse"));
            case "cleo" -> Optional.of(Map.of("jobRole", "clerk"));
            default -> Optional.empty();
        };
    }

    @Test
    void theRuleReadsTheReferencedRecord() {
        CelInvariantEngine engine = CelInvariantEngine.fromCompiledModel(model())
                .withReferencedRows(CelInvariantEngineReferencedRecordTest::person);

        assertTrue(evaluate(engine, "nina").isEmpty(), evaluate(engine, "nina").toString());
        assertEquals("INVARIANT_FAIL", evaluate(engine, "cleo").get(0).code());
        assertEquals("INVARIANT_FAIL", evaluate(engine, "nobody").get(0).code(), "a missing record refuses");
        assertEquals("INVARIANT_FAIL", evaluate(engine, null).get(0).code(), "no record named refuses");
    }

    @Test
    void withoutALookupTheRuleIsUncheckableNotAPass() {
        CelInvariantEngine engine = CelInvariantEngine.fromCompiledModel(model());

        List<InvariantEngine.Violation> violations = evaluate(engine, "nina");

        assertEquals(1, violations.size(), violations.toString());
        assertEquals("INVARIANT_UNCHECKABLE", violations.get(0).code());
    }
}
