package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.CapabilityResult;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S3.3 -- the host end of a sandboxed flow's context, with an in-memory bridge (no process). The properties that matter:
 * what is refused never reaches the bridge, what reaches the bridge is counted as an effect (it decides retry safety), and the
 * tenant/actor the author sees are the bridge's. Each refusal sits beside the served call it differs from by one thing.
 */
class FlowContextCallbackHandlerTest {

    private static final List<Object> ONE_PRODUCT = List.of("Produto", List.of(Map.of("id", "p-1", "nome", "Caneta")));

    @Test
    void aSaveInsideTheFlowsConceptsReachesTheBridgeAndIsCountedAsAnEffect() {
        RecordingBridge bridge = new RecordingBridge();
        FlowContextCallbackHandler handler = handler(bridge, Set.of("Produto"), FlowCodeHostSettings.defaults());

        CapabilityResult result = handler.handle(saveMany(ONE_PRODUCT));

        assertTrue(result.ok(), String.valueOf(result));
        assertEquals(List.of(Map.of("id", "p-1", "nome", "Caneta", "tenantId", "acme")), result.value());
        assertEquals(1, bridge.saves.size());
        assertEquals("Produto", bridge.saves.get(0).concept());
        assertEquals(1, handler.effectCallbacks());
        assertEquals(1, handler.callbacksServed());
    }

    @Test
    void aConceptOutsideTheAllowlistIsServedAndLoggedInWarnModeButRefusedBeforeTheBridgeInEnforceMode() {
        RecordingBridge warnBridge = new RecordingBridge();
        FlowContextCallbackHandler warn = handler(warnBridge, Set.of("Pedido"),
                new FlowCodeHostSettings(10, FlowCodeHostSettings.ConceptAllowlistMode.WARN));
        RecordingBridge enforceBridge = new RecordingBridge();
        FlowContextCallbackHandler enforce = handler(enforceBridge, Set.of("Pedido"),
                new FlowCodeHostSettings(10, FlowCodeHostSettings.ConceptAllowlistMode.ENFORCE));

        CapabilityResult served = warn.handle(saveMany(ONE_PRODUCT));
        CapabilityResult refused = enforce.handle(saveMany(ONE_PRODUCT));

        assertTrue(served.ok(), String.valueOf(served));
        assertEquals(1, warnBridge.saves.size());
        assertFalse(refused.ok());
        assertEquals(FlowContextCallbackHandler.CONCEPT_NOT_ALLOWED, refused.error().code());
        assertTrue(enforceBridge.saves.isEmpty(), "a refused save must never reach the bridge");
        assertEquals(0, enforce.effectCallbacks(), "a refusal is not an effect");
        assertEquals(1, enforce.callbacksServed());
    }

    @Test
    void positiveControlEnforceModeStillServesAConceptThatIsOnTheList() {
        RecordingBridge bridge = new RecordingBridge();
        FlowContextCallbackHandler enforce = handler(bridge, Set.of("Pedido", "Produto"),
                new FlowCodeHostSettings(10, FlowCodeHostSettings.ConceptAllowlistMode.ENFORCE));

        assertTrue(enforce.handle(saveMany(ONE_PRODUCT)).ok());
        assertEquals(1, bridge.saves.size());
    }

    @Test
    void theCeilingRefusesTheCallbackThatCrossesItAndEverythingAfterAndNeverTouchesTheBridgeForThem() {
        RecordingBridge bridge = new RecordingBridge();
        FlowContextCallbackHandler handler = handler(bridge, Set.of("Produto"),
                new FlowCodeHostSettings(2, FlowCodeHostSettings.ConceptAllowlistMode.WARN));

        CapabilityResult first = handler.handle(saveMany(ONE_PRODUCT));
        CapabilityResult second = handler.handle(saveMany(ONE_PRODUCT));
        CapabilityResult third = handler.handle(saveMany(ONE_PRODUCT));
        CapabilityResult fourth = handler.handle(saveMany(ONE_PRODUCT));

        assertTrue(first.ok() && second.ok());
        assertEquals(FlowContextCallbackHandler.CALLBACK_LIMIT, third.error().code());
        assertEquals(FlowContextCallbackHandler.CALLBACK_LIMIT, fourth.error().code());
        assertEquals(2, bridge.saves.size());
        assertEquals(2, handler.effectCallbacks());
    }

