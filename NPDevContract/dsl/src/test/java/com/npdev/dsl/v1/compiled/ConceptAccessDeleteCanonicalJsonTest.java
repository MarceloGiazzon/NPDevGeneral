package com.npdev.dsl.v1.compiled;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-364: {@code access.delete} must survive parse -> compile -> canonical JSON writer -> reader. The
 * generator and the runtime read ONLY the canonical JSON, so a writer-only (or parser-only) change would
 * parse and validate clean and then be silently dropped (the REG-209 shape). A model that does not declare
 * {@code delete} must keep a byte-identical canonical JSON: the key is omitted, not written empty.
 */
class ConceptAccessDeleteCanonicalJsonTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static String model(String accessJson) {
        return """
                {
                  "dslVersion": "3.0.0", "namespace": "wms.access.delete", "version": "1.0",
                  "concepts": [
                    { "name": "Entry", "fields": [
                      { "name": "id", "type": "uuid", "id": true, "required": true },
                      { "name": "ownerId", "type": "string" },
                      { "name": "status", "type": "string" } ],
                      "access": %s }
                  ]
                }
                """.formatted(accessJson);
    }

    private static final String MODEL_WITH_DELETE = model(
            "{ \"write\": \"ownerId == $user.id\", \"delete\": \"$user.roles.contains('ADMIN') || status != 'POSTED'\" }");

    private static final String MODEL_WITHOUT_DELETE = model("{ \"write\": \"ownerId == $user.id\" }");

    private static CompiledModel compile(String json) throws Exception {
        ModelAst ast = new JsonModelParser().parse(MAPPER.readTree(json));
        return new ModelCompiler().compile(ast);
    }

    @Test
    void deleteRuleSurvivesParseCompileCanonicalWriterAndReader() throws Exception {
        CompiledModel compiled = compile(MODEL_WITH_DELETE);
        CompiledConceptAccess direct = compiled.getConcepts().iterator().next().getAccess();
        assertNotNull(direct);
        assertEquals("$user.roles.contains('ADMIN') || status != 'POSTED'", direct.getDelete(),
                "the compiler must carry access.delete");
        assertEquals("ownerId == $user.id", direct.getWrite());

        String json = CompiledModelCanonicalJson.toJson(compiled);
        CompiledModel back = CompiledModelCanonicalJsonReader.fromJson(json);

        CompiledConceptAccess access = back.getConcepts().iterator().next().getAccess();
        assertNotNull(access);
        assertEquals("$user.roles.contains('ADMIN') || status != 'POSTED'", access.getDelete(),
                "access.delete must survive the canonical JSON round trip, not silently vanish on read");
        assertEquals("ownerId == $user.id", access.getWrite());
    }

    @Test
    void aConceptWithoutDeleteWritesNoDeleteKeyAndReadsBackNull() throws Exception {
        CompiledModel compiled = compile(MODEL_WITHOUT_DELETE);
        String json = CompiledModelCanonicalJson.toJson(compiled);

        JsonNode access = MAPPER.readTree(json).path("concepts").get(0).path("access");
        assertTrue(access.has("write"), "write is still written");
        assertFalse(access.has("delete"),
                "an absent delete must be omitted so every existing canonical JSON stays byte-identical");
        assertNull(CompiledModelCanonicalJsonReader.fromJson(json).getConcepts().iterator().next().getAccess().getDelete());
    }

    @Test
    void theDeclaredDeleteRuleIsWrittenUnderAccessDelete() throws Exception {
        String json = CompiledModelCanonicalJson.toJson(compile(MODEL_WITH_DELETE));
        JsonNode access = MAPPER.readTree(json).path("concepts").get(0).path("access");
        assertEquals("$user.roles.contains('ADMIN') || status != 'POSTED'", access.path("delete").asText());
    }
}
