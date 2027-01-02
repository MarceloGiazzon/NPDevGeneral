package com.npdev.runtime.support;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.CapabilityResult;
import com.npdev.kernel.KernelRunner;
import com.npdev.kernel.events.EventEnvelope;
import com.npdev.kernel.ports.EventBus;
import com.npdev.kernel.ports.EventStore;
import com.npdev.kernel.storage.sql.H2Dialect;
import com.npdev.kernel.storage.sql.SqlDialects;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A waiting scheduled event is published with the payload its row holds, on H2 as a generated app creates the table
 * (the payload column is TEXT), also when a value in it is empty -- erasing a person's data writes such a null.
 */
class ScheduledEventEmptyValueTest {

    private JdbcDataSource dataSource;
    private final Events events = new Events();
    private GeneratedCrudRuntimeSupport runtimeSupport;

    @BeforeEach
    void setUp() throws Exception {
        SqlDialects.setActive(H2Dialect.INSTANCE);
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:scheduled_empty_value_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE npdev_scheduled_event (
                      id VARCHAR(191) NOT NULL, schedule_key VARCHAR(191) NOT NULL, orchestration_name TEXT NOT NULL,
                      action_index INTEGER NOT NULL, source_event_name VARCHAR(191) NOT NULL,
                      source_event_id VARCHAR(191), trigger_correlation_id TEXT, tenant_id TEXT,
                      event_name TEXT NOT NULL, due_at TIMESTAMP NOT NULL, payload TEXT NOT NULL,
                      status VARCHAR(191) NOT NULL DEFAULT 'PENDING', attempt_count INTEGER NOT NULL DEFAULT 0,
                      created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, processed_at TIMESTAMP,
                      PRIMARY KEY (id)
                    )
                    """);
        }
        KernelRunner kernelRunner = new KernelRunner(
                events,
                (entityName, payload) -> List.of(),
                flowName -> java.util.Optional.empty(),
                (call, state) -> CapabilityResult.success(null),
                events
        );
        runtimeSupport = new GeneratedCrudRuntimeSupport(
                () -> new CompiledModel("scheduled-empty", "1.0.0", "v1", Map.<String, CompiledConcept>of()),
                kernelRunner, null, null, null, dataSource);
    }

    @AfterEach
    void resetDialect() {
        SqlDialects.resetActiveForTesting();
    }

    @Test
    void theDrainPublishesThePayloadTheRowHolds() throws Exception {
        dueRow("corr-plain", "{\"appointmentId\":\"apt-1\"}");

        assertEquals(1, runtimeSupport.processDueScheduledEvents(Boolean.FALSE, 10).get("processed"));

        assertEquals("apt-1", published("corr-plain").payload().get("appointmentId"));
    }

    @Test
    void anEmptyValueDoesNotCostTheEventItsPayload() throws Exception {
        dueRow("corr-blanked", "{\"appointmentId\":\"apt-2\",\"note\":null}");

        assertEquals(1, runtimeSupport.processDueScheduledEvents(Boolean.FALSE, 10).get("processed"));

        assertEquals("apt-2", published("corr-blanked").payload().get("appointmentId"));
    }

    /** An event published at once, not scheduled, carries the row's values too. */
    @Test
    void anEventPublishedAtOnceKeepsItsPayloadWhenAValueIsEmpty() {
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("appointmentId", "apt-3");
        payload.put("note", null);

        runtimeSupport.publishRuntimeEvent("AppointmentChanged", payload, Map.of());

        assertEquals("apt-3", events.readByEventName("AppointmentChanged").get(0).payload().get("appointmentId"));
    }

    private EventEnvelope published(String correlationId) {
        return events.readByCorrelation(correlationId).stream()
                .filter(event -> "ReminderDue".equals(event.eventName()))
                .findFirst()
                .orElseThrow();
    }

    private void dueRow(String correlationId, String payloadJson) throws Exception {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("INSERT INTO npdev_scheduled_event ("
                     + "id, schedule_key, orchestration_name, action_index, source_event_name, source_event_id,"
                     + " trigger_correlation_id, event_name, due_at, payload, created_at, updated_at) VALUES (?, ?,"
                     + " 'Remind', 0, 'flow:Remind', 'execution-1', ?, 'ReminderDue', ?, ?, ?, ?)")) {
            Timestamp past = Timestamp.from(Instant.now().minusSeconds(60));
            statement.setString(1, UUID.randomUUID().toString());
            statement.setString(2, "key-" + correlationId);
            statement.setString(3, correlationId);
            statement.setTimestamp(4, past);
            statement.setString(5, payloadJson);
            statement.setTimestamp(6, past);
            statement.setTimestamp(7, past);
            statement.executeUpdate();
        }
    }

    private static final class Events implements EventBus, EventStore {
        private final CopyOnWriteArrayList<EventEnvelope> appended = new CopyOnWriteArrayList<>();

        @Override
        public void publish(EventEnvelope event) {
        }

        @Override
        public void append(EventEnvelope event) {
            appended.add(event);
        }

        @Override
        public List<EventEnvelope> readByCorrelation(String correlationId) {
            return appended.stream().filter(event -> correlationId.equals(event.correlationId())).toList();
        }

        @Override
        public List<EventEnvelope> readByEventName(String eventName) {
            return appended.stream().filter(event -> eventName.equals(event.eventName())).toList();
        }
    }
}
