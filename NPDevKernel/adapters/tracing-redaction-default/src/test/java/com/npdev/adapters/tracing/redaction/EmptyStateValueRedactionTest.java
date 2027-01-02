package com.npdev.adapters.tracing.redaction;

import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.execution.FlowInstance;
import com.npdev.kernel.execution.FlowInstanceStatus;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One execution with an empty value in its state must not make the whole execution list fail for an admin. */
class EmptyStateValueRedactionTest {

    @Test
    void anAdminSeesAnExecutionWhoseStateHoldsAnEmptyValue() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("reason", null);
        state.put("status", "OPEN");
        FlowInstance instance = new FlowInstance(
                "exec-1", "ApproveInvoice", "corr-1", 0, FlowInstanceStatus.RUNNING, state, null, 1000L, 1000L);

        FlowInstance seen = new DefaultExecutionRedactionPolicy()
                .redact(instance, ExecutionContext.anonymous().withRoles(Set.of("ADMIN")));

        assertEquals("OPEN", seen.state().get("status"));
        assertTrue(seen.state().containsKey("reason"));
        assertNull(seen.state().get("reason"));
    }
}
