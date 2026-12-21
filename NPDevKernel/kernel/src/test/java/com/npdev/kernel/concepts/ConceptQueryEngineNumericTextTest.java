package com.npdev.kernel.concepts;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * DATA-IMPORT: plain text skips the numeric parse (a caught NumberFormatException per comparison made
 * an IN of a few hundred words over a few thousand rows take tens of seconds); number-shaped text
 * still compares numerically, exactly as before.
 */
class ConceptQueryEngineNumericTextTest {

    private static ConceptRecord row(String id, Object value) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("v", value);
        return new ConceptRecord("Thing", id, "t1", data);
    }

    private static List<String> idsIn(List<ConceptRecord> records, List<Object> candidates) {
        ConceptQuery query = new ConceptQuery(List.of(ConceptQuery.Filter.in("v", candidates)),
                List.of(ConceptQuery.Sort.asc("id")), 0, ConceptQuery.MAX_LIMIT);
        return ConceptQueryEngine.apply(records, query).items().stream().map(ConceptRecord::id).toList();
    }

    @Test
    void numberShapedTextStillComparesNumerically() {
        List<ConceptRecord> records = List.of(row("a", "1.50"), row("b", 1000), row("c", " 7 "), row("d", "-2"));
        assertEquals(List.of("a", "b", "c", "d"), idsIn(records, List.of(1.5, "1e3", 7, "-2.0")));
    }

    @Test
    void plainTextComparesAsText() {
        List<ConceptRecord> records = List.of(row("a", "casa"), row("b", "e"), row("c", "1a"), row("d", "-"));
        assertEquals(List.of("a", "b", "c", "d"), idsIn(records, List.of("casa", "e", "1a", "-")));
        assertEquals(List.of(), idsIn(records, List.of("Casa", "E", "1", "+")));
    }

    @Test
    void sortingMixesNumbersAndTextAsBefore() {
        List<ConceptRecord> records = new ArrayList<>(List.of(row("x", "10"), row("y", "9"), row("z", "abc")));
        ConceptQuery query = new ConceptQuery(List.of(), List.of(ConceptQuery.Sort.asc("v")), 0, ConceptQuery.MAX_LIMIT);
        assertEquals(List.of("y", "x", "z"),
                ConceptQueryEngine.apply(records, query).items().stream().map(ConceptRecord::id).toList());
    }
}
