package com.npdev.validator.portable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.networknt.schema.ValidationMessage;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * JSON Schema (draft 2020-12) checker that answers with the same messages, in the same order, as the networknt library the
 * Java validator uses. It knows only the keywords the NPDev schemas use; a new keyword is refused loudly, never ignored.
 */
public final class PortableSchema {
    private static final Set<String> NO_CHECK = Set.of("$schema", "$id", "$defs", "$comment", "title", "description",
            "default", "examples", "deprecated", "version", "then", "else");

    private interface Check {
        void run(JsonNode node, String at, Trail trail, List<ValidationMessage> out);
    }

    /** Where in the schema a check runs. Only the message of {@code not} shows it, so it becomes text only there. */
    private record Trail(Trail parent, String token, int index) {
        Trail then(String next) {
            return new Trail(this, next, 0);
        }

        Trail then(int next) {
            return new Trail(this, null, next);
        }

        @Override
        public String toString() {
            if (parent == null) {
                return "$";
            }
            return token == null ? parent + "[" + index + "]" : child(parent.toString(), token);
        }
    }

    private final class Node {
        private final JsonNode schema;
        private List<Check> checks;
        private String singleType;

        Node(JsonNode schema) {
            this.schema = schema;
        }

        void validate(JsonNode node, String at, Trail trail, List<ValidationMessage> out) {
            prepare();
            for (Check check : checks) {
                check.run(node, at, trail, out);
            }
        }

        List<ValidationMessage> validate(JsonNode node, String at, Trail trail) {
            List<ValidationMessage> out = new ArrayList<>();
            validate(node, at, trail, out);
            return out;
        }

        void prepare() {
            if (checks != null) {
                return;
            }
            List<Check> found = new ArrayList<>();
            if (schema.isBoolean()) {
                if (!schema.booleanValue()) {
                    throw new IllegalStateException("the portable validator does not support a `false` schema");
                }
                checks = found;
                return;
            }
            JsonNode properties = schema.get("properties");
            if (properties != null) {
                found.add(properties(properties));
            }
            for (Map.Entry<String, JsonNode> entry : schema.properties()) {
                if (!NO_CHECK.contains(entry.getKey()) && !"properties".equals(entry.getKey())) {
                    found.add(check(entry.getKey(), entry.getValue()));
                }
            }
            checks = found;
        }

