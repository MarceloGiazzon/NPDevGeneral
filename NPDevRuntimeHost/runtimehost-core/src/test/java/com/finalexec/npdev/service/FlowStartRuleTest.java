package com.finalexec.npdev.service;

import com.npdev.dsl.v1.compiled.CompiledFlow;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FlowStartRuleTest {

    private static CompiledFlow flow(String expose, String runAs) {
        CompiledFlow flow = Mockito.mock(CompiledFlow.class);
        Mockito.when(flow.getExpose()).thenReturn(expose);
        Mockito.when(flow.getRunAs()).thenReturn(runAs);
        return flow;
    }

    @Test
    void onlyAnApiFlowThatRunsAsItsCallerStartsByName() {
        assertTrue(FlowStartRule.startableByName(flow(null, null)));
        assertTrue(FlowStartRule.startableByName(flow("api", null)));
        assertFalse(FlowStartRule.startableByName(flow("ui", null)));
        assertFalse(FlowStartRule.startableByName(flow("internal", null)));
        // A flow with a trigger may keep the default expose and still run as system.
        assertFalse(FlowStartRule.startableByName(flow(null, "system")));
        assertFalse(FlowStartRule.startableByName(flow("api", "system")));
    }

    @Test
    void aScreenAlsoStartsAUiFlowButNoInternalOrSystemOne() {
        assertTrue(FlowStartRule.startableFromScreen(flow(null, null)));
        assertTrue(FlowStartRule.startableFromScreen(flow("ui", null)));
        assertFalse(FlowStartRule.startableFromScreen(flow("internal", null)));
        assertFalse(FlowStartRule.startableFromScreen(flow("ui", "system")));
        assertFalse(FlowStartRule.startableFromScreen(flow(null, "system")));
    }

    @Test
    void theNameIsReadTheWayTheKernelReadsIt() {
        CompiledFlow purge = flow(null, "system");
        Mockito.when(purge.getName()).thenReturn("NightlyPurge");
        for (String name : List.of("NightlyPurge", "NightlyPurge ", " nightlypurge", "\tNIGHTLYPURGE\n")) {
            assertSame(purge, FlowStartRule.find(List.of(purge), name).orElseThrow(), name);
        }
        assertTrue(FlowStartRule.find(List.of(purge), "Nightly Purge").isEmpty());
        assertTrue(FlowStartRule.find(List.of(purge), " ").isEmpty());
        assertTrue(FlowStartRule.find(List.of(purge), null).isEmpty());
    }
}
