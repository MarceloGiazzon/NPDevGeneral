package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledRollup;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.InvariantEngine;
import com.npdev.kernel.ports.RuntimeInvariantEngineFactory;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-371: the invariant payload of a write is built from the client's body merged over the stored row, and nothing
 * excluded a concept's {@code rollups[]} targets -- so the invariants ran on the CLIENT's number. A PUT that re-sent the
 * stale {@code lineCount: 0} the server had answered on create was refused 422 {@code PostedHasLines} on a legitimate
 * post, and the mirror case ({@code lineCount: 5} sent with no lines) let a client satisfy an invariant that reads the
 * rollup. The platform keeps a rollup (RollupConceptStoreDecorator rewrites it on every save of the parent), so a
 * client's value for it must not reach the rules: the stored value is what they see on an update, and nothing is
 * supplied on a create (exactly what a client that omits the field already gets).
 */
class GeneratedCrudRuntimeSupportRollupTargetInvariantPayloadTest {

    private final UUID orderId = UUID.randomUUID();
    private final GeneratedCrudRuntimeSupport support = support();

    @Test
    void aStaleRollupValueInAnUpdateBodyDoesNotReplaceTheStoredOne() {
        // the entry has 2 lines now; the form re-sends the lineCount 0 the server answered when it had none
        Map<String, Object> payload = support.buildUpdateInvariantPayload("Order", orderId,
                Map.of("id", orderId.toString(), "note", "old", "lineCount", 2),
                Map.of("note", "old", "lineCount", 0));
        assertEquals(2, ((Number) payload.get("lineCount")).intValue());
    }

    @Test
    void aForgedRollupValueInAnUpdateBodyDoesNotReachTheInvariants() {
        // no lines yet (stored 0); the client claims 5 so a "lineCount > 0" invariant would pass
        Map<String, Object> payload = support.buildUpdateInvariantPayload("Order", orderId,
                Map.of("id", orderId.toString(), "note", "old", "lineCount", 0),
                Map.of("lineCount", 5));
        assertEquals(0, ((Number) payload.get("lineCount")).intValue());
    }

    @Test
    void aRollupValueInACreateBodyIsNotSupplied() {
        Map<String, Object> payload = support.buildCreateInvariantPayload("Order", Map.of("note", "n", "lineCount", 5));
        assertFalse(payload.containsKey("lineCount"), "same as a client that omits the field");
        assertNull(payload.get("lineCount"));
    }

    @Test
    void anOrdinaryFieldStillTakesTheClientsValueOnUpdateAndCreate() {
        Map<String, Object> update = support.buildUpdateInvariantPayload("Order", orderId,
                Map.of("id", orderId.toString(), "note", "old", "lineCount", 2),
                Map.of("note", "new", "lineCount", 0));
        assertEquals("new", update.get("note"));
        Map<String, Object> create = support.buildCreateInvariantPayload("Order", Map.of("note", "n"));
        assertEquals("n", create.get("note"));
    }

    @Test
    void aConceptWithNoRollupsIsUnchanged() {
        Map<String, Object> payload = support.buildCreateInvariantPayload("Line", Map.of("label", "x", "count", 7));
        assertEquals("x", payload.get("label"));
        assertEquals(7, ((Number) payload.get("count")).intValue());
    }

