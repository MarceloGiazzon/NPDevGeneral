package com.npdev.dsl.v1.validation;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

public final class ModelSchemaValidationException extends IOException {
    private final String sourceLabel;
    private final List<ValidationDiagnostic> diagnostics;
    private final transient JsonNode resolvedRoot;
    private final Map<String, String> packIdByConceptName;

    public ModelSchemaValidationException(String sourceLabel, List<ValidationDiagnostic> diagnostics) {
        this(sourceLabel, diagnostics, null, Map.of());
    }

    /**
     * REG-367: the same refusal, plus the RESOLVED model JSON (packs already composed into {@code concepts[]}) that the
     * schema refused and the pack each pack-contributed concept came from. The schema stops the parse before any AST
     * exists, so this is the only thing a caller has to look at the rest of the model with.
     * It is never part of the message or of {@link #getDiagnostics()}: every other caller sees the refusal as before.
     */
    public ModelSchemaValidationException(String sourceLabel, List<ValidationDiagnostic> diagnostics,
                                          JsonNode resolvedRoot, Map<String, String> packIdByConceptName) {
        super(buildMessage(sourceLabel, diagnostics));
        this.sourceLabel = sourceLabel;
        this.diagnostics = List.copyOf(diagnostics);
        this.resolvedRoot = resolvedRoot;
        this.packIdByConceptName = packIdByConceptName == null ? Map.of() : Map.copyOf(packIdByConceptName);
    }

    /** The resolved model JSON the schema refused, when the parser had one (see the four-argument constructor). */
    public Optional<JsonNode> getResolvedRoot() {
        return Optional.ofNullable(resolvedRoot);
    }

    /** Concept name (as written in the resolved root) to the id of the pack that contributed it; empty for none. */
    public Map<String, String> getPackIdByConceptName() {
        return packIdByConceptName;
    }

    /** This refusal with the resolved model attached; the diagnostics and the message are unchanged. */
    public ModelSchemaValidationException withResolvedModel(JsonNode root, Map<String, String> packIds) {
        return new ModelSchemaValidationException(sourceLabel, diagnostics, root, packIds);
    }

    /**
     * REG-408: this refusal with the file named at the end of each message that {@code noteFor} knows one for, asked by the
     * diagnostic's {@code path}. Paths, codes and fixes stay as they are, and a diagnostic it answers null for (an error
     * of model.json itself) is left exactly as it was.
     */
    public ModelSchemaValidationException naming(Function<String, String> noteFor) {
        List<ValidationDiagnostic> named = diagnostics.stream()
                .map(diagnostic -> {
                    String note = noteFor.apply(diagnostic.getPath());
                    return note == null ? diagnostic : diagnostic.withMessage(diagnostic.getMessage() + " (" + note + ")");
                })
                .toList();
        return new ModelSchemaValidationException(sourceLabel, named, resolvedRoot, packIdByConceptName);
    }

    public String getSourceLabel() {
        return sourceLabel;
    }

    public List<ValidationDiagnostic> getDiagnostics() {
        return diagnostics;
    }

    public ValidationDiagnostic getFirstDiagnostic() {
        return diagnostics.isEmpty() ? null : diagnostics.get(0);
    }

    private static String buildMessage(String sourceLabel, List<ValidationDiagnostic> diagnostics) {
        StringBuilder builder = new StringBuilder();
        builder.append("Model schema validation failed for ")
                .append(sourceLabel)
                .append(":");
        for (ValidationDiagnostic diagnostic : diagnostics) {
            builder.append(System.lineSeparator())
                    .append(" - ")
                    .append(diagnostic.getPath() == null ? "$" : diagnostic.getPath())
                    .append(": ")
                    .append(diagnostic.getMessage());
            if (diagnostic.getSuggestedFix() != null) {
                builder.append(" Suggested fix: ").append(diagnostic.getSuggestedFix());
            }
        }
        return builder.toString();
    }
}
