package com.npdev.dsl.v1.validation;

import com.npdev.dsl.v1.ast.FieldAst;
import com.npdev.dsl.v1.ast.InvariantAst;
import com.npdev.dsl.v1.expr.ComputedExpression;
import com.npdev.dsl.v1.expr.ExprType;
import com.npdev.dsl.v1.expr.ExpressionTypeChecker;
import com.npdev.dsl.v1.expr.RuleFunctions;
import com.npdev.dsl.v1.expr.UserReferences;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * A rule is enforced or it is refused here. A rule the running app cannot read (syntax, unknown function, a
 * function used wrong) refuses every write it guards; a name the app never has (a typo, {@code $user} in an
 * invariant) reads as empty, so the rule silently passes. Every name and call is checked at every position of the
 * expression.
 */
final class RuleExpressionValidation {

    private static final String WRITE_A_RULE = "; a rule the app cannot read would refuse every write";

    /** Value forms that are never true or false, whatever their arguments. */
    private static final Set<String> NOT_A_CONDITION = Set.of("sum", "map", "filter");

    private static final Set<String> COUNTING = Set.of("count", "avg", "countDistinct", "total");

    private static final Pattern DOTTED_ALLOWED_TYPE = Pattern.compile("object|array", Pattern.CASE_INSENSITIVE);

    private RuleExpressionValidation() {
    }

    /**
     * A concept's {@code type: expression} invariant.
     *
     * @return false when the expression cannot be read at all, so the caller's other checks would say nothing useful
     */
    static boolean invariant(String entityName, InvariantAst inv, List<FieldAst> fields, List<String> errors) {
        String expression = inv.getExpression();
        String name = inv.getName() == null || inv.getName().isBlank() ? "expression" : inv.getName().trim();
        String here = "Entity " + entityName + " invariant " + name + ": ";
        ComputedExpression.Usage usage = read(here, expression, errors);
        if (usage == null) {
            return false;
        }
        Set<String> offered = new java.util.HashSet<>(RuleFunctions.INVARIANT);
        offered.add(RuleFunctions.PARENT_FIELD); // ParentFieldValidation checks its arguments
        calls(here, usage, offered, "an invariant", expression, errors);
        conflictArguments(here, ComputedExpression.toPortableTree(expression), expression, errors);
        for (String reference : usage.references()) {
            if (reference.startsWith("$")) {
                errors.add(here + "uses '" + reference + "', which an invariant never has: it sees only the row being"
                        + " saved, and it also runs for seeds, imports and flows, where there may be no user, in '"
                        + expression + "' -- suggestedFix: say who may do it with a lifecycle transition guard"
                        + " (\"guard\": \"$user.roles.contains('Manager')\") or with the concept's access.write");
                continue;
            }
            field(here, reference, fields, expression, errors);
        }
        condition(here, expression, errors);
        // Field names the author listed beside the expression ("fields": [...]); those the parser took FROM the
        // expression are covered above.
        for (String declared : inv.getFields() == null ? List.<String>of() : inv.getFields()) {
            if (declared != null && !expression.contains(declared)) {
                field(here, declared, fields, expression, errors);
            }
        }
        return true;
    }

    /** A lifecycle transition's {@code guard}: a condition over the row's fields and {@code $user}. */
    static void guard(String entityName, String from, String to, String guard, Map<String, FieldAst> fieldsByName,
                      List<String> errors) {
        String here = "Entity " + entityName + " lifecycle transition " + from + " -> " + to + ": guard ";
        ComputedExpression.Usage usage;
        try {
            usage = ComputedExpression.usage(guard);
        } catch (ComputedExpression.ExpressionException broken) {
            errors.add(here + "uses an unsupported expression format: it cannot be read (" + broken.getMessage()
                    + "): '" + guard + "' -- suggestedFix: write the guard as one condition, for example"
                    + " $user.roles.contains('Manager') || total <= 5000");
            return;
        }
        List<FieldAst> fields = List.copyOf(fieldsByName.values());
        calls(here, usage, RuleFunctions.ACTING_USER, "a guard", guard, errors);
        for (String reference : usage.references()) {
            if (!reference.startsWith("$")) {
                field(here, reference, fields, guard, errors);
            } else if (!UserReferences.BOUND.contains(reference)) {
                // REG-285: an unbound $-name reads as null, so the guard would still answer.
                errors.add(here + "references '" + reference + "', which is not a value the acting user has (allowed: "
                        + UserReferences.BOUND_SORTED + ") -- suggestedFix: use one of those, or a role check"
                        + " $user.roles.contains('Role')");
            }
        }
        for (String problem : ExpressionTypeChecker.check(guard, TypedExpressionValidation.scopeOf(fields),
                ExpressionTypeChecker.Expected.BOOLEAN, false)) {
            errors.add(here + problem + " -- suggestedFix: a guard is a condition that is true or false");
        }
        condition(here, guard, errors);
    }

