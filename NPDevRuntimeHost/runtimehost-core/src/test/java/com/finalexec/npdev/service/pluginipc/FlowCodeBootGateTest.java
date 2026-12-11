package com.finalexec.npdev.service.pluginipc;

import com.finalexec.boundary.BoundaryBootException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S6 -- there is no in-process mode any more. The retired selector is either unset or {@code child}; a stale
 * {@code off} is refused BY NAME (never ignored, which would let an operator believe the code runs in the app's JVM) and any
 * other text is refused as unreadable. Every refusal is paired with the nearest accepted input and the other refusal's code is
 * asserted absent, so no refusal can pass for the wrong reason.
 */
class FlowCodeBootGateTest {

    @Test
    void unsetBlankAndChildAreAcceptedIgnoringCaseAndBlanks() {
        for (String accepted : new String[] {null, "", "   ", "child", "Child", " CHILD "}) {
            assertDoesNotThrow(() -> FlowCodeBootGate.check(accepted), "accepted: '" + accepted + "'");
        }
    }

    @Test
    void offIsRefusedByNameAndNamesTheProperty() {
        for (String off : new String[] {"off", "Off", " OFF "}) {
            String message = assertThrows(BoundaryBootException.class, () -> FlowCodeBootGate.check(off), off).getMessage();

            assertTrue(message.contains(FlowCodeBootGate.CODE_IN_PROCESS_REMOVED), message);
            assertTrue(message.contains(FlowCodeBootGate.PROPERTY), message);
            assertFalse(message.contains(FlowCodeBootGate.CODE_MODE_INVALID), message);
        }
    }

    @Test
    void anythingElseIsRefusedAsUnreadableAndEchoesTheValue() {
        for (String typo : new String[] {"on", "true", "chlid", "process", "required", "auto"}) {
            String message = assertThrows(BoundaryBootException.class, () -> FlowCodeBootGate.check(typo), typo).getMessage();

            assertTrue(message.contains(FlowCodeBootGate.CODE_MODE_INVALID), message);
            assertTrue(message.contains(FlowCodeBootGate.PROPERTY), message);
            assertTrue(message.contains(typo), message);
            assertFalse(message.contains(FlowCodeBootGate.CODE_IN_PROCESS_REMOVED), message);
        }
    }
}
