package com.npdev.dsl.v1;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledModelCanonicalJson;
import com.npdev.dsl.v1.compiled.CompiledModelCanonicalJsonReader;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.parser.ModelSourceResolver;
import com.npdev.dsl.v1.parser.ResolvedModelSource;
import com.npdev.dsl.v1.validation.JsonModelSchemaValidator;
import com.npdev.dsl.v1.validation.SemanticValidator;
import com.npdev.dsl.v1.validation.ValidationResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DATA-IMPORT: the {@code dataImports[]} recipes through the whole compile chain -- pack composition
 * (name qualified, concept ownership enforced like seeds), schema, {@code ImportValidation}, the
 * compiler and the canonical JSON writer/reader pair the generator and the runtime read.
 */
class DataImportCompositionAndValidationTest {

    @TempDir
    Path temp;

    private static final String WORD_CONCEPT = """
            { "name": "Word", "fields": [
              { "name": "id", "type": "uuid", "id": true, "required": true },
              { "name": "language", "type": "string", "required": true },
              { "name": "text", "type": "string", "required": true },
              { "name": "normalized", "type": "string" },
              { "name": "rawCount", "type": "long" },
              { "name": "importRun", "type": "string" },
              { "name": "tags", "type": "array", "items": { "type": "enum", "enumValues": ["A", "B"] } }
            ] }
            """;

    private static final String PACK_WITH_OWNED_IMPORT = """
            {
              "dslVersion": "3.0.0",
              "pack": "words",
              "version": "1.0.0",
              "concepts": [ %s ],
              "dataImports": [
                {
                  "name": "FrequencyWords",
                  "concept": "Word",
                  "source": { "format": "csv", "delimiter": " ", "header": false, "columns": ["word", "count"] },
                  "fields": {
                    "language": "'pt-BR'",
                    "text": "lower(trim(word))",
                    "normalized": "unaccent(lower(trim(word)))",
                    "rawCount": "count"
                  },
                  "where": "length(trim(word)) >= 2",
                  "key": ["language", "text"],
                  "updateFields": ["rawCount"],
                  "runField": "importRun",
                  "provenance": { "source": "FrequencyWords", "license": "CC-BY-SA-4.0" }
                }
              ]
            }
            """.formatted(WORD_CONCEPT);

    @Test
    void packImportForAConceptItOwnsComposesQualifiedAndRoundTripsThroughCanonicalJson() throws Exception {
        write("packs/words/pack.json", PACK_WITH_OWNED_IMPORT);
        Path model = write("model.json", """
                {
                  "namespace": "dataimport.owned.test",
                  "dslVersion": "3.0.0",
                  "version": "1.0",
                  "packs": [ { "$ref": "packs/words/pack.json" } ],
                  "concepts": [ { "name": "Anchor", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] } ]
                }
                """);

        ResolvedModelSource resolvedSource = new ModelSourceResolver().resolve(model);
        JsonNode imports = resolvedSource.resolvedRoot().get("dataImports");
        assertTrue(imports != null && imports.isArray() && imports.size() == 1, "resolved model must have one import");
        assertEquals("words::FrequencyWords", imports.get(0).get("name").asText(), "the recipe name is pack-qualified");
        assertEquals("words::Word", imports.get(0).get("concept").asText(), "the concept is rewritten to the owner's");
        assertEquals("lower(trim(word))", imports.get(0).get("fields").get("text").asText(),
                "the fields map is business data and must reach the AST untouched");

        ModelAst ast = new JsonModelParser().parse(resolvedSource);
        List<String> errors = new SemanticValidator().validate(ast);
        assertTrue(errors.isEmpty(), "Expected the composed model to validate, got: " + errors);

        CompiledModel compiled = new ModelCompiler().compile(ast);
        assertEquals(1, compiled.getDataImports().size());
        CompiledModel reread = CompiledModelCanonicalJsonReader.fromJson(CompiledModelCanonicalJson.toJson(compiled));
        assertEquals(1, reread.getDataImports().size(), "the canonical reader must bring the recipes back");
        assertEquals("words::Word", reread.getDataImports().get(0).get("concept").asText());
        assertEquals("CC-BY-SA-4.0", reread.getDataImports().get(0).path("provenance").path("license").asText());
    }

    @Test
    void modelWithoutImportsKeepsItsCanonicalJsonFreeOfTheKey() throws Exception {
        Path model = write("model.json", """
                { "namespace": "dataimport.none.test", "dslVersion": "3.0.0", "version": "1.0",
                  "concepts": [ %s ] }
                """.formatted(WORD_CONCEPT));
        CompiledModel compiled = compile(model);
        assertFalse(CompiledModelCanonicalJson.toJson(compiled).contains("\"dataImports\""),
                "an app without imports must keep its exact canonical JSON (and every hash derived from it)");
    }