    /**
     * An access rule's calls (its names are checked by {@code ConceptValidation}); it may also read a referenced
     * record.
     */
    static void accessCalls(String here, ComputedExpression.Usage usage, String expression, List<String> errors) {
        Set<String> allowed = new java.util.HashSet<>(RuleFunctions.ACTING_USER);
        allowed.add(RuleFunctions.PARENT_FIELD); // ParentFieldValidation says where it may be used
        calls(here, usage, allowed, "an access rule", expression, errors);
    }

    /**
     * An aggregate invariant: the draft being committed -- the root's fields and each collection's rows.
     *
     * @param collections dotted collection path to the fields its rows carry
     */
    static void aggregateInvariant(String here, String expression, List<FieldAst> rootFields,
                                   Map<String, List<FieldAst>> collections, List<String> errors) {
        String prefix = here + ": ";
        ComputedExpression.Usage usage = read(prefix, expression, errors);
        if (usage == null) {
            return;
        }
        calls(prefix, usage, RuleFunctions.INVARIANT, "an aggregate invariant", expression, errors);
        for (String reference : usage.references()) {
            if (reference.startsWith("$")) {
                errors.add(prefix + "uses '" + reference + "', which an invariant never has: it sees only the draft"
                        + " being committed, in '" + expression + "' -- suggestedFix: say who may commit with the"
                        + " concept's access.write or a lifecycle transition guard");
                continue;
            }
            int dot = reference.indexOf('.');
            String root = dot < 0 ? reference : reference.substring(0, dot);
            if (!collections.containsKey(root)) {
                field(prefix, reference, rootFields, expression, errors);
            }
        }
        for (ComputedExpression.ItemReference item : usage.itemReferences()) {
            List<FieldAst> rowFields = collections.get(item.collection());
            int dot = item.field().indexOf('.');
            String root = dot < 0 ? item.field() : item.field().substring(0, dot);
            if (rowFields != null && !collections.containsKey(item.collection() + "." + root)) {
                field(prefix, item.field(), rowFields, expression, errors);
            }
        }
        condition(prefix, expression, errors);
    }

    private static ComputedExpression.Usage read(String here, String expression, List<String> errors) {
        try {
            return ComputedExpression.usage(expression);
        } catch (ComputedExpression.ExpressionException broken) {
            errors.add(here + "the expression cannot be read (" + broken.getMessage() + "): '" + expression
                    + "' -- suggestedFix: fix the syntax" + WRITE_A_RULE);
            return null;
        }
    }

    private static void calls(String here, ComputedExpression.Usage usage, Set<String> allowed, String context,
                              String expression, List<String> errors) {
        for (ComputedExpression.CallSite call : usage.calls()) {
            String name = call.name();
            if (!allowed.contains(name)) {
                errors.add(here + "calls unknown function '" + name + "' in '" + expression + "': " + context
                        + " has no such function -- suggestedFix: " + instead(name, allowed));
                continue;
            }
            RuleFunctions.Form form = RuleFunctions.INVARIANT_FORMS.get(name);
            int given = call.lambdaArguments().size();
            if (form != null) {
                boolean lambdaWrong = false;
                for (int i = 0; i < given; i++) {
                    lambdaWrong |= call.lambdaArguments().get(i) != (form.lambda() && i == 1);
                }
                if (given < form.minArguments() || given > form.maxArguments() || lambdaWrong) {
                    errors.add(here + "'" + name + "' is used wrong in '" + expression + "' -- suggestedFix: write it "
                            + form.written() + WRITE_A_RULE);
                } else if ("matches".equals(name) && call.textArguments().get(1) != null) {
                    regex(here, call.textArguments().get(1), expression, errors);
                }
            } else if ("filter".equals(name) || "map".equals(name)) {
                if (given != 2 || call.lambdaArguments().get(0) || !call.lambdaArguments().get(1)) {
                    errors.add(here + "'" + name + "' is used wrong in '" + expression + "' -- suggestedFix: write it "
                            + name + "(list, x => ...)" + WRITE_A_RULE);
                }
            } else if (call.lambdaArguments().contains(Boolean.TRUE)) {
                errors.add(here + "'" + name + "' takes no 'x => ...' argument in '" + expression
                        + "' -- suggestedFix: pass a value" + WRITE_A_RULE);
            }
        }
    }

    private static void regex(String here, String pattern, String expression, List<String> errors) {
        try {
            Pattern.compile(pattern);
        } catch (PatternSyntaxException broken) {
            errors.add(here + "'matches' has a regular expression that cannot be read (" + broken.getDescription()
                    + ") in '" + expression + "' -- suggestedFix: fix the pattern");
        }
    }

