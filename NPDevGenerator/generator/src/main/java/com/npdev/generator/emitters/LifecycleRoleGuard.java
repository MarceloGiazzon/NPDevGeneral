package com.npdev.generator.emitters;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a screen can know about a lifecycle transition's guard. The browser cannot evaluate a guard that reads the
 * record, but a guard that only asks "does this person hold one of these roles" can be answered from /api/me, so the
 * screen offers a status change only to who may make it. Anything else is left unknown: the choice is offered and the
 * server, which alone decides, refuses it.
 */
final class LifecycleRoleGuard {

    private static final Pattern ROLE_ATOM =
            Pattern.compile("\\$user\\.roles\\.contains\\(\\s*(?:'([^'\\\\]*)'|\"([^\"\\\\]*)\")\\s*\\)");

    private LifecycleRoleGuard() {
    }

    /**
     * The roles of which holding any one satisfies {@code guard}, or empty when the guard says anything else (a record
     * field, a negation, an {@code &&}, a function).
     */
    static Optional<List<String>> anyRole(String guard) {
        if (guard == null || guard.isBlank()) {
            return Optional.empty();
        }
        List<String> roles = new ArrayList<>();
        return collect(guard.trim(), roles) ? Optional.of(roles) : Optional.empty();
    }

    /**
     * Roles without which {@code rule} cannot be true: whoever holds none of them is certainly refused. Empty when the
     * rule can be true for a person with no role (a record field alone, a negation, a function). It is not the whole
     * rule: holding one of the roles may still be refused by the rest of it.
     */
    static Optional<List<String>> requiredRoles(String rule) {
        if (rule == null || rule.isBlank()) {
            return Optional.empty();
        }
        String expression = rule.trim();
        List<String> either = splitTopLevel(expression, '|');
        if (either == null) {
            return Optional.empty();
        }
        if (either.size() > 1) {
            List<String> union = new ArrayList<>();
            for (String part : either) {
                Optional<List<String>> roles = requiredRoles(part);
                if (roles.isEmpty()) {
                    return Optional.empty();
                }
                roles.get().stream().filter(role -> !union.contains(role)).forEach(union::add);
            }
            return Optional.of(union);
        }
        List<String> all = splitTopLevel(expression, '&');
        if (all.size() > 1) {
            return all.stream().map(LifecycleRoleGuard::requiredRoles).flatMap(Optional::stream).findFirst();
        }
        if (expression.startsWith("(") && expression.endsWith(")")) {
            return requiredRoles(expression.substring(1, expression.length() - 1));
        }
        Matcher atom = ROLE_ATOM.matcher(expression);
        return atom.matches()
                ? Optional.of(List.of(atom.group(1) != null ? atom.group(1) : atom.group(2)))
                : Optional.empty();
    }

    private static boolean collect(String expression, List<String> roles) {
        List<String> parts = splitTopLevel(expression, '|');
        if (parts == null) {
            return false;
        }
        if (parts.size() > 1) {
            return parts.stream().allMatch(part -> collect(part.trim(), roles));
        }
        if (expression.startsWith("(") && expression.endsWith(")")) {
            return collect(expression.substring(1, expression.length() - 1).trim(), roles);
        }
        Matcher atom = ROLE_ATOM.matcher(expression);
        if (!atom.matches()) {
            return false;
        }
        roles.add(atom.group(1) != null ? atom.group(1) : atom.group(2));
        return true;
    }

    /**
     * The operands of the top-level {@code ||}s ({@code operator} '|') or {@code &&}s ('&'), or null when parentheses
     * or quotes do not balance, or a top-level {@code ?} (a choice or a fallback, which binds looser) is there.
     */
    private static List<String> splitTopLevel(String expression, char operator) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        char quote = 0;
        for (int i = 0; i < expression.length(); i++) {
            char c = expression.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                if (--depth < 0) {
                    return null;
                }
            } else if (c == '?' && depth == 0) {
                return null;
            } else if (c == operator && depth == 0 && i + 1 < expression.length() && expression.charAt(i + 1) == operator) {
                parts.add(expression.substring(start, i));
                start = i + 2;
                i++;
            }
        }
        if (depth != 0 || quote != 0) {
            return null;
        }
        parts.add(expression.substring(start));
        return parts;
    }
}
