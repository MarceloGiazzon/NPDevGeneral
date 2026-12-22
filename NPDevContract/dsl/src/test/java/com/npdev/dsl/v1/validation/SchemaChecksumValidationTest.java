package com.npdev.dsl.v1.validation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.ast.SchemaAst;
import com.npdev.dsl.v1.parser.JsonModelParser;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * D-H: {@code schemaObject.checksum} is a closed vocabulary ({@code cpf}, {@code cnpj}, {@code cpfCnpj}) for a text
 * value. The semantic validator refuses an unknown rule and a rule on a schema whose type is not text, each with a
 * fix hint. A plain field gets its validation from a domain type or, for an object/array field, from the schema of
 * a nested property, so those are the two places the rule can be written.
 */
class SchemaChecksumValidationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static List<String> validate(String json) throws Exception {
        ModelAst ast = new JsonModelParser().parse(MAPPER.readTree(json));
        return new SemanticValidator().validate(ast);
    }

    private static String model(String domainBaseType, String domainChecksum, String propertyType, String propertyChecksum) {
        return """
            {
              "dslVersion": "3.0.0", "namespace": "checksum.validation", "version": "1.0",
              "domainTypes": [
                { "name": "TaxId", "baseType": "%s", "normalization": ["trim", "alphanumericOnly", "uppercase"],
                  "validation": { "type": "%s", "checksum": "%s" } }
              ],
              "concepts": [
                { "name": "Person", "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true },
                  { "name": "taxId", "type": "%s", "domainType": "TaxId" },
                  { "name": "profile", "type": "object", "properties": {
                      "doc": { "type": "%s", "checksum": "%s" } } }
                ] }
              ]
            }
            """.formatted(domainBaseType, domainBaseType, domainChecksum, domainBaseType, propertyType, propertyChecksum);
    }

    @Test
    void everyKnownRuleOnTextIsAccepted() throws Exception {
        for (String rule : List.of("cpf", "cnpj", "cpfCnpj")) {
            List<String> errors = validate(model("string", rule, "string", rule));
            assertTrue(errors.stream().noneMatch(e -> e.contains("checksum")), rule + ": " + errors);
        }
    }

    @Test
    void anUnknownRuleIsRefusedByTheModelSchemaWhichNamesTheThreeValues() {
        ModelSchemaValidationException refused = assertThrows(ModelSchemaValidationException.class,
                () -> validate(model("string", "luhn", "string", "cpf")));

        assertTrue(refused.getMessage().contains("domainTypes[0].validation.checksum"), refused.getMessage());
        assertTrue(refused.getMessage().contains("cpfCnpj") && refused.getMessage().contains("Suggested fix"), refused.getMessage());
    }

    @Test
    void theSemanticRuleAlsoRefusesAnUnknownRuleWithAFixHintAndCorrectsACaseSlip() {
        // A model built in code never meets the schema, so the semantic validator is the second line of defence.
        List<String> errors = new ArrayList<>();
        FieldValueValidation.validateSchemaChecksums("Domain type TaxId validation", schema("string", "luhn"), "string", errors);
        FieldValueValidation.validateSchemaChecksums("Person field doc", schema("string", "CPFCNPJ"), "string", errors);
        FieldValueValidation.validateSchemaChecksums("Person field ok", schema("string", "cnpj"), "string", errors);

        assertEquals(2, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("checksum \"luhn\" is not a known check-digit rule")
                && errors.get(0).contains("suggestedFix") && errors.get(0).contains("[cpf, cnpj, cpfCnpj]"), errors.get(0));
        assertTrue(errors.get(1).contains("write \"cpfCnpj\""), errors.get(1));
    }

    private static SchemaAst schema(String type, String checksum) {
        return new SchemaAst(type, Map.of(), null, List.of(), List.of(), null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, checksum);
    }

    @Test
    void aRuleOnANonTextTypeIsRefusedWithAFixHint() throws Exception {
        List<String> errors = validate(model("int", "cpf", "integer", "cnpj"));

        assertTrue(errors.stream().anyMatch(e -> e.contains("Domain type TaxId validation")
                && e.contains("checks the digits of a text value") && e.contains("type is int")
                && e.contains("suggestedFix")), errors.toString());
        assertTrue(errors.stream().anyMatch(e -> e.contains("Person field profile.doc")
                && e.contains("checks the digits of a text value") && e.contains("type is integer")
                && e.contains("suggestedFix")), errors.toString());
    }

    @Test
    void aFlowInputPropertyIsCheckedToo() throws Exception {
        String json = """
            {
              "dslVersion": "3.0.0", "namespace": "checksum.flow", "version": "1.0",
              "concepts": [
                { "name": "Person", "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true }
                ] }
              ],
              "flows": [
                { "name": "Register", "concept": "Person",
                  "inputSchema": { "type": "object", "properties": {
                      "taxId": { "type": "string", "checksum": "cpf" },
                      "age": { "type": "integer", "checksum": "cpf" } } },
                  "steps": [ { "name": "ok", "type": "return", "value": "$input" } ] }
              ]
            }
            """;
        List<String> errors = validate(json);

        assertTrue(errors.stream().noneMatch(e -> e.contains("inputSchema.taxId") && e.contains("checksum")), errors.toString());
        assertTrue(errors.stream().anyMatch(e -> e.contains("Flow Register inputSchema.age")
                && e.contains("checks the digits of a text value")), errors.toString());
    }
}
