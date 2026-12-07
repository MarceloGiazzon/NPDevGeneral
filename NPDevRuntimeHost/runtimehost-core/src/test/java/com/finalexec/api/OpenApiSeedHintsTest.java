package com.finalexec.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledConceptAccess;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledOrigin;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Seeds plan X7 to X10: what a client that invents records needs, read from the document alone (see {@link OpenApiSeedHints}). */
class OpenApiSeedHintsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String MODEL = """
            {
              "dslVersion": "3.0.0", "namespace": "rent", "version": "1.0",
              "domainTypes": [
                { "name": "Zip", "baseType": "string",
                  "validation": { "type": "string", "minLength": 8, "maxLength": 8, "regex": "^[0-9]{8}$" },
                  "examples": ["01001000"] } ],
              "concepts": [
                { "name": "Lease",
                  "access": { "write": "$user.roles.contains('ADMIN') || $user.roles.contains('MANAGER') || ($user.roles.contains('TENANT') && ownerId == $user.id) || $user.isSystem" },
                  "fields": [
                    { "name": "id", "type": "uuid", "id": true, "required": true },
                    { "name": "startsOn", "type": "date" },
                    { "name": "endsOn", "type": "date" },
                    { "name": "zip", "type": "string", "domainType": "Zip" },
                    { "name": "ownerId", "type": "string" },
                    { "name": "debit", "type": "string" },
                    { "name": "credit", "type": "string" },
                    { "name": "status", "type": "enum", "enumValues": ["OPEN", "SHIPPED"] },
                    { "name": "carrierId", "type": "string" },
                    { "name": "earning", "type": "decimal" },
                    { "name": "deduction", "type": "decimal" } ],
                  "invariants": [
                    { "name": "EndsNotBeforeStarts", "expr": "endsOn == null || startsOn == null || endsOn >= startsOn" },
                    { "name": "DebitDiffersFromCredit", "expr": "debit == null || credit == null || debit != credit" },
                    { "name": "ShippedNeedsCarrier", "expr": "status == 'OPEN' || carrierId != null" },
                    { "name": "OneSide", "expr": "earning == 0 || deduction == 0" },
                    { "name": "NotRecognised", "expr": "earning > 100 || deduction > earning * 2" } ] },
                { "name": "Plain", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] }
              ]
            }
            """;

    private static JsonNode doc() throws Exception {
        CompiledModel compiled = new ModelCompiler().compile(new JsonModelParser().parse(MAPPER.readTree(MODEL)));
        return MAPPER.valueToTree(OpenApiDocumentBuilder.build(compiled, "Rent"));
    }

    private static JsonNode byKind(JsonNode invariants, String kind) {
        for (JsonNode invariant : invariants) {
            if (kind.equals(invariant.get("kind").asText())) {
                return invariant;
            }
        }
        throw new AssertionError("no invariant of kind " + kind + " in " + invariants);
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    @Test
    void theConstantsAreTheNamesTheMockuperProfileReads() {
        assertEquals("x-npdev-pack", OpenApiSeedHints.PACK_EXTENSION);
        assertEquals("x-npdev-packs", OpenApiSeedHints.PACKS_EXTENSION);
        assertEquals("x-npdev-access", OpenApiSeedHints.ACCESS_EXTENSION);
        assertEquals("x-npdev-invariants", OpenApiSeedHints.INVARIANTS_EXTENSION);
        assertEquals("x-npdev-domain", OpenApiSeedHints.DOMAIN_EXTENSION);
    }

    @Test
    void aConceptPublishesWhoMayWriteItSplitIntoAnyRowAndOnlyTheirRows() throws Exception {
        JsonNode write = doc().get("components").get("schemas").get("Lease").get("x-npdev-access").get("write");
        assertEquals(List.of("ADMIN", "MANAGER"), strings(write.get("roles")), "a term that is only the role test: any row");
        assertEquals(List.of("TENANT"), strings(write.get("conditionalRoles")), "a role AND an owner test: only their rows");
        assertFalse(write.toString().contains("ownerId"), "the condition itself is not published");
    }

    @Test
    void theInvariantsOfARecognisedShapeArePublishedWithoutTheirExpressionText() throws Exception {
        JsonNode invariants = doc().get("components").get("schemas").get("Lease").get("x-npdev-invariants");
        assertEquals(4, invariants.size(), "the unrecognised one is left out: " + invariants);
        JsonNode order = byKind(invariants, "order");
        assertEquals("endsOn", order.get("later").asText());
        assertEquals("startsOn", order.get("earlier").asText());
        assertFalse(order.get("strict").asBoolean());
        assertEquals(List.of("endsOn", "startsOn"), strings(order.get("nullGuards")));
        assertEquals("EndsNotBeforeStarts", order.get("ref").asText());
        JsonNode distinct = byKind(invariants, "distinct");
        assertEquals("debit", distinct.get("a").asText());
        assertEquals("credit", distinct.get("b").asText());
        JsonNode limit = byKind(invariants, "stateLimit");
        assertEquals("status", limit.get("field").asText());
        assertEquals(List.of("OPEN"), strings(limit.get("values")));
        assertEquals("carrierId", limit.get("needs").asText());
        assertEquals(List.of("earning", "deduction"), strings(byKind(invariants, "oneSideZero").get("fields")));
        String text = invariants.toString();
        assertFalse(text.contains("null ||") || text.contains("==") || text.contains("NotRecognised"), "no expression text, no unrecognised ref: " + text);
    }

    @Test
    void aDomainTypedFieldNamesItsDomainType() throws Exception {
        JsonNode props = doc().get("components").get("schemas").get("Lease").get("properties");
        assertEquals("Zip", props.get("zip").get("x-npdev-domain").asText());
        assertFalse(props.get("ownerId").has("x-npdev-domain"));
    }

    @Test
    void aConceptWithNothingToPublishCarriesNoHintAndAnAppWithoutPacksNoPackList() throws Exception {
        JsonNode plain = doc().get("components").get("schemas").get("Plain");
        for (String extension : List.of("x-npdev-pack", "x-npdev-access", "x-npdev-invariants")) {
            assertFalse(plain.has(extension), extension);
        }
        assertFalse(doc().get("info").has("x-npdev-packs"), "no concept came from a pack");
        assertFalse(doc().get("components").get("schemas").get("Lease").has("x-npdev-pack"));
    }

    @Test
    void thePacksOfTheAppAreListedByIdOnceWithTheirVersion() {
        List<CompiledOrigin> origins = new ArrayList<>(Arrays.asList(
                new CompiledOrigin("b", "1.2.0", "", true), new CompiledOrigin("a", "1.0.0", "", true),
                new CompiledOrigin("a", "2.0.0", "", true), null, new CompiledOrigin(" ", "9", "", false)));
        List<Object> packs = OpenApiSeedHints.packsOf(origins);
        assertEquals(List.of(Map.of("id", "a", "version", "1.0.0"), Map.of("id", "b", "version", "1.2.0")), packs);
        assertEquals("rentals", OpenApiSeedHints.packId(new CompiledOrigin("rentals", "1.0.0", "", true)));
        assertNull(OpenApiSeedHints.packId(null));
    }

    @Test
    void aWriteRuleIsReadWithAndBindingTighterThanOrAndTextInsideQuotesIgnored() {
        assertNull(OpenApiSeedHints.access(new CompiledConceptAccess("true", "$user.isSystem")), "no role named: nothing published");
        assertNull(OpenApiSeedHints.access(new CompiledConceptAccess("true", "")));
        assertNull(OpenApiSeedHints.access(null));
        Map<String, Object> grouped = OpenApiSeedHints.access(new CompiledConceptAccess("true",
                "($user.roles.contains('A') || $user.roles.contains(\"B\")) && status == 'OPEN'"));
        assertEquals(Map.of("write", Map.of("conditionalRoles", List.of("A", "B"))), grouped);
        Map<String, Object> folded = OpenApiSeedHints.access(new CompiledConceptAccess("true",
                "$user.roles.contains('A') || $user.roles.contains('A') && x == 1 || name == 'p||q' && $user.roles.contains('C')"));
        assertEquals(Map.of("write", Map.of("roles", List.of("A"), "conditionalRoles", List.of("C"))), folded,
                "a role that is unconditional in one term is not also listed as conditional; || inside a string does not split");
        assertEquals(List.of("a", "b && c", "d"), OpenApiSeedHints.splitTopLevel("a || b && c || d", "||"));
        assertEquals("a || b", OpenApiSeedHints.stripOuterParens("((a || b))"));
        assertEquals("(a) || (b)", OpenApiSeedHints.stripOuterParens("(a) || (b)"), "the first parenthesis closes before the end");
    }

    @Test
    void anOrderInvariantKeepsItsDirectionAndStrictnessAndRefusesAGuardOnAnotherField() {
        Set<String> fields = Set.of("a", "b", "c");
        Map<String, Object> strict = OpenApiSeedHints.recognize("a < b", fields);
        assertEquals("b", strict.get("later"));
        assertEquals("a", strict.get("earlier"));
        assertEquals(true, strict.get("strict"));
        assertNull(OpenApiSeedHints.recognize("c == null || a >= b", fields), "a guard on a field the order does not compare");
        assertNull(OpenApiSeedHints.recognize("a >= 0", fields), "a literal is not a field");
        assertNull(OpenApiSeedHints.recognize("a >= a", fields));
        assertNull(OpenApiSeedHints.recognize("a != a", fields));
    }
}
