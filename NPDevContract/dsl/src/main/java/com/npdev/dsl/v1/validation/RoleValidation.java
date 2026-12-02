package com.npdev.dsl.v1.validation;

import com.npdev.dsl.v1.ast.ConceptAst;
import com.npdev.dsl.v1.ast.ModelAst;
import com.npdev.dsl.v1.ast.RoleAst;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static com.npdev.dsl.v1.validation.SemanticValidator.hasText;
import static com.npdev.dsl.v1.validation.SemanticValidator.normalize;

/**
 * Wave 3 (RC-B1): structural checks for the optional top-level {@code roles} declaration -- name
 * uniqueness/non-blank and grants non-empty/unique. Each grant must also name a platform permission
 * from {@link RoleAst#PLATFORM_PERMISSIONS} (the dsl's pinned mirror of the kernel's
 * {@code Permission} enum), so a bad grant fails validation instead of {@code Permission.valueOf}
 * at app boot. A {@code concept:verb} grant gets pointed at {@code roles[].concepts}.
 *
 * <p>Roles and users: a role may instead (or also) carry {@code concepts} -- concept name ->
 * operations from {@link RoleAst#CONCEPT_OPERATIONS}. Each concept must exist and each operation
 * must be known; a role with neither grants nor concepts grants nothing and is rejected.
 */
final class RoleValidation {

    private RoleValidation() {
    }

    static void validateRoles(ModelAst modelAst, Map<String, ConceptAst> entitiesByLower, List<String> errors) {
        Set<String> roleNames = new HashSet<>();
        for (RoleAst role : modelAst.getRoles()) {
            if (!hasText(role.name())) {
                errors.add("Role: name is required");
                continue;
            }
            String here = "Role " + role.name();
            if (!roleNames.add(normalize(role.name()))) {
                errors.add(here + ": duplicate role name");
            }
            validateConcepts(role, here, entitiesByLower, errors);
            if (role.grants().isEmpty()) {
                if (role.concepts().isEmpty()) {
                    errors.add(here + ": grants must not be empty");
                }
                continue;
            }
            Set<String> grantNames = new HashSet<>();
            for (String grant : role.grants()) {
                if (!hasText(grant)) {
                    errors.add(here + ": grant name is required");
                    continue;
                }
                if (!grantNames.add(normalize(grant))) {
                    errors.add(here + ": duplicate grant " + grant);
                    continue;
                }
                validateGrantName(grant, here, entitiesByLower, errors);
            }
        }
    }

    /** Built-in platform packs whose concepts are super-user only by construction (mirror of BuiltinPackComposer.BUILTIN_PACK_ALIASES). */
    private static final Set<String> BUILTIN_PACK_IDS = Set.of("identity", "workspace", "tracing");

    /**
     * FORM P0 (REG-339), default deny. A model that declares {@code roles[]} must say who may touch every
     * concept: a role's {@code concepts} grant, an {@code access} read/write rule, or an explicit
     * {@code access: {read: "true", write: "true"}} (open on purpose). A concept with none of these used to
     * be open to every signed-in user; now it is an error. A model with NO roles keeps today's
     * authenticated access and gets one warning that names the concepts. System concepts and the built-in
     * identity / workspace / tracing packs are exempt (platform-owned, super-user only).
     */
    static void validateDefaultDeny(ModelAst modelAst, List<String> errors, List<String> warnings) {
        Set<String> grantedConcepts = new HashSet<>();
        for (RoleAst role : modelAst.getRoles()) {
            for (String concept : role.concepts().keySet()) {
                grantedConcepts.add(normalize(concept));
            }
        }
        List<ConceptRuleView> concepts = new java.util.ArrayList<>();
        for (ConceptAst concept : modelAst.getConcepts()) {
            var access = concept.getAccess();
            boolean hasRule = access != null && (hasText(access.getRead()) || hasText(access.getWrite())
                    || hasText(access.getDelete()));
            concepts.add(new ConceptRuleView(concept.getName(), concept.isSystem(),
                    concept.getOrigin() == null ? null : concept.getOrigin().packId(), hasRule));
        }
        reportDefaultDeny(concepts, grantedConcepts, !modelAst.getRoles().isEmpty(), errors, warnings);
    }

    /**
     * What default deny needs to know about one concept. Built from the AST by {@link #validateDefaultDeny} and, for a
     * model the schema refused (so no AST exists), from the resolved JSON by {@link DefaultDenyScan} -- ONE rule below,
     * two readers, kept equal by DefaultDenyScanTest's parity cases (REG-367).
     */
    record ConceptRuleView(String name, boolean system, String packId, boolean hasRule) {
    }

