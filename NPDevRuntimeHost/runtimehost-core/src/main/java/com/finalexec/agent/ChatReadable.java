package com.finalexec.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.npdev.dsl.v1.compiled.CompiledAggregate;
import com.npdev.dsl.v1.compiled.CompiledAggregateCollection;
import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledEnumOption;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.dsl.v1.compiled.CompiledPresentationMetadata;
import com.npdev.dsl.v1.compiled.CompiledSchema;
import com.npdev.dsl.v1.compiled.ReferenceLabelSpec;
import com.npdev.dsl.v1.compiled.SqlIdentifierSupport;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a chat user reads instead of the raw tool call: field labels, the NAME of a referenced record (looked up
 * through the app's own API as that user), enum labels, dates and numbers in their language. Never an internal
 * field name, a UUID or JSON. One instance per reply.
 *
 * <p>The whole tool call is what gets written, so whatever a confirmation leaves off the screen (rows or lines
 * beyond the cap, values cut short, sensitive fields) is counted and said before "Confirm?", and no value can
 * start a line of its own.</p>
 */
final class ChatReadable {

    private static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern CODE_ONLY = Pattern.compile("^[A-Z0-9_.:-]+$");
    private static final Pattern LINE_BREAKS = Pattern.compile("\\R+");
    private static final int MAX_ROWS = 10;
    private static final int MAX_LINES = 40;
    private static final int MAX_VALUE = 200;

    private final CompiledModel model;
    private final ChatStrings strings;
    private final AgentApiExecutor executor;
    private final AgentApiExecutor.Credentials credentials;
    private final ObjectMapper mapper;
    private final Map<String, String> recordNames = new HashMap<>();
    // what the confirmation being built leaves off the screen
    private final List<Integer> rowLines = new ArrayList<>();
    private int hiddenRows;
    private int cutValues;
    private int hiddenSensitive;

    ChatReadable(CompiledModel model, ChatStrings strings, AgentApiExecutor executor,
            AgentApiExecutor.Credentials credentials, ObjectMapper mapper) {
        this.model = model;
        this.strings = strings;
        this.executor = executor;
        this.credentials = credentials;
        this.mapper = mapper;
    }

    // ------------------------------------------------------------------ the confirmation of a pending write

    /** "I am about to ...", one line per value, then "Confirm?". */
    String confirmation(AgentToolCatalog.AgentTool tool, Map<String, Object> args) {
        Map<String, Object> values = args == null ? Map.of() : args;
        List<String> lines = new ArrayList<>();
        String header = switch (tool.kind()) {
            case CONCEPT -> concept(tool, values, lines);
            case AGGREGATE -> aggregate(tool, values, lines);
            case FLOW -> flow(tool, values, lines);
            case TASKS -> task(values, lines);
            default -> strings.t("chat.confirm.other", "I am about to: {action}", "action", tool.title());
        };
        StringBuilder out = new StringBuilder(oneLine(header));
        for (int i = 0; i < lines.size() && i < MAX_LINES; i++) {
            out.append('\n').append(oneLine(lines.get(i)));
        }
        int cutLines = Math.max(0, lines.size() - MAX_LINES);
        if (cutLines > 0) {
            out.append('\n').append(strings.t("chat.value.moreRows", "... and {count} more", "count", cutLines));
            int cutRows = (int) rowLines.stream().filter(index -> index >= MAX_LINES).count();
            hiddenRows += cutRows;
            cutLines -= cutRows;
        }
        out.append(hiddenNotice(cutLines));
        return out.append('\n').append(strings.t("chat.confirm.question", "Confirm?")).toString();
    }

    /** The values of a record drafted from a photo, one line each, then what of it is not on screen. */
    String draftLines(CompiledConcept concept, Map<String, Object> draft, String imageField) {
        StringBuilder out = new StringBuilder();
        for (CompiledField field : concept.getFields()) {
            if (!draft.containsKey(field.getName()) || field.getName().equalsIgnoreCase(imageField)) {
                continue;
            }
            if (field.isSensitive()) {
                hiddenSensitive++;
            } else {
                out.append('\n').append(line(fieldLabel(field), value(field, draft.get(field.getName()))));
            }
        }
        return out.append(hiddenNotice(0)).toString();
    }

    /** What is written but not shown, and how much of it; empty when everything is on screen. */
    private String hiddenNotice(int otherLines) {
        List<String> parts = new ArrayList<>();
        if (hiddenRows > 0) {
            parts.add(strings.t("chat.hidden.rows", "rows: {count}", "count", hiddenRows));
        }
        if (otherLines > 0) {
            parts.add(strings.t("chat.hidden.lines", "other lines: {count}", "count", otherLines));
        }
        if (cutValues > 0) {
            parts.add(strings.t("chat.hidden.cutValues", "long or nested values cut short: {count}", "count", cutValues));
        }
        if (hiddenSensitive > 0) {
            parts.add(strings.t("chat.hidden.sensitive", "sensitive fields: {count}", "count", hiddenSensitive));
        }
        return parts.isEmpty() ? "" : "\n" + strings.t("chat.confirm.hidden",
                "Not everything is shown here ({what}). What is not shown will be written too.",
                "what", String.join(", ", parts));
    }

    private String concept(AgentToolCatalog.AgentTool tool, Map<String, Object> args, List<String> lines) {
        CompiledConcept concept = model.findConcept(tool.conceptName()).orElse(null);
        if (concept == null) {
            return strings.t("chat.confirm.other", "I am about to: {action}", "action", tool.title());
        }
        String what = conceptLabel(concept);
        if ("delete".equals(tool.operation())) {
            return strings.t("chat.confirm.delete", "I am about to delete the {what} \"{record}\".",
                    "what", what, "record", recordName(concept, args.get("id")));
        }
        for (Map.Entry<String, Object> entry : args.entrySet()) {
            // only what will really be sent: AgentApiExecutor drops everything outside the exposed fields
            CompiledField field = field(concept, entry.getKey());
            if (field != null && !field.isId() && tool.exposedFields().contains(entry.getKey())) {
                lines.add(line(fieldLabel(field), value(field, entry.getValue())));
            }
        }
        if ("update".equals(tool.operation())) {
            return strings.t("chat.confirm.update", "I am about to change the {what} \"{record}\":",
                    "what", what, "record", recordName(concept, args.get("id")));
        }
        return strings.t("chat.confirm.create", "I am about to create a new {what}:", "what", what);
    }

    private String aggregate(AgentToolCatalog.AgentTool tool, Map<String, Object> args, List<String> lines) {
        CompiledAggregate aggregate = model.getAggregates().stream()
                .filter(a -> a.name().equals(tool.route())).findFirst().orElse(null);
        CompiledConcept root = model.findConcept(tool.conceptName()).orElse(null);
        if (aggregate == null || root == null) {
            return strings.t("chat.confirm.other", "I am about to: {action}", "action", tool.title());
        }
        tree(root, args, aggregate.collections(), "", lines);
        hiddenSensitive += sensitiveIn(root, args, aggregate.collections());
        Object id = args.get("id");
        if (id != null && !String.valueOf(id).isBlank()) {
            return strings.t("chat.confirm.replace", "I am about to replace the {what} \"{record}\":",
                    "what", conceptLabel(root), "record", recordName(root, id));
        }
        return strings.t("chat.confirm.saveNew", "I am about to save a new {what}:", "what", conceptLabel(root));
    }

    private void tree(CompiledConcept concept, Map<?, ?> node, List<CompiledAggregateCollection> collections,
            String indent, List<String> lines) {
        for (Map.Entry<?, ?> entry : node.entrySet()) {
            CompiledField field = field(concept, String.valueOf(entry.getKey()));
            if (field != null && !field.isId() && !field.isSensitive() && !isCollection(collections, entry.getKey())) {
                lines.add(indent + line(fieldLabel(field), value(field, entry.getValue())));
            }
        }
        for (CompiledAggregateCollection collection : collections) {
            CompiledConcept child = model.findConcept(collection.concept()).orElse(null);
            if (child == null || !(node.get(collection.name()) instanceof List<?> rows)) {
                continue;
            }
            lines.add(indent + strings.t("chat.value.rows", "{what} ({count}):",
                    "what", conceptLabel(child), "count", rows.size()));
            for (int i = 0; i < rows.size() && i < MAX_ROWS; i++) {
                if (rows.get(i) instanceof Map<?, ?> row) {
                    List<String> own = new ArrayList<>();
                    for (Map.Entry<?, ?> entry : row.entrySet()) {
                        CompiledField field = field(child, String.valueOf(entry.getKey()));
                        if (field != null && !field.isId() && !field.isSensitive()
                                && !field.getName().equals(collection.childField())
                                && !isCollection(collection.collections(), entry.getKey())) {
                            own.add(fieldLabel(field) + ": " + value(field, entry.getValue()));
                        }
                    }
                    rowLines.add(lines.size());
                    lines.add(indent + "  " + (i + 1) + ". " + String.join("; ", own));
                    Map<Object, Object> nested = new java.util.LinkedHashMap<>(row);
                    nested.keySet().removeIf(key -> collection.collections().stream()
                            .noneMatch(c -> c.name().equals(String.valueOf(key))));
                    tree(child, nested, collection.collections(), indent + "     ", lines);
                }
            }
            if (rows.size() > MAX_ROWS) {
                lines.add(indent + "  " + moreRows(rows));
            }
        }
    }

    private static boolean isCollection(List<CompiledAggregateCollection> collections, Object key) {
        return collections.stream().anyMatch(c -> c.name().equals(String.valueOf(key)));
    }

    /** Counts the rows after the first {@link #MAX_ROWS}, and the rows inside those, as not shown. */
    private String moreRows(List<?> rows) {
        List<?> unseen = rows.subList(MAX_ROWS, rows.size());
        hiddenRows += unseen.size() + unseen.stream().mapToInt(ChatReadable::rowsInside).sum();
        return strings.t("chat.value.moreRows", "... and {count} more", "count", unseen.size());
    }

    /** The rows listed anywhere inside {@code value}. */
    private static int rowsInside(Object value) {
        int count = 0;
        if (value instanceof Map<?, ?> map) {
            for (Object child : map.values()) {
                count += rowsInside(child);
            }
        } else if (value instanceof List<?> list) {
            for (Object item : list) {
                count += (item instanceof Map<?, ?> ? 1 : 0) + rowsInside(item);
            }
        }
        return count;
    }

    /** The sensitive fields set on {@code node} or on any of its rows, shown or not: they are sent, never printed. */
    private int sensitiveIn(CompiledConcept concept, Map<?, ?> node, List<CompiledAggregateCollection> collections) {
        int count = 0;
        for (Object key : node.keySet()) {
            CompiledField field = field(concept, String.valueOf(key));
            if (field != null && field.isSensitive()) {
                count++;
            }
        }
        for (CompiledAggregateCollection collection : collections) {
            CompiledConcept child = model.findConcept(collection.concept()).orElse(null);
            if (child != null && node.get(collection.name()) instanceof List<?> rows) {
                for (Object row : rows) {
                    if (row instanceof Map<?, ?> map) {
                        count += sensitiveIn(child, map, collection.collections());
                    }
                }
            }
        }
        return count;
    }

    private String flow(AgentToolCatalog.AgentTool tool, Map<String, Object> args, List<String> lines) {
        CompiledSchema input = model.findFlow(tool.flowName()).map(f -> f.getInputSchema()).orElse(null);
        for (Map.Entry<String, Object> entry : args.entrySet()) {
            CompiledSchema schema = input == null || input.getProperties() == null ? null
                    : input.getProperties().get(entry.getKey());
            free(entry.getKey(), schema, entry.getValue(), "", lines);
        }
        return strings.t("chat.confirm.run", "I am about to run \"{what}\":", "what", humanize(tool.flowName()));
    }

    /** A value with no concept field behind it (flow input, task form): labelled from its own name. */
    private void free(String name, CompiledSchema schema, Object value, String indent, List<String> lines) {
        CompiledConcept referenced = conceptForIdName(name);
        String label = humanize(referenced != null ? name.substring(0, name.length() - 2) : name);
        if (value instanceof Map<?, ?> map) {
            lines.add(indent + label + ":");
            map.forEach((key, child) -> free(String.valueOf(key),
                    schema == null || schema.getProperties() == null ? null : schema.getProperties().get(String.valueOf(key)),
                    child, indent + "  ", lines));
            return;
        }
        if (value instanceof List<?> rows && rows.stream().anyMatch(r -> r instanceof Map<?, ?>)) {
            lines.add(indent + strings.t("chat.value.rows", "{what} ({count}):", "what", label, "count", rows.size()));
            for (int i = 0; i < rows.size() && i < MAX_ROWS; i++) {
                rowLines.add(lines.size());
                free(String.valueOf(i + 1), schema == null ? null : schema.getItems(), rows.get(i), indent + "  ", lines);
            }
            if (rows.size() > MAX_ROWS) {
                lines.add(indent + "  " + moreRows(rows));
            }
            return;
        }
        String text = referenced != null && value != null ? recordName(referenced, value) : plain(value);
        lines.add(indent + line(label, text));
    }

    private String task(Map<String, Object> args, List<String> lines) {
        Map<?, ?> detail = Map.of();
        Object executionId = args.get("executionId");
        if (executionId != null) {
            AgentApiExecutor.Outcome found = executor.getJson("/api/tasks/" + enc(executionId), credentials);
            if (found.ok() && readMap(found.body()) != null) {
                detail = readMap(found.body());
            }
        }
        String outcome = String.valueOf(args.get("outcome"));
        String outcomeLabel = entryLabel(detail.get("outcomes"), "value", outcome);
        if (args.get("values") instanceof Map<?, ?> values) {
            for (Map.Entry<?, ?> entry : values.entrySet()) {
                String name = String.valueOf(entry.getKey());
                String label = entryLabel(detail.get("fields"), "name", name);
                Object value = entry.getValue();
                if (value instanceof Map<?, ?> map && map.get("originalName") == null
                        || value instanceof List<?> list && list.stream().anyMatch(Map.class::isInstance)) {
                    free(name, null, value, "", lines); // nested content is written too, so it is listed
                } else {
                    lines.add(line(label.equals(name) ? humanize(name) : label, plain(value)));
                }
            }
        }
        Object title = detail.get("title");
        return strings.t("chat.confirm.answerTask", "I am about to answer the task \"{task}\" with \"{outcome}\":",
                "task", title == null ? "" : scrub(String.valueOf(title)),
                "outcome", outcomeLabel.equals(outcome) ? humanizeCode(outcome) : outcomeLabel);
    }

    /** The {@code label} of the list entry whose {@code key} equals {@code wanted}, else {@code wanted}. */
    private static String entryLabel(Object list, String key, String wanted) {
        if (list instanceof List<?> entries) {
            for (Object entry : entries) {
                if (entry instanceof Map<?, ?> map && wanted.equals(String.valueOf(map.get(key))) && map.get("label") != null) {
                    return String.valueOf(map.get("label"));
                }
            }
        }
        return wanted;
    }

    // ------------------------------------------------------------------ labels and values

    String conceptLabel(CompiledConcept concept) {
        String declared = label(concept.getUi());
        return declared != null ? declared : humanize(concept.getName());
    }

    String fieldLabel(CompiledField field) {
        String declared = label(field.getUi());
        return declared != null ? declared : humanize(field.getName());
    }

    /** The label of {@code name} on {@code concept}; a humanized name when the concept has no such field. */
    String fieldLabel(CompiledConcept concept, String name) {
        CompiledField field = field(concept, name);
        return field != null ? fieldLabel(field) : humanize(name);
    }

    private String label(CompiledPresentationMetadata ui) {
        if (ui == null) {
            return null;
        }
        if (ui.getLabelLocales() != null) {
            for (Map.Entry<String, String> entry : ui.getLabelLocales().entrySet()) {
                if (entry.getKey().toLowerCase(Locale.ROOT).startsWith(strings.language())) {
                    return entry.getValue();
                }
            }
        }
        return ui.getLabel() == null || ui.getLabel().isBlank() ? null : ui.getLabel();
    }

    private String line(String label, String value) {
        return "- " + oneLine(label) + ": " + oneLine(value);
    }

    /** Line breaks out of anything a person or an assistant wrote: the only new lines are the ones built here. */
    private static String oneLine(String text) {
        return LINE_BREAKS.matcher(text).replaceAll(" ");
    }

    /** One stored value of {@code field}, as a person reads it. */
    String value(CompiledField field, Object raw) {
        if (raw == null || String.valueOf(raw).isBlank()) {
            return strings.t("chat.value.empty", "(empty)");
        }
        String type = field.getDslType() == null ? "" : field.getDslType().toLowerCase(Locale.ROOT);
        CompiledConcept target = referenceTarget(field);
        if (target != null && !(raw instanceof List<?>)) {
            return referenceName(field, target, raw);
        }
        if (raw instanceof List<?> list) {
            return String.join(", ", list.stream().map(item -> value(field, item)).toList());
        }
        return switch (type) {
            case "enum" -> enumLabel(field, String.valueOf(raw));
            case "date" -> date(String.valueOf(raw));
            case "datetime" -> dateTime(String.valueOf(raw));
            case "decimal" -> number(String.valueOf(raw));
            default -> plain(raw);
        };
    }

    private String enumLabel(CompiledField field, String raw) {
        for (CompiledEnumOption option : field.getEnumOptions()) {
            if (option != null && raw.equals(option.getValue())) {
                if (option.getLabelLocales() != null) {
                    for (Map.Entry<String, String> entry : option.getLabelLocales().entrySet()) {
                        if (entry.getKey().toLowerCase(Locale.ROOT).startsWith(strings.language())) {
                            return entry.getValue();
                        }
                    }
                }
                if (option.getLabel() != null && !option.getLabel().isBlank() && !option.getLabel().equals(raw)) {
                    return option.getLabel();
                }
            }
        }
        return humanizeCode(raw);
    }

    private String date(String raw) {
        try {
            return LocalDate.parse(raw).format(DateTimeFormatter.ofPattern(
                    "pt".equals(strings.language()) ? "dd/MM/yyyy" : "MMM d, yyyy", strings.locale()));
        } catch (DateTimeParseException notADate) {
            return plain(raw);
        }
    }

    private String dateTime(String raw) {
        DateTimeFormatter format = DateTimeFormatter.ofPattern(
                "pt".equals(strings.language()) ? "dd/MM/yyyy HH:mm" : "MMM d, yyyy HH:mm", strings.locale());
        try {
            return OffsetDateTime.parse(raw).atZoneSameInstant(strings.zone()).format(format);
        } catch (DateTimeParseException noOffset) {
            try {
                return Instant.parse(raw).atZone(strings.zone()).format(format);
            } catch (DateTimeParseException notAnInstant) {
                try {
                    return LocalDateTime.parse(raw).format(format);
                } catch (DateTimeParseException notADateTime) {
                    return plain(raw);
                }
            }
        }
    }

    private String number(String raw) {
        try {
            NumberFormat format = NumberFormat.getNumberInstance(strings.locale());
            format.setMaximumFractionDigits(10);
            return format.format(new BigDecimal(raw.trim()));
        } catch (NumberFormatException notANumber) {
            return plain(raw);
        }
    }

    /** A value of no particular field type: yes/no, a record id hidden, long text cut, never JSON. */
    private String plain(Object raw) {
        if (raw == null || String.valueOf(raw).isBlank()) {
            return strings.t("chat.value.empty", "(empty)");
        }
        if (raw instanceof Boolean flag) {
            return flag ? strings.t("chat.value.yes", "Yes") : strings.t("chat.value.no", "No");
        }
        if (raw instanceof List<?> list) {
            return String.join(", ", list.stream().map(this::plain).toList());
        }
        if (raw instanceof Map<?, ?> map) {
            Object name = map.get("originalName");
            if (name != null) {
                return String.valueOf(name);
            }
            cutValues++;
            return strings.t("chat.value.record", "(a record)");
        }
        String text = scrub(String.valueOf(raw));
        if (text.length() <= MAX_VALUE) {
            return text;
        }
        cutValues++;
        return text.substring(0, MAX_VALUE) + "...";
    }

    /** Every UUID in a text replaced by "(a record)". */
    String scrub(String text) {
        return UUID_TEXT.matcher(text).replaceAll(
                Matcher.quoteReplacement(strings.t("chat.value.record", "(a record)")));
    }

    // ------------------------------------------------------------------ records

    private CompiledConcept referenceTarget(CompiledField field) {
        Map<String, CompiledConcept> byName = ReferenceLabelSpec.persistedConceptsByName(model);
        String target = ReferenceLabelSpec.referenceTarget(field, byName);
        return target == null ? null : byName.get(target);
    }

    /** {@code customerId} in a flow input is taken to mean the concept Customer, when there is exactly that one. */
    private CompiledConcept conceptForIdName(String name) {
        if (name.length() <= 2 || !name.endsWith("Id")) {
            return null;
        }
        String wanted = name.substring(0, name.length() - 2);
        return ReferenceLabelSpec.persistedConceptsByName(model).values().stream()
                .filter(c -> c.getName().substring(c.getName().lastIndexOf(':') + 1).equalsIgnoreCase(wanted))
                .findFirst().orElse(null);
    }

    private String referenceName(CompiledField field, CompiledConcept target, Object stored) {
        String anchor = ReferenceLabelSpec.anchorField(field, target);
        String key = target.getName() + "|" + anchor + "|" + stored;
        return recordNames.computeIfAbsent(key, ignored -> {
            Map<?, ?> row = anchor.equals(ReferenceLabelSpec.idField(target).getName())
                    ? read(target, stored).orElse(null)
                    : readBy(target, anchor, stored).orElse(null);
            if (row == null) {
                return strings.t("chat.value.unreadableRecord", "(a {what} I cannot read)", "what", conceptLabel(target));
            }
            String template = ReferenceLabelSpec.declaredDisplayTemplate(field);
            if (template != null) {
                String filled = fill(template, row).trim();
                if (!filled.isEmpty()) {
                    return scrub(filled);
                }
            }
            return displayName(target, ReferenceLabelSpec.displayField(field, target), row);
        });
    }

    /** The record an update or delete is about, by its name. */
    String recordName(CompiledConcept concept, Object id) {
        if (id == null || String.valueOf(id).isBlank()) {
            return strings.t("chat.value.thisRecord", "(this {what})", "what", conceptLabel(concept));
        }
        return recordNames.computeIfAbsent(concept.getName() + "|id|" + id, ignored -> read(concept, id)
                .map(row -> displayName(concept, ReferenceLabelSpec.inferDisplayField(concept), row))
                .orElseGet(() -> strings.t("chat.value.unreadableRecord", "(a {what} I cannot read)",
                        "what", conceptLabel(concept))));
    }

    private String displayName(CompiledConcept concept, String displayField, Map<?, ?> row) {
        CompiledField field = field(concept, displayField);
        Object value = field == null || field.isId() || field.isSensitive() ? null : row.get(field.getName());
        if (value == null || String.valueOf(value).isBlank()) {
            return strings.t("chat.value.thisRecord", "(this {what})", "what", conceptLabel(concept));
        }
        int before = cutValues;
        String name = plain(value);
        cutValues = before; // the name of a record is a label here, not something being written
        return name;
    }

    private static String fill(String template, Map<?, ?> row) {
        Matcher matcher = Pattern.compile("\\{\\{?\\s*([A-Za-z0-9_]+)\\s*\\}\\}?").matcher(template);
        return matcher.replaceAll(match -> {
            Object value = row.get(match.group(1));
            return Matcher.quoteReplacement(value == null ? "" : String.valueOf(value));
        });
    }

    private Optional<Map<?, ?>> read(CompiledConcept concept, Object id) {
        AgentApiExecutor.Outcome found = executor.getJson(collection(concept) + "/" + enc(id), credentials);
        return found.ok() ? Optional.ofNullable(readMap(found.body())) : Optional.empty();
    }

    private Optional<Map<?, ?>> readBy(CompiledConcept concept, String field, Object value) {
        AgentApiExecutor.Outcome found = executor.getJson(
                collection(concept) + "?size=1&where=" + enc(field + ":eq:" + value), credentials);
        Map<?, ?> page = found.ok() ? readMap(found.body()) : null;
        if (page != null && page.get("content") instanceof List<?> rows && !rows.isEmpty()
                && rows.get(0) instanceof Map<?, ?> row) {
            return Optional.of(row);
        }
        return Optional.empty();
    }

    private String collection(CompiledConcept concept) {
        return "/api/concepts/" + enc(SqlIdentifierSupport.restCollectionName(concept, model.getContexts()));
    }

    // ------------------------------------------------------------------ errors

    /** Why the app refused, in words: its own message with field labels; never a raw body or a code. */
    String refusal(CompiledConcept concept, String body) {
        Map<?, ?> map = readMap(body);
        List<String> reasons = new ArrayList<>();
        if (map != null) {
            for (String key : List.of("violations", "inputValidationErrors")) {
                if (map.get(key) instanceof List<?> problems) {
                    for (Object problem : problems) {
                        if (problem instanceof Map<?, ?> p && p.get("message") != null) {
                            String path = String.valueOf(p.get("path") != null ? p.get("path") : p.get("field"))
                                    .replaceFirst("^\\$\\.?", "");
                            String message = scrub(String.valueOf(p.get("message")));
                            reasons.add(concept == null || field(concept, path) == null
                                    ? message : fieldLabel(concept, path) + ": " + message);
                        }
                    }
                }
            }
        }
        if (reasons.isEmpty()) {
            Object message = map == null ? body : map.get("message") != null ? map.get("message") : map.get("error");
            String text = message == null ? "" : String.valueOf(message).trim();
            boolean raw = text.isEmpty() || text.startsWith("{") || text.startsWith("[") || text.startsWith("<")
                    || CODE_ONLY.matcher(text).matches();
            reasons.add(raw ? strings.t("chat.common.unknownError", "the app did not say why") : scrub(text));
        }
        String joined = String.join("; ", reasons);
        return joined.length() > 300 ? joined.substring(0, 300) + "..." : joined;
    }

    // ------------------------------------------------------------------ small helpers

    private static CompiledField field(CompiledConcept concept, String name) {
        for (CompiledField field : concept.getFields()) {
            if (field.getName().equalsIgnoreCase(name)) {
                return field;
            }
        }
        return null;
    }

    private Map<?, ?> readMap(String body) {
        try {
            return mapper.readValue(body == null ? "" : body, Object.class) instanceof Map<?, ?> map ? map : null;
        } catch (Exception notJson) {
            return null;
        }
    }

    /** "sales::orderTotal" reads "Order total" (the same rule the experience client uses). */
    static String humanize(String name) {
        String text = name == null ? "" : name;
        text = text.substring(Math.max(text.lastIndexOf('.'), text.lastIndexOf(':')) + 1)
                .replaceAll("([a-z0-9])([A-Z])", "$1 $2").replaceAll("[_-]+", " ").trim().toLowerCase(Locale.ROOT);
        return text.isEmpty() ? "" : Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    /** A stored enum value: NO_DRIVER reads "No driver"; anything else stays as it is. */
    private static String humanizeCode(String value) {
        return value.matches("[A-Z][A-Z0-9]*(_[A-Z0-9]+)*") ? humanize(value) : value;
    }

    private static String enc(Object value) {
        return URLEncoder.encode(String.valueOf(value), StandardCharsets.UTF_8).replace("+", "%20");
    }
}
