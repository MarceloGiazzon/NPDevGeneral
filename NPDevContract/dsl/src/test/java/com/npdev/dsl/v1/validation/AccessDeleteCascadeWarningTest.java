package com.npdev.dsl.v1.validation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.parser.JsonModelParser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-364: a database cascade (onDelete cascade / nullify) removes or rewrites child rows WITHOUT consulting the
 * child's own row rules, so a child concept that guards itself with access.delete (or locks rows through
 * parentField in access.write) is only guarded against a direct delete. The validator warns (never refuses): the
 * parent's own access.delete is the one door, or onDelete should be restrict.
 */
class AccessDeleteCascadeWarningTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static List<String> warnings(String onDelete, String childAccess) throws Exception {
        String json = """
                {
                  "dslVersion": "3.0.0", "namespace": "ledger.cascade", "version": "1.0",
                  "concepts": [
                    { "name": "Entry", "fields": [
                      { "name": "id", "type": "uuid", "id": true, "required": true },
                      { "name": "status", "type": "string" } ] },
                    { "name": "Line", "fields": [
                      { "name": "id", "type": "uuid", "id": true, "required": true },
                      { "name": "entryId", "type": "reference", "reference": { "target": "Entry"%s } } ]%s }
                  ]
                }
                """.formatted(
                onDelete == null ? "" : ", \"onDelete\": \"" + onDelete + "\"",
                childAccess == null ? "" : ", \"access\": " + childAccess);
        ModelAst ast = new JsonModelParser().parse(MAPPER.readTree(json));
        return new SemanticValidator().validateWithWarnings(ast).getWarnings();
    }

    private static boolean cascadeWarning(List<String> warnings) {
        return warnings.stream().anyMatch(w -> w.contains("Line") && w.contains("Entry")
                && w.contains("cascade") && w.contains("access.delete"));
    }

    @Test
    void aChildWithADeleteRuleUnderACascadeWarnsNamingBothConcepts() throws Exception {
        List<String> warnings = warnings("cascade", "{\"delete\": \"$user.roles.contains('ADMIN')\"}");

        assertTrue(cascadeWarning(warnings), "expected the cascade warning, got: " + warnings);
    }

    @Test
    void aChildWhoseWriteRuleReadsTheParentUnderACascadeWarns() throws Exception {
        List<String> warnings = warnings("cascade",
                "{\"write\": \"parentField('entryId', 'status') == 'DRAFT'\"}");

        assertTrue(cascadeWarning(warnings), "expected the cascade warning, got: " + warnings);
    }

    @Test
    void nullifyIsTheSameWarningFamily() throws Exception {
        List<String> warnings = warnings("nullify", "{\"delete\": \"$user.roles.contains('ADMIN')\"}");

        assertTrue(warnings.stream().anyMatch(w -> w.contains("Line") && w.contains("Entry") && w.contains("nullify")),
                "expected a nullify warning, got: " + warnings);
    }

    @Test
    void restrictAndTheDefaultNeverWarn() throws Exception {
        assertEquals(List.of(), warnings("restrict", "{\"delete\": \"$user.roles.contains('ADMIN')\"}").stream()
                .filter(w -> w.contains("access.delete")).toList());
        assertEquals(List.of(), warnings(null, "{\"delete\": \"$user.roles.contains('ADMIN')\"}").stream()
                .filter(w -> w.contains("access.delete")).toList());
    }

    @Test
    void aCascadeChildWithoutADeleteOrParentRuleDoesNotWarn() throws Exception {
        assertEquals(List.of(), warnings("cascade", "{\"write\": \"$user.roles.contains('ADMIN')\"}").stream()
                .filter(w -> w.contains("cascade") && w.contains("Line")).toList());
        assertEquals(List.of(), warnings("cascade", null).stream()
                .filter(w -> w.contains("cascade") && w.contains("Line")).toList());
    }
}
