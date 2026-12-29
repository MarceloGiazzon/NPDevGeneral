package com.npdev.dsl.v1.validation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.parser.JsonModelParser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SEC-16 / B33 / B34: {@code parentField('<referenceField>', '<targetField>')} is valid in a concept's access rules,
 * invariants and field defaults, with a reference field of that concept and a field of the concept it points at. The
 * runtime refuses when the record cannot be found, so every mistake caught here is a lock-out that would otherwise only
 * show up as a 403 in production.
 */
class ParentFieldValidationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static List<String> validate(String visitAccessJson, String visitFieldAccessJson) throws Exception {
        String json = """
            {
              "dslVersion": "3.0.0", "namespace": "trial.parent", "version": "1.0",
              "concepts": [
                { "name": "Participant", "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true },
                  { "name": "coordinator", "type": "string" } ] },
                { "name": "Visit", "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true },
                  { "name": "participantId", "type": "reference", "reference": { "target": "Participant" } },
                  { "name": "coordinator", "type": "string" },
                  { "name": "note", "type": "string" %s } ],
                  "access": %s }
              ]
            }
            """.formatted(visitFieldAccessJson, visitAccessJson);
        ModelAst ast = new JsonModelParser().parse(MAPPER.readTree(json));
        return new SemanticValidator().validate(ast);
    }

    private static List<String> validateWrite(String writeRule) throws Exception {
        return validate("{\"write\": \"" + writeRule.replace("\"", "\\\"") + "\"}", "");
    }

    private static boolean mentions(List<String> errors, String... fragments) {
        return errors.stream().anyMatch(e -> {
            for (String fragment : fragments) {
                if (!e.contains(fragment)) {
                    return false;
                }
            }
            return true;
        });
    }

    @Test
    void parentFieldInAccessWriteWithAReferenceAndATargetFieldPasses() throws Exception {
        List<String> errors = validateWrite("parentField('participantId', 'coordinator') == $user.id");

        assertTrue(errors.stream().noneMatch(e -> e.contains("access.") || e.contains("parentField")),
                "a well-formed parentField must validate clean, got: " + errors);
    }

    @Test
    void parentFieldMayBeCombinedWithTheRowsOwnFields() throws Exception {
        List<String> errors = validateWrite(
                "coordinator == $user.id || parentField('participantId', 'coordinator') == $user.id");

        assertTrue(errors.stream().noneMatch(e -> e.contains("access.") || e.contains("parentField")), errors.toString());
    }

    @Test
    void anUnknownReferenceFieldIsRefused() throws Exception {
        List<String> errors = validateWrite("parentField('participant', 'coordinator') == $user.id");

        assertTrue(mentions(errors, "access.write", "parentField", "unknown field 'participant'"), errors.toString());
    }

    @Test
    void aFieldThatIsNotAReferenceIsRefused() throws Exception {
        List<String> errors = validateWrite("parentField('note', 'coordinator') == $user.id");

        assertTrue(mentions(errors, "access.write", "'note' is not a reference field"), errors.toString());
    }

    @Test
    void aTargetFieldTheParentDoesNotHaveIsRefused() throws Exception {
        List<String> errors = validateWrite("parentField('participantId', 'owner') == $user.id");

        assertTrue(mentions(errors, "access.write", "Participant has no field 'owner'"), errors.toString());
    }

    @Test
    void malformedArgumentsAreRefused() throws Exception {
        for (String rule : new String[] {
                "parentField('participantId') == $user.id",
                "parentField(participantId, coordinator) == $user.id",
                "parentField('participantId', 'coordinator', 'x') == $user.id"}) {
            List<String> errors = validateWrite(rule);

            assertTrue(mentions(errors, "access.write", "takes exactly two quoted field names"), rule + " -> " + errors);
        }
    }

    /** B34: a read rule may name the referenced record. */
    @Test
    void parentFieldInAccessReadPasses() throws Exception {
        List<String> errors = validate("{\"read\": \"parentField('participantId', 'coordinator') == $user.id\"}", "");

        assertTrue(errors.stream().noneMatch(e -> e.contains("access.") || e.contains("parentField")), errors.toString());
    }

    @Test
    void anUnknownTargetFieldInAccessReadIsRefused() throws Exception {
        List<String> errors = validate("{\"read\": \"parentField('participantId', 'owner') == $user.id\"}", "");

        assertTrue(mentions(errors, "access.read", "Participant has no field 'owner'"), errors.toString());
    }

    /** B33: invariants and defaults may name the referenced record. */
    private static List<String> validateVisit(String invariantsJson, String extraFieldJson) throws Exception {
        String json = """
            {
              "dslVersion": "3.0.0", "namespace": "trial.parent", "version": "1.0",
              "concepts": [
                { "name": "Participant", "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true },
                  { "name": "coordinator", "type": "string" },
                  { "name": "jobRole", "type": "string" },
                  { "name": "secret", "type": "string", "sensitive": true },
                  { "name": "salary", "type": "string", "access": { "read": "coordinator == $user.id" } } ] },
                { "name": "Visit", "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true },
                  { "name": "participantId", "type": "reference", "reference": { "target": "Participant" } },
                  { "name": "note", "type": "string" } %s ],
                  "invariants": [ %s ] }
              ]
            }
            """.formatted(extraFieldJson.isEmpty() ? "" : ", " + extraFieldJson, invariantsJson);
        return new SemanticValidator().validate(new JsonModelParser().parse(MAPPER.readTree(json)));
    }

    private static String invariant(String expression) {
        return "{ \"name\": \"NurseOnly\", \"expr\": \"" + expression + "\" }";
    }

    @Test
    void parentFieldInAnInvariantPasses() throws Exception {
        List<String> errors = validateVisit(
                invariant("participantId == null || parentField('participantId', 'jobRole') == 'nurse'"), "");

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void aWrongNameInAnInvariantIsRefused() throws Exception {
        assertTrue(mentions(validateVisit(invariant("parentField('participant', 'jobRole') == 'nurse'"), ""),
                "invariant NurseOnly", "unknown field 'participant'"));
        assertTrue(mentions(validateVisit(invariant("parentField('participantId', 'role') == 'nurse'"), ""),
                "invariant NurseOnly", "Participant has no field 'role'"));
        assertTrue(mentions(validateVisit(invariant("parentField('note', 'jobRole') == 'nurse'"), ""),
                "invariant NurseOnly", "'note' is not a reference field"));
    }

    /** The runtime reads the row by the declared name, so another spelling would deny every write. */
    @Test
    void aNameSpelledInAnotherCaseIsRefused() throws Exception {
        assertTrue(mentions(validateVisit(invariant("parentField('participantid', 'jobRole') == 'nurse'"), ""),
                "the field is spelled 'participantId'"));
        assertTrue(mentions(validateVisit(invariant("parentField('participantId', 'jobrole') == 'nurse'"), ""),
                "the field is spelled 'jobRole'"));
    }

    @Test
    void parentFieldInADefaultExpressionPasses() throws Exception {
        List<String> errors = validateVisit("", "{ \"name\": \"roleCopy\", \"type\": \"string\", "
                + "\"defaultExpression\": \"parentField('participantId', 'jobRole')\" }");

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void aDefaultMayNotCopyASensitiveValue() throws Exception {
        List<String> errors = validateVisit("", "{ \"name\": \"copy\", \"type\": \"string\", "
                + "\"defaultExpression\": \"parentField('participantId', 'secret')\" }");

        assertTrue(mentions(errors, "field copy defaultExpression", "sensitive"), errors.toString());
    }

    @Test
    void aDefaultMayNotCopyAValueThatHasItsOwnReadRule() throws Exception {
        List<String> errors = validateVisit("", "{ \"name\": \"copy\", \"type\": \"string\", "
                + "\"defaultExpression\": \"parentField('participantId', 'salary')\" }");

        assertTrue(mentions(errors, "field copy defaultExpression", "its own access.read"), errors.toString());
    }

    @Test
    void aDefaultThroughAnUnknownReferenceFieldIsRefused() throws Exception {
        List<String> errors = validateVisit("", "{ \"name\": \"copy\", \"type\": \"string\", "
                + "\"defaultExpression\": \"parentField('nobody', 'jobRole')\" }");

        assertTrue(mentions(errors, "field copy defaultExpression", "unknown field 'nobody'"), errors.toString());
    }

    /** The runtime reads one record by id, so it cannot follow several ids or a stored business key. */
    @Test
    void aReferenceThatCannotBeFollowedByIdIsRefused() throws Exception {
        List<String> several = validateVisit(invariant("parentField('team', 'jobRole') == 'nurse'"),
                "{ \"name\": \"team\", \"type\": \"reference\", "
                        + "\"reference\": { \"target\": \"Participant\", \"multiple\": true } }");
        assertTrue(mentions(several, "invariant NurseOnly", "holds several references"), several.toString());

        List<String> byKey = validateVisit(invariant("parentField('lead', 'jobRole') == 'nurse'"),
                "{ \"name\": \"lead\", \"type\": \"reference\", "
                        + "\"reference\": { \"target\": \"Participant\", \"via\": \"coordinator\" } }");
        assertTrue(mentions(byKey, "stores Participant.coordinator instead of the record id"), byKey.toString());

        List<String> byId = validateVisit(invariant("parentField('lead', 'jobRole') == 'nurse'"),
                "{ \"name\": \"lead\", \"type\": \"reference\", "
                        + "\"reference\": { \"target\": \"Participant\", \"via\": \"id\" } }");
        assertTrue(byId.stream().noneMatch(e -> e.contains("parentField")), byId.toString());
    }

    @Test
    void parentFieldInADerivedExpressionIsRefused() throws Exception {
        List<String> errors = validateVisit("", "{ \"name\": \"copy\", \"type\": \"string\", "
                + "\"derivedExpression\": \"parentField('participantId', 'jobRole')\" }");

        assertTrue(mentions(errors, "field copy derivedExpression", "stale"), errors.toString());
    }

    /** REG-364: a delete rule may consult the parent exactly like write. */
    private static List<String> validateDelete(String deleteRule) throws Exception {
        return validate("{\"delete\": \"" + deleteRule.replace("\"", "\\\"") + "\"}", "");
    }

    @Test
    void parentFieldInAccessDeleteWithAReferenceAndATargetFieldPasses() throws Exception {
        List<String> errors = validateDelete("parentField('participantId', 'coordinator') == $user.id");

        assertTrue(errors.stream().noneMatch(e -> e.contains("access.") || e.contains("parentField")),
                "a well-formed parentField in delete must validate clean, got: " + errors);
    }

    @Test
    void anUnknownReferenceFieldInDeleteIsRefusedNamingAccessDelete() throws Exception {
        List<String> errors = validateDelete("parentField('participant', 'coordinator') == $user.id");

        assertTrue(mentions(errors, "access.delete", "parentField", "unknown field 'participant'"), errors.toString());
    }

    @Test
    void aTargetFieldTheParentDoesNotHaveIsRefusedInDelete() throws Exception {
        List<String> errors = validateDelete("parentField('participantId', 'owner') == $user.id");

        assertTrue(mentions(errors, "access.delete", "Participant has no field 'owner'"), errors.toString());
    }

    @Test
    void malformedArgumentsInDeleteAreRefused() throws Exception {
        List<String> errors = validateDelete("parentField('participantId') == $user.id");

        assertTrue(mentions(errors, "access.delete", "takes exactly two quoted field names"), errors.toString());
    }

    @Test
    void parentFieldInAFieldLevelRuleIsRefused() throws Exception {
        List<String> errors = validate("{\"write\": \"coordinator == $user.id\"}",
                ", \"access\": {\"write\": \"parentField('participantId', 'coordinator') == $user.id\"}");

        assertTrue(mentions(errors, "field 'note'", "not in a field-level rule"), errors.toString());
    }
}
