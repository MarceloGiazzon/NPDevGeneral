package com.finalexec.npdev.service;

import com.npdev.adapters.persistence.inproc.InMemoryPersistenceCapabilityAdapter;
import com.npdev.kernel.CapabilityCall;
import com.npdev.kernel.ports.TenantScope;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/** A wrapped persistence adapter's delete gets the flow's tenant first, as an unwrapped one does (REG-46). */
class FlowDeleteTenantScopeTest {

    private final InMemoryPersistenceCapabilityAdapter adapter = new InMemoryPersistenceCapabilityAdapter();

    private static CapabilityCall delete() {
        return new CapabilityCall("persistence", "PersistenceCapability", "memory", "delete",
                List.of("StockMovement", "id-1"), "c", "k");
    }

    @Test
    void theFlowsTenantBecomesTheFirstArgument() {
        CapabilityCall adapted = TimeBoundedPluginExecutionEngine.adaptCallForHandler(
                delete(), Map.of("tenantId", "acme"), adapter);

        assertEquals(List.of(TenantScope.of("acme"), "StockMovement", "id-1"), adapted.args());
    }

    @Test
    void aCallWithoutATenantIsLeftAsItWas() {
        CapabilityCall call = delete();

        assertSame(call, TimeBoundedPluginExecutionEngine.adaptCallForHandler(call, Map.of(), adapter));
    }
}
