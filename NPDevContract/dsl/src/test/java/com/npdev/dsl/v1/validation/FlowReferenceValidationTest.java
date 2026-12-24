package com.npdev.dsl.v1.validation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.parser.JsonModelParser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A {@code $name} in a flow step that nothing in the flow produces is a typo, refused at validation time. */
class FlowReferenceValidationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static List<String> validate(String flowStepsJson) throws Exception {
        String json = """
            {
              "dslVersion": "3.0.0", "namespace": "flow.refs", "version": "1.0",
              "concepts": [
                { "name": "Order", "fields": [
                  { "name": "id", "type": "uuid", "id": true, "required": true },
                  { "name": "total", "type": "integer" } ] }
              ],
              "events": [ { "name": "OrderPaid" } ],
              "flows": [
                { "name": "Pay", "concept": "Order", "steps": %s }
              ]
            }
            """.formatted(flowStepsJson);
        ModelAst ast = new JsonModelParser().parse(MAPPER.readTree(json));
        return new SemanticValidator().validate(ast).stream()
                .filter(error -> error.contains("has no source"))
                .toList();
    }

    @Test
    void aMisspeltOutputNameIsRefusedInAValueSlotAndInAnExpression() throws Exception {
        List<String> errors = validate("""
            [
              { "name": "load", "type": "readConcept", "id": "$input.orderId", "output": "order" },
              { "name": "double", "type": "set", "value": "$ordr.total * 2", "output": "doubled" },
              { "name": "maybe", "type": "branch", "condition": "$dubled > 10",
                "then": [ { "name": "done", "type": "return", "value": "$Order" } ] }
            ]
            """);

        assertEquals(3, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("step double: $ordr has no source"), errors.get(0));
        assertTrue(errors.get(1).contains("step maybe: $dubled has no source"), errors.get(1));
        assertTrue(errors.get(2).contains("step done: $Order has no source")
                && errors.get(2).contains("write $order (names are case-sensitive)"), errors.get(2));
    }

    @Test
    void everySourceTheEngineOrAStepProvidesIsAccepted() throws Exception {
        List<String> errors = validate("""
            [
              { "name": "all", "type": "listConcepts", "output": "orders" },
              { "name": "lines", "type": "map", "collection": "$orders", "itemKey": "row",
                "select": { "amount": "$row.total", "who": "$actorId", "price": "$$notAReference",
                            "note": "$ 5 off" }, "output": "amounts" },
              { "name": "each", "type": "forEach", "collection": "$amounts", "itemKey": "line",
                "maxLoopIterations": 10,
                "steps": [ { "name": "copy", "type": "set", "value": "concat('$quoted ', $line.amount)", "output": "c" } ] },
              { "name": "wait", "type": "awaitEvent", "awaitEvent": "OrderPaid", "awaitRef": "paid" },
              { "name": "answer", "type": "return", "value": "$paidEnvelope" },
              { "name": "again", "type": "set", "value": "$paid.total + $last.total", "output": "x" },
              { "name": "who", "type": "set", "value": "$correlationId", "output": "y" }
            ]
            """);

        assertTrue(errors.isEmpty(), errors.toString());
    }
}
