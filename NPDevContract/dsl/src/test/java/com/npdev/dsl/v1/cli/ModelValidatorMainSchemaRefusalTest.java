package com.npdev.dsl.v1.cli;

import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.dsl.v1.validation.SemanticValidator;
import com.npdev.dsl.v1.validation.ValidationDiagnostic;
import com.npdev.dsl.v1.validation.ValidationLayer;
import com.npdev.dsl.v1.validation.ValidationSeverity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-367: an authoring AI that gets a schema error back must not have to wait a second round to learn that a concept
 * has no access rule. Before this, {@code ModelValidatorMain} reported the schema errors alone (a refused model has no
 * AST, so the semantic phase never ran) and the default-deny error appeared only after they were fixed.
 */
class ModelValidatorMainSchemaRefusalTest {

    private static final String RIDE = "{ \"name\": \"Ride\", %s \"fields\": [ { \"name\": \"id\", \"type\": \"uuid\", \"id\": true, \"required\": true } ] }";
    private static final String DRIVER = "{ \"name\": \"Driver\", \"fields\": [ { \"name\": \"id\", \"type\": \"uuid\", \"id\": true, \"required\": true } ] }";

    private static Path write(Path dir, String name, String extraConceptMember) throws Exception {
        Path path = dir.resolve(name);
        Files.writeString(path, """
                { "dslVersion": "3.0.0", "namespace": "reg367.cli", "version": "1.0",
                  "concepts": [ %s, %s ],
                  "roles": [ { "name": "Rider", "grants": ["EXECUTE_FLOW"], "concepts": { "Driver": ["read"] } } ] }
                """.formatted(RIDE.formatted(extraConceptMember), DRIVER));
        return path;
    }

    private static boolean isDefaultDeny(ValidationDiagnostic d) {
        return d.getSeverity() == ValidationSeverity.ERROR && d.getMessage().contains("Concept Ride has no read/write rule");
    }

    @Test
    void aSchemaErrorAndAMissingAccessRuleComeBackInTheSameRound(@TempDir Path dir) throws Exception {
        List<ValidationDiagnostic> diagnostics = new ArrayList<>();
        ModelAst ast = ModelValidatorMain.parseCollectingDiagnostics(
                new JsonModelParser(), write(dir, "refused.json", "\"inventedKey\": true,"), diagnostics);

        assertNull(ast, "a model the schema refused has no AST");
        assertTrue(diagnostics.stream().anyMatch(d -> d.getLayer() == ValidationLayer.STRUCTURAL
                && d.getMessage().contains("inventedKey")), diagnostics.toString());
        ValidationDiagnostic defaultDeny = diagnostics.stream().filter(ModelValidatorMainSchemaRefusalTest::isDefaultDeny)
                .findFirst().orElse(null);
        assertNotNull(defaultDeny, "the default-deny error must arrive with the schema error: " + diagnostics);
        assertEquals(ValidationLayer.SEMANTIC, defaultDeny.getLayer());
        assertEquals("Ride", defaultDeny.getConcept());
        assertEquals("concepts[Ride]", defaultDeny.getPath());
        assertEquals("missing_access_rule", defaultDeny.getCode());
        assertTrue(defaultDeny.getSuggestedFix() != null && defaultDeny.getSuggestedFix().contains("Ride"), defaultDeny.toString());
    }

    @Test
    void theErrorReportedEarlyIsTheOneTheNextRoundWouldHaveReported(@TempDir Path dir) throws Exception {
        List<ValidationDiagnostic> early = new ArrayList<>();
        ModelValidatorMain.parseCollectingDiagnostics(
                new JsonModelParser(), write(dir, "refused.json", "\"inventedKey\": true,"), early);

        // the author fixes ONLY the schema error and validates again
        ModelAst fixed = new JsonModelParser().parse(write(dir, "fixed.json", ""));
        List<ValidationDiagnostic> next = new SemanticValidator().validateWithWarnings(fixed).getDiagnostics();

        ValidationDiagnostic first = early.stream().filter(ModelValidatorMainSchemaRefusalTest::isDefaultDeny).findFirst().orElseThrow();
        ValidationDiagnostic second = next.stream().filter(ModelValidatorMainSchemaRefusalTest::isDefaultDeny).findFirst().orElseThrow();
        assertEquals(second.getMessage(), first.getMessage());
        assertEquals(second.getCode(), first.getCode());
        assertEquals(second.getConcept(), first.getConcept());
        assertEquals(second.getSuggestedFix(), first.getSuggestedFix());
        assertEquals(1, early.stream().filter(ModelValidatorMainSchemaRefusalTest::isDefaultDeny).count(), "reported once, not twice");
    }

    @Test
    void aModelThatPassesTheSchemaGetsNoSecondCopyFromTheScan(@TempDir Path dir) throws Exception {
        List<ValidationDiagnostic> diagnostics = new ArrayList<>();
        ModelAst ast = ModelValidatorMain.parseCollectingDiagnostics(
                new JsonModelParser(), write(dir, "valid.json", ""), diagnostics);

        assertNotNull(ast);
        assertEquals(List.of(), diagnostics, "the semantic phase reports default deny for a parsed model; the scan stays out");
    }

    @Test
    void aSchemaRefusedModelWhoseConceptsAllHaveRulesAddsNothing(@TempDir Path dir) throws Exception {
        Path path = write(dir, "ruled.json", "\"inventedKey\": true, \"access\": { \"read\": \"true\", \"write\": \"true\" },");
        List<ValidationDiagnostic> diagnostics = new ArrayList<>();
        ModelValidatorMain.parseCollectingDiagnostics(new JsonModelParser(), path, diagnostics);

        assertTrue(diagnostics.stream().noneMatch(d -> d.getLayer() == ValidationLayer.SEMANTIC), diagnostics.toString());
        assertTrue(diagnostics.stream().anyMatch(d -> d.getMessage().contains("inventedKey")), diagnostics.toString());
    }
}
