package com.finalexec.npdev.service.pluginipc;

import com.finalexec.npdev.service.pluginipc.FlowContextCallbackHandlerTest.RecordingBridge;
import com.npdev.kernel.CapabilityResult;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S4 -- "the child does not see the host's secrets", for a FLOW's class running in a real pooled worker. The source policy
 * and the bytecode gate forbid {@code System.getenv}; this is the second wall: a class that got past them (the fixture calls it
 * on purpose) still reads an environment that holds only the allowlisted names ({@code PluginIpcChildProcess.CHILD_ENVIRONMENT_ALLOWLIST}).
 *
 * <p>Host-independent: the "secrets" are whatever the test JVM itself was started with that is not on the allowlist (a CI run
 * has {@code GRADLE_OPTS}, {@code NPDEV_BUILD_ROOT}, ...). A name the worker's launcher sets by itself is not a leak, so a
 * variable only counts as leaked when the worker sees the SAME name with the SAME value the host has.</p>
 */
class FlowCodeChildEnvironmentTest {

    @Test
    void aFlowClassInAWorkerReadsNoHostVariableOutsideTheAllowlistButStillGetsTheOnesTheJvmNeeds() throws Exception {
        Map<String, String> hostEnvironment = System.getenv();
        Map<String, String> hostOutsideAllowlist = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : hostEnvironment.entrySet()) {
            if (!PluginIpcChildProcess.CHILD_ENVIRONMENT_ALLOWLIST.contains(entry.getKey().toUpperCase(Locale.ROOT))) {
                hostOutsideAllowlist.put(entry.getKey(), entry.getValue());
            }
        }
        // The test is only meaningful if the host really holds something the worker must not see.
        assertFalse(hostOutsideAllowlist.isEmpty(), "this host has no variable outside the allowlist, so nothing could leak here");

        try (PluginIpcChildProcessPool pool = new PluginIpcChildProcessPool(
                1, 50, Duration.ofMinutes(10), System.getProperty("java.class.path"), PluginProcessResourceLimits.NONE,
                PluginIpcPoolTimeouts.ofMillis(60_000, 60_000))) {

            CapabilityResult result = new FlowCodeHost(pool, FlowCodeHostSettings.defaults())
                    .run("generated.action.fixtureReadsEnvironment", new RecordingBridge(), Set.of());

            assertTrue(result.ok(), String.valueOf(result));
            Map<?, ?> seen = assertInstanceOf(Map.class, result.value());
            Set<String> leaked = new LinkedHashSet<>();
            for (Map.Entry<String, String> secret : hostOutsideAllowlist.entrySet()) {
                if (secret.getValue().equals(seen.get(secret.getKey()))) {
                    leaked.add(secret.getKey());
                }
            }
            assertEquals(Set.of(), leaked, "host variables the worker could read: " + leaked);

            // Positive control: the worker's environment is not simply empty or unreadable -- what the JVM needs is there.
            String essential = hostEnvironment.keySet().stream()
                    .filter(name -> name.equalsIgnoreCase("PATH") || name.equalsIgnoreCase("SystemRoot"))
                    .findFirst().orElse(null);
            assertTrue(essential != null, "the host must have PATH or SystemRoot for this control to mean anything");
            boolean workerHasIt = seen.keySet().stream().anyMatch(name -> String.valueOf(name).equalsIgnoreCase(essential));
            assertTrue(workerHasIt, "control: the worker must still receive " + essential + ", saw " + seen.keySet());
        }
    }
}
