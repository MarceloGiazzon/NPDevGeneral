package com.finalexec.db;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledModel;
import com.npdev.kernel.ports.PermissionEvaluator;
import com.npdev.kernel.security.PermissionDecision;
import com.npdev.kernel.security.PermissionGrant;
import com.npdev.kernel.security.PermissionRequirement;
import com.npdev.kernel.security.PermissionSubject;
import com.npdev.kernel.security.StaticPermissionEvaluator;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The permission manifest is written when the app is generated, so a concept added to the model afterwards (its table
 * provisioned by {@code /model-reload}) has no grant in it, and every route that asks for one -- panels, documents,
 * saved queries, search, live updates, the screens of the app, comments -- refused it. For such a concept this answers
 * by the rule the generator would have written ({@link LiveConceptCrudSupport#rolePermits}), read from the live model.
 * Every other question, and every concept the manifest names, is answered by the manifest alone.
 */
public final class LiveConceptPermissionEvaluator implements PermissionEvaluator {

    private static final Set<String> CRUD_OPERATIONS = Set.of("create", "read", "update", "delete", "list");

    private final PermissionEvaluator manifest;
    private final Set<String> conceptsInManifest = new HashSet<>();
    private final Supplier<CompiledModel> liveModel;
    private final String superUserRole;

    public LiveConceptPermissionEvaluator(
            List<PermissionGrant> grants, Supplier<CompiledModel> liveModel, String superUserRole) {
        this.manifest = new StaticPermissionEvaluator(grants);
        this.liveModel = liveModel;
        this.superUserRole = superUserRole == null || superUserRole.isBlank() ? "ADMIN" : superUserRole.trim();
        for (PermissionGrant grant : grants) {
            String concept = conceptOf(grant.permission());
            if (concept != null) {
                conceptsInManifest.add(concept);
            }
        }
    }

    @Override
    public PermissionDecision evaluate(PermissionSubject subject, PermissionRequirement requirement) {
        PermissionDecision decision = manifest.evaluate(subject, requirement);
        String conceptKey = conceptOf(requirement.permission());
        if (decision.allowed() || conceptKey == null || conceptsInManifest.contains(conceptKey)) {
            return decision;
        }
        CompiledModel model = liveModel.get();
        String operation = requirement.permission().substring(0, requirement.permission().indexOf(':'));
        for (CompiledConcept concept : model.getConcepts()) {
            if (concept.getName().toLowerCase(Locale.ROOT).equals(conceptKey)
                    && !concept.isSystem()
                    && NewConceptSchemaProvisioner.outOfScopeReason(concept, model) == null) {
                return LiveConceptCrudSupport.rolePermits(model, concept, operation,
                        role -> subject.roles().contains(role.toLowerCase(Locale.ROOT)), superUserRole)
                        ? PermissionDecision.allow("live_concept_role")
                        : decision;
            }
        }
        return decision;
    }

    /** {@code "read:invoice"} -> {@code "invoice"}; {@code null} for a permission that is not an operation on a concept. */
    private static String conceptOf(String permission) {
        if (permission == null) {
            return null;
        }
        int colon = permission.indexOf(':');
        if (colon < 0 || !CRUD_OPERATIONS.contains(permission.substring(0, colon).trim().toLowerCase(Locale.ROOT))) {
            return null;
        }
        return permission.substring(colon + 1).trim().toLowerCase(Locale.ROOT);
    }
}
