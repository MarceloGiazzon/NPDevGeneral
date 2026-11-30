package com.npdev.kernel.concepts;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledConceptAccess;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ConceptGateway#readForLabel} / {@link ConceptGateway#queryForLabel}: the label-only reads behind
 * {@code GET /api/concepts/_labels}. A concept whose {@code access.read} keeps a ROLE out (the way the packs do it) answers
 * "not found" to the strict read, while the label read still returns the record -- with the same tenant isolation and
 * field hiding. The caller of the label read owns the authorization (the source record that points here).
 */
class DefaultConceptGatewayLabelReadTest {

    private DefaultConceptGateway gateway;

    private static CompiledField sensitive(String name) {
        return new CompiledField(name, "string", "String", false, false, false, List.of(), null, null, null, null,
                List.of(), null, null, null, null, true, null, null, null);
    }

    private static CompiledModel model() {
        CompiledConcept site = new CompiledConcept("Site", "Site", "sites",
                List.of(new CompiledField("id", "string", "String", true, true, false),
                        new CompiledField("name", "string", "String", false, false, false),
                        sensitive("secret")),
                List.of(), List.of(), null, null, null, null, List.of(),
                new CompiledConceptAccess("$user.roles.contains('MANAGER')", null), null, null);
        return new CompiledModel("test", "1.0.0", "1.0.0", Map.of(site.getName(), site));
    }

    private static ExecutionContext manager() {
        return new ExecutionContext("tenant-a", "m1", Map.of(), Set.of("MANAGER"));
    }

    private static ExecutionContext clerk() {
        return new ExecutionContext("tenant-a", "c1", Map.of(), Set.of("CLERK"));
    }

    @BeforeEach
    void seed() {
        gateway = DefaultConceptGateway.governedBy(new InMemoryConceptStore(), model());
        gateway.save(new ConceptWriteRequest("Site", "s1", "tenant-a", Map.of("id", "s1", "name", "Main", "secret", "s3cr3t")), manager());
        gateway.save(new ConceptWriteRequest("Site", "s2", "tenant-b", Map.of("id", "s2", "name", "Other", "secret", "x")),
                new ExecutionContext("tenant-b", "m2", Map.of(), Set.of("MANAGER")));
    }

    @Test
    void theStrictReadHidesWhatTheLabelReadReturnsForARoleTheRuleKeepsOut() {
        ConceptReadRequest request = new ConceptReadRequest("Site", "s1", "tenant-a");
        assertTrue(gateway.read(request, clerk()).isEmpty(), "strict read: the access.read role rule hides the record");
        ConceptRecord label = gateway.readForLabel(request, clerk()).orElseThrow();
        assertEquals("Main", label.data().get("name"));
        assertFalse(label.data().containsKey("secret"), "a sensitive field never comes back, even through the label read");
        assertEquals("Main", gateway.read(request, manager()).orElseThrow().data().get("name"), "the rule still lets its role in");
    }

    @Test
    void theLabelReadStillStopsAtTheTenantBoundary() {
        ConceptReadRequest otherTenant = new ConceptReadRequest("Site", "s2", "tenant-b");
        ConceptGatewayAccessDeniedException denied =
                assertThrows(ConceptGatewayAccessDeniedException.class, () -> gateway.readForLabel(otherTenant, clerk()));
        assertEquals("TENANT_SCOPE_DENIED", denied.code());
        assertTrue(gateway.readForLabel(new ConceptReadRequest("Site", "nope", "tenant-a"), clerk()).isEmpty());
    }

    @Test
    void theStrictQueryStillHidesWhatTheRoleRuleKeepsOut() {
        ConceptQueryRequest request = new ConceptQueryRequest("Site", "tenant-a", new ConceptQuery(List.of(), List.of(), 0, 10));
        assertTrue(gateway.query(request, clerk()).items().isEmpty(), "there is no label variant of query: the role rule hides every row");
        assertEquals(1, gateway.query(request, manager()).items().size());
    }

    @Test
    void aGatewayThatDoesNotOverrideTheLabelReadKeepsTheStrictBehaviour() {
        ConceptGateway strictOnly = new ConceptGateway() {
            @Override
            public java.util.Optional<ConceptRecord> read(ConceptReadRequest request, ExecutionContext context) {
                return java.util.Optional.empty();
            }

            @Override
            public List<ConceptRecord> list(ConceptListRequest request, ExecutionContext context) {
                return List.of();
            }

            @Override
            public ConceptRecord save(ConceptWriteRequest request, ExecutionContext context) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void delete(ConceptReadRequest request, ExecutionContext context) {
                throw new UnsupportedOperationException();
            }
        };
        assertTrue(strictOnly.readForLabel(new ConceptReadRequest("Site", "s1", "tenant-a"), clerk()).isEmpty());
    }
}
