package com.finalexec.privacy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Takes one person's values out of stored text and JSON.
 *
 * <p>A stored value that IS one of them gets the replacement its column got. A value of six
 * characters or more found inside other text becomes {@code [removed]}. Short values, dates and
 * choices are too common to hunt for in free text: they are cleared only inside a JSON object that
 * carries the id of a record being anonymised, under the field's own name.</p>
 */
final class Scrubber {

    static final String REMOVED = "[removed]";
    private static final int FRAGMENT_LENGTH = 6;
    /** Child objects that describe the same record as the object holding its id. */
    private static final Set<String> SAME_RECORD_KEYS =
            Set.of("data", "fields", "values", "record", "payload", "before", "after");

    private final ObjectMapper json;
    private final Map<String, String> wholeValues = new LinkedHashMap<>();
    private final Set<String> fragments = new LinkedHashSet<>();
    private final Map<String, Map<String, String>> fieldsByRecordId = new LinkedHashMap<>();
    private List<Pattern> patterns;

    Scrubber(ObjectMapper json) {
        this.json = json;
    }

    /** One of the person's values. {@code replacement} is what its own column gets; null clears it. */
    void value(String value, String replacement) {
        if (value == null || value.isBlank() || value.equals(replacement)) {
            return;
        }
        wholeValues.putIfAbsent(value, replacement);
        if (value.trim().length() >= FRAGMENT_LENGTH) {
            fragments.add(value);
            patterns = null;
        }
    }

    /** The personal fields of one reached record, each with what its column gets. */
    void record(String recordId, Map<String, String> replacementsByField) {
        if (recordId == null || recordId.isBlank()) {
            return;
        }
        Map<String, String> fields = fieldsByRecordId.computeIfAbsent(recordId, ignored -> new LinkedHashMap<>());
        replacementsByField.forEach((field, replacement) -> fields.put(field.toLowerCase(Locale.ROOT), replacement));
    }

    Set<String> recordIds() {
        return fieldsByRecordId.keySet();
    }

    /**
     * Learns the older values a stored log still shows: taken from JSON objects that ARE a reached
     * record (its id under {@code id}), never from objects that only point at one.
     */
    void harvest(String stored) {
        JsonNode parsed = parse(stored);
        if (parsed != null) {
            harvest(parsed);
        }
    }

    /** Dates, choices and markers are too common, or not the person's, to hunt for in free text. */
    static boolean worthHunting(String value) {
        return value != null && !value.equals("null") && !value.startsWith("removed-")
                && !value.matches("\\d{4}-\\d{2}-\\d{2}.*") && !value.matches("[A-Z0-9_]+");
    }

    private void harvest(JsonNode node) {
        if (node instanceof ObjectNode object) {
            Map<String, String> own = null;
            for (String idKey : List.of("id", "__id", "recordId")) {
                JsonNode id = object.get(idKey);
                if (id != null && id.isTextual() && fieldsByRecordId.containsKey(id.asText())) {
                    own = fieldsByRecordId.get(id.asText());
                }
            }
            for (Iterator<Map.Entry<String, JsonNode>> it = object.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> entry = it.next();
                String key = entry.getKey().toLowerCase(Locale.ROOT);
                if (own != null && own.containsKey(key) && entry.getValue().isTextual()) {
                    if (worthHunting(entry.getValue().asText())) {
                        value(entry.getValue().asText(), own.get(key));
                    }
                } else {
                    harvest(entry.getValue());
                }
            }
        } else if (node.isArray()) {
            node.forEach(this::harvest);
        } else if (node.isTextual()) {
            harvest(node.asText());
        }
    }

    /** Whether stored text points at a reached record or still holds one of the person's longer values. */
    boolean mentions(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (String id : fieldsByRecordId.keySet()) {
            if (text.contains(id)) {
                return true;
            }
        }
        return holdsValue(text);
    }

    /** Whether text still holds one of the person's longer values. */
    boolean holdsValue(String text) {
        return text != null && patterns().stream().anyMatch(pattern -> pattern.matcher(text).find());
    }

    /** Stored text with the values taken out; the same instance when nothing changed. */
    String text(String value) {
        if (value == null || value.isBlank()) {
            return value;
        }
        if (wholeValues.containsKey(value)) {
            String replacement = wholeValues.get(value);
            return replacement == null ? REMOVED : replacement;
        }
        JsonNode parsed = parse(value);
        if (parsed != null) {
            JsonNode scrubbed = node(parsed.deepCopy(), Map.of());
            return scrubbed.equals(parsed) ? value : write(scrubbed);
        }
        String out = value;
        for (Pattern pattern : patterns()) {
            out = pattern.matcher(out).replaceAll(Matcher.quoteReplacement(REMOVED));
        }
        return out.equals(value) ? value : out;
    }

    JsonNode parse(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (!(trimmed.startsWith("{") && trimmed.endsWith("}")) && !(trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            return null;
        }
        try {
            return json.readTree(trimmed);
        } catch (JsonProcessingException notJson) {
            return null;
        }
    }

    String write(JsonNode node) {
        try {
            return json.writeValueAsString(node);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("could not write scrubbed JSON", exception);
        }
    }

    private JsonNode node(JsonNode node, Map<String, String> inherited) {
        if (node instanceof ObjectNode object) {
            Map<String, String> personal = new LinkedHashMap<>(inherited);
            for (JsonNode child : object) {
                if (child.isTextual()) {
                    Map<String, String> fields = fieldsByRecordId.get(child.asText());
                    if (fields != null) {
                        personal.putAll(fields);
                    }
                }
            }
            List<String> names = new ArrayList<>();
            for (Iterator<String> it = object.fieldNames(); it.hasNext(); ) {
                names.add(it.next());
            }
            for (String name : names) {
                JsonNode child = object.get(name);
                String key = name.toLowerCase(Locale.ROOT);
                if (personal.containsKey(key) && !child.isNull()) {
                    String replacement = personal.get(key);
                    if (replacement == null) {
                        object.putNull(name);
                    } else {
                        object.put(name, replacement);
                    }
                    continue;
                }
                object.set(name, node(child, SAME_RECORD_KEYS.contains(key) ? personal : Map.of()));
            }
            return object;
        }
        if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                array.set(i, node(array.get(i), inherited));
            }
            return array;
        }
        if (node.isTextual()) {
            String scrubbed = text(node.asText());
            return scrubbed.equals(node.asText()) ? node : json.getNodeFactory().textNode(scrubbed);
        }
        return node;
    }

    private List<Pattern> patterns() {
        if (patterns == null) {
            patterns = fragments.stream()
                    .sorted(Comparator.comparingInt(String::length).reversed())
                    // an e-mail address is the same address in any case
                    .map(value -> Pattern.compile(Pattern.quote(value),
                            value.contains("@") ? Pattern.CASE_INSENSITIVE : 0))
                    .toList();
        }
        return patterns;
    }
}
