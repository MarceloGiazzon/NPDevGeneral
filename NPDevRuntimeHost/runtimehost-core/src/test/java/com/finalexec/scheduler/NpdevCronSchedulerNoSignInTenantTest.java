package com.finalexec.scheduler;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import com.npdev.kernel.ExecutionContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A schedule with no tenantScope runs where the app's records are: the home tenant in an app without sign-in. */
class NpdevCronSchedulerNoSignInTenantTest {

    @AfterEach
    void signInAgain() {
        ExecutionContext.useNoSignInTenant(null);
    }

    @Test
    void withoutSignInItIsTheHomeTenant() throws Exception {
        ExecutionContext.useNoSignInTenant("dev");

        assertEquals(List.of("dev"), registeredTenants());
    }

    @Test
    void withSignInItStaysTheDefaultSentinel() throws Exception {
        assertEquals(List.of("default"), registeredTenants());
    }

    private static List<String> registeredTenants() throws Exception {
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(new ObjectMapper().readTree("""
            {
              "dslVersion": "3.0.0", "namespace": "demo.tz", "version": "1.0",
              "concepts": [
                { "name": "Order", "fields": [ { "name": "id", "type": "uuid", "id": true, "required": true } ] }
              ],
              "flows": [
                { "name": "Morning", "concept": "Order",
                  "trigger": { "schedule": { "cron": "0 0 9 * * *" } },
                  "steps": [ { "name": "done", "type": "return", "value": "$input" } ] }
              ]
            }
            """)));
        ScheduleOutcomeTracker tracker = new ScheduleOutcomeTracker();
        NpdevCronSchedulerService service =
                new NpdevCronSchedulerService(model, null, tracker, 1, (DataSource) null);
        service.start();
        try {
            return tracker.all().stream().map(ScheduleOutcome::tenantId).toList();
        } finally {
            service.stop();
        }
    }
}
