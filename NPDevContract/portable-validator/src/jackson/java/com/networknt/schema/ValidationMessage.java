package com.networknt.schema;

import com.fasterxml.jackson.databind.JsonNode;

/** What {@code ValidationDiagnosticNormalizer} reads from one format error. */
public record ValidationMessage(String type, String instanceLocation, String property, JsonNode instanceNode, String message) {
    public String getType() {
        return type;
    }

    public String getCode() {
        return "";
    }

    public Object getInstanceLocation() {
        return instanceLocation;
    }

    public String getProperty() {
        return property;
    }

    public JsonNode getInstanceNode() {
        return instanceNode;
    }

    public String getMessage() {
        return message;
    }
}
