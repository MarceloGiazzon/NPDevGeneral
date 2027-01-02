package com.npdev.adapters.eventstore.jdbc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.kernel.events.EventEnvelope;
import com.npdev.kernel.storage.sql.H2Dialect;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Erasing a person's data blanks a value inside a stored event by writing a JSON null. The event, and every other
 * event read in the same list, must still be readable.
 */
class JdbcEventStoreEmptyValueTest {

    private JdbcDataSource dataSource;
    private JdbcEventStore store;

    @BeforeEach
    void setUp() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:event_empty_value_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1");
        execute("""
                CREATE TABLE npdev_event_store (
                    event_id VARCHAR(191) PRIMARY KEY, event_name TEXT NOT NULL, correlation_id TEXT NOT NULL,
                    causation_id TEXT NOT NULL, flow_name TEXT NOT NULL, step_index INTEGER NOT NULL,
                    timestamp_ms BIGINT NOT NULL, payload_json TEXT NOT NULL, metadata_json TEXT NOT NULL,
                    tenant_id TEXT, actor_id TEXT
                )
                """);
        store = new JdbcEventStore(dataSource, new ObjectMapper(), H2Dialect.INSTANCE);
    }

    @Test
    void aStoredEventWithABlankedValueIsReadWithTheOthers() throws SQLException {
        store.append(event("evt-1", 1000L, Map.of("id", "r-1", "email", "ana@example.test")));
        store.append(event("evt-2", 2000L, Map.of("id", "r-2")));
        execute("UPDATE npdev_event_store SET payload_json = '{\"id\":\"r-1\",\"email\":null}',"
                + " metadata_json = '{\"source\":null}' WHERE event_id = 'evt-1'");

        List<EventEnvelope> events = store.readByCorrelation("corr-1", "tenant-a");

        assertEquals(2, events.size());
        assertEquals("r-1", events.get(0).payload().get("id"));
        assertFalse(events.get(0).payload().containsKey("email"), "an event payload holds no empty value");
        assertEquals("r-2", store.findFirst("RecordSaved", "corr-1", "tenant-a")
                .map(first -> store.findByEventId("tenant-a", "evt-2").orElseThrow().payload().get("id"))
                .orElse(null));
    }

    /** Values a publisher put under {@code _meta} may be empty too; appending must not refuse the event. */
    @Test
    void anEventWhoseMetadataHoldsAnEmptyValueIsAppended() {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("source", null);
        store.append(event("evt-3", 3000L, Map.of("id", "r-3", "_meta", meta)));

        assertEquals("r-3", store.findByEventId("tenant-a", "evt-3").orElseThrow().payload().get("id"));
    }

    private static EventEnvelope event(String eventId, long at, Map<String, Object> payload) {
        return new EventEnvelope(
                eventId, "RecordSaved", at, payload, "corr-1", "cause-1", "SaveRecord", 0, "tenant-a", "actor-a");
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