    /**
     * S4: the callback ceiling alone does not bound writes -- one callback can carry any number of records. The ceiling on records is
     * summed over the run's callbacks, a refusal happens before the bridge, and a refused call does not use up the budget.
     */
    @Test
    void theRecordCeilingIsSummedOverCallbacksRefusesBeforeTheBridgeAndALaterSmallerCallStillFits() {
        RecordingBridge bridge = new RecordingBridge();
        FlowContextCallbackHandler handler = handler(bridge, Set.of("Produto"),
                new FlowCodeHostSettings(10, 3, FlowCodeHostSettings.ConceptAllowlistMode.WARN));

        CapabilityResult first = handler.handle(saveMany(products(2)));
        CapabilityResult crossing = handler.handle(saveMany(products(2)));
        CapabilityResult fits = handler.handle(saveMany(products(1)));
        CapabilityResult exhausted = handler.handle(saveMany(products(1)));

        assertTrue(first.ok(), String.valueOf(first));
        assertEquals(FlowContextCallbackHandler.RECORD_LIMIT, crossing.error().code(), String.valueOf(crossing));
        assertTrue(fits.ok(), "the refused call must not have used up the budget: " + fits);
        assertEquals(FlowContextCallbackHandler.RECORD_LIMIT, exhausted.error().code());
        assertEquals(2, bridge.saves.size(), "only the two served calls reached the bridge");
        assertEquals(3, bridge.saves.stream().mapToInt(save -> save.records().size()).sum());
        assertEquals(2, handler.effectCallbacks());
    }

    @Test
    void aSingleCallbackLargerThanTheRecordCeilingIsRefusedWholeNotTruncated() {
        RecordingBridge bridge = new RecordingBridge();
        FlowContextCallbackHandler handler = handler(bridge, Set.of("Produto"),
                new FlowCodeHostSettings(10, 3, FlowCodeHostSettings.ConceptAllowlistMode.WARN));

        CapabilityResult tooMany = handler.handle(saveMany(products(4)));
        CapabilityResult exactlyTheCeiling = handler.handle(saveMany(products(3)));

        assertEquals(FlowContextCallbackHandler.RECORD_LIMIT, tooMany.error().code(), String.valueOf(tooMany));
        assertTrue(exactlyTheCeiling.ok(), "control: a call of exactly the ceiling is served: " + exactlyTheCeiling);
        assertEquals(1, bridge.saves.size());
        assertEquals(3, bridge.saves.get(0).records().size());
    }

    @Test
    void anOperationTheHostDoesNotServeAndMalformedArgumentsAreRefusedWithoutAnEffect() {
        RecordingBridge bridge = new RecordingBridge();
        FlowContextCallbackHandler handler = handler(bridge, Set.of("Produto"), FlowCodeHostSettings.defaults());

        CapabilityResult otherOperation = handler.handle(
                new CapabilityCall("flow-ctx", null, null, "deleteEverything", List.of("Produto")));
        CapabilityResult otherCapability = handler.handle(
                new CapabilityCall("auditLog", null, null, "saveMany", ONE_PRODUCT));
        CapabilityResult noArgs = handler.handle(saveMany(List.of()));
        CapabilityResult blankConcept = handler.handle(saveMany(List.of(" ", List.of(Map.of("id", "1")))));
        CapabilityResult recordsNotAList = handler.handle(saveMany(List.of("Produto", "nope")));
        CapabilityResult recordNotAnObject = handler.handle(saveMany(List.of("Produto", List.of("nope"))));

        assertEquals(FlowContextCallbackHandler.UNKNOWN_OPERATION, otherOperation.error().code());
        assertEquals(FlowContextCallbackHandler.UNKNOWN_OPERATION, otherCapability.error().code());
        assertEquals(FlowContextCallbackHandler.ARGS_INVALID, noArgs.error().code());
        assertEquals(FlowContextCallbackHandler.ARGS_INVALID, blankConcept.error().code());
        assertEquals(FlowContextCallbackHandler.ARGS_INVALID, recordsNotAList.error().code());
        assertEquals(FlowContextCallbackHandler.ARGS_INVALID, recordNotAnObject.error().code());
        assertTrue(bridge.saves.isEmpty());
        assertEquals(0, handler.effectCallbacks());
    }

    @Test
    void savingNothingIsNotAnEffectAndDoesNotTouchTheBridge() {
        RecordingBridge bridge = new RecordingBridge();
        FlowContextCallbackHandler handler = handler(bridge, Set.of("Produto"), FlowCodeHostSettings.defaults());

        CapabilityResult empty = handler.handle(saveMany(List.of("Produto", List.of())));
        CapabilityResult nullRecords = handler.handle(saveMany(Listing.of("Produto", null)));

        assertTrue(empty.ok() && nullRecords.ok());
        assertEquals(List.of(), empty.value());
        assertTrue(bridge.saves.isEmpty());
        assertEquals(0, handler.effectCallbacks());
    }