    /** The default-deny rule itself, over {@code concepts}; {@code grantedConcepts} holds normalized role-grant names. */
    static void reportDefaultDeny(List<ConceptRuleView> concepts, Set<String> grantedConcepts, boolean rolesExist,
                                  List<String> errors, List<String> warnings) {
        List<String> unruled = new java.util.ArrayList<>();
        for (ConceptRuleView concept : concepts) {
            if (concept.system()) {
                continue;
            }
            if (concept.packId() != null && BUILTIN_PACK_IDS.contains(concept.packId())) {
                continue;
            }
            if (concept.hasRule()) {
                continue;
            }
            if (grantedConcepts.contains(normalize(concept.name()))) {
                continue;
            }
            unruled.add(concept.name());
        }
        if (unruled.isEmpty()) {
            return;
        }
        if (!rolesExist) {
            warnings.add("Model declares no roles, so every signed-in user can read and write these concepts: "
                    + String.join(", ", unruled)
                    + " -- add roles[] with concept grants, or an access rule per concept, to restrict them");
            return;
        }
        for (String name : unruled) {
            errors.add("Concept " + name + " has no read/write rule and roles exist: add an access rule or a role grant, "
                    + "or write \"access\": {\"read\": \"true\", \"write\": \"true\"} to open it on purpose"
                    + " -- suggestedFix: add \"" + name + "\" to a role's concepts (for example "
                    + "\"concepts\": {\"" + name + "\": [\"read\"]}) or give the concept an access block");
        }
    }

    private static void validateGrantName(String grant, String here, Map<String, ConceptAst> entitiesByLower,
                                          List<String> errors) {
        String upper = grant.trim().toUpperCase(Locale.ROOT);
        if (RoleAst.PLATFORM_PERMISSIONS.contains(upper)) {
            return;
        }
        String head = here + ": grants entry \"" + grant + "\" is not a platform permission (accepted: "
                + String.join(", ", RoleAst.PLATFORM_PERMISSIONS) + ")";
        int colon = grant.indexOf(':');
        if (colon > 0 && colon < grant.length() - 1) {
            String conceptPart = grant.substring(0, colon).trim();
            String verb = grant.substring(colon + 1).trim().toLowerCase(Locale.ROOT);
            ConceptAst declared = entitiesByLower.get(normalize(conceptPart));
            String concept = declared != null && hasText(declared.getName())
                    ? declared.getName()
                    : Character.toUpperCase(conceptPart.charAt(0)) + conceptPart.substring(1);
            String operations = RoleAst.CONCEPT_OPERATIONS.contains(verb) && !"read".equals(verb)
                    ? "[\"read\",\"" + verb + "\"]"
                    : "[\"read\",\"create\"]";
            errors.add(head + " -- suggestedFix: per-concept operations go in roles[].concepts, e.g. "
                    + "\"concepts\": {\"" + concept + "\": " + operations + "}");
            return;
        }
        errors.add(head + " -- suggestedFix: replace \"" + grant + "\" with one of the accepted platform "
                + "permissions, or move per-concept access to roles[].concepts");
    }

    private static void validateConcepts(RoleAst role, String here, Map<String, ConceptAst> entitiesByLower,
                                         List<String> errors) {
        for (Map.Entry<String, List<String>> entry : role.concepts().entrySet()) {
            String concept = entry.getKey();
            if (!entitiesByLower.containsKey(normalize(concept))) {
                errors.add(here + ": concepts names unknown concept " + concept
                        + " (declared concepts: " + declaredConceptNames(entitiesByLower) + ")"
                        + " -- suggestedFix: use the name of a concept declared in this model, or remove the entry");
            }
            if (entry.getValue().isEmpty()) {
                errors.add(here + ": concepts." + concept + " must list at least one operation"
                        + " -- suggestedFix: list read, create, update and/or delete, or remove the entry");
            }
            Set<String> operations = new HashSet<>();
            for (String operation : entry.getValue()) {
                if (!RoleAst.CONCEPT_OPERATIONS.contains(operation)) {
                    errors.add(here + ": concepts." + concept + " has unknown operation '" + operation
                            + "' -- suggestedFix: use one of " + RoleAst.CONCEPT_OPERATIONS);
                } else if (!operations.add(operation)) {
                    errors.add(here + ": concepts." + concept + " repeats operation " + operation
                            + " -- suggestedFix: list each operation once");
                }
            }
        }
    }

    private static String declaredConceptNames(Map<String, ConceptAst> entitiesByLower) {
        Set<String> names = new TreeSet<>();
        for (ConceptAst concept : entitiesByLower.values()) {
            if (concept != null && hasText(concept.getName())) {
                names.add(concept.getName());
            }
        }
        return names.isEmpty() ? "none" : String.join(", ", names);
    }
}