    private static GeneratedCrudRuntimeSupport support() {
        CompiledConcept order = new CompiledConcept("Order", "Order", "orders",
                List.of(new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("note", "string", "String", false, false, false),
                        new CompiledField("lineCount", "integer", "Integer", false, false, false)),
                List.of(), List.of(), null, null, null, null, List.of(), null, null, null, null,
                false, false, null, List.of(new CompiledRollup("lineCount", "Line", "order", "count", null)));
        // a rollup-free concept with a field named like a rollup target elsewhere: the rule is per concept
        CompiledConcept line = new CompiledConcept("Line", "Line", "lines",
                List.of(new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("label", "string", "String", false, false, false),
                        new CompiledField("count", "integer", "Integer", false, false, false)));
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put(order.getName(), order);
        concepts.put(line.getName(), line);
        CompiledModel model = new CompiledModel("demo", "1.0.0", "v1", concepts);
        return new GeneratedCrudRuntimeSupport(() -> model, kernelRunner(), null, null, null, null);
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

    private static String modelWithOrderLineCount(String lineCountFieldJson) {
        return """
                {
                  "namespace": "rollup.required.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    {
                      "name": "Order",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "title", "type": "string", "required": true },
                        %s
                      ],
                      "rollups": [ { "field": "lineCount", "from": "Line", "via": "orderId", "fn": "count" } ]
                    },
                    {
                      "name": "Line",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "orderId", "type": "reference", "required": true,
                          "reference": { "target": "Order", "displayField": "title" } }
                      ]
                    }
                  ]
                }
                """.formatted(lineCountFieldJson);
    }

    /** The generated CRUD's real wiring: compiled model -> CelInvariantEngine behind the RuntimeInvariantEngineFactory port. */
    private static GeneratedCrudRuntimeSupport supportWithRealInvariantEngine(String modelJson) throws Exception {
        java.nio.file.Path modelPath = java.nio.file.Files.createTempFile("npdev-rollup-required-", ".json");
        try {
            java.nio.file.Files.writeString(modelPath, modelJson);
            CompiledModel model = new com.npdev.dsl.v1.compiler.ModelCompiler()
                    .compile(new com.npdev.dsl.v1.parser.JsonModelParser().parse(modelPath));
            InvariantEngine engine = CelInvariantEngine.fromCompiledModel(model);
            return new GeneratedCrudRuntimeSupport(
                    () -> model,
                    new KernelRunner((EventBus) event -> { }, engine),
                    null, null, null, null,
                    new SystemRuntimeClock(),
                    new RuntimeInvariantEngineFactory() {
                        @Override
                        public InvariantEngine create(UniqueValueLookup uniqueValueLookup, ConflictLookup conflictLookup) {
                            return engine;
                        }
                    });
        } finally {
            java.nio.file.Files.deleteIfExists(modelPath);
        }
    }

    /** What the generated service does on a create, after its own pre-check: build the payload, give it an id, run the invariant validation. */
    private static List<GeneratedCrudRuntimeSupport.InvariantViolationDetail> validateCreate(
            GeneratedCrudRuntimeSupport support, Map<String, Object> body) {
        Map<String, Object> payload = support.buildCreateInvariantPayload("Order", body);
        support.ensureGeneratedId("Order", payload);
        return support.validateEntityDetailed("Order", payload, (e, f, v, id, raw) -> false);
    }

    private static boolean refusesAsMissing(List<GeneratedCrudRuntimeSupport.InvariantViolationDetail> violations, String field) {
        return violations.stream().anyMatch(v -> String.valueOf(v.invariant()).contains("required")
                && (String.valueOf(v.invariant()).contains(field) || String.valueOf(v.message()).contains(field)));
    }

    private static final String REQUIRED_NO_DEFAULT = "{ \"name\": \"lineCount\", \"type\": \"integer\", \"required\": true }";
    private static final String REQUIRED_WITH_DEFAULT = "{ \"name\": \"lineCount\", \"type\": \"integer\", \"required\": true, \"default\": 0 }";

    // F6 (2026-12-06): a rollup target that is `required` with NO default has no value on a create, so the invariant engine answered 422
    // required(lineCount) on every create, whether the client sent 0 or omitted it (proven red here before the fix). The DSL validator now
    // refuses that model (ConceptValidation.validateRollups, RollupValidationTest), so the runtime never sees it; the controls below pin
    // that the shape the packs really use (`default: 0`) keeps working and that `required` is still enforced for ordinary fields.

    // POSITIVE CONTROL: the same field WITH `default: 0` (payroll-br itemCount/earnings, comments mentionCount).
    // It proves the trigger is exactly "required + no default", and that the default is what keeps the real packs working.
    @Test
    void positiveControlTheSameRequiredRollupTargetWithADefaultIsAccepted() throws Exception {
        GeneratedCrudRuntimeSupport real = supportWithRealInvariantEngine(modelWithOrderLineCount(REQUIRED_WITH_DEFAULT));

        List<GeneratedCrudRuntimeSupport.InvariantViolationDetail> violations =
                validateCreate(real, new LinkedHashMap<>(Map.of("title", "first order", "lineCount", 7)));

        assertEquals(List.of(), violations, violations.toString());
    }

    // POSITIVE CONTROL for the engine itself: an ordinary required field omitted is refused by the same engine
    // (so the control above cannot pass because the engine stopped enforcing `required` altogether).
    @Test
    void positiveControlAnOrdinaryRequiredFieldOmittedIsStillRefused() throws Exception {
        GeneratedCrudRuntimeSupport real = supportWithRealInvariantEngine(modelWithOrderLineCount(REQUIRED_WITH_DEFAULT));

        List<GeneratedCrudRuntimeSupport.InvariantViolationDetail> violations =
                validateCreate(real, new LinkedHashMap<>(Map.of("lineCount", 0)));

        assertTrue(refusesAsMissing(violations, "title"), violations.toString());
        assertFalse(refusesAsMissing(violations, "lineCount"), "the defaulted rollup target is not the one refused: " + violations);
    }

    // layer 1, cheap half: the pre-check of the generated service asks hasCreateDefault; true only for the defaulted variant.
    @Test
    void theGeneratedPreCheckLetsADefaultedRollupTargetBeOmittedButNotAnUndefaultedOne() throws Exception {
        assertTrue(supportWithRealInvariantEngine(modelWithOrderLineCount(REQUIRED_WITH_DEFAULT)).hasCreateDefault("Order", "lineCount"));
        assertFalse(supportWithRealInvariantEngine(modelWithOrderLineCount(REQUIRED_NO_DEFAULT)).hasCreateDefault("Order", "lineCount"));
    }
}
