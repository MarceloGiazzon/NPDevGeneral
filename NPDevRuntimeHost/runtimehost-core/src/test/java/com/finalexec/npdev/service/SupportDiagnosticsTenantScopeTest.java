package com.finalexec.npdev.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.finalexec.config.ModelHolder;
import com.npdev.kernel.ExecutionContext;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

/** The support surfaces are open to a tenant ADMIN, so they show that tenant and never the database's password. */
class SupportDiagnosticsTenantScopeTest {

    private static final ExecutionContext ADMIN_OF_T1 = ExecutionContext.of("t1", "ana").withRoles(Set.of("ADMIN"));
    private static final ExecutionContext SUPERUSER =
            ExecutionContext.of("t1", "root").withRoles(Set.of("ADMIN", "SUPERUSER"));
    private static final String URL_WITH_PASSWORD =
            "jdbc:postgresql://db.internal:5432/app?user=app&password=s3cret";

    @Test
    void aTenantAdminSeesOnlyTheirOwnTenantsRecords() {
        SupportDiagnosticsService service = service(records(), mock(DataSource.class));

        assertEquals(List.of("exec-t1", "gov-t1"), references(service.issues(ADMIN_OF_T1), "issueReference"));
        assertEquals(List.of("exec-t1"), references(service.traces(ADMIN_OF_T1), "traceReference"));
        assertEquals(List.of("exec-t1", "recovery-t1"),
                references(service.blockedStates(ADMIN_OF_T1), "blockedStateReference"));
        Map<String, Object> diagnostics = service.diagnostics(ADMIN_OF_T1);
        assertEquals(2, diagnostics.get("issueCount"));
        assertEquals(1, diagnostics.get("traceCount"));
        assertEquals(2, diagnostics.get("blockedStateCount"));
    }

    @Test
    void aSuperUserSeesEveryTenant() {
        Map<String, Object> diagnostics = service(records(), mock(DataSource.class)).diagnostics(SUPERUSER);

        assertEquals(4, diagnostics.get("issueCount"));
        assertEquals(2, diagnostics.get("traceCount"));
        assertEquals(4, diagnostics.get("blockedStateCount"));
    }

    @Test
    void theDatabaseAddressIsForTheSuperUserAloneAndCarriesNoPassword() throws Exception {
        SupportDiagnosticsService service = service(records(), databaseAt(URL_WITH_PASSWORD));

        assertFalse(service.businessPersistenceEvidence(ADMIN_OF_T1).containsKey("jdbcUrl"));
        assertEquals("jdbc:postgresql://db.internal:5432/app",
                service.businessPersistenceEvidence(SUPERUSER).get("jdbcUrl"));
    }

    @Test
    void aFailureThatQuotesTheUrlIsNotRepeated() throws Exception {
        DataSource broken = mock(DataSource.class);
        when(broken.getConnection()).thenThrow(new SQLException("No suitable driver for " + URL_WITH_PASSWORD));
        SupportDiagnosticsService service = service(records(), broken);

        assertEquals(SQLException.class.getName(), service.businessPersistenceEvidence(ADMIN_OF_T1).get("error"));
        assertEquals(SQLException.class.getName(), service.businessPersistenceEvidence(SUPERUSER).get("error"));
    }

    @Test
    void everyShapeOfCredentialInAUrlIsCut() {
        assertEquals("jdbc:h2:file:./data/app",
                SupportDiagnosticsService.withoutCredentials("jdbc:h2:file:./data/app;USER=sa;PASSWORD=x"));
        assertEquals("jdbc:sqlserver://host:1433",
                SupportDiagnosticsService.withoutCredentials("jdbc:sqlserver://host:1433;user=sa;password={a?b}"));
        assertEquals("jdbc:db2://host:50000/db:",
                SupportDiagnosticsService.withoutCredentials("jdbc:db2://host:50000/db:password=x;user=y;"));
        assertEquals("", SupportDiagnosticsService.withoutCredentials("jdbc:mysql://app:pa?ss@host:3306/db"));
    }

    private static PublicationChainReferenceResolver records() {
        PublicationChainReferenceResolver resolver =
                mock(PublicationChainReferenceResolver.class, Mockito.CALLS_REAL_METHODS);
        doReturn(List.of(execution("exec-t1", "t1"), execution("exec-t2", "t2")))
                .when(resolver).readRecords(Path.of("runtime-data", "direct-executions"));
        doReturn(List.of(governance("gov-t1", "t1"), governance("gov-t2", "t2")))
                .when(resolver).readRecords(Path.of("runtime-data", "cross-tenant-governance"));
        doReturn(List.of(recovery("recovery-t1", "t1"), recovery("recovery-t2", "t2")))
                .when(resolver).readRecords(Path.of("runtime-data", "publication-failure-recovery"));
        return resolver;
    }

    private static Map<String, Object> execution(String reference, String tenant) {
        return Map.of("directExecutionReference", reference, "requesterTenantId", tenant,
                "flowName", "close-month", "executionResultStatus", "REJECTED");
    }

    private static Map<String, Object> governance(String reference, String tenant) {
        return Map.of("governanceReference", reference, "requestingTenantId", tenant,
                "governanceDecision", "CROSS_TENANT_REJECTED");
    }

    private static Map<String, Object> recovery(String reference, String tenant) {
        return Map.of("failureRecoveryReference", reference, "tenantId", tenant, "recoveryStatus", "OPEN");
    }

    private static DataSource databaseAt(String url) throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metaData = mock(DatabaseMetaData.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getURL()).thenReturn(url);
        return dataSource;
    }

    @SuppressWarnings("unchecked")
    private static SupportDiagnosticsService service(
            PublicationChainReferenceResolver resolver, DataSource dataSource) {
        ObjectProvider<DataSource> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(dataSource);
        return new SupportDiagnosticsService(resolver, provider, new ModelHolder());
    }

    @SuppressWarnings("unchecked")
    private static List<String> references(Map<String, Object> response, String key) {
        return ((List<Map<String, Object>>) response.get("items")).stream()
                .map(item -> String.valueOf(item.get(key)))
                .sorted()
                .toList();
    }
}
