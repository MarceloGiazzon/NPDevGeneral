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

    /**
     * REG-389 follow-up: a model may bind PersistenceCapability under any name -- a second store, a
     * pack-qualified capability -- and still resolve to this SAME adapter. The tenant stamp must not
     * depend on the capability being literally named "persistence": proved live that a differently
     * named persistence capability (here "repo") reached another tenant's row with no tenant stamp
     * at all before this fix.
     */
    @Test
    void aDifferentlyNamedPersistenceCapabilityIsAlsoTenantScoped() {
        CapabilityCall call = new CapabilityCall("repo", "PersistenceCapability", "memory", "delete",
                List.of("StockMovement", "id-1"), "c", "k");

        CapabilityCall adapted = TimeBoundedPluginExecutionEngine.adaptCallForHandler(
                call, Map.of("tenantId", "acme"), adapter);

        assertEquals(List.of(TenantScope.of("acme"), "StockMovement", "id-1"), adapted.args());
    }

    /** Same widening, for a save(entity) 2-arg form, which this method stamps directly onto the entity map. */
    @Test
    void aDifferentlyNamedPersistenceCapabilitySaveIsAlsoTenantStamped() {
        CapabilityCall call = new CapabilityCall("repo", "PersistenceCapability", "memory", "save",
                List.of("StockMovement", Map.of("id", "id-1")), "c", "k");

        CapabilityCall adapted = TimeBoundedPluginExecutionEngine.adaptCallForHandler(
                call, Map.of("tenantId", "acme"), adapter);

        @SuppressWarnings("unchecked")
        Map<String, Object> stampedEntity = (Map<String, Object>) adapted.args().get(1);
        assertEquals("acme", stampedEntity.get("tenantId"));
    }

    /** save(entity) under another name: the concept is named and the caller's own tenant value is replaced. */
    @Test
    void aOneArgumentSaveIsNamedAndTenantStampedWhateverTheCapabilityIsCalled() {
        CapabilityCall call = new CapabilityCall("repo", "PersistenceCapability", "memory", "save",
                List.of(Map.of("id", "id-1", "tenantId", "other")), "c", "k");

        CapabilityCall adapted = TimeBoundedPluginExecutionEngine.adaptCallForHandler(
                call, Map.of("tenantId", "acme", "_npdevEntityName", "StockMovement"), adapter);

        assertEquals("StockMovement", adapted.args().get(0));
        assertEquals("acme", ((Map<?, ?>) adapted.args().get(1)).get("tenantId"));
    }
}
