package com.npdev.dsl.v1.compiled;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;

/**
 * Plain Java views of the JSON shapes a value can arrive in, so a rule written against
 * {@code Map}/{@code List} also judges a Jackson node or a JSON column held as text. For modules that
 * do not depend on Jackson themselves (the kernel). Used to judge a value, never to rewrite it.
 */
public final class JsonValues {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private JsonValues() {
    }

    /** A Jackson node as Map / List / String / Number / Boolean / null; anything else unchanged. */
    public static Object toPlain(Object value) {
        if (value instanceof JsonNode node) {
            return node.isNull() || node.isMissingNode() ? null : MAPPER.convertValue(node, Object.class);
        }
        return value;
    }

    /**
     * Text holding a JSON object or array, parsed; anything else, unparseable text included, unchanged.
     * UTF-8 bytes count as text: H2 hands a JSON column back that way.
     */
    public static Object parseContainer(Object value) {
        Object text = value instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : value;
        if (text instanceof CharSequence) {
            String candidate = text.toString().trim();
            if (candidate.startsWith("{") || candidate.startsWith("[")) {
                try {
                    return MAPPER.readValue(candidate, Object.class);
                } catch (JsonProcessingException invalid) {
                    return value;
                }
            }
        }
        return value;
    }
}
