package com.npdev.dsl.v1.expr;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Which functions each rule evaluator has. A rule that calls anything else is refused at validation: at runtime an
 * unknown function makes the rule unreadable, and an unreadable rule refuses every write it guards.
 *
 * <p>Twins that read these lists rather than repeating them: kernel {@code CelInvariantEngine} (invariants) and
 * {@code UserScopedExpressions} (lifecycle guards, access rules).
 */
public final class RuleFunctions {

    /**
     * One form only the invariant engine has: how many arguments it takes (the receiver of {@code a.f(b)} is the
     * first), whether the second must be a {@code item => ...} lambda, and how to write it.
     */
    public record Form(int minArguments, int maxArguments, boolean lambda, String written) {
    }

    /** The forms {@code CelInvariantEngine} has beside the standard library. */
    public static final Map<String, Form> INVARIANT_FORMS = invariantForms();

    /** The standard-library functions ({@code functions-stdlib.json}), every rule evaluator's common ground. */
    public static final Set<String> STDLIB = stdlib();

    /** What an invariant may call. */
    public static final Set<String> INVARIANT = union(STDLIB, INVARIANT_FORMS.keySet());

    /**
     * What a lifecycle guard or an access rule may call. Access rules, invariants and field defaults also have
     * {@link #PARENT_FIELD}; a guard does not.
     */
    public static final Set<String> ACTING_USER = STDLIB;

    public static final String PARENT_FIELD = "parentField";

    private RuleFunctions() {
    }

    private static Map<String, Form> invariantForms() {
        Map<String, Form> forms = new LinkedHashMap<>();
        forms.put("matches", new Form(2, 2, false, "field.matches('regex')"));
        forms.put("uniqueBy", new Form(2, 2, false, "list.uniqueBy(itemField)"));
        forms.put("all", new Form(2, 2, true, "list.all(x => condition)"));
        forms.put("exists", new Form(2, 2, true, "list.exists(x => condition)"));
        forms.put("sum", new Form(2, 2, false, "list.sum(itemField)"));
        // resourceField may be a list, [nurseId, pharmacistId]: a value in any of them may not appear in any of them
        // on an overlapping row.
        forms.put("conflicts", new Form(3, 4, false,
                "conflicts(resourceField, startsAtField, durationField[, idField]), where resourceField may be a list"
                        + " of fields [fieldA, fieldB]"));
        forms.put("overlapsProvider", new Form(3, 4, false,
                "overlapsProvider(resourceField, startsAtField, durationField[, idField]), where resourceField may be a"
                        + " list of fields [fieldA, fieldB]"));
        forms.put("scope.exists", new Form(3, 3, false, "scope.exists('Concept', 'field', valueField)"));
        return java.util.Collections.unmodifiableMap(forms);
    }

    private static Set<String> stdlib() {
        Set<String> names = new LinkedHashSet<>(StdlibRegistry.implementedNames("value"));
        names.addAll(StdlibRegistry.implementedNames("list"));
        return java.util.Collections.unmodifiableSet(names);
    }

    private static Set<String> union(Set<String> first, Set<String> second) {
        Set<String> out = new LinkedHashSet<>(first);
        out.addAll(second);
        return java.util.Collections.unmodifiableSet(out);
    }
}
