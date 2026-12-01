package com.npdev.dsl.v1.validation;

import com.npdev.dsl.v1.ast.ConceptAccessAst;
import com.npdev.dsl.v1.ast.ConceptAst;
import com.npdev.dsl.v1.ast.FieldAst;
import com.npdev.dsl.v1.ast.ModelAst;

import java.util.List;
import java.util.regex.Pattern;

import static com.npdev.dsl.v1.validation.SemanticValidator.hasText;
import static com.npdev.dsl.v1.validation.SemanticValidator.normalize;

/**
 * REG-364: a database cascade ({@code onDelete: cascade}) deletes, and {@code onDelete: nullify} rewrites,
 * the child rows WITHOUT consulting the child's own row rules -- only the PARENT's delete is judged. A child
 * concept that guards itself with {@code access.delete}, or locks its rows through {@code parentField} in
 * {@code access.write}, is therefore guarded only against a direct delete. This warns (never refuses, so
 * every model stays valid): guard the parent with {@code access.delete}, or use {@code onDelete: restrict}.
 */
final class AccessCascadeValidation {

    private static final Pattern PARENT_FIELD = Pattern.compile("\\bparentField\\s*\\(");

    private AccessCascadeValidation() {
    }

    static void warn(ModelAst model, List<String> warnings) {
        for (ConceptAst child : model.getConcepts()) {
            ConceptAccessAst access = child.getAccess();
            if (access == null) {
                continue;
            }
            boolean deleteRule = hasText(access.getDelete());
            boolean parentRule = access.getWrite() != null && PARENT_FIELD.matcher(access.getWrite()).find();
            if (!deleteRule && !parentRule) {
                continue;
            }
            String guard = deleteRule ? "access.delete" : "the parentField rule in access.write";
            for (FieldAst field : child.getFields()) {
                if (field.getReferenceSemantics() == null || !hasText(field.getReferenceTarget())) {
                    continue;
                }
                String onDelete = normalize(field.getReferenceSemantics().getOnDelete());
                if (!"cascade".equals(onDelete) && !"nullify".equals(onDelete)) {
                    continue;
                }
                String effect = "cascade".equals(onDelete) ? "deleted" : "rewritten";
                warnings.add("Entity " + child.getName() + " field " + field.getName() + ": " + guard
                        + " is not consulted when " + field.getReferenceTarget().trim() + " is deleted (onDelete "
                        + onDelete + " -- the " + child.getName() + " rows are " + effect + " by the database) "
                        + "-- suggestedFix: guard " + field.getReferenceTarget().trim() + " with access.delete, "
                        + "or use onDelete restrict");
            }
        }
    }
}
