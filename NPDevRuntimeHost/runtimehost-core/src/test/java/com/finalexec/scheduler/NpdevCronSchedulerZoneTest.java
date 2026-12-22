package com.finalexec.scheduler;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CronSchedules;
import com.npdev.dsl.v1.compiler.ModelCompiler;
import com.npdev.dsl.v1.parser.JsonModelParser;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.support.CronExpression;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * S-3: a schedule cron is wall-clock time in the app's declared zone ({@code admin.timeZone}), and in UTC when the
 * model declares none -- never in the server's own default zone.
 */
class NpdevCronSchedulerZoneTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant AFTER = Instant.parse("2026-12-22T01:30:00Z");

    @Test
    void nineOClockIsNineOClockInTheDeclaredZone() throws Exception {
        assertEquals(Instant.parse("2026-12-22T12:00:00Z"),
                nextFire(", \"experiences\": [ { \"name\": \"admin\", \"admin\": { \"timeZone\": \"America/Sao_Paulo\" } } ]"));
    }

    @Test
    void withoutADeclaredZoneNineOClockIsUtc() throws Exception {
        assertEquals(Instant.parse("2026-12-22T09:00:00Z"), nextFire(""));
    }

    private static Instant nextFire(String experiences) throws Exception {
        CompiledModel model = new ModelCompiler().compile(new JsonModelParser().parse(MAPPER.readTree("""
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
              %s
            }
            """.formatted(experiences))));
        String cron = CronSchedules.normalize(model.getFlows().get(0).getSchedule().getCron());
        return NpdevCronSchedulerService.nextFire(CronExpression.parse(cron), AFTER, model.getSettings().zoneId());
    }
}
