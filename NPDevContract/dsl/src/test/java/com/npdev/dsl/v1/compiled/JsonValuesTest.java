package com.npdev.dsl.v1.compiled;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class JsonValuesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void jacksonNodesBecomePlainJava() throws Exception {
        assertEquals(Map.of("a", 1), JsonValues.toPlain(MAPPER.readTree("{\"a\":1}")));
        assertNull(JsonValues.toPlain(MAPPER.readTree("null")));
        assertEquals("x", JsonValues.toPlain("x"));
    }

    @Test
    void onlyTextHoldingAContainerIsParsed() {
        assertEquals(List.of(1, 2), JsonValues.parseContainer(" [1,2] "));
        assertEquals(Map.of("a", "b"), JsonValues.parseContainer("{\"a\":\"b\"}"));
        assertEquals("{broken", JsonValues.parseContainer("{broken"));
        assertEquals("plain", JsonValues.parseContainer("plain"));
        assertEquals(List.of(1, 2), JsonValues.parseContainer("[1,2]".getBytes(StandardCharsets.UTF_8)));
        assertEquals(7, JsonValues.parseContainer(7));
    }
}
