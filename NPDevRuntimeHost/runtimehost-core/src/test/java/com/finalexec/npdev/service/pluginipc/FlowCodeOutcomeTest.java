package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.CapabilityErrorKind;
import com.npdev.kernel.CapabilityResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Rung 4 / S3.4 -- {@link FlowCodeOutcome}: a sandboxed flow must answer its caller exactly as an in-process flow does, so the
 * author's own failure becomes the same {@code "<SimpleName>: <message>"} text, and an isolation failure is never dressed up
 * as one. Each author-error row is paired with an isolation-failure row so neither passes for the other.
 */
class FlowCodeOutcomeTest {

    private static CapabilityResult childFailure(String code, String message, Map<String, Object> details) {
        return CapabilityResult.failure(code, message, CapabilityErrorKind.PERMANENT, details);
    }

    /** What the generated adapter's in-process catch block builds from a caught exception. */
    private static String inProcessText(RuntimeException exception) {
        return exception.getClass().getSimpleName() + ": " + (exception.getMessage() == null ? "" : exception.getMessage().trim());
    }

    /** What {@code ManifestDrivenFlowCodeHandler.authorFailure} sends for the same exception (blank message: the class name). */
    private static CapabilityResult asTheChildReportsIt(RuntimeException exception) {
        return childFailure(ManifestDrivenFlowCodeHandler.FAILED,
                exception.getMessage() == null || exception.getMessage().isBlank()
                        ? exception.getClass().getName() : exception.getMessage(),
                Map.of("exceptionType", exception.getClass().getName()));
    }

    @Test
    void anAuthorExceptionReadsExactlyAsItDoesInProcess() {
        List<RuntimeException> samples = new ArrayList<>();
        samples.add(new IllegalStateException("boom"));
        samples.add(new IllegalArgumentException("  padded  "));
        samples.add(new NullPointerException());
        samples.add(new UnsupportedOperationException(""));
        samples.add(new Nested.Inner("nested"));

        for (RuntimeException sample : samples) {
            FlowCodeOutcome outcome = FlowCodeOutcome.of(asTheChildReportsIt(sample));

            assertEquals(inProcessText(sample), outcome.authorError(), sample.getClass().getName());
            assertNull(outcome.output());
            assertNull(outcome.isolationFailure());
        }
    }

    @Test
    void aSuccessfulRunKeepsTheAuthorsKeyOrderAndIsReadOnly() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("z", 1);
        value.put("a", 2);

        FlowCodeOutcome outcome = FlowCodeOutcome.of(CapabilityResult.success(value));

        assertEquals(List.of("z", "a"), new ArrayList<>(outcome.output().keySet()));
        assertThrows(UnsupportedOperationException.class, () -> outcome.output().put("x", 3));
        assertNull(outcome.authorError());
        assertNull(outcome.isolationFailure());
    }

    @Test
    void aNullResultIsAnEmptyMapLikeInProcess() {
        FlowCodeOutcome outcome = FlowCodeOutcome.of(CapabilityResult.success(null));

        assertEquals(Map.of(), outcome.output());
    }

    @Test
    void aResultThatIsNotAMapIsAContractFailureNotAnAuthorError() {
        FlowCodeOutcome outcome = FlowCodeOutcome.of(CapabilityResult.success("not a map"));

        assertNotNull(outcome.isolationFailure());
        assertEquals(CapabilityErrorKind.CONTRACT, outcome.isolationFailure().error().kind());
        assertNull(outcome.authorError());
    }

    @Test
    void aValueTheAuthorProducedThatCannotCrossTheWireIsTheAuthorsFailure() {
        for (String code : List.of(ManifestDrivenFlowCodeHandler.RESULT_INVALID, ManifestDrivenFlowCodeHandler.VALUE_NOT_WIRE_SAFE)) {
            FlowCodeOutcome outcome = FlowCodeOutcome.of(childFailure(code, " not usable ", Map.of()));

            assertEquals(code + ": not usable", outcome.authorError(), code);
            assertNull(outcome.isolationFailure(), code);
        }
    }

    @Test
    void everyIsolationOrPlatformFailureIsReturnedAsTheCapabilityFailureItIs() {
        List<String> codes = List.of(
                "PLUGIN_EXECUTION_PROCESS_KILLED", "PLUGIN_EXECUTION_TIMEOUT", "PLUGIN_IPC_FRAME_TOO_LARGE", "PLUGIN_POOL_EXHAUSTED",
                ManifestDrivenFlowCodeHandler.REF_NOT_FOUND, ManifestDrivenFlowCodeHandler.MANIFEST_INVALID,
                ManifestDrivenFlowCodeHandler.SNAPSHOT_INVALID, ManifestDrivenFlowCodeHandler.DISPATCH_ERROR);
        for (String code : codes) {
            CapabilityResult failure = childFailure(code, "x", Map.of("effectCallbacks", 0));

            FlowCodeOutcome outcome = FlowCodeOutcome.of(failure);

            assertSame(failure, outcome.isolationFailure(), code);
            assertNull(outcome.authorError(), code);
            assertNull(outcome.output(), code);
        }
    }

    @Test
    void aFailureWithoutAnExceptionTypeStillNamesARuntimeException() {
        FlowCodeOutcome outcome = FlowCodeOutcome.of(childFailure(ManifestDrivenFlowCodeHandler.FAILED, "why", Map.of()));

        assertEquals("RuntimeException: why", outcome.authorError());
    }

    @Test
    void exactlyOneShapeIsAllowed() {
        assertThrows(IllegalArgumentException.class, () -> new FlowCodeOutcome(null, null, null));
        assertThrows(IllegalArgumentException.class, () -> new FlowCodeOutcome(Map.of(), "x", null));
    }

    @Test
    void simpleNameFollowsClassGetSimpleName() {
        assertEquals("IllegalStateException", FlowCodeOutcome.simpleName("java.lang.IllegalStateException"));
        assertEquals("Inner", FlowCodeOutcome.simpleName(Nested.Inner.class.getName()));
        assertEquals(Nested.Inner.class.getSimpleName(), FlowCodeOutcome.simpleName(Nested.Inner.class.getName()));
        assertEquals("NoPackage", FlowCodeOutcome.simpleName("NoPackage"));
    }

    static final class Nested {
        static final class Inner extends RuntimeException {
            Inner(String message) {
                super(message);
            }
        }
    }
}
