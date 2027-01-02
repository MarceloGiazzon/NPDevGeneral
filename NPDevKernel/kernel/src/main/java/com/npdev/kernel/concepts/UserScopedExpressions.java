package com.npdev.kernel.concepts;

import com.npdev.dsl.v1.expr.ComputedExpression;
import com.npdev.dsl.v1.expr.StdlibFunctions;
import com.npdev.dsl.v1.expr.UserReferences;
import com.npdev.kernel.ExecutionContext;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The ONE evaluator for a model expression that may name the acting user -- {@code $user.id},
 * {@code $user.actorId}, {@code $user.tenantId}, {@code $user.roles.contains('Curator')},
 * {@code $user.isSystem} -- over a
 * record's own fields. Row/field access rules (LNCH-13, R5.5) and lifecycle transition guards both
 * call it, so "who may" reads the same everywhere it is written (extracted from
 * {@link ConfiguredConceptGatewaySemanticPolicy}'s private access-rule evaluator, 2026-10-07, when
 * lifecycle guards gained {@code $user}: Pigmentampas' "only a Curator approves a cap").
 *
 * <p>Fails closed: an expression that does not evaluate cleanly is {@code false}, never a grant.
 */
public final class UserScopedExpressions {

    private UserScopedExpressions() {
    }

    /**
     * REG-195: {@code contains} is registered here because the plain two-argument
     * {@code evaluateBoolean} resolves to an EMPTY function registry, which made
     * {@code $user.roles.contains(...)} silently false regardless of the actor's roles.
     */
    private static final ComputedExpression.FunctionRegistry FUNCTIONS =
            ComputedExpression.FunctionRegistry.of(Map.of(
                    "contains", (args, vars) -> {
                        Object receiver = args.get(0).eval(vars);
                        Object needle = args.get(1).eval(vars);
                        if (receiver instanceof SortedSet<?> roleSet) {
                            // $user.roles (below): a case-insensitive String set, so a non-String
                            // needle would throw ClassCastException -- it simply is not a role.
                            return needle instanceof String && roleSet.contains(needle);
                        }
                        if (receiver instanceof Collection<?> collection) {
                            return collection.contains(needle);
                        }
                        if (receiver instanceof String haystack) {
                            return needle != null && haystack.contains(String.valueOf(needle));
                        }
                        return false;
                    }
            ));

    /**
     * A guard or access rule the validator accepts is evaluated, not denied: the standard library beside
     * {@link #FUNCTIONS}, whose {@code contains} stays (it reads role names without regard to case).
     */
    private static final ComputedExpression.FunctionRegistry STDLIB = StdlibFunctions.registry();

    private static final ComputedExpression.FunctionRegistry ALL = name -> {
        ComputedExpression.ExprFunction own = FUNCTIONS.lookup(name);
        return own != null ? own : STDLIB.lookup(name);
    };

    private static ComputedExpression.FunctionRegistry registryFor(ParentFields parents) {
        if (parents == null) {
            return ALL;
        }
        ComputedExpression.ExprFunction parentField = parentFieldFunction(parents);
        return name -> "parentField".equals(name) ? parentField : ALL.lookup(name);
    }

    private static final Pattern PARENT_FIELD_CALL = Pattern.compile("\\bparentField\\s*\\(");

    /** True when {@code expression} calls {@code parentField(...)}, i.e. needs to read a referenced row. */
    public static boolean namesParentField(String expression) {
        return expression != null && PARENT_FIELD_CALL.matcher(expression).find();
    }

    private static final Pattern PARENT_REFERENCE = Pattern.compile("\\bparentField\\s*\\(\\s*'([^']+)'");

    /** The reference fields {@code expression} reads through, in the order it names them. */
    static List<String> parentReferences(String expression) {
        List<String> names = new ArrayList<>();
        Matcher matcher = PARENT_REFERENCE.matcher(expression == null ? "" : expression);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        return names;
    }

    /** The {@code parentField(referenceField, targetField)} function, for every evaluator that offers it. */
    public static ComputedExpression.ExprFunction parentFieldFunction(ParentFields parents) {
        return (args, vars) -> {
            if (args.size() != 2) {
                throw new ComputedExpression.ExpressionException("parentField takes (referenceField, targetField)");
            }
            Object referenceField = args.get(0).eval(vars);
            Object targetField = args.get(1).eval(vars);
            if (!(referenceField instanceof String reference) || !(targetField instanceof String target)) {
                throw new ComputedExpression.ExpressionException("parentField arguments must be field-name strings");
            }
            return parents.read(vars, reference, target);
        };
    }

    /**
     * The one definition of what {@code parentField} reads for a row of {@code conceptName}: the row's
     * {@code referenceField} holds the id of a record of {@code targetOf.apply(referenceField)}, and {@code rows}
     * returns that record's data (the caller binds it to one tenant and to live rows). A field that is not a
     * reference, an unset reference or a record that is not there throws, which every caller turns into a refusal.
     */
    public static ParentFields referencedFields(
            String conceptName,
            Function<String, Optional<String>> targetOf,
            BiFunction<String, String, Optional<Map<String, Object>>> rows) {
        return (row, referenceField, targetField) -> {
            String target = targetOf.apply(referenceField)
                    .orElseThrow(() -> new ComputedExpression.ExpressionException(
                            referenceField + " is not a reference field of " + conceptName));
            Object id = row.get(referenceField);
            if (id == null || String.valueOf(id).isBlank()) {
                throw new ComputedExpression.ExpressionException(referenceField + " is not set");
            }
            Map<String, Object> parent = rows.apply(target, String.valueOf(id))
                    .orElseThrow(() -> new ComputedExpression.ExpressionException(
                            "the record named by " + referenceField + " is not there"));
            if (parent.containsKey(targetField)) {
                return parent.get(targetField);
            }
            for (Map.Entry<String, Object> entry : parent.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(targetField)) {
                    return entry.getValue();
                }
            }
            return null;
        };
    }

    /** True when {@code expression} names the acting user, i.e. needs this evaluator's scope. */
    public static boolean referencesUser(String expression) {
        return expression != null && expression.contains("$user");
    }

    /**
     * The record fields {@code expression} compares with the acting user -- the ones that say WHO may:
     * {@code requesterId != $user.id}, {@code $user.id == recipient}, {@code $user.roles.contains(requiredRole)}.
     * A lifecycle guard reads them from the record as it was too, so a save cannot name its own judge. A field the
     * expression only reads about the record ({@code reason != null}) is not one. A lambda hides its body from
     * this walk, so a predicate holding one gives every name the expression reads.
     */
    public static Set<String> fieldsComparedWithUser(String expression) {
        Set<String> fields = new LinkedHashSet<>();
        if (!referencesUser(expression)) {
            return fields;
        }
        try {
            collectPredicates(expression, ComputedExpression.toPortableTree(expression), fields);
        } catch (ComputedExpression.ExpressionException malformed) {
            // evaluate() refuses such an expression whatever the row holds.
        }
        return fields;
    }

    /** Splits on {@code && || !}; each predicate left that names the user gives its record fields. */
    private static void collectPredicates(String expression, Map<?, ?> node, Set<String> fields) {
        Object op = node.get("op");
        if ("bin".equals(node.get("k")) && ("&&".equals(op) || "||".equals(op))) {
            collectPredicates(expression, (Map<?, ?>) node.get("l"), fields);
            collectPredicates(expression, (Map<?, ?>) node.get("r"), fields);
        } else if ("un".equals(node.get("k")) && "!".equals(op)) {
            collectPredicates(expression, (Map<?, ?>) node.get("a"), fields);
        } else {
            Set<String> read = new LinkedHashSet<>();
            if (readNames(node, read)) {
                ComputedExpression.usage(expression).references().forEach(name -> addField(name, fields));
            } else if (read.stream().anyMatch(name -> name.startsWith("$user"))) {
                read.forEach(name -> addField(name, fields));
            }
        }
    }

    /** Collects the names under {@code node}; true when a lambda is among them. */
    private static boolean readNames(Object node, Set<String> names) {
        boolean lambda = false;
        if (node instanceof Map<?, ?> map) {
            if ("var".equals(map.get("k"))) {
                names.add(String.valueOf(map.get("name")));
            }
            lambda = "lambda".equals(map.get("k"));
            for (Object child : map.values()) {
                lambda |= readNames(child, names);
            }
        } else if (node instanceof List<?> list) {
            for (Object child : list) {
                lambda |= readNames(child, names);
            }
        }
        return lambda;
    }

    private static void addField(String name, Set<String> fields) {
        if (!name.startsWith("$")) {
            int dot = name.indexOf('.');
            fields.add(dot < 0 ? name : name.substring(0, dot));
        }
    }

    /**
     * SEC-16: backs {@code parentField('<referenceField>', '<targetField>')} in access rules, concept invariants and
     * default expressions -- the value of {@code targetField} on the row that {@code referenceField} of the row under
     * evaluation points at. Throws {@link ComputedExpression.ExpressionException} when there is no such parent, which
     * {@link #evaluate} turns into a denial (fail closed).
     */
    @FunctionalInterface
    public interface ParentFields {
        Object read(Map<String, Object> row, String referenceField, String targetField);
    }

    public static boolean evaluate(String expression, Map<String, Object> recordData, ExecutionContext context) {
        return evaluate(expression, recordData, context, null);
    }

    public static boolean evaluate(
            String expression, Map<String, Object> recordData, ExecutionContext context, ParentFields parents) {
        Map<String, Object> scope = new LinkedHashMap<>(recordData == null ? Map.of() : recordData);
        ExecutionContext effectiveContext = context == null ? ExecutionContext.anonymous() : context;
        scope.put("$user.id", effectiveContext.actorId());
        scope.put("$user.actorId", effectiveContext.actorId());
        scope.put("$user.tenantId", effectiveContext.tenantId());
        // Role names are case-insensitive identifiers platform-wide (ExecutionContext upper-cases
        // them), so a model's natural $user.roles.contains('Staff') must match a STAFF actor.
        SortedSet<String> roles = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        roles.addAll(effectiveContext.roles());
        scope.put("$user.roles", roles);
        // #37: lets a rule admit the cron scheduler (and seeding) without naming its actor id.
        scope.put("$user.isSystem", ExecutionContext.isSystem(effectiveContext));
        try {
            // REG-285: a $-name this scope does not bind would evaluate as null and the rule would
            // still answer (`ownerId == $user.idd` grants every unowned row). Validation refuses it;
            // a model that bypassed validation is denied here rather than answered.
            if (UserReferences.firstUnbound(expression) != null) {
                return false;
            }
            return ComputedExpression.evaluateBoolean(expression, scope, registryFor(parents));
        } catch (ComputedExpression.ExpressionException malformed) {
            // Fail closed: SemanticValidator already rejects a malformed rule at model-compile time,
            // so reaching this at runtime means something bypassed validation (e.g. a hand-edited
            // compiled model); denying is the only safe default.
            return false;
        }
    }
}
