package com.npdev.kernel.concepts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** REG-397: the row a flow's write step is judged on is built as the REST create and update build theirs. */
class FlowWritePreviewTest {

    private static final String MODEL = """
            {"dslVersion":"3.0.0","namespace":"preview.test","version":"1.0","concepts":[
              {"name":"Order","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"title","type":"string"},
                {"name":"shout","type":"string","derivedExpression":"uppercase(title)"},
                {"name":"lineCount","type":"int","default":0}],
               "rollups":[{"field":"lineCount","from":"Line","via":"orderId","fn":"count"}]},
              {"name":"Line","fields":[
                {"name":"id","type":"string","id":true,"required":true},
                {"name":"orderId","type":"reference","required":true,"reference":{"target":"Order"}}]}]}""";

    private static DefaultConceptGateway gatewayWithOneOrder() throws Exception {
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree(MODEL)));
        InMemoryConceptStore store = new InMemoryConceptStore(model);
        store.save(new ConceptRecord("Order", "o-1", "t1",
                Map.of("id", "o-1", "title", "old", "shout", "OLD", "lineCount", 2)));
        return DefaultConceptGateway.governedBy(store, model);
    }

    @Test
    void aCreateTakesNoRollupValueFromTheWriter() throws Exception {
        FlowWritePreview preview = gatewayWithOneOrder()
                .previewFlowWrite("Order", Map.of("title", "new", "lineCount", 5), false, "t1", null, null).orElseThrow();

        assertEquals(0, ((Number) preview.row().get("lineCount")).intValue());
        assertEquals("NEW", preview.payload().get("shout"));
        assertFalse(preview.rowExists());
    }

    @Test
    void anUpdateKeepsTheStoredRollupAndCarriesTheDerivedValueComputedAgain() throws Exception {
        FlowWritePreview preview = gatewayWithOneOrder()
                .previewFlowWrite("Order", Map.of("id", "o-1", "title", "new", "lineCount", 0), true, "t1", null, null)
                .orElseThrow();

        assertEquals(2, ((Number) preview.row().get("lineCount")).intValue());
        assertEquals("NEW", preview.row().get("shout"));
        assertEquals("NEW", preview.payload().get("shout"));
        assertFalse(preview.payload().containsKey("lineCount"));
        assertTrue(preview.rowExists());
    }
}