        private Check check(String keyword, JsonNode value) {
            switch (keyword) {
                case "$ref":
                    Node target = reference(value.asText());
                    return (node, at, trail, out) -> target.validate(node, at, trail.then("$ref"), out);
                case "type":
                    return type(value);
                case "enum":
                    return enumeration(value);
                case "const":
                    return (node, at, trail, out) -> {
                        if (!sameNumberOrEqual(value, node)) {
                            out.add(message("const", at, node, "must be the constant value '" + value.asText() + "'"));
                        }
                    };
                case "required":
                    return required(value);
                case "additionalProperties":
                    return additionalProperties(value);
                case "propertyNames":
                    return propertyNames(new Node(value));
                case "items":
                    Node item = new Node(value);
                    return (node, at, trail, out) -> {
                        if (node.isArray()) {
                            Trail next = trail.then("items");
                            for (int i = 0; i < node.size(); i++) {
                                item.validate(node.get(i), at + "[" + i + "]", next, out);
                            }
                        }
                    };
                case "allOf":
                    List<Node> all = nodes(value);
                    return (node, at, trail, out) -> {
                        Trail next = trail.then("allOf");
                        for (int i = 0; i < all.size(); i++) {
                            all.get(i).validate(node, at, next.then(i), out);
                        }
                    };
                case "anyOf":
                    return anyOf(nodes(value));
                case "oneOf":
                    return oneOf(nodes(value));
                case "not":
                    Node refused = new Node(value);
                    return (node, at, trail, out) -> {
                        Trail next = trail.then("not");
                        if (refused.validate(node, at, next).isEmpty()) {
                            out.add(message("not", at, node, "must not be valid to the schema \"" + next + "\" : " + value));
                        }
                    };
                case "if":
                    return condition(new Node(value), optional("then"), optional("else"));
                case "pattern":
                    Pattern pattern = Pattern.compile(value.asText());
                    return (node, at, trail, out) -> {
                        if (node.isTextual() && !pattern.matcher(node.asText()).find()) {
                            out.add(message("pattern", at, node, "does not match the regex pattern " + value.asText()));
                        }
                    };
                case "minLength":
                    return (node, at, trail, out) -> {
                        if (node.isTextual() && length(node) < value.intValue()) {
                            out.add(message("minLength", at, node, "must be at least " + grouped(value) + " characters long"));
                        }
                    };
                case "maxLength":
                    return (node, at, trail, out) -> {
                        if (node.isTextual() && length(node) > value.intValue()) {
                            out.add(message("maxLength", at, node, "must be at most " + grouped(value) + " characters long"));
                        }
                    };
                case "minItems":
                    return (node, at, trail, out) -> {
                        if (node.isArray() && node.size() < value.intValue()) {
                            out.add(message("minItems", at, node, "must have at least " + grouped(value) + " items but found "
                                    + grouped(node.size())));
                        }
                    };
                case "maxItems":
                    return (node, at, trail, out) -> {
                        if (node.isArray() && node.size() > value.intValue()) {
                            out.add(message("maxItems", at, node, "must have at most " + grouped(value) + " items but found "
                                    + grouped(node.size())));
                        }
                    };
                case "minProperties":
                    return (node, at, trail, out) -> {
                        if (node.isObject() && node.size() < value.intValue()) {
                            out.add(message("minProperties", at, node, "must have at least " + grouped(value) + " properties"));
                        }
                    };
                case "minimum":
                    return (node, at, trail, out) -> {
                        if (node.isNumber() && compare(node, value) < 0) {
                            out.add(message("minimum", at, node, "must have a minimum value of " + value.asText()));
                        }
                    };
                case "maximum":
                    return (node, at, trail, out) -> {
                        if (node.isNumber() && compare(node, value) > 0) {
                            out.add(message("maximum", at, node, "must have a maximum value of " + value.asText()));
                        }
                    };
                case "uniqueItems":
                    return (node, at, trail, out) -> {
                        if (value.booleanValue() && node.isArray()) {
                            Set<JsonNode> seen = new HashSet<>();
                            for (JsonNode one : node) {
                                if (!seen.add(one)) {
                                    out.add(message("uniqueItems", at, node, "must have only unique items in the array"));
                                    return;
                                }
                            }
                        }
                    };
                default:
                    throw new IllegalStateException("the portable validator does not support the JSON Schema keyword '" + keyword
                            + "' yet: add it to PortableSchema");
            }
        }

        private Node optional(String keyword) {
            JsonNode value = schema.get(keyword);
            return value == null ? null : new Node(value);
        }

        private Check properties(JsonNode declared) {
            Map<String, Node> byName = new java.util.LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> entry : declared.properties()) {
                byName.put(entry.getKey(), new Node(entry.getValue()));
            }
            return (node, at, trail, out) -> {
                if (!node.isObject()) {
                    return;
                }
                Trail next = trail.then("properties");
                for (Map.Entry<String, Node> entry : byName.entrySet()) {
                    JsonNode value = node.get(entry.getKey());
                    if (value != null) {
                        entry.getValue().validate(value, child(at, entry.getKey()), next.then(entry.getKey()), out);
                    }
                }
            };
        }

        /** The compared number is cut to a whole one only when the schema says `integer`, as the library does. */
        private int compare(JsonNode node, JsonNode limit) {
            JsonNode type = schema.get("type");
            if (limit.isIntegralNumber() && type != null && "integer".equals(type.asText()) && !isBig(node)) {
                return Long.compare(node.asLong(), limit.asLong());
            }
            double value = node.doubleValue();
            if (Double.isInfinite(value)) {
                return value > 0 ? 1 : -1;
            }
            return node.decimalValue().compareTo(limit.decimalValue());
        }

        private Check type(JsonNode value) {
            if (value.isArray()) {
                StringBuilder names = new StringBuilder("[");
                for (JsonNode one : value) {
                    names.append(names.length() == 1 ? "" : ", ").append(one.asText());
                }
                String expected = names.append(']').toString();
                return (node, at, trail, out) -> {
                    for (JsonNode one : value) {
                        if (hasType(node, one.asText())) {
                            return;
                        }
                    }
                    out.add(wrongType(node, at, expected));
                };
            }
            singleType = value.asText();
            return (node, at, trail, out) -> {
                if (!hasType(node, singleType)) {
                    out.add(wrongType(node, at, singleType));
                }
            };
        }

