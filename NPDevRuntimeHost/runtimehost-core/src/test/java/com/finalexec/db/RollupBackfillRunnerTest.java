package com.finalexec.db;

import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.ports.ConceptStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import javax.sql.DataSource;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Which tenants get their rollups recomputed at boot, with no tenant registry to say so (in-memory storage). */
class RollupBackfillRunnerTest {

    @AfterEach
    void signInAgain() {
        ExecutionContext.useNoSignInTenant(null);
    }

    // Nobody registers the one tenant of an app without sign-in (registration follows identity users), and its
    // rows are all under it.
    @Test
    void anAppWithoutSignInHasItsHomeTenantRecomputed() {
        ExecutionContext.useNoSignInTenant("mosaic");

        RollupConceptStoreDecorator rollups = run();

        verify(rollups).backfill("mosaic");
        verify(rollups).backfill("default");
        verify(rollups, times(2)).backfill(anyString());
    }

    @Test
    void withSignInOnlyTheDefaultAndRegisteredTenantsAre() {
        RollupConceptStoreDecorator rollups = run();

        verify(rollups).backfill("default");
        verify(rollups, times(1)).backfill(anyString());
    }

    @SuppressWarnings("unchecked")
    private static RollupConceptStoreDecorator run() {
        RollupConceptStoreDecorator rollups = mock(RollupConceptStoreDecorator.class);
        ObjectProvider<ConceptStore> store = mock(ObjectProvider.class);
        when(store.getIfAvailable()).thenReturn(rollups);
        ObjectProvider<DataSource> noDatabase = mock(ObjectProvider.class);
        new RollupBackfillRunner(store, noDatabase).run(null);
        return rollups;
    }
}
