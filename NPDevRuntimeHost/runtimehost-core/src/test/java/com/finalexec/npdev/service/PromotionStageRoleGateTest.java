package com.finalexec.npdev.service;

import com.npdev.kernel.ExecutionContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The promotion ladder is the app's own release record, shared by every tenant. Only an administrator moves it, at
 * every stage: a signed-in person of any role could otherwise write "tested" and "evidence reviewed" into it.
 */
class PromotionStageRoleGateTest {

    private PromotionStateService service;

    @BeforeEach
    void setUp() {
        DataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:promotion-roles-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new JdbcTemplate(dataSource).execute("CREATE TABLE npdev_promotion_state ("
                + "event_id VARCHAR(64) NOT NULL, ts_ms BIGINT NOT NULL, stage VARCHAR(64) NOT NULL, "
                + "actor_id VARCHAR(120), roles VARCHAR(255), evidence VARCHAR(2000), "
                + "outcome VARCHAR(32) NOT NULL, reason_code VARCHAR(500), PRIMARY KEY (event_id))");
        @SuppressWarnings("unchecked")
        ObjectProvider<DataSource> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(dataSource);
        service = new PromotionStateService(provider);
    }

    private static ExecutionContext with(String role) {
        return ExecutionContext.of("dev", role.toLowerCase()).withRoles(Set.of(role));
    }

    @Test
    void aPersonWhoIsNotAnAdministratorDoesNotMoveAnEarlyStage() {
        for (String role : new String[] {"USER", "VIEWER", "MEMBER"}) {
            PromotionStateService.PromotionRejectedException refused = assertThrows(
                    PromotionStateService.PromotionRejectedException.class,
                    () -> service.advance(PromotionStateService.Stage.S1_DECLARED, "trust me", with(role)));
            assertTrue(refused.getMessage().startsWith("missing_role"), refused.getMessage());
        }
        assertEquals("S0_IDEA", service.currentState().get("currentStage"));
    }

    @Test
    void anAdministratorStillMovesTheStages() {
        service.advance(PromotionStateService.Stage.S1_DECLARED, null, with("ADMIN"));
        service.advance(PromotionStateService.Stage.S2_GENERATED, null, with("SUPERUSER"));
        assertEquals("S2_GENERATED", service.currentState().get("currentStage"));
    }
}
