package com.npdev.dsl.v1.validation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.parser.JsonModelParser;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-367: the default-deny check also runs on a model the schema refused, off the resolved JSON, so an authoring AI
 * gets it in the same validator round as its schema errors. The scan and the semantic phase read the model in two
 * different ways and apply ONE rule ({@code RoleValidation.reportDefaultDeny}); the parity cases below are what keeps
 * the two readers from drifting apart.
 */
class DefaultDenyScanTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FIELDS =
            "\"fields\": [ { \"name\": \"id\", \"type\": \"uuid\", \"id\": true, \"required\": true } ]";

    private static JsonNode model(String conceptsJson, String rolesJson) throws Exception {
        return MAPPER.readTree("""
                { "dslVersion": "3.0.0", "namespace": "default.deny.scan", "version": "1.0",
                  "concepts": [ %s ], "roles": %s }
                """.formatted(conceptsJson, rolesJson));
    }

    private static final String ONE_ROLE_GRANTING_GRANTED = "[ { \"name\": \"Rider\", \"concepts\": { \"Granted\": [\"read\"] } } ]";

    /** What the semantic phase says about default deny for this (schema-valid) model, as comparable text. */
    private static List<String> semanticAnswer(JsonNode model) throws Exception {
        ModelAst ast = new JsonModelParser().parse(model);
        return new SemanticValidator().validateWithWarnings(ast).getDiagnostics().stream()
                .filter(d -> d.getSeverity() == ValidationSeverity.ERROR && d.getMessage().contains("has no read/write rule"))
                .map(DefaultDenyScanTest::describe)
                .toList();
    }

    private static List<String> scanAnswer(JsonNode model) {
        return DefaultDenyScan.scan(model, Map.of()).stream().map(DefaultDenyScanTest::describe).toList();
    }

    private static String describe(ValidationDiagnostic d) {
        return d.getLayer() + "|" + d.getSeverity() + "|" + d.getCode() + "|" + d.getConcept() + "|" + d.getMessage()
                + "|" + d.getSuggestedFix();
    }

    private void assertParity(JsonNode model, String... expectedConcepts) throws Exception {
        List<String> semantic = semanticAnswer(model);
        List<String> scanned = scanAnswer(model);
        assertEquals(semantic, scanned, "the scan must say exactly what the semantic phase says");
        assertEquals(expectedConcepts.length, scanned.size(), scanned.toString());
        for (String concept : expectedConcepts) {
            assertTrue(scanned.stream().anyMatch(s -> s.contains("Concept " + concept + " has no read/write rule")),
                    concept + " not reported in " + scanned);
        }
    }

    @Test
    void unruledConceptsAreReportedExactlyAsTheSemanticPhaseReportsThem() throws Exception {
        assertParity(model(
                "{ \"name\": \"Granted\", " + FIELDS + " },"
                        + "{ \"name\": \"Ruled\", \"access\": { \"read\": \"$user.id == id\" }, " + FIELDS + " },"
                        + "{ \"name\": \"DeleteOnly\", \"access\": { \"delete\": \"false\" }, " + FIELDS + " },"
                        + "{ \"name\": \"Open\", \"access\": { \"read\": \"true\", \"write\": \"true\" }, " + FIELDS + " },"
                        + "{ \"name\": \"Platform\", \"system\": true, " + FIELDS + " },"
                        + "{ \"name\": \"Ride\", " + FIELDS + " },"
                        + "{ \"name\": \"Trip\", \"access\": {}, " + FIELDS + " }",
                ONE_ROLE_GRANTING_GRANTED), "Ride", "Trip");
    }

    @Test
    void aBlankAccessRuleIsNoRuleInBothReaders() throws Exception {
        assertParity(model(
                "{ \"name\": \"Granted\", " + FIELDS + " },"
                        + "{ \"name\": \"Blank\", \"access\": { \"read\": \"  \" }, " + FIELDS + " }",
                ONE_ROLE_GRANTING_GRANTED), "Blank");
    }

    @Test
    void aRoleGrantMatchesTheConceptNameIgnoringCase() throws Exception {
        assertParity(model(
                "{ \"name\": \"Ride\", " + FIELDS + " }, { \"name\": \"Trip\", " + FIELDS + " }",
                "[ { \"name\": \"Rider\", \"concepts\": { \"ride\": [\"read\"] } } ]"), "Trip");
    }

    @Test
    void aModelWithNoRolesIsNotJudgedByTheScanBecauseTheSemanticPhaseOnlyWarnsThere() throws Exception {
        JsonNode noRoles = MAPPER.readTree("""
                { "dslVersion": "3.0.0", "namespace": "n", "version": "1.0",
                  "concepts": [ { "name": "Note", %s } ] }
                """.formatted(FIELDS));
        assertEquals(List.of(), scanAnswer(noRoles));
        assertEquals(List.of(), semanticAnswer(noRoles));
        JsonNode emptyRoles = model("{ \"name\": \"Note\", " + FIELDS + " }", "[]");
        assertEquals(List.of(), scanAnswer(emptyRoles));
    }

    @Test
    void aConceptFromABuiltInPlatformPackIsExemptAndOtherPacksAreNot() throws Exception {
        JsonNode m = model("{ \"name\": \"identity::Credential\", " + FIELDS + " },"
                + "{ \"name\": \"payments::Charge\", " + FIELDS + " }", ONE_ROLE_GRANTING_GRANTED);
        List<ValidationDiagnostic> scanned = DefaultDenyScan.scan(m,
                Map.of("identity::Credential", "identity", "payments::Charge", "payments"));
        assertEquals(1, scanned.size(), scanned.toString());
        assertTrue(scanned.get(0).getMessage().startsWith("Concept payments::Charge has no read/write rule"), scanned.toString());
        assertEquals("payments::Charge", scanned.get(0).getConcept(), "the whole qualified name, not the pack id");
        assertEquals("concepts[payments::Charge]", scanned.get(0).getPath());
    }

    @Test
    void aSpecializationIsNotJudgedBecauseItMayInheritTheBaseAccess() throws Exception {
        JsonNode m = model(
                "{ \"name\": \"Base\", \"access\": { \"read\": \"true\", \"write\": \"true\" }, " + FIELDS + " },"
                        + "{ \"name\": \"Child\", \"specializes\": \"Base\", " + FIELDS + " }",
                ONE_ROLE_GRANTING_GRANTED);
        assertEquals(List.of(), scanAnswer(m));
        assertEquals(List.of(), semanticAnswer(m), "the semantic phase agrees: Child inherits the base access");
    }

    @Test
    void whatTheSchemaAlreadyComplainsAboutIsNeverReportedAsMissingARule() throws Exception {
        // access as a string, a number in access.read, a role with concepts as an array: the structural error names each.
        JsonNode stringAccess = model("{ \"name\": \"A\", \"access\": \"true\", " + FIELDS + " }", ONE_ROLE_GRANTING_GRANTED);
        assertEquals(List.of(), scanAnswer(stringAccess));
        JsonNode numberRead = model("{ \"name\": \"A\", \"access\": { \"read\": 1 }, " + FIELDS + " }", ONE_ROLE_GRANTING_GRANTED);
        assertEquals(List.of(), scanAnswer(numberRead));
        JsonNode brokenRole = model("{ \"name\": \"A\", " + FIELDS + " }",
                "[ { \"name\": \"Rider\", \"concepts\": [\"A\"] } ]");
        assertEquals(List.of(), scanAnswer(brokenRole), "a role whose concepts is not an object ends the scan");
        JsonNode roleNotObject = model("{ \"name\": \"A\", " + FIELDS + " }", "[ \"Rider\" ]");
        assertEquals(List.of(), scanAnswer(roleNotObject));
        JsonNode conceptsNotArray = MAPPER.readTree("{ \"concepts\": {}, \"roles\": [ { \"name\": \"R\", \"concepts\": {} } ] }");
        assertEquals(List.of(), scanAnswer(conceptsNotArray));
    }

    @Test
    void aConceptWithoutAUsableNameIsSkippedNotACrash() throws Exception {
        JsonNode m = model("{ " + FIELDS + " }, \"stray\", { \"name\": 7 }, { \"name\": \"Ride\", " + FIELDS + " }",
                ONE_ROLE_GRANTING_GRANTED);
        List<ValidationDiagnostic> scanned = DefaultDenyScan.scan(m, null);
        assertEquals(1, scanned.size(), scanned.toString());
        assertTrue(scanned.get(0).getMessage().startsWith("Concept Ride has no read/write rule"), scanned.toString());
    }

    @Test
    void nothingToScanIsNothingReported() {
        assertEquals(List.of(), DefaultDenyScan.scan(null, Map.of()));
        assertEquals(List.of(), DefaultDenyScan.scan(MAPPER.createArrayNode(), Map.of()));
        assertEquals(List.of(), DefaultDenyScan.scan(MAPPER.createObjectNode(), Map.of()));
    }

    @Test
    void theRefusalCarriesTheResolvedModelWithoutChangingItsMessage() throws Exception {
        JsonNode root = model("{ \"name\": \"Ride\", " + FIELDS + " }", ONE_ROLE_GRANTING_GRANTED);
        var plain = new ModelSchemaValidationException("src", List.of());
        var carrying = plain.withResolvedModel(root, Map.of("Ride", "payments"));
        assertEquals(plain.getMessage(), carrying.getMessage());
        assertEquals(plain.getDiagnostics(), carrying.getDiagnostics());
        assertTrue(plain.getResolvedRoot().isEmpty());
        assertEquals(root, carrying.getResolvedRoot().orElseThrow());
        assertEquals(Map.of("Ride", "payments"), carrying.getPackIdByConceptName());
    }
}
