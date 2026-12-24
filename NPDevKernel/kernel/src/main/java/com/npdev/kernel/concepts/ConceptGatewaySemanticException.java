package com.npdev.kernel.concepts;

import java.util.LinkedHashMap;
import java.util.Map;

public final class ConceptGatewaySemanticException extends RuntimeException {
    private final String code;
    private final String field;
    private final Map<String, String> rule = new LinkedHashMap<>();

    public ConceptGatewaySemanticException(String code, String message) {
        this(code, message, null);
    }

    /** {@code field}: the field (or comma-separated fields) the refusal is about, when there is one. */
    public ConceptGatewaySemanticException(String code, String message, String field) {
        super(message);
        this.code = code == null || code.isBlank() ? "CONCEPT_SEMANTIC_DENIED" : code.trim();
        this.field = field == null || field.isBlank() ? null : field.trim();
    }

    /** Also keeps the deciding rule's name and expression from the decision's details, for tools. */
    ConceptGatewaySemanticException(String code, String message, String field, Map<String, Object> details) {
        this(code, message, field);
        if (details != null) {
            keep("invariant", details.get("invariant"));
            keep("expression", details.get("expression") != null ? details.get("expression") : details.get("guard"));
        }
    }

    private void keep(String key, Object value) {
        if (value != null) {
            rule.put(key, String.valueOf(value));
        }
    }

    /** Keys {@code invariant} and {@code expression} when a rule made the refusal; the message is for the person. */
    public Map<String, String> rule() {
        return Map.copyOf(rule);
    }

    public String code() {
        return code;
    }

    /** Empty string when the refusal is not about a particular field. */
    public String field() {
        return field == null ? "" : field;
    }
}
