package com.npdev.kernel;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-413: a task's optional comment left blank is not in the decision event (an event drops null values), and the flow
 * that reads {@code $input.comment} then refused its whole write: the person saw the task go away and nothing changed.
 */
class AwaitTaskBlankFieldTest {

    @Test
    void aTaskFieldLeftBlankIsBoundAsEmpty() {
        Map<String, Object> bound = AwaitEventStep.withBlankTaskFields(Map.of("status", "APPROVED"), List.of("comment"));

        assertTrue(bound.containsKey("comment"), "the field the form declares must exist");
        assertNull(bound.get("comment"));
        assertEquals("APPROVED", bound.get("status"));
    }

    @Test
    void aFilledFieldAndAPlainAwaitAreLeftAsTheyCame() {
        Map<String, Object> filled = Map.of("comment", "fine");
        assertSame(filled, AwaitEventStep.withBlankTaskFields(filled, List.of("comment")));

        Map<String, Object> plain = Map.of("status", "APPROVED");
        assertSame(plain, AwaitEventStep.withBlankTaskFields(plain, List.of()), "an await with no task declares nothing");
    }
}
