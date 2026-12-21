package com.finalexec.dataimport;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DATA-IMPORT: one declared import recipe ({@code dataImports[]} in the model, {@code $defs/dataImport}
 * in model.schema.json), read from the compiled model's opaque JSON. Compile-time checks
 * ({@code ImportValidation}) already refused an unknown concept/field, an unparseable expression and an
 * inconsistent key/mode, so this class only applies defaults.
 */
public record DataImportDefinition(
        String name,
        String label,
        String description,
        String concept,
        Source source,
        Map<String, String> fields,
        String where,
        List<String> key,
        Mode mode,
        List<String> updateFields,
        Map<String, String> referenceLookups,
        String runField,
        int batchSize,
        Map<String, String> provenance
) {
    public static final int DEFAULT_BATCH_SIZE = 500;

    public enum Mode { INSERT, UPSERT, UPDATE }

    public enum Format { CSV, TSV, JSONL }

    /** The input file's shape. {@code columns} empty means "take them from the header". */
    public record Source(Format format, char delimiter, boolean header, List<String> columns, String encoding,
                         int skipLines, String url) {
        public Source {
            columns = columns == null ? List.of() : List.copyOf(columns);
        }
    }

    public DataImportDefinition {
        fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
        key = List.copyOf(key);
        updateFields = List.copyOf(updateFields);
        referenceLookups = Collections.unmodifiableMap(new LinkedHashMap<>(referenceLookups));
        provenance = Collections.unmodifiableMap(new LinkedHashMap<>(provenance));
    }

    /** The fields an update writes: the declared updateFields, else every mapped field. */
    public List<String> effectiveUpdateFields() {
        return updateFields.isEmpty() ? new ArrayList<>(fields.keySet()) : updateFields;
    }

    public static DataImportDefinition from(JsonNode node) {
        JsonNode sourceNode = node.path("source");
        Format format = Format.valueOf(sourceNode.path("format").asText("csv").toUpperCase(java.util.Locale.ROOT));
        String delimiterText = sourceNode.path("delimiter").asText(format == Format.TSV ? "\t" : ",");
        Source source = new Source(
                format,
                format == Format.TSV ? '\t' : (delimiterText.isEmpty() ? ',' : delimiterText.charAt(0)),
                !sourceNode.has("header") || sourceNode.path("header").asBoolean(true),
                texts(sourceNode.path("columns")),
                sourceNode.path("encoding").asText("UTF-8"),
                Math.max(0, sourceNode.path("skipLines").asInt(0)),
                textOrNull(sourceNode, "url"));
        Map<String, String> fields = new LinkedHashMap<>();
        node.path("fields").fields().forEachRemaining(e -> fields.put(e.getKey(), e.getValue().asText()));
        Map<String, String> references = new LinkedHashMap<>();
        node.path("references").fields().forEachRemaining(e -> references.put(e.getKey(), e.getValue().path("by").asText()));
        Map<String, String> provenance = new LinkedHashMap<>();
        node.path("provenance").fields().forEachRemaining(e -> provenance.put(e.getKey(), e.getValue().asText()));
        List<String> key = texts(node.path("key"));
        String modeText = textOrNull(node, "mode");
        Mode mode = modeText != null ? Mode.valueOf(modeText.toUpperCase(java.util.Locale.ROOT))
                : (key.isEmpty() ? Mode.INSERT : Mode.UPSERT);
        String name = node.path("name").asText();
        int batch = node.path("batchSize").asInt(DEFAULT_BATCH_SIZE);
        return new DataImportDefinition(
                name,
                textOrNull(node, "label") != null ? node.path("label").asText() : name,
                textOrNull(node, "description"),
                node.path("concept").asText(),
                source,
                fields,
                textOrNull(node, "where"),
                key,
                mode,
                texts(node.path("updateFields")),
                references,
                textOrNull(node, "runField"),
                batch <= 0 ? DEFAULT_BATCH_SIZE : Math.min(batch, 5000),
                provenance);
    }

    private static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        if (array != null && array.isArray()) {
            array.forEach(item -> out.add(item.asText()));
        }
        return out;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }
}
