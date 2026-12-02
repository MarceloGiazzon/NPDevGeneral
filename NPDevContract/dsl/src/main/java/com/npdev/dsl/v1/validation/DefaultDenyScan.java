package com.npdev.dsl.v1.validation;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.npdev.dsl.v1.validation.SemanticValidator.hasText;
import static com.npdev.dsl.v1.validation.SemanticValidator.normalize;

/**
 * REG-367: the default-deny check for a model the SCHEMA refused.
 *
 * <p>The validator parses first and validates semantics second, and a model with a schema error never gets an AST, so
 * the semantic phase (default deny included) used to wait for the NEXT round. An authoring AI that composes an app
 * from packs paid that extra round on every first answer: the schema errors of its own inline flow came back alone, and
 * only after they were fixed did {@code notification::OutgoingMessage has no read/write rule} appear. This class reads
 * the same rule off the resolved JSON ({@link ModelSchemaValidationException#getResolvedRoot()}) so both come back
 * together. It reports ERRORS only: the "model declares no roles" warning needs no round, and for a model of a hundred
 * concepts it would cost tokens in the very loop this exists to shorten.
 *
 * <p>The rule is {@link RoleValidation#reportDefaultDeny}, shared with the semantic phase; only the READER of the model
 * differs, and it is deliberately conservative -- on a model the schema already refused, a wrong default-deny error
 * would misdirect the author while a missing one only waits a round, so anything this cannot read with certainty is
 * not judged: a roles or concepts member of the wrong shape (the structural error names it) ends the scan, an
 * {@code access} that is present in any shape counts as a rule, and a concept that {@code specializes} another is left
 * out (it may inherit the base's access, system flag or pack from the resolver, which needs the AST).
 * {@code DefaultDenyScanTest} pins the two readers to the same answers.
 */
public final class DefaultDenyScan {

    private DefaultDenyScan() {
    }

    /**
     * @param resolvedRoot        the resolved model JSON the schema refused, packs already composed into {@code concepts[]}
     * @param packIdByConceptName concept name to the pack that contributed it (the built-in platform packs are exempt)
     * @return the default-deny ERROR diagnostics, exactly as the semantic phase would produce them; empty when there
     *         are none, when the model declares no roles, or when the model cannot be read with certainty
     */
    public static List<ValidationDiagnostic> scan(JsonNode resolvedRoot, Map<String, String> packIdByConceptName) {
        if (resolvedRoot == null || !resolvedRoot.isObject()) {
            return List.of();
        }
        JsonNode roles = resolvedRoot.get("roles");
        JsonNode concepts = resolvedRoot.get("concepts");
        if (roles == null || !roles.isArray() || roles.isEmpty() || concepts == null || !concepts.isArray()) {
            return List.of();
        }
        Set<String> granted = new HashSet<>();
        for (JsonNode role : roles) {
            if (!role.isObject()) {
                return List.of();
            }
            JsonNode grants = role.get("concepts");
            if (grants == null || grants.isNull()) {
                continue;
            }
            if (!grants.isObject()) {
                return List.of();
            }
            grants.fieldNames().forEachRemaining(name -> granted.add(normalize(name)));
        }
        Map<String, String> packIds = packIdByConceptName == null ? Map.of() : packIdByConceptName;
        List<RoleValidation.ConceptRuleView> views = new ArrayList<>();
        for (JsonNode concept : concepts) {
            if (!concept.isObject() || !concept.path("name").isTextual() || !hasText(concept.get("name").asText())) {
                continue;
            }
            if (hasText(concept.path("specializes").asText(null))) {
                continue;
            }
            String name = concept.get("name").asText();
            views.add(new RoleValidation.ConceptRuleView(
                    name, concept.path("system").asBoolean(false), packIds.get(name), hasAccessRule(concept.get("access"))));
        }
        List<String> errors = new ArrayList<>();
        RoleValidation.reportDefaultDeny(views, granted, true, errors, new ArrayList<>());
        List<ValidationDiagnostic> diagnostics = new ArrayList<>(errors.size());
        for (String error : errors) {
            diagnostics.add(ValidationDiagnosticNormalizer.semanticDiagnostic(error, ValidationSeverity.ERROR));
        }
        return diagnostics;
    }

    /**
     * The semantic reader counts a concept as ruled when {@code access.read}, {@code write} or {@code delete} has text.
     * Here an {@code access} of any shape other than an object, and a member of any shape other than a string, counts
     * as ruled too: the structural error already names it, and "no rule" would be a second, wrong, complaint.
     */
    private static boolean hasAccessRule(JsonNode access) {
        if (access == null) {
            return false;
        }
        if (!access.isObject()) {
            return true;
        }
        for (String key : List.of("read", "write", "delete")) {
            JsonNode value = access.get(key);
            if (value != null && !value.isNull() && (!value.isTextual() || hasText(value.asText()))) {
                return true;
            }
        }
        return false;
    }
}
