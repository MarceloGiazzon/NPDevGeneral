package com.npdev.dsl.v1.validation;

import com.fasterxml.jackson.databind.JsonNode;
import com.npdev.dsl.v1.ast.ConceptAst;
import com.npdev.dsl.v1.ast.FieldAst;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.expr.ComputedExpression;
import com.npdev.dsl.v1.expr.ValueBehaviorFunctions;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * DATA-IMPORT: semantic checks for the top-level {@code dataImports[]} recipes (shape is
 * {@code model.schema.json}'s {@code $defs/dataImport}). Everything the runtime import engine
 * ({@code com.finalexec.dataimport} in NPDevRuntimeHost) would otherwise discover row by row, at run
 * time, against a real file, is refused here at compile time instead: an unknown concept or field,
 * an expression that does not parse or calls a function the runtime does not have, a non-boolean
 * {@code where}, a key or update list naming an unmapped field, an upsert without a key, a
 * reference lookup on a field that is not a reference, and source options that contradict the
 * declared format.
 *
 * <p>Pack OWNERSHIP of the target concept is enforced earlier, at composition time
 * ({@code ModelSourceResolver.rewriteSeedConceptOwnership}, the seeds rule), so it is not
 * re-checked here.
 */
final class ImportValidation {

    /** Field types a source value can be converted into. array/object/file have no flat text form. */
    private static final Set<String> IMPORTABLE_TYPES = Set.of(
            "string", "uuid", "int", "integer", "long", "decimal", "boolean", "date", "datetime", "enum", "reference");

    private ImportValidation() {
    }

    static void validate(ModelAst modelAst, List<String> errors) {
        List<JsonNode> dataImports = modelAst.getDataImports();
        if (dataImports.isEmpty()) {
            return;
        }
        Map<String, ConceptAst> conceptsByLower = new HashMap<>();
        for (ConceptAst concept : modelAst.getConcepts()) {
            conceptsByLower.put(lower(concept.getName()), concept);
        }
        Set<String> namesSeen = new HashSet<>();
        for (int index = 0; index < dataImports.size(); index++) {
            JsonNode recipe = dataImports.get(index);
            String name = text(recipe, "name");
            String here = "Import[" + index + "]" + (name == null ? "" : " '" + name + "'");
            if (name != null && !namesSeen.add(lower(name))) {
                errors.add(here + ": duplicate import name '" + name + "' -- suggestedFix: every import's name "
                        + "must be unique across the model, it is the {name} in /api/dataImports/{name}/runs");
            }
            String conceptName = text(recipe, "concept");
            ConceptAst concept = conceptName == null ? null : conceptsByLower.get(lower(conceptName));
            if (conceptName != null && concept == null) {
                errors.add(here + ": references unknown concept " + conceptName + " -- suggestedFix: declare "
                        + conceptName + " in concepts[], or fix the typo in this import's 'concept'");
            }
            validateSource(here, recipe.path("source"), errors);
            Set<String> mapped = validateFields(here, recipe.path("fields"), concept, errors);
            validateWhere(here, text(recipe, "where"), errors);
            validateKeyAndMode(here, recipe, mapped, errors);
            if (concept != null) {
                validateReferences(here, recipe.path("references"), concept, mapped, conceptsByLower, errors);
                validateRunField(here, text(recipe, "runField"), concept, mapped, errors);
            }
        }
    }

    private static void validateSource(String here, JsonNode source, List<String> errors) {
        String format = text(source, "format");
        if (format == null) {
            return; // schema-required
        }
        boolean header = !source.has("header") || source.path("header").asBoolean(true);
        if ("jsonl".equals(format)) {
            for (String option : List.of("delimiter", "header", "columns")) {
                if (source.has(option)) {
                    errors.add(here + ": source." + option + " does not apply to format jsonl -- suggestedFix: "
                            + "remove it; a JSON Lines row's columns are the keys of its object");
                }
            }
            return;
        }
        if ("tsv".equals(format) && source.has("delimiter")) {
            errors.add(here + ": source.delimiter does not apply to format tsv (always a tab) -- suggestedFix: "
                    + "remove it, or use format csv with the delimiter you need");
        }
        if (!header && !(source.path("columns").isArray() && source.path("columns").size() > 0)) {
            errors.add(here + ": source.header is false but no source.columns are declared -- suggestedFix: "
                    + "name the file's columns in order, e.g. \"columns\": [\"word\", \"count\"]");
        }
    }

    private static Set<String> validateFields(String here, JsonNode fields, ConceptAst concept, List<String> errors) {
        Set<String> mapped = new LinkedHashSet<>();
        if (!fields.isObject()) {
            return mapped;
        }
        Iterator<Map.Entry<String, JsonNode>> entries = fields.fields();
        while (entries.hasNext()) {
            Map.Entry<String, JsonNode> entry = entries.next();
            String fieldName = entry.getKey();
            mapped.add(fieldName);
            if (concept != null) {
                FieldAst field = field(concept, fieldName);
                if (field == null) {
                    errors.add(here + ": fields." + fieldName + " is not a field of " + concept.getName()
                            + " -- suggestedFix: map only fields " + concept.getName() + " declares ("
                            + fieldNames(concept) + ")");
                } else if (field.isId()) {
                    errors.add(here + ": fields." + fieldName + " is the id of " + concept.getName()
                            + ", which an import never sets -- suggestedFix: remove it and declare a natural key "
                            + "(\"key\") to match existing rows instead");
                } else if (field.getType() != null && !IMPORTABLE_TYPES.contains(lower(field.getType()))) {
                    errors.add(here + ": fields." + fieldName + " has type " + field.getType()
                            + ", which has no flat text form an import could convert -- suggestedFix: import "
                            + "it separately, or remove it from fields");
                }
            }
            String expression = entry.getValue().asText("");
            checkExpression(here + ": fields." + fieldName, expression, errors);
        }
        return mapped;
    }

    private static void validateWhere(String here, String where, List<String> errors) {
        if (where == null) {
            return;
        }
        if (checkExpression(here + ": where", where, errors) && !ComputedExpression.isBooleanShaped(where)) {
            errors.add(here + ": where '" + where + "' is not a condition (it must be true or false for a row) "
                    + "-- suggestedFix: compare or test something, e.g. \"length(word) >= 2\"");
        }
    }

    private static void validateKeyAndMode(String here, JsonNode recipe, Set<String> mapped, List<String> errors) {
        Set<String> key = textSet(recipe.path("key"));
        String mode = text(recipe, "mode");
        String effectiveMode = mode != null ? mode : (key.isEmpty() ? "insert" : "upsert");
        for (String field : key) {
            if (!mapped.contains(field)) {
                errors.add(here + ": key field '" + field + "' is not mapped in fields -- suggestedFix: map it, "
                        + "a row can only be matched on values the import produces");
            }
        }
        if (!"insert".equals(effectiveMode) && key.isEmpty()) {
            errors.add(here + ": mode " + effectiveMode + " needs a key to find the existing row -- suggestedFix: "
                    + "declare \"key\": [<the fields that identify a row>]");
        }
        if ("insert".equals(effectiveMode) && !key.isEmpty()) {
            errors.add(here + ": mode insert ignores the declared key -- suggestedFix: use mode upsert (or leave "
                    + "mode out) to match existing rows on the key, or remove the key");
        }
        Set<String> updateFields = textSet(recipe.path("updateFields"));
        if (!updateFields.isEmpty() && "insert".equals(effectiveMode)) {
            errors.add(here + ": updateFields has no effect in mode insert -- suggestedFix: remove it, or declare a "
                    + "key so rows can be updated");
        }
        for (String field : updateFields) {
            if (!mapped.contains(field)) {
                errors.add(here + ": updateFields names '" + field + "', which is not mapped in fields -- "
                        + "suggestedFix: map it, or remove it from updateFields");
            }
        }
    }

    private static void validateReferences(String here, JsonNode references, ConceptAst concept, Set<String> mapped,
                                           Map<String, ConceptAst> conceptsByLower, List<String> errors) {
        if (!references.isObject()) {
            return;
        }
        Iterator<Map.Entry<String, JsonNode>> entries = references.fields();
        while (entries.hasNext()) {
            Map.Entry<String, JsonNode> entry = entries.next();
            String fieldName = entry.getKey();
            FieldAst field = field(concept, fieldName);
            if (field == null || !"reference".equalsIgnoreCase(String.valueOf(field.getType()))) {
                errors.add(here + ": references." + fieldName + " is not a reference field of " + concept.getName()
                        + " -- suggestedFix: a lookup only applies to a field of type reference");
                continue;
            }
            if (!mapped.contains(fieldName)) {
                errors.add(here + ": references." + fieldName + " has no expression in fields -- suggestedFix: map "
                        + fieldName + " to the column holding the value to look up");
            }
            String by = text(entry.getValue(), "by");
            ConceptAst target = field.getReferenceTarget() == null ? null
                    : resolveTarget(field.getReferenceTarget(), concept.getName(), conceptsByLower);
            if (by != null && target != null && field(target, by) == null) {
                errors.add(here + ": references." + fieldName + ".by names '" + by + "', which is not a field of "
                        + target.getName() + " -- suggestedFix: use one of " + fieldNames(target));
            }
        }
    }

    private static void validateRunField(String here, String runField, ConceptAst concept, Set<String> mapped,
                                         List<String> errors) {
        if (runField == null) {
            return;
        }
        FieldAst field = field(concept, runField);
        if (field == null) {
            errors.add(here + ": runField '" + runField + "' is not a field of " + concept.getName()
                    + " -- suggestedFix: declare a text field (e.g. {\"name\": \"" + runField
                    + "\", \"type\": \"string\", \"maxLength\": 64}) to hold the id of the run that created the row");
        } else if (!"string".equalsIgnoreCase(String.valueOf(field.getType()))) {
            errors.add(here + ": runField '" + runField + "' must be a string field (it holds a run id), not "
                    + field.getType() + " -- suggestedFix: change its type to string");
        }
        if (mapped.contains(runField)) {
            errors.add(here + ": runField '" + runField + "' is also mapped in fields -- suggestedFix: remove it from "
                    + "fields, the import writes the run id there itself");
        }
    }

    /** Parses {@code expression} and checks every function it calls exists; true if it is usable. */
    private static boolean checkExpression(String where, String expression, List<String> errors) {
        try {
            ComputedExpression.validate(expression);
            String unavailable = ValueBehaviorFunctions.firstUnavailable(expression, true);
            if (unavailable != null) {
                errors.add(where + " calls " + unavailable + "(), which the runtime does not provide (available: "
                        + ValueBehaviorFunctions.NAMES_SORTED + ") -- suggestedFix: use one of those functions");
                return false;
            }
            return true;
        } catch (RuntimeException exception) {
            errors.add(where + " '" + expression + "' does not parse: " + exception.getMessage()
                    + " -- suggestedFix: write it in the expression language (docs/EXPRESSIONS.md), e.g. "
                    + "\"trim(lower(word))\" or \"'pt-BR'\" for a constant");
            return false;
        }
    }

    private static ConceptAst resolveTarget(String target, String ownerName, Map<String, ConceptAst> conceptsByLower) {
        ConceptAst direct = conceptsByLower.get(lower(target));
        if (direct != null || target.contains("::") || !ownerName.contains("::")) {
            return direct;
        }
        // A bare reference inside a pack-qualified concept names a sibling in the same pack.
        return conceptsByLower.get(lower(ownerName.substring(0, ownerName.indexOf("::")) + "::" + target));
    }

    private static FieldAst field(ConceptAst concept, String name) {
        for (FieldAst field : concept.getFields()) {
            if (field.getName().equals(name)) {
                return field;
            }
        }
        return null;
    }

    private static String fieldNames(ConceptAst concept) {
        return String.join(", ", concept.getFields().stream().map(FieldAst::getName).toList());
    }

    private static Set<String> textSet(JsonNode array) {
        Set<String> out = new LinkedHashSet<>();
        if (array.isArray()) {
            array.forEach(item -> {
                if (item.isTextual() && !item.asText().isBlank()) {
                    out.add(item.asText());
                }
            });
        }
        return out;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
