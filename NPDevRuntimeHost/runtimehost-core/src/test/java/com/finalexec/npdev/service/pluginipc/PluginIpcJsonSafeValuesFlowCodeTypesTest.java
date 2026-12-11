package com.finalexec.npdev.service.pluginipc;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S3.2 (G5) -- a flow's author code returns and saves plain Java collections and java.time values; in-process that
 * always worked, so sandboxed it must not fail merely for crossing a process boundary. {@code sanitizeForWire} converts them
 * to the text/list JSON the HTTP layer would carry; a value that is genuinely not JSON still fails, with its path.
 */
class PluginIpcJsonSafeValuesFlowCodeTypesTest {

    @Test
    void everyJavaTimeValueBecomesItsIsoStringBareAndNested() {
        assertEquals("2026-12-10T10:15:30Z", PluginIpcJsonSafeValues.sanitizeForWire(Instant.parse("2026-12-10T10:15:30Z")));
        assertEquals("2026-12-10T10:15:30", PluginIpcJsonSafeValues.sanitizeForWire(LocalDateTime.of(2026, 12, 10, 10, 15, 30)));
        assertEquals("2026-12-10T10:15:30Z",
                PluginIpcJsonSafeValues.sanitizeForWire(ZonedDateTime.of(2026, 12, 10, 10, 15, 30, 0, ZoneOffset.UTC)));
        assertEquals(Map.of("when", List.of("2026-12-10T10:15:30Z")),
                PluginIpcJsonSafeValues.sanitizeForWire(Map.of("when", List.of(Instant.parse("2026-12-10T10:15:30Z")))));
    }

    @Test
    void aSetBecomesAListKeepingItsIterationOrderAndSanitizingItsElements() {
        Set<Object> set = new LinkedHashSet<>(List.of("b", "a"));
        set.add(Instant.parse("2026-12-10T10:15:30Z"));

        Object safe = PluginIpcJsonSafeValues.sanitizeForWire(Map.of("tags", set));

        assertEquals(Map.of("tags", List.of("b", "a", "2026-12-10T10:15:30Z")), safe);
        PluginIpcJsonSafeValues.requireJsonSafe("result", safe);
    }

    @Test
    void anOptionalCrossesAsItsContentOrNull() {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("present", Optional.of(Instant.parse("2026-12-10T10:15:30Z")));
        source.put("absent", Optional.empty());

        @SuppressWarnings("unchecked")
        Map<String, Object> safe = (Map<String, Object>) PluginIpcJsonSafeValues.sanitizeForWire(source);

        assertEquals("2026-12-10T10:15:30Z", safe.get("present"));
        assertNull(safe.get("absent"));
        assertTrue(safe.containsKey("absent"));
    }

    @Test
    void positiveControlTheStrictPredicateStillRefusesAnUnsanitizedSetAndAnArbitraryObject() {
        assertFalse(PluginIpcJsonSafeValues.isJsonSafe(Set.of("a")), "sanitizing is what makes a Set safe, not the predicate");
        assertFalse(PluginIpcJsonSafeValues.isJsonSafe(Map.of("x", new Object())));
        assertTrue(PluginIpcJsonSafeValues.isJsonSafe(PluginIpcJsonSafeValues.sanitizeForWire(Set.of("a"))));

        PluginIpcJsonSafeValues.NotJsonSafeException refused = assertThrows(PluginIpcJsonSafeValues.NotJsonSafeException.class,
                () -> PluginIpcJsonSafeValues.requireJsonSafe("result", PluginIpcJsonSafeValues.sanitizeForWire(Map.of("x", new Object()))));
        assertTrue(refused.getMessage().contains("result.x"), refused.getMessage());
    }
}
