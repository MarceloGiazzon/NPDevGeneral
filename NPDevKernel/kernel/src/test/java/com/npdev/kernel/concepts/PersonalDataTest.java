package com.npdev.kernel.concepts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The replacement an anonymised record holds: who it is, which rules let it stand, and how it is written. */
class PersonalDataTest {

    private static CompiledModel model() throws Exception {
        // softDelete: the store keeps a deleted row, which anonymising must reach too
        String json = """
            {
              "dslVersion": "3.0.0", "namespace": "clinic.privacy", "version": "1.0",
              "domainTypes": [
                { "name": "MailAddress", "baseType": "string",
                  "validation": { "type": "string", "regex": "^[^@]+@[^@]+$" } },
                { "name": "CityName", "baseType": "string",
                  "validation": { "type": "string", "regex": "^[A-Z].*$" } }
              ],
              "concepts": [
                { "name": "Person", "softDelete": true, "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "email", "type": "string", "domainType": "MailAddress", "required": true,
                      "maxLength": 80, "personal": true },
                    { "name": "city", "type": "string", "domainType": "CityName" }
                  ] }
              ]
            }
            """;
        return new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(json)));
    }

    private static CompiledConcept person() throws Exception {
        return model().getConcepts().iterator().next();
    }

    @Test
    void theMarkerIsStableAndItsOwnPerRecord() {
        String marker = PersonalData.marker("Person", "p-1", 80);
        assertTrue(marker.matches("removed-[0-9a-f]{8}"), marker);
        assertEquals(marker, PersonalData.marker("person", "P-1", 80));
        assertNotEquals(marker, PersonalData.marker("Person", "p-2", 80));
        assertEquals(marker.substring("removed-".length()), PersonalData.marker("Person", "p-1", 12));
    }

    @Test
    void theRecordsOwnMarkerIsNotRefusedByTheFormatRule() throws Exception {
        CompiledConcept person = person();
        String marker = PersonalData.marker("Person", "p-1", 80);

        assertEquals(List.of(), ConceptFieldRules.writeViolations(person, Map.of("email", marker), "p-1"));
        // the same text is an ordinary wrong value on another record, on a create, and on an unmarked field
        assertFalse(ConceptFieldRules.writeViolations(person, Map.of("email", marker), "p-2").isEmpty());
        assertFalse(ConceptFieldRules.writeViolations(person, Map.of("email", marker)).isEmpty());
        assertFalse(ConceptFieldRules.writeViolations(person, Map.of("city", marker), "p-1").isEmpty());
        CompiledField email = person.getFields().stream()
                .filter(field -> field.getName().equals("email")).findFirst().orElseThrow();
        assertEquals(List.of(), ConceptFieldRules.valueViolations("Person", email, marker, "p-1"));
    }

    @Test
    void theStoreOverwritesATrashedRecordAndLeavesItTrashed() throws Exception {
        InMemoryConceptStore store = new InMemoryConceptStore(model());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("email", "someone@example.test");
        data.put("city", "Recife");
        store.save(new ConceptRecord("Person", "p-1", "dev", data, null));
        store.deleteById("dev", "Person", "p-1");
        long version = store.findDeletedById("dev", "Person", "p-1").orElseThrow().rowVersion();

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("email", null);
        store.overwriteFields("dev", "Person", "p-1", values);

        assertTrue(store.findById("dev", "Person", "p-1").isEmpty(), "the record must stay in the trash");
        ConceptRecord after = store.findDeletedById("dev", "Person", "p-1").orElseThrow();
        assertNull(after.data().get("email"));
        assertEquals("Recife", after.data().get("city"));
        assertEquals(version + 1, after.rowVersion());
    }
}
