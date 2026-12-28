package com.npdev.dsl.v1;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.validation.SemanticValidator;
import com.npdev.dsl.v1.validation.ValidationDiagnostic;
import com.npdev.dsl.v1.validation.ValidationResult;
import com.npdev.dsl.v1.validation.ValidationSeverity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An app that composes a built-in platform pack cannot label that pack's concepts, so their missing {@code ui.label}
 * is not reported to its author. Everything else about those concepts, and every label the author can write, still is.
 */
class PlatformPackLabelWarningTest {

    private static final Path SHIPPED_IDENTITY_PACK = Path.of("..", "packs", "identity", "pack.json");

    private static final String OWN_CONCEPT = """
            { "name": "Product", "fields": [
                { "name": "id", "type": "uuid", "id": true, "required": true },
                { "name": "name", "type": "string" } ] }
            """;

    @TempDir
    Path dir;

    @Test
    void theShippedIdentityPackAddsNoLabelWarningAndTheAppsOwnConceptStillWarns() throws Exception {
        for (String alias : List.of("identity", "auth")) {
            ValidationResult result = validateApp(alias, Files.readString(SHIPPED_IDENTITY_PACK), alias, OWN_CONCEPT);

            assertEquals(List.of("missing_concept_label Product", "missing_field_label Product.name"),
                    labelFindings(result), "alias " + alias);
            assertTrue(result.getWarnings().stream().noneMatch(w -> w.contains(alias + "::")),
                    "alias " + alias + ": " + result.getWarnings());
        }
    }

    @Test
    void aPackThatIsNotBuiltInStillWarns() throws Exception {
        ValidationResult result = validateApp("acme", pack("acme", """
                { "name": "Widget", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "colour", "type": "string" } ] }
                """), "acme", OWN_CONCEPT);

        assertEquals(List.of("missing_concept_label Product", "missing_concept_label acme::Widget",
                        "missing_field_label Product.name", "missing_field_label acme::Widget.colour"),
                labelFindings(result));
    }

    @Test
    void thePackContentValidatedOnItsOwnStillWarnsForEveryMissingLabel() throws Exception {
        JsonNode concepts = new ObjectMapper().readTree(SHIPPED_IDENTITY_PACK.toFile()).get("concepts");
        long expected = 0;
        for (JsonNode concept : concepts) {
            expected += concept.path("ui").hasNonNull("label") ? 0 : 1;
            for (JsonNode field : concept.get("fields")) {
                expected += field.path("id").asBoolean(false) || field.path("ui").hasNonNull("label") ? 0 : 1;
            }
        }
        Path model = write("model.json", """
                { "namespace": "pack.alone", "dslVersion": "3.0.0", "version": "1.0", "concepts": %s }
                """.formatted(concepts.toString()));

        ValidationResult result = new SemanticValidator().validateWithWarnings(new JsonModelParser().parse(model));

        assertTrue(expected > 0, "the shipped identity pack has labels now: this exemption has nothing left to do");
        assertEquals(expected, labelFindings(result).size(), labelFindings(result).toString());
    }

    @Test
    void anyOtherFindingAboutAPlatformPackConceptStillShows() throws Exception {
        ValidationResult result = validateApp("identity", pack("identity", """
                { "name": "User", "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "username", "type": "string", "ui": { "width": "huge" } },
                    { "name": "email", "type": "string", "ui": { "visibleWhen": "nope == 'x'" } } ] }
                """), "identity", OWN_CONCEPT);

        assertTrue(has(result, "invalid_width_hint", "identity::User", ValidationSeverity.WARNING),
                result.getDiagnostics().toString());
        assertTrue(has(result, "unknown_interaction_field_ref", "identity::User", ValidationSeverity.ERROR),
                result.getDiagnostics().toString());
        assertTrue(result.getErrors().stream().anyMatch(e -> e.contains("identity::User")),
                result.getErrors().toString());
    }

    @Test
    void theAppsOwnSpecializationWarnsForWhatItCanLabelAndNotForInheritedPlatformFields() throws Exception {
        ValidationResult result = validateApp("identity", Files.readString(SHIPPED_IDENTITY_PACK), "identity", """
                { "name": "Employee", "specializes": "identity::User", "fields": [
                    { "name": "badge", "type": "string" } ] }
                """);

        assertEquals(List.of("missing_concept_label Employee", "missing_field_label Employee.badge"),
                labelFindings(result));
    }

    private ValidationResult validateApp(String folder, String packJson, String alias, String ownConcept)
            throws IOException {
        write(folder + "/packs/" + alias + "/pack.json", packJson);
        Path model = write(folder + "/model.json", """
                {
                  "namespace": "label.demo", "dslVersion": "3.0.0", "version": "1.0",
                  "packs": [ { "$ref": "packs/%s/pack.json", "as": "%s" } ],
                  "concepts": [ %s ]
                }
                """.formatted(alias, alias, ownConcept));
        return new SemanticValidator().validateWithWarnings(new JsonModelParser().parse(model));
    }

    private static String pack(String id, String concept) {
        return """
                { "pack": "%s", "version": "1.0.0", "dslVersion": "3.0.0", "namespace": "com.example.%s",
                  "concepts": [ %s ] }
                """.formatted(id, id, concept);
    }

    private Path write(String relative, String content) throws IOException {
        Path file = dir.resolve(relative);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content);
    }

    /** "code Concept[.field]" for every missing-label diagnostic, sorted. */
    private static List<String> labelFindings(ValidationResult result) {
        List<String> found = new ArrayList<>();
        for (ValidationDiagnostic d : result.getDiagnostics()) {
            if ("missing_concept_label".equals(d.getCode()) || "missing_field_label".equals(d.getCode())) {
                found.add(d.getCode() + " " + d.getConcept() + (d.getField() == null ? "" : "." + d.getField()));
            }
        }
        found.sort(null);
        return found;
    }

    private static boolean has(ValidationResult result, String code, String concept, ValidationSeverity severity) {
        return result.getDiagnostics().stream().anyMatch(d -> code.equals(d.getCode())
                && concept.equals(d.getConcept()) && d.getSeverity() == severity);
    }
}