    @Test
    void packImportForAConceptItDoesNotOwnFailsAtCompositionTime() throws Exception {
        write("packs/words/pack.json", PACK_WITH_OWNED_IMPORT.replace("\"concept\": \"Word\"", "\"concept\": \"Anchor\""));
        Path model = write("model.json", """
                { "namespace": "dataimport.unowned.test", "dslVersion": "3.0.0", "version": "1.0",
                  "packs": [ { "$ref": "packs/words/pack.json" } ],
                  "concepts": [ { "name": "Anchor", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] } ] }
                """);
        RuntimeException thrown = assertThrows(RuntimeException.class, () -> {
            try {
                new ModelSourceResolver().resolve(model);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        String message = rootMessage(thrown);
        assertTrue(message.contains("declares an import for concept 'Anchor'") && message.contains("does not own"),
                "Expected an import ownership error, got: " + message);
    }

    @Test
    void semanticMistakesInARecipeAreRefusedAtCompileTime() throws Exception {
        Path model = write("model.json", """
                {
                  "namespace": "dataimport.errors.test", "dslVersion": "3.0.0", "version": "1.0",
                  "concepts": [ %s ],
                  "dataImports": [
                    { "name": "Broken", "concept": "Word",
                      "source": { "format": "csv", "header": false },
                      "fields": { "text": "lower(word", "ghost": "word", "id": "word", "tags": "word", "rawCount": "shout(count)" },
                      "where": "count * 2",
                      "mode": "upsert",
                      "updateFields": ["normalized"],
                      "runField": "rawCount" },
                    { "name": "Broken", "concept": "Nowhere", "source": { "format": "jsonl", "delimiter": ";" },
                      "fields": { "text": "word" }, "key": ["text"], "mode": "insert" }
                  ]
                }
                """.formatted(WORD_CONCEPT));
        List<String> errors = validate(model);
        assertHas(errors, "does not parse");                        // lower(word
        assertHas(errors, "fields.ghost is not a field of Word");
        assertHas(errors, "fields.id is the id of Word");
        assertHas(errors, "fields.tags has type array");
        assertHas(errors, "calls shout()");
        assertHas(errors, "is not a condition");                    // where count * 2
        assertHas(errors, "mode upsert needs a key");
        assertHas(errors, "updateFields names 'normalized'");
        assertHas(errors, "runField 'rawCount' must be a string field");
        assertHas(errors, "runField 'rawCount' is also mapped");
        assertHas(errors, "source.header is false but no source.columns");
        assertHas(errors, "duplicate import name 'Broken'");
        assertHas(errors, "references unknown concept Nowhere");
        assertHas(errors, "source.delimiter does not apply to format jsonl");
        assertHas(errors, "mode insert ignores the declared key");
    }

    @Test
    void referenceLookupMustTargetAReferenceFieldAndAnExistingField() throws Exception {
        Path model = write("model.json", """
                {
                  "namespace": "dataimport.refs.test", "dslVersion": "3.0.0", "version": "1.0",
                  "concepts": [
                    { "name": "Org", "fields": [
                      { "name": "id", "type": "uuid", "id": true, "required": true },
                      { "name": "taxId", "type": "string", "unique": true } ] },
                    { "name": "Person", "fields": [
                      { "name": "id", "type": "uuid", "id": true, "required": true },
                      { "name": "name", "type": "string" },
                      { "name": "orgId", "type": "reference", "reference": { "target": "Org" } } ] }
                  ],
                  "dataImports": [
                    { "name": "People", "concept": "Person", "source": { "format": "csv" },
                      "fields": { "name": "name", "orgId": "org" },
                      "references": { "orgId": { "by": "vat" }, "name": { "by": "taxId" } } },
                    { "name": "PeopleOk", "concept": "Person", "source": { "format": "tsv" },
                      "fields": { "name": "name", "orgId": "org" },
                      "references": { "orgId": { "by": "taxId" } } }
                  ]
                }
                """);
        List<String> errors = validate(model);
        assertHas(errors, "references.orgId.by names 'vat', which is not a field of Org");
        assertHas(errors, "references.name is not a reference field of Person");
        assertTrue(errors.stream().noneMatch(e -> e.contains("PeopleOk")), "the valid recipe must pass: " + errors);
    }

    @Test
    void schemaRefusesAnUnknownFormatAndAPlainHttpUrl() throws Exception {
        JsonNode root = new ObjectMapper().readTree("""
                { "namespace": "dataimport.schema.test", "dslVersion": "3.0.0", "version": "1.0",
                  "concepts": [ %s ],
                  "dataImports": [ { "name": "X", "concept": "Word", "fields": { "text": "w" },
                    "source": { "format": "xml", "url": "http://example.org/words.csv" } } ] }
                """.formatted(WORD_CONCEPT));
        ValidationResult result = new JsonModelSchemaValidator().validateWithDiagnostics(root, "inline");
        String all = String.valueOf(result.getErrors());
        assertTrue(result.hasErrors(), "an xml format and a plain-http url must not pass the schema: " + all);
    }

    private List<String> validate(Path model) throws Exception {
        ResolvedModelSource resolvedSource = new ModelSourceResolver().resolve(model);
        ModelAst ast = new JsonModelParser().parse(resolvedSource);
        return new SemanticValidator().validate(ast);
    }

    private CompiledModel compile(Path model) throws Exception {
        ResolvedModelSource resolvedSource = new ModelSourceResolver().resolve(model);
        return new ModelCompiler().compile(new JsonModelParser().parse(resolvedSource));
    }

    private static void assertHas(List<String> errors, String fragment) {
        assertTrue(errors.stream().anyMatch(e -> e.contains(fragment)),
                "Expected an error containing \"" + fragment + "\", got: " + errors);
    }

    private static String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return String.valueOf(current.getMessage());
    }

    private Path write(String relative, String content) throws Exception {
        Path target = temp.resolve(relative);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content);
        return target;
    }
}
