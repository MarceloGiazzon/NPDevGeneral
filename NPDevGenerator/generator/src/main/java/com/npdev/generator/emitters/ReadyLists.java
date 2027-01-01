package com.npdev.generator.emitters;

import com.npdev.dsl.v1.compiled.CompiledConcept;
import com.npdev.dsl.v1.compiled.CompiledField;
import com.npdev.dsl.v1.compiled.CompiledQuery;
import com.npdev.dsl.v1.compiled.CompiledQueryParameter;
import com.npdev.dsl.v1.compiled.DisplayLabels;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The ready lists of a concept's list screen: every plain query of the concept that runs without input. The manifest
 * names them and the screen offers each as a choice beside the search box, so a list a person asked for ("running
 * low", "my visits") is never only an address nobody types.
 *
 * <p>Nothing here grants anything: {@code GET /api/queries/{name}} decides every time, as before. What this adds is
 * what the screen should not offer: a list is left out, or kept to the roles that may read the field, when it filters
 * or sorts by a field with its own read rule, because which rows it keeps would say something about values the person
 * is not shown.
 */
final class ReadyLists {

    private ReadyLists() {
    }

    /**
     * @param conceptsByName every concept of the app, to follow a path through a reference
     * @param reserved       query names the shell itself runs, which are not lists for a person
     * @return the manifest's {@code readyLists} for {@code concept}, empty when there is none
     */
    static List<Map<String, Object>> of(
            CompiledConcept concept, Map<String, CompiledConcept> conceptsByName,
            Collection<CompiledQuery> queries, Set<String> reserved) {
        Map<String, CompiledConcept> byLowerName = new LinkedHashMap<>();
        conceptsByName.forEach((name, value) -> byLowerName.put(lower(name), value));
        List<Map<String, Object>> lists = new ArrayList<>();
        for (CompiledQuery query : queries) {
            if (query.concept() == null || !query.concept().equalsIgnoreCase(concept.getName())
                    || query.isAggregate() || reserved.contains(query.name()) || !runsWithoutInput(query)) {
                continue;
            }
            Optional<List<List<String>>> rolesNeeded = rolesNeeded(concept, byLowerName, query);
            if (rolesNeeded.isEmpty()) {
                continue;
            }
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("query", query.name());
            node.put("label", label(query));
            if (!rolesNeeded.get().isEmpty()) {
                // The screen offers the list to who holds at least one role of every group.
                node.put("rolesNeeded", rolesNeeded.get());
            }
            if (!query.permissionRequirements().isEmpty()) {
                // Only the server can answer a permission: the screen asks it before offering the list.
                node.put("guarded", true);
            }
            if (query.limit() != null && query.limit() > 0) {
                node.put("limit", query.limit());
            }
            lists.add(node);
        }
        return lists;
    }

    /** The query's endpoint refuses a parameter with no value, so only a default lets the screen call it bare. */
    private static boolean runsWithoutInput(CompiledQuery query) {
        for (CompiledQueryParameter parameter : query.parameters()) {
            if (parameter.defaultExpression() == null || parameter.defaultExpression().isBlank()) {
                return false;
            }
        }
        return true;
    }

    private static String label(CompiledQuery query) {
        Object own = query.metadata().get("label");
        if (own instanceof String text && !text.isBlank()) {
            return text.trim();
        }
        String name = query.name();
        int sep = name.lastIndexOf("::");
        return DisplayLabels.humanize(sep < 0 ? name : name.substring(sep + 2));
    }

    /**
     * Empty when no screen should offer the query: it filters or sorts by a field nobody is shown, or by one whose
     * read rule depends on the record. Otherwise the groups of roles those fields ask for (none for most queries).
     */
    private static Optional<List<List<String>>> rolesNeeded(
            CompiledConcept concept, Map<String, CompiledConcept> byLowerName, CompiledQuery query) {
        Set<String> paths = new LinkedHashSet<>(pathsIn(query.where()));
        for (String order : query.orderBy()) {
            List<String> named = pathsIn(order);
            if (!named.isEmpty()) {
                paths.add(named.get(0)); // the rest is the direction
            }
        }
        Set<List<String>> groups = new LinkedHashSet<>();
        for (String path : paths) {
            CompiledConcept current = concept;
            for (String segment : path.split("\\.")) {
                CompiledField field = current == null ? null : field(current, segment);
                if (field == null) {
                    break;
                }
                String readRule = field.getAccess() == null ? null : field.getAccess().getRead();
                if (readRule != null && !readRule.isBlank()) {
                    Optional<List<String>> roles = LifecycleRoleGuard.anyRole(readRule);
                    if (roles.isEmpty()) {
                        return Optional.empty();
                    }
                    groups.add(roles.get());
                } else if (field.isSensitive()) {
                    return Optional.empty(); // sensitive with no read rule: left out of every answer
                }
                current = field.getReferenceTarget() == null ? null : byLowerName.get(lower(field.getReferenceTarget()));
            }
        }
        return Optional.of(new ArrayList<>(groups));
    }

    private static CompiledField field(CompiledConcept concept, String name) {
        for (CompiledField field : concept.getFieldsInDeclaredOrder()) {
            if (field.getName().equalsIgnoreCase(name)) {
                return field;
            }
        }
        return null;
    }

    /**
     * The names {@code expression} mentions outside quotes, dotted paths kept whole. Deliberately generous: a word that
     * is not a field is skipped by the caller, and {@code $user} / {@code $params} names are the caller's own values.
     */
    static List<String> pathsIn(String expression) {
        List<String> paths = new ArrayList<>();
        if (expression == null) {
            return paths;
        }
        char quote = 0;
        int i = 0;
        while (i < expression.length()) {
            char c = expression.charAt(i);
            if (quote != 0) {
                quote = c == quote ? 0 : quote;
                i++;
            } else if (c == '\'' || c == '"') {
                quote = c;
                i++;
            } else if (isNamePart(c) || c == '$') {
                int start = i;
                i++;
                while (i < expression.length() && (isNamePart(expression.charAt(i)) || expression.charAt(i) == '.')) {
                    i++;
                }
                String word = expression.substring(start, i);
                if (word.charAt(0) != '$' && !Character.isDigit(word.charAt(0))) {
                    paths.add(word);
                }
            } else {
                i++;
            }
        }
        return paths;
    }

    private static boolean isNamePart(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static String lower(String text) {
        return text.toLowerCase(Locale.ROOT);
    }
}
