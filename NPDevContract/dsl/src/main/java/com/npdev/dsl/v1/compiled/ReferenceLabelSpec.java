package com.npdev.dsl.v1.compiled;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How a reference field is LABELLED: which target concept it points at, which target field is its display field,
 * which fields its {@code displayTemplate} reads, and the one-hop {@code labelVia} of a satellite target. ONE
 * definition shared by the generator ({@code BusinessUiEmitter}'s reference metadata, what the browser is told) and the
 * runtime's label-only lookup ({@code GET /api/concepts/_labels}, what the server is willing to disclose) -- the two
 * must agree on the label fields or the server would either withhold what the browser joins or disclose more than it
 * shows. Pure functions over the compiled model; no I/O.
 */
public final class ReferenceLabelSpec {

    /** The built-in platform packs (internal NPDev tables). A concept {@code <alias>::Name} from one of them is an
     *  admin concept: no label of it is ever disclosed through the label-only lookup. */
    public static final List<String> BUILTIN_PACK_ALIASES = List.of("identity", "workspace", "tracing");

    private static final List<String> PREFERRED_DISPLAY_FIELDS =
            List.of("displayName", "fullName", "name", "title", "label", "description", "email", "code");

    /** Both placeholder spellings the browser's {@code lookupLabel} substitutes: {@code {{field}}} and {@code {field}}. */
    private static final Pattern TEMPLATE_PLACEHOLDER = Pattern.compile("\\{\\{?\\s*([A-Za-z0-9_]+)\\s*\\}\\}?");

    private ReferenceLabelSpec() {
    }

    /** The concepts a reference may target: persisted (has a table), not platform-owned ({@code system}), with
     *  exactly one id field -- the same selection the generator's business UI uses. Keyed by concept name. */
    public static Map<String, CompiledConcept> persistedConceptsByName(CompiledModel model) {
        Map<String, CompiledConcept> out = new LinkedHashMap<>();
        if (model == null) {
            return out;
        }
        for (CompiledConcept concept : model.getConcepts()) {
            if (concept == null || concept.getName() == null || concept.getName().isBlank()) {
                continue;
            }
            if (concept.getTableName() == null || concept.getTableName().isBlank() || concept.isSystem()) {
                continue;
            }
            if (idFieldOrNull(concept) == null) {
                continue;
            }
            out.put(concept.getName(), concept);
        }
        return out;
    }

    /** True for a concept contributed by a built-in platform pack ({@code identity::User}, ...). */
    public static boolean isBuiltinPackConcept(String conceptName) {
        if (conceptName == null) {
            return false;
        }
        int sep = conceptName.indexOf("::");
        return sep >= 0 && BUILTIN_PACK_ALIASES.contains(conceptName.substring(0, sep));
    }

    /** The concept's single id field; throws when it has none or several (a model the compiler refuses). */
    public static CompiledField idField(CompiledConcept concept) {
        CompiledField found = null;
        for (CompiledField field : concept.getFields()) {
            if (field == null || !field.isId()) {
                continue;
            }
            if (found != null) {
                throw new IllegalStateException("Concept " + concept.getName() + " must have exactly one id field.");
            }
            found = field;
        }
        if (found == null) {
            throw new IllegalStateException("Concept " + concept.getName() + " must have exactly one id field.");
        }
        return found;
    }

    private static CompiledField idFieldOrNull(CompiledConcept concept) {
        try {
            return idField(concept);
        } catch (IllegalStateException ex) {
            return null;
        }
    }

    /**
     * The target concept name of a reference field, or {@code null} when the field is not a reference: the explicit
     * {@code referenceTarget}, else {@code referenceSemantics.target}, else -- for an {@code xxxId} string/uuid field
     * -- the one concept in {@code conceptsByName} whose id field has exactly that name.
     */
    public static String referenceTarget(CompiledField field, Map<String, CompiledConcept> conceptsByName) {
        String direct = field.getReferenceTarget();
        if (direct != null && !direct.isBlank()) {
            return direct.trim();
        }
        String semanticTarget = field.getReferenceSemantics() == null
                ? null
                : firstNonBlank(field.getReferenceSemantics().getTarget(), null);
        if (semanticTarget != null && !semanticTarget.isBlank()) {
            return semanticTarget;
        }
        if (!canInferReference(field)) {
            return null;
        }
        String fieldName = field.getName().trim();
        String foundTarget = null;
        for (CompiledConcept candidate : conceptsByName.values()) {
            CompiledField candidateId = idField(candidate);
            if (!fieldName.equals(candidateId.getName())) {
                continue;
            }
            if (foundTarget != null) {
                return null;
            }
            foundTarget = candidate.getName();
        }
        return foundTarget;
    }

    private static boolean canInferReference(CompiledField field) {
        if (field == null || field.isId() || field.getName() == null || field.getName().isBlank()) {
            return false;
        }
        String fieldName = field.getName().trim();
        if (!fieldName.endsWith("Id") || fieldName.length() <= 2) {
            return false;
        }
        String type = manifestType(field);
        return "uuid".equals(type) || "string".equals(type) || "reference".equals(type);
    }

    /** The display field the generator infers for a target with no declared {@code displayField}. */
    public static String inferDisplayField(CompiledConcept target) {
        for (String candidate : PREFERRED_DISPLAY_FIELDS) {
            String found = existingField(target, candidate);
            if (found != null) {
                return found;
            }
        }
        for (CompiledField field : target.getFields()) {
            String type = manifestType(field);
            if (("string".equals(type) || "enum".equals(type)) && !field.isId()) {
                return field.getName();
            }
        }
        return idField(target).getName();
    }

    /** {@code referenceSemantics.displayField} as declared (trimmed), else {@code null}. */
    public static String declaredDisplayField(CompiledField field) {
        return field.getReferenceSemantics() == null ? null : firstNonBlank(field.getReferenceSemantics().getDisplayField(), null);
    }

    /** {@code referenceSemantics.displayTemplate} as declared (trimmed), else {@code null}. */
    public static String declaredDisplayTemplate(CompiledField field) {
        return field.getReferenceSemantics() == null ? null : firstNonBlank(field.getReferenceSemantics().getDisplayTemplate(), null);
    }

    /** The resolved display field of {@code field} on {@code target}: declared if it exists, else inferred, else the id. */
    public static String displayField(CompiledField field, CompiledConcept target) {
        String displayField = existingField(target, firstNonBlank(declaredDisplayField(field), inferDisplayField(target)));
        return displayField == null || displayField.isBlank() ? idField(target).getName() : displayField;
    }

    /** The target field the stored reference value matches: {@code referenceSemantics.via} when it names an existing
     *  target field, else the target's id field. */
    public static String anchorField(CompiledField field, CompiledConcept target) {
        String via = field.getReferenceSemantics() == null ? "" : firstNonBlank(field.getReferenceSemantics().getVia(), "");
        String anchor = via.isBlank() ? null : fieldNameIgnoreCase(target, via);
        return anchor == null ? idField(target).getName() : anchor;
    }

    /** The target fields a display template reads, in order, deduplicated, keeping only fields the target declares. */
    public static List<String> templateFields(String template, CompiledConcept target) {
        if (template == null || template.isBlank()) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        Matcher matcher = TEMPLATE_PLACEHOLDER.matcher(template);
        while (matcher.find()) {
            String found = existingField(target, matcher.group(1));
            if (found != null) {
                out.add(found);
            }
        }
        return List.copyOf(out);
    }

    /** The least-disclosure label fields of a reference: the template's placeholders when a template is declared,
     *  else (or when the template names no existing field) the single display field. Never search/preview/picker/image
     *  fields. */
    public static List<String> labelFields(CompiledField field, CompiledConcept target) {
        List<String> fromTemplate = templateFields(declaredDisplayTemplate(field), target);
        if (!fromTemplate.isEmpty()) {
            return fromTemplate;
        }
        return List.of(displayField(field, target));
    }

    /** REG-336: a satellite target's one hop to its base record for the label. */
    public record LabelVia(String linkField, String baseConcept, String baseIdField, String displayField) {
    }

    /** The {@link LabelVia} of {@code target} when it is a satellite whose link to the base resolves, else empty. */
    public static Optional<LabelVia> labelVia(CompiledConcept target, Map<String, CompiledConcept> conceptsByName) {
        String satelliteOf = target.getSatelliteOf();
        if (satelliteOf == null || satelliteOf.isBlank()) {
            return Optional.empty();
        }
        for (CompiledField link : target.getFields()) {
            String linkTarget = link == null ? null : link.getReferenceTarget();
            if (linkTarget == null || !satelliteOf.trim().equalsIgnoreCase(linkTarget.trim())) {
                continue;
            }
            CompiledConcept base = conceptsByName.get(linkTarget.trim());
            if (base == null) {
                return Optional.empty();
            }
            String shown = existingField(base, firstNonBlank(declaredDisplayField(link), inferDisplayField(base)));
            if (shown == null || shown.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new LabelVia(link.getName(), base.getName(), idField(base).getName(), shown));
        }
        return Optional.empty();
    }

    private static String existingField(CompiledConcept concept, String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        for (CompiledField field : concept.getFields()) {
            if (field.getName().equals(name)) {
                return field.getName();
            }
        }
        return null;
    }

    private static String fieldNameIgnoreCase(CompiledConcept concept, String name) {
        for (CompiledField field : concept.getFields()) {
            if (field != null && name.equalsIgnoreCase(field.getName())) {
                return field.getName();
            }
        }
        return null;
    }

    private static String manifestType(CompiledField field) {
        String type = field.getDslType();
        if (type == null || type.isBlank()) {
            return "string";
        }
        return type.trim().toLowerCase(Locale.ROOT);
    }

    private static String firstNonBlank(String first, String fallback) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        return fallback;
    }
}