    @Test
    void aBridgeFailureIsAFailureTheAuthorSeesAndStillCountsAsAnEffectBecauseARecordMayBeStored() {
        RecordingBridge bridge = new RecordingBridge();
        bridge.failWith = new IllegalStateException("unique constraint");
        FlowContextCallbackHandler handler = handler(bridge, Set.of("Produto"), FlowCodeHostSettings.defaults());

        CapabilityResult result = handler.handle(saveMany(ONE_PRODUCT));

        assertFalse(result.ok());
        assertEquals(FlowContextCallbackHandler.SAVE_FAILED, result.error().code());
        assertEquals("IllegalStateException: unique constraint", result.error().message());
        assertEquals(1, handler.effectCallbacks(), "the bridge was reached: data may be partly written");
    }

    @Test
    void whatTheStoreReturnsCrossesTheWireAsPlainJsonDatesAsIsoTextAndUuidsAsTheirOwnText() {
        UUID id = UUID.randomUUID();
        RecordingBridge bridge = new RecordingBridge();
        bridge.rowsToReturn = List.of(Map.of("id", id, "validFrom", LocalDate.of(2026, 12, 10)));
        FlowContextCallbackHandler handler = handler(bridge, Set.of("Produto"), FlowCodeHostSettings.defaults());

        CapabilityResult result = handler.handle(saveMany(ONE_PRODUCT));

        assertTrue(result.ok(), String.valueOf(result));
        Map<?, ?> row = (Map<?, ?>) ((List<?>) result.value()).get(0);
        assertEquals("2026-12-10", row.get("validFrom"));
        assertEquals(id, row.get("id"), "a UUID is already JSON-safe and is serialized by the codec as its text");
        assertTrue(PluginIpcJsonSafeValues.isJsonSafe(result.value()));
    }

    @Test
    void aStoredRowThatCannotCrossTheWireIsAFailureButTheSaveStillCounts() {
        RecordingBridge bridge = new RecordingBridge();
        bridge.rowsToReturn = List.of(Map.of("blob", new Object()));
        FlowContextCallbackHandler handler = handler(bridge, Set.of("Produto"), FlowCodeHostSettings.defaults());

        CapabilityResult result = handler.handle(saveMany(ONE_PRODUCT));

        assertEquals(FlowContextCallbackHandler.SAVE_RESULT_NOT_WIRE_SAFE, result.error().code(), String.valueOf(result));
        assertEquals(1, handler.effectCallbacks());
    }

    // ---------------------------------------------------------------- harness

    private static FlowContextCallbackHandler handler(RecordingBridge bridge, Set<String> concepts, FlowCodeHostSettings settings) {
        return new FlowContextCallbackHandler(bridge, concepts, settings);
    }

    private static CapabilityCall saveMany(List<Object> args) {
        return new CapabilityCall("flow-ctx", null, null, "saveMany", args);
    }

    /** The args of a saveMany of {@code count} distinct products. */
    private static List<Object> products(int count) {
        List<Object> records = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            records.add(Map.of("id", "p-" + i, "nome", "Caneta " + i));
        }
        return List.of("Produto", records);
    }

    /** List.of rejects null; a callback's args can legitimately carry one. */
    private static final class Listing {
        static List<Object> of(Object... values) {
            return new ArrayList<>(java.util.Arrays.asList(values));
        }
    }

    record Save(String concept, List<Map<String, Object>> records) {
    }

    static final class RecordingBridge implements FlowContextBridge {
        final List<Save> saves = new ArrayList<>();
        RuntimeException failWith;
        List<Map<String, Object>> rowsToReturn;

        @Override
        public String tenantId() {
            return "acme";
        }

        @Override
        public String actorId() {
            return "user-1";
        }

        @Override
        public List<Map<String, Object>> saveMany(String concept, List<Map<String, Object>> records) {
            saves.add(new Save(concept, records));
            if (failWith != null) {
                throw failWith;
            }
            if (rowsToReturn != null) {
                return rowsToReturn;
            }
            List<Map<String, Object>> stored = new ArrayList<>();
            for (Map<String, Object> record : records) {
                Map<String, Object> row = new LinkedHashMap<>(record);
                row.put("tenantId", tenantId());
                stored.add(row);
            }
            return stored;
        }
    }
}
