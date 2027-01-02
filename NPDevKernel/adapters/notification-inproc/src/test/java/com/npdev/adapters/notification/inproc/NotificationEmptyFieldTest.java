package com.npdev.adapters.notification.inproc;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A record with a field nobody filled in can be sent as the message; the empty field stays empty. */
class NotificationEmptyFieldTest {

    private static Map<String, Object> record() {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("email", "user@example.com");
        record.put("nickname", null);
        return record;
    }

    @Test
    void aNotificationWithAnEmptyFieldIsSent() {
        InProcNotificationCapabilityAdapter adapter = new InProcNotificationCapabilityAdapter();

        Map<?, ?> message = (Map<?, ?>) adapter.send(record());

        assertEquals("user@example.com", message.get("email"));
        assertTrue(message.containsKey("nickname"));
        assertNull(message.get("nickname"));
        assertEquals(1, adapter.deliveries().size());
    }

    @Test
    void aWarningNotificationWithAnEmptyFieldIsSent() {
        InProcWarningNotificationCapabilityAdapter adapter = new InProcWarningNotificationCapabilityAdapter();

        Map<?, ?> message = (Map<?, ?>) adapter.send(record());

        assertEquals("user@example.com", message.get("email"));
        assertTrue(message.containsKey("nickname"));
        assertEquals(1, adapter.deliveries().size());
    }
}
