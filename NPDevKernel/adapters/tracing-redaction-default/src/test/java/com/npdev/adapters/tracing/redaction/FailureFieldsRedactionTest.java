package com.npdev.adapters.tracing.redaction;

import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.errors.ErrorKind;
import com.npdev.kernel.errors.FailureInfo;
import com.npdev.kernel.execution.FlowInstance;
import com.npdev.kernel.execution.FlowInstanceStatus;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** REG-413: why an execution failed must survive redaction; before, every listing showed a failure with no reason. */
class FailureFieldsRedactionTest {

    private static final String MESSAGE = "cannot resolve comment for ana@acme.com";

    private static FlowInstance failed() {
        return new FlowInstance("exec-1", "ApproveInvoice", "corr-1", 0, FlowInstanceStatus.RUNNING, Map.of(), null, 1000L, 1000L)
                .markFailed(Map.of(), 2000L, FailureInfo.of(ErrorKind.SYSTEM, "SYSTEM_EXCEPTION", MESSAGE));
    }

    private static FlowInstance seenBy(String role) {
        return new DefaultExecutionRedactionPolicy()
                .redact(failed(), ExecutionContext.anonymous().withRoles(Set.of(role)));
    }

    @Test
    void kindCodeAndTimeAreShownToAnyViewerButNotTheMessage() {
        FlowInstance seen = seenBy("USER");

        assertEquals("SYSTEM", seen.lastErrorKind());
        assertEquals("SYSTEM_EXCEPTION", seen.lastErrorCode());
        assertEquals(2000L, seen.failedAtEpochMs());
        assertNull(seen.lastErrorMessage(), "a message can quote a value");
    }

    @Test
    void aDebugRoleReadsTheMessage() {
        assertEquals(MESSAGE, seenBy("ADMIN").lastErrorMessage());
    }
}
