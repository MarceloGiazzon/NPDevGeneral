package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledReferenceSemantics;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.InvariantEngine;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * REG-373: the in-memory many-to-many membership must follow the JDBC junction's ON DELETE rules. The junction's
 * source FK is ON DELETE CASCADE; its target FK carries the bond policy (cascade / nullify = SET NULL / anything
 * else = RESTRICT). Before the fix a member target deleted with 204 (JDBC: 422 reference_integrity_failed) and a
 * deleted source left its set behind, resurrected when a row with the same id came back.
 */
class GeneratedCrudRuntimeSupportBondDeleteRulesTest {

    private static final String CLAIMS_ATTRIBUTE = "npdev.auth.claims";

    private final UUID catalogId = UUID.randomUUID();
    private final UUID memberId = UUID.randomUUID();
    private final UUID otherId = UUID.randomUUID();
    private InMemoryConceptStore store;

    @BeforeEach
    void setUp() {
        store = new InMemoryConceptStore();
        saveCatalog();
        saveProduct(memberId, "SKU-A");
        saveProduct(otherId, "SKU-Z");
        callAsTenant("tenant-a");
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void restrictBondRefusesDeletingAMemberTargetAndChangesNothing() {
        GeneratedCrudRuntimeSupport support = support("restrict");
        support.replaceBondMembers("Catalog", catalogId, "productSkus", List.of("SKU-A"));

        GeneratedCrudRuntimeSupport.InvariantViolationException refused = assertThrows(
                GeneratedCrudRuntimeSupport.InvariantViolationException.class,
                () -> support.beforeConceptDelete("Product", memberId, null));
        assertEquals("reference_integrity_failed", refused.violations().get(0).code());
        assertEquals(List.of("SKU-A"), support.listBondMembers("Catalog", catalogId, "productSkus"));

        // positive control: a target that is NOT a member deletes freely under the same restrict bond
        assertDoesNotThrow(() -> support.beforeConceptDelete("Product", otherId, null).run());
    }

    @Test
    void defaultPolicyIsRestrictAsOnJdbc() {
        GeneratedCrudRuntimeSupport support = support(null);
        support.replaceBondMembers("Catalog", catalogId, "productSkus", List.of("SKU-A"));
        assertThrows(GeneratedCrudRuntimeSupport.InvariantViolationException.class,
                () -> support.beforeConceptDelete("Product", memberId, null));
    }

    @Test
    void cascadeBondDropsTheDeletedTargetFromEverySet() {
        GeneratedCrudRuntimeSupport support = support("cascade");
        support.replaceBondMembers("Catalog", catalogId, "productSkus", List.of("SKU-A", "SKU-Z"));

        Runnable cleanup = support.beforeConceptDelete("Product", memberId, null);
        store.deleteById("tenant-a", "Product", memberId.toString());
        cleanup.run();

        // a new row with the same anchor must NOT inherit the old membership
        saveProduct(UUID.randomUUID(), "SKU-A");
        assertEquals(List.of("SKU-Z"), support.listBondMembers("Catalog", catalogId, "productSkus"));
    }

    @Test
    void deletingTheSourceDropsItsWholeSet() {
        GeneratedCrudRuntimeSupport support = support("restrict");
        support.replaceBondMembers("Catalog", catalogId, "productSkus", List.of("SKU-A", "SKU-Z"));

        Runnable cleanup = support.beforeConceptDelete("Catalog", catalogId, null);
        store.deleteById("tenant-a", "Catalog", catalogId.toString());
        cleanup.run();

        // the same id re-created starts empty, as after the JDBC junction's ON DELETE CASCADE
        saveCatalog();
        assertEquals(List.of(), support.listBondMembers("Catalog", catalogId, "productSkus"));
    }

    @Test
    void aSoftDeleteIsRefusedOnlyWhileALiveRecordHoldsTheMember() {
        GeneratedCrudRuntimeSupport support = support("restrict");
        support.replaceBondMembers("Catalog", catalogId, "productSkus", List.of("SKU-A"));

        GeneratedCrudRuntimeSupport.InvariantViolationException refused = assertThrows(
                GeneratedCrudRuntimeSupport.InvariantViolationException.class,
                () -> support.beforeConceptSoftDelete("Product", memberId, null));
        assertEquals("reference_integrity_failed", refused.violations().get(0).code());
        assertDoesNotThrow(() -> support.beforeConceptSoftDelete("Product", otherId, null));

        // the holder is gone, so nothing holds the member any more
        store.deleteById("tenant-a", "Catalog", catalogId.toString());
        assertDoesNotThrow(() -> support.beforeConceptSoftDelete("Product", memberId, null));
    }

    @Test
    void aSoftDeleteUnderACascadeBondKeepsTheMembershipForTheRestore() {
        GeneratedCrudRuntimeSupport support = support("cascade");
        support.replaceBondMembers("Catalog", catalogId, "productSkus", List.of("SKU-A"));

        support.beforeConceptSoftDelete("Product", memberId, null);

        assertEquals(List.of("SKU-A"), support.listBondMembers("Catalog", catalogId, "productSkus"));
    }

    @Test
    void aJdbcEngineIsANoOp() {
        GeneratedCrudRuntimeSupport jdbc = new GeneratedCrudRuntimeSupport(
                () -> model("restrict"), kernelRunner(), null, null, null, null);
        assertDoesNotThrow(() -> jdbc.beforeConceptDelete("Product", memberId, null).run());
    }

    private GeneratedCrudRuntimeSupport support(String onDelete) {
        return new GeneratedCrudRuntimeSupport(() -> model(onDelete), kernelRunner(), null, null, null, null)
                .withConceptGateway(new DefaultConceptGateway(store));
    }

    private void saveCatalog() {
        store.save(new ConceptRecord("Catalog", catalogId.toString(), "tenant-a", Map.of("id", catalogId.toString())));
    }

    private void saveProduct(UUID id, String sku) {
        store.save(new ConceptRecord("Product", id.toString(), "tenant-a", Map.of("id", id.toString(), "skuId", sku)));
    }

    private static CompiledModel model(String onDelete) {
        CompiledField skuAnchor = new CompiledField(
                "skuId", "string", "String", false, true, true,
                List.of(), null, null, null, null, List.of(), null, "anchor");
        CompiledConcept product = new CompiledConcept(
                "Product", "Product", "products",
                List.of(new CompiledField("id", "uuid", "java.util.UUID", true, true, false), skuAnchor));
        CompiledReferenceSemantics productSkus = new CompiledReferenceSemantics(
                "Product", true, null, List.of(), List.of(), null, null, List.of(), null, null,
                "skuId", onDelete);
        CompiledConcept catalog = new CompiledConcept(
                "Catalog", "Catalog", "catalogs",
                List.of(
                        new CompiledField("id", "uuid", "java.util.UUID", true, true, false),
                        new CompiledField("productSkus", "reference", "String", false, false, false,
                                List.of(), "Product", productSkus, null, null, List.of(), null, null)));
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put(product.getName(), product);
        concepts.put(catalog.getName(), catalog);
        return new CompiledModel("reg373", "1.0.0", "v1", concepts);
    }

    private static KernelRunner kernelRunner() {
        return new KernelRunner((EventBus) event -> {
        }, new InvariantEngine() {
            @Override
            public List<String> evaluate(String entityName, Object payload) {
                return List.of();
            }
        });
    }

    private static void callAsTenant(String tenantId) {
        Map<String, Object> claims = Map.of("tenant_id", tenantId);
        HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAttribute" -> CLAIMS_ATTRIBUTE.equals(args[0]) ? claims : null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }
}