    /**
     * {@code conflicts()} looks fields up by name on other rows, so every argument is a field name written without
     * quotes; the first one may also be a list of them, {@code [nurseId, pharmacistId]}. Anything else would refuse
     * every write at runtime. {@code node} is {@link ComputedExpression#toPortableTree}'s view.
     */
    private static void conflictArguments(String here, Object node, String expression, List<String> errors) {
        if (node instanceof List<?> items) {
            items.forEach(item -> conflictArguments(here, item, expression, errors));
            return;
        }
        if (!(node instanceof Map<?, ?> map)) {
            return;
        }
        if ("call".equals(map.get("k")) && ("conflicts".equals(map.get("name"))
                || "overlapsProvider".equals(map.get("name")))) {
            List<?> args = (List<?>) map.get("args");
            for (int i = 0; i < args.size(); i++) {
                Map<?, ?> arg = (Map<?, ?>) args.get(i);
                List<?> names = i == 0 && "list".equals(arg.get("k")) ? (List<?>) arg.get("items") : List.of(arg);
                Set<Object> seen = new java.util.HashSet<>();
                boolean fieldsOnly = !names.isEmpty() && names.stream()
                        .allMatch(name -> "var".equals(((Map<?, ?>) name).get("k")));
                if (!fieldsOnly || !names.stream().allMatch(name -> seen.add(((Map<?, ?>) name).get("name")))) {
                    errors.add(here + "'" + map.get("name") + "' takes field names, each once and without quotes, in '"
                            + expression + "' -- suggestedFix: write " + map.get("name") + "(resourceId, startsAt,"
                            + " durationMinutes, id), or " + map.get("name") + "([nurseId, pharmacistId], startsAt,"
                            + " durationMinutes, id) to hold one person across both fields" + WRITE_A_RULE);
                    return;
                }
            }
        }
        map.values().forEach(value -> conflictArguments(here, value, expression, errors));
    }

    private static String instead(String name, Set<String> allowed) {
        if (COUNTING.contains(name) && allowed.contains("matches")) {
            return "to count or total child rows, declare a rollups[] field on this concept and write the rule on"
                    + " that field";
        }
        String close = closest(name, allowed);
        if (close != null) {
            return "did you mean '" + close + "'?";
        }
        if (RuleFunctions.INVARIANT_FORMS.containsKey(name)) {
            return "'" + name + "' works in a concept invariant only; declare it under concepts[].invariants";
        }
        return "use a standard-library function (docs/EXPRESSIONS.md)"
                + (allowed.contains("matches") ? " or matches, uniqueBy, all, exists, sum" : "");
    }

    /** A rule is true or false; a list or a sum never is, and at runtime that refuses every write. */
    private static void condition(String here, String expression, List<String> errors) {
        Map<String, Object> top = ComputedExpression.toPortableTree(expression);
        if ("call".equals(top.get("k")) && NOT_A_CONDITION.contains(String.valueOf(top.get("name")))) {
            errors.add(here + "must evaluate to a boolean: '" + expression + "' is a " + top.get("name")
                    + "() result -- suggestedFix: compare it with a value" + WRITE_A_RULE);
        }
    }

    /**
     * A field name, spelled as declared: some write paths look it up by exact name. A dotted path reads inside an
     * object or a list; a rule never follows a reference to another record.
     */
    private static void field(String here, String reference, List<FieldAst> fields, String expression,
                              List<String> errors) {
        int dot = reference.indexOf('.');
        String root = dot < 0 ? reference : reference.substring(0, dot);
        Map<String, FieldAst> byName = new LinkedHashMap<>();
        for (FieldAst candidate : fields) {
            byName.put(candidate.getName(), candidate);
        }
        FieldAst found = byName.get(root);
        if (found == null) {
            String other = byName.keySet().stream().filter(name -> name.equalsIgnoreCase(root)).findFirst()
                    .orElseGet(() -> closest(root, byName.keySet()));
            errors.add(here + "references unknown field " + reference + " in '" + expression + "' -- suggestedFix: "
                    + (other == null
                            ? "name a field of this concept (" + String.join(", ", byName.keySet()) + ")"
                            : "did you mean '" + other + "'? Field names in a rule are spelled exactly as declared"));
            return;
        }
        if (dot >= 0 && (found.getType() == null || !DOTTED_ALLOWED_TYPE.matcher(found.getType().trim()).matches())) {
            errors.add(here + "references " + reference + " in '" + expression + "', but " + root + " is a "
                    + found.getType() + " field: a rule sees only the row being saved, not inside another record"
                    + " -- suggestedFix: copy the value you need onto this concept, or check " + root + " itself");
        }
    }

    /** The one candidate within two edits of {@code name}, or null. */
    private static String closest(String name, Set<String> candidates) {
        String wanted = name.toLowerCase(Locale.ROOT);
        List<String> best = new ArrayList<>();
        int bestDistance = 3;
        for (String candidate : candidates) {
            int distance = distance(wanted, candidate.toLowerCase(Locale.ROOT));
            if (distance < bestDistance) {
                bestDistance = distance;
                best.clear();
            }
            if (distance == bestDistance) {
                best.add(candidate);
            }
        }
        return best.size() == 1 && bestDistance < Math.max(2, wanted.length() / 2) ? best.get(0) : null;
    }

    private static int distance(String a, String b) {
        int[] row = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            row[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            int diagonal = row[0];
            row[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int above = row[j];
                row[j] = Math.min(Math.min(row[j] + 1, row[j - 1] + 1),
                        diagonal + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
                diagonal = above;
            }
        }
        return row[b.length()];
    }
}