        private Check additionalProperties(JsonNode value) {
            JsonNode declared = schema.get("properties");
            if (value.isBoolean()) {
                return (node, at, trail, out) -> {
                    if (value.booleanValue() || !node.isObject()) {
                        return;
                    }
                    for (Iterator<String> names = node.fieldNames(); names.hasNext();) {
                        String name = names.next();
                        if (!isDeclared(declared, name)) {
                            out.add(new ValidationMessage("additionalProperties", at, name, node, at + ": property '" + name
                                    + "' is not defined in the schema and the schema does not allow additional properties"));
                        }
                    }
                };
            }
            Node other = new Node(value);
            return (node, at, trail, out) -> {
                if (!node.isObject()) {
                    return;
                }
                Trail next = trail.then("additionalProperties");
                for (Map.Entry<String, JsonNode> entry : node.properties()) {
                    if (!isDeclared(declared, entry.getKey())) {
                        other.validate(entry.getValue(), child(at, entry.getKey()), next, out);
                    }
                }
            };
        }
    }

    private final JsonNode root;
    private final Node start;
    private final Function<String, PortableSchema> others;
    private final Map<String, Node> references = new HashMap<>();

    /** @param others finds the schema a reference names before its `#`, such as {@code model.schema.json} */
    public PortableSchema(JsonNode root, Function<String, PortableSchema> others) {
        this.root = root;
        this.others = others;
        this.start = new Node(root);
    }

    public List<ValidationMessage> validate(JsonNode document) {
        return start.validate(document, "$", new Trail(null, null, 0));
    }

    private Node reference(String ref) {
        Node known = references.get(ref);
        if (known == null) {
            int hash = ref.indexOf('#');
            if (hash > 0) {
                known = others.apply(ref.substring(0, hash)).reference(ref.substring(hash));
            } else {
                JsonNode target = hash == 0 ? root.at(ref.substring(1)) : null;
                if (target == null || target.isMissingNode()) {
                    throw new IllegalStateException("the portable validator cannot follow the schema reference " + ref);
                }
                known = new Node(target);
            }
            references.put(ref, known);
        }
        return known;
    }

    private List<Node> nodes(JsonNode array) {
        List<Node> out = new ArrayList<>();
        for (JsonNode one : array) {
            out.add(new Node(one));
        }
        return out;
    }

    private static Check condition(Node condition, Node then, Node otherwise) {
        return (node, at, trail, out) -> {
            boolean holds = condition.validate(node, at, trail.then("if")).isEmpty();
            Node next = holds ? then : otherwise;
            if (next != null) {
                next.validate(node, at, trail.then(holds ? "then" : "else"), out);
            }
        };
    }

    private static Check anyOf(List<Node> options) {
        return (node, at, trail, out) -> {
            Trail next = trail.then("anyOf");
            List<ValidationMessage> refused = new ArrayList<>();
            boolean accepted = false;
            for (int i = 0; i < options.size() && !accepted; i++) {
                Node option = options.get(i);
                option.prepare();
                if (option.singleType != null && !hasType(node, option.singleType)) {
                    refused.add(wrongType(node, at, option.singleType));
                    continue;
                }
                List<ValidationMessage> errors = option.validate(node, at, next.then(i));
                accepted = errors.isEmpty();
                refused.addAll(errors);
            }
            if (!accepted) {
                out.addAll(refused);
            }
        };
    }

    private static Check oneOf(List<Node> options) {
        return (node, at, trail, out) -> {
            Trail next = trail.then("oneOf");
            List<ValidationMessage> refused = new ArrayList<>();
            List<String> accepted = new ArrayList<>();
            for (int i = 0; i < options.size() && accepted.size() < 2; i++) {
                List<ValidationMessage> errors = options.get(i).validate(node, at, next.then(i));
                if (errors.isEmpty()) {
                    accepted.add(String.valueOf(i));
                }
                refused.addAll(errors);
            }
            if (accepted.size() != 1) {
                out.add(message("oneOf", at, node, "must be valid to one and only one schema, but " + accepted.size() + " are valid"
                        + (accepted.isEmpty() ? "" : " with indexes '" + String.join(", ", accepted) + "'")));
                out.addAll(refused);
            }
        };
    }

    private static Check required(JsonNode names) {
        return (node, at, trail, out) -> {
            if (!node.isObject()) {
                return;
            }
            for (JsonNode one : names) {
                if (node.get(one.asText()) == null) {
                    out.add(new ValidationMessage("required", at, one.asText(), node,
                            at + ": required property '" + one.asText() + "' not found"));
                }
            }
        };
    }

    private static Check propertyNames(Node rule) {
        return (node, at, trail, out) -> {
            Trail next = trail.then("propertyNames");
            for (Iterator<String> names = node.fieldNames(); names.hasNext();) {
                String name = names.next();
                String path = child(at, name);
                for (ValidationMessage error : rule.validate(TextNode.valueOf(name), path, next)) {
                    String text = error.getMessage();
                    if (text.startsWith(path)) {
                        text = text.substring(path.length()).replaceFirst("^:\\s*", "");
                    }
                    out.add(new ValidationMessage("propertyNames", at, name, node,
                            at + ": property '" + name + "' name is not valid: " + text));
                }
            }
        };
    }

    private static Check enumeration(JsonNode allowed) {
        StringBuilder names = new StringBuilder("[");
        for (JsonNode one : allowed) {
            names.append(names.length() == 1 ? "" : ", ")
                    .append(one.isTextual() || one.isContainerNode() ? one.toString() : one.asText());
        }
        String list = names.append(']').toString();
        return (node, at, trail, out) -> {
            for (JsonNode one : allowed) {
                if (sameNumberOrEqual(one, node)) {
                    return;
                }
            }
            out.add(message("enum", at, node, "does not have a value in the enumeration " + list));
        };
    }

    private static boolean isDeclared(JsonNode declared, String name) {
        return name.startsWith("#") || declared != null && declared.get(name) != null;
    }

    private static boolean sameNumberOrEqual(JsonNode a, JsonNode b) {
        return a.isNumber() && b.isNumber() ? a.decimalValue().compareTo(b.decimalValue()) == 0 : a.equals(b);
    }

    private static boolean isBig(JsonNode node) {
        return node.isIntegralNumber() && !node.isInt() && !node.isLong();
    }

    private static int length(JsonNode node) {
        String text = node.asText();
        return text.codePointCount(0, text.length());
    }

    private static boolean hasType(JsonNode node, String type) {
        String actual = typeOf(node);
        if (actual.equals(type) || "number".equals(type) && "integer".equals(actual)) {
            return true;
        }
        if ("integer".equals(type) && "number".equals(actual)) {
            double value = node.doubleValue();
            return !Double.isInfinite(value) && node.decimalValue().remainder(BigDecimal.ONE).signum() == 0;
        }
        return false;
    }

    private static String typeOf(JsonNode node) {
        if (node.isObject()) {
            return "object";
        }
        if (node.isArray()) {
            return "array";
        }
        if (node.isTextual()) {
            return "string";
        }
        if (node.isNumber()) {
            return node.isIntegralNumber() ? "integer" : "number";
        }
        return node.isBoolean() ? "boolean" : node.isNull() ? "null" : "unknown";
    }

    private static ValidationMessage wrongType(JsonNode node, String at, String expected) {
        return message("type", at, node, typeOf(node) + " found, " + expected + " expected");
    }

    private static ValidationMessage message(String keyword, String at, JsonNode node, String text) {
        return new ValidationMessage(keyword, at, null, node, at + ": " + text);
    }

    private static String child(String at, String name) {
        return at + "." + name.replace("\n", "\\n").replace("\t", "\\t").replace("\r", "\\r").replace("\b", "\\b").replace("\f", "\\f");
    }

    /** The library writes counts the English way: 1,000. */
    private static String grouped(JsonNode number) {
        return grouped(number.intValue());
    }

    private static String grouped(int number) {
        String digits = Integer.toString(number);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < digits.length(); i++) {
            if (i > 0 && (digits.length() - i) % 3 == 0) {
                out.append(',');
            }
            out.append(digits.charAt(i));
        }
        return out.toString();
    }
}
