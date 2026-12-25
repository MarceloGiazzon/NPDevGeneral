package com.npdev.dsl.v1.validation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledModelCanonicalJson;
import com.npdev.dsl.v1.compiled.CompiledModelCanonicalJsonReader;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.parser.ModelSourceResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code personal: true}: parsed, compiled, kept through the canonical JSON, and refused where it cannot work. */
class PersonalFieldValidationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path temp;

    private static ModelAst parse(String personFields, String visitFields) throws Exception {
        String json = """
            {
              "dslVersion": "3.0.0", "namespace": "clinic.privacy", "version": "1.0",
              "concepts": [
                { "name": "Person", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    %s
                  ] },
                { "name": "Visit", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    %s
                  ] }
              ]
            }
            """.formatted(personFields, visitFields);
        return new JsonModelParser().parse(MAPPER.readTree(json));
    }

    private static final String PLAIN_VISIT = """
            { "name": "note", "type": "string" }
            """;

    private static List<String> personalErrors(String personFields, String visitFields) throws Exception {
        return new SemanticValidator().validate(parse(personFields, visitFields)).stream()
                .filter(error -> error.contains("personal"))
                .toList();
    }

    @Test
    void personalIsCompiledAndSurvivesTheCanonicalJson() throws Exception {
        ModelAst ast = parse("""
                { "name": "name", "type": "string", "required": true, "personal": true },
                { "name": "city", "type": "string" }
                """, """
                { "name": "personId", "type": "reference", "reference": { "target": "Person" }, "personal": true }
                """);
        assertEquals(List.of(), new SemanticValidator().validate(ast));

        CompiledModel compiled = new ModelCompiler().compile(ast);
        CompiledModel restored = CompiledModelCanonicalJsonReader.fromJson(CompiledModelCanonicalJson.toJson(compiled));

        for (CompiledModel model : List.of(compiled, restored)) {
            assertTrue(field(model, "Person", "name").isPersonal());
            assertTrue(field(model, "Visit", "personId").isPersonal());
            assertFalse(field(model, "Person", "city").isPersonal());
        }
    }

    @Test
    void aFieldConventionCanMarkFieldsPersonal() throws Exception {
        String json = """
            {
              "dslVersion": "3.0.0", "namespace": "clinic.privacy", "version": "1.0",
              "fieldConventions": [ { "match": "*Email", "defaults": { "type": "string", "personal": true } } ],
              "concepts": [
                { "name": "Person", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "contactEmail" }
                  ] }
              ]
            }
            """;
        // conventions are applied while the model source is resolved, before it is parsed
        Path source = Files.writeString(temp.resolve("model.json"), json);
        CompiledModel compiled = new ModelCompiler().compile(
                new JsonModelParser().parse(new ModelSourceResolver().resolve(source)));
        assertTrue(field(compiled, "Person", "contactEmail").isPersonal());
    }

    @Test
    void anIdCannotBePersonal() throws Exception {
        String json = """
            {
              "dslVersion": "3.0.0", "namespace": "clinic.privacy", "version": "1.0",
              "concepts": [
                { "name": "Person", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true, "personal": true }
                  ] }
              ]
            }
            """;
        List<String> errors = new SemanticValidator().validate(new JsonModelParser().parse(MAPPER.readTree(json)));
        assertOneError(errors.stream().filter(error -> error.contains("personal")).toList(), "id");
    }

    @Test
    void aTypeThatCannotBeClearedIsRefused() throws Exception {
        assertOneError(personalErrors("""
                { "name": "height", "type": "int", "personal": true }
                """, PLAIN_VISIT), "height");
    }

    @Test
    void aRequiredChoiceCannotBePersonal() throws Exception {
        assertOneError(personalErrors("""
                { "name": "sex", "type": "enum", "enumValues": ["F", "M"], "required": true, "personal": true }
                """, PLAIN_VISIT), "sex");
    }

    @Test
    void aRequiredTextTooShortForTheMarkerIsRefused() throws Exception {
        assertOneError(personalErrors("""
                { "name": "initials", "type": "string", "required": true, "maxLength": 4, "personal": true }
                """, PLAIN_VISIT), "initials");
    }

    @Test
    void aRecordIsAboutOnePersonOnly() throws Exception {
        assertOneError(personalErrors("""
                { "name": "name", "type": "string", "personal": true }
                """, """
                { "name": "patientId", "type": "reference", "reference": { "target": "Person" }, "personal": true },
                { "name": "doctorId", "type": "reference", "reference": { "target": "Person" }, "personal": true }
                """), "doctorId");
    }

    private static void assertOneError(List<String> errors, String field) {
        assertEquals(1, errors.size(), "errors: " + errors);
        assertTrue(errors.get(0).contains(field), errors.get(0));
    }

    private static CompiledField field(CompiledModel model, String concept, String name) {
        return model.getConcepts().stream()
                .filter(c -> c.getName().equals(concept)).findFirst().orElseThrow()
                .getFields().stream()
                .filter(f -> f.getName().equals(name)).findFirst().orElseThrow();
    }
}
