package com.finalexec.api;

import com.npdev.dsl.v1.compiled.CompiledPanelAction;
import com.npdev.dsl.v1.compiled.CompiledQuery;
import com.npdev.kernel.ExecutionContext;
import com.npdev.kernel.ports.PermissionEvaluator;
import com.npdev.kernel.security.PermissionDecision;
import com.npdev.kernel.security.PermissionRequirement;
import com.npdev.kernel.security.PermissionSubject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Checks a named query's declared {@code permissionRequirements[]} against the caller.
 *
 * <p>REG-301: the field was parsed, compiled and registered in the static permission manifest
 * (granted to the super-user) but never read when the query ran, so any caller holding plain
 * concept read access got the rows. Every requirement must now be held -- through the same
 * {@link PermissionEvaluator} the Concept Gateway and the kernel use, so a requirement may name a
 * declared permission ({@code report.finance}, super-user only) or a manifest one
 * ({@code update:order}, held by every role that may update orders). Shared by
 * {@code GET /api/queries/{name}} and a {@code kind: list} document that names a query, so the
 * two cannot drift. A panel action's {@code permissionRequirements[]} answer to the same rule.</p>
 *
 * <p>A requirement may also name a role: a pack's {@code role('curator')} is rewritten to the app's role
 * name, and whoever has that role holds it.</p>
 */
public final class NamedQueryPermissions {

    private NamedQueryPermissions() {
    }

    /**
     * @return the denial message for the first requirement the caller does not hold, or empty when
     *         every requirement is held (callers map a denial to 403). Fails closed: a query that
     *         declares requirements is denied when no evaluator is wired.
     */
    public static Optional<String> denial(
            CompiledQuery query, ExecutionContext context, PermissionEvaluator evaluator) {
        return denial("Query", query.name(), query.permissionRequirements(), context, evaluator);
    }

    /** {@link #denial(CompiledQuery, ExecutionContext, PermissionEvaluator)} for a panel action. */
    public static Optional<String> denial(
            CompiledPanelAction action, ExecutionContext context, PermissionEvaluator evaluator) {
        return denial("Action", action.name(), action.permissionRequirements(), context, evaluator);
    }

    private static Optional<String> denial(String kind, String name, List<String> requirements,
                                           ExecutionContext context, PermissionEvaluator evaluator) {
        if (requirements.isEmpty()) {
            return Optional.empty();
        }
        if (evaluator == null) {
            return Optional.of(kind + " '" + name + "' declares permissionRequirements but no permission evaluator is configured.");
        }
        ExecutionContext caller = context == null ? ExecutionContext.anonymous() : context;
        PermissionSubject subject = new PermissionSubject(
                caller.actorId(), caller.tenantId(), new ArrayList<>(caller.roles()), List.of());
        for (String requirement : requirements) {
            if (caller.roles().stream().anyMatch(requirement::equalsIgnoreCase)) {
                continue;
            }
            PermissionDecision decision = evaluator.evaluate(
                    subject, new PermissionRequirement(requirement, kind.toLowerCase(Locale.ROOT), name));
            if (decision == null || !decision.allowed()) {
                return Optional.of(kind + " '" + name + "' requires permission '" + requirement + "'.");
            }
        }
        return Optional.empty();
    }
}
