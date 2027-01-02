package com.npdev.adapters.webhook.inproc;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A record with a field nobody filled in can be posted; the empty field stays empty. */
class WebhookEmptyFieldTest {

    @Test
    void aPostWithAnEmptyFieldIsAccepted() {
        InProcWebhookCapabilityAdapter adapter = new InProcWebhookCapabilityAdapter();
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("expenseId", "exp-1");
        record.put("comment", null);

        Map<?, ?> response = (Map<?, ?>) adapter.post(record);

        assertEquals("accepted", response.get("status"));
        assertTrue(response.containsKey("comment"));
        assertNull(response.get("comment"));
        assertEquals(1, adapter.deliveries().size());
    }
}
