package com.npdev.generator.emitters;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.npdev.dsl.v1.compiled.SqlIdentifierSupport;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The model map's data: a small projection (schema {@code npdev-model-graph.v1}) of the canonical compiled-model JSON
 * ({@code CompiledModelCanonicalJson.toJson(model)}), which {@link ModelMapEmitter} writes to
 * {@code src/main/resources/npdev/model-graph.json} and {@code ModelMapController} serves to ADMIN.
 *
 * <p>Works on the canonical JSON tree instead of the {@code CompiledModel} getters on purpose: the projection is then a
 * line-by-line port of the reference implementation ({@code extract_graph.js} in the plan folder) and the two can be
 * compared on any generated app. Rules, identical in both:
 * <ul>
 *   <li>R1 arrays keep the compiled order, except {@code packs} (sorted by id) and {@code roles} (sorted);</li>
 *   <li>R2 a pack id is the text before {@code ::}; a name without it belongs to pack {@code ""} (the app itself);</li>
 *   <li>R3 an optional text that is missing, null or empty is written as null;</li>
 *   <li>R4 booleans are always present, false unless the compiled value is exactly {@code true};</li>
 *   <li>R5 a flow step keeps only name, type and the listed keys, and omits a key whose value is null or empty;</li>
 *   <li>R6 {@code digest}: first 16 hex chars of SHA-256 over one line per concept (sorted by name): the name followed by
 *       {@code |field>target} for each reference field in compiled order, lines joined with {@code \n};</li>
 *   <li>R7 nothing machine-specific (no time, no path): the output is byte-stable across generations;</li>
 *   <li>R8 a display text may be a per-language map ({@code {"default": "...", "pt-BR": "..."}}): {@code label} is the
 *       text or the map's {@code default} (else its first value, else the fallback), {@code labels} the map without
 *       {@code default}; applies to the concept's {@code ui.label}, a state's {@code label} and a transition's
 *       {@code actionLabel}.</li>
 *   <li>R9 {@code flows[].trigger} is the compiled flow trigger: null when the flow has none, else
 *       {@code {kind, event, condition, webhook}} with R3 nulls ({@code kind} is {@code event}, {@code schedule} or
 *       {@code webhook}; {@code event}/{@code condition} belong to kind event, {@code webhook} is the inbound door's
 *       {@code source} for kind webhook);</li>
 *   <li>R10 {@code inbound} is the compiled {@code webhooks[]} (the inbound doors, derived from
 *       {@code capabilities[].inbound}) as {@code {source, event}}: the event the door emits when a request arrives. Never
 *       the secret's variable name, the signature, the idempotency key or the field mapping.</li>
 *   <li>R11 {@code concepts[].table}, {@code fields[].column} and {@code fields[].refTable} are the PHYSICAL names the Tables
 *       view shows. They come from {@link SqlIdentifierSupport} (the same {@code tableName(name, override)} and
 *       {@code safeSqlIdentifier} the runtime's SqlNamingSupport and the schema migrations call), never from a second copy of
 *       the naming rule. {@code refTable} is the table of the concept {@code ref} names, null when {@code ref} is null or
 *       names no concept of this model. The SQL TYPE per engine is deliberately not here: it lives in the runtime's dialect
 *       package (STOR-1), so the view shows the logical {@code type} only.</li>
 * </ul>
 *
 * <p>Event wiring, for the event view: an event NAME is the same string everywhere (an event of a pack is
 * {@code pack::Name} in {@code events[]}, in a transition, in a step, in a trigger and in a door; a name the model never
 * declared is used as written), so emitter and consumer match by exact equality. Emitters: {@code lifecycle.transitions[].event},
 * the step {@code event} (steps {@code event} and {@code scheduleEvent}) and {@code inbound[].event}. Consumers:
 * {@code flows[].trigger.event} and the step {@code awaitEvent}. The top-level {@code orchestrationRules[]} of the compiled
 * model is NOT projected: DSL 3.0 removed it (a flow with an event trigger replaces it; a model that declares it is refused),
 * so no model compiled today carries it.
 */
public final class ModelMapGraph {

    public static final String SCHEMA = "npdev-model-graph.v1";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory F = JsonNodeFactory.instance;
    private static final String[][] NESTED = {
            {"then", "thenSteps"}, {"else", "elseSteps"}, {"loop", "loopSteps"}, {"onFailure", "onFailureSteps"}, {"onTimeout", "onTimeoutSteps"}};

    private ModelMapGraph() {
    }

    /** The model-graph.json text (compact, one trailing newline) for a canonical compiled-model JSON text. */
    public static String toJson(String compiledModelJson) {
        try {
            return MAPPER.writeValueAsString(project(MAPPER.readTree(compiledModelJson))) + "\n";
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("model map: the compiled model is not valid JSON", e);
        }
    }

    public static ObjectNode project(JsonNode model) {
        ArrayNode concepts = F.arrayNode();
        Map<String, Integer> counts = new TreeMap<>();
        Map<String, String> packVersion = new LinkedHashMap<>();
        Map<String, String> tables = new LinkedHashMap<>();
        for (JsonNode c : array(model, "concepts")) {
            String name = c.path("name").asText("");
            tables.put(name, tableOf(c, name));
        }
        for (JsonNode c : array(model, "concepts")) {
            String name = c.path("name").asText("");
            String pack = packOf(name);
            counts.merge(pack, 1, Integer::sum);
            JsonNode origin = c.get("origin");
            if (origin != null && origin.isObject()) {
                String packId = text(origin.get("packId"));
                String version = text(origin.get("packVersion"));
                if (packId != null && version != null) {
                    packVersion.putIfAbsent(packId, version);
                }
            }
            concepts.add(concept(c, name, pack, tables));
        }

        ArrayNode packs = F.arrayNode();
        counts.forEach((id, count) -> {
            ObjectNode p = packs.addObject();
            p.put("id", id);
            p.put("version", packVersion.get(id));
            p.put("concepts", count);
        });

        ArrayNode flows = F.arrayNode();
        for (JsonNode f : array(model, "flows")) {
            String name = f.path("name").asText("");
            ObjectNode out = flows.addObject();
            out.put("name", name);
            out.put("pack", packOf(name));
            out.put("concept", text(f.get("concept")));
            out.put("mode", text(f.get("mode")));
            out.put("description", text(f.get("description")));
            out.set("trigger", trigger(f.get("trigger")));
            out.set("steps", steps(f.get("steps")));
        }

        ArrayNode events = F.arrayNode();
        for (JsonNode e : array(model, "events")) {
            String name = e.path("name").asText("");
            ObjectNode out = events.addObject();
            out.put("name", name);
            out.put("pack", packOf(name));
            out.put("concept", text(e.get("conceptName")));
        }

        ArrayNode inbound = F.arrayNode();
        for (JsonNode w : array(model, "webhooks")) {
            ObjectNode out = inbound.addObject();
            out.put("source", w.path("source").asText(""));
            out.put("event", text(w.get("eventName")));
        }

        List<String> roleNames = new ArrayList<>();
        for (JsonNode r : array(model, "roles")) {
            String name = text(r.get("name"));
            if (name != null) {
                roleNames.add(name);
            }
        }
        roleNames.sort(null);
        ArrayNode roles = F.arrayNode();
        roleNames.forEach(roles::add);

        ObjectNode root = F.objectNode();
        root.put("schema", SCHEMA);
        root.put("namespace", text(model.get("namespace")));
        root.put("version", text(model.get("version")));
        root.put("digest", digest(concepts));
        root.set("packs", packs);
        root.set("concepts", concepts);
        root.set("flows", flows);
        root.set("events", events);
        root.set("inbound", inbound);
        root.set("roles", roles);
        return root;
    }

    /** R9. */
    private static JsonNode trigger(JsonNode t) {
        if (t == null || !t.isObject()) {
            return F.nullNode();
        }
        String kind = text(t.get("kind"));
        String event = text(t.get("event"));
        String condition = text(t.get("condition"));
        String webhook = text(t.get("webhook"));
        if (kind == null && event == null && condition == null && webhook == null) {
            return F.nullNode();
        }
        ObjectNode out = F.objectNode();
        out.put("kind", kind);
        out.put("event", event);
        out.put("condition", condition);
        out.put("webhook", webhook);
        return out;
    }

    /** R11: the physical table, by the call the runtime makes ({@code tableName(entity.getName(), entity.getTableName())}). */
    private static String tableOf(JsonNode c, String name) {
        return SqlIdentifierSupport.tableName(name, text(c.get("tableName")));
    }

    private static ObjectNode concept(JsonNode c, String name, String pack, Map<String, String> tables) {
        ObjectNode out = F.objectNode();
        out.put("name", name);
        out.put("pack", pack);
        out.put("table", tables.get(name));
        Text label = textOf(c.path("ui").get("label"), shortOf(name));
        out.put("label", label.label());
        out.set("labels", label.labels());
        out.put("softDelete", bool(c.get("softDelete")));
        out.put("temporal", bool(c.get("temporal")));

        ArrayNode fields = out.putArray("fields");
        for (JsonNode f : array(c, "fields")) {
            ObjectNode field = fields.addObject();
            field.put("name", f.path("name").asText(""));
            field.put("type", text(f.get("dslType")));
            field.put("required", bool(f.get("required")));
            field.put("id", bool(f.get("id")));
            field.put("unique", bool(f.get("unique")));
            field.put("sensitive", bool(f.get("sensitive")));
            ArrayNode values = field.putArray("enumValues");
            for (JsonNode v : array(f, "enumValues")) {
                values.add(v.isValueNode() ? v.asText() : v.toString());
            }
            field.put("ref", text(f.get("referenceTarget")));
            field.put("column", SqlIdentifierSupport.safeSqlIdentifier(f.path("name").asText("")));
            field.put("refTable", tables.get(text(f.get("referenceTarget"))));
        }

        JsonNode lifecycle = c.get("lifecycle");
        if (lifecycle != null && lifecycle.isObject() && lifecycle.path("states").isArray() && lifecycle.path("states").size() > 0) {
            ObjectNode l = out.putObject("lifecycle");
            l.put("statusField", text(lifecycle.get("statusField")));
            ArrayNode states = l.putArray("states");
            for (JsonNode s : lifecycle.get("states")) {
                ObjectNode state = states.addObject();
                state.put("value", s.path("value").asText(""));
                Text t = textOf(s.get("label"), null);
                state.put("label", t.label());
                state.set("labels", t.labels());
                state.put("initial", bool(s.get("initial")));
                state.put("terminal", bool(s.get("terminal")));
            }
            ArrayNode transitions = l.putArray("transitions");
            for (JsonNode t : array(lifecycle, "transitions")) {
                ObjectNode tr = transitions.addObject();
                tr.put("from", t.path("from").asText(""));
                tr.put("to", t.path("to").asText(""));
                Text label2 = textOf(t.get("actionLabel"), null);
                tr.put("label", label2.label());
                tr.set("labels", label2.labels());
                tr.put("event", text(t.get("event")));
                tr.put("guard", text(t.get("guard")));
            }
        } else {
            out.putNull("lifecycle");
        }

        JsonNode access = c.get("access");
        ObjectNode a = out.putObject("access");
        a.put("read", access == null ? null : text(access.get("read")));
        a.put("write", access == null ? null : text(access.get("write")));
        a.put("delete", access == null ? null : text(access.get("delete")));
        return out;
    }

    private static ArrayNode steps(JsonNode list) {
        ArrayNode out = F.arrayNode();
        if (list == null || !list.isArray()) {
            return out;
        }
        for (JsonNode s : list) {
            ObjectNode step = out.addObject();
            if (s.hasNonNull("name")) {
                step.put("name", s.get("name").asText());
            }
            if (s.hasNonNull("type")) {
                step.put("type", s.get("type").asText());
            }
            putText(step, "scope", s.get("scope"));
            putText(step, "flow", s.get("flowName"));
            putText(step, "event", s.get("eventName"));
            putText(step, "awaitEvent", s.get("awaitEventName"));
            putNumber(step, "timeoutSeconds", s.get("timeoutSeconds"));
            putNumber(step, "delaySeconds", s.get("delaySeconds"));
            putText(step, "condition", s.get("condition"));
            JsonNode task = s.get("task");
            if (task != null && task.isObject()) {
                ArrayNode roles = F.arrayNode();
                for (JsonNode r : array(task.path("assignee"), "roles")) {
                    roles.add(r.asText());
                }
                if (roles.size() > 0) {
                    step.set("taskRoles", roles);
                }
                ArrayNode outcomes = F.arrayNode();
                for (JsonNode o : array(task, "outcomes")) {
                    String label = text(o.get("label"));
                    outcomes.add(label != null ? label : o.path("value").asText(""));
                }
                if (outcomes.size() > 0) {
                    step.set("taskOutcomes", outcomes);
                }
            }
            for (String[] nested : NESTED) {
                ArrayNode inner = steps(s.get(nested[1]));
                if (inner.size() > 0) {
                    step.set(nested[0], inner);
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ helpers

    /** R6. */
    static String digest(ArrayNode concepts) {
        List<JsonNode> sorted = new ArrayList<>();
        concepts.forEach(sorted::add);
        sorted.sort((x, y) -> x.get("name").asText().compareTo(y.get("name").asText()));
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < sorted.size(); i++) {
            JsonNode c = sorted.get(i);
            if (i > 0) {
                text.append('\n');
            }
            text.append(c.get("name").asText());
            for (JsonNode f : c.get("fields")) {
                if (!f.get("ref").isNull()) {
                    text.append('|').append(f.get("name").asText()).append('>').append(f.get("ref").asText());
                }
            }
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", hash[i] & 0xff));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    record Text(String label, ObjectNode labels) {
    }

    /** R8. */
    static Text textOf(JsonNode value, String fallback) {
        ObjectNode labels = F.objectNode();
        if (value != null && value.isTextual() && !value.asText().isEmpty()) {
            return new Text(value.asText(), labels);
        }
        if (value != null && value.isObject()) {
            String first = null;
            for (Map.Entry<String, JsonNode> e : value.properties()) { // properties(): Jackson 2.15+, fields() is deprecated in 2.22
                if (!"default".equals(e.getKey()) && e.getValue().isTextual() && !e.getValue().asText().isEmpty()) {
                    labels.put(e.getKey(), e.getValue().asText());
                    if (first == null) {
                        first = e.getValue().asText();
                    }
                }
            }
            JsonNode def = value.get("default");
            String label = def != null && def.isTextual() && !def.asText().isEmpty() ? def.asText() : first;
            return new Text(label != null ? label : fallback, labels);
        }
        return new Text(fallback, labels);
    }

    /** R3: null for missing / null / "". */
    static String text(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        String s = node.isValueNode() ? node.asText() : node.toString();
        return s.isEmpty() ? null : s;
    }

    /** R4. */
    static boolean bool(JsonNode node) {
        return node != null && node.isBoolean() && node.booleanValue();
    }

    static String packOf(String name) {
        int at = name.indexOf("::");
        return at < 0 ? "" : name.substring(0, at);
    }

    static String shortOf(String name) {
        int at = name.lastIndexOf("::");
        return at < 0 ? name : name.substring(at + 2);
    }

    private static Iterable<JsonNode> array(JsonNode parent, String key) {
        JsonNode node = parent == null ? null : parent.get(key);
        return node != null && node.isArray() ? node : List.of();
    }

    private static void putText(ObjectNode target, String key, JsonNode value) {
        String text = text(value);
        if (text != null) {
            target.put(key, text);
        }
    }

    private static void putNumber(ObjectNode target, String key, JsonNode value) {
        if (value != null && value.isNumber()) {
            target.set(key, value);
        }
    }
}
