package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledLifecycle;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledStateTransition;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REG-374 (direct level): the in-memory storage flag ({@code withInMemoryStorage(true)}) must keep the three
 * remaining JPA-backed collaborator paths off the EntityManager, even when one exists (the step0/trial sandbox runs
 * the in-memory engine over an empty H2):
 * {@link CrudLifecycleSupport#validateLifecycleTransitions} (and, through it, the private
 * {@code fetchCurrentStatus}) and {@link CrudReferenceLookupSupport#resourceHasConflict}.
 * <p>
 * {@code fetchCurrentStatus} is private, so it is exercised through its only caller, {@code validateLifecycleTransitions};
 * a "required payload field missing" violation can only be produced when the current status WAS read, which proves
 * the in-memory branch read it from the gateway store instead of returning the null fallback.
 * <p>
 * The EntityManager is a Proxy that throws on any call and counts it; each flag-on test asserts the count stays 0 and
 * each has a flag-off positive control that proves the same call DOES reach the EntityManager, so a green flag-on
 * test cannot be a call that never got that far.
 */
class CrudInMemoryStorageDirectTest {

    private static final String CLAIMS_ATTRIBUTE = "npdev.auth.claims";

    private static final CompiledField ID = new CompiledField("id", "string", "String", true, true, false);
    private static final CompiledField STATUS = new CompiledField("status", "string", "String", false, false, false);
    private static final CompiledField RESOURCE = new CompiledField("resourceId", "string", "String", false, false, false);
    private static final CompiledField STARTS_AT = new CompiledField("startsAt", "datetime", "OffsetDateTime", false, false, false);
    private static final CompiledField DURATION = new CompiledField("durationMinutes", "integer", "Integer", false, false, false);

    private static final CompiledConcept ORDER = new CompiledConcept(
            "Order", "Order", "orders", List.of(ID, STATUS), List.of(), List.of(),
            new CompiledLifecycle("status", List.of(
                    new CompiledStateTransition("Draft", "Committed", List.of("reason")))));
    private static final CompiledConcept BOOKING = new CompiledConcept(
            "Booking", "Booking", "bookings", List.of(ID, RESOURCE, STARTS_AT, DURATION));

    private final AtomicInteger jpaCalls = new AtomicInteger();
    private EntityManager entityManager;
    private InMemoryConceptStore store;
    private final UUID orderId = UUID.randomUUID();
    private final UUID resourceId = UUID.randomUUID();
    private final UUID bookingId = UUID.randomUUID();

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
        store.save(new ConceptRecord("Order", orderId.toString(), "tenant-a",
                Map.of("id", orderId.toString(), "status", "Draft")));
        Map<String, Object> booking = new HashMap<>();
        booking.put("id", bookingId.toString());
        booking.put("resourceId", resourceId.toString());
        booking.put("startsAt", "2026-01-01T10:00:00Z");
        booking.put("durationMinutes", 60);
        store.save(new ConceptRecord("Booking", bookingId.toString(), "tenant-a", booking));
        callAsTenant("tenant-a");
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    // ---- CrudLifecycleSupport.validateLifecycleTransitions / fetchCurrentStatus -------------------------------

    @Test
    void lifecycleFlagOnReadsTheCurrentStatusFromTheGatewayStoreAndNeverTouchesJpa() throws Exception {
        CrudLifecycleSupport lifecycle = lifecycle(support(true));
        List<GeneratedCrudRuntimeSupport.InvariantViolationDetail> violations = new ArrayList<>();

        // Draft -> Committed is declared but requires "reason"; the payload has none. That violation can only exist
        // if fetchCurrentStatus returned "Draft", i.e. it read the row from the in-memory store.
        lifecycle.validateLifecycleTransitions("Order", ORDER, payload("Committed"), violations);

        assertEquals(1, violations.size(), "the declared edge's requiredPayload check ran on the gateway-read status");
        assertEquals("status_transition_requires_field", violations.get(0).invariant());
        assertEquals("reason", violations.get(0).path());
        assertEquals(0, jpaCalls.get(), "the in-memory engine must never touch JPA");
    }

    @Test
    void lifecycleFlagOnAnUndeclaredEdgeAddsNoDuplicateViolationAndNeverTouchesJpa() throws Exception {
        CrudLifecycleSupport lifecycle = lifecycle(support(true));
        List<GeneratedCrudRuntimeSupport.InvariantViolationDetail> violations = new ArrayList<>();

        // Draft -> Archived is not declared: in-memory storage returns and lets the gateway answer (no second report).
        lifecycle.validateLifecycleTransitions("Order", ORDER, payload("Archived"), violations);

        assertTrue(violations.isEmpty(), "the gateway owns the undeclared-edge refusal; the support must not add its own");
        assertEquals(0, jpaCalls.get());
    }

    @Test
    void lifecycleFlagOnARowAbsentFromTheGatewayStoreFallsBackToNullAndSkipsWithoutJpa() throws Exception {
        CrudLifecycleSupport lifecycle = lifecycle(support(true));
        List<GeneratedCrudRuntimeSupport.InvariantViolationDetail> violations = new ArrayList<>();
        Map<String, Object> unknownRow = payload("Committed");
        unknownRow.put("__id", UUID.randomUUID());

        lifecycle.validateLifecycleTransitions("Order", ORDER, unknownRow, violations);

        assertTrue(violations.isEmpty(), "no stored row means no previous status: the documented null fallback, no checks");
        assertEquals(0, jpaCalls.get(), "a missing in-memory row is not a reason to fall through to SQL");
    }

    @Test
    void lifecyclePositiveControlWithTheFlagOffTheSameCallReadsTheStatusThroughTheEntityManager() throws Exception {
        GeneratedCrudRuntimeSupport jdbcApp = support(false);
        assertFalse(jdbcApp.usesGatewayStore());
        CrudLifecycleSupport lifecycle = lifecycle(jdbcApp);
        List<GeneratedCrudRuntimeSupport.InvariantViolationDetail> violations = new ArrayList<>();

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> lifecycle.validateLifecycleTransitions("Order", ORDER, payload("Committed"), violations));

        assertTrue(failure.getMessage().contains("Reading the current status of Order"), failure.getMessage());
        assertTrue(jpaCalls.get() > 0, "with the flag off the status read is native SQL: proof the flag-on tests passed because of the flag");
        assertTrue(violations.isEmpty());
    }

    // ---- CrudReferenceLookupSupport.resourceHasConflict ---------------------------------------------------------

    @Test
    void conflictFlagOnAnswersFromTheGatewayStoreAndNeverTouchesJpa() throws Exception {
        CrudReferenceLookupSupport lookups = lookups(support(true));

        // Existing booking 10:00-11:00 for the resource; a 30-minute slot at 10:30 overlaps it.
        assertTrue(conflict(lookups, resourceId.toString(), "2026-01-01T10:30:00Z", 30, null),
                "an overlapping slot is a conflict, found in the gateway store");
        // 11:00-11:30 starts exactly when the booking ends: no overlap.
        assertFalse(conflict(lookups, resourceId.toString(), "2026-01-01T11:00:00Z", 30, null));
        // Same slot, another resource: no conflict.
        assertFalse(conflict(lookups, UUID.randomUUID().toString(), "2026-01-01T10:30:00Z", 30, null));
        // Same slot but the colliding row is the one being edited: excluded, so no conflict.
        assertFalse(conflict(lookups, resourceId.toString(), "2026-01-01T10:30:00Z", 30, bookingId.toString()));

        assertEquals(0, jpaCalls.get(), "the in-memory engine must never touch JPA");
    }

    @Test
    void conflictPositiveControlWithTheFlagOffTheSameCallSearchesThroughTheEntityManager() throws Exception {
        GeneratedCrudRuntimeSupport jdbcApp = support(false);
        assertFalse(jdbcApp.usesGatewayStore());
        CrudReferenceLookupSupport lookups = lookups(jdbcApp);

        assertThrows(CelInvariantEngine.LookupUnavailableException.class,
                () -> conflict(lookups, resourceId.toString(), "2026-01-01T10:30:00Z", 30, null),
                "a failing native search is refused as uncheckable, not answered 'no conflict'");

        assertTrue(jpaCalls.get() > 0, "with the flag off the conflict search is native SQL: proof the flag-on test passed because of the flag");
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------

    private boolean conflict(CrudReferenceLookupSupport lookups, String resource, String startsAt, int minutes, String excludeId) {
        return lookups.resourceHasConflict(
                "Booking", "resourceId", resource, "startsAt", startsAt, "durationMinutes", minutes, excludeId, Map.of());
    }

    private Map<String, Object> payload(String nextStatus) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("__id", orderId);
        payload.put("status", nextStatus);
        return payload;
    }

    private GeneratedCrudRuntimeSupport support(boolean inMemory) {
        return new GeneratedCrudRuntimeSupport(
                CrudInMemoryStorageDirectTest::model, kernelRunner(), entityManager, null, null, null)
                .withConceptGateway(new DefaultConceptGateway(store))
                .withInMemoryStorage(inMemory);
    }

    private static CrudLifecycleSupport lifecycle(GeneratedCrudRuntimeSupport support) throws Exception {
        Field field = GeneratedCrudRuntimeSupport.class.getDeclaredField("lifecycleSupport");
        field.setAccessible(true);
        return (CrudLifecycleSupport) field.get(support);
    }

    private static CrudReferenceLookupSupport lookups(GeneratedCrudRuntimeSupport support) throws Exception {
        Field field = GeneratedCrudRuntimeSupport.class.getDeclaredField("referenceLookupSupport");
        field.setAccessible(true);
        return (CrudReferenceLookupSupport) field.get(support);
    }

    private static CompiledModel model() {
        Map<String, CompiledConcept> concepts = new LinkedHashMap<>();
        concepts.put(ORDER.getName(), ORDER);
        concepts.put(BOOKING.getName(), BOOKING);
        return new CompiledModel("reg374-direct", "1.0.0", "v1", concepts);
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
