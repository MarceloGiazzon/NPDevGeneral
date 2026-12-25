package com.npdev.dsl.v1.validation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.parser.JsonModelParser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A model's rules are either enforced or refused: a rule the running app cannot read, or that names something it
 * never has, must not validate. Each refusal here has a valid twin of the same shape in {@link #validTwinsStillPass}.
 */
class RuleReadabilityValidationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String MODEL = """
        {
          "dslVersion": "3.0.0", "namespace": "rules.readable", "version": "1.0",
          "concepts": [
            { "name": "Request",
              "fields": [
                { "name": "id", "type": "uuid", "id": true, "required": true },
                { "name": "total", "type": "integer" },
                { "name": "qty", "type": "integer" },
                { "name": "title", "type": "string" },
                { "name": "approved", "type": "boolean" },
                { "name": "due", "type": "date" },
                { "name": "extra", "type": "object", "properties": { "note": { "type": "string" } } },
                { "name": "owner", "type": "reference", "reference": { "target": "Person" } },
                { "name": "items", "type": "array", "items": { "type": "object",
                    "properties": { "sku": { "type": "string" }, "n": { "type": "integer" } } } },
                { "name": "status", "type": "enum", "enumValues": ["Draft", "Closed"] } ],
              "invariants": [ { "name": "TheRule", "type": "expression", "expr": %s } ],
              "lifecycle": { "statusField": "status", "states": [ {"value":"Draft","initial":true}, {"value":"Closed"} ],
                "transitions": [ { "from": "Draft", "to": "Closed", "guard": %s } ] } },
            { "name": "Person", "fields": [
                { "name": "id", "type": "uuid", "id": true, "required": true },
                { "name": "name", "type": "string" } ] }
          ]
        }
        """;

    private static List<String> validate(String invariant, String guard) throws Exception {
        String json = MODEL.formatted(MAPPER.writeValueAsString(invariant), MAPPER.writeValueAsString(guard));
        ModelAst ast = new JsonModelParser().parse(MAPPER.readTree(json));
        return new SemanticValidator().validate(ast);
    }

    private static void refusedInvariant(String expression, String... expected) throws Exception {
        List<String> errors = validate(expression, "total > 0");
        assertTrue(errors.stream().anyMatch(error -> error.contains("Request") && error.contains("TheRule")
                        && java.util.Arrays.stream(expected).allMatch(error::contains)),
                "expected the invariant '" + expression + "' to be refused mentioning "
                        + String.join(" + ", expected) + ", got: " + errors);
    }

    private static void refusedGuard(String guard, String... expected) throws Exception {
        List<String> errors = validate("total >= 0", guard);
        assertTrue(errors.stream().anyMatch(error -> error.contains("Request") && error.contains("Draft -> Closed")
                        && java.util.Arrays.stream(expected).allMatch(error::contains)),
                "expected the guard '" + guard + "' to be refused mentioning "
                        + String.join(" + ", expected) + ", got: " + errors);
    }

    @Test
    void anUnknownFunctionIsRefused() throws Exception {
        refusedInvariant("banana(qty) > 3", "banana");
        refusedInvariant("count(items) > 0", "count", "rollups");
        refusedInvariant("total > 0 && banana(qty)", "banana");
        refusedGuard("banana(total) > 1", "banana");
        refusedGuard("title.matches('a.*')", "matches");
    }

    @Test
    void brokenSyntaxIsRefused() throws Exception {
        refusedInvariant("qty >>> ??? 3", "cannot be read");
        refusedInvariant("qty > (3", "cannot be read");
        refusedGuard("qty > (3", "cannot be read");
        // Its own advice: without one the diagnostics said to "replace 'format' with a supported value".
        String guard = validate("total >= 0", "qty > (3").stream()
                .filter(error -> error.contains("Draft -> Closed")).findFirst().orElseThrow();
        String advice = ValidationDiagnosticNormalizer.semanticDiagnostic(guard, ValidationSeverity.ERROR)
                .getSuggestedFix();
        assertTrue(advice.startsWith("Write the guard as one condition"), advice);
    }

    @Test
    void aFunctionUsedWrongIsRefused() throws Exception {
        refusedInvariant("title.matches()", "matches");
        refusedInvariant("items.all(qty)", "all");
        refusedInvariant("title.matches('[')", "matches");
        refusedInvariant("sum(items, qty)", "boolean");
        refusedInvariant("length(title)", "boolean");
    }

    @Test
    void userInAnInvariantIsRefusedWithTheWayToSayIt() throws Exception {
        refusedInvariant("total == 0 || $user.roles.contains('Manager')", "$user", "guard", "access");
        refusedInvariant("$user.id != null", "$user");
        refusedInvariant("$params.limit > total", "$params");
    }

    @Test
    void aFieldTypoIsRefusedAtEveryPosition() throws Exception {
        refusedInvariant("total > 10 || stagee != 'Closed'", "stagee");
        refusedInvariant("total > 10 && qty > 0 && titel != 'x'", "titel");
        refusedInvariant("total > 10 ? qty > 0 : qtyy > 0", "qtyy");
        refusedInvariant("title in ['a', titel]", "titel");
        refusedInvariant("total > coalesce(qty, totl)", "totl");
        refusedInvariant("items.all(item => item.n > qtyy)", "qtyy");
        refusedInvariant("total > 0 || Status == 'Closed'", "Status", "status");
        refusedInvariant("total > 0 || owner.name != 'x'", "owner.name");
    }

    @Test
    void aGuardTypoOrUnboundNameIsRefused() throws Exception {
        refusedGuard("statsu != 'Draft'", "statsu");
        refusedGuard("$user.roles.contains('Manager') || totl <= 5000", "totl");
        refusedGuard("$user.rolez.contains('Manager')", "$user.rolez");
        refusedGuard("title + 1", "boolean");
    }

    @Test
    void anAccessRuleCallingAnUnknownFunctionIsRefused() throws Exception {
        String json = MODEL.formatted("\"total >= 0\"", "\"total > 0\"")
                .replace("\"invariants\":", "\"access\": {\"read\": \"isMine(title)\"}, \"invariants\":");
        List<String> errors = new SemanticValidator().validate(new JsonModelParser().parse(MAPPER.readTree(json)));
        assertTrue(errors.stream().anyMatch(e -> e.contains("Request") && e.contains("access.read") && e.contains("isMine")),
                "got: " + errors);
    }

    @Test
    void validTwinsStillPass() throws Exception {
        for (String invariant : List.of(
                "length(title) > 3",
                "coalesce(qty, 0) > 3 && total >= 0",
                "total > 10 || status != 'Closed'",
                "total > 10 ? qty > 0 : qty >= 0",
                "title in ['a', status]",
                "due == null || due >= addDays(today(), -1)",
                "total > 0 || extra.note != 'x'",
                "title.matches('a.*') && items.uniqueBy(sku)",
                "items.all(item => item.n > qty) || items.exists(x => x.n == 0)",
                "items.sum(n) <= total",
                "!conflicts(owner, due, qty, id)",
                "scope.exists('Person', 'id', owner)")) {
            assertEquals(List.of(), validate(invariant, "total > 0"), "invariant " + invariant);
        }
        for (String guard : List.of(
                "total <= 5000",
                "approved",
                "$user.roles.contains('Manager') || total <= 5000",
                "$user.isSystem || owner == $user.id",
                "due == null || due >= today()",
                "length(title) > 0 && extra.note != 'x'")) {
            assertEquals(List.of(), validate("total >= 0", guard), "guard " + guard);
        }
    }
}
