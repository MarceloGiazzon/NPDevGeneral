package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledModel;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An update that sends "" for a field that is not text empties it. It used to be handed on as the string "", which a
 * number or a datetime cannot be read from (500) and a date refused; a JSON null still means "not sent". The emptied
 * field is not refilled by its default, and a required one is refused by the ordinary required rule (422).
 */
class GeneratedCrudRuntimeSupportBlankClearsFieldTest {

    private final UUID id = UUID.randomUUID();

    private static final List<String> OPTIONAL = List.of("qty", "due", "at", "kind", "urgent", "weight");

    private static Map<String, Object> stored() {
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("title", "tea");
        stored.put("price", "6.75");
        stored.put("note", "old");
        stored.put("qty", 3);
        stored.put("due", "2026-01-15");
        stored.put("at", "2026-01-15T10:00:00Z");
        stored.put("kind", "A");
        stored.put("urgent", true);
        stored.put("weight", 9);
        stored.put("level", 2);
        return stored;
    }

    @Test
    void aBlankForAnOptionalFieldThatIsNotTextStoresNullAndIsNotRefilledByTheDefault() throws Exception {
        GeneratedCrudRuntimeSupport support = support();
        Map<String, Object> body = new LinkedHashMap<>();
        OPTIONAL.forEach(name -> body.put(name, ""));
        body.put("note", "");

        Map<String, Object> payload = support.buildUpdateInvariantPayload("Item", id, stored(), body);

        for (String name : OPTIONAL) {
            assertTrue(payload.containsKey(name), name);
            assertNull(payload.get(name), name);
        }
        assertEquals("", payload.get("note"), "an empty text stays an empty text");
        assertEquals("tea", payload.get("title"), "a field that was not sent keeps its value");
        assertEquals(List.of(), support.validateEntityDetailed("Item", payload, (e, f, v, x, raw) -> false));

        Item target = new Item();
        target.setQty(3);
        support.applyUpdateFields("Item", body, target);
        assertNull(target.getQty(), "the entity that is saved is emptied too");
    }

    @Test
    void aBlankForARequiredFieldIsRefusedAsMissingEvenWhenItHasADefault() throws Exception {
        GeneratedCrudRuntimeSupport support = support();
        for (String name : List.of("price", "level", "title")) {
            Map<String, Object> payload = support.buildUpdateInvariantPayload("Item", id, stored(), Map.of(name, ""));

            List<GeneratedCrudRuntimeSupport.InvariantViolationDetail> violations =
                    support.validateEntityDetailed("Item", payload, (e, f, v, x, raw) -> false);

            assertTrue(violations.stream().anyMatch(v -> String.valueOf(v.invariant()).contains("required")
                    && String.valueOf(v.message()).contains(name)), name + ": " + violations);
            assertEquals(422, new GeneratedCrudRuntimeSupport.InvariantViolationException(violations).statusCode());
        }
    }

    @Test
    void aBlankOnACreateIsAsIfTheFieldWereNotSent() throws Exception {
        GeneratedCrudRuntimeSupport support = support();

        Map<String, Object> payload = support.buildCreateInvariantPayload("Item",
                Map.of("title", "tea", "price", "", "qty", "", "weight", ""));

        assertNull(payload.get("qty"));
        assertEquals(5, ((Number) payload.get("weight")).intValue(), "the default applies to a new record");
        support.ensureGeneratedId("Item", payload);
        assertTrue(support.validateEntityDetailed("Item", payload, (e, f, v, x, raw) -> false).stream()
                .anyMatch(v -> String.valueOf(v.message()).contains("price")), "required price is missing");
    }

    public static class Item {
        private Integer qty;

        public Integer getQty() {
            return qty;
        }

        public void setQty(Integer qty) {
            this.qty = qty;
        }
    }

    private static final String MODEL = """
            {
              "namespace": "blank.clear.demo", "dslVersion": "3.0.0", "version": "1.0",
              "concepts": [
                { "name": "Item", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "title", "type": "string", "required": true },
                    { "name": "price", "type": "decimal", "required": true },
                    { "name": "level", "type": "integer", "required": true, "default": 1 },
                    { "name": "note", "type": "string" },
                    { "name": "qty", "type": "integer" },
                    { "name": "due", "type": "date" },
                    { "name": "at", "type": "datetime" },
                    { "name": "kind", "type": "enum", "enumValues": ["A", "B"] },
                    { "name": "urgent", "type": "boolean" },
                    { "name": "weight", "type": "integer", "default": 5 } ] }
              ]
            }
            """;

    private static GeneratedCrudRuntimeSupport support() throws Exception {
        java.nio.file.Path modelPath = java.nio.file.Files.createTempFile("npdev-blank-clear-", ".json");
        try {
            java.nio.file.Files.writeString(modelPath, MODEL);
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
}
