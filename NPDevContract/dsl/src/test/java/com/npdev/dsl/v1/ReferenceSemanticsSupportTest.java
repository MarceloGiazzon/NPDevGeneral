package com.npdev.dsl.v1;

import com.npdev.dsl.v1.ast.FieldAst;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.validation.SemanticValidator;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReferenceSemanticsSupportTest {

    @Test
    void parserValidatorAndCompilerSupportReferenceSemantics() throws Exception {
        Path modelPath = Files.createTempFile("npdev-reference-semantics-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "reference.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    {
                      "name": "Patient",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "mrn", "type": "string", "unique": true },
                        { "name": "firstName", "type": "string" },
                        { "name": "lastName", "type": "string" }
                      ]
                    },
                    {
                      "name": "Appointment",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        {
                          "name": "patientId",
                          "type": "reference",
                          "required": true,
                          "reference": {
                            "target": "Patient",
                            "displayField": "lastName",
                            "displayTemplate": "{{lastName}}, {{firstName}} ({{mrn}})",
                            "searchFields": ["mrn", "lastName", "firstName"],
                            "pickerColumns": ["mrn", "lastName", "firstName"],
                            "previewFields": ["mrn", "firstName", "lastName"],
                            "previewCardTemplate": "{{lastName}}, {{firstName}} | MRN {{mrn}}",
                            "defaultFilter": "recent-patients",
                            "inlineCreate": "allow"
                          }
                        }
                      ]
                    }
                  ]
                }
                """);

        ModelAst ast = new JsonModelParser().parse(modelPath);
        FieldAst patientReference = ast.getConcepts().get(1).getFields().get(1);
        assertEquals("Patient", patientReference.getReferenceTarget());
        assertNotNull(patientReference.getReferenceSemantics());
        assertEquals("lastName", patientReference.getReferenceSemantics().getDisplayField());
        assertEquals(List.of("mrn", "lastName", "firstName"), patientReference.getReferenceSemantics().getSearchFields());
        assertEquals(List.of("mrn", "lastName", "firstName"), patientReference.getReferenceSemantics().getPickerColumns());
        assertEquals("{{lastName}}, {{firstName}} ({{mrn}})", patientReference.getReferenceSemantics().getDisplayTemplate());

        List<String> errors = new SemanticValidator().validate(ast);
        assertTrue(errors.isEmpty(), "Expected semantic validation to accept reference semantics, got: " + errors);

        CompiledModel compiled = new ModelCompiler().compile(ast);
        CompiledField compiledReference = compiled.findConcept("Appointment")
                .orElseThrow()
                .getFields()
                .stream()
                .filter(field -> "patientId".equals(field.getName()))
                .findFirst()
                .orElseThrow();
        assertEquals("Patient", compiledReference.getReferenceTarget());
        assertNotNull(compiledReference.getReferenceSemantics());
        assertEquals("lastName", compiledReference.getReferenceSemantics().getDisplayField());
        assertEquals(List.of("mrn", "lastName", "firstName"), compiledReference.getReferenceSemantics().getSearchFields());
        assertEquals("allow", compiledReference.getReferenceSemantics().getInlineCreatePolicy());
        assertEquals("recent-patients", compiledReference.getReferenceSemantics().getDefaultFilter());
        assertEquals("{{lastName}}, {{firstName}} ({{mrn}})", compiledReference.getReferenceSemantics().getDisplayTemplate());
        assertEquals("{{lastName}}, {{firstName}} | MRN {{mrn}}", compiledReference.getReferenceSemantics().getPreviewCardTemplate());
    }

    @Test
    void semanticValidationRejectsReferenceHintsThatMissTargetFields() throws Exception {
        Path modelPath = Files.createTempFile("npdev-reference-semantics-error-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "reference.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    {
                      "name": "Patient",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "lastName", "type": "string" }
                      ]
                    },
                    {
                      "name": "Appointment",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        {
                          "name": "patientId",
                          "type": "reference",
                          "reference": {
                            "target": "Patient",
                            "displayField": "missingField",
                            "searchFields": ["lastName", "missingField"],
                            "previewFields": ["lastName"],
                            "pickerColumns": ["lastName", "missingColumn"],
                            "displayTemplate": "{{lastName}} {{missingField}}",
                            "previewCardTemplate": "{{missingField}}",
                            "inlineCreate": "allow"
                          }
                        }
                      ]
                    }
                  ]
                }
                """);

        ModelAst ast = new JsonModelParser().parse(modelPath);
        List<String> errors = new SemanticValidator().validate(ast);
        assertFalse(errors.isEmpty(), "Expected semantic validation errors for invalid reference hints.");
        assertTrue(
                errors.stream().anyMatch(error -> error.contains("reference displayField not found")),
                "Expected invalid reference displayField error, got: " + errors
        );
        assertTrue(
                errors.stream().anyMatch(error -> error.contains("reference pickerColumns not found")),
                "Expected invalid pickerColumns error, got: " + errors
        );
        assertTrue(
                errors.stream().anyMatch(error -> error.contains("reference displayTemplate references unknown target field")),
                "Expected invalid displayTemplate reference error, got: " + errors
        );
    }

    /** REG-372: {@code linkWithoutRead} is read, compiled and survives the canonical JSON round trip; default false. */
    @Test
    void linkWithoutReadIsParsedCompiledAndRoundTripped() throws Exception {
        Path modelPath = Files.createTempFile("npdev-link-without-read-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "reference.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    {
                      "name": "Vehicle",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "plate", "type": "string" }
                      ]
                    },
                    {
                      "name": "Ping",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "vehicleId", "type": "reference",
                          "reference": { "target": "Vehicle", "displayField": "plate", "linkWithoutRead": true } },
                        { "name": "backupVehicleId", "type": "reference",
                          "reference": { "target": "Vehicle", "displayField": "plate" } }
                      ]
                    }
                  ]
                }
                """);

        ModelAst ast = new JsonModelParser().parse(modelPath);
        assertTrue(new SemanticValidator().validate(ast).isEmpty());
        CompiledModel compiled = new ModelCompiler().compile(ast);
        assertTrue(flagOf(compiled, "vehicleId"));
        assertFalse(flagOf(compiled, "backupVehicleId"));

        CompiledModel readBack = com.npdev.dsl.v1.compiled.CompiledModelCanonicalJsonReader.fromJson(
                com.npdev.dsl.v1.compiled.CompiledModelCanonicalJson.toJson(compiled));
        assertTrue(flagOf(readBack, "vehicleId"));
        assertFalse(flagOf(readBack, "backupVehicleId"));
    }

    @Test
    void linkWithoutReadOnAMultipleReferenceIsRejected() throws Exception {
        Path modelPath = Files.createTempFile("npdev-link-without-read-multiple-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "reference.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    {
                      "name": "Vehicle",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "plate", "type": "string" }
                      ]
                    },
                    {
                      "name": "Trip",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "vehicles", "type": "reference",
                          "reference": { "target": "Vehicle", "multiple": true, "linkWithoutRead": true } }
                      ]
                    }
                  ]
                }
                """);
        List<String> errors = new SemanticValidator().validate(new JsonModelParser().parse(modelPath));
        assertTrue(errors.stream().anyMatch(error -> error.contains("linkWithoutRead applies to a single reference")),
                "Expected the multiple + linkWithoutRead error, got: " + errors);
    }

    /**
     * REG-372 (2026-12-05): a business-key anchor ({@code via}) is enumerable and returns no label, so
     * {@code linkWithoutRead} on it would only turn the field into a key-existence oracle; the combination is rejected.
     */
    @Test
    void linkWithoutReadTogetherWithViaIsRejected() throws Exception {
        List<String> errors = validateVehicleModel(
                "{ \"target\": \"Vehicle\", \"via\": \"plate\", \"linkWithoutRead\": true }");
        assertEquals(1, errors.size(), "Expected exactly the linkWithoutRead + via error, got: " + errors);
        assertTrue(errors.get(0).contains("Ping field vehicleId"), errors.toString());
        assertTrue(errors.get(0).contains("linkWithoutRead cannot be combined with via"), errors.toString());
        assertTrue(errors.get(0).contains("suggestedFix"), errors.toString());
    }

    /** Positive controls for the rule above: each of the two on its own is still accepted. */
    @Test
    void linkWithoutReadAloneAndViaAloneAreStillAccepted() throws Exception {
        List<String> viaOnly = validateVehicleModel("{ \"target\": \"Vehicle\", \"via\": \"plate\" }");
        assertTrue(viaOnly.isEmpty(), "via alone must stay valid, got: " + viaOnly);

        List<String> flagOnly = validateVehicleModel("{ \"target\": \"Vehicle\", \"linkWithoutRead\": true }");
        assertTrue(flagOnly.isEmpty(), "linkWithoutRead alone must stay valid, got: " + flagOnly);

        List<String> flagFalseWithVia = validateVehicleModel(
                "{ \"target\": \"Vehicle\", \"via\": \"plate\", \"linkWithoutRead\": false }");
        assertTrue(flagFalseWithVia.isEmpty(), "linkWithoutRead:false with via must stay valid, got: " + flagFalseWithVia);
    }

    /** Vehicle (id + plate as a connectable unique anchor) and Ping.vehicleId carrying the given reference object. */
    private static List<String> validateVehicleModel(String referenceJson) throws Exception {
        Path modelPath = Files.createTempFile("npdev-link-without-read-via-", ".json");
        Files.writeString(modelPath, """
                {
                  "namespace": "reference.demo",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "concepts": [
                    {
                      "name": "Vehicle",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "plate", "type": "string", "unique": true, "connectable": "anchor" }
                      ]
                    },
                    {
                      "name": "Ping",
                      "fields": [
                        { "name": "id", "type": "uuid", "id": true, "required": true },
                        { "name": "vehicleId", "type": "reference", "reference": %s }
                      ]
                    }
                  ]
                }
                """.formatted(referenceJson));
        return new SemanticValidator().validate(new JsonModelParser().parse(modelPath));
    }

    private static boolean flagOf(CompiledModel model, String fieldName) {
        for (CompiledField field : model.findConcept("Ping").orElseThrow().getFields()) {
            if (fieldName.equals(field.getName())) {
                return field.getReferenceSemantics().isLinkWithoutRead();
            }
        }
        throw new AssertionError("no field " + fieldName);
    }
}

