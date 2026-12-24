package com.finalexec.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalexec.npdev.service.PublicationChainReferenceResolver;
import com.npdev.generated.runtime.service.KernelFacade;
import com.npdev.kernel.ExecutionContext;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * A direct-execution record keeps the flow's input, which can hold a password. The history is reachable by any
 * tenant administrator, so it may show only what that administrator's own tenant sent.
 */
class DirectExecutionHistoryTenantScopeTest {

    private DirectExecutionGateway gateway;

    @BeforeEach
    void setUp() {
        // Real field readers, canned records: only the disk read is replaced.
        PublicationChainReferenceResolver records =
                Mockito.mock(PublicationChainReferenceResolver.class, Mockito.CALLS_REAL_METHODS);
        doReturn(List.of(record("acme", "acme-run"), record("other", "other-run"))).when(records).readRecords(any());
        gateway = new DirectExecutionGateway(new ObjectMapper(), Mockito.mock(KernelFacade.class),
                null, null, records, null);
    }

    @Test
    void aTenantAdminSeesOnlyItsOwnTenantsRecords() {
        ExecutionContext admin = ExecutionContext.of("acme", "admin").withRoles(Set.of("ADMIN"));

        assertEquals(List.of("acme-run"), references(gateway.history(admin)));
        assertEquals(1, gateway.summary(admin).get("numberOfDirectExecutions"));
    }

    @Test
    void thePlatformOperatorSeesEveryTenant() {
        ExecutionContext operator = ExecutionContext.of("acme", "root").withRoles(Set.of("ADMIN", "SUPERUSER"));

        assertEquals(List.of("acme-run", "other-run"), references(gateway.history(operator)));
    }

    private static Map<String, Object> record(String tenant, String reference) {
        return Map.of(
                "requesterTenantId", tenant,
                "tenantId", tenant,
                "directExecutionReference", reference,
                "input", Map.of("password", "secret-of-" + tenant));
    }

    private static List<Object> references(Map<String, Object> history) {
        return ((List<?>) history.get("items")).stream()
                .map(item -> (Object) ((Map<?, ?>) item).get("directExecutionReference"))
                .toList();
    }
}
