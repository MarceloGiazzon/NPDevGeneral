package com.finalexec.npdev.service.pluginipc;

import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptGateways;
import com.npdev.kernel.concepts.ConceptReadRequest;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.ConceptWriteRequest;
import com.npdev.kernel.concepts.ConfiguredConceptGatewaySemanticPolicy;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rung 4 / S4, dossier T7/F8 -- "a flow's class tries to write somewhere its caller may not": the answer is the gateway's, not the
 * class's. A REAL pooled worker runs a fixture that saves into {@code Label}, a concept whose write rule names the role
 * {@code CURATOR}; the host's bridge forwards the save to the REAL kernel gateway as the caller's roles, exactly as the generated
 * context does ({@code data.tenantId} and the request's tenant forced from the context, never from the class). The same fixture
 * is the positive control: with the role it is stored, without it it is refused and nothing is stored.
 */
class FlowCodeWriteRulesTest {

    private static final String CLASSPATH = System.getProperty("java.class.path");
    private static final String TENANT = "acme";

    @Test
    void aFlowWriteIsStoredWhenTheCallersRolesSatisfyTheConceptsWriteRuleAndRefusedWhenTheyDoNot() throws Exception {
        ConceptGateway gateway = ConceptGateways.inMemory(labelPolicy("$user.roles.contains('CURATOR')"));
        try (PluginIpcChildProcessPool pool = pool()) {
            FlowCodeHost host = new FlowCodeHost(pool, FlowCodeHostSettings.defaults());

            CapabilityResult allowed = host.run("generated.action.fixtureSaveLabel",
                    new GatewayBridge(gateway, "curator-1", Set.of("CURATOR")), Set.of("Label"));
            assertTrue(allowed.ok(), "control: the same class, written as a CURATOR, must be stored: " + allowed);
            assertEquals(1, ((Map<?, ?>) allowed.value()).get("savedCount"));
            assertTrue(read(gateway, "l-1").isPresent(), "control: the row must really be in the store");
        }
        ConceptGateway guarded = ConceptGateways.inMemory(labelPolicy("$user.roles.contains('CURATOR')"));
        try (PluginIpcChildProcessPool pool = pool()) {
            FlowCodeHost host = new FlowCodeHost(pool, FlowCodeHostSettings.defaults());

            CapabilityResult refused = host.run("generated.action.fixtureSaveLabel",
                    new GatewayBridge(guarded, "visitor-1", Set.of("USER")), Set.of("Label"));

            assertFalse(refused.ok(), "a caller without the role must not be able to write through a flow's class: " + refused);
            assertTrue(refused.error().message().contains("AccessDenied"),
                    "the gateway's refusal must be what the class saw: " + refused.error().message());
            assertTrue(read(guarded, "l-1").isEmpty(), "nothing may have been stored");
        }
    }

    @Test
    void theRuleSeesTheActorTheBridgeNamesNotAnythingTheClassSays() throws Exception {
        // A rule on the ACTOR, not the role: only 'owner-1' may write. The fixture cannot pick who it writes as.
        ConceptGateway gateway = ConceptGateways.inMemory(labelPolicy("$user.actorId == 'owner-1'"));
        try (PluginIpcChildProcessPool pool = pool()) {
            FlowCodeHost host = new FlowCodeHost(pool, FlowCodeHostSettings.defaults());

            CapabilityResult stranger = host.run("generated.action.fixtureSaveLabel",
                    new GatewayBridge(gateway, "stranger-1", Set.of("ADMIN")), Set.of("Label"));
            assertFalse(stranger.ok(), "even ADMIN is refused when the rule names an actor: " + stranger);
            assertTrue(read(gateway, "l-1").isEmpty());

            CapabilityResult owner = host.run("generated.action.fixtureSaveLabel",
                    new GatewayBridge(gateway, "owner-1", Set.of("USER")), Set.of("Label"));
            assertTrue(owner.ok(), "control: the named actor is served: " + owner);
            assertTrue(read(gateway, "l-1").isPresent());
        }
    }

    private static Optional<ConceptRecord> read(ConceptGateway gateway, String id) {
        return gateway.read(new ConceptReadRequest("Label", id, TENANT),
                new ExecutionContext(TENANT, "reader", Map.of(), Set.of("CURATOR")));
    }

    private static ConfiguredConceptGatewaySemanticPolicy labelPolicy(String writeRule) {
        return new ConfiguredConceptGatewaySemanticPolicy(List.of(
                new ConfiguredConceptGatewaySemanticPolicy.ConceptDefinition(
                        "Label",
                        Map.of("text", new ConfiguredConceptGatewaySemanticPolicy.FieldDefinition(
                                "text", false, List.of(), null, null, null)),
                        List.of(), null, Set.of(),
                        new ConfiguredConceptGatewaySemanticPolicy.AccessRules(null, writeRule))));
    }

    private static PluginIpcChildProcessPool pool() throws Exception {
        return new PluginIpcChildProcessPool(
                1, 50, Duration.ofMinutes(10), CLASSPATH, PluginProcessResourceLimits.NONE,
                PluginIpcPoolTimeouts.ofMillis(60_000, 60_000));
    }

    /** What the generated AdapterProcedureContext does: the caller's tenant, actor and roles, and one gateway save per record. */
    private static final class GatewayBridge implements FlowContextBridge {
        private final ConceptGateway gateway;
        private final ExecutionContext context;

        GatewayBridge(ConceptGateway gateway, String actorId, Set<String> roles) {
            this.gateway = gateway;
            this.context = new ExecutionContext(TENANT, actorId, Map.of(), roles);
        }

        @Override
        public String tenantId() {
            return context.tenantId();
        }

        @Override
        public String actorId() {
            return context.actorId();
        }

        @Override
        public List<Map<String, Object>> saveMany(String concept, List<Map<String, Object>> records) {
            List<Map<String, Object>> saved = new ArrayList<>();
            for (Map<String, Object> record : records) {
                Map<String, Object> data = new LinkedHashMap<>(record);
                data.put("tenantId", context.tenantId());
                ConceptRecord stored = gateway.save(
                        new ConceptWriteRequest(concept, String.valueOf(record.get("id")), context.tenantId(), data), context);
                Map<String, Object> row = new LinkedHashMap<>(stored.data());
                row.put("id", stored.id());
                saved.add(row);
            }
            return List.copyOf(saved);
        }
    }
}
