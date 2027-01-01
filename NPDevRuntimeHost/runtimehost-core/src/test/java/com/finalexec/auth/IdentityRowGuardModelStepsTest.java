package com.finalexec.auth;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.npdev.dsl.v1.compiled.CompiledCapability;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.concepts.ConceptGateway;
import com.npdev.kernel.concepts.ConceptGatewayAccessDeniedException;
import com.npdev.kernel.concepts.ConceptReadRequest;
import com.npdev.kernel.concepts.ConceptWriteRequest;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The steps of the app's own flows and procedures never read or write a system concept (password hashes, reset
 * tokens, two-step secrets, sessions), not even in a flow that runs as the system: a pack's {@code runAs: "system"}
 * flow must not reach them. The guard the record API uses still lets the platform and an operator through.
 */
class IdentityRowGuardModelStepsTest {

    private static final String CREDENTIAL = "identity::Credential";
    private static final String TENANT = "t1";

    private static final CompiledModel MODEL = model();
    private final ConceptGateway plain = new IdentityRowGuardConceptGateway(
            DefaultConceptGateway.governedBy(new InMemoryConceptStore(MODEL), MODEL), () -> MODEL, null, true);
    private final ConceptGateway steps = IdentityRowGuardConceptGateway.forModelSteps(plain);

    private static final ExecutionContext SYSTEM = ExecutionContext.system(TENANT);
    private static final ExecutionContext OPERATOR =
            new ExecutionContext(TENANT, "op", Map.of(), Set.of("SUPERUSER"));

    @Test
    void modelStepsNeitherReadNorWriteASystemConceptWhoeverTheyRunAs() {
        for (ExecutionContext who : List.of(SYSTEM, OPERATOR)) {
            ConceptGatewayAccessDeniedException read = assertThrows(ConceptGatewayAccessDeniedException.class,
                    () -> steps.read(new ConceptReadRequest(CREDENTIAL, "c1", TENANT), who));
            assertEquals(IdentityRowGuardConceptGateway.SYSTEM_CODE, read.code());
            assertThrows(ConceptGatewayAccessDeniedException.class, () -> steps.save(
                    new ConceptWriteRequest(CREDENTIAL, "c1", TENANT, Map.of("id", "c1")), who));
        }
    }

    @Test
    void thePlatformStillReachesASystemConceptThroughTheRecordGuard() {
        assertDoesNotThrow(() -> plain.read(new ConceptReadRequest(CREDENTIAL, "c1", TENANT), SYSTEM));
        assertDoesNotThrow(() -> plain.read(new ConceptReadRequest(CREDENTIAL, "c1", TENANT), OPERATOR));
    }

    @Test
    void anOrdinaryConceptIsReachedByModelSteps() {
        assertDoesNotThrow(() -> steps.read(new ConceptReadRequest("Invoice", "i1", TENANT), SYSTEM));
    }

    @Test
    void aGatewayWithoutTheGuardIsReturnedAsItIs() {
        ConceptGateway bare = DefaultConceptGateway.governedBy(new InMemoryConceptStore(MODEL), MODEL);
        assertEquals(bare, IdentityRowGuardConceptGateway.forModelSteps(bare));
    }

    private static CompiledModel model() {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put(CREDENTIAL, concept(CREDENTIAL, "identity_v1_credentials", true));
        concepts.put("Invoice", concept("Invoice", "invoices", false));
        return new CompiledModel("demo", "1.0.0", "v1", concepts,
                List.of(new CompiledCapability("records", "PersistenceCapability", List.of())),
                List.of(), List.of(), List.of());
    }

    private static CompiledConcept concept(String name, String table, boolean system) {
        return new CompiledConcept(name, name, table,
                List.of(new CompiledField("id", "uuid", "java.util.UUID", true, true, false)),
                List.of(), List.of(), null, null, null, null, List.of(), null, null, null, null,
                false, false, null, List.of(), List.of(), null, system);
    }
}
