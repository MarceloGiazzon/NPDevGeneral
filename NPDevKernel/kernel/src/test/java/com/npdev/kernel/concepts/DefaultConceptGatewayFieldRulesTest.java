package com.npdev.kernel.concepts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A write through the gateway (seeds, imports, procedures) is held to the same declared field rules
 * as the REST API: pattern, lengths, range, precision, check digits and type format.
 */
class DefaultConceptGatewayFieldRulesTest {

    private static final String MODEL = "{"
            + "\"dslVersion\":\"3.0.0\",\"namespace\":\"fieldrules.test\",\"version\":\"1.0\","
            + "\"domainTypes\":["
            + "{\"name\":\"Cpf\",\"baseType\":\"string\",\"normalization\":[\"digitsOnly\"],"
            + "\"validation\":{\"type\":\"string\",\"checksum\":\"cpf\"}},"
            + "{\"name\":\"Code\",\"baseType\":\"string\",\"normalization\":[\"trim\",\"uppercase\"],"
            + "\"validation\":{\"type\":\"string\",\"regex\":\"^[A-Z]{3}$\"}}],"
            + "\"concepts\":[{\"name\":\"Customer\",\"fields\":["
            + "{\"name\":\"id\",\"type\":\"string\",\"id\":true,\"required\":true},"
            + "{\"name\":\"name\",\"type\":\"string\",\"minLength\":2,\"maxLength\":10},"
            + "{\"name\":\"code\",\"type\":\"string\",\"domainType\":\"Code\"},"
            + "{\"name\":\"cpf\",\"type\":\"string\",\"domainType\":\"Cpf\"},"
            + "{\"name\":\"label\",\"type\":\"string\",\"maxLength\":1,\"derivedExpression\":\"concat(name, '!')\"},"
            + "{\"name\":\"quantity\",\"type\":\"integer\",\"min\":1,\"max\":100},"
            + "{\"name\":\"price\",\"type\":\"decimal\",\"precision\":10,\"scale\":2,\"min\":0},"
            + "{\"name\":\"active\",\"type\":\"boolean\"},"
            + "{\"name\":\"born\",\"type\":\"date\"},"
            + "{\"name\":\"seenAt\",\"type\":\"datetime\"},"
            + "{\"name\":\"address\",\"type\":\"object\",\"properties\":{"
            + "\"zip\":{\"type\":\"string\",\"maxLength\":8}}},"
            + "{\"name\":\"profile\",\"type\":\"object\",\"required\":false,\"properties\":{"
            + "\"level\":{\"type\":\"integer\",\"max\":3},"
            + "\"kind\":{\"type\":\"enum\",\"enumValues\":[\"A\"]},"
            + "\"since\":{\"type\":\"date\"},"
            + "\"at\":{\"type\":\"datetime\"},"
            + "\"ref\":{\"type\":\"uuid\"},"
            + "\"on\":{\"type\":\"boolean\"}}},"
            + "{\"name\":\"tags\",\"type\":\"array\",\"maxItems\":2,\"uniqueItems\":true,"
            + "\"items\":{\"type\":\"enum\",\"enumValues\":[\"a\",\"b\",\"c\"]}},"
            + "{\"name\":\"lines\",\"type\":\"array\",\"minItems\":1,\"itemIdentityField\":\"sku\","
            + "\"duplicationPolicy\":\"deny\",\"items\":{\"type\":\"object\",\"properties\":{"
            + "\"sku\":{\"type\":\"string\"}}}}"
            + "]}]}";

    private static final ExecutionContext OPERATOR = ExecutionContext.of("tenant-a", "operator-a");

    private ConceptGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        CompiledModel model = new ModelCompiler().compile(
                new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        gateway = ConceptGateways.inMemory(ConfiguredConceptGatewaySemanticPolicy.fromCompiledModel(model));
    }

