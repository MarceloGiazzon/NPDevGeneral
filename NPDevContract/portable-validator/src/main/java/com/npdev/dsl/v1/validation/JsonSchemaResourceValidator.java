package com.npdev.dsl.v1.validation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.validator.portable.PortableSchema;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Stands in for the dsl class of the same name in the converted validator: same schemas, same messages, but checked by
 * {@link PortableSchema} because the networknt library cannot be converted. The parity check compares the two on every run.
 */
public final class JsonSchemaResourceValidator {
    private static final Map<String, PortableSchema> LOADED = new HashMap<>();

    private final PortableSchema schema;

    public JsonSchemaResourceValidator(String schemaResourcePath) {
        this.schema = loaded(schemaResourcePath);
    }

    private static PortableSchema loaded(String path) {
        return LOADED.computeIfAbsent(path, JsonSchemaResourceValidator::load);
    }

    private static PortableSchema load(String path) {
        try (InputStream stream = JsonSchemaResourceValidator.class.getResourceAsStream(path)) {
            return new PortableSchema(new ObjectMapper().readTree(stream), file -> loaded("/schema/" + file));
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to load schema resource: " + path, exception);
        }
    }

    public void validate(JsonNode root, String sourceLabel) throws IOException {
        ValidationResult result = validateWithDiagnostics(root, sourceLabel);
        if (result.hasErrors()) {
            throw new ModelSchemaValidationException(sourceLabel, result.getDiagnostics());
        }
    }

    public ValidationResult validateWithDiagnostics(JsonNode root, String sourceLabel) {
        List<ValidationDiagnostic> diagnostics = schema.validate(root).stream()
                .map(message -> ValidationDiagnosticNormalizer.structuralDiagnostic(message, sourceLabel))
                .sorted((left, right) -> String.CASE_INSENSITIVE_ORDER.compare(left.getMessage(), right.getMessage()))
                .toList();
        return ValidationResult.fromDiagnostics(diagnostics);
    }
}
