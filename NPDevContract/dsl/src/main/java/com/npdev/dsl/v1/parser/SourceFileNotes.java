package com.npdev.dsl.v1.parser;

import com.fasterxml.jackson.databind.JsonNode;
import com.npdev.dsl.v1.validation.ValidationDiagnostic;
import com.npdev.dsl.v1.validation.ValidationSeverity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which file wrote the element that a validation error is about, when that file is not model.json.
 *
 * <p>An error found after the schema step names its element in words ("Concept Order field other: ..."), not by a path.
 * So a file is named only when nothing else can be meant: exactly one element of that kind has the name, another file
 * wrote it, and what the message speaks of is not inherited from a parent. In every other case the message stays as it
 * is: no file is better than a wrong one.
 */
final class SourceFileNotes {

    /** The kind, the name, what may follow the name, and the field or invariant that the message speaks of. */
    private static final Pattern SUBJECT = Pattern.compile(
            "^(Concept|Entity|Flow|Capability|Event|Query|Screen|Panel|Experience|Role) ([^\\s:]+(?:::[^\\s:]+)*)"
                    + "(?:$|:(?!:)| (field|invariant) ([^\\s:]+)| (?:fields|step|steps|dataSource|action|access|lifecycle"
                    + "|trigger|layout|declares|specializes|schedule|rollups|hook|hooks|has no|inputSchema|outputSchema"
                    + "|inbound|operation|operations|events|index|indexes|expose|defines hooks|contains duplicate"
                    + "|collaboration|cannot change)(?![A-Za-z0-9_]))");

    /** Words of a sentence about a kind ("Capability type should be ...") that only look like a name. */
    private static final Set<String> NOT_NAMES = Set.of("type", "step", "operation", "reference", "references", "names", "not");

    private static final Map<String, List<String>> SECTIONS = Map.of(
            "Concept", List.of("concepts"),
            "Entity", List.of("concepts"),
            "Flow", List.of("flows"),
            "Capability", List.of("capabilities"),
            "Event", List.of("events"),
            "Query", List.of("queries"),
            "Screen", List.of("screens"),
            // A screen with "panel" is compiled to a panel of the screen's name.
            "Panel", List.of("panels", "screens"),
            "Experience", List.of("experiences"),
            "Role", List.of("roles"));

    private final ResolvedModelSource source;

    SourceFileNotes(ResolvedModelSource source) {
        this.source = source;
    }

    /** The same diagnostics, each error about an element of another file now ending with that file. */
    List<ValidationDiagnostic> name(List<ValidationDiagnostic> diagnostics) {
        List<ValidationDiagnostic> named = new ArrayList<>(diagnostics.size());
        for (ValidationDiagnostic diagnostic : diagnostics) {
            String note = diagnostic.getSeverity() == ValidationSeverity.ERROR ? noteFor(diagnostic.getMessage()) : null;
            named.add(note == null ? diagnostic : diagnostic.withMessage(diagnostic.getMessage() + " (" + note + ")"));
        }
        return named;
    }

    private String noteFor(String message) {
        // A schema error already ends with its file (ModelSchemaValidationException.naming).
        if (message == null || message.contains(" (in ")) {
            return null;
        }
        Matcher subject = SUBJECT.matcher(message);
        if (!subject.find() || NOT_NAMES.contains(subject.group(2))) {
            return null;
        }
        String name = subject.group(2);
        JsonNode element = null;
        String path = null;
        int found = 0;
        for (String section : SECTIONS.get(subject.group(1))) {
            JsonNode list = source.resolvedRoot().path(section);
            for (int index = 0; index < list.size(); index++) {
                if (name.equals(list.get(index).path("name").asText(""))) {
                    element = list.get(index);
                    path = "$." + section + "[" + index + "]";
                    found++;
                }
            }
        }
        if (found != 1 || ("Event".equals(subject.group(1)) && isAConceptEvent(name))) {
            return null;
        }
        // With "specializes", what the message speaks of may come from the parent, which another file may have written.
        if (element.has("specializes") && !declares(element, subject.group(3), subject.group(4))) {
            return null;
        }
        return source.sourceNoteFor(path);
    }

    private boolean isAConceptEvent(String name) {
        for (JsonNode concept : source.resolvedRoot().path("concepts")) {
            for (JsonNode event : concept.path("events")) {
                if (name.equals(event.path("name").asText(""))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean declares(JsonNode element, String member, String name) {
        if (member == null) {
            return false;
        }
        for (JsonNode one : element.path("field".equals(member) ? "fields" : "invariants")) {
            if (name.equals(one.path("name").asText(""))) {
                return true;
            }
        }
        return false;
    }
}
