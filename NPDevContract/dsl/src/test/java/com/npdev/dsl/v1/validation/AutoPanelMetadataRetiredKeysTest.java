package com.npdev.dsl.v1.validation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.parser.JsonModelParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A surface of a generated screen (selection, detail, transaction, prompt) has no free-form {@code metadata}
 * bag: nothing in the platform acted on it. The schema refuses the key, whatever it holds, so the retired
 * {@code transaction.metadata.*} spellings ({@code recompute}, {@code derived}, {@code computed},
 * {@code actions}, {@code visibleWhen}, {@code bandPickers}) can never silently do nothing either. The
 * screen's own {@code admin.metadata} is a different key and stays.
 */
class AutoPanelMetadataRetiredKeysTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ModelAst parse(String adminJson) throws Exception {
        String modelJson = """
            {
              "dslVersion": "3.0.0", "namespace": "wms.d2.deprecation", "version": "1.0",
              "concepts": [
                { "name": "Movimento", "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true } ],
                  "composition": { "collections": [] } }
              ],
              "screens": [ { "name": "Movimento", "kind": "workbench", "concept": "Movimento", "admin": %s } ]
            }
            """.formatted(adminJson);
        return new JsonModelParser().parse(MAPPER.readTree(modelJson));
    }

    @Test
    void theScreensOwnMetadataAndSurfacesWithoutItStillParse() throws Exception {
        assertNotNull(parse("{ \"metadata\": { \"purpose\": \"a note\" }, \"transaction\": {} }"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"selection", "detail", "transaction", "prompt"})
    void metadataOnASurfaceIsRefused(String surface) {
        ModelSchemaValidationException refused = assertThrows(ModelSchemaValidationException.class,
                () -> parse("{ \"" + surface + "\": { \"metadata\": { \"note\": \"x\" } } }"));
        assertTrue(refused.getMessage().contains("metadata"), refused.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"recompute", "derived", "computed", "actions", "visibleWhen", "bandPickers"})
    void theRetiredTransactionMetadataSpellingsAreRefused(String key) {
        ModelSchemaValidationException refused = assertThrows(ModelSchemaValidationException.class,
                () -> parse("{ \"transaction\": { \"metadata\": { \"" + key + "\": \"Anything\" } } }"));
        assertTrue(refused.getMessage().contains("metadata"), refused.getMessage());
    }
}
