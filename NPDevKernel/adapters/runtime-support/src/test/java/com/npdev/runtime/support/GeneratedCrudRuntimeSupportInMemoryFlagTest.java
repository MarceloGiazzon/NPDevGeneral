package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.concepts.ConceptRecord;
import com.npdev.kernel.concepts.DefaultConceptGateway;
import com.npdev.kernel.inproc.InMemoryConceptStore;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.InvariantEngine;
import jakarta.persistence.EntityManager;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-374: the scalar-reference / scope / lifecycle collaborators decided "in-memory or JDBC" with
 * {@code entityManager == null}. The step0/trial sandbox runs the in-memory engine WITH an EntityManager (JPA
 * over an empty H2), so those sites ran native SQL against business tables that do not exist (HTTP 500 on every
 * write carrying a scalar reference). They must follow the host flag ({@code withInMemoryStorage}), the single
 * predicate {@link GeneratedCrudRuntimeSupport#usesGatewayStore()}.
 */
class GeneratedCrudRuntimeSupportInMemoryFlagTest {

    private static final String CLAIMS_ATTRIBUTE = "npdev.auth.claims";

    private final AtomicInteger jpaCalls = new AtomicInteger();
    private EntityManager entityManager;
    private InMemoryConceptStore store;

    @BeforeEach
    void setUp() {
        entityManager = (EntityManager) Proxy.newProxyInstance(
                EntityManager.class.getClassLoader(), new Class<?>[] {EntityManager.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "throwing EntityManager";
                    default -> {
                        jpaCalls.incrementAndGet();
                        throw new jakarta.persistence.PersistenceException(
                                "Table not found (the in-memory engine has no business tables): " + method.getName());
                    }
                });
        store = new InMemoryConceptStore();
        store.save(new ConceptRecord("Product", "p-a", "tenant-a", Map.of("id", "p-a", "skuId", "SKU-A")));
        callAsTenant("tenant-a");
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void theHostFlagSendsReferenceAndScopeLookupsToTheGatewayEvenWithAnEntityManager() throws Exception {
        GeneratedCrudRuntimeSupport sandbox = support(true);
        assertTrue(sandbox.usesGatewayStore(), "host in-memory flag must win over an EntityManager that exists");

        CrudReferenceLookupSupport lookups = lookups(sandbox);
        CompiledConcept product = PRODUCT;
        CompiledField sku = SKU;
        assertTrue(lookups.existsByAnchor(product, sku, "SKU-A"), "a valid scalar reference is found in the gateway store");
        assertFalse(lookups.existsByAnchor(product, sku, "SKU-X"), "a dangling scalar reference is a clean false, not a 500");
        assertTrue(lookups.scopeExists("Product", "skuId", "SKU-A"), "scope.exists reads the gateway store");
        assertFalse(lookups.scopeExists("Product", "skuId", "SKU-X"));
        assertEquals(0, jpaCalls.get(), "the in-memory engine must never touch JPA");
    }

    @Test
    void positiveControlWithTheFlagOffTheSameLookupIsTheSqlPath() throws Exception {
        GeneratedCrudRuntimeSupport jdbcApp = support(false);
        assertFalse(jdbcApp.usesGatewayStore());

        CrudReferenceLookupSupport lookups = lookups(jdbcApp);
        CompiledConcept product = PRODUCT;
        CompiledField sku = SKU;
        assertThrows(RuntimeException.class, () -> lookups.existsByAnchor(product, sku, "SKU-A"));
        assertTrue(jpaCalls.get() > 0, "with the flag off the lookup is native SQL: proof the first test passed because of the flag");
    }

    @Test
    void noEntityManagerStillMeansTheGatewayStore() {
        GeneratedCrudRuntimeSupport noJpa = new GeneratedCrudRuntimeSupport(
                GeneratedCrudRuntimeSupportInMemoryFlagTest::model, kernelRunner(), null, null, null, null)
                .withConceptGateway(new DefaultConceptGateway(store));
        assertTrue(noJpa.usesGatewayStore());
    }

    private GeneratedCrudRuntimeSupport support(boolean inMemory) {
        return new GeneratedCrudRuntimeSupport(
                GeneratedCrudRuntimeSupportInMemoryFlagTest::model, kernelRunner(), entityManager, null, null, null)
                .withConceptGateway(new DefaultConceptGateway(store))
                .withInMemoryStorage(inMemory);
    }

    private static CrudReferenceLookupSupport lookups(GeneratedCrudRuntimeSupport support) throws Exception {
        Field field = GeneratedCrudRuntimeSupport.class.getDeclaredField("referenceLookupSupport");
        field.setAccessible(true);
        return (CrudReferenceLookupSupport) field.get(support);
    }

    private static final CompiledField SKU = new CompiledField(
            "skuId", "string", "String", false, true, true,
            List.of(), null, null, null, null, List.of(), null, "anchor");
    private static final CompiledConcept PRODUCT = new CompiledConcept(
            "Product", "Product", "products",
            List.of(new CompiledField("id", "string", "String", true, true, false), SKU));

    private static CompiledModel model() {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put(PRODUCT.getName(), PRODUCT);
        return new CompiledModel("reg374", "1.0.0", "v1", concepts);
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
