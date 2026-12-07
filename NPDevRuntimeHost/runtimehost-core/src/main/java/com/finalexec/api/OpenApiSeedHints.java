package com.finalexec.api;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledConceptAccess;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledInvariant;
import com.npdev.dsl.v1.compiled.CompiledOrigin;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Facts a client that INVENTS records over this API (Mockuper) needs and that the app already knows, published in the document so the
 * client derives its whole plan from the document alone (seeds plan, X7 to X10): which pack a concept belongs to, which roles may
 * write it, the invariants whose shape a generator can respect, and the domain type of a field. Nothing here is a secret and nothing
 * is example data (the document is served without authentication): role names are already in the lifecycle extension, an invariant is
 * published only when it has one of the four shapes below, and its expression text is never published.
 *
 * <ul>
 *   <li>{@link #PACK_EXTENSION} on a concept schema: the id of the pack that declared the concept; {@link #PACKS_EXTENSION} in
 *       {@code info}: every pack the app uses, with its version.</li>
 *   <li>{@link #ACCESS_EXTENSION} on a concept schema: {@code write: {roles, conditionalRoles}}. {@code roles} may write any row (a term
 *       that is nothing but the role test); {@code conditionalRoles} only the rows an extra condition lets them (an owner, a state). A
 *       role never appears in both. Absent when the write rule names no role.</li>
 *   <li>{@link #INVARIANTS_EXTENSION} on a concept schema: {@code order} (later >= earlier, with the null guards), {@code distinct}
 *       (a != b), {@code stateLimit} (field is one of the values unless a second field is set), {@code oneSideZero} (a == 0 || b == 0).</li>
 *   <li>{@link #DOMAIN_EXTENSION} on a field: the name of its domain type.</li>
 * </ul>
 */
final class OpenApiSeedHints {

    static final String PACK_EXTENSION = "x-npdev-pack";
    static final String PACKS_EXTENSION = "x-npdev-packs";
    static final String ACCESS_EXTENSION = "x-npdev-access";
    static final String INVARIANTS_EXTENSION = "x-npdev-invariants";
    static final String DOMAIN_EXTENSION = "x-npdev-domain";

    private static final Pattern ROLE_TEST =
            Pattern.compile("\\$user\\.roles\\.contains\\(\\s*(?:'([^']+)'|\"([^\"]+)\")\\s*\\)");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_]\\w*");
    private static final Pattern ORDER_TAIL = Pattern.compile("(\\w+)\\s*(>=|>|<=|<)\\s*(\\w+)");
    private static final Pattern DISTINCT_TAIL = Pattern.compile("(\\w+)\\s*!=\\s*(\\w+)");
    private static final Pattern NULL_GUARD = Pattern.compile("(\\w+)\\s*==\\s*null");
    private static final Pattern STATE_TEST = Pattern.compile("(\\w+)\\s*==\\s*'([^']*)'");
    private static final Pattern NOT_EMPTY = Pattern.compile("(\\w+)\\s*!=\\s*null");
    private static final Pattern ZERO_TEST = Pattern.compile("(\\w+)\\s*==\\s*0");

    private OpenApiSeedHints() {
    }

    /** Adds the pack, access and invariant extensions of one concept to its component schema. */
    static void addConceptHints(CompiledConcept concept, Map<String, Object> schema) {
        String pack = packId(concept.getOrigin());
        if (pack != null) {
            schema.put(PACK_EXTENSION, pack);
        }
        Map<String, Object> access = access(concept.getAccess());
        if (access != null) {
            schema.put(ACCESS_EXTENSION, access);
        }
        Set<String> fieldNames = new HashSet<>();
        for (CompiledField field : concept.getFieldsInDeclaredOrder()) {
            fieldNames.add(field.getName());
        }
        List<Object> invariants = invariants(concept.getInvariants(), fieldNames);
        if (!invariants.isEmpty()) {
            schema.put(INVARIANTS_EXTENSION, invariants);
        }
    }

    static String packId(CompiledOrigin origin) {
        return origin == null || origin.packId() == null || origin.packId().isBlank() ? null : origin.packId();
    }

    /** {@code [{id, version}]} of every pack that contributed a concept, sorted by id (first version seen wins; one app has one per id). */
    static List<Object> packsOf(Collection<CompiledOrigin> origins) {
        Map<String, String> byId = new TreeMap<>();
        for (CompiledOrigin origin : origins) {
            String id = packId(origin);
            if (id != null) {
                byId.putIfAbsent(id, origin.packVersion() == null ? "" : origin.packVersion());
            }
        }
        List<Object> out = new ArrayList<>();
        byId.forEach((id, version) -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", id);
            entry.put("version", version);
            out.add(entry);
        });
        return out;
    }

    // ------------------------------------------------------------------ access

    /** {@code {write: {roles?, conditionalRoles?}}}, or {@code null} when the write rule names no role. */
    static Map<String, Object> access(CompiledConceptAccess access) {
        if (access == null || access.getWrite() == null || access.getWrite().isBlank()) {
            return null;
        }
        Set<String> any = new LinkedHashSet<>();
        Set<String> conditional = new LinkedHashSet<>();
        collectRoles(access.getWrite(), any, conditional);
        conditional.removeAll(any);
        if (any.isEmpty() && conditional.isEmpty()) {
            return null;
        }
        Map<String, Object> write = new LinkedHashMap<>();
        if (!any.isEmpty()) {
            write.put("roles", List.copyOf(any));
        }
        if (!conditional.isEmpty()) {
            write.put("conditionalRoles", List.copyOf(conditional));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("write", write);
        return out;
    }

    /**
     * Reads {@code A || B && cond || (C || D)}: a term that is only a role test makes that role unconditional; a term that is a role
     * test AND something else makes it conditional; any other term ({@code $user.isSystem}, a row test) names no role. {@code &&} binds
     * tighter than {@code ||}, parentheses group.
     */
    private static void collectRoles(String expression, Set<String> any, Set<String> conditional) {
        for (String term : splitTopLevel(expression, "||")) {
            String inner = stripOuterParens(term);
            if (splitTopLevel(inner, "||").size() > 1) {
                collectRoles(inner, any, conditional);
                continue;
            }
            List<String> roles = new ArrayList<>();
            boolean onlyRoles = true;
            for (String conjunct : splitTopLevel(inner, "&&")) {
                String group = stripOuterParens(conjunct);
                String role = singleRole(group);
                if (role != null) {
                    roles.add(role);
                    continue;
                }
                onlyRoles = false;
                if (splitTopLevel(group, "||").size() > 1) {   // (A || B) && condition: both roles, each only under the condition
                    Set<String> nested = new LinkedHashSet<>();
                    collectRoles(group, nested, nested);
                    roles.addAll(nested);
                }
            }
            if (!roles.isEmpty()) {
                (onlyRoles && roles.size() == 1 ? any : conditional).addAll(roles);
            }
        }
    }

    private static String singleRole(String text) {
        Matcher matcher = ROLE_TEST.matcher(text);
        if (!matcher.matches()) {
            return null;
        }
        return matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
    }

    /** Splits on {@code operator} at parenthesis depth 0, outside quotes; every part trimmed. */
    static List<String> splitTopLevel(String expression, String operator) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        char quote = 0;
        int start = 0;
        for (int i = 0; i < expression.length(); i++) {
            char c = expression.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (depth == 0 && expression.startsWith(operator, i)) {
                parts.add(expression.substring(start, i).trim());
                i += operator.length() - 1;
                start = i + 1;
            }
        }
        parts.add(expression.substring(start).trim());
        return parts;
    }

    /** {@code ((a || b))} to {@code a || b}; a text whose first parenthesis closes before the end is left alone. */
    static String stripOuterParens(String text) {
        String current = text.trim();
        while (current.length() >= 2 && current.charAt(0) == '(' && current.charAt(current.length() - 1) == ')') {
            int depth = 0;
            boolean wraps = true;
            char quote = 0;
            for (int i = 0; i < current.length(); i++) {
                char c = current.charAt(i);
                if (quote != 0) {
                    if (c == quote) {
                        quote = 0;
                    }
                    continue;
                }
                if (c == '\'' || c == '"') {
                    quote = c;
                } else if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    depth--;
                    if (depth == 0 && i < current.length() - 1) {
                        wraps = false;
                        break;
                    }
                }
            }
            if (!wraps) {
                break;
            }
            current = current.substring(1, current.length() - 1).trim();
        }
        return current;
    }

    // ------------------------------------------------------------------ invariants

    static List<Object> invariants(List<CompiledInvariant> invariants, Set<String> fieldNames) {
        List<Object> out = new ArrayList<>();
        if (invariants == null) {
            return out;
        }
        for (CompiledInvariant invariant : invariants) {
            if (!"expression".equalsIgnoreCase(invariant.getType()) || invariant.getExpression() == null) {
                continue;
            }
            Map<String, Object> shape = recognize(invariant.getExpression(), fieldNames);
            if (shape == null) {
                continue;
            }
            String ref = invariant.getRef();   // the invariant's name; an unnamed one carries its own expression text, which is not published
            if (ref != null && IDENTIFIER.matcher(ref).matches()) {
                shape.put("ref", ref);
            }
            out.add(shape);
        }
        out.sort(Comparator.comparing(String::valueOf));
        return out;
    }

    /** One of the four shapes, or {@code null}. */
    static Map<String, Object> recognize(String expression, Set<String> fieldNames) {
        List<String> parts = splitTopLevel(expression.trim(), "||");
        Map<String, Object> shape = order(parts, fieldNames);
        if (shape == null) {
            shape = distinct(parts, fieldNames);
        }
        if (shape == null) {
            shape = stateLimit(parts, fieldNames);
        }
        if (shape == null) {
            shape = oneSideZero(parts, fieldNames);
        }
        return shape;
    }

    /** {@code [x == null ||]* later >= earlier} over two fields (also {@code >}, {@code <=}, {@code <}); guards name only those two. */
    private static Map<String, Object> order(List<String> parts, Set<String> fieldNames) {
        Matcher tail = ORDER_TAIL.matcher(parts.get(parts.size() - 1));
        if (!tail.matches()) {
            return null;
        }
        boolean greater = tail.group(2).startsWith(">");
        String later = greater ? tail.group(1) : tail.group(3);
        String earlier = greater ? tail.group(3) : tail.group(1);
        if (!fieldNames.contains(later) || !fieldNames.contains(earlier) || later.equals(earlier)) {
            return null;
        }
        List<String> guards = nullGuards(parts.subList(0, parts.size() - 1), Set.of(later, earlier));
        if (guards == null) {
            return null;
        }
        Map<String, Object> shape = new LinkedHashMap<>();
        shape.put("kind", "order");
        shape.put("later", later);
        shape.put("earlier", earlier);
        shape.put("strict", tail.group(2).length() == 1);
        shape.put("nullGuards", guards);
        return shape;
    }

    /** {@code [x == null ||]* a != b} over two fields. */
    private static Map<String, Object> distinct(List<String> parts, Set<String> fieldNames) {
        Matcher tail = DISTINCT_TAIL.matcher(parts.get(parts.size() - 1));
        if (!tail.matches()) {
            return null;
        }
        String a = tail.group(1);
        String b = tail.group(2);
        if (!fieldNames.contains(a) || !fieldNames.contains(b) || a.equals(b)) {
            return null;
        }
        List<String> guards = nullGuards(parts.subList(0, parts.size() - 1), Set.of(a, b));
        if (guards == null) {
            return null;
        }
        Map<String, Object> shape = new LinkedHashMap<>();
        shape.put("kind", "distinct");
        shape.put("a", a);
        shape.put("b", b);
        shape.put("nullGuards", guards);
        return shape;
    }

    /** {@code F == 'A' || F == 'B' || X != null}: while {@code needs} is empty only the listed values of {@code field} are valid. */
    private static Map<String, Object> stateLimit(List<String> parts, Set<String> fieldNames) {
        if (parts.size() < 2) {
            return null;
        }
        Matcher last = NOT_EMPTY.matcher(parts.get(parts.size() - 1));
        if (!last.matches() || !fieldNames.contains(last.group(1))) {
            return null;
        }
        String field = null;
        List<String> values = new ArrayList<>();
        for (String part : parts.subList(0, parts.size() - 1)) {
            Matcher state = STATE_TEST.matcher(part);
            if (!state.matches() || (field != null && !field.equals(state.group(1)))) {
                return null;
            }
            field = state.group(1);
            values.add(state.group(2));
        }
        if (field == null || !fieldNames.contains(field)) {
            return null;
        }
        Map<String, Object> shape = new LinkedHashMap<>();
        shape.put("kind", "stateLimit");
        shape.put("field", field);
        shape.put("values", values);
        shape.put("needs", last.group(1));
        return shape;
    }

    /** {@code A == 0 || B == 0}: a row is one side or the other (an earning or a deduction). */
    private static Map<String, Object> oneSideZero(List<String> parts, Set<String> fieldNames) {
        if (parts.size() != 2) {
            return null;
        }
        Matcher first = ZERO_TEST.matcher(parts.get(0));
        Matcher second = ZERO_TEST.matcher(parts.get(1));
        if (!first.matches() || !second.matches() || !fieldNames.contains(first.group(1)) || !fieldNames.contains(second.group(1))) {
            return null;
        }
        Map<String, Object> shape = new LinkedHashMap<>();
        shape.put("kind", "oneSideZero");
        shape.put("fields", List.of(first.group(1), second.group(1)));
        return shape;
    }

    /** The fields named by {@code X == null} guards, or {@code null} when a guard is something else or names a field outside {@code allowed}. */
    private static List<String> nullGuards(List<String> guards, Set<String> allowed) {
        List<String> out = new ArrayList<>();
        for (String guard : guards) {
            Matcher matcher = NULL_GUARD.matcher(guard);
            if (!matcher.matches() || !allowed.contains(matcher.group(1))) {
                return null;
            }
            out.add(matcher.group(1));
        }
        return out;
    }
}