    @Test
    void refusesEveryDeclaredRuleTheRestApiRefuses() {
        List<Map.Entry<String, Object>> bad = List.of(
                Map.entry("name", "x"),
                Map.entry("name", "abcdefghijk"),
                Map.entry("code", "ab1"),
                Map.entry("cpf", "123.456.789-00"),
                Map.entry("quantity", 0),
                Map.entry("quantity", 101),
                Map.entry("quantity", new BigDecimal("2.5")),
                Map.entry("quantity", "abc"),
                Map.entry("price", new BigDecimal("1.005")),
                Map.entry("price", new BigDecimal("123456789")),
                Map.entry("price", new BigDecimal("-1")),
                Map.entry("active", "yes"),
                Map.entry("born", "2026-13-01"),
                Map.entry("seenAt", "2026-01-01"),
                Map.entry("address", Map.of("zip", "123456789")),
                Map.entry("address", "not an object"),
                Map.entry("code", Map.of("a", 1)),
                Map.entry("quantity", 3_000_000_000L),
                Map.entry("profile", Map.of("level", 4)),
                Map.entry("profile", Map.of("level", new BigDecimal("1.5"))),
                Map.entry("profile", Map.of("level", "x")),
                Map.entry("profile", Map.of("kind", "B")),
                Map.entry("profile", Map.of("since", "x")),
                Map.entry("profile", Map.of("at", "x")),
                Map.entry("profile", Map.of("ref", "x")),
                Map.entry("profile", Map.of("on", "true")),
                Map.entry("tags", List.of("a", "b", "c")),
                Map.entry("tags", List.of("a", "a")),
                Map.entry("tags", "a"),
                Map.entry("lines", List.of()),
                Map.entry("lines", List.of(Map.of("sku", "1"), Map.of("sku", "1"))));

        for (Map.Entry<String, Object> attempt : bad) {
            Map<String, Object> data = customer("c-bad");
            data.put(attempt.getKey(), attempt.getValue());

            ConceptGatewaySemanticException refused = assertThrows(ConceptGatewaySemanticException.class,
                    () -> save("c-bad", data), attempt.getKey() + " = " + attempt.getValue());

            assertEquals("CONCEPT_FIELD_CONSTRAINT", refused.code(), refused.getMessage());
            assertTrue(refused.getMessage().contains("'" + attempt.getKey()), refused.getMessage());
        }
    }

    @Test
    void storesTheNormalizedTextAndAcceptsItsOwnRecordBack() {
        Map<String, Object> data = customer("c-1");
        data.put("code", " abc ");
        data.put("cpf", "529.982.247-25");
        data.put("quantity", "3");
        data.put("price", 0.1d + 0.2d);
        data.put("active", Boolean.TRUE);
        data.put("born", LocalDate.of(2000, 1, 31));
        data.put("seenAt", Timestamp.from(Instant.parse("2026-01-31T10:00:00Z")));
        data.put("address", "{\"zip\":\"01001000\"}");
        data.put("profile", Map.of("level", 3, "kind", "A", "since", "2026-01-31", "at", "2026-01-31T10:00:00Z",
                "ref", "0f8fad5b-d9cb-469f-a165-70867728950e", "on", true));
        data.put("tags", List.of("a", "b"));
        data.put("lines", List.of(Map.of("sku", "1"), Map.of("sku", "2")));

        ConceptRecord saved = save("c-1", data);

        assertEquals("ABC", saved.data().get("code"));
        assertEquals("52998224725", saved.data().get("cpf"));
        // A derived value is the platform's own: its declared maxLength does not refuse the write.
        assertEquals("Maria!", saved.data().get("label"));
        assertEquals("ABC", save("c-1", new LinkedHashMap<>(saved.data())).data().get("code"));
    }

    @Test
    void aClearedOptionalTextIsNoValue() {
        Map<String, Object> data = customer("c-2");
        data.put("name", "");
        data.put("code", "  ");

        assertEquals("", save("c-2", data).data().get("name"));
    }

    private ConceptRecord save(String id, Map<String, Object> data) {
        return gateway.save(new ConceptWriteRequest("Customer", id, null, data), OPERATOR);
    }

    private static Map<String, Object> customer(String id) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("name", "Maria");
        return data;
    }
}
