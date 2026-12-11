package com.finalexec.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.boundary.BoundaryBootException;
import com.finalexec.npdev.service.pluginipc.FlowCodeBootGate;
import com.finalexec.npdev.service.pluginipc.FlowCodeHost;
import com.finalexec.npdev.service.pluginipc.FlowCodeHostSettings;
import com.finalexec.npdev.service.pluginipc.PluginIpcChildProcessPool;
import com.finalexec.npdev.service.pluginipc.PluginSandboxBootGate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S6 -- the Spring side of flow-code isolation. Flow code ALWAYS runs in a sandboxed worker: a stale {@code off} or an
 * unreadable setting refuses the boot BEFORE any worker is spawned (in BOTH beans -- Spring creates them in no fixed order),
 * and an app that declares flow code but has no worker pool refuses instead of falling back to the host JVM. A null bean still
 * reaches the generated adapter as an empty {@code Optional} (the shape the emitted code injects), which is what an app with
 * no flow code gets. The test classpath carries a non-empty {@code flow-code-refs.json} and {@code plugin-controller-routes.json}.
 */
class NpdevPluginConfigFlowCodeTest {

    private final NpdevPluginConfig config = new NpdevPluginConfig();
    private final ObjectMapper mapper = new ObjectMapper();
    private final Environment dev = new StandardEnvironment();
    private final Environment prod = prodEnvironment();

    private static ObjectProvider<PluginIpcChildProcessPool> noPool() {
        return new DefaultListableBeanFactory().getBeanProvider(PluginIpcChildProcessPool.class);
    }

    private static Environment prodEnvironment() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.setActiveProfiles("prod");
        return environment;
    }

    /** The pool bean with every setting at its default but the two under test; memory/CPU ceilings stay 0 on purpose. */
    private PluginIpcChildProcessPool poolBean(String flowCodeIsolation, Environment environment) throws Exception {
        return config.pluginIpcChildProcessPool(
                mapper, 2, 200, 600000L, 0, 0, "", 30000L, 5000L, flowCodeIsolation, environment);
    }

    private FlowCodeHost hostBean(String isolation, String conceptAllowlist) {
        return config.flowCodeHost(mapper, noPool(), isolation, 1000, 10_000, conceptAllowlist);
    }

    @Test
    void aStaleOffRefusesTheBootInTheHostBeanAndInThePoolBeanInEveryProfile() {
        for (Environment environment : new Environment[] {dev, prod}) {
            BoundaryBootException host = assertThrows(BoundaryBootException.class, () -> hostBean("off", "warn"));
            BoundaryBootException pool = assertThrows(BoundaryBootException.class, () -> poolBean("off", environment));

            assertTrue(host.getMessage().contains(FlowCodeBootGate.CODE_IN_PROCESS_REMOVED), host.getMessage());
            assertTrue(pool.getMessage().contains(FlowCodeBootGate.CODE_IN_PROCESS_REMOVED), pool.getMessage());
        }
    }

    @Test
    void anUnreadableSettingRefusesTheBootInTheHostBeanAndInThePoolBean() {
        assertThrows(BoundaryBootException.class, () -> hostBean("chlid", "warn"));
        // The pool bean reads the setting before it can spawn anything, so this throws without a single child JVM.
        assertThrows(BoundaryBootException.class, () -> poolBean("chlid", dev));
    }

    @Test
    void flowCodeWithoutAWorkerPoolRefusesInsteadOfFallingBackToInProcess() {
        // Positive control for the refusals above: unset and 'child' pass the setting's gate and then fail for the pool they
        // cannot find -- the proof that nothing is left to run the class in the host JVM.
        for (String accepted : new String[] {"", "child"}) {
            IllegalStateException refusal = assertThrows(IllegalStateException.class, () -> hostBean(accepted, "warn"), accepted);

            assertTrue(refusal.getMessage().contains("B30:flow_code_pool_missing"), refusal.getMessage());
        }
    }

    @Test
    void theConceptAllowlistDefaultsToEnforceAndWarnIsOnlyWhatTheOperatorAsksFor() {
        // G8 (REG-385): an unset or empty setting is the default, and the default refuses a save outside affectedConcepts.
        assertEquals(FlowCodeHostSettings.ConceptAllowlistMode.ENFORCE, NpdevPluginConfig.parseConceptAllowlist(""));
        assertEquals(FlowCodeHostSettings.ConceptAllowlistMode.ENFORCE, NpdevPluginConfig.parseConceptAllowlist(null));
        assertEquals(FlowCodeHostSettings.ConceptAllowlistMode.ENFORCE, NpdevPluginConfig.parseConceptAllowlist(" Enforce "));
        assertEquals(FlowCodeHostSettings.ConceptAllowlistMode.WARN, NpdevPluginConfig.parseConceptAllowlist("warn"));
        assertEquals(FlowCodeHostSettings.ConceptAllowlistMode.ENFORCE, FlowCodeHostSettings.defaults().conceptAllowlistMode());
    }

    @Test
    void anUnreadableConceptAllowlistRefusesBeforeAnyWorkerIsNeeded() {
        IllegalStateException refusal = assertThrows(IllegalStateException.class, () -> hostBean("child", "enfroce"));

        assertTrue(refusal.getMessage().contains("warn|enforce"), refusal.getMessage());
        // Control: with a readable allowlist the same call gets past it and stops at the missing pool instead.
        IllegalStateException next = assertThrows(IllegalStateException.class, () -> hostBean("child", "enforce"));
        assertFalse(next.getMessage().contains("warn|enforce"), next.getMessage());
    }

    @Test
    void underProdTheChildSettingPassesTheFlowGateAndTheNextGateTheSandboxOnesSpeaks() {
        // The pool bean's NEXT decision is the S2 sandbox gate; with no memory/CPU ceiling configured it always refuses, on
        // every host. Hearing THAT refusal -- and not the flow one -- is what proves unset and child pass this gate.
        for (String child : new String[] {"child", ""}) {
            BoundaryBootException next = assertThrows(BoundaryBootException.class, () -> poolBean(child, prod), child);

            assertTrue(next.getMessage().contains(PluginSandboxBootGate.CODE_REQUIRED_UNAVAILABLE), next.getMessage());
            assertFalse(next.getMessage().contains(FlowCodeBootGate.CODE_IN_PROCESS_REMOVED), next.getMessage());
        }
    }

    @Test
    void aNullBeanReachesAConsumerAsAnEmptyOptional() {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(NullHostConfiguration.class, Consumer.class)) {
            assertTrue(context.getBean(Consumer.class).host.isEmpty());
        }
    }

    @Configuration
    static class NullHostConfiguration {
        @Bean
        FlowCodeHost flowCodeHost() {
            return null;
        }
    }

    static class Consumer {
        final Optional<FlowCodeHost> host;

        Consumer(Optional<FlowCodeHost> host) {
            this.host = host;
        }
    }
}
